# TOOLS crash audit — 5.7.2 (`5.4.10-clockfix`)

Date: 2026-12-13 (Asia/Manila)
Scope: the crash buffer of the phone, read with `logcat -b crash -d -v threadtime`.

---

## 1. What the crash buffer proved

The user reported `CLOCK FAILED` and `SET SPEED FAILED` in TOOLS. The crash
buffer has the reason — four **native aborts of the target process**, all with
the same signature:

```
12-13 07:17:36.541 F libc : Fatal signal 6 (SIGABRT) ... tid 5488 (yinetsu-agent), pid 31712 (soft.retroworld)
12-13 07:17:37.175 F DEBUG: Abort message: 'terminating due to uncaught exception of type
              std::__ndk1::system_error: clock_gettime(CLOCK_MONOTONIC) failed:
              Operation not supported on transport endpoint'
  #06 std::__ndk1::chrono::steady_clock::now()
  #07 yinetsu::MemoryEngine::readMapsCached(...)
  #08 yinetsu::MemoryEngine::readMemory(...)
  #09 Java_..._NativeBridge_nativeReadMemory(+92)
  #14 com.yinetsu.inject.YinetsuAgent.mem
  #16 com.yinetsu.inject.YinetsuAgent.dispatch
```

| Time | Thread | Native path | Command |
|---|---|---|---|
| 07:17:36 | `yinetsu-agent` | `readMapsCached` → `nativeReadMemory` | MEM read |
| 07:18:06 | `yinetsu-agent` | `readMapsCached` → `nativeReadMemory` | MEM read |
| 07:18:36 | `yinetsu-agent` | `readMapsCached` → `nativeWriteValue` | MEM write |
| 07:18:59 | `yinetsu-scan` | `MemoryEngine::scanSpec` → `nativeScanSpec` | SCAN |

All four are the SAME fault: the time hook installed by the 5.4.9 engine made
`clock_gettime(CLOCK_MONOTONIC)` fail inside the engine itself. The exception
crossed the JNI boundary, where it becomes `std::terminate` → `SIGABRT` →
**the whole game process dies**.

Older entries in the same buffer (different engine build):

* `12-12 03:23:22` — `SIGSEGV` in `patch_loaded_modules()` from
  `installTimeHooks()` (the old GOT patch removed the page protection).
  Already fixed in 5.4.9.
* `12-11 20:19` / `20:21` — `SIGSEGV` in `scanBlock` (old scanner).
* `12-10` — Guardian-side Java crashes (`Kit.gap` cast, `promptInput`,
  `RejectedExecutionException`). All old, all fixed in earlier releases.

**The crash is caused by Yinetsu, not by the game.** The target was killed by
the engine while the engine was reading the clock it had patched.

---

## 2. Root cause

`time_hooks.cpp` (5.4.9) resolved the "real" libc function with
`dlsym(RTLD_NEXT, "clock_gettime")` and then returned whatever that call
returned.

`RTLD_NEXT` follows the **global load order**. Inside an injected library it
can land on an interposed shim or on nothing at all. When the pointer was
empty, the hook returned `-1` with a stale `errno`, and:

1. `std::chrono::steady_clock::now()` throws `std::system_error`;
2. the engine used that clock for its own maps cache and scan deadlines;
3. the exception escaped a JNI function → `std::terminate` → `SIGABRT`.

Two more amplifiers:

* the engine patched **its own** GOT slot, so the engine called the very hook
  it installed;
* the engine patched **libc/libart** GOT slots, which puts a hooked clock in
  front of the whole runtime.

---

## 3. The fix (engine `5.4.10-clockfix`)

### 3.1 `time_hooks.cpp`

| Fix | Detail |
|---|---|
| Genuine libc symbols | `dlopen("libc.so", RTLD_NOW\|RTLD_LOCAL)` + `dlsym(handle, …)` first, `RTLD_NEXT` only as fallback. A missing symbol is a hard install failure. |
| Real time from the kernel | `raw_clock_ns()` uses `syscall(SYS_clock_gettime, …)`. A syscall never goes through the PLT, so the hook cannot poison its own base. |
| Fail-safe hooks | `clock_gettime`, `clock_gettime64`, `gettimeofday` and `time` answer with a valid timestamp for every scaled clock, even when the real libc call failed. A scaled clock never returns `-1`. |
| Module filter | `/apex`, `/system`, `/system_ext`, `/vendor`, `/product`, `/odm` and `libyinetsu_native.so` are never patched. Only game modules are. |
| Install self-test | After patching, the hook must answer a monotonic read. If it cannot, the engine answers `ERR\|time hooks unavailable` instead of leaving a broken clock behind. |

### 3.2 `native_engine.cpp`

* `steadyNow()` — the engine times itself with the syscall clock. It never
  throws and never sees the scaled clock.
* All 12 `std::chrono::steady_clock::now()` call sites use it.
* `timeSpec` learned the `audioSync` operation.

### 3.3 `jni_bridge.cpp`

* Every risky JNI entry point (read, write, scan, refine, time, edit, block)
  is wrapped: a native exception becomes an error response instead of
  `std::terminate`.

---

## 4. The sound follows the speed hack

The mixer reads the same libc clocks as the game logic, so a scaled clock
speeds the sound up with the game. That is now the default and it is
explicit:

* `setAudioSync(true)` (default) — the sound follows the speed hack.
* `setAudioSync(false)` — a **dedicated** audio library (FMOD, OpenAL, Oboe,
  Opus, Vorbis) is put back on the real clock while the game logic keeps
  running fast. Those modules get their own hook variants, so the switch is
  instant and needs no re-patching.
* Unity keeps its mixer inside `libunity.so`, which also carries the main
  loop. Unscaling that library would stop the game from speeding up at all,
  so Unity is never unscaled — the reply reports how many dedicated audio
  modules were found (`modules`).

TOOLS gained a **SOUND SPEED** row: `SYNC` / `NORMAL`, live-synced with the
target when the panel opens.

---

## 5. What still has to be checked on the device

The source is fixed and the suites pass, but the target has to run the new
engine:

- Engine stamp: `5.4.10-clockfix`
- APK: `app/build/manual/Yinetsu-Guardian-5.7.2.apk`
- APK SHA-256: `8eb683357ea6929b2437bc00faa95e80175423fe1de480390cc45135d594d732`
- Suites: `TOOLS 42/42`, `STORE 82/82`, `TEMPLATE 21/21`, `GMV 29/29`,
  `G MATCH 996 values`; APK signed (v1/v2/v3) and zip-aligned.

1. re-patch the game (the old engine is still inside it);
2. open TOOLS → `SPEEDHACK`, apply `2x` and `4x` — no `CLOCK FAILED`, no
   `SET SPEED FAILED`;
3. confirm the sound speeds up with the game;
4. `JUMP 30.5` — fractional jump still exact;
5. `FREEZE CLOCK` on/off — the toggle must not desync;
6. `SOUND SPEED → NORMAL` — the sound returns to normal while the game stays
   fast (only when a dedicated audio module exists);
7. MEM read, MEM write and SCAN — the three paths that used to abort.
