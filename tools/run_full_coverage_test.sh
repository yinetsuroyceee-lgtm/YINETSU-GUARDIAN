#!/bin/sh
# Regression for unconditional page coverage and unlimited scan -> refine flow.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-full-coverage.XXXXXX)
trap 'rm -rf "$WORK"' EXIT INT TERM

ENGINE="$ROOT/app/src/main/cpp/native_engine.cpp"
for retired in kScanTimeBudgetSeconds kMaxScanRegionBytes computeResidency 'mincore('; do
    if grep -F "$retired" "$ENGINE" >/dev/null 2>&1; then
        echo "retired scanner cutoff remains: $retired" >&2
        exit 1
    fi
done
grep -F 'FULL COVERAGE  •  ALL PAGES READ' \
    "$ROOT/app/src/main/java/com/yinetsu/studio/FloatingMenuService.java" >/dev/null

CXX=${CXX:-g++}
"$CXX" -std=c++17 -O2 -pthread -fno-stack-protector \
    -I "$ROOT/tools/host-include" -I "$ROOT/app/src/main/cpp" \
    "$ROOT/tools/engine_full_coverage_test.cpp" \
    "$ROOT/app/src/main/cpp/native_engine.cpp" \
    "$ROOT/app/src/main/cpp/time_hooks.cpp" -ldl \
    -o "$WORK/engine_full_coverage_test"
"$WORK/engine_full_coverage_test"
"$CXX" -std=c++17 -O2 -pthread -fno-stack-protector \
    -I "$ROOT/tools/host-include" -I "$ROOT/app/src/main/cpp" \
    "$ROOT/tools/engine_seam_test.cpp" \
    "$ROOT/app/src/main/cpp/native_engine.cpp" \
    "$ROOT/app/src/main/cpp/time_hooks.cpp" -ldl \
    -o "$WORK/engine_seam_test"
"$WORK/engine_seam_test"
"$CXX" -std=c++17 -O2 -pthread -fno-stack-protector \
    -I "$ROOT/tools/host-include" -I "$ROOT/app/src/main/cpp" \
    "$ROOT/tools/engine_auto_unknown_test.cpp" \
    "$ROOT/app/src/main/cpp/native_engine.cpp" \
    "$ROOT/app/src/main/cpp/time_hooks.cpp" -ldl \
    -o "$WORK/engine_auto_unknown_test"
"$WORK/engine_auto_unknown_test"
"$CXX" -std=c++17 -O2 -pthread -fno-stack-protector \
    -I "$ROOT/tools/host-include" -I "$ROOT/app/src/main/cpp" \
    "$ROOT/tools/engine_cancel_clear_test.cpp" \
    "$ROOT/app/src/main/cpp/native_engine.cpp" \
    "$ROOT/app/src/main/cpp/time_hooks.cpp" -ldl \
    -o "$WORK/engine_cancel_clear_test"
"$WORK/engine_cancel_clear_test"
grep -F '"CANCEL".equals(line)' \
    "$ROOT/payload/src/com/yinetsu/inject/YinetsuAgent.java" >/dev/null
grep -F 'send(agent, "CANCEL")' \
    "$ROOT/app/src/main/java/com/yinetsu/studio/agent/AgentBridge.java" >/dev/null
echo "FULL COVERAGE SUITE OK"
