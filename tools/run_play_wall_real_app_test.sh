#!/bin/sh
# Host regression test against a REAL Play Store game (5.8.7).
#
# The fixture of the play wall test is a hand written smali. This test runs
# the guard over the smali of a real game that carries the Play App Integrity
# library and proves that the two vectors that opened the Play Store are
# really gone:
#   - the licensing handshake (checkLicense): the Play Store answered "not
#     licensed" and the bundle carried the PAYWALL_INTENT;
#   - the signature check (verifyIntegrity): the patched build carries the
#     Yinetsu key, so the check threw SignatureTamperedException and the game
#     fell back to the Play Store.
#
# The test SKIPS itself when the captured tree is not on the device.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-play-wall-real.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -source 8 -target 8 -Xlint:-options -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/PlayWallGuard.java" \
    "$ROOT/tools/PlayWallRealAppTest.java"

TREE="$ROOT/.analysis/superbino/decoded"
if [ ! -d "$TREE" ]; then
    TREE="/sdcard/YINETSU WORKSPACE/.analysis/superbino/decoded"
fi
if [ ! -d "$TREE" ]; then
    echo "PLAY WALL REAL APP SKIPPED (the captured tree is not on this device)"
    exit 0
fi

java -cp "$WORK" PlayWallRealAppTest "$TREE"
