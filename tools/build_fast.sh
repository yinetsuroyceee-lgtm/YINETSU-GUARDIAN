#!/bin/sh
# Runs the whole build chain incrementally and prints the time per stage.
#
#   sh tools/build_fast.sh
#
# The second run of the same tree only repackages: every step that did not
# change is skipped. That is the difference between a 20 minute cycle and a
# one minute cycle.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
STARTED=$(date +%s)

stage() {
    name=$1
    shift
    begin=$(date +%s)
    printf '\n=== %s ===\n' "$name"
    if "$@"; then
        printf '=== %s: %ss ===\n' "$name" "$(( $(date +%s) - begin ))"
    else
        printf '=== %s: FAILED after %ss ===\n' "$name" "$(( $(date +%s) - begin ))" >&2
        exit 1
    fi
}

stage payload sh "$ROOT/build-payload.sh"
stage assets  sh "$ROOT/prepare-assets.sh"
stage apk     sh "$ROOT/build-apk.sh"

printf '\n=== total: %ss ===\n' "$(( $(date +%s) - STARTED ))"
ls -l "$ROOT/app/build/manual"/Yinetsu-Guardian-*.apk 2>/dev/null || true
