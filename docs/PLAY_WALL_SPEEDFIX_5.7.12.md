# YINETSU GUARDIAN 5.7.12 — PLAY WALL REMOVED

**versionCode 35 • versionName 5.7.12 • engine 5.4.12-speedfix**

---

## 1. The report

The patched Zombietsunami (`net.mobiogame.zombietsunami`) now installs and
starts, and then the Play Store takes over the screen:

> **Get this game from Play**
> To continue using Zombietsunami, get it on Google Play
> **[ Get game ]**

The 5.7.11 build fixed the install (`INSTALL_FAILED_MISSING_SPLIT`) and the
patch time. What is left is the licensing wall of the Play Store.

---

## 2. What the wall really is

It is **not** Play Integrity. The dex of the patched package was searched:
there is no `com.google.android.play.core.integrity` anywhere in it.

The culprit is **PAIRIP** — the Play App Integrity library, package
`com.pairip.licensecheck`, sitting in `classes2.dex` of the target:

```
com/pairip/application/Application.smali      <- wraps the Application
com/pairip/licensecheck/LicenseClient.smali   <- asks the Play Store
com/pairip/licensecheck/LicenseActivity.smali <- draws the wall
com/pairip/licensecheck/LicenseResponseHelper.smali
```

The flow, read out of the real smali:

```
LicenseClient.checkLicense(context)              (Application.attachBaseContext)
  -> performLocalInstallerCheck()                 getInstallSourceInfo() == "com.android.vending"?
  -> bindService("com.android.vending", ILicensingService)
  -> checkLicenseV2()                             the Play Store verifies the SIGNATURE
  -> processResponse(code = 2 = NOT_LICENSED)
  -> PAYWALL_INTENT out of the response Bundle
  -> startPaywallActivity(pendingIntent)          the "Get this game from Play" screen
  -> scheduleAppShutdown()                        the app is killed after 30 s
```

The Play Store refuses the package because Yinetsu signed it with its own
key. The answer is signed by Google, so it cannot be forged — but the app
does not have to obey it.

The local check was already broken by the patch itself: the patched package is
installed by the shell, not by the Play Store, and 5.7.11 only spoofed
`getInstallerPackageName()`, never the modern `getInstallSourceInfo()`.

---

## 3. The fix

### 3.1 The licensing library is taken out (`PlayWallGuard`)

New file: `app/src/main/java/com/yinetsu/studio/patch/PlayWallGuard.java`

The smali of the target is rewritten before it is assembled again, so the
library is already neutral when it runs in `attachBaseContext`:

| Method | New body | Why |
|---|---|---|
| `LicenseClient.performLocalInstallerCheck()Z` | returns `true` | "installed by the Play Store" |
| `LicenseClient.startPaywallActivity(PendingIntent)` | returns | the Play Store screen never opens |
| `LicenseClient.startErrorDialogActivity()` | returns | the error dialog never opens |
| `LicenseClient.scheduleAppShutdown()` | returns | the app is not killed after 30 s |
| `LicenseClient.handleError(LicenseCheckException)` | returns | no retry loop into the error path |
| `LicenseActivity.onStart()` | `super.onStart()` + `finish()` | safety net for unknown paths |
| `LicenseActivity.showPaywallAndCloseApp()` | returns | the paywall is never drawn |
| `LicenseActivity.showErrorDialog()` | returns | the error is never drawn |

The register count of every replacement follows the descriptor of the method,
so another version of the library with another signature is patched as well.

### 3.2 The modern install source is spoofed (`PlayStoreSpoof30`)

New file: `payload/src/com/yinetsu/inject/PlayStoreSpoof30.java`

`PackageManager.getInstallSourceInfo()` is redirected to the stub, which
answers with the installer the app really had (`com.android.vending`). Only
the target's own package is answered this way; a question about another app
still gets the real answer.

The class lives apart from `PlayStoreSpoof` because it names
`InstallSourceInfo`, a type that does not exist before Android 11 — a class
that names a missing type cannot be verified, and the identity spoof has to
survive on old devices.

