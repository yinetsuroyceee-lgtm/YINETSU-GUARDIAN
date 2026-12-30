# Yinetsu Guardian 5.7.6 — patch failure & memory fix

**Date:** 2026-12-14
**Version:** 5.7.6 (`versionCode 29`, upgrades over 5.7.5 / code 28, same signer)
**Engine:** 5.4.12-speedfix (unchanged)

---

## 1. The report

The Patcher showed a single useless word on every broken target:

```
PATCH FAILED
InvocationTargetException
```

The same screen appeared on large targets while ordinary apps still patched.

## 2. Root cause

`PatchEngine` calls baksmali, smali and apksig through Java reflection:

```java
Object ok = disassemble.invoke(null, dexFileObject, outDir, jobs, options);
Object ok = assemble.invoke(null, options, Collections.singletonList(...));
signer.getClass().getMethod("sign").invoke(signer);
```

`Method.invoke` wraps **every** throwable of the called library into an
`InvocationTargetException`. The old failure handler only used
`failure.getMessage()`, and that wrapper has **no message**, so the real cause
was thrown away and every different failure looked identical.

Two concrete causes were found behind that wrapper:

| Cause | Where | Effect |
|---|---|---|
| Worker threads multiplied the smali/baksmali work set | `disassemble` / `assemble` with 4 jobs | `OutOfMemoryError` on targets with a 12 MB+ dex |
| The APK writer held the raw **and** the compressed copy of every entry in RAM | `ApkPacker.copyOriginal` / `addDeflated` | >180 MB heap for a 90 MB app, killed before signing |

The banking boundary is untouched: protected apps are still refused before any
byte is disassembled.

## 3. The fix

### 3.1 Real cause is reported (new `PatchFailure`)

`app/src/main/java/com/yinetsu/studio/patch/PatchFailure.java` peels the
reflection wrapper off, walks the cause chain (bounded, so a self referencing
cause cannot loop), and produces:

* `describe()` — `OutOfMemoryError: Failed to allocate a 12582912 byte allocation`
* `userMessage(stage, failure)` — `Disassembling target dex failed …`
* `stackTrace()` — full trace for the workspace log

The failure card now names the **stage** and the **real cause** instead of
printing `InvocationTargetException`. The progress dock keeps one compact line
(`shortMessage`) while the result card shows the full text (`userMessage`).

### 3.2 Memory aware worker count

```java
private static int workerCount(long totalDexBytes) {
    if (totalDexBytes > 12 MB) return 1;
    if (totalDexBytes >  4 MB) return 2;
    return 4;
}
```

When a stage still fails, it is retried **single threaded** after
`System.gc()` with a clean output folder:

```
Disassembling target dex (low-memory mode)
Rebuilding dex (low-memory mode)
```

### 3.3 Streaming APK writer

`ApkPacker` was rewritten around a temporary file per entry:

* every payload is streamed through a 64 KB buffer,
* CRC and both sizes are calculated while the data flows,
* the archive is written by copying the temp files, never by holding them in RAM,
* the native `.so` payload stays 4096 byte aligned,
* replacing an entry still replaces it instead of duplicating it,
* `cleanup()` removes the temporary files.

### 3.4 Large heap

`android:largeHeap="true"` on the Guardian application, so the patcher gets
the bigger heap instead of the default one.

### 3.5 Bonus fixes

* The status line printed the stale `BUILD 5.4.6-motion` on a 5.7.x build.
  `ApkInstaller.buildStamp()` now reads the **real** version from the installed
  package (`v5.7.6 (29)`).
* Every failure is written to logcat (`YinetsuPatch`) and to
  `YINETSU WORKSPACE/LOGS/patch.log` with the stage, the root cause and the
  heap size.

## 4. Verification

| Check | Result |
|---|---|
| `sh build-apk.sh` | PASS — `Yinetsu-Guardian-5.7.6.apk` |
| `tools/run_patch_failure_test.sh` | PATCH FAILURE OK 18/18 |
| `tools/run_apk_packer_test.sh` | APK PACKER OK 13/13 (48 MB entry inside a 96 MB heap) |
| Real APK repack, 12 MB target | 1245/1245 entries, same order, same size, same CRC |
| Real APK repack, 92 MB target inside a 96 MB heap | 3025/3025 entries, same order, same size, same CRC |
| `tools/run_banking_guard_test.sh` | BANKING GUARD OK 24/24 |
| `tools/run_tools_test.sh` | TOOLS OK 42/42 |
| `tools/run_store_test.sh` | STORE OK 82/82 |
| `tools/run_template_test.sh` | TEMPLATE OK 21/21 |
| `tools/run_gmv_test.sh` | GMV OK 29/29, G MATCH OK 996 values |
| `OPT=-O2 tools/run_time_hooks_test.sh` | PASS |
| `apksigner verify` | PASS (same certificate as 5.7.5) |
| `zipalign -c -p 4` | PASS |
| `aapt2 dump badging` | `versionCode=29`, `versionName=5.7.6`, `largeHeap=true` |

## 5. Device check

1. Install `Yinetsu-Guardian-5.7.6-universal-memory.apk` over 5.7.5.
2. Patch a large target (for example `IDM+` or `1111`).
3. A failure now names the stage and the real cause; a memory heavy target
   retries in low-memory mode instead of dying.
4. Ordinary apps and the banking refusal keep their old behaviour.

## 6. Delivery

* APK: `/sdcard/Download/DSH-Go/Yinetsu-Guardian-5.7.6-universal-memory.apk`
* SHA-256: `c5e98e7e7cd6c0190f3f9543dc6be3b407c359c44d1ea2f5cbc97c97e1790086`
* Signer: Android Debug `81ecbee6cb956ebed1803732e99a3041d9d6fab8e401bb62578d9a08f7b898b5`
  (same certificate as 5.7.5, so Android updates it in place)

### Note on `check_project`

The project checker plugin fails before it starts with its own internal error
(`检查执行失败: session.events is not iterable`) and reports nothing about the
project. Every check it would run was executed manually instead: full build,
all eight regression suites, real APK repack equivalence for a 12 MB and a
92 MB target, signature, alignment and manifest verification.
