# Yinetsu GG 5.0 — Protocol v2 + Engine Contract

Authoritative contract between three layers. Any change must update this file first.

## Layers

1. **Guardian** (`app/src/main/java/com/yinetsu/studio/...`) — UI + `AgentBridge` (TCP client).
2. **Agent** (`payload/src/com/yinetsu/inject/YinetsuAgent.java`) — runs inside the target process.
3. **Engine** (`app/src/main/cpp/native_engine.cpp`, `jni_bridge.cpp`, `NativeBridge.java`) — C++ memory engine, shipped inside the target APK.

## 1. Wire protocol v2 (JSON lines, UTF-8)

Transport is unchanged: TCP loopback (38999-39002) with `LocalSocket` fallback.
Each request/response is **one JSON object per line** (`\n` terminated).

Request envelope:

```json
{"cmd":"scan","mode":"exact","type":"dword","value":"100","limit":4096,"regions":["ca","da"]}
```

Response envelope (always `t` tagged):

```json
{"t":"begin","count":0}
{"t":"progress","total":0,"bytes":1048576}
{"t":"hits","rows":"0x7f1234\t100\tdword\n"}
{"t":"end","count":12,"bytes":12582912,"rows":"0x7f1234\t100\tdword\n"}
{"t":"err","msg":"..."}
{"t":"ok","msg":"..."}
```

**Rows are packed.** A row is `0xADDRESS\tVALUE\tTYPE` and the rows of a
frame are separated by `\n`. One JSON object per row was the slowest part of
the result stream: a page of 512 rows meant 512 JSON arrays on the agent and
512 JSON parses on the Guardian.

### Streaming and heartbeat rules (mandatory)

* `scan` and `refine` are **streams**: `begin` → zero or more `hits` → `end`.
* The `hits` frames carry the rows **while the engine is still walking the
  memory**. The panel shows them live, so the list is never empty during a
  long scan.
* The `end` frame carries `count` (the streamed rows), `total` (the real match
  count held by the engine), `bytes` (the memory that was read) and `rows`
  (the final page). The final page replaces the streamed preview.
* `begin` is a marker, **never** a terminal frame. The Guardian keeps reading
  until it sees `end` (or `err`).
* `end` is only accepted after a `begin` of the same request, so a stale
  terminal frame from an earlier, timed-out request can never end a new scan.
* `rows` is the terminal frame for `results`, `maps` and `freezes`. The
  Guardian must return that frame to the caller, never skip it.
* Any other `t` value that belongs to another command (`pong`, `ok`, `val`,
  `mem`, `info`) is ignored while a scan stream is open.
* Liveness uses an **out-of-band heartbeat**: the Guardian writes the plain
  line `PING` and the agent answers with the plain line `PONG|<pkg>|<pid>`.
  Heartbeats never enter the command inbox, so they work while a long scan
  owns the reply queue.
* `progress` is emitted at least every 250 ms, including scans with zero hits.
  Guardian treats any progress or PONG as activity and applies the timeout to
  inactivity, never to the total duration of a full-memory walk.
* Cancellation is also out-of-band: the plain line `CANCEL` calls the native
  cooperative stop flag without waiting for the scan's JSON command lock.
* Only one native scan may run per target process at a time (process-wide
  lock in the agent). A second scan request is answered with
  `{"t":"err","msg":"scan already running"}`.
* Agent-side failures are always reported as `{"t":"err","msg":"..."}`; the
  agent never swallows an exception silently.

### Row format compatibility (mandatory)

The `rows` field of `hits`, `end`, `results` and `maps` has **two** legal
shapes, and the Guardian must read both:

| shape | value | used by |
|---|---|---|
| packed | a **string** with `0xADDR\tVALUE\tTYPE` per line (`\n` separated) | protocol v2 agents (current payload) |
| legacy | a **JSON array** of `[addr,value,type]` arrays | protocol v1 agents (a target that still carries an OLD payload) |

The Guardian has to look at the **raw JSON value**, never at `optString()`:
`optString()` on a JSON array returns its JSON *text*, so the rows were
silently dropped and the panel showed **0 results** although the engine had
found matches. The same bug emptied the region list of the EDITOR tab, so the
editor never showed an address.

Rules:

* A frame whose `rows` is a JSON array marks the agent as **legacy**: the
  scanner card shows `OLD PAYLOAD • TAP UPDATE PAYLOAD FOR SPEED` and the
  status line repeats the hint. The rows still work, but the engine inside
  that payload is the slow one.
* An `info` frame without `engineTag` is an old agent as well: it reports the
  build in the `engine` field only (`"Yinetsu Native 0.3.0"`). The Guardian
  uses that field as the tag, so the stale payload is visible.

### Commands

| cmd | fields | response |
|---|---|---|
| `ping` | – | `{"t":"pong","pkg":"...","pid":123}` |
| `info` | – | `{"t":"info","pid":..,"engine":"Yinetsu Native 0.3.0","maps":..,"speed":1.0}` |
| `scan` | `mode` = exact\|range\|group\|unknown\|aob\|text\|addr\|pointer, plus mode fields | `begin` → `hits` → `end` |
| `refine` | `mode` = changed\|unchanged\|increased\|decreased\|smaller\|bigger\|delta\|rangeDelta\|exact, plus `value`/`min`/`max` | `begin` → `hits` → `end` |
| `results` | `offset`,`count` | `{"t":"rows","rows":[[addr,value,type,flags]]}` |
| `clear` | – | `ok` |
| `read` | `addr` (hex string), `width` | `{"t":"val","value":"123","type":"dword","raw":"7b000000"}` |
| `write` | `addr`,`value`,`type` | `ok` / `err` |
| `editAll` | `value`,`type` | `ok` (with `count` = addresses actually written) or `err` |
| `fill` | `addrs` (hex array), `value` or `increment`, `type` | `ok` (with `count`) or `err` |
| `revert` | – | `ok` (restores original bytes of every result) |
| `freeze` | `addr`,`value`,`type`,`intervalMs` | `ok` |
| `unfreeze` | `addr` | `ok` |
| `unfreezeAll` | – | `ok` |
| `freezes` | – | `{"t":"rows","rows":[[addr,value,type]]}` |
| `speed` | `value` (double) | `{"t":"ok","msg":"1.50","speed":1.5}` |
| `speedGet` | – | `{"t":"ok","speed":1.0}` |
| `timeJump` | `seconds` (double) | `ok` |
| `clockFreeze` | `on` (bool) | `ok` |
| `clockGet` | – | `{"t":"ok","frozen":true\|false}` |
| `audioSync` | optional `on` (bool; omit to only read) | `{"t":"ok","sync":true\|false,"modules":N}` — the sound follows the speed hack |
| `maps` | `filter` (string, matches range, path or class) | `{"t":"rows","rows":[["0x..-0x..","r-xp","/path","da"]]}` — the 4th column is the engine region class (ca, da, an, he, st, sy, js, as) |
| `mem` | `addr`,`length` | `{"t":"mem","hex":"...","ascii":"..."}` |
| `fillMem` | `from`,`to`,`byte` | `ok` |
| `copyMem` | `from`,`to`,`length` (bytes; default 4096, max 16 MiB) | `ok` |
| `dump` | `from`,`to`,`path` | `{"t":"ok","path":"..."}` |
| `neighbors` | `addr` (hex), `span` (bytes, 1..65536), `type` (byte\|word\|dword\|qword\|float\|double), `align` (1\|2\|4\|8), optional `value`,`min`,`max`,`nonZero` | `{"t":"rows","rows":"0xADDR\tVALUE\tTYPE…","total":N}` — the typed slots of one window |
| `freezeMany` | `addrs` (hex array), optional `values` (array, parallel to `addrs`), `value`,`type`,`intervalMs` | `{"t":"ok","count":N}` |

