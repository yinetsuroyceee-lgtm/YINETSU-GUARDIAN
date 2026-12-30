#!/bin/sh
# Host regression test for the hook of the launcher.
#
# The patch died with "could not hook the launcher activity" whenever the
# target declared its launcher as an activity-alias, overrode onCreate with
# other modifiers, or did not override a lifecycle method at all. The test
# builds the smali of those targets and checks the hook.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-hook.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK/classes" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/LauncherHook.java" \
    "$ROOT/tools/LauncherHookTest.java"

java -cp "$WORK/classes" LauncherHookTest "$WORK/tree"
