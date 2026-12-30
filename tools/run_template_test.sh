#!/bin/sh
# Runs the host tests of the struct template (5.7.0).
#
#   sh tools/run_template_test.sh
#
# The pattern that the engine looks for is built by GgTemplate: the mask has
# to hide the value slots, the fixed bytes have to be counted and the base of
# a copy has to land on the right address.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=/tmp/ytemplate
rm -rf "$WORK"
mkdir -p "$WORK/src" "$WORK/classes"

cp "$ROOT/app/src/main/java/com/yinetsu/studio/ui/GgTemplate.java" "$WORK/src/"
cp "$ROOT/tools/GgTemplateTest.java" "$WORK/src/"

JAVAC=$(command -v javac)
for candidate in /usr/lib/jvm/java-17-openjdk-*/bin/javac; do
    [ -x "$candidate" ] && JAVAC="$candidate"
done

"$JAVAC" -nowarn -d "$WORK/classes" "$WORK/src/GgTemplate.java" "$WORK/src/GgTemplateTest.java"
java -cp "$WORK/classes" GgTemplateTest