### Scan modes (field names)

* `exact` — `type`, `value` (string, decimal or `0x` hex), optional `xor` (int key)
* `range` — `type`, `min`, `max` (numbers), optional `outside` (bool)
* `group` — `type`, `values` (array of strings), `groupSize` (int, 2..65536), optional `ordered` (bool)
* `unknown` — `type` only. Collects **one candidate per value slot** (stride =
  the width of the selected type, relative to the start of the mapping) and
  stores the original bytes as the refine/revert snapshot. `auto` is rejected:
  an unknown scan needs a concrete type.

### Value baseline (what refine compares against)

`exact`, `range` and `unknown` all keep a **numeric baseline** in the engine:
the address, the value bytes captured at scan time and the original bytes for
`revert`. `refine` re-reads those addresses and compares the live value with
the captured one:

| refine mode | keeps the candidates where |
|---|---|
| `changed` | the live bytes differ from the captured bytes |
| `unchanged` | the live bytes are identical |
| `increased` / `bigger` | the live value is greater |
| `decreased` / `smaller` | the live value is smaller |
| `delta` | the value changed by exactly `value` (`+N` and `-N` of GG) |
| `rangeDelta` | the value grew by an amount inside `min..max` |
| `exact` | the live value equals `value` (the GG "= value" filter) |
| `notEqual` | the live value is NOT `value` (the GG "!= value" filter) |
| `valueRange` | the live value sits inside `min..max` (the GG "range" filter) |

A mode the engine does not know is **refused** (`unknown refine mode: <name>`)
and the baseline stays untouched, so the next refine still works. An unknown
mode used to fall through to the "changed" filter, so a typo dropped the
addresses that had NOT changed: the list looked like it refined "randomly".

The baseline **follows the survivors**: after a refine the captured values are
the live values of the survivors, so the next refine compares against them
(exactly like GG). `revert` still restores the bytes of the FIRST scan.

`group`, `aob`, `text` and `pointer` have no numeric baseline, so `refine`
after them fails with `NotFound` ("no snapshot to refine"). `addr` filters the
previous result set and keeps the baseline aligned with it.
* `aob` — `pattern` (`"DF 59 ?? 5F 00"`, `??` = wildcard byte)
* `text` — `text`, `encoding` = `utf8`\|`utf16le`\|`auto`
* `addr` — `address` (`"12??"`), `mask` (`"FFF"`)
* `pointer` — `targets` (hex address array), `maxOffset`, `width` (4 or 8)

### Data types

`byte` (1), `word` (2), `dword` (4), `qword` (8), `float` (4, IEEE-754), `double` (8, IEEE-754),
`xor` (4, value XOR key), `auto` (all integer widths + float + double).

### Regions (bit mask, sent as array of names)

`ca` app code (r-xp inside the target APK), `da` app data (rw- inside the target APK),
`an` anonymous, `he` heap, `st` stack, `sy` system/other, `js` java/ART,
`ex` exclude-list variant of `an` (anonymous but not heap).

Default region set when `regions` is absent: `ca,da,an,he,st,js,as` (system maps excluded).
The Guardian UI sends its own selection and it changed with 5.4.3: the default is
now `an,he,st,js,as` (GameGuardian style: anonymous, heap, stack, java, ashmem).
`ca` and `da` are the clean file-backed mappings of the APK: they hold code and
resources, not the game state, and they are the only mappings that can cost
seconds of storage I/O. They stay one tap away in the REGIONS row, but they are
no longer walked by default (see §12).

Classification rules (engine):

* `he` = `[heap]`, `st` = `[stack]`.
* `js` = `.dex/.oat/.vdex/.odex` images, ART spaces (`[anon:dalvik…]`) and the
  ART JIT cache (`/memfd:jit-cache`).
* `ca` / `da` = mappings of the target APK, its extracted libraries and its own
  data directories (`/data/app`, `/data/user/0/<pkg>`, `/data/data/<pkg>`),
  split by the executable bit.
* `an` = other anonymous mappings, `as` = ashmem, `sy` = everything else.

## 2. Engine JNI surface (`NativeBridge.java`)

All new entry points are spec-string based so the JNI surface stays small and stable.

```java
public static String[] nativeScanSpec(int pid, String spec, long limit);
public static String[] nativeRefineSpec(int pid, String spec);
public static String nativeEditSpec(int pid, String spec);
public static String nativeBlockSpec(int pid, String spec);
public static String nativeTimeSpec(String spec);
public static long nativeLastScanBytes();
public static long nativeLastResultCount();
public static String nativeLastError();
```

`spec` is a `;` separated `key=value` list (values never contain `;`).
Keys: `mode`, `type`, `value`, `min`, `max`, `outside`, `values` (comma separated),
`groupSize`, `ordered`, `pattern`, `text`, `encoding`, `address`, `mask`, `targets`,
`maxOffset`, `width`, `addrs`, `increment`, `from`, `to`, `byte`, `path`, `seconds`,
`on`, `xor`, `regions` (comma separated region names), `baseline`.

Extra scan keys:

* `from` / `to` — optional address window. Only the mappings inside
  `from..to` are scanned. Use it to scan one module or one heap block.
* `baseline` — how many slots an unknown scan keeps for refine/revert
  (default 200000, min 1024, max 1000000).
* `maxResults` — how many matches a scan keeps in the engine (default 50000,
  custom values start at 1). `maxResults=0` is the explicit unlimited mode.
  The walk stops when a finite cap is hit.
* `limit` — how many rows are **returned** to the caller. It never stops the
  walk: the engine keeps every match it found, the caller gets the first page.
  On a refine the same key caps the streamed survivors (default 4096).

Return values:

* `nativeScanSpec` / `nativeRefineSpec` — ONE string with the packed rows
  (`"0xADDR\tVALUE\tTYPE"` per line). A failed call returns `null`; the
  reason is then readable through `nativeLastError()` (empty string after a
  successful call).
* `nativeScanProgress` — `"rows\ttotal\tbytes\tdone\terror"`: the live
  state of the running scan.
* `nativeLiveRows(offset, max)` — the packed rows the running scan found after
  `offset`. This is what feeds the progressive result stream.
* `nativeScanReset` — empties the live feed before a new run.
* `nativeMapList` / `nativeMapClasses` — ONE packed string with the mappings
  (`"start-end\tperms\tpath[\tclass]"` per line).
* `nativeLastResultCount` — the total number of matches the engine holds after
  the last scan or refine. The rows are only the first page, so this is the
  real count of the result set. The agent forwards it as `total` in the `end`
  frame and the Guardian shows it in the status line.
* `nativeEditSpec` — `"OK|<count>"` or `"ERR|<message>"`.
* `nativeBlockSpec` — `"OK|<detail>"` or `"ERR|<message>"`.
* `nativeTimeSpec` — `"OK|<speed>"` or `"ERR|<message>"`.

### Engine rules

* The `/proc/<pid>/maps` line holds the range as ONE token (`START-END`), so the
  range must be split on the dash and parsed as strict hex. Reading it with a
  stream (`>> start >> end`) parses the second half as a negative number and
  produces a mapping that spans exabytes — the scan then walks a fake address
  range and never finishes. `readMaps()` uses `parseMapAddress()` for this.
