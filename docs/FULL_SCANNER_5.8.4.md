# Guardian 5.8.4 — Full Coverage + Fast Payload Update

**Guardian:** `5.8.4-full-scanner` / `versionCode 43`  
**Native engine:** `5.4.15-full-coverage`  
**Project:** `/sdcard/YSTUDIO`

## Root causes fixed

1. **The old No Limit setting only changed vector capacity.** Exact/range scans still stopped at 60 seconds, direct scans excluded cold file-backed pages, and mappings over 2 GiB were skipped.
2. **Direct-read seam dedup used the candidate START.** An unknown/range/AoB/text/pointer value that straddled a 256 KiB segment could fit only in the next segment and then be discarded as already seen. The candidate END now decides ownership.
3. **No Limit was not inherited correctly.** Unknown baselines retained a 1M ceiling and refines had a separate snapshot ceiling.
4. **Long scans looked dead.** The Guardian had an absolute 180-second stream timeout and the agent emitted no progress frame when no rows matched.
5. **CLEAR only cleared the agent preview.** Native pages and the refine baseline survived.
6. **UNKNOWN rejected AUTO**, and exact QWORD rejected positive patterns above `INT64_MAX`.
7. **UPDATE PAYLOAD repeated the full target patch.** Untouched assets were inflated/deflated and the target launcher/identity/ad passes ran again.
8. **Handshake reads could wait indefinitely**, and an exited agent worker could leave the one-shot startup state stuck.

## Current scanner contract

- Every selected readable page is walked, resident or cold. The legacy `cold` key changes nothing.
- No wall-clock cutoff and no large-mapping exclusion.
- Default 50K / Custom / No Limit remain storage choices; UI/wire pages remain bounded.
- No Limit removes the unknown-baseline ceiling and is inherited by every refine.
- UNKNOWN + AUTO captures BYTE, WORD, DWORD, QWORD, FLOAT and DOUBLE with per-result type/width.
- QWORD accepts unsigned decimal, hexadecimal and negative patterns, including `0xFFFFFFFFFFFFFFFF`.
- Range, group, exact, unknown, AoB, text and pointer scans use seam-safe ownership.
- The busy SCAN button becomes **STOP SCAN**. Raw `CANCEL` bypasses the JSON scan lock and sets a cooperative native stop flag.
- `progress` frames travel at least every 250 ms, including zero-hit runs. Guardian uses an inactivity timeout.
- CLEAR empties native result pages and the refine snapshot.

## Patching improvements

### Raw original-entry preservation

`ApkPacker` indexes local ZIP headers and uses central-directory sizes, including data-descriptor entries. Untouched compressed bytes are copied directly; the packer no longer performs inflate → deflate → temporary-file work for the whole package.

Existing `META-INF/services` entries skip dex service-recovery scans. Original signing entries and target dex files are still handled by their existing rules.

### Fast UPDATE PAYLOAD

For an already patched package with exactly one payload-only dex:

1. Original target dex files are retained as raw compressed entries.
2. Only the small old payload dex is disassembled, to preserve `PlayStoreOrigin.smali` at `com/yinetsu/inject`.
3. A new payload dex is assembled with the current agent and ad switch.
4. The current native engine is injected, the APK is packed and signed.
5. The existing launcher hook, target code and manifest are preserved.

Mixed target+payload dex layouts use the full repatch path automatically. A single-flight UI guard prevents duplicate update taps from queueing another rebuild.

## Regression coverage

- `tools/run_full_coverage_test.sh`
  - A real cold file-backed page with `cold=0` is found and survives refine.
  - UNKNOWN No Limit retains **1,048,576 / 1,048,576** slots and all survivors.
  - Range, AoB, text, pointer and group values are found across direct-read seams.
  - AUTO UNKNOWN covers all six concrete types and preserves them through refine.
  - QWORD accepts maximum unsigned decimal, hexadecimal and `-1` patterns.
  - Cancellation stops an active 128 MiB range scan with `scan cancelled`.
  - CLEAR leaves zero native rows and zero baseline entries.
- `tools/run_apk_packer_test.sh`
  - Streaming packing still passes its 48 MiB / 96 MiB heap case.
  - Raw data-descriptor entries, stored native libraries, service registrations and explicitly preserved target dex all survive byte-for-byte.
- `tools/run_dex_scanner_test.sh`
  - Target dex and payload-only dex are distinguished using real assembled dex files.
- `tools/run_fast_payload_update_test.sh`
  - Verifies UI routing, mixed-dex fallback, origin destination and raw target-dex wiring.

## Verification

- Final host matrix: **24 / 24 test scripts passed, exit code 0**.
- Final Android build: **PASS**, all four ABIs; APK v1/v2/v3 signatures and zipalign **PASS**.
- APK: `/sdcard/Download/DSH-Go/Yinetsu-Guardian-5.8.4-full-scanner.apk`
- SHA-256: `f2cce4dd259c939dd5a1dea003e82ebb223f0088daef35e2e72dd0d3b7b47384`
- Signer SHA-256: `81ecbee6cb956ebed1803732e99a3041d9d6fab8e401bb62578d9a08f7b898b5` (same as 5.8.3).
- Embedded engine: `5.4.15-full-coverage`; badging: `versionCode=43`, `versionName=5.8.4-full-scanner`.

Device/Pou runtime scanning is not claimed by these host tests. No app or device UI was launched during this work.
