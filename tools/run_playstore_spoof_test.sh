#!/bin/sh
# Host regression test for the Play Store identity spoof.
#
# Two halves are covered:
#   - the smali rewrite that moves the signature lookups of the target to the
#     Yinetsu stub;
#   - the generated origin class that carries the original certificate into
#     the patched package.
#
# The generated smali and the rewritten smali are also assembled for real, so
# a rewrite that produces invalid dex fails here instead of on the phone.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-playstore-spoof.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

ANDROID_JAR=${ANDROID_JAR:-$(ls -d /usr/lib/android-sdk/platforms/android-*/android.jar \
    "$HOME"/android-sdk/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1)}
[ -n "${ANDROID_JAR:-}" ] && [ -f "$ANDROID_JAR" ] || {
    echo "run_playstore_spoof_test: android.jar not found" >&2
    exit 1
}

"$JAVAC" -source 8 -target 8 -Xlint:-options -classpath "$ANDROID_JAR" \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/PlayStoreProvenance.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/SignatureCallRewriter.java" \
    "$ROOT/tools/PlayStoreSpoofTest.java"

java -cp "$WORK" PlayStoreSpoofTest "$WORK"

# Every payload half must compile against the exact installed Android SDK.
"$JAVAC" -source 8 -target 8 -Xlint:-options -classpath "$ANDROID_JAR" \
    -d "$WORK/payload-classes" \
    "$ROOT/payload/src/com/yinetsu/inject/PlayStoreOrigin.java" \
    "$ROOT/payload/src/com/yinetsu/inject/PlayStoreSpoof.java" \
    "$ROOT/payload/src/com/yinetsu/inject/PlayStoreSpoof28.java" \
    "$ROOT/payload/src/com/yinetsu/inject/PlayStoreSpoof30.java" \
    "$ROOT/payload/src/com/yinetsu/inject/PlayStoreSpoof33.java"
echo "PAYLOAD IDENTITY COMPILE OK (API 28 + 30 + 33)"

# ---- the generated classes have to be real dex --------------------------
SMALI_JAR=/usr/share/java/smali.jar
if [ -f "$SMALI_JAR" ]; then
    mkdir -p "$WORK/origin/com/yinetsu/inject" "$WORK/rewritten/com/example"
    cat > "$WORK/OriginDump.java" <<'EOF'
import com.yinetsu.studio.patch.PlayStoreProvenance;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

public final class OriginDump {
    public static void main(String[] args) throws Exception {
        byte[] certificate = new byte[1024];
        for (int index = 0; index < certificate.length; index++) certificate[index] = (byte) (index * 3);
        PlayStoreProvenance.Origin origin = new PlayStoreProvenance.Origin(
                "com.example.game", "com.android.vending", certificate,
                PlayStoreProvenance.sha256(certificate), true, "installed", 0);
        String smali = PlayStoreProvenance.buildOriginSmali(origin);
        File out = new File(args[0], "com/yinetsu/inject/PlayStoreOrigin.smali");
        out.getParentFile().mkdirs();
        OutputStream stream = new FileOutputStream(out);
        try {
            stream.write(smali.getBytes("UTF-8"));
        } finally {
            stream.close();
        }
    }
}
EOF
    "$JAVAC" -source 8 -target 8 -Xlint:-options -classpath "$ANDROID_JAR:$WORK" \
        -d "$WORK" "$WORK/OriginDump.java"
    java -cp "$WORK" OriginDump "$WORK/origin"

    cat > "$WORK/rewritten/com/example/Probe.smali" <<'EOF'
.class public Lcom/example/Probe;
.super Ljava/lang/Object;

.method public check(Landroid/content/pm/PackageManager;)V
    .registers 4
    invoke-static {p1, p2, p3}, Lcom/yinetsu/inject/PlayStoreSpoof;->getPackageInfo(Landroid/content/pm/PackageManager;Ljava/lang/String;I)Landroid/content/pm/PackageInfo;
    move-result-object v0
    invoke-static {p1, p2, p3}, Lcom/yinetsu/inject/PlayStoreSpoof33;->getPackageInfo(Landroid/content/pm/PackageManager;Ljava/lang/String;Landroid/content/pm/PackageManager$PackageInfoFlags;)Landroid/content/pm/PackageInfo;
    move-result-object v0
    invoke-static/range {v0 .. v2}, Lcom/yinetsu/inject/PlayStoreSpoof;->getInstallerPackageName(Landroid/content/pm/PackageManager;Ljava/lang/String;)Ljava/lang/String;
    return-void
.end method
EOF

    java -jar "$SMALI_JAR" assemble "$WORK/origin" -o "$WORK/origin.dex" >/dev/null
    java -jar "$SMALI_JAR" assemble "$WORK/rewritten" -o "$WORK/rewritten.dex" >/dev/null
    [ -s "$WORK/origin.dex" ] || { echo "origin dex is empty" >&2; exit 1; }
    [ -s "$WORK/rewritten.dex" ] || { echo "rewritten dex is empty" >&2; exit 1; }
    echo "SMALI ASSEMBLY OK (origin + rewritten dex built)"

    # Assembly alone accepted the old malformed invoke-static. ART rejected it
    # only when loading the patched game. Check the code_item metadata that ART
    # checks: two outgoing registers and an instance concat invocation.
    DEXDUMP=${DEXDUMP:-$(command -v dexdump || true)}
    if [ -n "$DEXDUMP" ] && [ -x "$DEXDUMP" ]; then
        "$DEXDUMP" -d "$WORK/origin.dex" > "$WORK/origin-dexdump.txt"
        awk '
            /^[[:space:]]+name[[:space:]]*:/ {
                if ($0 ~ /\x27certHex\x27/) inside = 1
                else if (inside) inside = 0
            }
            inside && /outs[[:space:]]*:[[:space:]]*2([[:space:]]|$)/ { outs = 1 }
            inside && /invoke-virtual \{v0, v1\}, Ljava\/lang\/String;\.concat:\(Ljava\/lang\/String;\)Ljava\/lang\/String;/ { call = 1 }
            END {
                if (!outs) { print "certHex does not declare outs=2" > "/dev/stderr"; failed = 1 }
                if (!call) { print "certHex does not use instance String.concat" > "/dev/stderr"; failed = 1 }
                exit failed
            }
        ' "$WORK/origin-dexdump.txt"
        echo "DEX VERIFIER SHAPE OK (certHex outs=2 + instance concat)"
    else
        echo "dexdump not found: verifier-shape check skipped"
    fi
else
    echo "smali.jar not found: assembly check skipped"
fi