* A mapping bigger than 2 GiB is treated as a reservation and is skipped by
  the scanner (it is still listed by `maps`). The cap is a 64 bit constant so
  the 32 bit ABIs (armeabi-v7a, x86) keep the same behaviour.
* Always validate addresses against `/proc/<pid>/maps` before read/write.
* Writes always go through `process_vm_writev`.
* **The agent lives inside the target**, so the scanner reads the memory of the
  target **directly** instead of copying it out with `process_vm_readv`. The
  copy was the single biggest cost of a scan (one kernel round trip per
  chunk). A fault guard (SIGSEGV/SIGBUS with a `sigsetjmp` jump) skips a page
  that is unmapped while the scan runs; every other fault is handed to the
  handler of the game, so a real crash is never swallowed.
* Reads of **another** process still go through `process_vm_readv`.
* **Every readable selected page is walked, resident or cold** (see §12).
  There is no `mincore()` exclusion, 60-second cutoff, or >2 GiB mapping skip.
  Cold file pages can cost real storage I/O, so a full walk may take longer;
  it must never silently drop the target value.
* Scans read in 1 MiB chunks with a carry-over window of `maxValueWidth - 1`
  bytes, so a value or AoB pattern that crosses a chunk border is still found.
  A short `process_vm_readv` advances by the number of bytes actually moved.
* Every write is verified with a read-back of up to 64 KiB. A write that did
  not land is reported as `WriteFailed`, never as success.
* Fuzzy/unknown scans keep a snapshot (address + original bytes) in the engine so
  `refine` can compare later without shipping the whole list to the Guardian app.
  The visible list is capped (20000 rows) but the baseline keeps growing until
  `baseline` slots are stored, so refine still sees the whole scanned range.
* **Exact and range scans keep a value baseline too** (one entry per match:
  address, captured bytes, original bytes, type, xor key). That is what makes
  `CHANGED / SAME / UP / DOWN / NEW VALUE` work after a normal scan — the
  engine re-reads those addresses and compares the live value with the one
  captured by the scan. `group`, `aob`, `text` and `pointer` have no numeric
  baseline, so refine after them fails with `NotFound`.
* The result list and the refine working set stay **index aligned**, so `revert`
  can restore the bytes captured by the FIRST scan for the current results.
  The `original` bytes are never overwritten by a refine pass.
* `refine` reads the snapshot in contiguous batches (one `process_vm_readv` per
  run of nearby candidates) instead of one syscall per candidate.
* The scanner has **no wall-clock cutoff**. `CANCEL` is an out-of-band request
  that cooperatively stops a running scan/refine while PING and progress frames
  keep the connection alive. Partial results are labelled `scan cancelled` or
  `refine cancelled`; `clearResults` clears native rows and the refine baseline.
* UNKNOWN accepts `type=auto` and captures byte/word/dword/qword/float/double
  candidates. Exact QWORD accepts decimal/hex patterns through
  `18446744073709551615` / `0xFFFFFFFFFFFFFFFF` as well as negative values.
* A normal scan replaces the baseline; `refine` without a baseline fails
  with `NotFound` ("no snapshot to refine"), and `revert` without a baseline
  fails with `"ERR|no snapshot to revert"` instead of restoring stale bytes.
* `fill` adds `increment` to the current value of each address.
* Background threads use `pthread_create` (never `std::thread`).

## 3. Time hooks (`app/src/main/cpp/time_hooks.{h,cpp}`)

```cpp
namespace yinetsu {
bool installTimeHooks();      // interpose clock_gettime/clock_gettime64/gettimeofday/time
void setTimeScale(double);    // 1.0 = normal, 0.05 = 20x slow, 2.0 = 2x fast
double timeScale();
void jumpTime(double seconds);
void freezeClock(bool on);
bool clockFrozen();
void setAudioSync(bool on);   // true: the sound follows the speed hack
bool audioSync();
int audioClockModules();      // dedicated audio libraries that were hooked
}
```

Implementation notes: hook through GOT/PLT patching of every module in
`/proc/self/maps` plus `dlopen` interposition with `RTLD_GLOBAL`. Monotonic and
wall-clock time use separate base pairs: `CLOCK_REALTIME` / `time()` keep the
Unix epoch while `CLOCK_MONOTONIC` keeps monotonic semantics. A GOT page keeps
its original protection flags after the write, so patching never removes
`PROT_EXEC` from a code page. Both bases are rebased on every scale change so
time never runs backwards. `jumpTime` only moves forward and accepts a
fractional number of seconds.

### 3.1 The clock rules the crash logcat forced (5.7.2)

The 5.4.9 engine killed the target with `SIGABRT`:
`clock_gettime(CLOCK_MONOTONIC) failed` inside
`std::chrono::steady_clock::now()`. The rules are now mandatory:

* **Never trust `dlsym(RTLD_NEXT)` for a libc symbol.** It follows the global
  load order and can resolve to an interposed shim or to nothing. The genuine
  entry point comes from an explicit `dlopen("libc.so")` handle; `RTLD_NEXT`
  is only the fallback.
* **The real time comes from `syscall(SYS_clock_gettime)`.** A syscall is the
  kernel entry point: it is never routed through the PLT, so the hook cannot
  influence its own base.
* **A scaled clock never reports a failure.** `clock_gettime`,
  `clock_gettime64`, `gettimeofday` and `time` answer with a valid timestamp
  even when the real libc call failed.
* **The engine never calls the hooked symbol.** `MemoryEngine` times itself
  with `steadyNow()` (syscall based). `std::chrono::steady_clock::now()`
  throws `std::system_error` when `clock_gettime` fails, and an exception
  that leaves a JNI function calls `std::terminate` and kills the target.
* **The runtime, the C library and the engine itself are never patched.**
  Only the game modules are, and the engine skips `libyinetsu_native.so` so it
  can never call the hook it installed.
* **Every JNI entry point catches native exceptions.** A failure becomes an
  error response; the target keeps running.
* **The sound follows the speed hack.** The mixer reads the same libc clocks
  as the game logic, so a scaled clock speeds the sound up as well. A
  dedicated audio library (FMOD, OpenAL, Oboe, ...) gets its own hook variant
  and can be put back on the real clock with `setAudioSync(false)`. Unity
  keeps its mixer inside `libunity.so`, which also carries the main loop, so
  that one is never unscaled.

## 4. Guardian `AgentBridge` API (used by the Guardian UI layer)

```java
public static final class Hit { public final long address; public final String value; public final String type; }
public static final class ScanResult {
    public final List<Hit> hits;    // the streamed page (first `limit` rows)
    public final long bytes;       // bytes scanned
    public final boolean ok;
    public final String error;
    public final long total;       // the real match count held by the engine
    public long matchCount();      // total when known, else hits.size()
}

public ScanResult search(String mode, String type, String value, int limit, String[] regions, long timeoutMs);
public ScanResult refine(String mode, String type, String value, long timeoutMs);
public List<Hit> results(int offset, int count);
public boolean clearResults();
public boolean writeValue(long address, String value, String type);
public String writeValueMessage(long address, String value, String type);   // "" on success
public boolean editAll(String value, String type);
public String editAllMessage(String value, String type);
public boolean fill(long[] addresses, String value, String increment, String type);
public String fillMessage(long[] addresses, String value, String increment, String type);
public boolean revert();
public String revertMessage();
public boolean freeze(long address, String value, String type, int intervalMs);
public String freezeMessage(long address, String value, String type, int intervalMs);
public boolean unfreeze(long address);
public boolean unfreezeAll();
public List<Hit> freezes();
public boolean setSpeed(double multiplier);
public double getSpeed();
public boolean jumpTime(double seconds);
public boolean freezeClock(boolean on);
public int clockState();                 // 1=frozen, 0=running, -1=unknown
public String[] memoryMaps(String filter);
public byte[] readBlock(long address, int length);
public boolean writeBlock(long address, byte[] data);
public boolean fillMemory(long from, long to, int byteValue);
public boolean copyMemory(long from, long to, int length);
public String dumpMemory(long from, long to, String path);
public boolean isConnected(String packageName);
public boolean ping(String packageName, long timeoutMs);
```

