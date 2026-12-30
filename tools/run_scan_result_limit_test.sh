#!/bin/sh
# Host regression for Advanced Search -> request -> native engine result limits.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-result-limit.XXXXXX)
trap 'rm -rf "$WORK"' EXIT INT TERM

JAVAC=$(command -v javac)
for candidate in /usr/lib/jvm/java-17-openjdk-*/bin/javac; do
    [ -x "$candidate" ] && JAVAC="$candidate"
done

mkdir -p "$WORK/java"
"$JAVAC" -source 8 -target 8 -Xlint:-options -d "$WORK/java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/ui/ScanResultLimit.java" \
    "$ROOT/tools/ScanResultLimitTest.java"
java -cp "$WORK/java" ScanResultLimitTest

# The request must use the selected value instead of the old hardcoded 50000.
if grep -q 'request.put("maxResults",50000)' \
        "$ROOT/app/src/main/java/com/yinetsu/studio/FloatingMenuService.java"; then
    echo "FloatingMenuService still hardcodes maxResults=50000" >&2
    exit 1
fi
grep -q 'request.put("maxResults",maxResults)' \
    "$ROOT/app/src/main/java/com/yinetsu/studio/FloatingMenuService.java"
grep -q '"DEFAULT 50K","CUSTOM","NO LIMIT"' \
    "$ROOT/app/src/main/java/com/yinetsu/studio/FloatingMenuService.java"

CXX=${CXX:-g++}
"$CXX" -std=c++17 -O2 -pthread -fno-stack-protector \
    -I "$ROOT/tools/host-include" -I "$ROOT/app/src/main/cpp" \
    "$ROOT/tools/engine_result_limit_test.cpp" \
    "$ROOT/app/src/main/cpp/native_engine.cpp" \
    "$ROOT/app/src/main/cpp/time_hooks.cpp" -ldl \
    -o "$WORK/engine_result_limit_test"
"$WORK/engine_result_limit_test"

echo "SCAN RESULT LIMIT SUITE OK"
