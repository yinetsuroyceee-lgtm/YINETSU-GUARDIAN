# TOOLS speedhack fix — Guardian 5.7.4

Date: 2026-12-14 (Asia/Manila)

## Scope

Fix `SET SPEED FAILED` and `CLOCK FAILED` in the project source. No phone UI or
screenshots were used for this revision.

## Root causes fixed

The failure was below the Java buttons, in `app/src/main/cpp/time_hooks.cpp`:

1. **The `/proc/self/maps` parser rejected real mappings.** `START-END` was
   streamed as two integers without consuming the dash, and `major:minor` was
   also streamed as two integers without consuming the colon. Range parsing
   now treats each as one token, validates hexadecimal addresses, and retains
   the file offset.
2. **The ELF header was read from the executable segment.** Modern split
   `PT_LOAD` mappings have machine code at the `r-x` segment start. Hook
   installation now locates the readable offset-zero mapping of the same
   module (nearest preceding mapping when a path is loaded twice).
3. **Dynamic pointers could be relocated twice.** In-memory `DT_JMPREL`,
   `DT_SYMTAB` and `DT_STRTAB` can already be absolute. The parser now adds
   the load bias only to values that are still relative virtual addresses.
4. **RELA entries were guessed from their total size.** `DT_PLTREL` now selects
   `REL` or `RELA`; AArch64 relocation records are no longer misparsed.
5. **A repeated install looked like a failure.** Zero new patches after a
   verified install is now idempotent success, not `time hooks unavailable`.

The redundant `<linux/elf.h>` include was removed because it conflicts with
`<elf.h>` on a host build.

## Versions

- Guardian: `5.7.4` (`versionCode 27`)
- Injected engine: `5.4.12-speedfix`
- `AgentBridge.EXPECTED_ENGINE` and packaged `engine_version.txt` match it.

## Verification

- `OPT=-O2 sh tools/run_time_hooks_test.sh` — real forked-child GOT hook:
  install, repeat install, actual 4x `clock_gettime` scaling, freeze/unfreeze,
  and a 30.5-second jump.
- `sh tools/run_tools_test.sh` — 42/42.
- `sh tools/run_store_test.sh` — 82/82.
- `sh tools/run_template_test.sh` — 21/21.
- `sh tools/run_gmv_test.sh` — 29/29 plus 996 matching values.
- Native engine smoke, all scan modes, and scan/edit/freeze workflow suites.
- `sh build-apk.sh` — ARM64 and ARM32 native builds, Java/D8, assets, signature
  and zip alignment all passed. APK verifies with v1/v2/v3 signatures.

APK: `app/build/manual/Yinetsu-Guardian-5.7.4.apk`
SHA-256: `223fe453d0ec6978d8313c9eb917b6c7c2b3fd241ea11df9702414ecde812ef2`

A target patched with an older engine still contains that older engine. After
installing this Guardian build, re-patch the target so it receives
`5.4.12-speedfix`.
