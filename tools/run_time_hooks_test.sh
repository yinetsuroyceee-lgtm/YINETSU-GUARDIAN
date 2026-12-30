#!/bin/sh
# Host regression test for the production speedhack/clock hook implementation.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-time-hooks.XXXXXX)
CXX=${CXX:-g++}
OPT=${OPT:--O0}

"$CXX" -std=c++17 "$OPT" -g -fPIC -shared -pthread -fno-stack-protector \
    -I "$ROOT/tools/host-include" -I "$ROOT/app/src/main/cpp" \
    "$ROOT/app/src/main/cpp/time_hooks.cpp" -ldl \
    -o "$WORK/libyinetsu_time_hooks_test.so"

"$CXX" -std=c++17 "$OPT" -g -pthread -fno-stack-protector \
    -I "$ROOT/app/src/main/cpp" "$ROOT/tools/time_hooks_test.cpp" \
    -L "$WORK" -lyinetsu_time_hooks_test -Wl,-rpath,"$WORK" -ldl \
    -o "$WORK/time_hooks_test"

"$WORK/time_hooks_test"
