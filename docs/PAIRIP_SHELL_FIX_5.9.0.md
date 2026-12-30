# Guardian 5.9.0 — universal PAIRIP launch restoration

**Guardian:** `5.9.0-pairip-shell-fix` / `versionCode 49`  
**Native engine:** `5.4.17-playwall-got-fix` (unchanged)  
**Project:** `/sdcard/YSTUDIO`  
**APK SHA-256:** `30c430cd5b51454545403d8e22512a4db3f1821ed7bea753a474c2116a24b5ad`  
**Signer SHA-256:** `81ecbee6cb956ebed1803732e99a3041d9d6fab8e401bb62578d9a08f7b898b5`

## Device evidence

The active Super Bino installation used Guardian 5.8.9 and already contained all
of these smali guards:

- `LicenseClient.checkLicense`, `processResponse`, paywall lambdas and
  `startLicenseActivity` were no-ops;
- `SignatureCheck.verifyIntegrity` was a no-op and
  `verifySignatureMatches` returned true;
- `LicenseActivity.onStart` finished itself;
- `StartupLauncher.launch()` still invoked the PAIRIP VM bootstrap.

Nevertheless, Android opened the Play wall. The exact installed APK was pulled
to `/sdcard/Download/DSH-Go/diagnostics/superbino-installed-20261218-095344.apk`
and decoded. This proves that neutralizing license methods alone did not remove
the protected launch components from the launch path.

A second actual sample, Zombie Catchers, exposed a newer and different launch
shape:

```text
android:name="com.pairip.vmencryption.KeyImportApplication"
android:appComponentFactory="com.pairip.vmencryption.KeyImportAppComponentFactory"
```

Its `KeyImportConstants.originalApplicationClassName` points to
`com.pairip.application.Application`, whose superclass is the real
`fi.twomenandadog.zombiecatchers.ZombieCatchersApp`. Its
`originalAppComponentFactoryClassName` is
`androidx.core.app.CoreComponentFactory`.

## Universal fix

There is no game package, game offset, VM-asset name, or game-specific constant
in production code.

1. `DexScanner` reads the manifest-active Application and the PAIRIP classes in
   every target DEX.
2. For the ordinary PAIRIP shell, it recovers the real Application from the
   shell's superclass.
3. For the VM-encryption variant, a bounded DEX `static_values` reader recovers
   `originalApplicationClassName` and
   `originalAppComponentFactoryClassName` from `KeyImportConstants`. When the
   original Application is the ordinary PAIRIP shell, its superclass is followed
   to the real game Application.
4. `AxmlPatcher` replaces the active PAIRIP Application and, when present, the
   PAIRIP `appComponentFactory`. New class-name strings are appended to the AXML
   string pool without changing any existing string index. The same pass also
   preserves all previous split-manifest fixes.
5. `CoreComponentFactory` and the real Application keep their existing
   `StartupLauncher.launch()` calls. `StartupLauncher` and `VMRunner` remain
   intact, so the protected strings still initialize and the previous Guava
   index-9 crash does not return.
6. Existing license/signature/paywall/shutdown guards remain. Direct
   `PendingIntent.send()` calls are removed throughout PAIRIP. The newer
   `KeyImportActivity` additionally finishes in `onCreate`, and its R8
   pending-intent lambda, error and close paths are neutralized.

## Real-sample verification

- Super Bino manifest/DEX test: **13/13 PASS**, including automatic recovery of
  `com.superbinogo.jungleboyadventure.BinoApplication`, idempotence, split
  preservation and AAPT2 readback.
- Zombie Catchers manifest/DEX test: **13/13 PASS**, including automatic
  recovery of `fi.twomenandadog.zombiecatchers.ZombieCatchersApp`,
  `androidx.core.app.CoreComponentFactory` and AAPT2 readback.
- Actual Zombie `KeyImportActivity`: **7/7 PASS plus smali assembly**. Both
  `PendingIntent.send` overloads are gone, `onCreate` finishes before the key
  import client starts, and the VM bootstrap is byte-for-byte intact.
- Play Wall: **47/47 PASS plus smali assembly**.
- Captured Super Bino real smali: **11/11 PASS**.
- Final full matrix including the KeyImport addition: **32/32 PASS, zero
  failures**, recorded in `logs/host-matrix-5.9.0.txt`.

## Required target rebuild

Install Guardian 5.9.0 over the existing Guardian, then run **FULL PATCH** on a
clean/original APK for each affected game. Do not use an older broken patched
APK as the source. `UPDATE PAYLOAD` alone is not the delivery path for this
manifest/smali restoration.

Actual device launch after this clean FULL PATCH remains a separate runtime
verification; the checks above are exact installed-APK, DEX, smali and platform
parser checks, not a claim that every device/game was launched.
