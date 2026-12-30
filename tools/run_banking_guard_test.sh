#!/bin/sh
# Host regression test for the banking-app patch boundary.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-banking-guard.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/BankingAppGuard.java" \
    "$ROOT/tools/BankingAppGuardTest.java"

java -cp "$WORK" BankingAppGuardTest
