# MISSING SPLIT + PATCH SPEED FIX — Yinetsu Guardian 5.7.13 (versionCode 36)

Date: 2026-12-15
Project: `/sdcard/YSTUDIO` (Guardian + Patcher, package `zenx.yinetsu.guardian`)

---

## 1. The install failure: `INSTALL_FAILED_MISSING_SPLIT`

### Symptom

The patched APK was staged to `/data/local/tmp/yinetsu_install.apk` and the package
manager refused it:

```
INSTALL FAILED MISSING SPLIT: Missing split for net.mobigame.zombietsunami
```

The dialog repeated the verdict twice and never said what to do.

### Root cause

`PatchEngine.execute()` gated the two things that make a base APK installable
behind the ANTI SPLIT switch:

| What | Old code | Effect with the switch OFF |
|---|---|---|
| Manifest rewrite (`requiredSplitTypes`, `isSplitRequired`, `uses-split`) | `if (antiSplit)` | base kept `android:requiredSplitTypes="base__abi,base__density"` |
| Merge of the native libraries of the splits | `if (antiSplit)` | base shipped without the engine of the game |

The container (XAPK/APKS/APKM) was only written for a real split source, so a
plain base APK with the switch OFF produced an artifact that the package
manager could never install: the base demanded a split and carried none of the
split libraries. `INSTALL_FAILED_MISSING_SPLIT` was guaranteed.

`aapt2 dump xmltree` on the broken output (16:51 build) confirmed it:

```
E: manifest
  A: android:requiredSplitTypes="base__abi,base__density"
  A: android:splitTypes=""
```

### Fix

1. **The manifest is always rewritten.** The rewrite is not bound to the switch
   any more: the APK that the installer opens always stands on its own.
2. **The native libraries of the splits are always merged** (only for the ABIs
   the phone can run, only the ones that are not in the base yet).
3. **The container keeps its own clean base.** When a container is written (the
   switch is off and the source really carried splits), the base inside the
   container is packed again WITHOUT the merged libraries: the same library in
   the base and in a split is installed twice and the package manager refuses
   the set.
4. **The verdict is explained.** `ApkInstaller.failureMessage()` now names the
   action ("the installed app is a split package — remove it first") and never
   prints the same line twice.

Nothing in the fix is specific to one game: the split requirement is read out
of the manifest of the target and the libraries come from whatever splits the
source or the installed package carries.

## 2. The speed: 7+ minutes → a fraction of it

### Symptom

A patch of a big Play Store game sat at 55% for seven minutes and more.

### Root cause

`DexScanner.needsRebuild()` rebuilt every dex that *mentions* a package manager
lookup:

```java
return hasLauncher || hasPayload || hasPairip || (spoofIdentity && hasSignatureLookups);
```

`hasSignatureLookups` was true for every dex that even *references*
`PackageManager.getPackageInfo` — and that is every dex of an ad SDK. The
rewrite of the identity only matters for the lookup of the **target itself**,
so four big dex files (an ad SDK, the tiktok SDK, the applovin SDK, the
androidx profile installer) were disassembled and rebuilt for nothing.

### Fix

`DexScanner` now reads the **code** of the dex (the class data items and the
instructions, no smali) and names the classes that really call the package
manager. A dex is only rebuilt for the identity when

* the call comes out of a class of the target package, or
* the dex holds the package name of the target as a literal.

If no dex of the package carries that signal, the smallest dex with a lookup is
rebuilt as a safety net, so the identity of the app stays protected.

### Measured on the real target (`net.mobigame.zombietsunami`)

| dex | size | old rule | new rule | who calls the package manager |
|---|---|---|---|---|
| classes.dex | 8.6 MB | rebuild | **skip** | androidx ProfileVerifier, adjust, applovin |
| classes2.dex | 42 KB | rebuild | rebuild | com.pairip.licensecheck.LicenseClient |
| classes3.dex | 7.9 MB | skip | skip | — |
| classes4.dex | 7.7 MB | skip | skip | — |
| classes5.dex | 7.5 MB | rebuild | **skip** | com.google.android.gms.internal.ads |
| classes6.dex | 8.7 MB | rebuild | **skip** | com.tiktok.util.SystemInfoUtil |
| classes7.dex | 8.3 MB | rebuild | **skip** | bytedance, unity3d ads, vungle |
| classes8.dex | 8.0 MB | rebuild | rebuild | the launcher (`ZombieActivity`) |
| classes9.dex | 48 KB | rebuild | rebuild | the Yinetsu payload |

```
REBUILD SET: old=41.2 MB  new=8.1 MB  (80.5% less)
```

The scan of the nine dex files costs about 1.7 seconds in total — the smali
that is not written any more is what took the minutes.

## 3. Version

* `versionName` 5.7.12 → **5.7.13**
* `versionCode` 35 → **36** (the installed build is 5.7.12/35, so the new build
  installs over it in place, same debug signer)

## 4. Regression suites

All host suites pass with the new build:

```
axml_patch         exit=0
dex_scanner        exit=0  DEX SCANNER OK 13/13
apk_packer         exit=0  APK PACKER OK 13/13
dex_pool           exit=0  DEX POOL OK 40/40
patch_failure      exit=0  PATCH FAILURE OK 21/21
patch_flow         exit=0  PATCH FLOW OK 10/10
banking_guard      exit=0  BANKING GUARD OK 24/24
play_wall          exit=0  PLAY WALL OK 31/31
playstore_spoof    exit=0  PLAY STORE SPOOF OK 29/29
payload_assembly   exit=0  PAYLOAD ASSEMBLY OK • 10/10 checks
```

APK: `app/build/manual/Yinetsu-Guardian-5.7.13.apk`
