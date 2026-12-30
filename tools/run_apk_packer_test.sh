#!/bin/sh
# Host regression test for the streaming APK writer.
#
# The test packs a 48 MB incompressible entry inside a 96 MB heap. The old
# in-memory writer needed the raw AND the compressed copy at the same time and
# died with OutOfMemoryError; the streaming writer has to finish.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-apk-packer.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/ApkPacker.java" \
    "$ROOT/tools/ApkPackerTest.java" \
    "$ROOT/tools/ApkPackerRawCopyTest.java"

java -Xmx96m -cp "$WORK" ApkPackerTest "$WORK/work"
java -Xmx96m -cp "$WORK" ApkPackerRawCopyTest "$WORK/raw"