## 5. Guardian UI rules (v5.3)

* Tabs: `HOME | MEMORY | LISTS | EDITOR | TOOLS | SETTINGS | SYSTEM`.
* **Tabs are never squeezed.** The strip is a `HorizontalScrollView`: every label is
  drawn at its full size (`10.5sp`, no ellipsis, no auto-shrink) and the strip
  scrolls sideways. The active tab is scrolled into view on every switch.
* The `≡` button on the right of the strip opens the **all-tabs sheet** (cards
  with title + one line description) so every tab is reachable without scrolling.
* Chip rows (`DATA TYPE`, `SEARCH MODE`, refine, regions) use `ui/FlowLayout`:
  chips wrap onto the next line and keep a readable size instead of being
  squeezed into eight narrow columns.
* `MEMORY` stays the scanner. The target picker is **only** the header icon.
* Scanner options: one value field + one optional extra field, driven by
  `syncScannerFields()` (mode + data type). `XOR` data type asks for an XOR key,
  `ADDR` asks for a mask, `GROUP` asks for the group size.
* `REGIONS` filter (CA/DA/AN/HE/ST/SY/JS/AS) is folded by default and is sent to
  the engine as the `regions` array; the default set is `ca,da,an,he,st,js,as`.
* **Refine row** (CHANGED / SAME / UP / DOWN) appears after an
  EXACT, RANGE or UNKNOWN scan — the three modes that keep a numeric baseline.
  A second row holds the **value filters** (= VALUE, != VALUE, +N, -N, RANGE):
  they read the VALUE field of the scanner card, exactly like GG reads the
  value box of its refine dialog. `CLEAR` hides the row again.
* **The refine NEVER walks the memory again.** It re-reads the candidates of
  the last scan, compares them with the values that were captured there and
  keeps the survivors. The list of the panel is swapped with the survivors in
  ONE frame: the addresses that do not match disappear at once and the ones
  that match never blink away and come back.
* **One lane per job.** The scans and the refines own the engine worker, the
  edits own the write worker, the heartbeat owns its own worker and the
  catalog load owns its own. A liveness ping that waits three seconds for a
  dead target must never sit in the queue of a refine (that queue was the
  "the refine takes forever" bug: the engine needed 26 ms, the queue added the
  seconds).
* **The engine stamp is asked FRESH before a refine.** An old engine answers a
  refine with a FULL re-scan, so the run is refused with "TAP UPDATE PAYLOAD"
  instead of burning a minute.
* The status line shows the **real** match count from the engine, not just the
  streamed page, and the result list adds a "+N MORE IN THE ENGINE" line.
* While the engine works, the status line shows a **live elapsed timer**
  (`SCANNING • 3s`), so a long run never looks like a frozen app.
* Only **512 rows** are streamed to the panel (the list draws 60). The engine
  keeps every match, so refine, edit all and revert still work on the full set.
* `FILL +1` without a selection fills **every stored result** in the engine
  (an empty address list means "all results"), not only the visible page.
* **No stock Android dialogs and no `android.app.Dialog` from the service.**
  A Service owns no window token, so `Dialog.show()` died with
  `BadTokenException: token null is not valid`. Every card opened by the
  scanner (value prompt, write result, edit all result) is hosted by
  `ui/OverlayCard` in a `TYPE_APPLICATION_OVERLAY` window instead.
* The editor region list is **paged** (120 rows per page, `LOAD MORE REGIONS`
  fetches the next one), because a game can map thousands of regions and one
  view per region froze the panel. The refresh runs on the worker thread: the
  bridge call blocks and must never run on the UI thread.
* The editor worker pool is **re-created on demand**. The panel is detached
  from the window when the user leaves the tab, so a pool that is shut down
  on the detach must not be used again: `execute()` on a terminated pool
  throws `RejectedExecutionException` on the UI thread and kills the whole
  Guardian app (`FATAL EXCEPTION ... GgEditorPanel`). Every submit is guarded
  and the pool is rebuilt when it was shut down.
* Header icon swaps to the target icon/name while the agent is alive, back to YG when it dies.
* No stock Android dialogs — custom animated panels only.
* MEMORY tab owns keyboard focus (`FOCUS_AFTER_DESCENDANTS`); other tabs block descendants.

## 5.1 Engine performance rules (v5.3)

* The scanner walks a region in **1 MB chunks** and keeps only the last
  `maxMatchWidth - 1` bytes as an overlap, so a value that straddles a chunk
  border is still found (it was lost before the overlap was fixed).
* **Every exact search uses `memchr`, not only the single integer type.**
  The old rule was "one integer type only", so `FLOAT`, `DOUBLE` and `AUTO`
  fell back to a comparison per byte (and `AUTO` did SIX comparisons per
  byte). That is the "the scan is fast until I pick a data type" bug:
  selecting `FLOAT` or `AUTO` made a full game walk take tens of seconds.
  The rule now is:
  * every type gets a **needle** (the little endian bytes of the value, or
    the IEEE-754 bytes for `float`/`double`),
  * every needle gets an **anchor byte** (the lowest byte for the integer
    types, the lowest mantissa byte for `float`/`double`),
  * the needles are grouped by their anchor byte and every group is walked
    with its own `memchr` pass over the block,
  * the groups are merged by address, so the rows of a worker stay sorted
    (the k-way merge needs that),
  * only the positions the anchor points at are compared.
* A needle is only built when the searched value can actually fit the type:
  `1000` never matches a `BYTE`, and a value that does not fit the signed
  range of the type is not looked for. `AUTO` therefore searches every width
  that can hold the value.
* **A negative value is searched as a signed value** (`-5` finds `FB FF FF
  FF` as a `DWORD`). The old code parsed `-5` with `strtoull`, which wrapped
  it to a huge unsigned value, so a negative search found nothing.
* The live feed is published in **batches**: one lock per batch instead of
  one lock per hit. Fifty thousand hits took fifty thousand locks, and the
  eight workers fought over that one lock.
* The display string of a match is built with a manual integer conversion, not
  `std::ostringstream` — and only for the rows that really travel over the
  wire. A scan keeps the raw bytes of every match and formats the page that
  is returned, so 50000 hits no longer cost 50000 string allocations.
* The scan runs on **several worker threads** (`pthread_create`, one core is
  left to the game). The work items are the pieces of the mappings (8 MB
  each) and every worker keeps its own buffer, so the walk is CPU bound and
  scales with the cores of the phone.
* The workers hand their rows back through a k-way merge, so the result list
  stays sorted by address without sorting tens of thousands of rows. A
  multi-needle search walks one anchor group after the other, so the rows of
  a worker are merged **by address** before the k-way merge (the hits and the
  baseline entries travel together, they stay index aligned).
* The **freeze** of a value rewrites it every **8 ms** (the old code waited
  80 ms). A game that writes the value again every frame wins that race with
  an 80 ms freeze, so the frozen value was never visible. The freeze writes
  the value **immediately** when it is created, so the panel shows the change
  at once.
