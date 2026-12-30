# Yinetsu Guardian 5.7.14 — MEMORY scanner (GameGuardian parity) + launcher hook fix

Version: **5.7.14 / versionCode 37** (upgrades 5.7.13 / 36 in place, same debug signer).
APK: `app/build/manual/Yinetsu-Guardian-5.7.14.apk` → `/sdcard/Download/DSH-Go/YINetsu-Guardian-5.7.14.apk`.

Scope: the **MEMORY tab** of the overlay and the **patcher hook**. Nothing else was touched.
The native engine is unchanged (`5.4.12-speedfix`): every already patched game keeps working
and no re-patch of the game is needed.

---

## 1. The bug the user reported: "hindi sya ma refine pag naka group search filter"

### Root cause

`runScan()` only marked a numeric baseline for `EXACT`, `RANGE` and `UNKNOWN`:

```java
final boolean baseline=(scannerMode==0||scannerMode==1||scannerMode==3);
setRefineState(baseline, ... "NO BASELINE  •  RUN AN EXACT SCAN FIRST");
```

The native engine agrees: `numericBaseline = unknown || exact || range` (`native_engine.cpp`),
and `scanGroupRegion()` never pushes a `SnapshotEntry`, so the engine has no baseline for a
group either. After a GROUP search the refine buttons stayed dead.

### The fix (app side, no engine change)

New class `app/src/main/java/com/yinetsu/studio/ui/GgGroupRefine.java` (pure Java, host tested):

* the group is parsed with the **GameGuardian syntax** — `195;6543`, `195;6543::300` (ordered +
  group size), `195D;6543D` (per value data type: B/W/D/Q/F/E), `BAADh` (hex);
* after the scan, the app reads the window of every group and **captures the baseline of every
  member** (`capture()`), using exactly the matching rules of the engine
  (head at the hit address, the other values behind it, ordered → in order, unordered → first
  match behind the head, member inside `groupSize`);
* every GG filter is evaluated on that baseline (`survives()`):
  * `CHANGED / UNCHANGED / UP / DOWN` → **any member** of the group;
  * `= VALUE / != VALUE / RANGE` → the **first** value of the group (the one that was typed);
  * `+N / -N` → **any member** that moved by exactly N;
* the row of a group now shows the values as they are **right now** (`values()`), and the
  baseline moves with every refine (`rebase()`), so a second refine compares against the last
  moment;
* the engine's old result set is dropped after a group refine, so `LOAD MORE` cannot mix the
  groups that did not survive back into the page;
* the `WRITE`/`FREEZE` of a group row now work on the first value of the group, with the type
  of the group (before: the type was the literal string `group` and the write could not work).

Cost: one memory read per group (≤300 groups per page, the window is `width + groupSize` bytes).

---

## 2. What else the MEMORY tab got from the GameGuardian research

Source: deep search of `gameguardian.net/help/help.html`, `classgg.html`, the official forum
and the Enyby tutorials. Full inventory: `/sdcard/Download/DSH-Go/gg-memory-scanner-feature-inventory.md`.

| Feature | Status | Where |
|---|---|---|
| **Scan range** (FROM/TO hex, "More" in GG) | added — the engine already knew `from`/`to`, the card never sent it | `RANGE: OFF` row in the scanner card |
| **Group order `::` and group size `::300`** | added (engine flag `ordered` was already there) | `GgGroupRefine.parse` |
| **Per value data type in a group** (`195D;6543D`) | added (the suffix decides the type of the whole group, the chip follows) | `GgGroupRefine.parse` |
| **Hex group value** (`BAADh`) | added | `GgGroupRefine.parseNumber` |
| **Search history** (GG keeps every search) | added — 20 last searches, tap to run again | `HISTORY` chip |
| **Text prefixes** (`: ` UTF-8, `;` UTF-16LE) | added (the engine already knew the encoding) | `runScan` |
| **Pointer scan max offset** | added (was hard coded to 4096) | extra field in `PTR` mode |
| **Region letters of GG** | relabeled: Xa code app, Cd data, A anonymous, Ch C++ heap, S stack, Xs code system, J java, As ashmem | `REGIONS` row |
| **Address mask with `?` wildcards** | already there (engine `matchAddressMask`) | — |
| **Range outside `~~` and the `0~~0` wildcard** | already there (engine `outside` flag) | — |
| Group value with a range (`190~210`), `0~~0` inside a group, mixed types in one group | **refused with a clear message** — the engine cannot build a pattern for a range, a silent wrong scan is worse | `GgGroupRefine.parse` |
| Encrypted search, XOR distance (`100X8`), freeze types (MAY_INCREASE/IN_RANGE), fractional and pointer-type filters | **not implemented** — they need the native engine (fuzzy XOR is impossible in the app) | — |

