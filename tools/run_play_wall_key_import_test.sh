#!/bin/sh
# Regression for PAIRIP VM-encryption KeyImportActivity.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-play-wall-key-import.XXXXXX)
JAVAC=${JAVAC:-javac}
SMALI_JAR=/usr/share/java/smali.jar
TREE=${PAIRIP_KEY_IMPORT_TREE:-$ROOT/.analysis/zombie-catchers-pairip}
trap 'rm -rf "$WORK"' EXIT INT TERM

if [ ! -f "$TREE/smali_classes2/com/pairip/vmencryption/KeyImportActivity.smali" ]; then
    echo "PLAY WALL KEY IMPORT SKIPPED (captured tree is absent)"
    exit 0
fi
"$JAVAC" -source 8 -target 8 -Xlint:-options -d "$WORK/classes" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/PlayWallGuard.java" \
    "$ROOT/tools/PlayWallKeyImportTest.java"
java -cp "$WORK/classes" PlayWallKeyImportTest "$TREE" "$WORK/fixture"
java -jar "$SMALI_JAR" assemble "$WORK/fixture" -o "$WORK/key-import.dex" >/dev/null
echo "PLAY WALL KEY IMPORT SMALI ASSEMBLY OK"