* `editAll` writes every result with **its own type** (byte, word, dword,
  qword, float, double and the XOR key of that result), not with the type
  that happens to be selected in the panel. An `AUTO` scan mixes all widths,
  and writing them all with one width corrupts the memory of the game.
* The answer of `editAll` / `fill` carries the number of addresses that were
  **really written**. The panel shows that number, so "0 of 50000" is never
  reported as "all results edited".
* The **unknown** search steps over the value slots instead of walking every
  byte, and the **refine** skips the value decoding for `changed` / `unchanged`.
* `/proc/<pid>/maps` is parsed **once per second** and cached: the editor
  reads a block of memory on every tap and the process list touches every
  process.
* Bulk writes (`editAll`, `fill`, `revert`) parse `/proc/<pid>/maps` **once**
  and write with one `process_vm_writev` call per **1024 remote iovecs**, so
  50000 results need 49 syscalls instead of 150000 (write + verify read +
  map parse per target).
* Host benchmark (`tools/engine_bench.cpp`, 256 MB exact dword scan and a
  50000 target edit all). The "v5.3" column is the release before this
  rework, the "now" column is the direct + parallel scanner:

| case | v5.3 | now |
|---|---|---|
| scan throughput (256 MB) | 257–284 ms (900–1000 MB/s) | 42–51 ms (5000–6300 MB/s) |
| dense match set (50000) | 52–55 ms | 47–52 ms |
| refine pass | 15 ms | 9 ms |
| edit all (50000 targets) | 39–41 ms | 40–42 ms |

* `tools/engine_smoke_test.cpp` and `tools/engine_modes_test.cpp` check the
  engine on the host: every scan mode (exact, float, unknown, group, AoB,
  text, pointer, range, XOR), the chunk border, the refine, the revert and
  the write verification.

## 5.2 The engine lives inside the GAME (v5.4)

The optimizations above are in `libyinetsu_native.so`, and that library is
shipped **inside the patched target**, not inside the Guardian app. A Guardian
app that is updated while the patched game keeps its old payload therefore
runs the old engine: everything looks the same and nothing gets faster.

Three rules prevent that from happening silently:

* **Engine stamp.** The engine exports its build (`5.4.0-fast`) through
  `NativeBridge.buildInfo()`. The agent sends it in the `info` frame
  (`engineTag`), the Guardian app compares it with `AgentBridge.EXPECTED_ENGINE`
  and the scanner card shows `ENGINE 5.4.0-fast • FAST SCANNER READY` or
  `ENGINE <old> • OLD PAYLOAD — TAP UPDATE PAYLOAD`.
* **UPDATE PAYLOAD.** The scanner card can rebuild the target in place: the
  installed APK is disassembled, the previous payload (`com/yinetsu/inject`,
  `com/yinetsu/studio`) and the old launcher hook are removed, the current
  payload is injected again and the package is signed with the same key.
  `smali` would refuse duplicate classes, so the strip step is mandatory.
  When the installed build carries an older key, the app says so and removes
  the old build first (Android refuses an update with a different signature).
* **Stable signing key.** `prepare-assets.sh` keeps
  `app/src/main/assets/signing/yinetsu.p12` instead of generating a new key on
  every build. A new key per build made every patched APK a different app, so
  an update could never be installed over the previous build.

### Telemetry (logcat)

The payload and the app write one line per run under the tag `YinetsuPerf`:

```
YinetsuPerf: agent start pkg=com.example pid=1234 engine=Yinetsu Native 5.4.0-fast • arm64-v8a • 64-bit
YinetsuPerf: scan mode=exact ms=47 mb=412.3 mbps=8960 hits=128 workers=6 path=direct engine=5.4.0-fast
```

`path=direct` means the engine walked the memory inside the target process,
`path=process_vm` means it went through the kernel for every block. `ms` is
the wall clock time of the engine, the Guardian app shows the same numbers
(`N MATCHES FOUND • 412 MB SCANNED • 47 ms • 8960 MB/s • DIRECT`).

## 6. Limits that do not lie

* **One process at a time.** The engine reads and writes the memory of the
  *patched target process* (the agent runs inside it). A game that is not
  patched cannot be scanned from outside: Android's UID/SELinux boundary is
  enforced by the kernel, not by the app.
* **Baseline size.** An unknown scan stores the original bytes of every slot it
  keeps. 200000 slots (default) cover about 800 KB of dword space; raise
  `baseline` or narrow the region filter / address window for big games.
* **Match cap.** A scan keeps 50000 matches by default. Advanced Search also
  offers a custom positive limit and No Limit (`maxResults=0`); the visible
  page stays small in every mode. No scan has a wall-clock or cold-page cutoff.
  The status line reports the real count, so a storage-capped scan is visible
  instead of silently short. No Limit also carries an unlimited baseline through
  refine, and STOP provides cooperative cancellation.
* **Device validation.** The engine logic is covered by
  `tools/engine_smoke_test.cpp` (host build of the real `native_engine.cpp`,
  including the 1 MB chunk border case) and `tools/engine_bench.cpp` (host
  performance gate). End-to-end validation on a phone needs an attached device:
  the Guardian speaks to the patched target over loopback, so both APKs must be
  rebuilt (`build-payload.sh` → `prepare-assets.sh` → `build-apk.sh`).

## 7. Crash rules that the logcat proved (mandatory)

These three rules exist because the device logcat caught the real crashes.
Breaking one of them again means the app or the game dies instead of scanning.

* **A list that the engine thread fills is never walked by the UI thread.**
  The scan stream delivers partial rows on the engine worker while the panel
  renders them on the main thread. A plain `ArrayList` in between ends in
  `java.util.ConcurrentModificationException` inside `renderHits` and takes
  the whole Guardian down. The current live list is a synchronized, bounded
  `ArrayList`; mutations and snapshots hold its monitor, avoiding the O(n²)
  copy-on-write cost while keeping the UI out of the live mutation.
* **A fault in the scanner thread belongs to the scanner.** The agent lives
  inside the target, so the game can unmap or move a page while the walk is
  running. The fault guard (`g_faultArmed`, thread local) has to catch *every*
  fault of the armed thread, not only the ones whose address falls inside the
  armed window: the fault at the very last byte of a segment escaped the old
  window check and killed the game with `SIGSEGV` inside
  `__memchr_aarch64` (thread `yinetsu-scan`). The handler now catches the
  fault, the walk skips the dead page and the segment ends when the fault sits
  in its tail.
* **The crash handler of the game can come back at any time.** A game that
  installs its own `SIGSEGV` handler while the scan runs removes the guard.
  Every worker calls `ensureFaultHandler()` before it starts reading, and the
  `FaultGuard` only restores the handler of the game when the seat is still
  ours.

### Version stamp

`YINETSU_NATIVE_VERSION` lives in `app/src/main/cpp/native_engine.cpp` and
`build-native.sh` reads it from there. A hardcoded flag in the build script
silently shipped the old stamp (the app then reported an outdated engine
while the binary was new). The current stamp is `5.4.15-full-coverage` and it
is the proof that the target really runs the fixed engine (`5.4.2-fast` was the data type
and write fix, `5.4.3-fast` is the cold page fix of §12).

## 8. The data type bug (5.4.2, the logcat and the benchmark proved it)

The user report was: "the scan is fast until I pick a data type, then it is
super slow, and the refine is slow too". The host benchmark
(`tools/engine_type_bench.cpp`) turned that into numbers over 192 MB:

