# PAYLOAD ASSEMBLY FIX — Guardian 5.7.10 (versionCode 33)

**Date:** 2026-12-14
**Workspace:** `/sdcard/YSTUDIO`
**Build:** `Yinetsu-Guardian-5.7.10-universal-speed-split.apk`
**SHA-256:** `0bd4736873acfe8da9baf59c571c1d72a27499eb539264d80fad2c2327160e31`
**Signer:** Android Debug `81ecbee6cb956ebed1803732e99a3041d9d6fab8e401bb62578d9a08f7b898b5` (unchanged → in-place upgrade)

---

## 1. The report

On the phone the patcher died with:

```
PATCH FAILED
Building payload dex failed
IOException: smali failed
```

The word in the dialog is `smali`, not `small` (the pixel font of the app renders the `m` that way).

The failure was **not** in the target app. It was in the payload of the patcher itself: the payload dex could not be assembled, so no patched APK was ever produced.

## 2. Root cause

`PlayStoreProvenance.writeOriginSmali(File payloadClasses, Origin)` was called by the engine with the **payload package folder**:

```java
File payloadClasses = new File(payloadDir, "com/yinetsu");   // <payload>/com/yinetsu
PlayStoreProvenance.writeOriginSmali(payloadClasses, origin);
```

and the method appended the **whole package path** to that folder:

```java
File directory = new File(payloadClasses, "com/yinetsu/inject");   // <payload>/com/yinetsu/com/yinetsu/inject
File out = new File(directory, "PlayStoreOrigin.smali");
```

The generated class `Lcom/yinetsu/inject/PlayStoreOrigin;` therefore landed in
`com/yinetsu/com/yinetsu/inject/PlayStoreOrigin.smali`, while the placeholder of the same
class stayed in `com/yinetsu/inject/PlayStoreOrigin.smali`.

smali interns every class descriptor once. A tree that declares the same class twice is
refused as a whole — no dex is written:

```
payload/com/yinetsu/com/yinetsu/inject/PlayStoreOrigin.smali[34,18]
  Class Lcom/yinetsu/inject/PlayStoreOrigin; has already been interned
```

The engine only knew that `Smali.assemble()` returned `false`, so it reported the bare
`IOException("smali failed")`. The real cause was invisible.

**Why it hit every Play Store app:** the generated origin class is only written when the
identity has to be spoofed (`spoofIdentity`), so only Play Store builds (and any app whose
signer differs from the Yinetsu key) died. Sideloaded apps with the Yinetsu key still
patched fine.

### Reproduction (host, exact runtime path)

```
unzip assets/payload/smali.zip
writeOriginSmali(<payload>/com/yinetsu, origin)
  -> com/yinetsu/com/yinetsu/inject/PlayStoreOrigin.smali   (stray copy)
smali assemble <payload>/com/yinetsu
  -> Class Lcom/yinetsu/inject/PlayStoreOrigin; has already been interned
  -> NO DEX PRODUCED
```

With the generated class in the right folder the same tree assembles into a 48 008 byte dex.

## 3. The fix

| File | Change |
|---|---|
| `patch/PlayStoreProvenance.java` | `writeOriginSmali` now resolves the real destination (`originDirectory`): the inject folder of the com/yinetsu package, no matter whether the caller passes the package folder or the payload root. Every other copy of `PlayStoreOrigin.smali` in the tree is deleted first (`removeStrays`), so a second copy can never intern the descriptor twice. |
| `patch/SmaliTreeCheck.java` **(new)** | Reads the class descriptor of every `.smali` file in a tree and reports the descriptors that are declared more than once, with the files that carry them. No Android dependency, so the host tests use it too. |
| `patch/PatchEngine.java` | The payload tree is checked **before** smali sees it (`payload smali broken • duplicate class …`). A failed assembly now reports the reason instead of a bare `smali failed` (`smali failed • duplicate class L… • [fileA, fileB]`). `PatchResult` carries a new `identityArmed` flag: it is true only when the original certificate really travelled into the package. |
| `PatchActivity.java` | The origin notice says **NOT ARMED** when the certificate could not be carried into the package, instead of claiming the identity is covered. |

### New regression test

`tools/PayloadAssemblyTest.java` + `tools/run_payload_assembly_test.sh` walk the phone path
for real: unpack the payload asset that ships in the APK → write the captured certificate
with the same call the engine makes → check the tree → assemble it with smali 2.5.2 →
assert the dex exists. It also reproduces the 5.7.9 layout and asserts that the detector
finds it and that writing the origin again repairs it.

The old test only inspected the **text** of the generated class and wrote it to the correct
folder by hand — which is why the broken folder went unnoticed.

## 4. Verification

| Suite | Result |
|---|---|
| **PAYLOAD ASSEMBLY (new)** | **10/10** + real smali assembly (48 008 bytes) |
| PLAY STORE SPOOF | 29/29 + origin/rewritten dex |
| DEX SCANNER | 13/13 |
| PATCH FLOW | 10/10 + 2 rebuilt dex |
| DEX POOL | 40/40 |
| PATCH FAILURE | 21/21 |
| DEX OVERFLOW REPRO | OK (660 classes over 2 dex) |
| APK PACKER | 13/13 |
| BANKING GUARD | 24/24 |
| TOOLS / STORE / TEMPLATE / GMV | 42/42 · 82/82 · 21/21 · 29/29 + 996 |
| TIME HOOKS | install + repeat install + 4x speed + freeze/unfreeze + jump OK |
| build | `apk: done in 52s` |
| badging | `versionCode='33' versionName='5.7.10'` |
| apksigner | same debug signer as 5.7.5 → 5.7.9 (in-place upgrade) |
| zipalign -c -p 4 | PASS |
| classes.dex | `Lcom/yinetsu/studio/patch/SmaliTreeCheck;` and `…/PlayStoreProvenance;` present |

`check_project` still fails inside the plugin (`检查执行失败: session.events is not iterable`),
so every suite above was run manually.

## 5. What the user has to do

1. Install `Yinetsu-Guardian-5.7.10-universal-speed-split.apk` over 5.7.9 (same signer → no
   uninstall, no data loss).
2. Patch the target again. The payload dex is assembled now, so the patch reaches the install
   step.

Nothing about the banking rule changed: ordinary, system, game and storage apps stay
patchable, banking/wallet/money-transfer apps are still auto-declined offline.
