#!/bin/sh
# Real engine reproduction for AUTO exact -> decreased -> exact across value types.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-auto-exact-refine.XXXXXX)
trap 'rm -rf "$WORK"' EXIT INT TERM
CXX=${CXX:-g++}
"$CXX" -std=c++17 -O2 -pthread -fno-stack-protector \
    -I "$ROOT/tools/host-include" -I "$ROOT/app/src/main/cpp" \
    "$ROOT/tools/engine_auto_exact_refine_test.cpp" \
    "$ROOT/app/src/main/cpp/native_engine.cpp" \
    "$ROOT/app/src/main/cpp/time_hooks.cpp" -ldl \
    -o "$WORK/engine_auto_exact_refine_test"
"$WORK/engine_auto_exact_refine_test"