| search | 5.4.1 | 5.4.2 |
|---|---|---|
| exact dword | 29 ms | 23 ms |
| exact float | **994 ms** | **23 ms** |
| exact double | **1011 ms** | **22 ms** |
| exact auto | **4401 ms** | **47 ms** |
| refine over 1M baseline slots | 92 ms | 42 ms |

Three rules came out of it:

* **Every exact search uses `memchr`.** The fast path only existed for ONE
  integer type, so `FLOAT`, `DOUBLE` and `AUTO` compared every byte of the
  memory against every type (six comparisons per byte for `AUTO`). Now every
  type gets a needle and the needles are grouped by an anchor byte, so one
  `memchr` pass serves a whole group.
* **A needle is only built when the value fits the type.** `1000` cannot be a
  `BYTE`, so an `AUTO` search does not report a byte hit for it. The old
  engine compared the value against every width, so it reported hits for
  types that could never hold the value.
* **A negative value is searched as a signed value.** `-5` finds `FB FF FF
  FF` as a `DWORD`. `strtoull` wrapped it to a huge unsigned number, so a
  negative search found nothing at all.

## 9. The write bug (5.4.2)

"Edit all changed nothing in the game and freeze did nothing either." Three
causes, all fixed:

* **Every result is written with the type it was FOUND with.** An `AUTO`
  scan mixes byte, word, dword, qword, float and double results. The old
  code wrote every result with the type that happened to be selected in the
  panel: a dword pattern landed on a byte address and smashed the three bytes
  behind it, and a float result got integer bytes. `editAll` also refused
  the whole command for `auto` (its width is 0), so it did nothing at all.
* **A failed batch is retried one address at a time.** `process_vm_writev`
  fails as a unit when ONE of its 1024 remote addresses is not writable any
  more, and the game unmaps memory while it runs. The old code threw the
  whole batch away, so a single dead address killed 1023 good writes.
* **The freeze writes every 8 ms and writes once immediately.** A game
  rewrites its own value every frame (16 ms at 60 FPS), so the old 80 ms
  freeze lost that race every single time. The first write now happens the
  moment the freeze is created.

The panel reports the number of addresses that were **really written**
(`0 ADDRESSES WRITTEN • RE-SCAN` instead of a false "ALL RESULTS EDITED").

## 10. The address bug (5.4.2)

A value that straddles the border of a 256 KB segment was **never found**:
the segment that owned the first half of the value could not verify it (it
did not fit), and the next segment skipped it because its address was below
the border. The dedup test is now on the END of the value, not on its start.

## 11. The tests that prove it (5.4.2)

Three host tests cover the three complaints. They run the real
`native_engine.cpp`, so a regression fails the build:

* `tools/engine_smoke_test.cpp` — the old checks plus:
  * **edit all** writes every result with the type it was found with (the
    guard byte behind a byte result must survive),
  * a **negative value** is found as a signed value,
  * **one dead address does not kill a batch**: 64 results, one page
    unmapped before the edit. The old engine wrote **1 of 64**, the new one
    writes **63 of 64** (only the dead address fails).
* `tools/engine_type_bench.cpp` — the speed of every data type over 192 MB
  and the refine over a million baseline slots.
* `tools/engine_flow_test.cpp` — the whole workflow: scan (AUTO) → the game
  changes the value → refine CHANGED → edit all → **the value in the game
  really changed** → the game rewrites it every frame → **the freeze holds
  it**.

## 12. Historical cold-page behavior (5.4.3; superseded by 5.4.15)

The report was: "the scan still takes more than 65 seconds on the phone, even
after the repatch and the reinstall, and GameGuardian is instant."

The scan is not slow because of the needle. The scan is slow because of the
**storage**:

* The scanner walks the memory of the target **in place**. That is the right
  call for anonymous RAM pages (no copy at all), but it is the wrong call for
  the **file-backed** mappings: the APK, its `.so` libraries, its `.dex/.oat`
  images and its extracted resources are mapped from the flash. Touching a cold
  page of such a mapping raises a **major page fault** and the page is read
  from the storage one page at a time, without readahead. A 500 MB game burns
  the whole 60 second budget on I/O and the scan ends with "scan time budget
  reached" after ~65 seconds.
* The host benchmark could not see it: it scanned a RAM buffer (67 ms for
  192 MB). The phone has the APK mapped, so the phone and the benchmark never
  measured the same thing.
* **GameGuardian is fast because it never walks a cold file page**: it copies
  the memory (the kernel reads ahead) and its default region list does not
  contain the clean file-backed mappings of the APK.

The rules of 5.4.3:

1. **Only resident pages are walked.** Before a segment of a file-backed
   mapping is scanned, the engine asks `mincore()` which pages are really in
   the page table. Cold pages are skipped, so the scan never pulls a page from
   the flash. The pages that are already there (the code that was executed, the
   data that was touched) are still scanned.
2. **The regions are walked in the order that pays off**: anonymous, heap,
   stack, java and ashmem first, the file-backed mappings last. A value that
   lives in the heap is found in the first milliseconds, the tail of the walk
   is only a bonus.
3. **The Guardian walks `an,he,st,js,as` by default.** `ca` and `da` (the clean
   file-backed mappings of the APK) are no longer walked by default: they hold
   code and resources, not the game state, and they are the only mappings that
   can cost seconds of storage I/O. They stay one tap away in the REGIONS row.
4. **The telemetry names the cost.** `YinetsuPerf` reports the cold bytes that
   were skipped and the file bytes that were really walked, so a slow scan can
   be attributed instead of guessed.
5. **A scan that hits the budget keeps its results.** The rows that were found
   are already published, the status says `BUDGET REACHED`, and the refine row
   stays available instead of disappearing.
6. **The refine row never disappears.** It is always visible; without a
   baseline it says `RUN AN EXACT SCAN FIRST` instead of vanishing.
7. **Reading the cold pages is an opt-in.** The spec key `cold=1` makes the
   engine walk the cold pages of the file-backed mappings as well (it pays the
   storage I/O of the whole APK, so it is slow by design). The Guardian sends
   it only when the `COLD: READ (SLOW)` toggle is on; the default is `COLD:
   SKIP`, which is the fast path.
8. **The refine carries the same deep flag as the scan.** `cold=1` is not a
   scan-only key: the refine request may carry it too, and the Guardian sends
   the toggle state with **every** refine. Without it, a cold address that the
   DEEP scan captured would be dropped by the refine (the refine skips a cold
   page of a file-backed mapping), so the candidate would silently vanish
   between the scan and the refine. With the flag, the DEEP path survives the
   whole chain (scan → refine → refine), and `COLD: SKIP` stays on the fast
   path.

### What `COLD: SKIP` and `COLD: READ (SLOW)` really mean

| | `COLD: SKIP` (default) | `COLD: READ (SLOW)` |
|---|---|---|
| anon / heap / stack / java / ashmem | walked, always | walked, always |
| file-backed pages **in RAM** (resident) | walked | walked |
| file-backed pages **in flash** (cold) | **skipped** (never read) | **read** (major page faults) |
| addresses found | the game state (heap, java, stack, ashmem) + the loaded part of the APK | the same **plus** the static data of the APK that was never paged in |
| cost | milliseconds | the 65 second case, by design |

The refine never adds an address: it only narrows the baseline of the last
scan. A cold address that was never captured by the scan cannot appear in a
refine, so `COLD: READ (SLOW)` has to be ON **before** the scan that should
capture it.

