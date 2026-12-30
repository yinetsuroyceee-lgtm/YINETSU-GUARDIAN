#!/bin/sh
# Host regression test for the payload assembly of the in-app patcher.
#
# The phone path is reproduced exactly:
#   1. the payload smali is unpacked from the asset that ships in the APK;
#   2. the captured Play Store certificate is written into it as a generated
#      class (the same call the patch engine makes);
#   3. the tree is checked for the classes that are declared twice;
#   4. smali assembles the whole tree for real.
#
# The 5.7.9 build wrote the generated class into com/yinetsu/com/yinetsu/inject,
# so the tree held the class twice, smali refused it ("has already been
# interned") and every patch of a Play Store app died with "smali failed".
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-payload-assembly.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

ANDROID_JAR=${ANDROID_JAR:-$(ls -d /usr/lib/android-sdk/platforms/android-*/android.jar \
    "$HOME"/android-sdk/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1)}
[ -n "${ANDROID_JAR:-}" ] && [ -f "$ANDROID_JAR" ] || {
    echo "run_payload_assembly_test: android.jar not found" >&2
    exit 1
}

mkdir -p "$WORK/classes" "$WORK/run"

"$JAVAC" -source 8 -target 8 -Xlint:-options -classpath "$ANDROID_JAR" \
    -d "$WORK/classes" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/PlayStoreProvenance.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/SmaliTreeCheck.java" \
    "$ROOT/tools/PayloadAssemblyTest.java"

java -cp "$WORK/classes" PayloadAssemblyTest "$WORK/run" \
    "$ROOT/app/src/main/assets/payload/smali.zip"

# ---- the payload tree has to become a real dex --------------------------
SMALI_JAR=/usr/share/java/smali.jar
if [ -f "$SMALI_JAR" ]; then
    java -jar "$SMALI_JAR" assemble "$WORK/run/payload/com/yinetsu" \
        -o "$WORK/run/payload.dex" >/dev/null
    [ -s "$WORK/run/payload.dex" ] || { echo "payload dex is empty" >&2; exit 1; }
    echo "PAYLOAD SMALI ASSEMBLY OK ($(wc -c < "$WORK/run/payload.dex") bytes)"
else
    echo "smali.jar not found: assembly check skipped"
fi
