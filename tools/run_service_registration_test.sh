#!/bin/sh
# Host regression test for the ServiceLoader recovery of the patcher.
#
# A target whose kotlinx coroutines lost the registration of its Main
# dispatcher dies on the first frame with "Module with the Main dispatcher is
# missing". The recovery reads the dex of the target and writes the files
# under META-INF/services back.
#
# The test builds a REAL dex with d8, so the parser is proven against a real
# dex and not against a description of one.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-service.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -source 8 -target 8 -Xlint:-options -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/ServiceRegistration.java" \
    "$ROOT/tools/ServiceRegistrationTest.java"

java -cp "$WORK" ServiceRegistrationTest "$WORK/work"