## 12.1 Current full-coverage contract (5.4.15 / Guardian 5.8.4)

The 5.4.3 residency optimization above is historical. It traded missed values
for speed and is no longer part of the engine. The current rules are:

1. Every selected readable page is scanned, including cold file-backed pages.
   The `cold` request key is accepted for old clients but does not reduce coverage.
2. There is no 60-second deadline and no 2 GiB per-mapping exclusion. Result
   limits still control storage: Default 50K, a custom positive count, or No Limit.
3. No Limit also removes the unknown-baseline ceiling and is inherited by every
   refine. The boundary rule uses the candidate's END, so values that straddle
   a 256 KiB direct-read seam are neither dropped nor duplicated.
4. `type=auto` works for UNKNOWN as well as EXACT. Mixed baselines retain the
   concrete type and width of every candidate for refine and edit operations.
5. The agent emits `progress` frames at least every 250 ms. Guardian uses an
   inactivity timeout, not an absolute scan timeout, and raw `CANCEL` bypasses
   the JSON command lock. The busy SCAN button is the STOP button.
6. `clear` calls the native `clearResults` method. It clears result pages and
   the snapshot, preventing old rows from reappearing after a group refine.
7. Full scans can take real cold-page I/O time. This is visible progress, not
   an OFFLINE target; handshake reads have bounded timeouts and reconnects remain
   restartable after a worker exits.

## 13. The ABI matrix (the "PATCH FAILED" of 5.4.3)

The engine is a native library, so the **target ABI** decides which engine
build is needed. The engine runs **inside the target process**, so it must be
the library of the target's ABI, not the ABI of the phone.

* The patcher reads the ABIs of the target APK and copies
  `assets/native/<abi>/libyinetsu_native.so` into `lib/<abi>/` of the patched
  APK. If the asset of one of the target ABIs is missing, the patch **fails
  loudly** (`native engine asset missing for ABI <abi>`) instead of shipping a
  broken APK that scans nothing.
* The Guardian APK therefore ships the engine for **both** real device ABIs:
  `arm64-v8a` (64 bit targets) **and** `armeabi-v7a` (32 bit targets). A
  32 bit game (`armeabi-v7a`) cannot load an `arm64-v8a` engine, no matter
  how fast the phone is.
* The APK size follows the ABI matrix: one engine build is about 1.5 MB, so
  dropping `armeabi-v7a` (or the x86 pair) shrinks the APK by that much. A
  smaller APK is not a feature when it breaks a 32 bit target: the ABI list is
  a contract, not a build speed knob.
* `build-native.sh` builds `YINETSU_ABIS` (default: `arm64-v8a armeabi-v7a`).
  The cache is per ABI, so the second build of an unchanged engine is a copy.
* **The segment alignment follows the ABI.** A 64 bit engine is linked with
  `max-page-size=16384` (Android 15 16 KB page devices). A 32 bit engine is
  linked with `max-page-size=4096`: a 32 bit process always runs on 4 KB
  pages, and a library that demands a 16 KB aligned `PT_LOAD` is refused by
  the loader there (`invalid alignment`). The two ABIs therefore do **not**
  share the same linker flags, and the source hash covers them separately.

## 14. The refine, GameGuardian style (5.4.7)

The complaint that started this release: *"the refine takes forever, and when I
press DOWN the address disappears (and only comes back with the next refine)"*.

**What the engine already did (and still does).** The refine never walks the
memory again. It re-reads the candidates of the last scan, compares the live
bytes with the captured ones and keeps the survivors. The host benchmark
(`tools/engine_refine_200k_bench.cpp`) walks a 200 006 slot baseline with dead
addresses in **21 ms**:

```
refine DOWN :     20.9 ms status=0 survivors=2853 returned=512
             msg=refined 2853 of 200006 in 19.6ms (maps 6.5ms, read 11.4ms,
             merge 0.6ms, read 182512, dead 17494, cold 0, failed 18, workers 7)
```

So the engine was never the slow part. The seconds came from the app and from
the wire:

| cause | what it did | fix |
|---|---|---|
| the heartbeat shared the engine worker | a ping waits 3 s for a dead target, the refine waited in that queue (and behind every heartbeat that piled up) | the heartbeat owns its own worker and a running round makes the next one skip |
| the catalog load shared the engine worker | opening the MEMORY tab put a full package walk in front of the refine | the catalog load owns its own worker |
| the SYSTEM probes shared the engine worker | the /proc probes blocked the refine | they own their own worker |
| the streamer slept 35 ms and the drain waited 80 ms | every run carried up to 115 ms of dead time on the wire | the streamer waits on a monitor and is woken up by the run that owns the engine |
| the list was wiped before the refine | the rows blinked away and the new set arrived later | the old rows stay on screen and are swapped with the survivors in ONE frame |

**The GG filters.** The engine answers the whole GG refine set: `changed`,
`unchanged`, `increased`, `decreased`, `delta` (`+N` / `-N`), `exact`
(`= value`), `notEqual` (`!= value`) and `valueRange` (`min..max`). The host
test `tools/engine_refine_gg_test.cpp` walks every one of them and also proves
that an unknown mode is refused WITHOUT touching the baseline.

**The rules.**

1. The refine is an **incremental filter over the current candidate set**, not
   a new scan. It never re-reads the whole memory.
2. The baseline **follows the survivors**: the captured values of the
   survivors become the values of the next refine (GG behaviour). `revert`
   still restores the bytes of the FIRST scan.
3. The panel swaps the list in **one frame**: the addresses that do not match
   disappear at once, the ones that match never blink away.
4. The engine stamp is asked **fresh** before a refine (on the worker thread,
   with a short timeout). An old engine answers a refine with a full re-scan,
   so the run is refused with "TAP UPDATE PAYLOAD" instead of burning a
   minute.
5. The telemetry of a refine is in the log and in the status line:
   `refine done mode=decreased total=2853 ms=21 path=direct workers=7`.

## 15. The struct capture, GameGuardian style (5.5.0)

**The problem it solves.** The values of one game object live next to each
other in memory (`Stone`, `Cash`, `Shovel`, `Boomerang` in one struct). Before
5.5.0 every one of them needed its own scan. The group scan finds the cluster
but only reports the BASE address of it, so the members still had to be found
by hand.

**The flow.**

1. Scan `Stone` → refine until one address is left.
2. Tap **GRAB** on that row. The sheet opens with the window, the type, the
   alignment and the filter.
3. **CAPTURE** reads the window and saves every slot as one group in the
   SAVED LISTS tab. The members carry their offset (`+0x10`) from the base.
4. The group header has **SELECT ALL** (the members go into the scan
   selection, so the FILL button acts on the whole struct), **FREEZE GROUP**
   (every member is frozen at its own value) and **DELETE**.

**The engine op.** `neighbors` reads the window **once** (`readMemory`, one
call for the whole range) and decodes the slots in that buffer:

* the slots are typed (`byte`, `word`, `dword`, `qword`, `float`, `double`)
  and the alignment decides where a slot starts (1, 2, 4 or 8);
* the filters are `value` (one exact value), `min`/`max` (a range) and
  `nonZero` (drop the empty slots). The comparison uses the SIGNED value, the
  same number the panel shows;
* the answer is packed: `0xADDRESS\tVALUE\tTYPE` per line, the same format the
  scan stream uses, so the app parses it with the code it already has;
* the window is capped at 64 KiB and the answer at 16384 rows;
* a bad request is refused (`ERR|bad span`, `ERR|bad type`, `ERR|no base
  address`) instead of guessing.

