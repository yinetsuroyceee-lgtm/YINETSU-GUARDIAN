# Yinetsu Guardian 5.7.7 — dex id table overflow fix

## Symptom

The patch of a large target died in the rebuild stage:

```
PATCH FAILED
Rebuilding dex (low-memory mode) failed
ExceptionInInitializerError: Unsigned short value out of range: 65670
```

The 5.7.6 diagnostics did their job: the reflection wrapper was peeled off and
the real dexlib2 error showed up instead of a bare `InvocationTargetException`.

## Root cause

Every id table of a dex (strings, types, protos, fields, methods) is addressed
with a **16 bit index**, so a table can hold at most **65536** entries
(`org.jf.dexlib2.writer.DexWriter.MAX_POOL_SIZE = 65536`). When a table grows
past that, `org.jf.dexlib2.writer.DexDataWriter.writeUshort` throws

```
org.jf.util.ExceptionWithContext: Unsigned short value out of range: %d
```

The numbers line up exactly:

| Pool | Value |
|---|---|
| Target `classes.dex` methods | 65351 |
| Yinetsu payload methods | 320 |
| Merged method table | 65671 → index 65670 written → overflow |

The patcher always merged the whole Yinetsu payload into the first dex of the
target. A target whose method table was already at 98% of the limit went over
the edge the moment the payload was added. The "low-memory mode" retry in the
screenshot was a red herring: **every** failure was retried as if it were a
memory problem, so the stage label lied and the real reason was hidden behind
a second, pointless attempt.

## Fix

1. **The payload is built on its own first** (`Building payload dex`). Its pool
   usage is read from the dex header, so the engine knows before the rebuild
   whether it can live inside the target dex.
2. **The payload only merges when it really fits.** `DexPoolStats.canAbsorb`
   compares the free room of every table of the target against the payload
   tables, with a 64 entry margin for the difference between the original table
   and the rebuilt one. A tight target keeps its own layout and the payload
   travels as its own dex file (`classesN.dex`). The platform loads every dex
   of an APK, so the agent is found exactly the same way.
3. **If the merged rebuild still overflows**, the payload is pulled out of the
   target dex and the target is rebuilt without it (`payload did not fit the
   target dex, moving it to its own dex`).
4. **A target that does not fit on its own is split.** The classes are moved
   into two halves, each half is assembled on its own and the halves become
   `classes.dex` and `classes2.dex`. The split is not guessed: the assembler
   is asked for the whole directory first and the split only happens when the
   real write failed with an id overflow.
5. **Only a memory failure is retried in low-memory mode.** Every other
   failure keeps its own stage and its own reason.
6. The error card now explains an overflow instead of showing the raw number.

## New files

| File | Purpose |
|---|---|
| `app/src/main/java/com/yinetsu/studio/patch/DexPoolStats.java` | reads the id tables of a dex header, decides if the payload fits |
| `app/src/main/java/com/yinetsu/studio/patch/DexSplitter.java` | splits a smali directory over several dex files when a rebuild does not fit |
| `tools/DexPoolTest.java` | host regression test (40 checks) |
| `tools/run_dex_pool_test.sh` | runner for the test above |
| `tools/DexOverflowRepro.java` | real end to end reproduction with the real smali |
| `tools/run_dex_overflow_repro.sh` | runner for the reproduction |
| `tools/scan_dex_pools.py` | scans APKs for dex files that do not fit the 64K limit |

## Changed files

| File | Change |
|---|---|
| `app/src/main/java/com/yinetsu/studio/patch/PatchEngine.java` | payload on its own dex, split support, retry only on memory failures |
| `app/src/main/java/com/yinetsu/studio/patch/PatchFailure.java` | `isDexPoolOverflow`, clearer overflow message |
| `app/src/main/java/com/yinetsu/studio/install/ApkInstaller.java` | build stamp 5.7.7 |
| `app/build.gradle`, `build-apk.sh` | versionCode 30, versionName 5.7.7 |

## Verification

| Check | Result |
|---|---|
| Build | PASS → `Yinetsu-Guardian-5.7.7.apk` |
| DEX POOL suite | **40/40** |
| PATCH FAILURE suite | 21/21 |
| APK PACKER suite | 13/13 |
| BANKING GUARD suite | 24/24 |
| TOOLS / STORE / TEMPLATE / GMV | 42/42 · 82/82 · 21/21 · 29/29 + 996 values |
| TIME HOOKS | install + repeat install + 4x speed + freeze/unfreeze + 30.5s jump OK |
| Real overflow reproduction | **PASS** — 66000 methods, real smali, same overflow, split into 2 dex files, all 660 classes load |
| apksigner / zipalign / badging | PASS · code 30 · `largeHeap=true` · same signer as 5.7.6 |

Real targets measured on the device:

| APK | methods | free room |
|---|---|---|
| Retro World 1.3.4 | 64050 | 1486 |
| Roblox Arceus X NEO 2.4.5 | 65089 | 447 |
| failing target | 65351 | 185 → payload (320) does not fit |

## Delivery

* APK: `/sdcard/Download/DSH-Go/Yinetsu-Guardian-5.7.7-universal-dexpool.apk`
* SHA-256: `a2d004a3203c9d8d6655b177a26908e027d2fdd2f0b3d28b2eb72172ccc4f325`
* Signer: Android Debug SHA-256 `81ecbee6…8b5` (same as 5.7.6 → in place upgrade)

## Note on the checker

`check_project` fails in this environment with the plugin internal error
`检查执行失败: session.events is not iterable` and returns no findings. The
equivalent checks were run by hand: the full build, every regression suite and
the real dex overflow reproduction above.
