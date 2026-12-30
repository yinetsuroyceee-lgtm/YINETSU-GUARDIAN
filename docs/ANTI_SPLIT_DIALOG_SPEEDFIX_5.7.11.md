# Guardian 5.7.11 — ANTI SPLIT in the inject dialog, manifest fix, faster patch

**versionCode 34 · engine 5.4.12-speedfix · same debug signer as 5.7.5 → 5.7.10 (upgrade in place)**

## The three complaints from the field report

1. *"saka it took toooo long parin sa patch"* — the patch is still slow.
2. *"bat mo nilagay sa pinaka top yung anti split … dapat nga ANTI SPLIT option nga sya dyan sa dialog na yan hindi don sa pinaka tuktok tanggalin mo yon, saka dapat yung option `ANTI SPLIT` yung pangalan"* — the ANTI SPLIT switch belongs in the inject dialog, the header chip is gone, and the option is named **ANTI SPLIT**.
3. The install still died with `INSTALL_FAILED_MISSING_SPLIT: Missing split for com.mini.pets.cute.animal.simulator.games`.

---

## 1. The install failure: the manifest demanded the split

### Root cause (found in the patched build of the field report)

The patched APK of the field report (`Pet Simulator - Surprise Eggs com.mini.pets.cute.animal.simulator.games Yinetsu.apk`, 186 MB) carries this manifest:

```
A: android:requiredSplitTypes(0x0101064e)="base__abi" (Raw: "base__abi")
A: android:splitTypes(0x0101064f)=""
```

`android:requiredSplitTypes` is the new (Android 16 / API 36) manifest attribute that says **"this base cannot be installed alone, a split of type `base__abi` has to come with it"**. AGP puts the native libraries of the base module into such a split, so the base manifest asks for it.

The 5.7.9 build merged the native libraries of the splits into the patched base — the **content** was there — but the **manifest still demanded the split**, and the package manager reads the manifest:

```
INSTALL_FAILED_MISSING_SPLIT: Missing split for com.mini.pets.cute.animal.simulator.games
```

That is why the uninstall + reinstall was not enough: the new package was refused for exactly the same reason as the old one.

### Fix: `AxmlPatcher` (new)

`app/src/main/java/com/yinetsu/studio/patch/AxmlPatcher.java` rewrites the binary manifest (AXML) on the byte level:

| Requirement | What happens |
|---|---|
| `android:requiredSplitTypes` (manifest) | the attribute is taken out of the `<manifest>` element |
| `android:isSplitRequired` (manifest) | the attribute is taken out (the default is false) |
| `<uses-split android:name="…"/>` | the element and its end element are dropped |

How: the chunks of the binary document are walked, the attributes that are not wanted are left out of their start element, the chunk sizes and the size of the document header are fixed, and the string pool is copied untouched. No other byte of the manifest is touched.

The engine calls it only in **ANTI SPLIT** mode and writes the patched manifest into the package instead of the original one.

### Proof

`tools/AxmlPatchTest.java` + `tools/run_axml_patch_test.sh` — **26/26**:

* a fixture with all three requirements (built with aapt2) loses them and keeps package, version code, version name and launcher;
* the patch is idempotent (a second pass changes nothing);
* a manifest without requirements is not touched at all;
* **the real manifest of the field report** (`com.mini.pets.cute.animal.simulator.games`) loses `requiredSplitTypes` and keeps its package and launcher;
* aapt2 reads the patched manifest back and finds no split requirement.

---

## 2. ANTI SPLIT lives in the inject dialog now

* The header pill (`⧉ ONE APK` / `⧉ SPLIT SET`) is **removed** from the top of the patcher.
* The inject dialog carries a new option row between `OUTPUT` and the buttons:

```
ANTI SPLIT                                  [ ON ]
The patched build is one APK that installs on its own.
```

* The label is exactly **ANTI SPLIT**, the pill shows `ON` / `OFF`, the whole row is tappable and the text under it explains what the mode does (one APK that installs on its own, or the container with the re-signed split set).
* The state is the real one (`PatchEngine.antiSplit`) and the switch writes the preference before the patch starts.

---

## 3. Speed

| Change | Before | After |
|---|---|---|
| **Worker count of baksmali/smali** | one worker for every dex of the target, because the code added up *all* dex files (a 34 MB game ran with **1** worker) | the count follows the dex that is really opened: 4 workers up to 10 MB, 2 up to 16 MB, 1 above — only one dex is in memory at a time, so the size of the whole package never mattered |
| **Compression of the repack** | `Deflater.BEST_COMPRESSION` (level 9) on every entry of the target | `Deflater.BEST_SPEED` (level 1): **3.8× faster** on the 173 MB of the field report (8.4 s → 2.2 s on the host) and **+0.23 % size** — the assets of a game are already compressed |
| **The patched APK is written** | signed into the cache and then **copied** into the workspace (two full writes of 186 MB) | signed **straight into the workspace file**: one write |
| **The signature** | always v1 (JAR) + v2 + v3 — the JAR signature hashes every entry, a whole extra pass over 186 MB | the minimum SDK version of the target decides: v1 only below API 24, v2 + v3 for everything newer |
| **The install** | the APK is copied into `/data/local/tmp` first (another full write) and only then handed to `pm` | an APK over 48 MB is **streamed straight into the package manager** (`pm install -S`), no file path at all; the staged copy stays as the fallback when the stream itself breaks |
| **The error of a refused install** | the same refusal was printed twice (staged attempt + streamed attempt) | a verdict of the package manager is reported once, with the note `APK STREAMED INTO PM` |

### The native libraries of the splits

Only the ABIs this phone can run are merged now. The library of an ABI the device never uses only made the APK bigger and the install slower.

---

## 4. The honest report after the patch

The origin notice now tells what really happened:

```
SPLIT PACKAGE: 3 split APK(s) around this app.
12 native libraries were merged into the patched base, so the result is ONE apk that installs on its own.
The split requirement of the manifest was removed (requiredSplitTypes removed • 1 uses-split removed),
so the package manager no longer asks for the missing split.
```

---

## 5. Regression suites (all green)

| Suite | Result |
|---|---|
| **AXML PATCH (new)** | **26/26** + aapt2 read back |
| PAYLOAD ASSEMBLY | 10/10 + real smali assembly (48 008 B) |
| PLAY STORE SPOOF | 29/29 |
| DEX SCANNER | 13/13 |
| PATCH FLOW | 10/10 + rebuilt dex |
| DEX POOL | 40/40 |
| PATCH FAILURE | 21/21 |
| DEX OVERFLOW REPRO | OK |
| APK PACKER | 13/13 |
| **BANKING GUARD** | **24/24** |
| TOOLS / STORE / TEMPLATE / GMV | 42/42 · 82/82 · 21/21 · 29/29 (+996) |
| TIME HOOKS | OK |

Build: `apk: done in 62s` · `aapt2 dump badging` → versionCode 34 / 5.7.11 · same signer (`81ecbee6…8b5`) · `zipalign -c -p 4` PASS.

`check_project` is still broken in this environment (`session.events is not iterable`), so every suite was run by hand.