**The fallback.** A target that still carries an old engine answers
`neighbors` with "unknown command". The app then reads the same window with
the `mem` command and decodes it in Java (`decodeNeighbors`), so the feature
works on every patched game — only the new engine is faster. The status line
says which path ran: `ENGINE` or `FALLBACK`.

**The group store.** `yinetsu_saved_lists.json` grew three fields per entry:
`group` (the label of the group), `offset` (the distance to the base) and
`base` (the base address), plus `package` so two games never mix. An old
file has none of them and still loads: the entries stay lone pinned values.

**The freeze of a group.** `freezeMany` takes the addresses and the values
PARALLEL to them, because a group holds a different value on every member.
The members are frozen type by type (the members of one capture share the
type), and an old target falls back to one `freeze` per member.

**The tests.** `tools/engine_neighbors_test.cpp` walks the op on the host: the
plain window, the wanted value, the range, the alignment, the non zero
switch, the three refusals and the engine stamp (19 checks).




## 16. The interactive struct (5.6.0)

The SAVED LISTS tab is not a list of text rows anymore: a captured struct is
a live, selectable object, the way it is in GameGuardian.

**Every member can be edited.** Tapping a row (or its EDIT chip) opens the
same value card as the WRITE action of the MEMORY tab. The typed value goes
into the target first (`write`) and into the store afterwards, so a value
that the game refused is never shown as saved.

**Every member has a check box.** The box is drawn by the panel (no stock
widget, no system tint). The checked members are the target of the group
actions. The header of the struct shows `N / M SELECTED` and the buttons:

* **SELECT ALL** — checks or clears every member of the struct.
* **EDIT ALL** — one value for every checked member.
* **USE IN SCAN** — the old behaviour: the members go into the scan
  selection of the MEMORY tab, so the FILL button acts on the whole struct.
* **FREEZE GROUP** — the native `freezeMany`, type by type, with the live
  value of every member. It turns into **UNFREEZE GROUP** when the whole
  struct is frozen.
* **DELETE** — the struct and every member of it leave the store.

When no member is checked, the group actions use **every** member: one tap
freezes the whole struct.

**The values are live.** The value of a capture is a snapshot, so the panel
re-reads it: the members of one struct are close to each other, so they are
read with ONE `mem` call per window (4 KiB clusters, 32 windows per round)
and the numbers are moved into the rows every 1.5 s while the tab is open.
The store follows the target, so a reload shows the current value too.

**The numbers are the same as the engine.** The live value is decoded in
Java (`GgMemValues`), and the engine prints its values with the C library
(`snprintf("%.9g")` for a float, `%.17g` for a double). Java prints
`1.50000000` for the same float and rounds a tie up instead of to even, so
`GgMemValues.formatG` rebuilds the layout of the C `%g` on the exact value:
round half to even, scientific when the exponent is out of range, fixed
notation otherwise, trailing zeros of the fraction removed. The host test
compares 996 random floats and doubles with the output of the C library:
`tools/run_gmv_test.sh` (29 unit checks + 996 cross checks).

**The store.** `GgSavedLists` learned `updateValue`, `updateValues` and
`setFrozen` (single and batch): a live refresh writes the file once, not
once per member. The data type of an entry is compared without the case, so
a hand written `DWORD` and a captured `dword` are the same entry.



## 17. The full list (5.7.0)

The SAVED LISTS tab is no longer a flat table: it is the whole GameGuardian
list, with named lists, a toolbar, bulk actions, a backup and the struct
tools.

**The named lists.** The store is version 2 now. It carries a table of lists
(`{"id":"l_1","name":"COINS"}`), the list that is open (`activeList`) and the
group table (`label`, `list`, `base`, `package`, `collapsed`, `interval`,
`alignment`, `template`). Every entry belongs to a list (`list`) and to a
group (`group`).

**The capture alignment.** GRAB rounds the hit address down to the selected
alignment before it opens the neighbour window (`0x378d5cd` with DWORD / 4
becomes `0x378d5cc`). The group base, every member address and every member
offset therefore stay on one grid. The selected alignment is stored with the
group, so a later bulk write moves the whole struct by one common delta and
never rounds the members independently. A manual address is explicit and is
never relocated silently.

* a version 1 file (only an `entries` array) is migrated on load: its
  entries go into the default list and its groups are rebuilt from the group
  fields of the entries;
* the tab row shows one chip per list with the count of its entries, `+ NEW
  LIST` creates one, a long press renames it or deletes it (with the entries
  or without them);
* the last list can never be deleted: the tab needs one;
* the identity of an entry is `address + type + list`, so the same address
  can live in two lists without them overwriting each other.

**The toolbar.** Search (name, address, value, group or type), sort (address
ascending or descending, name, type, group), filter (all, frozen, watched),
and a LIVE switch that stops the 1.5 s poll. The bulk row checks every value
of the list, inverts the selection, deletes the checked ones, freezes them
and groups them into a new struct.

**The delete is safe.** Every delete asks first, and the undo bar that
appears afterwards puts the values back for nine seconds: a row, a group, the
checked values and the whole list can all be taken back.

**The row menu.** Rename, change the type (the same bytes read as another
type), change the address, the hex or the decimal view, the watch, the scan
selection, the copy of the address and the delete.

**The watch.** A watched value that changes lights up: the number turns into
the accent and the row goes bold. The comparison runs between two refreshes,
so the first read of a value never counts as a change.

**The hex view.** The hex flag is per entry: the integer types are printed
as `0x1F`, the float and the double stay decimal because a hex float cannot
be read.

**The backup.** `EXPORT` writes the list as JSON and as the packed text of
the scanner (`0xADDRESS<TAB>VALUE<TAB>TYPE<TAB>LABEL<TAB>GROUP`) into
`/sdcard/Download/DSH-Go`. `IMPORT` reads those files back (or a path that
is typed) and merges them into the list.

**The struct tools.** The menu of a group holds:

* `POINTER SCAN` — the engine walks the mappings and reports every slot
  whose value is the base of the struct (`mode=pointer`, `maxOffset=0`). A
  hit is saved as a value of its own;
* `STRUCT TEMPLATE • SEARCH` — the byte pattern of the window around the
  base, with the slots of the members masked out (`??`), is looked for in
  the memory (`mode=aob`). The bytes between the members are the
  fingerprint of the struct, so a copy of it is found even when its values
  differ;
* `STRUCT TEMPLATE • APPLY AT BASE` — the same slots are read at another
  base and stored as a new group;
* `FREEZE INTERVAL` — 8, 16, 50, 100 or 500 ms per group.

**The bulk edit.** `EDIT ALL` asks how the values are entered: one value for
every checked member, or a field per member (a table). The target is written
first; the saved addresses are migrated only after every selected target
accepted the write.

**USE MEMBERS IN SCAN** replaces the visible MEMORY result page with the
whole captured group. The imported addresses keep their own data types, and
EDIT ALL, FILL and REVERT operate on that imported set instead of the old
native scan results. An import is refused while a scan is running and when
the group belongs to another target package.

**The engine.** No new op: `pointer` and `aob` were already in the engine,
so the target of 5.4.8-refine runs everything the tab offers.

**The tests.** `tools/run_store_test.sh` (62 checks: the migration of a
version 1 file, the round trip, the list handling, the scoped delete, the
group records of the undo, the text format and the corrupt files) and
`tools/run_template_test.sh` (21 checks: the mask of the value slots, the
pattern, the base of a copy and the address parser).
