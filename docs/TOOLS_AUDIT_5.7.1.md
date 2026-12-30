# Yinetsu Guardian 5.7.1 — TOOLS tab audit

Audit scope: the complete `TOOLS` tab, the Guardian bridge methods it calls,
the injected agent command handlers, the native memory block commands, and the
native time hooks. The audit was source-level; no live target was modified.

## Controls checked

| Control | Result after 5.7.1 |
|---|---|
| Speed presets | Send the selected multiplier to the package that is active at the tap. A failed request restores the last confirmed speed. |
| Speed slider | Sends the rounded two-decimal multiplier shown by the label. It no longer sends `0.99525x` while displaying `1.00x`. |
| Live speed | The panel reads the target's real speed when it opens and after a target switch. |
| Time jump | Accepts fractional seconds; the injected agent no longer truncates `30.5` to `30`. |
| Freeze clock | The toggle changes only after the target confirms the request. The panel can read the live frozen state. |
| Dump memory | The Guardian streams the target memory into a file that the Guardian owns. The target no longer needs permission to write `/sdcard`. Partial or empty dumps fail. |
| Fill memory | Validates the address range and the native 16 MiB transfer limit before writing. |
| Copy memory | The destination is explicit and the copied byte count is explicit. The old hidden fixed 4 KiB copy was removed. |
| Ping agent | Pings the currently selected package, not the package captured when the tab was first built. |
| Unfreeze all | The old misleading `FREEZE ALL` label was corrected; the action releases every frozen value. |
| Clear status | Relabelled from `CLEAR` so it cannot be mistaken for a remote reset. |

## Confirmed defects fixed

1. **Wrong-target commands** — the panel gated on the package captured at
   build time but sent commands through the bridge's active package. Every
   command now resolves one package at click time and uses that same package
   for the gate and the request.
2. **Stale live state** — the TOOLS panel now rebuilds after a target switch or
   identity clear, so speed and clock state cannot belong to the previous
   target.
3. **Fractional time loss** — the agent used `optLong`, truncating fractional
   jumps. It now uses `optDouble` end to end.
4. **False clock state** — the local toggle changed before the agent replied.
   A failed request now restores the previous state.
5. **False dump success** — an empty or partial dump could report success. The
   Guardian-side streaming dump requires the complete requested range and
   removes a partial output on failure.
6. **Broken copy size** — `copyMem` always copied 4096 bytes regardless of the
   address fields. It now carries an explicit length with a 16 MiB cap.
7. **Unsafe time-hook patching** — the GOT patch restored `PROT_READ` only,
   which could remove execute permission from a code page. It now restores the
   real page protection and refuses the slot when `mprotect` fails.
8. **Broken clock domains** — one base pair was used for every clock. Wall time
   could return seconds since boot instead of the Unix epoch. Monotonic and
   wall time now use separate bases; unrelated CPU clocks stay untouched.
9. **Silent no-op hooks** — resolved libc symbols were treated as proof that
   hooks were installed. The engine now fails honestly when no GOT slot was
   patched.
10. **Stale packaged agent** — the APK build did not always refresh the
    injected payload assets. `build-apk.sh` now runs `build-payload.sh` and
    `prepare-assets.sh` before packaging.

## Verification

- `sh build-apk.sh`: PASS
- `sh tools/run_tools_test.sh`: `TOOLS OK 42/42`
- `sh tools/run_store_test.sh`: `STORE OK 82/82`
- `sh tools/run_template_test.sh`: `TEMPLATE OK 21/21`
- `sh tools/run_gmv_test.sh`: `GMV OK 29/29`, `G MATCH OK 996 values`
- Native ARM64 and ARMv7 engines: compiled successfully
- Packaged payload verification: `clockGet`, fractional `Double.toString`,
  copy `length`, and `dump incomplete` are present in the shipped smali
- APK: `app/build/manual/Yinetsu-Guardian-5.7.1.apk`
- APK SHA-256: `eeac9b9c05e372c67b5fba0893c4407e97ece920952947bbe72c974b3cde01b7`

The native engine stamp is `5.4.9-tools`. A target patched with an older
payload must be patched again to receive the corrected agent and time hooks.
