#!/bin/sh
# Real assets/sdk_core.dex identity rewrite and checksum-sidecar regression.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-nested-dex.XXXXXX)
trap 'rm -rf "$WORK"' EXIT INT TERM
SMALI_JAR=/usr/share/java/smali.jar
BAKSMALI_JAR=/usr/share/java/baksmali.jar
JAVAC=${JAVAC:-javac}

FIXTURE='/sdcard/YINETSU WORKSPACE/PATCHED/Super Bino Go com.superbinogo.jungleboyadventure Yinetsu (2).apk'
if [ ! -f "$FIXTURE" ]; then
    mkdir -p "$WORK/src/com/example" "$WORK/dex"
    cat > "$WORK/src/com/example/NestedChecker.smali" <<'EOF'
.class public Lcom/example/NestedChecker;
.super Ljava/lang/Object;
.method public static first(Landroid/content/pm/PackageManager;Ljava/lang/String;)Landroid/content/pm/PackageInfo;
    .registers 3
    invoke-virtual {p0, p1, p2}, Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;
    move-result-object v0
    return-object v0
.end method
.method public static second(Landroid/content/pm/PackageManager;Ljava/lang/String;)Landroid/content/pm/PackageInfo;
    .registers 3
    invoke-virtual {p0, p1, p2}, Landroid/content/pm/PackageManager;->getPackageInfo(Ljava/lang/String;I)Landroid/content/pm/PackageInfo;
    move-result-object v0
    return-object v0
.end method
EOF
    java -jar "$SMALI_JAR" assemble "$WORK/src" -o "$WORK/dex/sdk_core.dex" >/dev/null
    FIXTURE="$WORK/fixture.apk"
    python3 - "$WORK" "$FIXTURE" <<'PY'
import hashlib,sys,zipfile,os
work,apk=sys.argv[1:]
dex=os.path.join(work,'dex','sdk_core.dex')
with zipfile.ZipFile(apk,'w') as z:
    z.write(dex,'assets/sdk_core.dex')
    z.writestr('assets/sdk_core_sha256.txt',hashlib.sha256(open(dex,'rb').read()).hexdigest())
PY
fi

python3 - "$FIXTURE" "$WORK" <<'PY'
import sys,zipfile,os
apk,work=sys.argv[1:]
with zipfile.ZipFile(apk) as z:
    open(os.path.join(work,'original.dex'),'wb').write(z.read('assets/sdk_core.dex'))
    open(os.path.join(work,'recorded.sha256'),'wb').write(z.read('assets/sdk_core_sha256.txt'))
PY
java -jar "$BAKSMALI_JAR" d "$WORK/original.dex" -o "$WORK/smali" >/dev/null

"$JAVAC" -source 8 -target 8 -Xlint:-options -d "$WORK/classes" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/NestedDex.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/DexScanner.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AdStripper.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/SignatureCallRewriter.java" \
    "$ROOT/tools/NestedDexTest.java"
java -cp "$WORK/classes" NestedDexTest rewrite \
    "$FIXTURE" "$WORK/original.dex" "$WORK/smali" "$WORK/recorded.sha256"
java -jar "$SMALI_JAR" assemble "$WORK/smali" -o "$WORK/rebuilt.dex" >/dev/null
java -cp "$WORK/classes" NestedDexTest digest \
    "$FIXTURE" "$WORK/original.dex" "$WORK/rebuilt.dex"
echo "NESTED DEX ASSEMBLY OK"
