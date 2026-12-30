#!/bin/sh
# Real end to end reproduction of the dex id overflow and of the split fix.
# It needs the smali jars, so it is a tool and not part of the fast suites.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-dex-overflow.XXXXXX)
JAVAC=${JAVAC:-javac}

CP="/usr/share/java/smali.jar:/usr/share/java/dexlib2.jar:/usr/share/java/guava.jar:/usr/share/java/commons-cli.jar:/usr/share/java/smali-util.jar:/usr/share/java/antlr3-runtime.jar:/usr/share/java/commons-lang3.jar"

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -nowarn -source 8 -target 8 -Xlint:-options -cp "$CP" \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/PatchFailure.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/DexPoolStats.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/DexSplitter.java" \
    "$ROOT/tools/DexOverflowRepro.java"

java -Xmx768m -cp "$CP:$WORK" DexOverflowRepro