---

## 3. The patch failure: "could not hook the launcher activity"

### Root causes (all three were possible, none was handled)

1. **The launcher is an `activity-alias`.** `AxmlReader.launcherActivity()` read the `name` of
   the element; an alias has no class of its own, the real activity is its `targetActivity`.
   The reader returned `null` → no hook → the patch died.
2. **The modifiers of the method did not match.** The old code looked for six literal strings
   like `.method public onCreate(Landroid/os/Bundle;)V`. A `public final onCreate`, a
   `protected onCreate` with another modifier or a class that overrides none of the six
   methods was never hooked.
3. **The class was not in the rebuilt dex files.** The hook then had nothing to work with and
   the patch died with the same message.

### The fix

* `AxmlReader`: an `activity-alias` is resolved through its `targetActivity`, a new
  `applicationClass()` reads the `Application` of the target, `qualify()` expands the relative
  names (`.MainActivity`).
* New class `app/src/main/java/com/yinetsu/studio/patch/LauncherHook.java` (pure Java, host
  tested):
  * the method is matched by its **signature**, any modifiers are allowed
    (`public final`, `protected`, …), a **static** method is never used (p0 would be an
    argument, not the object);
  * the call is put behind the `.registers`/`.locals` line **of that method only** (a method
    without a register line is skipped instead of landing in the next method);
  * the list of the methods: `onCreate(Bundle)`, `onCreate(Bundle,PersistableBundle)`,
    `attachBaseContext(Context)`, `onStart`, `onResume`, `onPostCreate`, `onNewIntent`,
    `onRestoreInstanceState`, `onWindowFocusChanged`;
  * **fallback**: when the launcher has nothing to hook, the `Application` class of the target
    is hooked (it runs before every activity);
  * the hook of an earlier patch is removed before a new one is put in (the launcher *and* the
    Application).
* `PatchEngine`: the dex that holds the launcher or the Application is **always rebuilt**
  (`DexScanner` knows the Application descriptor now), and a safety net finds the dex that
  really holds the class and disassembles it when the scanner missed it.
* The error now says **what** is missing: `could not hook the launcher activity • com.foo.Main
  Activity is not in the rebuilt dex files`.

---

## 4. Verification

| Suite | Result |
|---|---|
| `tools/run_launcher_hook_test.sh` (new) | 19/19 |
| `tools/run_group_refine_test.sh` (new) | 44/44 |
| `tools/run_axml_patch_test.sh` (+ alias fixture) | 30/30 |
| `tools/run_dex_scanner_test.sh` | 13/13 |
| `tools/run_apk_packer_test.sh` | 13/13 |
| `tools/run_dex_pool_test.sh` | 40/40 |
| `tools/run_patch_failure_test.sh` | 21/21 |
| `tools/run_patch_flow_test.sh` | 10/10 |
| `tools/run_banking_guard_test.sh` | 24/24 |
| `tools/run_play_wall_test.sh` | 31/31 |
| `tools/run_playstore_spoof_test.sh` | 29/29 |
| `tools/run_payload_assembly_test.sh` | 10/10 |

`check_project` itself fails in this environment (`检查执行失败: session.events is not iterable`,
with `simulate=false` and `simulate=true`) — the checker never reaches the project, so the host
suites above are the verification.

Build: `sh build-apk.sh` → `Yinetsu-Guardian-5.7.14.apk` (13,467,213 B),
`aapt2 dump badging` → `versionCode='37' versionName='5.7.14'`, `apksigner verify` → the same
Android Debug certificate (`81ecbee6…b898b5`) as the installed build.
