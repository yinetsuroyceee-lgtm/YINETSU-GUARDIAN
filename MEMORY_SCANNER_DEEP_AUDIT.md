# YSTUDIO Memory Scanner — Deep Gap Audit
Date: 2026-12-15
Scope: MEMORY tab / memory scanner only. Lua executor is explicitly excluded.

## Source inspected
- app/src/main/java/com/yinetsu/studio/FloatingMenuService.java
- app/src/main/java/com/yinetsu/studio/ui/GgGroupRefine.java
- app/src/main/java/com/yinetsu/studio/nativebridge/NativeBridge.java
- app/src/main/cpp/native_engine.h
- app/src/main/cpp/native_engine.cpp
- app/src/main/cpp/jni_bridge.cpp
- tools/GgGroupRefineTest.java

## Existing capabilities confirmed in source
- Numeric types: BYTE, WORD, DWORD, QWORD, FLOAT, DOUBLE, XOR, AUTO.
- Initial scan modes: exact, range (including outside range), group, unknown, AoB, text, address-mask, pointer.
- Text encodings exposed by the UI/engine: UTF-8, UTF-16LE and auto selection.
- Region selection: CA, DA, AN, HE, ST, SY, JS, AS.
- Optional cold-page scan, explicit address window, XOR field for supported value scans.
- Search history, progressive result feed, result pagination and result counts.
- Baseline-based normal refinement: changed, unchanged, increased, decreased, exact, not-equal, delta up/down, current-value range.
- Group refinement has a separate Java baseline and nine existing filter conditions.
- Native engine stores the complete result set up to its configured cap and returns pages to the UI.

## Verified gaps / incomplete parity
1. Encrypted-value search: no corresponding option or implementation found in the inspected MEMORY scanner source/native spec.
2. Search-result filters: no complete UI/engine path found for combined value bounds, type selection, fractional-part and pointer-kind filters.
3. Group search limitations: GgGroupRefine.parse() explicitly rejects ranges inside group values and mixed data types; the official guide documents group ranges and per-value type suffixes.
4. Text search parity: UI exposes UTF-8/UTF-16LE/auto, but not the documented combined HEX + UTF-8 + UTF-16LE Q-style expression mode.
5. Address-mask parity: the current `addr` path filters the existing result set; confirm exact wildcard/mask semantics and whether it matches the complete official behavior before claiming full parity.
6. XOR parity: the current UI presents an XOR key field and sends a numeric `xor` field. The official guide describes a key distance (`valueXdistance`), alignment constraints and unsupported combinations. Treat this as a semantic mismatch to resolve, not as complete compatibility.
7. Additional result-filter refinements: the native engine accepts `smaller`, `bigger`, and `rangeDelta`, but the visible normal-refine condition list did not expose `rangeDelta`. `smaller`/`bigger` are baseline-relative comparisons in the native worker, not a substitute for value-bound filters.

## Implemented in this pass
- Added a distinct `CHANGE RANGE` normal-refine condition.
- It accepts a signed delta window such as `-10~10` and maps to the native `rangeDelta` mode.
- Added the same signed change-range behavior to the app-owned GROUP baseline refine path.
- Added regression coverage for positive delta inclusion, out-of-window rejection and mode mapping.

## Regression validation
- `GgGroupRefine.java` + `GgMemValues.java` + `GgGroupRefineTest.java`: javac compilation PASS.
- Group refine host tests: 47/47 PASS.
- Full Android Gradle/APK build: NOT run in this pass.
- Native C++ build and end-to-end device scan: NOT verified in this pass.

## Remaining implementation queue (Lua executor excluded)
P0 — correctness/parity:
- Define and implement encrypted-value scan semantics (do not add a cosmetic toggle).
- Implement complete result-filter pipeline: address bounds, value min/max, data-type filter, fractional filter, pointer-kind filter; keep native result and refine baseline indices synchronized.
- Extend group parser/model for mixed per-value types and range/wildcard group members, then add tests.
- Align XOR UI/input semantics with documented key-distance behavior and reject unsupported combinations clearly.
- Add combined HEX/UTF-8/UTF-16LE text expression support.

P1 — verification:
- Add host tests for each parser/filter and boundary behavior.
- Add native tests for result filters and baseline alignment.
- Verify address-mask wildcard/leading-zero behavior against the documented rules.
- Run Android build and on-device smoke tests before calling the scanner feature-complete.

## Scope guard
Lua executor, Lua scripts, and Lua API are intentionally excluded from this audit and implementation.
