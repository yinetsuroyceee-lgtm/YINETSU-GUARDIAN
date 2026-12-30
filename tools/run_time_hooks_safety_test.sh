#!/bin/sh
# Regression for invalid PT_DYNAMIC and GOT accesses from the device tombstone.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-time-hooks-safety.XXXXXX)
trap 'rm -rf "$WORK"' EXIT INT TERM
CXX=${CXX:-g++}
"$CXX" -std=c++17 -O1 -g -fPIC -pthread -fno-stack-protector \
    -I "$ROOT/tools/host-include" -I "$ROOT/app/src/main/cpp" \
    "$ROOT/tools/time_hooks_safety_test.cpp" -ldl \
    -o "$WORK/time_hooks_safety_test"
"$WORK/time_hooks_safety_test"
