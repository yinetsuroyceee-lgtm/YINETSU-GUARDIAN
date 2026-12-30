# Guardian 5.9.1 — universal PlayStoreOrigin verifier fix

**Guardian:** `5.9.1-origin-verifier-fix` / `versionCode 50`  
**Project:** `/sdcard/YSTUDIO`

## Runtime evidence

The supplied game logcat contained this framework-generated failure while the
payload was arming its identity bridge:

```text
VerifyError: Verifier rejected class com.yinetsu.inject.PlayStoreOrigin:
certHex(): [0x4] invalid argument count (2) exceeds outsSize (1)
  at com.yinetsu.inject.PlayStoreSpoof.arm()
```

This was not a game-specific PAIRIP variant. It was in Guardian's generated
payload and could affect every target whose original certificate needed more
than one 1024-character smali string chunk.

## Root cause

`PlayStoreProvenance.stringMethod()` rebuilt long strings with:

```smali
invoke-static {v0, v1}, Ljava/lang/String;->concat(Ljava/lang/String;)Ljava/lang/String;
```

`String.concat` is an instance method. The smali assembler accepted the wrong
opcode but emitted `outs=1` for its single declared parameter. ART then saw two
registers (receiver + argument) against `outs=1` and rejected the whole origin
class. The identity spoof consequently stayed unusable.

The generator now emits `invoke-virtual`, producing `outs=2`. No target package,
game class, certificate, or game-specific branch was added.

## Regression coverage

- The long-certificate test requires instance `String.concat` and rejects the
  former static opcode.
- The assembly test now inspects the generated DEX with `dexdump`, requiring
  `certHex` to declare `outs=2` and contain the instance invocation. This closes
  the gap where smali assembly passed but ART verification failed later.
- All PAIRIP shell restoration, ordinary licensing guards, KeyImport guards,
  `StartupLauncher → VMRunner`, and existing FULL PATCH behavior remain intact.

## Verified build

- Full host matrix: **32/32 suites passed, zero failures**
  (`logs/host-matrix-5.9.1.txt`).
- Origin spoof regression: **31/31 checks passed**, plus real smali assembly
  and `dexdump` verification of `outs=2` and instance `String.concat`.
- The published APK was disassembled and its `classes.dex` contains the fixed
  generator constant; the delivery is not a stale host-only build.
- APK signature schemes v1/v2/v3 and zipalign verification passed.
- APK: `/sdcard/Download/DSH-Go/Yinetsu-Guardian-5.9.1-origin-verifier-fix.apk`
- SHA-256: `e2dbe34bbcd353e748b459d57e4237ff57130b80d7325edd32c59757d3f5c9df`
- Signer SHA-256 remains
  `81ecbee6cb956ebed1803732e99a3041d9d6fab8e401bb62578d9a08f7b898b5`.
- Production patch/payload sources contain no supplied game package or game
  Application class name.

## Required target rebuild

Install Guardian 5.9.1 over the existing installation, then run **FULL PATCH**
on a clean/original APK for each affected game. The malformed origin class lives
in the target payload, so every affected target needs a newly generated payload.
