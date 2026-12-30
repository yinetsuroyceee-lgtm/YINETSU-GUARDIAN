#!/bin/sh
# Host regression test for the view tree of the overlay.
#
# 5.7.14 died with a StackOverflowError as soon as the panel was laid out:
# a row was added to itself, so ViewGroup.resetResolvedLayoutDirection
# called itself forever. This test refuses that shape in every source file.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-viewcycle.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -source 8 -target 8 -Xlint:-options -d "$WORK/classes" "$ROOT/tools/ViewCycleTest.java"

java -cp "$WORK/classes" ViewCycleTest "$ROOT/app/src/main/java"
