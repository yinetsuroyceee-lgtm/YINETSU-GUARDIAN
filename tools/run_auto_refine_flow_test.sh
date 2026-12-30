#!/bin/sh
# The exact flow of the user on a memory that looks like a game:
# AUTO + EXACT <coins> -> change the value -> DECREASED -> EQUAL <new value>.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-auto-coin.XXXXXX)
trap 'rm -rf "$WORK"' EXIT INT TERM
CXX=${CXX:-g++}
"$CXX" -std=c++17 -O2 -pthread -fno-stack-protector \
    -I "$ROOT/tools/host-include" -I "$ROOT/app/src/main/cpp" \
    "$ROOT/tools/engine_auto_refine_flow_test.cpp" \
    "$ROOT/app/src/main/cpp/native_engine.cpp" \
    "$ROOT/app/src/main/cpp/time_hooks.cpp" -ldl \
    -o "$WORK/engine_auto_refine_flow_test"
"$WORK/engine_auto_refine_flow_test"
