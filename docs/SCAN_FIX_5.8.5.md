# Guardian 5.8.5 — Zero-results scan fix

**Guardian:** `5.8.5-scan-fix` / `versionCode 44`  
**Native engine:** `5.4.15-full-coverage`  
**Project:** `/sdcard/YSTUDIO`

## Reproduced causes

1. Local patched Pou APK copies contain `5.4.13-universal-ads`, while Guardian ships `5.4.15-full-coverage`.
2. `FloatingMenuService.runScan()` called `refuseStaleTarget()` before building any request. An initial SCAN on that target returned before reaching the native engine. The stale-engine check is only required for REFINE.
3. The UI default regions omitted `ca` and `da`. Values in app-native `.data` / `.bss` mappings could therefore be excluded even with a correct value and type.
4. In the GameGuardian reference image, the result labels are `F` (FLOAT) and `E` (DOUBLE). Searching a value such as `86.0` as DWORD is the wrong type; AUTO is the safest first pass.

Regression test before the fix:

```text
FAIL initial SCAN is not rejected for an old target engine
java.lang.AssertionError: initial SCAN is not rejected for an old target engine
[exit code: 1]
```

## Changes

- `runScan()` no longer rejects an initial scan because the injected target engine is old.
- `runRefine()` retains its stale-engine guard. After a stale-engine scan, the UI says `OLD ENGINE • UPDATE PAYLOAD TO REFINE`.
- Default regions are now `ca,da,an,he,st,js,as`; `sy` remains explicit opt-in.
- Guardian version is `5.8.5-scan-fix`, `versionCode 44`, so it upgrades 5.8.4 in place.
- Existing native engine, full scan/refine coverage, result limits, STOP/CLEAR, UPDATE PAYLOAD, `p1` launcher hook, and all patcher entries are retained.

## Verification

- `sh tools/run_scan_gate_test.sh` → **SCAN GATE TEST PASSED (16 checks)**.
- Full matrix: **25 / 25 host test scripts passed, exit code 0**.
- `sh build-apk.sh` → **PASS**, four ABIs, embedded engine `5.4.15-full-coverage`.
- `apksigner verify` → v1/v2/v3 **PASS**.
- `zipalign -c -p 4` → **PASS**.
- Badging → `versionCode='44'`, `versionName='5.8.5-scan-fix'`.
- Signer SHA-256 is unchanged from 5.8.4: `81ecbee6cb956ebed1803732e99a3041d9d6fab8e401bb62578d9a08f7b898b5`.
- Final APK SHA-256: `81915cd2fa5c7e3917068fedc2494272d8547ee7857371522d5d956a61a5c5bf`.

## Device flow

1. Install Guardian 5.8.5 over 5.8.4, then open the already patched Pou manually and select it in MEMORY.
2. For the reference value `86.0`, choose EXACT + AUTO (or FLOAT, then DOUBLE), enter `86.0`, and SCAN.
3. For an integer display such as `86`, EXACT + DWORD with value `86` is also a valid probe.
4. To use fast REFINE and the current full-coverage engine on a target still reporting `5.4.13`, run UPDATE PAYLOAD once, install its output, then close and reopen Pou manually. Confirm the target reports `5.4.15-full-coverage`.

## Unfinished / evidence boundary

- No device UI was launched or controlled, and no real Pou scan is claimed.
- Device confirmation remains: install 5.8.5, scan Pou manually, then run UPDATE PAYLOAD for refine/current-engine validation.
- `check_project(simulate:false)` still stops in the harness with `检查执行失败: session.events is not iterable`; manual build and the 25-script host matrix are the project verification evidence.
