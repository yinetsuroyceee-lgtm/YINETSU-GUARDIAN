#!/bin/sh
# Host regression test for the Play Store wall.
#
# The Play App Integrity library (PAIRIP) of a patched game asks the Play
# Store whether the package is the one Google published. The Play Store
# answers "not licensed" and the library puts up the "Get this game from
# Play" screen, then kills the app.
#
# Covered here:
#   - the licensing library is taken out of the smali of the target;
#   - the modern "who installed me" lookup is redirected to the spoof;
#   - the rewritten smali is assembled for real, so a rewrite that produces
#     invalid dex fails here instead of on the phone.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-play-wall.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

ANDROID_JAR=${ANDROID_JAR:-$(ls -d /usr/lib/android-sdk/platforms/android-*/android.jar \
    "$HOME"/android-sdk/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1)}
[ -n "${ANDROID_JAR:-}" ] && [ -f "$ANDROID_JAR" ] || {
    echo "run_play_wall_test: android.jar not found" >&2
    exit 1
}

"$JAVAC" -source 8 -target 8 -Xlint:-options -classpath "$ANDROID_JAR" \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/PlayWallGuard.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/SignatureCallRewriter.java" \
    "$ROOT/tools/PlayWallTest.java"

cd "$ROOT"
java -cp "$WORK" PlayWallTest "$WORK"

# ---- the rewritten library has to be real dex --------------------------
SMALI_JAR=/usr/share/java/smali.jar
if [ -f "$SMALI_JAR" ]; then
    mkdir -p "$WORK/fixture/com/pairip/licensecheck" "$WORK/fixture/com/example"
    cat > "$WORK/fixture/com/pairip/licensecheck/LicenseClient.smali" <<'EOF'
.class public Lcom/pairip/licensecheck/LicenseClient;
.super Ljava/lang/Object;

.method private performLocalInstallerCheck()Z
    .registers 6
    const/4 v0, 0x0
    return v0
.end method

.method private startPaywallActivity(Landroid/app/PendingIntent;)V
    .registers 4
    invoke-direct {p0}, Lcom/pairip/licensecheck/LicenseClient;->scheduleAppShutdown()V
    return-void
.end method

.method private startErrorDialogActivity()V
    .registers 3
    invoke-direct {p0}, Lcom/pairip/licensecheck/LicenseClient;->scheduleAppShutdown()V
    return-void
.end method

.method private scheduleAppShutdown()V
    .registers 3
    const-wide v0, 0x7530
    return-void
.end method

.method private handleError(Lcom/pairip/licensecheck/LicenseCheckException;)V
    .registers 4
    invoke-direct {p0, p1}, Lcom/pairip/licensecheck/LicenseClient;->scheduleAppShutdown()V
    return-void
.end method
EOF
    cat > "$WORK/fixture/com/pairip/licensecheck/LicenseActivity.smali" <<'EOF'
.class public Lcom/pairip/licensecheck/LicenseActivity;
.super Landroid/app/Activity;

.method public onStart()V
    .registers 3
    invoke-super {p0}, Landroid/app/Activity;->onStart()V
    invoke-direct {p0}, Lcom/pairip/licensecheck/LicenseActivity;->showErrorDialog()V
    return-void
.end method

.method private showErrorDialog()V
    .registers 1
    return-void
.end method
EOF
    cat > "$WORK/fixture/com/example/Probe.smali" <<'EOF'
.class public Lcom/example/Probe;
.super Ljava/lang/Object;

.method public check(Landroid/content/pm/PackageManager;)V
    .registers 3
    invoke-virtual {p1, p2}, Landroid/content/pm/PackageManager;->getInstallSourceInfo(Ljava/lang/String;)Landroid/content/pm/InstallSourceInfo;
    move-result-object v0
    return-void
.end method
EOF

    cat > "$WORK/WallDump.java" <<'EOF'
import com.yinetsu.studio.patch.PlayWallGuard;
import com.yinetsu.studio.patch.SignatureCallRewriter;
import java.io.File;
import java.util.Collections;

public final class WallDump {
    public static void main(String[] args) throws Exception {
        File dir = new File(args[0]);
        PlayWallGuard.Result wall = PlayWallGuard.apply(Collections.singletonList(dir));
        SignatureCallRewriter.Result identity = SignatureCallRewriter.rewrite(
                Collections.singletonList(dir));
        System.out.println("guards=" + wall.methods + " files=" + wall.files
                + " lookups=" + identity.callSites);
    }
}
EOF
    "$JAVAC" -source 8 -target 8 -Xlint:-options -classpath "$ANDROID_JAR:$WORK" \
        -d "$WORK" "$WORK/WallDump.java"
    java -cp "$WORK" WallDump "$WORK/fixture"

    # The library may not open the Play Store wall any more.
    ! grep -q -- "->scheduleAppShutdown()V" "$WORK/fixture/com/pairip/licensecheck/LicenseClient.smali" \
        || { echo "the shutdown guard survived" >&2; exit 1; }
    ! grep -q -- "->startPaywallActivity(" "$WORK/fixture/com/pairip/licensecheck/LicenseClient.smali" \
        || { echo "the paywall guard survived" >&2; exit 1; }
    ! grep -q -- "->startErrorDialogActivity()" "$WORK/fixture/com/pairip/licensecheck/LicenseClient.smali" \
        || { echo "the error dialog guard survived" >&2; exit 1; }
    grep -q "const/4 v0, 0x1" "$WORK/fixture/com/pairip/licensecheck/LicenseClient.smali" \
        || { echo "the local installer check does not answer true" >&2; exit 1; }
    grep -q "PlayStoreSpoof30;->getInstallSourceInfo" "$WORK/fixture/com/example/Probe.smali" \
        || { echo "the install source lookup was not redirected" >&2; exit 1; }

    java -jar "$SMALI_JAR" assemble "$WORK/fixture" -o "$WORK/fixture.dex" >/dev/null
    [ -s "$WORK/fixture.dex" ] || { echo "the rewritten dex is empty" >&2; exit 1; }
    echo "SMALI ASSEMBLY OK (the patched library builds)"
else
    echo "smali.jar not found: assembly check skipped"
fi
