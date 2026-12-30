#!/bin/sh
# Host regression test for the patch failure reporter.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-patch-failure.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/PatchFailure.java" \
    "$ROOT/tools/PatchFailureTest.java"

java -cp "$WORK" PatchFailureTest
