#!/bin/sh
# Host regression test for the universal patching.
#
# The patcher used to refuse a class of apps: the banking and wallet apps.
# The refusal lived in four places (the engine, the Activity, the agent
# bridge, the catalog and the floating menu), so every one of them is checked
# here: a refusal that comes back in one place is enough to break the
# promise that EVERY app can be patched.
#
# The guard class itself stays: it still classifies an app, it is simply not
# asked for a permission anymore.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
SRC="$ROOT/app/src/main/java"
CHECKS=0

fail() { echo "UNIVERSAL PATCHING FAILED: $*" >&2; exit 1; }
ok() { CHECKS=$((CHECKS + 1)); }

# ---- no refusal marker survives in the app sources ----------------------
for marker in "BANKING BOUNDARY" "PATCH DECLINED" "TARGET DECLINED" \
              "UPDATE DECLINED" "BANKING PROTECTED" "PROTECTED\"" "refusalMessage"; do
    if grep -rn "$marker" "$SRC" >/dev/null 2>&1; then
        grep -rn "$marker" "$SRC" >&2
        fail "the refusal marker is still in the app: $marker"
    fi
    ok
done

# ---- the guard is not asked anywhere in the patch path -------------------
# Only the guard itself and the log line of the engine may name it.
HITS=$(grep -rln "BankingAppGuard" "$SRC" 2>/dev/null || true)
for file in $HITS; do
    case "$file" in
        */patch/BankingAppGuard.java) ok ;;
        *)
            # Every other file may only LOG the fact, it may not ASK.
            if grep -n "BankingAppGuard.isProtected" "$file" >/dev/null 2>&1; then
                # The call is allowed when it only feeds a log line: the lines
                # after it may not return or throw.
                BLOCK=$(grep -A 4 "BankingAppGuard.isProtected" "$file" || true)
                if printf '%s' "$BLOCK" | grep -qE "return|throw|continue"; then
                    printf '%s\n' "$BLOCK" >&2
                    fail "$file still asks the guard for a permission"
                fi
            fi
            ok
            ;;
    esac
done

# ---- the engine really patches every package ----------------------------
if grep -rn "protected target\|strict target" "$SRC/com/yinetsu/studio/patch/PatchEngine.java" \
    | grep -q "throw"; then
    fail "the engine still throws for a protected target"
fi
ok

# ---- the ad option is wired all the way down ---------------------------
if ! grep -q "REMOVE ADS" "$SRC/com/yinetsu/studio/ui/YinetsuDialogs.java"; then
    fail "the REMOVE ADS card is missing in the dialog"
fi
ok
if ! grep -q "removeAdsSwitch" "$SRC/com/yinetsu/studio/PatchActivity.java"; then
    fail "the Activity does not hand the REMOVE ADS switch to the dialog"
fi
ok
if ! grep -q "PREF_REMOVE_ADS" "$SRC/com/yinetsu/studio/patch/PatchEngine.java"; then
    fail "the engine does not read the REMOVE ADS preference"
fi
ok
if ! grep -q "ads_removed" "$SRC/com/yinetsu/studio/PatchingService.java"; then
    fail "the result of the ad removal does not survive the service"
fi
ok

# ---- the engine ships an engine for every ABI --------------------------
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
    if ! grep -q "$abi" "$ROOT/build-native.sh"; then
        fail "the native engine is not built for $abi"
    fi
    ok
done

echo "UNIVERSAL PATCHING OK $CHECKS/$CHECKS"
