# Guardian 5.8.9 — PAIRIP VM bootstrap crash fix

**Guardian:** `5.8.9-pairip-vm-fix` / `versionCode 48`  
**Native engine:** `5.4.17-playwall-got-fix` (unchanged)  
**Project:** `/sdcard/YSTUDIO`

## New device evidence

`logcat_2026-12-18_08-02-37.txt` contains three equivalent Super Bino crashes:

```text
java.lang.ExceptionInInitializerError
  at com.google.firebase.provider.FirebaseInitProvider.onCreate
Caused by: java.lang.NullPointerException: at index 9
  at e11.w(SourceFile:66)
  at pl3.<clinit>(SourceFile:65)
```

This is a Java static-initialization failure, not a native `timeSpec` or GOT
crash.

## Exact root cause

`pl3.<clinit>` builds a 15-element immutable set. Its temporary source array
contains the value of
`com/unity3d/services/core/network/mapper/wEL/nDfRKQNAc.HKaOCDJwckVm`.
That field has no Java `<clinit>`; PAIRIP's protected VM bootstrap initializes
it. The previous Guardian incorrectly treated `StartupLauncher.launch()` as a
paywall entry and replaced it with `return-void`.

`BinoApplication.<clinit>` and `CoreComponentFactory.<clinit>` both call
`StartupLauncher.launch()`. With the VM bootstrap removed, the static string
stays null. It is copied into destination array index 9, and Guava `e11.w()`
throws `NullPointerException("at index 9")` during Firebase initialization.

## Universal fix

`PlayWallGuard` no longer rewrites `com/pairip/StartupLauncher`. The actual
license, signature, paywall, error, shutdown and retry guards remain active.
`StartupLauncher` and `VMRunner` are runtime initialization components, not
paywall components, and must remain intact in every protected target.

There is no game package or game-specific offset in the production fix.
`tools/time_hooks_safety_test.cpp` is only a synthetic host regression fixture:
it includes the production `app/src/main/cpp/time_hooks.cpp`, creates anonymous
ELF/GOT mappings and tests malformed `PT_DYNAMIC`, checked reads/writes and
page-permission restoration. It does not select or patch games.

## Regression coverage

- `tools/run_play_wall_test.sh`: **44/44 + smali assembly PASS**. Three new
  checks prove a PAIRIP VM bootstrap remains byte-for-byte untouched.
- `tools/run_play_wall_real_app_test.sh`: **10/10 PASS** against the captured
  Super Bino smali copy. Two new checks prove `StartupLauncher.launch()` still
  invokes `VMRunner.invoke()` and the real Application still calls it.
- `tools/run_time_hooks_safety_test.sh`: **10/10 PASS**.
- Four-ABI APK build, APK v1/v2/v3 signatures and zipalign: **PASS**.

## Required target rebuild

Install Guardian 5.8.9 over the existing Guardian, then run **FULL PATCH** on a
clean/original Super Bino APK. Do not reuse the broken 5.8.8 patched output as
the source: its deleted VM bootstrap body cannot be reconstructed by simply
leaving that already-no-op method untouched. `UPDATE PAYLOAD` alone only updates
the native payload and does not regenerate the target's smali.
