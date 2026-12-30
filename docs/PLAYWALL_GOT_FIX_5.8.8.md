# Guardian 5.8.8 — PAIRIP + native GOT crash fix

**Guardian:** `5.8.8-playwall-got-fix` / `versionCode 47`  
**Native engine:** `5.4.17-playwall-got-fix`  
**Project:** `/sdcard/YSTUDIO`

## Report 1 — Super Bino opens Google Play after patching

The local Super Bino package is `com.superbinogo.jungleboyadventure`. Its
Application is `com.pairip.application.Application`, whose
`attachBaseContext()` calls:

```text
VMRunner.setContext(context)
SignatureCheck.verifyIntegrity(context)
LicenseClient.checkLicense(context)
BinoApplication.attachBaseContext(context)
```

The captured package still contained the older rewrite: the package-info
lookup was redirected and `startPaywallActivity()` was a no-op, but
`verifyIntegrity()` and `checkLicense()` were intact. Those are the two active
paths to the Play wall.

### Fix

`PlayWallGuard` now covers every overload of each guarded method and all of
these PAIRIP paths:

- `LicenseClient.checkLicense` and alternate initialization/binder entries;
- response processing and synthetic R8 paywall/error lambdas;
- paywall/error activity launch and app shutdown/retry paths;
- `SignatureCheck.verifyIntegrity` and direct `verifySignatureMatches` calls;
- legacy `LicenseContentProvider.onCreate` and `StartupLauncher.launch`.

The replacement is descriptor-aware: void methods return, boolean methods
return true. Method declarations remain in place, so call-site descriptors do
not change. Existing package-info/install-source spoofing and all patcher
entries are retained.

## Report 2 — Sword of Xolan SIGSEGV in `yinetsu-agent`

Evidence: `logcat_2026-12-18_06-11-35.txt`, three equivalent crashes at
06:07, 06:08 and 06:09 on Android 13 arm64.

```text
yinetsu-agent
NativeBridge.nativeTimeSpec
MemoryEngine::timeSpec
installTimeHooks()/patchNewModules()
patch_module_got+2248
SIGSEGV / SEGV_ACCERR
```

Disassembly of BuildId `f9557150be05112b` places `patch_module_got+2248`
(`0xa10b0`) at the inlined dynamic-table `ldp`, not at the GOT write. The
implementation trusted `PT_DYNAMIC`, relocation, symbol, string-table and GOT
pointers recovered from a loaded module. A split/packed module with an
unreadable dynamic table killed the target before `patch_got_slot()` could
check the destination page.

### Fix

- Every ELF-derived read is bounded by the current `/proc/self/maps` and uses
  `process_vm_readv`; failed/racing mappings reject only that module.
- Dynamic-table size is bounded and every entry read is checked.
- Relocation, symbol and bounded symbol-name reads use the same checked path.
- GOT values are read with `process_vm_readv` and written with
  `process_vm_writev` after temporarily enabling write access on the exact
  page. The original R/W/X protection is restored.
- A malformed module no longer terminates the target or prevents later valid
  modules from being examined.

## Regression evidence

- `tools/run_play_wall_test.sh`: **41/41 + real smali assembly**.
- `tools/run_play_wall_real_app_test.sh`: **8/8** against the captured Super
  Bino PAIRIP tree, including synthetic paywall and direct signature compare.
- `tools/run_time_hooks_safety_test.sh`: **10/10**, including an unreadable
  `PT_DYNAMIC` regression fixture and read-only GOT page restoration.
- `tools/run_time_hooks_test.sh`: install, repeat install, 4x speed,
  freeze/unfreeze and 30.5-second jump **PASS**.

The full host-script matrix finished **30/30 PASS, zero failures**. Its log and
the final APK signing/alignment results are in `logs/host-matrix-5.8.8.txt` and
`logs/build-5.8.8.txt`.

Final APK SHA-256:
`dd3ce5d467711a3f686724a1605a488812e4068cfb7a0a04562f26ce1345fa3b`.
Signer SHA-256 remains `81ecbee6cb956ebed1803732e99a3041d9d6fab8e401bb62578d9a08f7b898b5`.

## Device verification still required

Install Guardian 5.8.8 over the previous Guardian, then run a full patch or
UPDATE PAYLOAD on the affected game so the target receives engine 5.4.17 and
the new PAIRIP guards. Host tests do not claim a device launch of Super Bino
or Sword of Xolan.
