#!/bin/sh
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-scan-gate.XXXXXX)
trap 'rm -rf "$WORK"' EXIT INT TERM
javac -source 8 -target 8 -Xlint:-options -d "$WORK" "$ROOT/tools/ScanGateTest.java"
java -cp "$WORK" ScanGateTest "$ROOT/app/src/main/java/com/yinetsu/studio/FloatingMenuService.java"
