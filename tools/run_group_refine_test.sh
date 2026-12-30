#!/bin/sh
# Host regression test for the GROUP search of the MEMORY tab.
#
# A group search had no refine at all: the filter buttons stayed disabled and
# the panel said "NO BASELINE". The group keeps a baseline of its own now, so
# every filter of GameGuardian works on it.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-group.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK/classes" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/ui/GgMemValues.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/ui/GgGroupRefine.java" \
    "$ROOT/tools/GgGroupRefineTest.java"

java -cp "$WORK/classes" GgGroupRefineTest