### 3.3 The dex that holds the library is rebuilt

`DexScanner` now knows the license client of the Play Store
(`Lcom/pairip/licensecheck/LicenseClient;`) and marks that dex for a
rebuild, otherwise the rewrite would never reach the package.

### 3.4 The UI tells the truth

The result dialog and the floating status line report the wall:

```
The Play Store licensing wall was removed (8 guard(s) taken out):
the "Get this game from Play" screen and the shutdown that follows it do not come up.
```

---

## 4. Proof on the real target

The patched Zombietsunami from the workspace was used as the fixture:

```
guards=8 files=2
note=play wall removed • 8 guards • onStart, showPaywallAndCloseApp,
     showErrorDialog, performLocalInstallerCheck
```

The rewritten library assembles for real:

```
smali assemble -> realfix.dex (40 452 bytes)
```

and the calls that put the wall up are gone:

```
.method private performLocalInstallerCheck()Z
    .registers 2
    const/4 v0, 0x1
    return v0
.end method

.method private startPaywallActivity(Landroid/app/PendingIntent;)V
    .registers 2
    return-void
.end method
```

`DexScanner` on the real dex files:

```
classes.dex  -> launcher=false payload=false signature=true  pairip=false rebuild=true
classes2.dex -> launcher=false payload=false signature=true  pairip=true  rebuild=true
classes9.dex -> launcher=false payload=true  signature=true  pairip=false rebuild=true
```

---

## 5. Regression suites

| Suite | Result |
|---|---|
| **PLAY WALL (new)** | **31/31** + smali assembly |
| PLAY STORE SPOOF | 29/29 |
| AXML PATCH | 26/26 |
| PAYLOAD ASSEMBLY | 10/10 (48 008 B) |
| DEX SCANNER | 13/13 |
| PATCH FLOW | 10/10 |
| DEX POOL | 40/40 |
| PATCH FAILURE | 21/21 |
| DEX OVERFLOW REPRO | OK |
| APK PACKER | 13/13 |
| **BANKING GUARD** | **24/24** |
| TOOLS | 42/42 |
| STORE | 82/82 |
| TEMPLATE | 21/21 |
| GMV | 29/29 (+996) |
| TIME HOOKS | OK |

Build: `apk: done in 64s` • `aapt2 dump badging` → versionCode 35 / 5.7.12 •
signer `81ecbee6…8b5` (unchanged → the build installs over 5.7.11 in place) •
`zipalign -c -p 4` PASS.

---

## 6. What is still not fixable from a patch

- **Play Integrity / SafetyNet attestation** — Google checks the real
  signature on its own servers.
- **Google Sign-In and Play Billing** — the Play Store refuses the Yinetsu key.
- **The Play source stamp** and any native signature check.

The wall of the Play Store itself is gone. The services behind it still
answer the way Google wants them to.

---

## 7. Files

| File | What |
|---|---|
| `app/src/main/java/com/yinetsu/studio/patch/PlayWallGuard.java` | the neutralizer of the licensing library |
| `app/src/main/java/com/yinetsu/studio/patch/SignatureCallRewriter.java` | the `getInstallSourceInfo` rule |
| `app/src/main/java/com/yinetsu/studio/patch/DexScanner.java` | the PAIRIP detection |
| `app/src/main/java/com/yinetsu/studio/patch/PatchEngine.java` | the integration and the report |
| `app/src/main/java/com/yinetsu/studio/PatchActivity.java` | the notice of the result dialog |
| `app/src/main/java/com/yinetsu/studio/FloatingMenuService.java` | the status line |
| `payload/src/com/yinetsu/inject/PlayStoreSpoof30.java` | the API 30 install source stub |
| `payload/src/com/yinetsu/inject/PlayStoreSpoof.java` | the installer accessor |
| `tools/PlayWallTest.java` | the host regression test |
| `tools/run_play_wall_test.sh` | the runner of the test |
| `tools/AxmlPatchTest.java` | the real manifest check, now tolerant of an already clean package |
