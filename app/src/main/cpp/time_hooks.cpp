#include "time_hooks.h"

#include <android/dlext.h>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fstream>
#include <mutex>
#include <sstream>
#include <string>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>
#include <vector>

namespace yinetsu {
namespace {

// ---------------------------------------------------------------------------
// Relocation type constants for JUMP_SLOT (GOT entries).
// The NDK's elf.h only defines a subset, so define the rest.
// ---------------------------------------------------------------------------

#ifndef R_ARM_JUMP_SLOT
#define R_ARM_JUMP_SLOT 1
#endif
#ifndef R_AARCH64_JUMP_SLOT
#define R_AARCH64_JUMP_SLOT 1023
#endif
#ifndef R_386_JMP_SLOT
#define R_386_JMP_SLOT 1
#endif
#ifndef R_X86_64_JMP_SLOT
#define R_X86_64_JMP_SLOT 7
#endif

// ---------------------------------------------------------------------------
// Original libc function pointers (resolved via dlsym RTLD_NEXT before patching)
// ---------------------------------------------------------------------------

using ClockGetTimeFn = int (*)(clockid_t, struct timespec*);
using GetTimeOfDayFn = int (*)(struct timeval*, struct timezone*);
using TimeFn = time_t (*)(time_t*);

static ClockGetTimeFn   g_orig_clock_gettime   = nullptr;
static ClockGetTimeFn   g_orig_clock_gettime64 = nullptr;
static GetTimeOfDayFn   g_orig_gettimeofday    = nullptr;
static TimeFn           g_orig_time            = nullptr;
static void*            g_libc_handle          = nullptr;

// ---------------------------------------------------------------------------
// Time model: one base pair for monotonic time and one for wall time.
//
// A single pair used for every clock was wrong: CLOCK_REALTIME/time() then
// returned "seconds since boot" instead of the Unix epoch, while a game that
// compared monotonic timestamps still received wall-clock values. Both
// domains now keep their own base and are scaled independently.
// ---------------------------------------------------------------------------

static std::atomic<uint64_t> g_base_mono_real_ns{0};
static std::atomic<uint64_t> g_base_mono_virtual_ns{0};
static std::atomic<uint64_t> g_base_wall_real_ns{0};
static std::atomic<uint64_t> g_base_wall_virtual_ns{0};
static std::atomic<double>   g_time_scale{1.0};
static std::atomic<bool>     g_clock_frozen{false};
/** true: the sound follows the speed hack (the audio clock is scaled too). */
static std::atomic<bool>     g_audio_sync{true};
/** How many dedicated audio libraries were hooked with the audio variant. */
static std::atomic<int>      g_audio_modules{0};
/** True when the ART runtime (a Java game) was hooked. */
static std::atomic<bool>     g_art_patched{false};
/** The real/virtual base pair is ready, so the hooks can be used. */
static bool                  g_time_base_ready = false;
/** A previous install patched and verified at least one real clock slot. */
static bool                  g_hooks_verified = false;
static std::mutex            g_hook_mutex;

// Read a clock straight from the kernel.
//
// clock_gettime() is the symbol we interpose, so calling it would re-enter the
// hook (or hit a GOT slot we patched). syscall() is the kernel entry point and
// is never routed through the PLT, so it is the only trustworthy source for
// the REAL time while the hooks are live.
//
// Before the fix this file used dlsym(RTLD_NEXT) for the real time. RTLD_NEXT
// depends on the global load order and can resolve to an interposed shim or to
// nothing at all; the hook then returned -1 and std::chrono::steady_clock
// threw std::system_error. That exception crossed the JNI boundary and killed
// the whole target process with SIGABRT.
static bool raw_clock_ns(clockid_t clock_id, uint64_t* out_ns) {
    if (out_ns == nullptr) return false;

    struct timespec ts;
    std::memset(&ts, 0, sizeof(ts));

#if defined(SYS_clock_gettime)
    if (::syscall(SYS_clock_gettime, clock_id, &ts) == 0) {
        *out_ns = static_cast<uint64_t>(ts.tv_sec) * 1000000000ULL +
                  static_cast<uint64_t>(ts.tv_nsec);
        return true;
    }
#endif

    // Last resort: the genuine libc entry point when it was resolved.
    if (g_orig_clock_gettime != nullptr &&
        g_orig_clock_gettime(clock_id, &ts) == 0) {
        *out_ns = static_cast<uint64_t>(ts.tv_sec) * 1000000000ULL +
                  static_cast<uint64_t>(ts.tv_nsec);
        return true;
    }
    return false;
}

// Read real monotonic time (0 when the kernel refused the read).
static uint64_t raw_monotonic_ns() {
    uint64_t value = 0;
    if (!raw_clock_ns(CLOCK_MONOTONIC, &value)) return 0;
    return value;
}

// Read the real wall clock (0 when the kernel refused the read).
static uint64_t raw_realtime_ns() {
    uint64_t value = 0;
    if (!raw_clock_ns(CLOCK_REALTIME, &value)) return 0;
    return value;
}

/**
 * Virtual time from a REAL timestamp of the same clock domain.
 *
 * The real timestamp comes from the genuine libc call, so every clock id
 * keeps its own semantics: CLOCK_MONOTONIC_COARSE stays coarse and
 * CLOCK_BOOTTIME keeps counting the suspend time. The kernel syscall path is
 * only the fallback for a call that failed.
 */
static bool compute_monotonic_virtual_from(uint64_t now, uint64_t* out_ns) {
    if (out_ns == nullptr) return false;
    if (g_clock_frozen.load(std::memory_order_acquire)) {
        *out_ns = g_base_mono_virtual_ns.load(std::memory_order_acquire);
        return true;
    }
    if (now == 0) return false;
    uint64_t base_real = g_base_mono_real_ns.load(std::memory_order_acquire);
    if (now < base_real) now = base_real;
    uint64_t base_virtual = g_base_mono_virtual_ns.load(std::memory_order_acquire);
    double scale = g_time_scale.load(std::memory_order_acquire);
    uint64_t delta = now - base_real;
    *out_ns = base_virtual + static_cast<uint64_t>(static_cast<double>(delta) * scale);
    return true;
}

static bool compute_realtime_virtual_from(uint64_t now, uint64_t* out_ns) {
    if (out_ns == nullptr) return false;
    if (g_clock_frozen.load(std::memory_order_acquire)) {
        *out_ns = g_base_wall_virtual_ns.load(std::memory_order_acquire);
        return true;
    }
    if (now == 0) return false;
    uint64_t base_real = g_base_wall_real_ns.load(std::memory_order_acquire);
    if (now < base_real) now = base_real;
    uint64_t base_virtual = g_base_wall_virtual_ns.load(std::memory_order_acquire);
    double scale = g_time_scale.load(std::memory_order_acquire);
    uint64_t delta = now - base_real;
    *out_ns = base_virtual + static_cast<uint64_t>(static_cast<double>(delta) * scale);
    return true;
}

static bool compute_monotonic_virtual_ns(uint64_t* out_ns) {
    return compute_monotonic_virtual_from(raw_monotonic_ns(), out_ns);
}

static bool compute_realtime_virtual_ns(uint64_t* out_ns) {
    return compute_realtime_virtual_from(raw_realtime_ns(), out_ns);
}

static bool initialize_time_base() {
    const uint64_t mono = raw_monotonic_ns();
    const uint64_t wall = raw_realtime_ns();
    // Without a real base the virtual clock would be built on zero, so the
    // hooks must not be installed at all.
    if (mono == 0 || wall == 0) return false;
    g_base_mono_real_ns.store(mono, std::memory_order_release);
    g_base_mono_virtual_ns.store(mono, std::memory_order_release);
    g_base_wall_real_ns.store(wall, std::memory_order_release);
    g_base_wall_virtual_ns.store(wall, std::memory_order_release);
    return true;
}

// ---------------------------------------------------------------------------
// Hooked implementations (exported with default visibility for interposition)
// ---------------------------------------------------------------------------

static bool is_monotonic_clock(clockid_t clock_id) {
    return clock_id == CLOCK_MONOTONIC
            || clock_id == CLOCK_MONOTONIC_COARSE
            || clock_id == CLOCK_MONOTONIC_RAW
            || clock_id == CLOCK_BOOTTIME;
}

static bool is_realtime_clock(clockid_t clock_id) {
    return clock_id == CLOCK_REALTIME
            || clock_id == CLOCK_REALTIME_COARSE;
}

static bool virtual_for_clock_from(clockid_t clock_id, uint64_t now, uint64_t* out_ns) {
    if (is_monotonic_clock(clock_id)) return compute_monotonic_virtual_from(now, out_ns);
    if (is_realtime_clock(clock_id)) return compute_realtime_virtual_from(now, out_ns);
    return false;
}

// Nanoseconds of a timespec (0 for a time before the epoch).
static uint64_t timespec_to_ns(const struct timespec* ts) {
    if (ts == nullptr || ts->tv_sec < 0) return 0;
    return static_cast<uint64_t>(ts->tv_sec) * 1000000000ULL +
           static_cast<uint64_t>(ts->tv_nsec);
}

// Nanoseconds of a timeval (0 for a time before the epoch).
static uint64_t timeval_to_ns(const struct timeval* tv) {
    if (tv == nullptr || tv->tv_sec < 0) return 0;
    return static_cast<uint64_t>(tv->tv_sec) * 1000000000ULL +
           static_cast<uint64_t>(tv->tv_usec) * 1000ULL;
}

// Writes a nanosecond timestamp into a timespec.
static void store_timespec(struct timespec* tp, uint64_t ns) {
    tp->tv_sec = static_cast<time_t>(ns / 1000000000ULL);
    tp->tv_nsec = static_cast<long>(ns % 1000000000ULL);
}

// Writes a nanosecond timestamp into a timeval.
static void store_timeval(struct timeval* tv, uint64_t ns) {
    tv->tv_sec = static_cast<time_t>(ns / 1000000000ULL);
    tv->tv_usec = static_cast<suseconds_t>((ns % 1000000000ULL) / 1000ULL);
}

/**
 * The scaled clocks NEVER report a failure.
 *
 * The old version returned whatever the real libc call returned. When that
 * call failed (or when the resolved "original" was not the real libc symbol)
 * the hook returned -1, std::chrono::steady_clock::now() threw
 * std::system_error, and the exception crossed the JNI boundary:
 * std::terminate -> SIGABRT -> the game died.
 *
 * Now a scaled clock always gets a valid timestamp from the kernel syscall
 * path, so a broken real-clock call can no longer take the process down.
 */
static int clock_gettime_impl(clockid_t clock_id, struct timespec *tp, bool audio) {
    if (tp == nullptr) {
        errno = EFAULT;
        return -1;
    }
    const bool scaled = is_monotonic_clock(clock_id) || is_realtime_clock(clock_id);

    int rc = -1;
    int saved_errno = 0;
    if (g_orig_clock_gettime != nullptr) {
        rc = g_orig_clock_gettime(clock_id, tp);
        saved_errno = errno;
    }
    if (!scaled) {
        if (rc != 0) errno = saved_errno;
        return rc;
    }

    // The real value of THIS clock id. The genuine libc call already gave it
    // to us, so the normal path costs one clock read and not two, and every
    // clock id keeps its own resolution (COARSE stays coarse).
    uint64_t real = (rc == 0) ? timespec_to_ns(tp) : 0;
    if (real == 0 && !raw_clock_ns(clock_id, &real)) {
        if (rc == 0) return 0;   // the original already answered
        errno = saved_errno;
        return rc;
    }

    // The sound can be kept on the real clock while the game logic runs fast.
    if (audio && !g_audio_sync.load(std::memory_order_acquire)) {
        store_timespec(tp, real);
        return 0;
    }

    uint64_t virt = 0;
    if (virtual_for_clock_from(clock_id, real, &virt)) {
        store_timespec(tp, virt);
        return 0;
    }
    if (rc == 0) return 0;  // keep the real value, we have nothing better
    errno = saved_errno;
    return rc;
}

static int clock_gettime64_impl(clockid_t clock_id, struct timespec *tp, bool audio) {
    if (tp == nullptr) {
        errno = EFAULT;
        return -1;
    }
    const bool scaled = is_monotonic_clock(clock_id) || is_realtime_clock(clock_id);

    int rc = -1;
    int saved_errno = 0;
    if (g_orig_clock_gettime64 != nullptr) {
        rc = g_orig_clock_gettime64(clock_id, tp);
        saved_errno = errno;
    } else if (g_orig_clock_gettime != nullptr) {
        rc = g_orig_clock_gettime(clock_id, tp);
        saved_errno = errno;
    }
    if (!scaled) {
        if (rc != 0) errno = saved_errno;
        return rc;
    }

    uint64_t real = (rc == 0) ? timespec_to_ns(tp) : 0;
    if (real == 0 && !raw_clock_ns(clock_id, &real)) {
        if (rc == 0) return 0;
        errno = saved_errno;
        return rc;
    }

    if (audio && !g_audio_sync.load(std::memory_order_acquire)) {
        store_timespec(tp, real);
        return 0;
    }

    uint64_t virt = 0;
    if (virtual_for_clock_from(clock_id, real, &virt)) {
        store_timespec(tp, virt);
        return 0;
    }
    if (rc == 0) return 0;
    errno = saved_errno;
    return rc;
}

static int gettimeofday_impl(struct timeval *tv, struct timezone *tz, bool audio) {
    int rc = -1;
    int saved_errno = 0;
    if (g_orig_gettimeofday != nullptr) {
        rc = g_orig_gettimeofday(tv, tz);
        saved_errno = errno;
    }
    if (tv == nullptr) {
        if (rc != 0) errno = saved_errno;
        return rc;
    }

    uint64_t real = (rc == 0) ? timeval_to_ns(tv) : 0;
    if (real == 0 && !raw_clock_ns(CLOCK_REALTIME, &real)) {
        if (rc == 0) return 0;
        errno = saved_errno;
        return rc;
    }

    if (audio && !g_audio_sync.load(std::memory_order_acquire)) {
        store_timeval(tv, real);
        return 0;
    }

    uint64_t virt = 0;
    if (compute_realtime_virtual_from(real, &virt)) {
        store_timeval(tv, virt);
        return 0;
    }
    if (rc == 0) return 0;
    errno = saved_errno;
    return rc;
}

static time_t time_impl(time_t *t, bool audio) {
    int rc = 0;
    int saved_errno = 0;
    time_t result = static_cast<time_t>(-1);
    if (g_orig_time != nullptr) {
        result = g_orig_time(nullptr);
        rc = (result == static_cast<time_t>(-1)) ? -1 : 0;
        saved_errno = errno;
    }

    // time() has a one second resolution, so the sub second part of the wall
    // clock comes from the kernel path. That keeps the virtual wall clock
    // smooth instead of stepping once a second.
    uint64_t real = 0;
    if (!raw_clock_ns(CLOCK_REALTIME, &real)) {
        if (rc != 0) errno = saved_errno;
        if (t != nullptr) *t = result;
        return result;
    }

    // The sound can be kept on the real clock while the game logic runs fast.
    // This one has to return here: falling through would overwrite the real
    // value with the scaled one and NORMAL would do nothing.
    if (audio && !g_audio_sync.load(std::memory_order_acquire)) {
        result = static_cast<time_t>(real / 1000000000ULL);
        if (t != nullptr) *t = result;
        return result;
    }

    // The virtual clock answers even when the real call failed: a scaled
    // clock must never report a failure.
    uint64_t virt = 0;
    if (compute_realtime_virtual_from(real, &virt)) {
        result = static_cast<time_t>(virt / 1000000000ULL);
        rc = 0;
    }
    if (rc != 0) errno = saved_errno;
    if (t != nullptr) *t = result;
    return result;
}

extern "C" __attribute__((visibility("default")))
int clock_gettime(clockid_t clock_id, struct timespec *tp) {
    return clock_gettime_impl(clock_id, tp, false);
}

extern "C" __attribute__((visibility("default")))
int clock_gettime_audio(clockid_t clock_id, struct timespec *tp) {
    return clock_gettime_impl(clock_id, tp, true);
}

extern "C" __attribute__((visibility("default")))
int clock_gettime64(clockid_t clock_id, struct timespec *tp) {
    return clock_gettime64_impl(clock_id, tp, false);
}

extern "C" __attribute__((visibility("default")))
int clock_gettime64_audio(clockid_t clock_id, struct timespec *tp) {
    return clock_gettime64_impl(clock_id, tp, true);
}

extern "C" __attribute__((visibility("default")))
int gettimeofday(struct timeval *tv, struct timezone *tz) {
    return gettimeofday_impl(tv, tz, false);
}

extern "C" __attribute__((visibility("default")))
int gettimeofday_audio(struct timeval *tv, struct timezone *tz) {
    return gettimeofday_impl(tv, tz, true);
}

extern "C" __attribute__((visibility("default")))
time_t time(time_t *t) {
    return time_impl(t, false);
}

extern "C" __attribute__((visibility("default")))
time_t time_audio(time_t *t) {
    return time_impl(t, true);
}

// ---------------------------------------------------------------------------
// /proc/self/maps parsing
// ---------------------------------------------------------------------------

struct MapEntry {
    uintptr_t start = 0;
    uintptr_t end = 0;
    uintptr_t offset = 0;
    bool readable = false;
    bool writable = false;
    bool executable = false;
    std::string path;
};

/** Strict hexadecimal parser for one maps address (no sign or suffix accepted). */
static bool parse_map_address(const std::string& text, uintptr_t* output) {
    if (output == nullptr || text.empty()) return false;
    uintptr_t value = 0;
    for (char character : text) {
        unsigned int digit = 0;
        if (character >= '0' && character <= '9') digit = character - '0';
        else if (character >= 'a' && character <= 'f') digit = character - 'a' + 10;
        else if (character >= 'A' && character <= 'F') digit = character - 'A' + 10;
        else return false;
        const uintptr_t nibble = static_cast<uintptr_t>(digit);
        if (value > (~static_cast<uintptr_t>(0) >> 4)) return false;
        value = (value << 4) | nibble;
    }
    *output = value;
    return true;
}

static std::vector<MapEntry> read_self_maps() {
    std::vector<MapEntry> entries;
    std::ifstream input("/proc/self/maps");
    if (!input) {
        return entries;
    }
    std::string line;
    while (std::getline(input, line)) {
        std::istringstream iss(line);
        std::string range;
        uintptr_t offset = 0;
        std::string device;
        unsigned long long inode = 0;
        char perms[5] = {0, 0, 0, 0, 0};
        std::string path;

        // START-END is ONE token. Reading it as two streamed integers leaves
        // the dash in front of END, which is then parsed as a negative number.
        // That produced exabyte-wide mappings and made the GOT protection
        // lookup return the permissions of an unrelated earlier mapping.
        if (!(iss >> range)) continue;
        const std::size_t dash = range.find('-');
        if (dash == std::string::npos || dash == 0 || dash + 1 >= range.size()) continue;
        uintptr_t start = 0;
        uintptr_t end = 0;
        if (!parse_map_address(range.substr(0, dash), &start) ||
            !parse_map_address(range.substr(dash + 1), &end) || end <= start) {
            continue;
        }
        // The device column is one "major:minor" token; never stream it as
        // two integers because the colon would make the whole row fail.
        if (!(iss >> perms >> std::hex >> offset >> device >> std::dec >> inode)) {
            continue;
        }
        std::getline(iss, path);
        std::size_t pos = path.find_first_not_of(" \t");
        if (pos != std::string::npos) {
            path = path.substr(pos);
        } else {
            path.clear();
        }

        MapEntry entry;
        entry.start = start;
        entry.end = end;
        entry.offset = offset;
        entry.readable = (perms[0] == 'r');
        entry.writable = (perms[1] == 'w');
        entry.executable = (perms[2] == 'x');
        entry.path = path;
        entries.push_back(entry);
    }
    return entries;
}

/**
 * True when [address, address + size) is readable in one CURRENT mapping.
 * Every pointer recovered from an ELF is untrusted: split PT_LOAD mappings,
 * packed libraries and a library being unloaded can make it invalid even
 * though the ELF header itself looked valid.
 */
static bool readable_mapping(const std::vector<MapEntry>& modules,
                             uintptr_t address, std::size_t size) {
    if (size == 0 || address > (~static_cast<uintptr_t>(0) - size)) return false;
    for (const MapEntry& entry : modules) {
        if (!entry.readable || address < entry.start || address >= entry.end) continue;
        return size <= entry.end - address;
    }
    return false;
}

/**
 * Crash-free read from this process. The maps check rejects bad ELF pointers;
 * process_vm_readv also handles a mapping disappearing after the check.
 */
static bool read_mapped(const std::vector<MapEntry>& modules, uintptr_t address,
                        void* output, std::size_t size) {
    if (output == nullptr || !readable_mapping(modules, address, size)) return false;
    struct iovec local;
    local.iov_base = output;
    local.iov_len = size;
    struct iovec remote;
    remote.iov_base = reinterpret_cast<void*>(address);
    remote.iov_len = size;
#if defined(SYS_process_vm_readv)
    const ssize_t result = ::syscall(SYS_process_vm_readv, getpid(),
                                    &local, 1UL, &remote, 1UL, 0UL);
    return result == static_cast<ssize_t>(size);
#else
    return false;
#endif
}

template <typename T>
static bool read_mapped_value(const std::vector<MapEntry>& modules, uintptr_t address,
                              T* output) {
    return read_mapped(modules, address, output, sizeof(T));
}

/** Reads a bounded symbol name without dereferencing an untrusted strtab. */
static bool read_mapped_symbol(const std::vector<MapEntry>& modules, uintptr_t address,
                               char* output, std::size_t capacity) {
    if (output == nullptr || capacity < 2 ||
        !readable_mapping(modules, address, capacity - 1)) {
        return false;
    }
    std::memset(output, 0, capacity);
    if (!read_mapped(modules, address, output, capacity - 1)) return false;
    output[capacity - 1] = '\0';
    return std::memchr(output, '\0', capacity - 1) != nullptr;
}

// ---------------------------------------------------------------------------
// ELF module parsing (supports ELF32 and ELF64)
// ---------------------------------------------------------------------------

struct ElfModuleInfo {
    bool is_64 = false;
    uintptr_t load_bias = 0;
    uintptr_t symtab = 0;      // actual address of DT_SYMTAB
    uintptr_t strtab = 0;      // actual address of DT_STRTAB
    uintptr_t jmprel = 0;      // actual address of DT_JMPREL
    uintptr_t pltrelsz = 0;    // size in bytes of DT_PLTRELSZ
    uintptr_t plt_rel = 0;     // DT_REL or DT_RELA (never guess from the size)
    bool valid = false;
};

// Compute load bias: actual_load_address - lowest PT_LOAD vaddr.
static uintptr_t compute_load_bias(const MapEntry& header,
                                   const std::vector<MapEntry>& modules, bool is_64) {
    uintptr_t min_vaddr = ~static_cast<uintptr_t>(0);
    const uintptr_t module_start = header.start;
    if (is_64) {
        Elf64_Ehdr ehdr{};
        if (!read_mapped_value(modules, module_start, &ehdr)) return 0;
        for (int i = 0; i < static_cast<int>(ehdr.e_phnum); ++i) {
            Elf64_Phdr phdr;
            if (!read_mapped_value(modules, module_start + ehdr.e_phoff +
                                   i * sizeof(Elf64_Phdr), &phdr)) return 0;
            if (phdr.p_type == PT_LOAD) {
                uintptr_t vaddr = static_cast<uintptr_t>(phdr.p_vaddr);
                if (vaddr < min_vaddr) min_vaddr = vaddr;
            }
        }
    } else {
        Elf32_Ehdr ehdr{};
        if (!read_mapped_value(modules, module_start, &ehdr)) return 0;
        for (int i = 0; i < static_cast<int>(ehdr.e_phnum); ++i) {
            Elf32_Phdr phdr;
            if (!read_mapped_value(modules, module_start + ehdr.e_phoff +
                                   i * sizeof(Elf32_Phdr), &phdr)) return 0;
            if (phdr.p_type == PT_LOAD) {
                uintptr_t vaddr = static_cast<uintptr_t>(phdr.p_vaddr);
                if (vaddr < min_vaddr) min_vaddr = vaddr;
            }
        }
    }
    if (min_vaddr == ~static_cast<uintptr_t>(0) || min_vaddr > header.start) return 0;
    return header.start - min_vaddr;
}

/**
 * Finds the ELF header mapping for an executable segment.
 *
 * With modern split PT_LOAD segments the r-x mapping normally starts at a
 * non-zero file offset. Its first bytes are machine code, not the ELF header.
 * The header lives in the readable offset-zero mapping of the SAME module.
 */
static bool find_elf_header(const MapEntry& executable,
                            const std::vector<MapEntry>& modules,
                            MapEntry* output) {
    if (output == nullptr) return false;
    // Walk backwards so a module loaded twice in different namespaces uses
    // the nearest preceding header, never the header of the older mapping.
    for (auto iterator = modules.rbegin(); iterator != modules.rend(); ++iterator) {
        const MapEntry& candidate = *iterator;
        if (!candidate.readable || candidate.offset != 0 ||
            candidate.path != executable.path || candidate.start > executable.start ||
            candidate.end - candidate.start < EI_NIDENT) {
            continue;
        }
        unsigned char ident[EI_NIDENT];
        if (!read_mapped(modules, candidate.start, ident, sizeof(ident))) continue;
        if (ident[0] != 0x7f || ident[1] != 'E' || ident[2] != 'L' || ident[3] != 'F') {
            continue;
        }
        *output = candidate;
        return true;
    }
    return false;
}

static ElfModuleInfo parse_elf_module(const MapEntry& entry,
                                      const std::vector<MapEntry>& modules) {
    ElfModuleInfo info;
    const uintptr_t module_start = entry.start;

    unsigned char e_ident[EI_NIDENT];
    if (!read_mapped(modules, module_start, e_ident, sizeof(e_ident))) return info;
    if (e_ident[0] != 0x7f || e_ident[1] != 'E' || e_ident[2] != 'L' || e_ident[3] != 'F') {
        return info;
    }
    info.is_64 = (e_ident[EI_CLASS] == ELFCLASS64);
    info.load_bias = compute_load_bias(entry, modules, info.is_64);

    // Find PT_DYNAMIC program header.
    uintptr_t dyn_vaddr = 0;
    uintptr_t dyn_memsz = 0;
    if (info.is_64) {
        Elf64_Ehdr ehdr{};
        if (!read_mapped_value(modules, module_start, &ehdr)) return info;
        for (int i = 0; i < static_cast<int>(ehdr.e_phnum); ++i) {
            Elf64_Phdr phdr;
            if (!read_mapped_value(modules, module_start + ehdr.e_phoff +
                                   i * sizeof(Elf64_Phdr), &phdr)) return info;
            if (phdr.p_type == PT_DYNAMIC) {
                dyn_vaddr = static_cast<uintptr_t>(phdr.p_vaddr);
                dyn_memsz = static_cast<uintptr_t>(phdr.p_memsz);
                break;
            }
        }
    } else {
        Elf32_Ehdr ehdr{};
        if (!read_mapped_value(modules, module_start, &ehdr)) return info;
        for (int i = 0; i < static_cast<int>(ehdr.e_phnum); ++i) {
            Elf32_Phdr phdr;
            if (!read_mapped_value(modules, module_start + ehdr.e_phoff +
                                   i * sizeof(Elf32_Phdr), &phdr)) return info;
            if (phdr.p_type == PT_DYNAMIC) {
                dyn_vaddr = static_cast<uintptr_t>(phdr.p_vaddr);
                dyn_memsz = static_cast<uintptr_t>(phdr.p_memsz);
                break;
            }
        }
    }

    if (dyn_vaddr == 0 || dyn_memsz == 0) {
        return info;
    }

    uintptr_t dyn_addr = info.load_bias + dyn_vaddr;
    // This is the access that killed Sword of Xolan: a split/packed module
    // advertised a PT_DYNAMIC address outside every readable mapping. Refuse
    // the module before entering the dynamic-table loop.
    if (dyn_addr < info.load_bias || dyn_memsz > 16U * 1024U * 1024U ||
        !readable_mapping(modules, dyn_addr, dyn_memsz)) {
        return info;
    }

    uintptr_t jmprel_val = 0;
    uintptr_t pltrelsz_val = 0;
    uintptr_t plt_rel_val = 0;
    uintptr_t symtab_val = 0;
    uintptr_t strtab_val = 0;

    if (info.is_64) {
        for (uintptr_t off = 0; off + sizeof(Elf64_Dyn) <= dyn_memsz; off += sizeof(Elf64_Dyn)) {
            Elf64_Dyn dyn;
            if (!read_mapped_value(modules, dyn_addr + off, &dyn)) return info;
            if (dyn.d_tag == DT_NULL) break;
            uintptr_t val = static_cast<uintptr_t>(dyn.d_un.d_val);
            switch (dyn.d_tag) {
                case DT_JMPREL:   jmprel_val = val; break;
                case DT_PLTRELSZ: pltrelsz_val = val; break;
                case DT_PLTREL:   plt_rel_val = val; break;
                case DT_SYMTAB:   symtab_val = val; break;
                case DT_STRTAB:   strtab_val = val; break;
                default: break;
            }
        }
    } else {
        for (uintptr_t off = 0; off + sizeof(Elf32_Dyn) <= dyn_memsz; off += sizeof(Elf32_Dyn)) {
            Elf32_Dyn dyn;
            if (!read_mapped_value(modules, dyn_addr + off, &dyn)) return info;
            if (dyn.d_tag == DT_NULL) break;
            uintptr_t val = static_cast<uintptr_t>(dyn.d_un.d_val);
            switch (dyn.d_tag) {
                case DT_JMPREL:   jmprel_val = val; break;
                case DT_PLTRELSZ: pltrelsz_val = val; break;
                case DT_PLTREL:   plt_rel_val = val; break;
                case DT_SYMTAB:   symtab_val = val; break;
                case DT_STRTAB:   strtab_val = val; break;
                default: break;
            }
        }
    }

    // Android's linker (and glibc on the host test) may relocate d_ptr values
    // in the in-memory dynamic table. Adding the load bias unconditionally
    // turns an already-valid pointer into an unmapped address. ET_DYN virtual
    // addresses are below the runtime load bias; relocated pointers are not.
    const auto dynamic_address = [](uintptr_t value, uintptr_t load_bias) -> uintptr_t {
        if (value == 0 || value >= load_bias) return value;
        const uintptr_t resolved = load_bias + value;
        return resolved >= load_bias ? resolved : 0;
    };
    info.jmprel = dynamic_address(jmprel_val, info.load_bias);
    info.pltrelsz = pltrelsz_val;
    info.plt_rel = plt_rel_val;
    info.symtab = dynamic_address(symtab_val, info.load_bias);
    info.strtab = dynamic_address(strtab_val, info.load_bias);
    info.valid = true;
    return info;
}

// ---------------------------------------------------------------------------
// Symbol name matching (handles versioned symbols like "name@@GLIBC_2.17")
// ---------------------------------------------------------------------------

static bool symbol_name_matches(const char* sym_name, const char* target) {
    if (std::strcmp(sym_name, target) == 0) return true;
    std::size_t target_len = std::strlen(target);
    if (std::strncmp(sym_name, target, target_len) == 0 &&
        (sym_name[target_len] == '\0' || sym_name[target_len] == '@')) {
        return true;
    }
    return false;
}

// ---------------------------------------------------------------------------
// GOT page protection helpers
// ---------------------------------------------------------------------------

static long g_page_size = 0;

static void ensure_page_size() {
    if (g_page_size == 0) {
        g_page_size = sysconf(_SC_PAGESIZE);
        if (g_page_size <= 0) g_page_size = 4096;
    }
}

static bool patch_got_slot(uintptr_t got_addr, uintptr_t new_value,
                           const std::vector<MapEntry>& modules) {
    ensure_page_size();
    const size_t ps = static_cast<size_t>(g_page_size);
    const uintptr_t page_start = got_addr & ~(static_cast<uintptr_t>(ps) - 1);
    int original = -1;
    for (const MapEntry& entry : modules) {
        if (got_addr < entry.start || got_addr >= entry.end) continue;
        if (sizeof(new_value) > entry.end - got_addr) return false;
        original = (entry.readable ? PROT_READ : 0) |
                   (entry.writable ? PROT_WRITE : 0) |
                   (entry.executable ? PROT_EXEC : 0);
        break;
    }
    if (original < 0) return false;

    // Restore the REAL page protection after the write. The old code restored
    // PROT_READ only, which removed EXEC from a code page and could crash the
    // target as soon as it executed an instruction from that page.
    const int writable = original | PROT_READ | PROT_WRITE;
    if (mprotect(reinterpret_cast<void*>(page_start), ps, writable) != 0) {
        return false;
    }
    struct iovec local;
    local.iov_base = &new_value;
    local.iov_len = sizeof(new_value);
    struct iovec remote;
    remote.iov_base = reinterpret_cast<void*>(got_addr);
    remote.iov_len = sizeof(new_value);
#if defined(SYS_process_vm_writev)
    const ssize_t written = ::syscall(SYS_process_vm_writev, getpid(),
                                     &local, 1UL, &remote, 1UL, 0UL);
#else
    const ssize_t written = -1;
#endif
    mprotect(reinterpret_cast<void*>(page_start), ps, original);
    return written == static_cast<ssize_t>(sizeof(new_value));
}

// ---------------------------------------------------------------------------
// Module filter.
//
// The ART runtime IS patched: a Java game reads its time from ART
// (System.nanoTime, System.currentTimeMillis, SystemClock.uptimeMillis), so
// without libart.so in the hook the speed hack has NOTHING to hook and the
// target answers "time hooks unavailable".
//
// The C library is never patched: its internal clock calls belong to the
// runtime, not to the game, and a broken libc clock is what killed the target
// before. The vendor and framework libraries are left alone as well.
// ---------------------------------------------------------------------------

static bool is_art_runtime(const std::string& path) {
    return path.find("/apex/com.android.art/") != std::string::npos
            || path.find("libart.so") != std::string::npos;
}

static bool is_system_module(const std::string& path) {
    // The ART runtime is the game runtime of a Java game: it is patchable.
    if (is_art_runtime(path)) return false;
    // The C library is never patched.
    if (path.find("/libc.so") != std::string::npos) return true;
    if (path.find("/libm.so") != std::string::npos) return true;
    if (path.find("/libdl.so") != std::string::npos) return true;
    static const char* prefixes[] = {
        "/system/", "/system_ext/", "/vendor/", "/product/", "/odm/",
    };
    for (const char* prefix : prefixes) {
        if (path.rfind(prefix, 0) == 0) return true;
    }
    // The other apex modules (the runtime itself, the crypto stack, ...) stay
    // untouched.
    return path.rfind("/apex/", 0) == 0;
}

static std::string module_basename(const std::string& path) {
    const std::size_t slash = path.find_last_of('/');
    return slash == std::string::npos ? path : path.substr(slash + 1);
}

static bool is_self_module(const std::string& path) {
    Dl_info info;
    std::memset(&info, 0, sizeof(info));
    if (dladdr(reinterpret_cast<void*>(&installTimeHooks), &info) && info.dli_fname != nullptr) {
        const std::string self = info.dli_fname;
        if (path == self) return true;
        if (path.size() > self.size() &&
            path.compare(0, self.size(), self) == 0 &&
            path.compare(self.size(), std::string::npos, " (deleted)") == 0) {
            return true;
        }
    }
    return module_basename(path) == "libyinetsu_native.so";
}

/**
 * Dedicated audio libraries.
 *
 * These carry the sound path and nothing else, so they can be put back on the
 * real clock while the game logic keeps running fast.
 *
 * libunity.so is deliberately NOT in the list: Unity keeps its mixer inside
 * the player library, which also carries the main loop. Unscaling that one
 * would stop the game from speeding up at all.
 */
static bool is_audio_module(const std::string& path) {
    const std::string base = module_basename(path);
    static const char* markers[] = {
        "fmod", "openal", "oboe", "audiotrack", "opus", "vorbis", "soundsystem",
    };
    for (const char* marker : markers) {
        if (base.find(marker) != std::string::npos) return true;
    }
    return false;
}

// ---------------------------------------------------------------------------
// Patch one module's PLT relocations (GOT entries) for our target symbols.
// Returns the number of slots patched.
// ---------------------------------------------------------------------------

static int patch_module_got(const MapEntry& entry,
                            const std::vector<MapEntry>& modules) {
    if (!entry.executable || entry.path.empty()) return 0;
    if (is_system_module(entry.path) || is_self_module(entry.path)) return 0;

    MapEntry header;
    if (!find_elf_header(entry, modules, &header)) return 0;
    ElfModuleInfo info = parse_elf_module(header, modules);
    if (!info.valid || info.jmprel == 0 || info.pltrelsz == 0 ||
        info.symtab == 0 || info.strtab == 0) {
        return 0;
    }

    int patched = 0;
    const bool audio_module = is_audio_module(entry.path);
    std::size_t rel_size  = info.is_64 ? sizeof(Elf64_Rel)  : sizeof(Elf32_Rel);
    std::size_t rela_size = info.is_64 ? sizeof(Elf64_Rela) : sizeof(Elf32_Rela);

    // DT_PLTREL is authoritative. Guessing from whether PLTRELSZ divides by
    // 16 or 24 misparses AArch64 RELA entries and can stop after the first
    // relocation, leaving the actual clock symbols untouched.
    int first_attempt = 0;
    int last_attempt = 1;
    if (info.plt_rel == DT_REL) {
        last_attempt = 0;
    } else if (info.plt_rel == DT_RELA) {
        first_attempt = 1;
        last_attempt = 1;
    } else {
        return 0;
    }
    for (int attempt = first_attempt; attempt <= last_attempt; ++attempt) {
        std::size_t entry_size = (attempt == 0) ? rel_size : rela_size;
        if (entry_size == 0 || info.pltrelsz % entry_size != 0) continue;

        std::size_t count = info.pltrelsz / entry_size;
        for (std::size_t i = 0; i < count; ++i) {
            uintptr_t r_offset = 0;
            uintptr_t r_info = 0;
            const void* rel_ptr = reinterpret_cast<const void*>(info.jmprel + i * entry_size);
            if (info.is_64) {
                if (attempt == 0) {
                    Elf64_Rel rel;
                    if (!read_mapped_value(modules,
                            reinterpret_cast<uintptr_t>(rel_ptr), &rel)) continue;
                    r_offset = static_cast<uintptr_t>(rel.r_offset);
                    r_info = static_cast<uintptr_t>(rel.r_info);
                } else {
                    Elf64_Rela rel;
                    if (!read_mapped_value(modules,
                            reinterpret_cast<uintptr_t>(rel_ptr), &rel)) continue;
                    r_offset = static_cast<uintptr_t>(rel.r_offset);
                    r_info = static_cast<uintptr_t>(rel.r_info);
                }
            } else {
                if (attempt == 0) {
                    Elf32_Rel rel;
                    if (!read_mapped_value(modules,
                            reinterpret_cast<uintptr_t>(rel_ptr), &rel)) continue;
                    r_offset = static_cast<uintptr_t>(rel.r_offset);
                    r_info = static_cast<uintptr_t>(rel.r_info);
                } else {
                    Elf32_Rela rel;
                    if (!read_mapped_value(modules,
                            reinterpret_cast<uintptr_t>(rel_ptr), &rel)) continue;
                    r_offset = static_cast<uintptr_t>(rel.r_offset);
                    r_info = static_cast<uintptr_t>(rel.r_info);
                }
            }

            // Only process JUMP_SLOT (PLT) relocations.
            uint32_t r_type = 0;
#if defined(__aarch64__)
            r_type = static_cast<uint32_t>(ELF64_R_TYPE(static_cast<uint64_t>(r_info)));
            if (r_type != R_AARCH64_JUMP_SLOT) continue;
#elif defined(__arm__)
            r_type = static_cast<uint32_t>(ELF32_R_TYPE(r_info));
            if (r_type != R_ARM_JUMP_SLOT) continue;
#elif defined(__i386__)
            r_type = static_cast<uint32_t>(ELF32_R_TYPE(r_info));
            if (r_type != R_386_JMP_SLOT) continue;
#elif defined(__x86_64__)
            r_type = static_cast<uint32_t>(ELF64_R_TYPE(static_cast<uint64_t>(r_info)));
            if (r_type != R_X86_64_JMP_SLOT) continue;
#else
            // Unknown ABI: accept any relocation type targeting our symbols.
#endif

            uintptr_t got_addr = info.load_bias + r_offset;

            uintptr_t sym_index = 0;
            if (info.is_64) {
                sym_index = ELF64_R_SYM(static_cast<uint64_t>(r_info));
            } else {
                sym_index = ELF32_R_SYM(r_info);
            }

            uintptr_t sym_addr = info.symtab +
                sym_index * (info.is_64 ? sizeof(Elf64_Sym) : sizeof(Elf32_Sym));

            char sym_name_buffer[32];
            const char* sym_name = nullptr;
            if (info.is_64) {
                Elf64_Sym sym{};
                if (!read_mapped_value(modules, sym_addr, &sym)) continue;
                if (read_mapped_symbol(modules, info.strtab + sym.st_name,
                                       sym_name_buffer, sizeof(sym_name_buffer))) {
                    sym_name = sym_name_buffer;
                }
            } else {
                Elf32_Sym sym{};
                if (!read_mapped_value(modules, sym_addr, &sym)) continue;
                if (read_mapped_symbol(modules, info.strtab + sym.st_name,
                                       sym_name_buffer, sizeof(sym_name_buffer))) {
                    sym_name = sym_name_buffer;
                }
            }

            if (sym_name == nullptr) continue;

            uintptr_t hook_addr = 0;
            if (symbol_name_matches(sym_name, "clock_gettime")) {
                hook_addr = reinterpret_cast<uintptr_t>(
                        audio_module ? &clock_gettime_audio : &clock_gettime);
            } else if (symbol_name_matches(sym_name, "clock_gettime64")) {
                hook_addr = reinterpret_cast<uintptr_t>(
                        audio_module ? &clock_gettime64_audio : &clock_gettime64);
            } else if (symbol_name_matches(sym_name, "gettimeofday")) {
                hook_addr = reinterpret_cast<uintptr_t>(
                        audio_module ? &gettimeofday_audio : &gettimeofday);
            } else if (symbol_name_matches(sym_name, "time")) {
                hook_addr = reinterpret_cast<uintptr_t>(audio_module ? &time_audio : &time);
            } else {
                continue;
            }

            if (hook_addr == 0) continue;

            uintptr_t current = 0;
            if (!read_mapped_value(modules, got_addr, &current)) continue;
            if (current == hook_addr) continue;  // already patched

            if (patch_got_slot(got_addr, hook_addr, modules)) {
                ++patched;
            }
        }
        if (patched > 0) break;
    }

    if (patched > 0 && audio_module) {
        g_audio_modules.fetch_add(1, std::memory_order_relaxed);
    }
    if (patched > 0 && is_art_runtime(entry.path)) {
        g_art_patched.store(true, std::memory_order_release);
    }
    return patched;
}

// ---------------------------------------------------------------------------
// Resolve the genuine libc functions.
//
// dlsym(RTLD_NEXT) depends on the global load order: it can land on an
// interposed shim or on nothing at all, and that is exactly how the hook
// started returning -1. An explicit libc.so handle always resolves inside
// libc itself, so it is tried first; RTLD_NEXT stays as the fallback.
// ---------------------------------------------------------------------------

static bool resolve_original_functions() {
    if (g_libc_handle == nullptr) {
        g_libc_handle = dlopen("libc.so", RTLD_NOW | RTLD_LOCAL);
    }
    if (g_libc_handle != nullptr) {
        g_orig_clock_gettime = reinterpret_cast<ClockGetTimeFn>(
            dlsym(g_libc_handle, "clock_gettime"));
        g_orig_clock_gettime64 = reinterpret_cast<ClockGetTimeFn>(
            dlsym(g_libc_handle, "clock_gettime64"));
        g_orig_gettimeofday = reinterpret_cast<GetTimeOfDayFn>(
            dlsym(g_libc_handle, "gettimeofday"));
        g_orig_time = reinterpret_cast<TimeFn>(
            dlsym(g_libc_handle, "time"));
    }

    if (g_orig_clock_gettime == nullptr) {
        g_orig_clock_gettime = reinterpret_cast<ClockGetTimeFn>(
            dlsym(RTLD_NEXT, "clock_gettime"));
    }
    if (g_orig_clock_gettime64 == nullptr) {
        g_orig_clock_gettime64 = reinterpret_cast<ClockGetTimeFn>(
            dlsym(RTLD_NEXT, "clock_gettime64"));
    }
    if (g_orig_gettimeofday == nullptr) {
        g_orig_gettimeofday = reinterpret_cast<GetTimeOfDayFn>(
            dlsym(RTLD_NEXT, "gettimeofday"));
    }
    if (g_orig_time == nullptr) {
        g_orig_time = reinterpret_cast<TimeFn>(
            dlsym(RTLD_NEXT, "time"));
    }

    // At least one clock entry point is required: without it the hook cannot
    // answer a monotonic read and the engine must not pretend it is ready.
    return g_orig_clock_gettime != nullptr || g_orig_clock_gettime64 != nullptr;
}

// ---------------------------------------------------------------------------
// dlopen interposition with RTLD_GLOBAL
// ---------------------------------------------------------------------------

static void install_dlopen_interposition() {
    Dl_info info;
    if (dladdr(reinterpret_cast<void*>(&installTimeHooks), &info)) {
        if (info.dli_fname != nullptr && info.dli_fname[0] != '\0') {
            android_dlopen_ext(info.dli_fname, RTLD_GLOBAL, nullptr);
        }
    }
}

} // namespace

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

bool installTimeHooks() {
    std::lock_guard<std::mutex> lock(g_hook_mutex);

    if (!resolve_original_functions()) return false;
    // The base is prepared once. Re-installing must not reset the virtual
    // clock: that would throw away the speed and the jump the user set.
    if (!g_time_base_ready) {
        if (!initialize_time_base()) return false;
        g_time_base_ready = true;
    }

    int total_patched = 0;
    std::vector<MapEntry> modules = read_self_maps();
    for (const MapEntry& entry : modules) {
        total_patched += patch_module_got(entry, modules);
    }

    install_dlopen_interposition();

    // The hook has to answer a monotonic read. If it cannot, the engine must
    // report "unavailable" instead of leaving a broken clock in the process.
    // The implementation is called directly: the exported symbol can bind to
    // the libc one through the PLT, and that would test the wrong function.
    struct timespec probe;
    std::memset(&probe, 0, sizeof(probe));
    if (clock_gettime_impl(CLOCK_MONOTONIC, &probe, false) != 0 || probe.tv_sec <= 0) {
        return false;
    }

    // A resolved libc symbol is not proof that any module was interposed.
    // The FIRST successful install must patch a real slot. A later install may
    // legitimately patch zero because every slot is already ours; that is an
    // idempotent success, not "time hooks unavailable".
    if (total_patched == 0 && !g_hooks_verified) return false;
    g_hooks_verified = true;
    return true;
}

/**
 * Hooks the libraries that were loaded after the first install.
 *
 * The clock of a game often lives in a library that arrives late: the audio
 * stack, the streaming modules, the IL2CPP runtime. A one-shot install would
 * miss them and the speed hack would look like it does nothing.
 *
 * The virtual clock is NOT touched here: the speed and the jump the user set
 * stay exactly where they are, only the new modules join the hook. A slot
 * that is already patched is skipped, so this is safe to call every time.
 *
 * @return the number of slots that were patched by this call
 */
int patchNewModules() {
    std::lock_guard<std::mutex> lock(g_hook_mutex);
    if (!g_time_base_ready) return 0;
    int patched = 0;
    std::vector<MapEntry> modules = read_self_maps();
    for (const MapEntry& entry : modules) {
        patched += patch_module_got(entry, modules);
    }
    return patched;
}

void setTimeScale(double scale) {
    if (scale < 0.0) scale = 0.0;
    std::lock_guard<std::mutex> lock(g_hook_mutex);
    uint64_t mono_virtual = 0;
    uint64_t wall_virtual = 0;
    if (!compute_monotonic_virtual_ns(&mono_virtual)) {
        mono_virtual = g_base_mono_virtual_ns.load(std::memory_order_acquire);
    }
    if (!compute_realtime_virtual_ns(&wall_virtual)) {
        wall_virtual = g_base_wall_virtual_ns.load(std::memory_order_acquire);
    }
    const uint64_t mono_now = raw_monotonic_ns();
    const uint64_t wall_now = raw_realtime_ns();
    if (mono_now != 0) g_base_mono_real_ns.store(mono_now, std::memory_order_release);
    if (wall_now != 0) g_base_wall_real_ns.store(wall_now, std::memory_order_release);
    g_base_mono_virtual_ns.store(mono_virtual, std::memory_order_release);
    g_base_wall_virtual_ns.store(wall_virtual, std::memory_order_release);
    g_time_scale.store(scale, std::memory_order_release);
}

double timeScale() {
    return g_time_scale.load(std::memory_order_acquire);
}

void jumpTime(double seconds) {
    if (seconds <= 0.0) return;
    std::lock_guard<std::mutex> lock(g_hook_mutex);
    uint64_t mono_virtual = 0;
    uint64_t wall_virtual = 0;
    if (!compute_monotonic_virtual_ns(&mono_virtual)) {
        mono_virtual = g_base_mono_virtual_ns.load(std::memory_order_acquire);
    }
    if (!compute_realtime_virtual_ns(&wall_virtual)) {
        wall_virtual = g_base_wall_virtual_ns.load(std::memory_order_acquire);
    }
    const uint64_t add_ns = static_cast<uint64_t>(seconds * 1000000000.0);
    g_base_mono_virtual_ns.store(mono_virtual + add_ns, std::memory_order_release);
    g_base_wall_virtual_ns.store(wall_virtual + add_ns, std::memory_order_release);
}

void freezeClock(bool on) {
    std::lock_guard<std::mutex> lock(g_hook_mutex);
    uint64_t mono_virtual = 0;
    uint64_t wall_virtual = 0;
    if (!compute_monotonic_virtual_ns(&mono_virtual)) {
        mono_virtual = g_base_mono_virtual_ns.load(std::memory_order_acquire);
    }
    if (!compute_realtime_virtual_ns(&wall_virtual)) {
        wall_virtual = g_base_wall_virtual_ns.load(std::memory_order_acquire);
    }
    if (on) {
        g_base_mono_virtual_ns.store(mono_virtual, std::memory_order_release);
        g_base_wall_virtual_ns.store(wall_virtual, std::memory_order_release);
        g_clock_frozen.store(true, std::memory_order_release);
    } else {
        // Keep the frozen virtual value as the new base, then resume from the
        // current real time so no wall-clock interval is lost or repeated.
        const uint64_t mono_now = raw_monotonic_ns();
        const uint64_t wall_now = raw_realtime_ns();
        if (mono_now != 0) g_base_mono_real_ns.store(mono_now, std::memory_order_release);
        if (wall_now != 0) g_base_wall_real_ns.store(wall_now, std::memory_order_release);
        g_base_mono_virtual_ns.store(mono_virtual, std::memory_order_release);
        g_base_wall_virtual_ns.store(wall_virtual, std::memory_order_release);
        g_clock_frozen.store(false, std::memory_order_release);
    }
}

bool clockFrozen() {
    return g_clock_frozen.load(std::memory_order_acquire);
}

void setAudioSync(bool on) {
    g_audio_sync.store(on, std::memory_order_release);
}

bool audioSync() {
    return g_audio_sync.load(std::memory_order_acquire);
}

int audioClockModules() {
    return g_audio_modules.load(std::memory_order_relaxed);
}

bool artClockHooked() {
    return g_art_patched.load(std::memory_order_acquire);
}

} // namespace yinetsu
