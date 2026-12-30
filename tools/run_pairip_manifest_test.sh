#!/bin/sh
# Exact installed-APK regression for PAIRIP Application-shell restoration.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-pairip-manifest.XXXXXX)
JAVAC=${JAVAC:-javac}
AAPT2=${AAPT2:-/usr/lib/android-sdk/build-tools/debian/aapt2}
APK=${PAIRIP_REAL_APK:-/sdcard/Download/DSH-Go/diagnostics/superbino-installed-20261218-095344.apk}
ORIGINAL=${PAIRIP_ORIGINAL_APPLICATION:-AUTO}
if [ "${KEEP_WORK:-0}" != 1 ]; then
    trap 'rm -rf "$WORK"' EXIT INT TERM
else
    echo "PAIRIP MANIFEST WORK=$WORK"
fi

if [ ! -f "$APK" ]; then
    echo "PAIRIP MANIFEST SKIPPED (installed APK capture is absent)"
    exit 0
fi
mkdir -p "$WORK/dex"
unzip -q "$APK" 'classes*.dex' -d "$WORK/dex"
"$JAVAC" -source 8 -target 8 -Xlint:-options -d "$WORK/classes" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AxmlPatcher.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AxmlReader.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/DexScanner.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AdStripper.java" \
    "$ROOT/tools/PairipManifestTest.java"
java -cp "$WORK/classes" PairipManifestTest "$APK" "$WORK/dex" "$ORIGINAL" "$WORK/out"
read -r ORIGINAL < "$WORK/out/original.txt"

"$AAPT2" dump xmltree --file AndroidManifest.xml "$WORK/out/pairip-restored.apk" \
    > "$WORK/manifest-readback.txt"
grep -E 'E: application|BinoApplication|ZombieCatchersApp|appComponentFactory|KeyImportApplication|com\.pairip\.application\.Application' "$WORK/manifest-readback.txt"
if ! "$AAPT2" dump xmltree --file AndroidManifest.xml "$WORK/out/pairip-restored.apk" \
    | grep -q "android:name(0x01010003)=\"$ORIGINAL\""; then
    echo "FAIL: aapt2 did not read the restored Application"
    exit 1
fi
if grep -qE 'android:name\(0x01010003\)="com\.pairip\.(application\.Application|vmencryption\.KeyImportApplication)"|appComponentFactory\(0x0101057a\)="com\.pairip\.' \
    "$WORK/manifest-readback.txt"; then
    echo "FAIL: a PAIRIP launch component is still in the manifest"
    exit 1
fi
echo "PAIRIP MANIFEST AAPT2 READBACK OK"
