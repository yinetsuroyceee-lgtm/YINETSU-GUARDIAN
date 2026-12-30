# Guardian 5.7.9 — Play Store identity, split packages, fast patching

**versionCode 32 · engine 5.4.12-speedfix · same signer as 5.7.5 → 5.7.8 (upgrade in place)**

## The two failures from the field report

### 1. The patch sat at 55% ("Rebuilding dex") for fourteen minutes

The patcher disassembled **every** dex of the target and rebuilt **every** one
of them. A Play Store game carries a handful of dex files and usually only one
of them holds the launcher activity, so nine out of ten dex files were written
back unchanged — at full smali cost, with the whole smali tree in memory.

**Fix:** `DexScanner` reads the dex tables directly (header, string ids, type
ids, method ids, class defs) and decides what has to change before a single
line of smali is written:

| Signal | Meaning | Action |
|---|---|---|
| the launcher class is defined here | the dex has to be hooked | rebuild |
| a `com/yinetsu/**` class is defined here | a payload of an earlier patch | rebuild (old payload is stripped) |
| the dex references `PackageManager.getPackageInfo` / `getInstallerPackageName` | the app checks its own identity | rebuild (only when the spoof is armed) |

Everything else is copied **byte for byte** into the patched package.

The payload also stopped being merged into the first dex: it always travels as
its own dex file now, so no dex of the target is rebuilt just to make room
for it. The stage label tells the truth: `Rebuilding 1 of 10 dex files`.

### 2. `INSTALL_FAILED_MISSING_SPLIT: Missing split for net.mobiogame.zombietsunami`

A Play Store game is not one APK: it is a base APK plus split APKs (the native
libraries live in the ABI split) and sometimes an OBB. A **monolithic** package
can never update a split install — the package manager answers with
`INSTALL_FAILED_MISSING_SPLIT`.

**Fix, three parts:**

1. **The old build is removed first.** A split install is detected
   (`ApplicationInfo.splitSourceDirs`) and forces the uninstall path even when
   the keys look compatible. The result of the removal is now checked: a
   failed `pm uninstall` is reported instead of being swallowed, because a
   failed removal is exactly what produced the mystery error.
2. **The libraries of the splits are merged into the patched base** (ANTI-SPLIT
   mode, on by default). The base of a Play game has no `lib/` at all, so the
   patched APK without this merge is an app that installs and dies.
3. **The container is understood.** XAPK, APKS (Split APKs Installer), APKM
   (APKMirror) and plain APK are all accepted by the file picker. The base is
   the one that is patched, never a split.

### ANTI-SPLIT switch

A new pill in the patcher header, next to the install mode:

| Mode | Result |
|---|---|
| **ONE APK** (default) | the patched base with the libraries of the splits merged in — one APK that installs on its own |
| **SPLIT SET** | the container is written back (XAPK/APKS/APKM) with the patched base and the splits **re-signed with the same key** (v1 off, v2/v3 on), for installers that take a whole set |

A set with two different keys is refused by the installer, so the splits are
signed with the Yinetsu key too.

## Play Store identity (carried over from 5.7.8)

A Play Store app is signed by the Play App Signing key. The rebuilt package
carries the Yinetsu key, so the app looks at itself and sees a stranger: the
checks behind the "install this from Play Store" wall trip.

* the certificate of the **installed** app is captured before anything is
  rebuilt (fallback: the certificate inside the APK, read with apksig);
* it travels into the payload as a generated `PlayStoreOrigin` class — the
  certificate is different for every app, so it cannot live in the Guardian APK;
* every `PackageManager.getPackageInfo` / `getInstallerPackageName` call of the
  target is redirected **in the smali** to `PlayStoreSpoof`, which answers with
  the original certificate and the original installer;
* the rewrite happens on the smali, so the app is already protected when it
  checks itself in `Application.onCreate`.

### What a patch cannot fix

| Check | Why |
|---|---|
| Play Integrity / SafetyNet | Google verifies the real signature on their side |
| Google Sign-In, Play Billing, Play Licensing | the allowlist lives on Google's servers |
| the Play source stamp | the stamp covers the Play signature and dies with it |
| a native signature check | the app reads and verifies the APK itself |
| resource splits | the density and language splits are not merged (the base resources are used) |

## Files

| File | Role |
|---|---|
| `app/src/main/java/com/yinetsu/studio/patch/DexScanner.java` | reads the dex tables, decides what has to be rebuilt |
| `app/src/main/java/com/yinetsu/studio/patch/SplitSet.java` | APK, XAPK, APKS, APKM: base, splits, OBB, libraries |
| `app/src/main/java/com/yinetsu/studio/patch/PlayStoreProvenance.java` | installer, splits and the original certificate |
| `app/src/main/java/com/yinetsu/studio/patch/SignatureCallRewriter.java` | redirects the signature lookups in the smali |
| `app/src/main/java/com/yinetsu/studio/patch/PatchEngine.java` | the fast flow, the anti-split merge, the container writer |
| `payload/src/com/yinetsu/inject/PlayStoreSpoof.java` | the stub that answers with the original certificate |
| `payload/src/com/yinetsu/inject/PlayStoreSpoof28.java` | the API 28+ half (SigningInfo), loaded by name so old devices are safe |
| `payload/src/com/yinetsu/inject/PlayStoreOrigin.java` | the placeholder that the patcher replaces with the real certificate |
| `tools/run_dex_scanner_test.sh` | 13 checks on the scanner |
| `tools/run_patch_flow_test.sh` | 10 checks on the whole fast flow, with real multi dex packages |
| `tools/run_playstore_spoof_test.sh` | 29 checks on the rewrite and the generated origin class |

## Verification

| Check | Result |
|---|---|
| DEX SCANNER | 13/13 |
| PATCH FLOW (real multi dex, real smali/baksmali) | 10/10 + both rebuilt dex files assembled |
| PLAY STORE SPOOF | 29/29 + origin and rewritten dex assembled |
| DEX POOL | 40/40 |
| PATCH FAILURE | 21/21 |
| APK PACKER | 13/13 |
| BANKING GUARD | 24/24 |
| TOOLS / STORE / TEMPLATE / GMV | 42/42 · 82/82 · 21/21 · 29/29 + 996 |
| build / apksigner / zipalign / badging | PASS · same signer · PASS · code 32, 5.7.9 |

`check_project` is broken in this environment (`session.events is not iterable`),
so every check above was run by hand.
