#!/bin/sh
# Host regression test for the dex id tables and the dex splitter.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-dex-pool.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/PatchFailure.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/DexPoolStats.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/DexSplitter.java" \
    "$ROOT/tools/DexPoolTest.java"

java -cp "$WORK" DexPoolTest
