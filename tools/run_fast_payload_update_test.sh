#!/bin/sh
# Structural checks for the already-patched UPDATE PAYLOAD fast path.
set -eu
ROOT=$(cd "$(dirname "$0")/.." && pwd)
ENGINE="$ROOT/app/src/main/java/com/yinetsu/studio/patch/PatchEngine.java"
MENU="$ROOT/app/src/main/java/com/yinetsu/studio/FloatingMenuService.java"
BRIDGE="$ROOT/app/src/main/java/com/yinetsu/studio/agent/AgentBridge.java"
INSTALLER="$ROOT/app/src/main/java/com/yinetsu/studio/install/ApkInstaller.java"

fail() { echo "FAST PAYLOAD UPDATE FAILED: $*" >&2; exit 1; }
grep -F 'private PatchResult executePayloadUpdate' "$ENGINE" >/dev/null || fail 'fast method missing'
grep -F 'if (scan.hasPayload) return null;' "$ENGINE" >/dev/null || fail 'mixed dex fallback missing'
grep -F 'if (oldPayload == null || rebuilt.isEmpty()) return null;' "$ENGINE" >/dev/null || fail 'eligibility fallback missing'
grep -F 'copyFile(oldOrigin, new File(payloadClasses, "inject/PlayStoreOrigin.smali"))' "$ENGINE" >/dev/null || fail 'origin preservation path is wrong'
if grep -F 'payloadClasses, "yinetsu/inject/PlayStoreOrigin.smali"' "$ENGINE" >/dev/null; then
    fail 'origin would be duplicated under com/yinetsu/yinetsu/inject'
fi
grep -F 'false, unsigned, packageName, true,' "$ENGINE" >/dev/null || fail 'raw target dex preservation is not wired'
grep -F 'packer.addOriginalEntry(baseApk, outNames.get(index))' "$ENGINE" >/dev/null || fail 'original dex stream is not reused'
grep -F '.updatePayload(source,target.packageName,target.label,' "$MENU" >/dev/null || fail 'UI still invokes full patch for updates'
grep -F 'private void restartTarget(' "$MENU" >/dev/null || fail 'fresh-process restart is missing'
grep -F 'bridge.disconnect(target.packageName)' "$MENU" >/dev/null || fail 'old agent socket is retained'
grep -F 'forceStopShizuku(FloatingMenuService.this,target.packageName)' "$MENU" >/dev/null || fail 'old process is not stopped'
grep -F 'restartTarget(selectedTarget);' "$MENU" >/dev/null || fail 'post-install path only raises the old process'
grep -F 'public void disconnect(String packageName)' "$BRIDGE" >/dev/null || fail 'engine/socket reset API is missing'
grep -F 'engineTags.remove(packageName)' "$BRIDGE" >/dev/null || fail 'cached old engine tag survives restart'
grep -F 'public static boolean forceStopShizuku(' "$INSTALLER" >/dev/null || fail 'Shizuku force-stop API is missing'
grep -F '{"am", "force-stop", packageName}' "$INSTALLER" >/dev/null || fail 'force-stop command is wrong'
# 5.8.7: the fast path also removes the play wall of a game that was patched
# before. Without this the game keeps asking the Play Store and the user
# keeps landing on "Get this game from Play".
grep -F 'fast payload update removed the play wall' "$ENGINE" >/dev/null || fail 'fast path does not remove the play wall'
grep -F 'SmaliPass.apply(' "$ENGINE" >/dev/null || fail 'the wall rewrite is not wired into the fast path'
echo "FAST PAYLOAD UPDATE CONTRACT OK"
