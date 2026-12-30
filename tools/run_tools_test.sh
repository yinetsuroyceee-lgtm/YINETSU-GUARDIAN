#!/bin/sh
# Host regression tests for the TOOLS tab (5.7.1).
#
# The policy class is pure Java, so address parsing, range limits, byte
# values, fractional time jumps, copy sizes and speed rounding are checked
# without a phone.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=/tmp/ytools
rm -rf "$WORK"
mkdir -p "$WORK/src" "$WORK/classes"

cp "$ROOT/app/src/main/java/com/yinetsu/studio/ui/GgToolsPolicy.java" "$WORK/src/"
cp "$ROOT/tools/GgToolsTest.java" "$WORK/src/"

JAVAC=$(command -v javac)
for candidate in /usr/lib/jvm/java-17-openjdk-*/bin/javac; do
    [ -x "$candidate" ] && JAVAC="$candidate"
done

"$JAVAC" -nowarn -d "$WORK/classes" \
    "$WORK/src/GgToolsPolicy.java" "$WORK/src/GgToolsTest.java"
java -cp "$WORK/classes" GgToolsTest
