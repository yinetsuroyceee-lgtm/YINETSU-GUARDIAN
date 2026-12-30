#include "native_engine.h"

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <fcntl.h>
#include <fstream>
#include <iomanip>
#include <iterator>
#include <limits>
#include <map>
#include <mutex>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <sstream>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#if defined(__has_include)
#  if __has_include("time_hooks.h")
#    include "time_hooks.h"
#    define YINETSU_HAS_TIME_HOOKS 1
#  endif
#endif

#ifndef YINETSU_NATIVE_VERSION
/**
 * Engine build stamp.
 *
 * The agent sends it to the Guardian app, so a target that still carries an
 * OLD engine is detected instead of silently running the slow scanner. The
 * number changes with every engine release.
 */
#define YINETSU_NATIVE_VERSION "5.4.17-playwall-got-fix"
#endif

namespace yinetsu {
namespace {

/**
 * Monotonic clock that NEVER throws.
 *
 * std::chrono::steady_clock::now() throws std::system_error when
 * clock_gettime() fails. That exception crossed the JNI boundary, where it
 * turns into std::terminate and kills the whole target process (SIGABRT).
 * The engine read the clock from the very library it interposed, so a single
 * failed clock read took the game down.
 *
 * The syscall path is used instead: it is the kernel entry point, it is not
 * routed through the PLT, and it cannot be affected by the hook. If even the
 * kernel refuses the read, the last known value is reused instead of
 * throwing.
 */
std::chrono::steady_clock::time_point steadyNow() {
    static std::atomic<long long> last_ns{0};
    struct timespec ts;
    std::memset(&ts, 0, sizeof(ts));
#if defined(SYS_clock_gettime)
    if (::syscall(SYS_clock_gettime, CLOCK_MONOTONIC, &ts) == 0) {
        const long long ns = static_cast<long long>(ts.tv_sec) * 1000000000LL +
                             static_cast<long long>(ts.tv_nsec);
        last_ns.store(ns, std::memory_order_relaxed);
        return std::chrono::steady_clock::time_point(
            std::chrono::duration_cast<std::chrono::steady_clock::duration>(
                std::chrono::nanoseconds(ns)));
    }
#endif
    return std::chrono::steady_clock::time_point(
        std::chrono::duration_cast<std::chrono::steady_clock::duration>(
            std::chrono::nanoseconds(last_ns.load(std::memory_order_relaxed))));
}

constexpr std::size_t kMaxTransferBytes = 16u * 1024u * 1024u;
/** How many rows the live feed keeps for the progressive result stream. */
constexpr std::size_t kMaxLiveRows = 8192;
volatile std::uint8_t gSelfMarker = 0x59;

std::string trimLeft(const std::string& value) {
    std::size_t index = 0;
    while (index < value.size() && (value[index] == ' ' || value[index] == '\t')) {
        ++index;
    }
    return value.substr(index);
}

/**
 * Strict hex parser for the addresses inside /proc/<pid>/maps.
 *
 * The maps line holds the range as ONE token ("START-END"), so it must never
 * be read with a stream: `>>` would stop at the dash and the second half
 * would be parsed as a negative number, which silently produced a mapping
 * that spans exabytes.
 */
bool parseMapAddress(const std::string& text, std::uint64_t* output) {
    if (output == nullptr || text.empty()) return false;
    std::uint64_t value = 0;
    for (const char character : text) {
        int digit = 0;
        if (character >= '0' && character <= '9') digit = character - '0';
        else if (character >= 'a' && character <= 'f') digit = character - 'a' + 10;
        else if (character >= 'A' && character <= 'F') digit = character - 'A' + 10;
        else return false;
        value = (value << 4) | static_cast<std::uint64_t>(digit);
    }
    *output = value;
    return true;
}

std::string readProcessName(int pid) {
    {
        std::ifstream input("/proc/" + std::to_string(pid) + "/cmdline", std::ios::binary);
        if (input) {
            std::string raw((std::istreambuf_iterator<char>(input)), std::istreambuf_iterator<char>());
            const std::size_t end = raw.find('\0');
            if (end != std::string::npos) raw.resize(end);
            if (!raw.empty()) return raw;
        }
    }

    std::ifstream input("/proc/" + std::to_string(pid) + "/comm");
    if (input) {
        std::string name;
        std::getline(input, name);
        if (!name.empty()) return name;
    }
    return "unknown";
}

void setResult(AccessResult* result, AccessStatus status, const std::string& message,
                std::size_t transferred = 0) {
    if (result == nullptr) return;
    result->status = status;
    result->message = message;
    result->bytesTransferred = transferred;
}

/**
 * Parses one /proc/<pid>/maps line without a string stream.
 *
 * The old parser built an istringstream per line and read five columns from
 * it. A game can have thousands of mappings and the editor parses the file on
 * every memory read, so the stream setup was a measurable part of the "the
 * addresses take forever to appear" delay.
 *
 * Format: "START-END perms offset dev inode [path]"
 */
bool parseMapsLine(const std::string& line, MapRegion* region) {
    if (region == nullptr) return false;
    std::size_t cursor = 0;
    const std::size_t length = line.size();

    auto skipSpaces = [&]() {
        while (cursor < length && (line[cursor] == ' ' || line[cursor] == '\t')) ++cursor;
    };
    auto token = [&]() -> std::string {
        skipSpaces();
        const std::size_t start = cursor;
        while (cursor < length && line[cursor] != ' ' && line[cursor] != '\t') ++cursor;
        return line.substr(start, cursor - start);
    };

    const std::string range = token();
    if (range.empty()) return false;
    const std::size_t dash = range.find('-');
    if (dash == std::string::npos || dash == 0 || dash + 1 >= range.size()) return false;

    std::uint64_t start = 0;
    std::uint64_t end = 0;
    if (!parseMapAddress(range.substr(0, dash), &start)) return false;
    if (!parseMapAddress(range.substr(dash + 1), &end)) return false;
    if (end <= start) return false;

    const std::string permissions = token();
    if (permissions.size() < 4) return false;

    // Skip the offset, device and inode columns; only the path is useful.
    token();
    token();
    token();

    skipSpaces();
    std::string path = cursor < length ? line.substr(cursor) : std::string();
    path = trimLeft(path);

    region->start = start;
    region->end = end;
    region->readable = permissions[0] == 'r';
    region->writable = permissions[1] == 'w';
    region->executable = permissions[2] == 'x';
    region->path = path;
    return true;
}

/** True when /proc/<pid>/maps can be opened by this process. */
bool mapsReadable(int pid) {
    if (pid <= 0) return false;
    const std::string path = "/proc/" + std::to_string(pid) + "/maps";
    const int handle = ::open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (handle < 0) return false;
    ::close(handle);
    return true;
}

} // namespace

MemoryEngine& MemoryEngine::instance() {
    static MemoryEngine engine;
    return engine;
}

std::vector<MapRegion> MemoryEngine::readMaps(int pid, AccessResult* result) const {
    std::vector<MapRegion> maps;
    if (pid <= 0) {
        setResult(result, AccessStatus::InvalidPid, "invalid process id");
        return maps;
    }

    std::ifstream input("/proc/" + std::to_string(pid) + "/maps");
    if (!input) {
        const int error = errno;
        setResult(result,
                  error == EACCES ? AccessStatus::PermissionDenied : AccessStatus::MapsUnavailable,
                  std::strerror(error));
        return maps;
    }

    std::string line;
    while (std::getline(input, line)) {
        MapRegion region;
        if (!parseMapsLine(line, &region)) continue;
        maps.push_back(region);
    }

    if (maps.empty()) {
        setResult(result, AccessStatus::MapsUnavailable, "no readable map entries");
    } else {
        setResult(result, AccessStatus::Ok, "ok", maps.size());
    }
    return maps;
}

std::vector<MapRegion> MemoryEngine::readMapsCached(int pid, AccessResult* result) const {
    // The maps of a process change rarely (a new library is loaded, a region
    // is unmapped). A one second cache removes the /proc parse from every
    // single memory read without ever serving a really stale map.
    constexpr auto kCacheLifetime = std::chrono::milliseconds(1000);
    {
        std::lock_guard<std::mutex> lock(mapsMutex);
        if (mapsPid == pid && !mapsCache.empty() &&
            steadyNow() - mapsStamp < kCacheLifetime) {
            if (result != nullptr) {
                setResult(result, AccessStatus::Ok, "ok", mapsCache.size());
            }
            return mapsCache;
        }
    }

    AccessResult fresh;
    std::vector<MapRegion> maps = readMaps(pid, &fresh);
    {
        std::lock_guard<std::mutex> lock(mapsMutex);
        mapsCache = maps;
        mapsPid = pid;
        mapsStamp = steadyNow();
    }
    if (result != nullptr) *result = fresh;
    return maps;
}

bool MemoryEngine::rangeAllowed(const std::vector<MapRegion>& maps, std::uint64_t address,
                                std::size_t length, bool forWrite,
                                std::string* reason) const {
    if (address == 0 || length == 0) {
        if (reason != nullptr) *reason = "address and length must be non-zero";
        return false;
    }
    if (address > std::numeric_limits<std::uintptr_t>::max() ||
        length - 1 > std::numeric_limits<std::uint64_t>::max() - address) {
        if (reason != nullptr) *reason = "address range overflows this ABI";
        return false;
    }

    const std::uint64_t end = address + length;
    std::uint64_t cursor = address;
    for (const MapRegion& region : maps) {
        if (region.end <= cursor) continue;
        if (region.start >= end) break;
        if (region.start > cursor) {
            if (reason != nullptr) *reason = "range crosses an unmapped gap";
            return false;
        }
        if (forWrite ? !region.writable : !region.readable) {
            if (reason != nullptr) {
                *reason = forWrite ? "range is not writable in the target maps"
                                   : "range is not readable in the target maps";
            }
            return false;
        }
        cursor = std::min(end, region.end);
        if (cursor == end) return true;
    }

    if (reason != nullptr) *reason = "range is not fully mapped";
    return false;
}

std::vector<ProcessRecord> MemoryEngine::listProcesses() const {
    std::vector<ProcessRecord> processes;
    DIR* directory = opendir("/proc");
    if (directory == nullptr) return processes;

    const uid_t ownUid = geteuid();
    while (dirent* entry = readdir(directory)) {
        if (entry->d_name[0] < '0' || entry->d_name[0] > '9') continue;

        char* end = nullptr;
        const long parsedPid = std::strtol(entry->d_name, &end, 10);
        if (end == entry->d_name || *end != '\0' || parsedPid <= 0 || parsedPid > INT32_MAX) {
            continue;
        }

        const int pid = static_cast<int>(parsedPid);
        struct stat processStat {};
        const std::string procPath = "/proc/" + std::to_string(pid);
        if (stat(procPath.c_str(), &processStat) != 0) continue;

        ProcessRecord record;
        record.pid = pid;
        record.uid = processStat.st_uid;
        record.sameUid = record.uid == ownUid;
        // Only the ACCESS is needed here. Parsing the whole map file of every
        // process turned the process picker into a multi second freeze.
        record.mapsVisible = mapsReadable(pid);
        record.name = readProcessName(pid);
        processes.push_back(record);
    }
    closedir(directory);

    std::sort(processes.begin(), processes.end(), [](const ProcessRecord& left, const ProcessRecord& right) {
        if (left.sameUid != right.sameUid) return left.sameUid;
        return left.pid < right.pid;
    });
    return processes;
}

AccessResult MemoryEngine::probeProcess(int pid, std::string* detail) const {
    AccessResult result;
    if (pid <= 0) {
        setResult(&result, AccessStatus::InvalidPid, "invalid process id");
        if (detail != nullptr) *detail = result.message;
        return result;
    }

    AccessResult mapsResult;
    const std::vector<MapRegion> maps = readMaps(pid, &mapsResult);
    if (maps.empty()) {
        result = mapsResult;
        if (detail != nullptr) *detail = result.message;
        return result;
    }

    for (const MapRegion& region : maps) {
        if (!region.readable || region.end <= region.start) continue;
        if (region.path == "[vvar]" || region.path == "[vsyscall]") continue;

        std::uint8_t byte = 0;
        iovec local {&byte, sizeof(byte)};
        iovec remote {reinterpret_cast<void*>(static_cast<std::uintptr_t>(region.start)), sizeof(byte)};
        const ssize_t transferred = process_vm_readv(pid, &local, 1, &remote, 1, 0);
        if (transferred == static_cast<ssize_t>(sizeof(byte))) {
            setResult(&result, AccessStatus::Ok, "process_vm_readv access confirmed", 1);
            if (detail != nullptr) {
                std::ostringstream stream;
                stream << "readable at 0x" << std::hex << region.start;
                *detail = stream.str();
            }
            return result;
        }
    }

    setResult(&result, AccessStatus::PermissionDenied,
              std::string("process_vm_readv denied: ") + std::strerror(errno));
    if (detail != nullptr) *detail = result.message;
    return result;
}

AccessResult MemoryEngine::readMemory(int pid, std::uint64_t address, std::size_t length,
                                       std::vector<std::uint8_t>* output) const {
    AccessResult result;
    if (output == nullptr) {
        setResult(&result, AccessStatus::InvalidLength, "output buffer is null");
        return result;
    }
    output->clear();
    if (length == 0 || length > kMaxTransferBytes) {
        setResult(&result, AccessStatus::InvalidLength, "invalid transfer length");
        return result;
    }

    AccessResult mapsResult;
    std::vector<MapRegion> maps = readMapsCached(pid, &mapsResult);
    if (maps.empty()) return mapsResult;

    std::string reason;
    if (!rangeAllowed(maps, address, length, false, &reason)) {
        // The cached map may be a tick old: a stale answer must never block a
        // read that the fresh map allows.
        AccessResult freshResult;
        std::vector<MapRegion> fresh = readMaps(pid, &freshResult);
        if (!fresh.empty() && rangeAllowed(fresh, address, length, false, &reason)) {
            maps.swap(fresh);
        } else {
            setResult(&result, AccessStatus::InvalidAddress, reason);
            return result;
        }
    }

    output->resize(length);
    iovec local {output->data(), length};
    iovec remote {reinterpret_cast<void*>(static_cast<std::uintptr_t>(address)), length};
    const ssize_t transferred = process_vm_readv(pid, &local, 1, &remote, 1, 0);
    if (transferred < 0) {
        setResult(&result, AccessStatus::PermissionDenied,
                  std::string("process_vm_readv failed: ") + std::strerror(errno));
        output->clear();
        return result;
    }
    if (static_cast<std::size_t>(transferred) != length) {
        setResult(&result, AccessStatus::ReadFailed, "short process_vm_readv transfer", transferred);
        output->clear();
        return result;
    }

    setResult(&result, AccessStatus::Ok, "ok", length);
    return result;
}

AccessResult MemoryEngine::writeMemory(int pid, std::uint64_t address,
                                        const std::vector<std::uint8_t>& input) const {
    AccessResult result;
    if (input.empty() || input.size() > kMaxTransferBytes) {
        setResult(&result, AccessStatus::InvalidLength, "invalid transfer length");
        return result;
    }

    AccessResult mapsResult;
    std::vector<MapRegion> maps = readMapsCached(pid, &mapsResult);
    if (maps.empty()) return mapsResult;

    std::string reason;
    if (!rangeAllowed(maps, address, input.size(), true, &reason)) {
        AccessResult freshResult;
        std::vector<MapRegion> fresh = readMaps(pid, &freshResult);
        if (!fresh.empty() && rangeAllowed(fresh, address, input.size(), true, &reason)) {
            maps.swap(fresh);
        } else {
            setResult(&result, AccessStatus::InvalidAddress, reason);
            return result;
        }
    }

    iovec local {const_cast<std::uint8_t*>(input.data()), input.size()};
    iovec remote {reinterpret_cast<void*>(static_cast<std::uintptr_t>(address)), input.size()};
    const ssize_t transferred = process_vm_writev(pid, &local, 1, &remote, 1, 0);
    if (transferred < 0) {
        setResult(&result, AccessStatus::PermissionDenied,
                  std::string("process_vm_writev failed: ") + std::strerror(errno));
        return result;
    }
    if (static_cast<std::size_t>(transferred) != input.size()) {
        setResult(&result, AccessStatus::WriteFailed, "short process_vm_writev transfer", transferred);
        return result;
    }

    // Read-back verification: a write that did not land is a failed write.
    const std::size_t verifyLength =
        std::min(input.size(), static_cast<std::size_t>(64u * 1024u));
    std::vector<std::uint8_t> verify(verifyLength);
    iovec verifyLocal {verify.data(), verifyLength};
    iovec verifyRemote {
        reinterpret_cast<void*>(static_cast<std::uintptr_t>(address)), verifyLength};
    const ssize_t verified = process_vm_readv(pid, &verifyLocal, 1, &verifyRemote, 1, 0);
    if (verified != static_cast<ssize_t>(verifyLength) ||
        std::memcmp(verify.data(), input.data(), verifyLength) != 0) {
        setResult(&result, AccessStatus::WriteFailed, "write verification failed");
        return result;
    }

    setResult(&result, AccessStatus::Ok, "ok", input.size());
    return result;
}

AccessResult MemoryEngine::selfTest(std::string* detail) const {
    AccessResult result;
    const auto address = static_cast<std::uint64_t>(reinterpret_cast<std::uintptr_t>(&gSelfMarker));

    std::uint8_t observed = 0;
    iovec localRead {&observed, sizeof(observed)};
    iovec remoteRead {reinterpret_cast<void*>(static_cast<std::uintptr_t>(address)), sizeof(observed)};
    const ssize_t readCount = process_vm_readv(getpid(), &localRead, 1, &remoteRead, 1, 0);
    if (readCount != static_cast<ssize_t>(sizeof(observed))) {
        setResult(&result, AccessStatus::PermissionDenied,
                  std::string("self read failed: ") + std::strerror(errno));
        if (detail != nullptr) *detail = result.message;
        return result;
    }

    iovec localWrite {const_cast<std::uint8_t*>(&observed), sizeof(observed)};
    iovec remoteWrite {reinterpret_cast<void*>(static_cast<std::uintptr_t>(address)), sizeof(observed)};
    const ssize_t writeCount = process_vm_writev(getpid(), &localWrite, 1, &remoteWrite, 1, 0);
    if (writeCount != static_cast<ssize_t>(sizeof(observed))) {
        setResult(&result, AccessStatus::PermissionDenied,
                  std::string("self write failed: ") + std::strerror(errno));
        if (detail != nullptr) *detail = result.message;
        return result;
    }

    std::ostringstream stream;
    stream << "read=ok write=ok marker=0x" << std::hex << static_cast<unsigned int>(observed);
    setResult(&result, AccessStatus::Ok, stream.str(), sizeof(observed));
    if (detail != nullptr) *detail = stream.str();
    return result;
}

std::vector<std::uint64_t> MemoryEngine::scanValue(int pid, std::uint64_t value, std::size_t width,
                                                    std::size_t limit, AccessResult* result) const {
    std::vector<std::uint64_t> hits;
    if (pid <= 0) {
        setResult(result, AccessStatus::InvalidPid, "invalid process id");
        return hits;
    }
    if (width != 1 && width != 2 && width != 4 && width != 8) {
        setResult(result, AccessStatus::InvalidLength, "value width must be 1, 2, 4 or 8 bytes");
        return hits;
    }
    if (limit == 0) limit = 512;

    AccessResult mapsResult;
    const std::vector<MapRegion> maps = readMaps(pid, &mapsResult);
    if (maps.empty()) {
        setResult(result, mapsResult.status, mapsResult.message);
        return hits;
    }

    std::uint8_t pattern[8];
    for (std::size_t index = 0; index < width; ++index) {
        pattern[index] = static_cast<std::uint8_t>((value >> (8 * index)) & 0xffu);
    }

    std::size_t scanned = 0;
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        lastScanBytes = 0;
    }
    std::vector<std::uint8_t> buffer(1u << 20);
    for (const MapRegion& region : maps) {
        if (!region.readable) continue;
        // Kernel and signal bookkeeping pages produce false positives on every scan.
        if (region.path.rfind("[vvar", 0) == 0 || region.path.rfind("[vclock", 0) == 0 ||
            region.path.rfind("[vdso", 0) == 0 || region.path.rfind("[vsyscall", 0) == 0) {
            continue;
        }
        const std::uint64_t span = region.end - region.start;
        if (span == 0) continue;
        const std::size_t length = static_cast<std::size_t>(span);

        for (std::size_t offset = 0; offset < length; offset += buffer.size()) {
            const std::size_t chunk = std::min(buffer.size(), length - offset);
            const std::uint64_t address = region.start + offset;
            iovec local {buffer.data(), chunk};
            iovec remote {reinterpret_cast<void*>(static_cast<std::uintptr_t>(address)), chunk};
            const ssize_t transferred = process_vm_readv(pid, &local, 1, &remote, 1, 0);
            if (transferred <= 0) continue;
            const std::size_t available = static_cast<std::size_t>(transferred);
            for (std::size_t index = 0; index + width <= available; ++index) {
                if (std::memcmp(buffer.data() + index, pattern, width) == 0) {
                    hits.push_back(address + index);
                    if (hits.size() >= limit) {
                        const std::size_t totalScanned = scanned + available;
                        {
                            std::lock_guard<std::mutex> lock(stateMutex);
                            lastScanBytes = totalScanned;
                        }
                        setResult(result, AccessStatus::Ok, "hit limit reached", totalScanned);
                        return hits;
                    }
                }
            }
            scanned += available;
        }
    }

    {
        std::lock_guard<std::mutex> lock(stateMutex);
        lastScanBytes = scanned;
    }
    setResult(result, AccessStatus::Ok, "scan complete", scanned);
    return hits;
}

/**
 * Publishes a batch of hits to the live feed.
 *
 * One lock for the whole batch: the old code took the lock PER HIT, so a
 * dense scan of 50000 hits took 50000 locks and the eight workers fought
 * over that one mutex. The feed is a preview, so it never needed that
 * precision.
 */
void MemoryEngine::publishLiveHits(const ScanHit* hits, std::size_t count) {
    if (hits == nullptr || count == 0) return;
    std::lock_guard<std::mutex> lock(liveMutex);
    liveTotal += count;
    for (std::size_t index = 0; index < count; ++index) {
        if (liveHits.size() >= kMaxLiveRows) break;
        liveHits.push_back(hits[index]);
    }
}

void MemoryEngine::publishLiveHit(const ScanHit& hit) {
    std::lock_guard<std::mutex> lock(liveMutex);
    ++liveTotal;
    if (liveHits.size() < kMaxLiveRows) liveHits.push_back(hit);
}

void MemoryEngine::resetLiveFeed() {
    std::lock_guard<std::mutex> lock(liveMutex);
    liveHits.clear();
    liveTotal = 0;
    liveBytes.store(0, std::memory_order_relaxed);
    // 5.4.3: the cold page telemetry belongs to the run that starts now.
    liveColdBytes.store(0, std::memory_order_relaxed);
    liveFileBytes.store(0, std::memory_order_relaxed);
    liveDone = false;
    liveError.clear();
}

void MemoryEngine::clearResults() {
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        results.clear();
        snapshot.clear();
        lastResultCount = 0;
        activeResultLimit = 50000;
        lastMessageValue = "results cleared";
    }
    {
        std::lock_guard<std::mutex> lock(liveMutex);
        liveHits.clear();
        liveTotal = 0;
        liveDone = true;
        liveError.clear();
    }
}

MemoryEngine::ScanProgress MemoryEngine::scanProgress() const {
    ScanProgress progress;
    {
        std::lock_guard<std::mutex> lock(liveMutex);
        progress.rows = liveHits.size();
        progress.total = liveTotal;
        progress.bytes = liveBytes.load(std::memory_order_relaxed);
        progress.done = liveDone;
        progress.error = liveError;
    }
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        progress.elapsedMs = lastScanMillisValue;
        progress.workers = lastScanWorkersValue;
        progress.path = lastScanPathValue;
    }
    // 5.4.3: the cold page telemetry of the run.
    progress.coldBytesSkipped = liveColdBytes.load(std::memory_order_relaxed);
    progress.fileBytesWalked = liveFileBytes.load(std::memory_order_relaxed);
    return progress;
}

std::vector<ScanHit> MemoryEngine::liveRows(std::size_t offset, std::size_t max) const {
    std::vector<ScanHit> rows;
    std::lock_guard<std::mutex> lock(liveMutex);
    if (offset >= liveHits.size() || max == 0) return rows;
    const std::size_t end = std::min(liveHits.size(), offset + max);
    rows.assign(liveHits.begin() + static_cast<std::ptrdiff_t>(offset),
                liveHits.begin() + static_cast<std::ptrdiff_t>(end));
    return rows;
}

/**
 * A page of the FULL result set of the last scan or refine.
 *
 * The wire carries one page, the engine keeps every match. The panel asks for
 * the next page when the user wants to see more, so a result that is outside
 * the first page does not look like a result that disappeared.
 */
std::vector<ScanHit> MemoryEngine::resultRows(std::size_t offset, std::size_t count) const {
    std::vector<ScanHit> rows;
    std::lock_guard<std::mutex> lock(stateMutex);
    if (offset >= results.size() || count == 0) return rows;
    const std::size_t end = std::min(results.size(), offset + count);
    rows.assign(results.begin() + static_cast<std::ptrdiff_t>(offset),
                results.begin() + static_cast<std::ptrdiff_t>(end));
    return rows;
}

/** The message of the last run: the telemetry of the scan or the refine. */
std::string MemoryEngine::lastMessage() const {
    std::lock_guard<std::mutex> lock(stateMutex);
    return lastMessageValue;
}

std::string MemoryEngine::buildInfo() const {    std::ostringstream stream;
    stream << "Yinetsu Native " << YINETSU_NATIVE_VERSION;
#if defined(__aarch64__)
    stream << " • arm64-v8a";
#elif defined(__arm__)
    stream << " • armeabi-v7a";
#elif defined(__i386__)
    stream << " • x86";
#elif defined(__x86_64__)
    stream << " • x86_64";
#else
    stream << " • unknown-abi";
#endif
    stream << " • " << (sizeof(void*) * 8u) << "-bit";
#ifdef __ANDROID_API__
    stream << " • API " << __ANDROID_API__;
#endif
    return stream.str();
}

/* ==========================================================================
   Yinetsu 5.0 scanner core
   Multi type scans (byte/word/dword/qword/float/double/xor/auto), range,
   group, unknown/fuzzy, AoB, text, address mask, pointer search, region
   filters, edit/fill/revert and block operations.
   ========================================================================== */

namespace {

constexpr std::size_t kChunkBytes = 1u << 20;
/** Hard ceiling for the refine working set (one entry is 32 bytes). */
/** Visible rows kept for an unknown scan; the baseline keeps every slot. */
constexpr std::size_t kMaxVisibleHits = 20000;
constexpr std::size_t kMaxGroupSize = 65536;
/**
 * The window of the neighbour capture (the "struct grab").
 *
 * 64 KiB is 16384 dword slots: a whole inventory struct fits in it, and the
 * reply stays small enough for one JSON frame.
 */
constexpr std::size_t kMaxNeighborSpan = 64u * 1024u;
/** Hard ceiling for the rows of one neighbour capture. */
constexpr std::size_t kMaxNeighborRows = 16384;
/** How many matches an exact/range scan is allowed to store. */
constexpr std::size_t kDefaultMaxResults = 50000;
constexpr std::size_t kMinMaxResults = 1;
/**
 * The budget the per-type split is based on when the result cap is off.
 */
constexpr std::size_t kAutoBudgetReference = 1u << 18;
/** Baseline (unknown scan) size limits. */
constexpr std::size_t kDefaultBaselineEntries = 200000;
constexpr std::size_t kMinBaselineEntries = 1024;
constexpr std::size_t kMaxBaselineEntries = 1000000;

struct Spec {
    std::string mode = "exact";
    std::string type = "dword";
    std::string value;
    double minValue = 0.0;
    double maxValue = 0.0;
    bool outside = false;
    std::vector<std::string> values;
    std::size_t groupSize = 512;
    bool ordered = false;
    std::string pattern;
    std::string text;
    std::string encoding = "utf8";
    std::string address;
    std::string mask;
    std::vector<std::uint64_t> targets;
    std::size_t maxOffset = 4096;
    std::size_t width = 4;
    std::vector<std::uint64_t> addrs;
    std::string increment;
    int xorKey = 0;
    std::uint32_t regions = 0;
    std::size_t maxResults = kDefaultMaxResults;
};

std::string trimText(const std::string& value) {
    std::size_t begin = 0;
    std::size_t end = value.size();
    while (begin < end && std::isspace(static_cast<unsigned char>(value[begin]))) ++begin;
    while (end > begin && std::isspace(static_cast<unsigned char>(value[end - 1]))) --end;
    return value.substr(begin, end - begin);
}

std::map<std::string, std::string> parseSpecMap(const std::string& text) {
    std::map<std::string, std::string> values;
    std::size_t cursor = 0;
    while (cursor <= text.size()) {
        const std::size_t separator = text.find(';', cursor);
        const std::string piece = trimText(text.substr(cursor, separator == std::string::npos
                                                                   ? std::string::npos
                                                                   : separator - cursor));
        if (!piece.empty()) {
            const std::size_t equals = piece.find('=');
            if (equals == std::string::npos) {
                values[piece] = "";
            } else {
                values[trimText(piece.substr(0, equals))] = trimText(piece.substr(equals + 1));
            }
        }
        if (separator == std::string::npos) break;
        cursor = separator + 1;
    }
    return values;
}

std::string specValue(const std::map<std::string, std::string>& values, const std::string& key,
                      const std::string& fallback = std::string()) {
    const auto found = values.find(key);
    return found == values.end() ? fallback : found->second;
}

bool parseU64(const std::string& text, std::uint64_t* output) {
    const std::string value = trimText(text);
    if (value.empty()) return false;
    errno = 0;
    char* end = nullptr;
    int base = 10;
    std::string body = value;
    if (body.size() > 2 && body[0] == '0' && (body[1] == 'x' || body[1] == 'X')) {
        base = 16;
        body = body.substr(2);
    }
    const unsigned long long parsed = std::strtoull(body.c_str(), &end, base);
    if (end == body.c_str() || errno != 0) return false;
    while (*end != '\0' && std::isspace(static_cast<unsigned char>(*end))) ++end;
    if (*end != '\0') return false;
    if (output != nullptr) *output = static_cast<std::uint64_t>(parsed);
    return true;
}

bool parseSize(const std::string& text, std::size_t* output) {
    std::uint64_t value = 0;
    if (!parseU64(text, &value)) return false;
    if (output != nullptr) *output = static_cast<std::size_t>(value);
    return true;
}

bool parseDouble(const std::string& text, double* output) {
    const std::string value = trimText(text);
    if (value.empty()) return false;
    errno = 0;
    char* end = nullptr;
    const double parsed = std::strtod(value.c_str(), &end);
    if (end == value.c_str()) return false;
    while (*end != '\0' && std::isspace(static_cast<unsigned char>(*end))) ++end;
    if (*end != '\0') return false;
    if (output != nullptr) *output = parsed;
    return true;
}

std::uint64_t readLittle(const std::uint8_t* data, std::size_t width) {
    std::uint64_t value = 0;
    for (std::size_t index = 0; index < width && index < 8; ++index) {
        value |= static_cast<std::uint64_t>(data[index]) << (8 * index);
    }
    return value;
}

std::int64_t readLittleSigned(const std::uint8_t* data, std::size_t width) {
    const std::uint64_t raw = readLittle(data, width);
    if (width >= 8) return static_cast<std::int64_t>(raw);
    const std::uint64_t signBit = 1ull << (width * 8 - 1);
    if (raw & signBit) return static_cast<std::int64_t>(raw | (~0ull << (width * 8)));
    return static_cast<std::int64_t>(raw);
}

double toDouble(const std::uint8_t* data, std::size_t width, ValueType type) {
    if (type == ValueType::Float && width == 4) {
        float value = 0.0f;
        std::memcpy(&value, data, sizeof(value));
        return static_cast<double>(value);
    }
    if (type == ValueType::Double && width == 8) {
        double value = 0.0;
        std::memcpy(&value, data, sizeof(value));
        return value;
    }
    return static_cast<double>(readLittleSigned(data, width));
}

/** True for the types whose value is an integer (signed compare for ordering). */
bool isIntegerValueType(ValueType type) {
    return type == ValueType::Byte || type == ValueType::Word || type == ValueType::Dword ||
           type == ValueType::Qword || type == ValueType::Xor;
}

/**
 * Compares a little endian needle at a candidate position. The width is
 * always 1, 2, 4 or 8 here, so every branch is a single load and a single
 * compare instead of a byte loop.
 */
bool needleMatches(const std::uint8_t* data, const std::uint8_t* needle, std::size_t width) {
    if (width == 1) return data[0] == needle[0];
    if (width == 2) {
        std::uint16_t value = 0;
        std::uint16_t expected = 0;
        std::memcpy(&value, data, 2);
        std::memcpy(&expected, needle, 2);
        return value == expected;
    }
    if (width == 4) {
        std::uint32_t value = 0;
        std::uint32_t expected = 0;
        std::memcpy(&value, data, 4);
        std::memcpy(&expected, needle, 4);
        return value == expected;
    }
    if (width == 8) {
        std::uint64_t value = 0;
        std::uint64_t expected = 0;
        std::memcpy(&value, data, 8);
        std::memcpy(&expected, needle, 8);
        return value == expected;
    }
    return std::memcmp(data, needle, width) == 0;
}

/**
 * Copies the raw bytes of a snapshot entry and undoes the XOR key when the
 * captured type was xor. The result is the plain value space of the entry.
 */
void decodeSnapshotBytes(const std::uint8_t* data, std::size_t width, ValueType type,
                         std::uint32_t xorKey, std::uint8_t* output) {
    const std::size_t size = std::min(width, static_cast<std::size_t>(8));
    if (size == 0) return;
    std::memcpy(output, data, size);
    if (type != ValueType::Xor || xorKey == 0) return;
    for (std::size_t index = 0; index < size; ++index) {
        const std::uint8_t keyByte = static_cast<std::uint8_t>((xorKey >> (8 * index)) & 0xffu);
        output[index] = static_cast<std::uint8_t>(output[index] ^ keyByte);
    }
}

/** Relative comparison with a tiny absolute floor, used for float/double. */
bool nearlyEqual(double left, double right, double relativeEpsilon) {
    if (left == right) return true;
    const double difference = std::fabs(left - right);
    const double scale = std::max(std::fabs(left), std::fabs(right));
    return difference <= relativeEpsilon * scale + 1e-12;
}

/** A wanted integer as typed by the user (negative values stay negative). */
struct WantedInteger {
    bool ok = false;
    bool negative = false;
    std::uint64_t magnitude = 0;
};

bool parseWantedInteger(const std::string& text, WantedInteger* output) {
    if (output == nullptr) return false;
    std::string body = trimText(text);
    if (body.empty()) return false;
    bool negative = false;
    if (body[0] == '-') {
        negative = true;
        body = body.substr(1);
    } else if (body[0] == '+') {
        body = body.substr(1);
    }
    std::uint64_t magnitude = 0;
    if (!parseU64(body, &magnitude)) return false;
    output->ok = true;
    output->negative = negative;
    output->magnitude = magnitude;
    return true;
}

/** left - right with an overflow guard, false when the difference does not fit. */
bool subtractSigned(std::int64_t left, std::int64_t right, std::int64_t* output) {
    if (output == nullptr) return false;
    if (right > 0 && left < std::numeric_limits<std::int64_t>::min() + right) return false;
    if (right < 0 && left > std::numeric_limits<std::int64_t>::max() + right) return false;
    *output = left - right;
    return true;
}

/**
 * One needle of an exact search.
 *
 * The bytes are the pattern that has to sit in the memory for this type to
 * match. The pattern is built so a byte compare is EXACTLY the comparison the
 * slow path did before:
 *   - an integer type holds the little endian value (truncated to the width),
 *   - a float/double type holds the IEEE-754 bits of the wanted number.
 *
 * The old engine compared every byte of the memory against every type. That
 * is why FLOAT was 34 times and AUTO 150 times slower than a DWORD search.
 */
struct ExactNeedle {
    ValueType type = ValueType::Dword;
    std::size_t width = 0;
    std::uint8_t bytes[8] = {0, 0, 0, 0, 0, 0, 0, 0};
    /** 0.0 also matches -0.0: the sign bit is the only difference. */
    bool acceptNegativeZero = false;
};

/**
 * Needles that share an anchor byte.
 *
 * The anchor is the byte of the pattern that `memchr` looks for. Integer
 * needles anchor on their LOWEST byte (in AUTO all integer widths share it,
 * so one memchr pass serves them all), float and double anchor on their
 * HIGHEST byte (the sign and the exponent, the most selective part).
 */
struct ExactGroup {
    std::size_t anchorOffset = 0;
    std::uint8_t anchorByte = 0;
    std::vector<std::size_t> needles;
};

/**
 * Builds the needle of one data type for an exact search.
 *
 * The needle is the byte pattern that has to sit in the memory, so a plain
 * byte compare is the same test the slow path did:
 *   - an integer type holds the little endian value, truncated to its width,
 *   - a float/double type holds the IEEE-754 bits of the wanted number.
 *
 * A type that can never hold the searched value gets NO needle: `1000`
 * cannot be a BYTE and `-5` cannot be an unsigned BYTE. The old engine
 * compared the value against every width, so it reported a BYTE hit for a
 * value that only fits in a DWORD.
 *
 * A negative value is searched as a signed value: `-5` finds `FB FF FF FF`
 * as a DWORD. The old code parsed it with strtoull, which wrapped it to a
 * huge unsigned number, so a negative search found nothing at all.
 */
bool buildExactNeedle(const std::string& raw, ValueType type, int xorKey, ExactNeedle* needle) {
    if (needle == nullptr) return false;
    const std::size_t width = valueTypeWidth(type);
    if (width == 0 || width > 8) return false;
    needle->type = type;
    needle->width = width;
    needle->acceptNegativeZero = false;

    if (type == ValueType::Float) {
        double number = 0.0;
        if (!parseDouble(raw, &number)) return false;
        const float value = static_cast<float>(number);
        if (!std::isfinite(value)) return false;
        std::memcpy(needle->bytes, &value, sizeof(value));
        needle->acceptNegativeZero = (value == 0.0f);
        return true;
    }
    if (type == ValueType::Double) {
        double number = 0.0;
        if (!parseDouble(raw, &number)) return false;
        if (!std::isfinite(number)) return false;
        std::memcpy(needle->bytes, &number, sizeof(number));
        needle->acceptNegativeZero = (number == 0.0);
        return true;
    }

    // Integer types (byte, word, dword, qword, xor).
    std::uint64_t magnitude = 0;
    bool negative = false;
    {
        WantedInteger parsed;
        if (parseWantedInteger(raw, &parsed) && parsed.ok) {
            negative = parsed.negative;
            magnitude = parsed.magnitude;
        } else {
            double number = 0.0;
            if (!parseDouble(raw, &number)) return false;
            if (!std::isfinite(number)) return false;
            // A fractional value can only be stored in a float/double.
            if (number != std::floor(number)) return false;
            const double absolute = std::fabs(number);
            if (absolute > 9223372036854775808.0) return false;
            magnitude = static_cast<std::uint64_t>(absolute);
            negative = number < 0.0;
        }
    }

    // The value has to fit the type. A BYTE holds -128..255, a WORD
    // -32768..65535 and so on: the sign is only relevant for the negative
    // half of the range.
    const std::uint64_t bits = static_cast<std::uint64_t>(width * 8);
    const std::uint64_t unsignedLimit = (bits >= 64)
            ? std::numeric_limits<std::uint64_t>::max()
            : ((1ull << bits) - 1ull);
    const std::uint64_t signedLimit = (bits >= 64)
            ? 9223372036854775808ull
            : (1ull << (bits - 1));
    if (negative) {
        if (magnitude > signedLimit) return false;
    } else {
        if (magnitude > unsignedLimit) return false;
    }

    // Unsigned arithmetic preserves every bit pattern, including QWORD values
    // above INT64_MAX and negative two's-complement encodings.
    std::uint64_t stored = negative ? (0ull - magnitude) : magnitude;
    if (type == ValueType::Xor) {
        stored ^= static_cast<std::uint64_t>(static_cast<std::uint32_t>(xorKey));
    }
    for (std::size_t index = 0; index < width; ++index) {
        needle->bytes[index] = static_cast<std::uint8_t>((stored >> (8 * index)) & 0xffu);
    }
    return true;
}

std::string formatNumber(double value) {
    char buffer[64];
    std::snprintf(buffer, sizeof(buffer), "%.17g", value);
    return std::string(buffer);
}

std::string formatValue(const std::uint8_t* data, std::size_t width, ValueType type, int xorKey) {
    if (type == ValueType::Float || type == ValueType::Double) {
        const double value = toDouble(data, width, type);
        char buffer[64];
        std::snprintf(buffer, sizeof(buffer), type == ValueType::Float ? "%.9g" : "%.17g", value);
        return std::string(buffer);
    }
    const std::int64_t signedValue = readLittleSigned(data, width);
    // Manual conversion instead of ostringstream: this runs once per stored
    // match and the stream setup dominated the scan of a dense region.
    char digits[24];
    std::size_t count = 0;
    std::uint64_t magnitude = signedValue < 0
            ? static_cast<std::uint64_t>(-(signedValue + 1)) + 1u
            : static_cast<std::uint64_t>(signedValue);
    do {
        digits[count++] = static_cast<char>('0' + static_cast<int>(magnitude % 10u));
        magnitude /= 10u;
    } while (magnitude != 0);
    std::string text;
    text.reserve(count + 24u);
    if (signedValue < 0) text.push_back('-');
    while (count > 0) text.push_back(digits[--count]);
    if (type == ValueType::Xor) {
        char suffix[48];
        std::snprintf(suffix, sizeof(suffix), " (XOR 0x%X)", static_cast<unsigned int>(xorKey));
        text.append(suffix);
    }
    return text;
}

/**
 * Formats a value that was just found by a scan. An XOR hit is stored
 * encoded in memory, so the row must show the DECODED value (the one the
 * user actually searched for), exactly like GameGuardian shows it.
 */
std::string formatScannedValue(const std::uint8_t* data, std::size_t width, ValueType type,
                                int xorKey) {
    if (type != ValueType::Xor || xorKey == 0) return formatValue(data, width, type, xorKey);
    std::uint8_t decoded[8] = {0, 0, 0, 0, 0, 0, 0, 0};
    const std::size_t size = std::min(width, static_cast<std::size_t>(sizeof(decoded)));
    std::memcpy(decoded, data, size);
    for (std::size_t index = 0; index < size; ++index) {
        const std::uint8_t keyByte = static_cast<std::uint8_t>((xorKey >> (8 * index)) & 0xffu);
        decoded[index] = static_cast<std::uint8_t>(decoded[index] ^ keyByte);
    }
    return formatValue(decoded, size, type, xorKey);
}

std::uint32_t classifyRegion(const MapRegion& region) {
    const std::string& path = region.path;
    if (path.empty()) return static_cast<std::uint32_t>(RegionFlag::Anonymous);
    if (path[0] == '[') {
        if (path == "[heap]") return static_cast<std::uint32_t>(RegionFlag::Heap);
        if (path == "[stack]") return static_cast<std::uint32_t>(RegionFlag::Stack);
        // ART spaces ("[anon:dalvik-main space ...]") are runtime code.
        if (path.find("dalvik") != std::string::npos) {
            return static_cast<std::uint32_t>(RegionFlag::Java);
        }
        return static_cast<std::uint32_t>(RegionFlag::Anonymous);
    }
    if (path.find("/ashmem") != std::string::npos) {
        return static_cast<std::uint32_t>(RegionFlag::Ashmem);
    }
    if (path.rfind("/memfd:", 0) == 0) {
        // ART JIT cache and other memfd mappings belong to the app runtime.
        return path.find("jit-cache") != std::string::npos
                ? static_cast<std::uint32_t>(RegionFlag::Java)
                : static_cast<std::uint32_t>(RegionFlag::Anonymous);
    }
    // ART images are runtime code, even when they live inside /data/app.
    if (path.size() > 4 &&
        (path.compare(path.size() - 4, 4, ".dex") == 0 ||
         path.compare(path.size() - 4, 4, ".oat") == 0 ||
         path.compare(path.size() - 4, 4, ".vdex") == 0 ||
         path.compare(path.size() - 4, 4, ".odex") == 0)) {
        return static_cast<std::uint32_t>(RegionFlag::Java);
    }
    if (path.find("/data/app/") != std::string::npos ||
        path.find("/data/data/") != std::string::npos ||
        path.find("/data/user/") != std::string::npos ||
        path.find("/app_process/") != std::string::npos ||
        (path.size() > 4 && path.compare(path.size() - 4, 4, ".apk") == 0)) {
        return static_cast<std::uint32_t>(region.executable ? RegionFlag::AppCode : RegionFlag::AppData);
    }
    if (path.rfind("/system/", 0) == 0 || path.rfind("/apex/", 0) == 0 ||
        path.rfind("/vendor/", 0) == 0 || path.rfind("/product/", 0) == 0 ||
        path.rfind("/odm/", 0) == 0 || path.rfind("/system_ext/", 0) == 0) {
        return static_cast<std::uint32_t>(RegionFlag::System);
    }
    return static_cast<std::uint32_t>(RegionFlag::System);
}

bool skipPseudoRegion(const MapRegion& region) {
    const std::string& path = region.path;
    return path.rfind("[vvar", 0) == 0 || path.rfind("[vclock", 0) == 0 ||
           path.rfind("[vdso", 0) == 0 || path.rfind("[vsyscall", 0) == 0 ||
           path.rfind("[vectors", 0) == 0;
}

/** Builds the little endian byte pattern for a value of the given type. */
bool buildPattern(const std::string& raw, ValueType type, int xorKey, std::uint8_t* pattern,
                  std::size_t* width) {
    const std::size_t size = valueTypeWidth(type);
    if (size == 0 || size > 8) return false;
    if (type == ValueType::Float) {
        double number = 0.0;
        if (!parseDouble(raw, &number)) return false;
        const float value = static_cast<float>(number);
        std::memcpy(pattern, &value, sizeof(value));
        *width = 4;
        return true;
    }
    if (type == ValueType::Double) {
        double number = 0.0;
        if (!parseDouble(raw, &number)) return false;
        std::memcpy(pattern, &number, sizeof(number));
        *width = 8;
        return true;
    }
    // Integer types. A negative value is written as its two's complement:
    // strtoull wrapped "-5" to a huge unsigned number, so a negative value
    // was never written correctly.
    std::uint64_t rawValue = 0;
    WantedInteger parsed;
    if (parseWantedInteger(raw, &parsed) && parsed.ok) {
        if (parsed.negative) {
            rawValue = (~parsed.magnitude + 1ull);
        } else {
            rawValue = parsed.magnitude;
        }
    } else {
        double number = 0.0;
        if (!parseDouble(raw, &number)) return false;
        if (!std::isfinite(number)) return false;
        rawValue = static_cast<std::uint64_t>(static_cast<std::int64_t>(number));
    }
    if (type == ValueType::Xor) {
        rawValue ^= static_cast<std::uint64_t>(static_cast<std::uint32_t>(xorKey));
    }
    for (std::size_t index = 0; index < size; ++index) {
        pattern[index] = static_cast<std::uint8_t>((rawValue >> (8 * index)) & 0xffu);
    }
    *width = size;
    return true;
}

/**
 * Builds the bytes of a value for ONE result, using the type the result was
 * found with.
 *
 * An AUTO scan mixes byte, word, dword, qword, float and double results.
 * The old EDIT ALL wrote every result with the type that happened to be
 * selected in the panel: a dword pattern landed on a byte address and
 * smashed the three bytes behind it, and a float result got integer bytes.
 * That is why "edit all" changed nothing in the game and sometimes broke it.
 */
bool buildResultPattern(const std::string& raw, const ScanHit& hit, std::uint8_t* pattern,
                        std::size_t* width) {
    const ValueType type = static_cast<ValueType>(hit.typeId);
    const std::size_t natural = valueTypeWidth(type);
    if (natural == 0) return false;   // aob/text/pointer rows carry no number
    std::size_t built = 0;
    if (!buildPattern(raw, type, static_cast<int>(hit.xorKey), pattern, &built)) return false;
    // The width of the result wins: a value that was found as a byte is
    // written as a byte.
    if (hit.width != 0 && hit.width <= natural) built = hit.width;
    *width = built;
    return true;
}

/** Parses "DF 59 ?? 5F 00" into bytes plus a wildcard mask. */
bool buildAobPattern(const std::string& text, std::vector<std::uint8_t>* bytes,
                     std::vector<std::uint8_t>* mask) {
    bytes->clear();
    mask->clear();
    std::istringstream stream(text);
    std::string token;
    while (stream >> token) {
        std::string clean;
        for (const char character : token) {
            if (!std::isspace(static_cast<unsigned char>(character))) clean.push_back(character);
        }
        if (clean.empty()) continue;
        if (clean == "??" || clean == "?" || clean == "**") {
            bytes->push_back(0);
            mask->push_back(0);
            continue;
        }
        bool prefixed = false;
        if (clean.size() > 2 && clean[0] == '0' && (clean[1] == 'x' || clean[1] == 'X')) {
            clean = clean.substr(2);
            prefixed = true;
        }
        // "DE AD BE EF" is the format the scanner shows, so two hex digits
        // are read as hex. Longer tokens stay decimal ("255").
        bool hexToken = !prefixed && clean.size() == 2;
        for (const char character : clean) {
            const bool digit = character >= '0' && character <= '9';
            const bool letter = (character >= 'a' && character <= 'f') ||
                                (character >= 'A' && character <= 'F');
            if (!digit && !letter) { hexToken = false; break; }
        }
        std::uint64_t value = 0;
        if (hexToken) {
            for (const char character : clean) {
                int digit = 0;
                if (character >= '0' && character <= '9') digit = character - '0';
                else if (character >= 'a' && character <= 'f') digit = character - 'a' + 10;
                else digit = character - 'A' + 10;
                value = (value << 4) | static_cast<std::uint64_t>(digit);
            }
        } else {
            if (!parseU64(clean, &value)) return false;
        }
        bytes->push_back(static_cast<std::uint8_t>(value & 0xffu));
        mask->push_back(0xff);
    }
    return !bytes->empty();
}

/** UTF-16LE encoding of a UTF-8 string (BMP only, good enough for game text). */
std::vector<std::uint8_t> toUtf16Le(const std::string& text) {
    std::vector<std::uint8_t> output;
    std::size_t index = 0;
    while (index < text.size()) {
        const unsigned char lead = static_cast<unsigned char>(text[index]);
        std::uint32_t code = lead;
        std::size_t extra = 0;
        if (lead >= 0xF0) { code = lead & 0x07u; extra = 3; }
        else if (lead >= 0xE0) { code = lead & 0x0Fu; extra = 2; }
        else if (lead >= 0xC0) { code = lead & 0x1Fu; extra = 1; }
        ++index;
        for (std::size_t step = 0; step < extra && index < text.size(); ++step, ++index) {
            code = (code << 6) | (static_cast<unsigned char>(text[index]) & 0x3Fu);
        }
        if (code < 0x10000) {
            output.push_back(static_cast<std::uint8_t>(code & 0xffu));
            output.push_back(static_cast<std::uint8_t>((code >> 8) & 0xffu));
        } else {
            const std::uint32_t adjusted = code - 0x10000;
            const std::uint32_t high = 0xD800 + (adjusted >> 10);
            const std::uint32_t low = 0xDC00 + (adjusted & 0x3FF);
            output.push_back(static_cast<std::uint8_t>(high & 0xffu));
            output.push_back(static_cast<std::uint8_t>((high >> 8) & 0xffu));
            output.push_back(static_cast<std::uint8_t>(low & 0xffu));
            output.push_back(static_cast<std::uint8_t>((low >> 8) & 0xffu));
        }
    }
    return output;
}

/** Address pattern + mask filter (GameGuardian "12?? with mask FFF"). */
bool matchAddressMask(std::uint64_t address, const std::string& addressPattern,
                      const std::string& maskPattern) {
    if (addressPattern.empty()) return true;
    std::uint64_t wanted = 0;
    std::uint64_t mask = 0;
    std::size_t digits = 0;
    for (const char character : addressPattern) {
        if (character == '?') {
            wanted <<= 4;
            mask <<= 4;
            ++digits;
            continue;
        }
        std::uint64_t nibble = 0;
        if (character >= '0' && character <= '9') nibble = static_cast<std::uint64_t>(character - '0');
        else if (character >= 'a' && character <= 'f') nibble = static_cast<std::uint64_t>(character - 'a' + 10);
        else if (character >= 'A' && character <= 'F') nibble = static_cast<std::uint64_t>(character - 'A' + 10);
        else return false;
        wanted = (wanted << 4) | nibble;
        mask = (mask << 4) | 0xfull;
        ++digits;
    }
    if (digits == 0) return true;

    std::uint64_t extraMask = 0;
    if (!maskPattern.empty()) {
        std::size_t maskDigits = 0;
        std::uint64_t raw = 0;
        for (const char character : maskPattern) {
            if (character == '?') {
                raw <<= 4;
                ++maskDigits;
                continue;
            }
            std::uint64_t nibble = 0;
            if (character >= '0' && character <= '9') nibble = static_cast<std::uint64_t>(character - '0');
            else if (character >= 'a' && character <= 'f') nibble = static_cast<std::uint64_t>(character - 'a' + 10);
            else if (character >= 'A' && character <= 'F') nibble = static_cast<std::uint64_t>(character - 'A' + 10);
            else return false;
            raw = (raw << 4) | nibble;
            ++maskDigits;
        }
        const std::size_t shift = maskDigits < digits ? (digits - maskDigits) * 4 : 0;
        extraMask = raw << shift;
    }
    const std::uint64_t effective = mask & extraMask;
    return (address & effective) == (wanted & effective);
}

/* --------------------------------------------------------------- scan engine */

/**
 * Shared state of one scan run.
 *
 * The scan is split over several worker threads: every worker owns its own
 * read buffer and collects its own hits, the shared part is only the stop
 * flag and the counters that cap the result set.
 */
struct ScanContext {
    int pid = 0;
    const Spec* spec = nullptr;
    const std::vector<ValueType>* typeList = nullptr;
    const std::vector<std::vector<std::uint8_t>>* needles = nullptr;
    const std::vector<std::vector<std::uint8_t>>* needleMasks = nullptr;
    /** The needles of an exact search, one per data type. */
    const std::vector<ExactNeedle>* exactNeedles = nullptr;
    /** The needle groups, one memchr pass each. */
    const std::vector<ExactGroup>* exactGroups = nullptr;
    std::uint32_t regionMask = kRegionDefault;
    bool hasAddressRange = false;
    std::uint64_t rangeStart = 0;
    std::uint64_t rangeEnd = 0;
    double wantedNumber = 0.0;
    std::uint64_t wantedInteger = 0;
    bool wantedIsInteger = false;
    bool wantedIsNumber = false;
    float wantedFloat = 0.0f;
    std::size_t overlap = 0;
    std::size_t baselineLimit = 0;
    std::size_t maxResults = 0;
    /**
     * The result budget of ONE data type, indexed by the ValueType id (5.4.16).
     *
     * <p>An AUTO search looks for the value in six widths at once. The BYTE
     * width is the problem: every byte that happens to equal the low byte of
     * the value is a match, so a game with a few hundred MB of memory produces
     * millions of byte hits while the DWORD that really holds the value is
     * ONE hit. When all the types share one budget, the byte hits fill it,
     * the walk stops and the wide match is never even looked at: that is the
     * "the coins never show up" bug.</p>
     *
     * <p>Every type therefore gets its own budget. The byte width only keeps
     * a small slice of the result set, so the wide types always get their
     * share and the refine baseline keeps the wide entries.</p>
     */
    const std::size_t* typeBudgets = nullptr;
    /** Hits stored per type, indexed by the ValueType id. */
    std::atomic<std::size_t>* typeCounts = nullptr;
    /** Number of data types that carry a budget of their own (5.4.16). */
    std::size_t budgetedTypes = 0;
    std::size_t pointerWidth = 8;
    std::atomic<bool>* stopped = nullptr;
    std::atomic<std::size_t>* totalHits = nullptr;
    std::atomic<std::size_t>* baselineCount = nullptr;
    std::atomic<std::size_t>* scannedBytes = nullptr;
    MemoryEngine* engine = nullptr;
};

/**
 * One work item of the scan.
 *
 * A big mapping is split into pieces so the workers really run in parallel:
 * one 1 GB heap region would leave every core but one idle.
 */
struct ScanTask {
    const MapRegion* region = nullptr;
    std::uint64_t pieceBegin = 0;   // first byte that is read
    std::uint64_t pieceEnd = 0;     // one past the last byte that is read
    std::uint64_t nominalBegin = 0; // hits below this address belong to the previous piece
    std::uint64_t alignmentBase = 0;// the unknown scan aligns its slots to this address
};

/** Output of one scan worker. */
struct ScanWorkerResult {
    std::vector<ScanHit> hits;
    std::vector<SnapshotEntry> snapshot;
    std::size_t scanned = 0;
    std::size_t published = 0;
    bool hitLimitReached = false;
};

/** Forward declarations of the scanning helpers. */
std::size_t scanBlock(ScanContext& ctx, const std::uint8_t* data, std::size_t length,
                      std::uint64_t baseAddress, std::uint64_t nominalBegin,
                      std::uint64_t alignmentBase, ScanWorkerResult& out);
void scanRegionDirect(ScanContext& ctx, const ScanTask& task, ScanWorkerResult& out);

/** Counts one hit. The counter is atomic and costs nothing. */
inline void countHit(ScanContext& ctx) {
    ctx.totalHits->fetch_add(1, std::memory_order_relaxed);
}

/**
 * True when the data type still has room in the result set (5.4.16).
 *
 * <p>The BYTE width of a value matches 1 in every 256 bytes, so an AUTO
 * search in a game produces millions of byte hits while the DWORD that
 * holds the value is ONE hit. The narrow widths therefore only keep a small
 * slice of the result set and the walk goes on: the wide matches are found
 * and they stay in the refine baseline.</p>
 */
inline bool typeHasRoom(ScanContext& ctx, ValueType type) {
    if (ctx.typeCounts == nullptr || ctx.typeBudgets == nullptr) return true;
    const std::size_t index = static_cast<std::size_t>(type);
    if (index > 7) return true;
    // A budget of zero means the type is UNLIMITED: only the narrow widths
    // carry a budget of their own, the wide ones are bounded by the global
    // result cap.
    if (ctx.typeBudgets[index] == 0) return true;
    return ctx.typeCounts[index].load(std::memory_order_relaxed) < ctx.typeBudgets[index];
}

/** Records one stored hit of a data type. */
inline void countTypeHit(ScanContext& ctx, ValueType type) {
    if (ctx.typeCounts == nullptr) return;
    const std::size_t index = static_cast<std::size_t>(type);
    if (index > 7) return;
    ctx.typeCounts[index].fetch_add(1, std::memory_order_relaxed);
}

/**
 * True when EVERY data type that carries a budget used it (5.4.16).
 *
 * <p>The walk stops then: there is nothing left to find. Without this the
 * scan would keep walking the whole memory of the game for nothing, which
 * is the "the scan never ends" symptom of the unlimited mode.</p>
 */
inline bool allTypesExhausted(ScanContext& ctx) {
    if (ctx.typeCounts == nullptr || ctx.typeBudgets == nullptr) return false;
    for (std::size_t index = 0; index < 8; index++) {
        if (ctx.typeBudgets[index] == 0) continue;
        if (ctx.typeCounts[index].load(std::memory_order_relaxed) < ctx.typeBudgets[index]) {
            return false;
        }
    }
    return true;
}

/** Records one hit in the shared counters and in the live feed. */
inline void publishHit(ScanContext& ctx, const ScanHit& hit) {
    countHit(ctx);
    if (ctx.engine != nullptr) ctx.engine->publishLiveHit(hit);
}

/**
 * Publishes the hits that were collected since the last call. One lock for
 * the whole batch instead of one lock per hit: fifty thousand hits took
 * fifty thousand locks, and the eight workers fought over that one mutex.
 */
inline void publishPending(ScanContext& ctx, ScanWorkerResult& out) {
    if (ctx.engine == nullptr) return;
    if (out.published < out.hits.size()) {
        ctx.engine->publishLiveHits(out.hits.data() + out.published,
                                    out.hits.size() - out.published);
    }
    out.published = out.hits.size();
}

/** True when the shared stop flag was raised. */
inline bool scanStopped(const ScanContext& ctx) {
    return ctx.stopped->load(std::memory_order_relaxed) ||
           (ctx.engine != nullptr && ctx.engine->scanCancellationRequested());
}

bool copySelfBlock(std::uint64_t address, std::size_t length, std::uint8_t* destination);

/**
 * Scans one mapping with the exact / unknown / range / aob / text / pointer
 * modes. The worker keeps its own buffer, so no locking is needed while the
 * memory is walked.
 */
void scanRegion(ScanContext& ctx, const ScanTask& task, ScanWorkerResult& out) {
    // Inside the target process the memory is already in our address space:
    // no kernel round trip per chunk is needed.
    if (ctx.pid == getpid()) {
        scanRegionDirect(ctx, task, out);
        return;
    }
    const std::uint64_t begin = task.pieceBegin;
    const std::uint64_t end = task.pieceEnd;
    const std::uint64_t alignmentBase = task.alignmentBase;
    const std::uint64_t nominalBegin = task.nominalBegin;
    if (end <= begin) return;
    const std::uint64_t span = end - begin;
    const std::size_t length = static_cast<std::size_t>(span);

    std::vector<std::uint8_t> buffer(kChunkBytes + 64);
    std::vector<std::uint8_t> carry;
    std::size_t regionOffset = 0;
    while (regionOffset < length && !scanStopped(ctx)) {
        const std::size_t chunk = std::min(kChunkBytes, length - regionOffset);
        const std::uint64_t address = begin + regionOffset;
        // The overlap bytes of the previous chunk stay in front of the new
        // data, so a match that straddles the border is found. Copying those
        // few bytes is far cheaper than copying the whole chunk.
        const std::size_t keep = carry.size();
        if (keep > 0) std::memcpy(buffer.data(), carry.data(), keep);
        iovec local {buffer.data() + keep, chunk};
        iovec remote {reinterpret_cast<void*>(static_cast<std::uintptr_t>(address)), chunk};
        const ssize_t transferred = process_vm_readv(ctx.pid, &local, 1, &remote, 1, 0);
        if (transferred <= 0) {
            regionOffset += chunk;
            carry.clear();
            continue;
        }
        const std::size_t available = static_cast<std::size_t>(transferred);
        out.scanned += available;
        ctx.scannedBytes->fetch_add(available, std::memory_order_relaxed);

        const std::uint8_t* window = buffer.data();
        const std::size_t windowLength = keep + available;
        const std::uint64_t windowAddress = address - keep;

        scanBlock(ctx, window, windowLength, windowAddress, nominalBegin, alignmentBase, out);
        if (scanStopped(ctx)) break;
        regionOffset += static_cast<std::size_t>(transferred);
        // The next chunk starts with the tail of this window, so a match
        // that straddles the border is not lost.
        carry.clear();
        const std::size_t keepBytes = std::min(ctx.overlap, windowLength);
        if (keepBytes > 0) {
            carry.assign(window + (windowLength - keepBytes), window + windowLength);
        }
    }
}

/**
 * Group search: the values live close to each other.
 *
 * The old implementation issued TWO syscalls per candidate position. The
 * region is now read in big chunks and the group window is searched inside
 * the buffer, so the whole mode runs at scan speed.
 */
void scanGroupRegion(ScanContext& ctx, const ScanTask& task,
                      const std::vector<std::vector<std::uint8_t>>& patterns,
                      ScanWorkerResult& out) {
    const Spec& spec = *ctx.spec;
    if (patterns.empty()) return;
    const std::size_t width = patterns.front().size();
    if (width == 0) return;

    const std::uint64_t begin = task.pieceBegin;
    const std::uint64_t end = task.pieceEnd;
    const std::uint64_t nominalBegin = task.nominalBegin;
    if (end <= begin) return;
    const std::uint64_t span = end - begin;
    const std::size_t length = static_cast<std::size_t>(span);
    const std::size_t groupSize = std::max<std::size_t>(spec.groupSize, width + 1);

    // The buffer keeps the group window of every candidate of the chunk.
    const std::size_t chunkBytes = std::max<std::size_t>(kChunkBytes, groupSize * 2);
    std::vector<std::uint8_t> buffer(chunkBytes + groupSize + 64);
    std::vector<std::uint8_t> carry;
    std::size_t regionOffset = 0;
    while (regionOffset < length && !scanStopped(ctx)) {
        const std::size_t chunk = std::min(chunkBytes, length - regionOffset);
        const std::uint64_t address = begin + regionOffset;
        const std::size_t keep = carry.size();
        if (keep > 0) std::memcpy(buffer.data(), carry.data(), keep);
        ssize_t transferred = 0;
        if (ctx.pid == getpid()) {
            // The self-process path must not go through process_vm_readv:
            // some Android kernels/seccomp profiles reject that syscall even
            // for the current process. The direct guarded copy is the same
            // path used by the exact/range scanner and safely skips a page
            // that is unmapped while the scan is running.
            if (copySelfBlock(address, chunk, buffer.data() + keep)) {
                transferred = static_cast<ssize_t>(chunk);
            }
        } else {
            iovec local {buffer.data() + keep, chunk};
            iovec remote {reinterpret_cast<void*>(static_cast<std::uintptr_t>(address)), chunk};
            transferred = process_vm_readv(ctx.pid, &local, 1, &remote, 1, 0);
        }
        if (transferred <= 0) {
            regionOffset += chunk;
            carry.clear();
            continue;
        }
        const std::size_t available = static_cast<std::size_t>(transferred);
        out.scanned += available;
        ctx.scannedBytes->fetch_add(available, std::memory_order_relaxed);

        const std::uint8_t* window = buffer.data();
        const std::size_t windowLength = keep + available;
        const std::uint64_t windowAddress = address - keep;

        // The head of the group is searched with memchr: only the positions
        // that really hold the first value are checked further.
        std::size_t position = 0;
        while (position + width <= windowLength && !scanStopped(ctx)) {
            const std::size_t remaining = windowLength - position - width + 1;
            const std::uint8_t* found = static_cast<const std::uint8_t*>(
                    std::memchr(window + position, patterns.front()[0], remaining));
            if (found == nullptr) break;
            position = static_cast<std::size_t>(found - window);
            bool headMatch = true;
            for (std::size_t byte = 0; byte < width; ++byte) {
                if (window[position + byte] != patterns.front()[byte]) {
                    headMatch = false;
                    break;
                }
            }
            if (!headMatch) {
                ++position;
                continue;
            }

            const std::size_t windowStart = position + width;
            const std::size_t windowSize = std::min(groupSize, windowLength - windowStart);
            if (windowSize <= width) {
                ++position;
                continue;
            }

            std::size_t cursor = 0;
            bool groupOk = true;
            std::vector<std::size_t> positions;
            for (std::size_t valueIndex = 1; valueIndex < patterns.size(); ++valueIndex) {
                bool found = false;
                const std::vector<std::uint8_t>& needle = patterns[valueIndex];
                const std::size_t start = spec.ordered ? cursor : 0;
                for (std::size_t scan = start; scan + needle.size() <= windowSize; ++scan) {
                    bool matched = true;
                    for (std::size_t byte = 0; byte < needle.size(); ++byte) {
                        if (window[windowStart + scan + byte] != needle[byte]) {
                            matched = false;
                            break;
                        }
                    }
                    if (!matched) continue;
                    positions.push_back(scan);
                    cursor = scan + needle.size();
                    found = true;
                    break;
                }
                if (!found) { groupOk = false; break; }
            }
            if (!groupOk) {
                ++position;
                continue;
            }

            const std::uint64_t hitAddress = windowAddress + position;
            if (hitAddress < nominalBegin) { ++position; continue; }
            ScanHit hit;
            hit.address = hitAddress;
            hit.width = 0;
            hit.type = "group";
            std::ostringstream stream;
            stream << spec.values.front();
            for (std::size_t valueIndex = 1; valueIndex < spec.values.size(); ++valueIndex) {
                stream << ";" << spec.values[valueIndex];
            }
            hit.value = stream.str();
            out.hits.push_back(hit);
            publishHit(ctx, hit);
            if (ctx.totalHits->load(std::memory_order_relaxed) >= ctx.maxResults) {
                ctx.stopped->store(true, std::memory_order_relaxed);
                out.hitLimitReached = true;
                break;
            }
            ++position;
        }

        if (scanStopped(ctx)) break;
        regionOffset += static_cast<std::size_t>(transferred);
        carry.clear();
        const std::size_t keepBytes = std::min(groupSize + width, windowLength);
        if (keepBytes > 0) {
            carry.assign(window + (windowLength - keepBytes), window + windowLength);
        }
    }
}

/* ------------------------------------------------------------ direct scanner */

/**
 * The agent runs INSIDE the target process, so the memory of the target is
 * directly reachable. Copying it out with process_vm_readv costs one kernel
 * round trip per chunk and was the reason a scan of a big game took so long.
 *
 * The direct reader copies nothing: the scanner walks the memory of the
 * target in place. A page that is unmapped while the scan runs would raise
 * SIGSEGV, so a fault guard catches it, skips the page and keeps going.
 */

thread_local sigjmp_buf g_faultJump;
thread_local volatile sig_atomic_t g_faultArmed = 0;
thread_local volatile std::uintptr_t g_faultAddress = 0;
/** The range the current thread is reading: only faults inside it are ours. */
thread_local std::uintptr_t g_faultLow = 0;
thread_local std::uintptr_t g_faultHigh = 0;

std::mutex g_faultMutex;
struct sigaction g_previousSegv;
struct sigaction g_previousBus;
int g_faultUsers = 0;

void yinetsuFaultHandler(int signalNumber, siginfo_t* info, void* context) {
    if (g_faultArmed) {
        const std::uintptr_t address = info != nullptr
                ? reinterpret_cast<std::uintptr_t>(info->si_addr) : 0;
        // The scanner thread does nothing but read memory, so a fault in it
        // always belongs to the scanner: the game unmapped or moved a page
        // while the walk was running. The old window check let a fault on
        // the very last byte of a segment escape and killed the game.
        g_faultArmed = 0;
        g_faultAddress = address;
        siglongjmp(g_faultJump, 1);
    }
    const struct sigaction* previous =
            signalNumber == SIGBUS ? &g_previousBus : &g_previousSegv;
    if ((previous->sa_flags & SA_SIGINFO) != 0) {
        if (previous->sa_sigaction != nullptr) {
            previous->sa_sigaction(signalNumber, info, context);
        }
        return;
    }
    if (previous->sa_handler != SIG_DFL && previous->sa_handler != SIG_IGN) {
        previous->sa_handler(signalNumber);
        return;
    }
    ::signal(signalNumber, SIG_DFL);
    raise(signalNumber);
}

/**
 * Installs the fault handlers and remembers the ones of the game so they can
 * be chained and restored.
 */
void installFaultHandlersLocked() {
    struct sigaction action;
    std::memset(&action, 0, sizeof(action));
    action.sa_sigaction = yinetsuFaultHandler;
    // The signal stays blocked inside the handler: a fault in the handler
    // itself must not recurse.
    action.sa_flags = SA_SIGINFO;
    sigemptyset(&action.sa_mask);
    sigaction(SIGSEGV, &action, &g_previousSegv);
    sigaction(SIGBUS, &action, &g_previousBus);
}

/**
 * A game can install its own crash handler while the scan runs. When it does,
 * the guard is gone and the next racing munmap kills the game, so every
 * worker takes the seat back before it starts reading.
 */
void ensureFaultHandler() {
    std::lock_guard<std::mutex> lock(g_faultMutex);
    struct sigaction current;
    std::memset(&current, 0, sizeof(current));
    if (sigaction(SIGSEGV, nullptr, &current) == 0 &&
        current.sa_sigaction == yinetsuFaultHandler) {
        return;
    }
    // The handler of the game is the one that has to be chained now.
    if (current.sa_sigaction != yinetsuFaultHandler) {
        g_previousSegv = current;
    }
    installFaultHandlersLocked();
}

/**
 * Installs the fault guard for the duration of a scan and restores the
 * handlers of the game afterwards.
 */
class FaultGuard {
public:
    FaultGuard() {
        std::lock_guard<std::mutex> lock(g_faultMutex);
        if (g_faultUsers++ == 0) {
            installFaultHandlersLocked();
        }
    }

    ~FaultGuard() {
        std::lock_guard<std::mutex> lock(g_faultMutex);
        if (--g_faultUsers == 0) {
            // Only restore the handler of the game when it is still ours: a
            // game that installed its own handler in the meantime keeps it.
            struct sigaction current;
            std::memset(&current, 0, sizeof(current));
            if (sigaction(SIGSEGV, nullptr, &current) == 0 &&
                current.sa_sigaction == yinetsuFaultHandler) {
                sigaction(SIGSEGV, &g_previousSegv, nullptr);
            }
            sigaction(SIGBUS, &g_previousBus, nullptr);
        }
    }

    FaultGuard(const FaultGuard&) = delete;
    FaultGuard& operator=(const FaultGuard&) = delete;
};

/** Page size used to skip over an unmapped page. */
std::size_t faultPageSize() {
    static const std::size_t page = static_cast<std::size_t>(::sysconf(_SC_PAGESIZE));
    return page > 0 ? page : 4096u;
}

/**
 * The order in which the mappings are walked (5.4.3).
 *
 * A value that lives in the heap has to be found in the first milliseconds,
 * so the anonymous, heap, stack, java and ashmem mappings come first and the
 * FILE-BACKED mappings come LAST: they are the only ones that can cost
 * seconds of storage I/O.
 */
int regionScanPriority(const MapRegion& region) {
    if (isFileBacked(region)) return 5;
    const std::uint32_t flag = classifyRegion(region);
    if (flag & static_cast<std::uint32_t>(RegionFlag::Heap)) return 1;
    if (flag & static_cast<std::uint32_t>(RegionFlag::Stack)) return 2;
    if (flag & static_cast<std::uint32_t>(RegionFlag::Java)) return 3;
    if (flag & static_cast<std::uint32_t>(RegionFlag::Ashmem)) return 4;
    if (flag & static_cast<std::uint32_t>(RegionFlag::Anonymous)) return 0;
    return 4;
}

/**
 * One hit of an exact search: the row and the baseline entry that belongs
 * to it. They always travel together, so the result list and the refine
 * working set stay index aligned.
 */
struct ExactHit {
    ScanHit hit;
    SnapshotEntry entry;
};

/**
 * Exact search over one block, with ONE memchr pass per anchor group.
 *
 * The old engine compared every byte of the memory against every data type.
 * That is why a FLOAT search was 34 times and an AUTO search 150 times
 * slower than a DWORD search: the fast path only ever existed for a single
 * integer type.
 *
 * Now every type has a needle (the bytes the value occupies) and the needles
 * are grouped by their anchor byte. One memchr pass finds the positions that
 * can start a match of that group and only those positions are compared. In
 * AUTO all integer widths share the anchor byte (the lowest byte of the
 * value), so the whole integer family is one pass.
 *
 * The groups are merged by address, so the rows of a worker stay sorted and
 * the k-way merge of the workers still works.
 */
void scanExactBlock(ScanContext& ctx, const std::uint8_t* data, std::size_t length,
                    std::uint64_t baseAddress, std::uint64_t nominalBegin,
                    ScanWorkerResult& out) {
    const std::vector<ExactNeedle>& needles = *ctx.exactNeedles;
    const std::vector<ExactGroup>& groups = *ctx.exactGroups;
    if (needles.empty() || groups.empty()) return;

    std::vector<std::vector<ExactHit>> collected(groups.size());
    for (std::size_t groupIndex = 0; groupIndex < groups.size(); ++groupIndex) {
        const ExactGroup& group = groups[groupIndex];
        std::vector<ExactHit>& rows = collected[groupIndex];
        // The anchor byte sits INSIDE the needle (offset 0 for the integer
        // types, the highest byte for float/double), so a hit found by memchr
        // starts `anchorOffset` bytes EARLIER.
        const std::size_t anchorOffset = group.anchorOffset;
        std::size_t position = 0;
        while (position < length) {
            if (scanStopped(ctx)) break;
            const std::size_t remaining = length - position;
            const std::uint8_t* found = static_cast<const std::uint8_t*>(
                    std::memchr(data + position, group.anchorByte, remaining));
            if (found == nullptr) break;
            const std::size_t anchorIndex = static_cast<std::size_t>(found - data);
            position = anchorIndex + 1;
            if (anchorIndex < anchorOffset) continue;
            const std::size_t slotIndex = anchorIndex - anchorOffset;

            for (const std::size_t needleIndex : group.needles) {
                const ExactNeedle& needle = needles[needleIndex];
                if (slotIndex + needle.width > length) continue;
                const std::uint8_t* slot = data + slotIndex;
                if (!needleMatches(slot, needle.bytes, needle.width)) {
                    if (!needle.acceptNegativeZero) continue;
                    // 0.0 also matches -0.0: only the sign bit differs.
                    std::uint8_t alternative[8] = {0, 0, 0, 0, 0, 0, 0, 0};
                    std::memcpy(alternative, needle.bytes, needle.width);
                    alternative[needle.width - 1] ^= 0x80u;
                    if (!needleMatches(slot, alternative, needle.width)) continue;
                }
                const std::uint64_t hitAddress = baseAddress + slotIndex;
                // A hit that was already reported by the previous piece (or
                // the previous segment of this piece) is skipped. The test is
                // on the END of the value, not on its start: a value that
                // STRADDLES the border was not reported by the previous
                // segment (it did not fit there), so it must not be skipped
                // here. The old test dropped it, so a value that sat on a
                // 256 KB border was never found at all.
                if (hitAddress + needle.width <= nominalBegin) continue;
                // 5.4.16: a type that used its budget stops storing, but the
                // walk goes on. The byte hits of an AUTO search can never
                // hide the DWORD that holds the value.
                if (!typeHasRoom(ctx, needle.type)) continue;

                ExactHit record;
                record.hit.address = hitAddress;
                record.hit.width = static_cast<std::uint8_t>(needle.width);
                record.hit.typeId = static_cast<std::uint8_t>(needle.type);
                record.hit.xorKey = needle.type == ValueType::Xor
                        ? static_cast<std::uint32_t>(ctx.spec->xorKey) : 0u;
                std::memcpy(record.hit.bytes, slot, needle.width);

                record.entry.address = hitAddress;
                record.entry.width = record.hit.width;
                record.entry.type = record.hit.typeId;
                record.entry.xorKey = record.hit.xorKey;
                std::memcpy(record.entry.bytes, slot, needle.width);
                std::memcpy(record.entry.original, slot, needle.width);

                rows.push_back(record);
                countHit(ctx);
                countTypeHit(ctx, needle.type);
                if (ctx.totalHits->load(std::memory_order_relaxed) >= ctx.maxResults) {
                    ctx.stopped->store(true, std::memory_order_relaxed);
                    out.hitLimitReached = true;
                    break;
                }
            }
            // 5.4.16: when EVERY type used its budget, the walk has nothing
            // left to find. Without this the scan would keep walking the
            // whole memory of the game for nothing.
            if (ctx.budgetedTypes > 0 && allTypesExhausted(ctx)) {
                ctx.stopped->store(true, std::memory_order_relaxed);
                out.hitLimitReached = true;
                break;
            }
            if (ctx.stopped->load(std::memory_order_relaxed)) break;
        }
        if (ctx.stopped->load(std::memory_order_relaxed)) break;
    }

    /* Merge the groups by address so the rows of the worker stay sorted. */
    std::vector<std::size_t> cursor(groups.size(), 0);
    while (true) {
        std::size_t best = groups.size();
        std::uint64_t bestAddress = 0;
        std::uint8_t bestType = 0;
        for (std::size_t index = 0; index < groups.size(); ++index) {
            const std::vector<ExactHit>& rows = collected[index];
            if (cursor[index] >= rows.size()) continue;
            const ExactHit& record = rows[cursor[index]];
            if (best == groups.size() || record.hit.address < bestAddress ||
                (record.hit.address == bestAddress && record.hit.typeId < bestType)) {
                best = index;
                bestAddress = record.hit.address;
                bestType = record.hit.typeId;
            }
        }
        if (best == groups.size()) break;
        const ExactHit& record = collected[best][cursor[best]];
        out.hits.push_back(record.hit);
        out.snapshot.push_back(record.entry);
        ++cursor[best];
    }
}

/**
 * Scans one contiguous block of memory and returns the position where it
 * stopped. The caller continues there.
 */
std::size_t scanBlock(ScanContext& ctx, const std::uint8_t* data, std::size_t length,
                       std::uint64_t baseAddress, std::uint64_t nominalBegin,
                       std::uint64_t alignmentBase, ScanWorkerResult& out) {
    const Spec& spec = *ctx.spec;
    const std::vector<ValueType>& typeList = *ctx.typeList;
    const std::vector<std::vector<std::uint8_t>>& needles = *ctx.needles;
    const std::vector<std::vector<std::uint8_t>>& needleMasks = *ctx.needleMasks;
    const bool unknownBaseline = spec.mode == "unknown";

    /* The exact search has its own walker: one memchr pass per anchor group
     * instead of a comparison per byte. */
    if (spec.mode == "exact" && ctx.exactNeedles != nullptr && !ctx.exactNeedles->empty()) {
        scanExactBlock(ctx, data, length, baseAddress, nominalBegin, out);
        publishPending(ctx, out);
        return length;
    }

    std::size_t position = 0;
    while (position < length) {
        if (scanStopped(ctx)) break;

        /* ---- GG style unknown search: one candidate per value slot.
         * The old code walked every BYTE and rejected the ones that are not
         * aligned. Stepping over the slots directly is the same result with
         * four times less work. */
        if (unknownBaseline && typeList.size() == 1) {
            const ValueType candidate = typeList[0];
            const std::size_t width = valueTypeWidth(candidate);
            if (width == 0) break;
            const std::uint64_t relative =
                    baseAddress >= alignmentBase ? baseAddress - alignmentBase : 0;
            std::size_t index = static_cast<std::size_t>((width - (relative % width)) % width);
            for (; index + width <= length; index += width) {
                if (scanStopped(ctx)) break;
                const std::uint64_t hitAddress = baseAddress + index;
                // A slot that starts in the overlap but ends in this segment
                // did not fit in the previous one; do not drop it at the seam.
                if (hitAddress + width <= nominalBegin) continue;
                const std::uint8_t* slot = data + index;

                /* The visible rows are built from the baseline after the
                 * merge, so the result list and the refine working set stay
                 * index aligned. Here the slot only goes to the baseline and
                 * to the live feed. */
                ScanHit hit;
                hit.address = hitAddress;
                hit.width = static_cast<std::uint8_t>(width);
                hit.typeId = static_cast<std::uint8_t>(candidate);
                hit.xorKey = candidate == ValueType::Xor
                        ? static_cast<std::uint32_t>(spec.xorKey) : 0u;
                std::memcpy(hit.bytes, slot, width);
                publishHit(ctx, hit);

                SnapshotEntry entry;
                entry.address = hitAddress;
                entry.width = static_cast<std::uint8_t>(width);
                entry.type = static_cast<std::uint8_t>(candidate);
                entry.xorKey = hit.xorKey;
                std::memcpy(entry.bytes, slot, width);
                std::memcpy(entry.original, slot, width);
                out.snapshot.push_back(entry);

                const std::size_t baseline =
                        ctx.baselineCount->fetch_add(1, std::memory_order_relaxed) + 1;
                if (baseline >= ctx.baselineLimit) {
                    ctx.stopped->store(true, std::memory_order_relaxed);
                    out.hitLimitReached = true;
                    break;
                }
            }
            position = index;
            break;
        }

        const std::uint8_t* slot = data + position;
        const std::uint64_t hitAddress = baseAddress + position;

        if (spec.mode == "unknown") {
            for (const ValueType candidate : typeList) {
                const std::size_t width = valueTypeWidth(candidate);
                if (width == 0 || position + width > length) continue;
                if (hitAddress + width <= nominalBegin) continue;
                const std::uint64_t slotIndex = hitAddress - alignmentBase;
                if (width == 0 || slotIndex % width != 0) continue;
                // 5.4.16: the per-type budget, same rule as the exact walk.
                if (!typeHasRoom(ctx, candidate)) continue;

                ScanHit hit;
                hit.address = hitAddress;
                hit.width = static_cast<std::uint8_t>(width);
                hit.typeId = static_cast<std::uint8_t>(candidate);
                hit.xorKey = candidate == ValueType::Xor
                        ? static_cast<std::uint32_t>(spec.xorKey) : 0u;
                std::memcpy(hit.bytes, slot, width);
                out.hits.push_back(hit);
                countHit(ctx);
                countTypeHit(ctx, candidate);

                SnapshotEntry entry;
                entry.address = hitAddress;
                entry.width = static_cast<std::uint8_t>(width);
                entry.type = hit.typeId;
                entry.xorKey = hit.xorKey;
                std::memcpy(entry.bytes, slot, width);
                std::memcpy(entry.original, slot, width);
                out.snapshot.push_back(entry);

                if (ctx.totalHits->load(std::memory_order_relaxed) >= ctx.maxResults) {
                    ctx.stopped->store(true, std::memory_order_relaxed);
                    out.hitLimitReached = true;
                    break;
                }
            }
            if (scanStopped(ctx)) break;
            ++position;
            continue;
        }

        if (spec.mode == "range") {
            for (const ValueType candidate : typeList) {
                const std::size_t width = valueTypeWidth(candidate);
                if (width == 0 || position + width > length) continue;
                if (hitAddress + width <= nominalBegin) continue;
                const double number = toDouble(slot, width, candidate);
                const bool inside = number >= spec.minValue && number <= spec.maxValue;
                if (inside == spec.outside) continue;
                // 5.4.16: the per-type budget, same rule as the exact walk.
                if (!typeHasRoom(ctx, candidate)) continue;

                ScanHit hit;
                hit.address = hitAddress;
                hit.width = static_cast<std::uint8_t>(width);
                hit.typeId = static_cast<std::uint8_t>(candidate);
                hit.xorKey = candidate == ValueType::Xor
                        ? static_cast<std::uint32_t>(spec.xorKey) : 0u;
                std::memcpy(hit.bytes, slot, width);
                out.hits.push_back(hit);
                countHit(ctx);
                countTypeHit(ctx, candidate);

                SnapshotEntry entry;
                entry.address = hitAddress;
                entry.width = static_cast<std::uint8_t>(width);
                entry.type = static_cast<std::uint8_t>(candidate);
                entry.xorKey = candidate == ValueType::Xor
                        ? static_cast<std::uint32_t>(spec.xorKey) : 0u;
                std::memcpy(entry.bytes, slot, width);
                std::memcpy(entry.original, slot, width);
                out.snapshot.push_back(entry);

                if (ctx.totalHits->load(std::memory_order_relaxed) >= ctx.maxResults) {
                    ctx.stopped->store(true, std::memory_order_relaxed);
                    out.hitLimitReached = true;
                    break;
                }
            }
            if (scanStopped(ctx)) break;
            ++position;
            continue;
        }

        if (spec.mode == "aob" || spec.mode == "text") {
            for (std::size_t candidate = 0; candidate < needles.size(); ++candidate) {
                const std::vector<std::uint8_t>& needle = needles[candidate];
                const std::vector<std::uint8_t>& needleMask = needleMasks[candidate];
                const std::size_t needleSize = needle.size();
                if (needleSize == 0 || position + needleSize > length) continue;
                if (hitAddress + needleSize <= nominalBegin) continue;
                bool matched = true;
                for (std::size_t byte = 0; byte < needleSize; ++byte) {
                    if ((needleMask[byte] & needle[byte]) != (needleMask[byte] & slot[byte])) {
                        matched = false;
                        break;
                    }
                }
                if (!matched) continue;
                ScanHit hit;
                hit.address = hitAddress;
                hit.width = 0;  // the value is already final
                hit.type = spec.mode == "aob" ? "aob" : "text";
                std::ostringstream stream;
                stream << "0x" << std::hex << std::uppercase;
                for (std::size_t byte = 0; byte < needleSize; ++byte) {
                    stream << std::setw(2) << std::setfill('0') << static_cast<int>(slot[byte]);
                }
                hit.value = stream.str();
                out.hits.push_back(hit);
                publishHit(ctx, hit);
                if (ctx.totalHits->load(std::memory_order_relaxed) >= ctx.maxResults) {
                    ctx.stopped->store(true, std::memory_order_relaxed);
                    out.hitLimitReached = true;
                    break;
                }
            }
            if (scanStopped(ctx)) break;
            ++position;
            continue;
        }

        if (spec.mode == "pointer") {
            if (spec.targets.empty()) { ++position; continue; }
            // A 64 bit game holds 64 bit pointers: scanning only four bytes
            // would find nothing.
            const std::size_t width = ctx.pointerWidth;
            if (position + width > length) { ++position; continue; }
            if (hitAddress + width <= nominalBegin) { ++position; continue; }
            const std::uint64_t pointer = readLittle(slot, width);
            for (const std::uint64_t target : spec.targets) {
                const std::uint64_t distance = pointer >= target ? pointer - target
                                                                : target - pointer;
                if (distance > spec.maxOffset) continue;
                ScanHit hit;
                hit.address = hitAddress;
                hit.width = 0;
                hit.type = "pointer";
                std::ostringstream stream;
                stream << "0x" << std::hex << std::uppercase << pointer;
                hit.value = stream.str();
                out.hits.push_back(hit);
                publishHit(ctx, hit);
                break;
            }
            if (ctx.totalHits->load(std::memory_order_relaxed) >= ctx.maxResults) {
                ctx.stopped->store(true, std::memory_order_relaxed);
                out.hitLimitReached = true;
                break;
            }
            ++position;
            continue;
        }
        ++position;
    }
    // The rows of this block go to the live feed in one go.
    publishPending(ctx, out);
    return position;
}

/**
 * Copies a block of the OWN memory without a syscall.
 *
 * The refine reads a lot of small blocks: one syscall per candidate was the
 * reason a refine took seconds. Inside the target process the bytes are
 * simply there, so they are copied directly (with the fault guard).
 */
bool copySelfBlock(std::uint64_t address, std::size_t length, std::uint8_t* destination) {
    if (length == 0) return false;
    const std::uintptr_t low = static_cast<std::uintptr_t>(address);
    g_faultLow = low;
    g_faultHigh = low + length;
    g_faultAddress = 0;
    bool copied = false;
    if (sigsetjmp(g_faultJump, 1) == 0) {
        g_faultArmed = 1;
        std::memcpy(destination, reinterpret_cast<const void*>(low), length);
        g_faultArmed = 0;
        copied = true;
    } else {
        g_faultArmed = 0;
    }
    g_faultLow = 0;
    g_faultHigh = 0;
    return copied;
}

/**
 * Result of one guarded read of the OWN memory.
 */
struct DirectRangeResult {
    std::size_t walked = 0;    // bytes that were really read
    std::size_t consumed = 0;  // bytes of the range that are behind us
    bool faulted = false;
};

/**
 * Reads one contiguous range of the OWN memory with the fault guard.
 *
 * The guard catches the page that the game unmapped while the scan runs: the
 * page is skipped and the walk continues with the next one.
 */
DirectRangeResult scanDirectRange(ScanContext& ctx, const ScanTask& task, ScanWorkerResult& out,
                                  std::uintptr_t low, std::size_t length,
                                  std::uint64_t baseAddress, std::uint64_t skipBelow,
                                  std::size_t page) {
    DirectRangeResult result;
    g_faultLow = low;
    g_faultHigh = low + length;
    g_faultAddress = 0;
    if (sigsetjmp(g_faultJump, 1) == 0) {
        g_faultArmed = 1;
        // The block always walks the whole range: when it stops early it is
        // because the stop flag was raised.
        scanBlock(ctx, reinterpret_cast<const std::uint8_t*>(low), length, baseAddress,
                  skipBelow, task.alignmentBase, out);
        g_faultArmed = 0;
        result.walked = length;
        result.consumed = length;
        return result;
    }
    g_faultArmed = 0;
    result.faulted = true;
    // The mapping changed while the walk was running: the read hit a page
    // that is gone. Skip it and continue with the next one.
    std::size_t skip = page;
    if (g_faultAddress >= low && g_faultAddress < low + length + page) {
        const std::size_t offset = static_cast<std::size_t>(g_faultAddress - low);
        result.walked = offset < length ? offset : length;
        if (offset + page < length) {
            skip = ((offset / page) + 1) * page;
            if (skip > length) skip = length;
            result.consumed = skip;
        }
        // The fault sits at the tail of the range: there is nothing left to
        // read here, so the range simply ends.
    }
    if (result.consumed == 0) result.consumed = length;
    return result;
}

/**
 * Scans a piece of the OWN memory without copying it out. This is the path
 * the agent uses: it lives inside the target, so the memory is already in
 * the address space of the scanner.
 */
void scanRegionDirect(ScanContext& ctx, const ScanTask& task, ScanWorkerResult& out) {
    const std::uint64_t begin = task.pieceBegin;
    const std::uint64_t end = task.pieceEnd;
    if (end <= begin) return;
    const std::size_t length = static_cast<std::size_t>(end - begin);
    const std::uint8_t* data = reinterpret_cast<const std::uint8_t*>(
            static_cast<std::uintptr_t>(begin));

    // A segment is small enough that a fault only costs a little work.
    constexpr std::size_t kSegmentBytes = 256u * 1024u;
    const std::size_t page = faultPageSize();

    // The segments overlap by the match width: a value that lies across the
    // border of two segments is found by the second one.
    const std::size_t overlap = ctx.overlap;
    /* Full coverage is unconditional: every resident or cold page is read. */
    const bool fileBacked = task.region != nullptr && isFileBacked(*task.region);

    std::size_t position = 0;
    std::uint64_t skipBelow = task.nominalBegin;
    while (position < length && !scanStopped(ctx)) {
        const std::size_t segment = std::min(kSegmentBytes, length - position);
        const std::uintptr_t low = reinterpret_cast<std::uintptr_t>(data + position);
        std::size_t advance = segment;

        /* The bytes that the previous segment already accounted for are not
         * counted twice: the segments overlap by the match width. */
        const std::uint64_t segmentStart = begin + position;
        std::size_t accounted = 0;
        if (skipBelow > segmentStart) {
            accounted = static_cast<std::size_t>(skipBelow - segmentStart);
            if (accounted > segment) accounted = segment;
        }
        const DirectRangeResult result = scanDirectRange(
                ctx, task, out, low, segment, begin + position, skipBelow, page);
        out.scanned += result.consumed;
        ctx.scannedBytes->fetch_add(result.consumed, std::memory_order_relaxed);
        if (fileBacked && ctx.engine != nullptr) {
            const std::size_t walked = result.consumed > accounted
                    ? result.consumed - accounted : 0;
            ctx.engine->addFileBytes(walked);
        }
        advance = result.consumed;
        g_faultLow = 0;
        g_faultHigh = 0;

        const std::size_t segmentEnd = position + advance;
        if (segment <= overlap || segmentEnd >= length) {
            position = length;
            break;
        }
        // The next segment starts before the end of this one, so a match
        // across the border is found. The rows of the overlap were already
        // reported and are skipped.
        position = segmentEnd - overlap;
        skipBelow = begin + segmentEnd;
    }
}

/**
 * One scan worker.
 *
 * The work items are handed out statically (worker n takes every n-th item)
 * so the rows of a worker stay sorted by address. The merge of the workers is
 * then a cheap k-way merge instead of a sort of tens of thousands of rows.
 */
struct ScanWorker {
    ScanContext* context = nullptr;
    const std::vector<ScanTask>* tasks = nullptr;
    std::size_t workerId = 0;
    std::size_t workerCount = 1;
    ScanWorkerResult* output = nullptr;
};

void* scanWorkerMain(void* argument) {
    ScanWorker* worker = static_cast<ScanWorker*>(argument);
    ScanContext& ctx = *worker->context;
    // The game may have replaced the crash handler since the scan started.
    ensureFaultHandler();
    for (std::size_t index = worker->workerId; index < worker->tasks->size();
         index += worker->workerCount) {
        if (scanStopped(ctx)) break;
        scanRegion(ctx, (*worker->tasks)[index], *worker->output);
    }
    return nullptr;
}

/** One group worker. */
struct GroupWorker {
    ScanContext* context = nullptr;
    const std::vector<ScanTask>* tasks = nullptr;
    const std::vector<std::vector<std::uint8_t>>* patterns = nullptr;
    std::size_t workerId = 0;
    std::size_t workerCount = 1;
    ScanWorkerResult* output = nullptr;
};

void* groupWorkerMain(void* argument) {
    GroupWorker* worker = static_cast<GroupWorker*>(argument);
    ScanContext& ctx = *worker->context;
    // The game may have replaced the crash handler since the scan started.
    ensureFaultHandler();
    for (std::size_t index = worker->workerId; index < worker->tasks->size();
         index += worker->workerCount) {
        if (scanStopped(ctx)) break;
        scanGroupRegion(ctx, (*worker->tasks)[index], *worker->patterns, *worker->output);
    }
    return nullptr;
}

/** Number of worker threads used by the scanner. */
int scanThreadCount() {
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    if (cores <= 1) return 1;
    // One core stays free for the game itself, the scanner never uses more
    // than eight workers: beyond that the syscall overhead wins.
    int workers = static_cast<int>(cores - 1);
    if (workers > 8) workers = 8;
    if (workers < 1) workers = 1;
    return workers;
}

} // namespace

void formatScanHit(ScanHit* hit) {
    if (hit == nullptr || hit->width == 0) return;
    if (!hit->value.empty() && !hit->type.empty()) return;
    const ValueType type = static_cast<ValueType>(hit->typeId);
    const std::size_t width = hit->width;
    hit->value = formatScannedValue(hit->bytes, width, type,
                                     static_cast<int>(hit->xorKey));
    hit->type = valueTypeName(type);
}

ValueType parseValueType(const std::string& text, bool* ok) {
    std::string lower = trimText(text);
    for (char& character : lower) character = static_cast<char>(std::tolower(character));
    ValueType type = ValueType::Dword;
    bool parsed = true;
    if (lower == "byte" || lower == "b" || lower == "i8") type = ValueType::Byte;
    else if (lower == "word" || lower == "w" || lower == "i16") type = ValueType::Word;
    else if (lower == "dword" || lower == "d" || lower == "i32") type = ValueType::Dword;
    else if (lower == "qword" || lower == "q" || lower == "i64") type = ValueType::Qword;
    else if (lower == "float" || lower == "f") type = ValueType::Float;
    else if (lower == "double" || lower == "e") type = ValueType::Double;
    else if (lower == "xor" || lower == "x") type = ValueType::Xor;
    else if (lower == "auto" || lower == "a") type = ValueType::Auto;
    else parsed = false;
    if (ok != nullptr) *ok = parsed;
    return type;
}

std::size_t valueTypeWidth(ValueType type) {
    switch (type) {
        case ValueType::Byte: return 1;
        case ValueType::Word: return 2;
        case ValueType::Dword: return 4;
        case ValueType::Qword: return 8;
        case ValueType::Float: return 4;
        case ValueType::Double: return 8;
        case ValueType::Xor: return 4;
        case ValueType::Auto: return 0;
    }
    return 0;
}

std::string valueTypeName(ValueType type) {
    switch (type) {
        case ValueType::Byte: return "byte";
        case ValueType::Word: return "word";
        case ValueType::Dword: return "dword";
        case ValueType::Qword: return "qword";
        case ValueType::Float: return "float";
        case ValueType::Double: return "double";
        case ValueType::Xor: return "xor";
        case ValueType::Auto: return "auto";
    }
    return "dword";
}

std::string regionClassName(const MapRegion& region) {
    const std::uint32_t flag = classifyRegion(region);
    if (flag & static_cast<std::uint32_t>(RegionFlag::AppCode)) return "ca";
    if (flag & static_cast<std::uint32_t>(RegionFlag::AppData)) return "da";
    if (flag & static_cast<std::uint32_t>(RegionFlag::Anonymous)) return "an";
    if (flag & static_cast<std::uint32_t>(RegionFlag::Heap)) return "he";
    if (flag & static_cast<std::uint32_t>(RegionFlag::Stack)) return "st";
    if (flag & static_cast<std::uint32_t>(RegionFlag::System)) return "sy";
    if (flag & static_cast<std::uint32_t>(RegionFlag::Java)) return "js";
    if (flag & static_cast<std::uint32_t>(RegionFlag::Ashmem)) return "as";
    return "sy";
}

/**
 * True when a mapping is backed by a FILE (5.4.3).
 *
 * The APK, its .so libraries, its .dex/.oat images and its extracted
 * resources are mapped from the flash. Touching a cold page of such a mapping
 * raises a major page fault and pulls the page from the storage one page at a
 * time, without readahead: that is what turned a scan into a 65 second walk.
 *
 * A mapping is file-backed when it has a path that is not a pseudo mapping:
 * the path is not empty, it does not start with '[' (anonymous, heap, stack,
 * ART spaces) and it is not a memfd or an ashmem mapping (those live in RAM).
 */
bool isFileBacked(const MapRegion& region) {
    const std::string& path = region.path;
    if (path.empty()) return false;
    // "[heap]", "[stack]", "[anon:dalvik-main space ...]" are RAM.
    if (path[0] == '[') return false;
    // A memfd mapping (the ART JIT cache) lives in RAM.
    if (path.rfind("/memfd:", 0) == 0) return false;
    // An ashmem mapping lives in RAM.
    if (path.find("/ashmem") != std::string::npos) return false;
    return true;
}

std::uint32_t parseRegionMask(const std::string& text) {
    if (trimText(text).empty()) return 0;
    std::uint32_t mask = 0;
    std::istringstream stream(text);
    std::string token;
    while (std::getline(stream, token, ',')) {
        std::string lower = trimText(token);
        for (char& character : lower) character = static_cast<char>(std::tolower(character));
        if (lower == "ca" || lower == "code" || lower == "appcode") mask |= static_cast<std::uint32_t>(RegionFlag::AppCode);
        else if (lower == "da" || lower == "data" || lower == "appdata") mask |= static_cast<std::uint32_t>(RegionFlag::AppData);
        else if (lower == "an" || lower == "anon" || lower == "anonymous") mask |= static_cast<std::uint32_t>(RegionFlag::Anonymous);
        else if (lower == "he" || lower == "heap") mask |= static_cast<std::uint32_t>(RegionFlag::Heap);
        else if (lower == "st" || lower == "stack") mask |= static_cast<std::uint32_t>(RegionFlag::Stack);
        else if (lower == "sy" || lower == "system") mask |= static_cast<std::uint32_t>(RegionFlag::System);
        else if (lower == "js" || lower == "java") mask |= static_cast<std::uint32_t>(RegionFlag::Java);
        else if (lower == "as" || lower == "ashmem") mask |= static_cast<std::uint32_t>(RegionFlag::Ashmem);
        else if (lower == "all") mask |= kRegionAll;
    }
    return mask;
}

std::vector<ScanHit> MemoryEngine::scanSpec(int pid, const std::string& specText,
                                             std::size_t limit, AccessResult* result) {
    std::vector<ScanHit> hits;
    const auto startedAt = steadyNow();
    cancelRequested.store(false, std::memory_order_relaxed);
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        lastScanBytes = 0;
        lastScanMillisValue = 0.0;
        lastScanWorkersValue = 0;
        lastScanPathValue = (pid == getpid()) ? "direct" : "process_vm";
    }

    AccessResult mapsResult;
    const std::vector<MapRegion> maps = readMaps(pid, &mapsResult);
    if (maps.empty()) {
        setResult(result, mapsResult.status, mapsResult.message);
        return hits;
    }

    const std::map<std::string, std::string> values = parseSpecMap(specText);
    Spec spec;
    spec.mode = specValue(values, "mode", "exact");
    spec.type = specValue(values, "type", "dword");
    spec.value = specValue(values, "value");
    spec.outside = specValue(values, "outside") == "1" || specValue(values, "outside") == "true";
    spec.groupSize = 512;
    parseSize(specValue(values, "groupSize", "512"), &spec.groupSize);
    if (spec.groupSize < 2) spec.groupSize = 2;
    if (spec.groupSize > kMaxGroupSize) spec.groupSize = kMaxGroupSize;
    spec.ordered = specValue(values, "ordered") == "1" || specValue(values, "ordered") == "true";
    spec.pattern = specValue(values, "pattern");
    spec.text = specValue(values, "text");
    spec.encoding = specValue(values, "encoding", "utf8");
    spec.address = specValue(values, "address");
    spec.mask = specValue(values, "mask");
    spec.increment = specValue(values, "increment");
    parseSize(specValue(values, "maxOffset", "4096"), &spec.maxOffset);
    parseSize(specValue(values, "width", "4"), &spec.width);
    parseDouble(specValue(values, "min", "0"), &spec.minValue);
    parseDouble(specValue(values, "max", "0"), &spec.maxValue);
    {
        std::uint64_t xorKey = 0;
        parseU64(specValue(values, "xor", "0"), &xorKey);
        spec.xorKey = static_cast<int>(xorKey & 0xffffffffull);
    }
    spec.regions = parseRegionMask(specValue(values, "regions"));

    // Optional address window: "from" and "to" limit the scan to one range.
    std::uint64_t rangeStart = 0;
    std::uint64_t rangeEnd = 0;
    const bool hasAddressRange =
        parseU64(specValue(values, "from"), &rangeStart) &&
        parseU64(specValue(values, "to"), &rangeEnd) &&
        rangeEnd > rangeStart;

    // Baseline size for an unknown scan: how many slots are kept for refine.
    std::size_t baselineLimit = kDefaultBaselineEntries;
    parseSize(specValue(values, "baseline", "200000"), &baselineLimit);
    if (baselineLimit < kMinBaselineEntries) baselineLimit = kMinBaselineEntries;
    if (baselineLimit > kMaxBaselineEntries) baselineLimit = kMaxBaselineEntries;

    // How many matches a scan is allowed to STORE. The caller limit only
    // controls how many rows are returned, never how much is kept. Zero is
    // the explicit unlimited value; an omitted value stays at the 50K default.
    spec.maxResults = kDefaultMaxResults;
    const std::string maxResultsText = trimText(specValue(values, "maxResults", "50000"));
    const bool unlimitedResults = maxResultsText == "0";
    if (unlimitedResults) {
        spec.maxResults = std::numeric_limits<std::size_t>::max();
        baselineLimit = std::numeric_limits<std::size_t>::max();
    } else {
        parseSize(maxResultsText, &spec.maxResults);
        if (spec.maxResults < kMinMaxResults) spec.maxResults = kMinMaxResults;
    }

    /* The legacy cold key remains accepted for protocol compatibility.
     * Every scan reads every page regardless of its value. */

    const std::string valuesText = specValue(values, "values");
    if (!valuesText.empty()) {
        std::istringstream stream(valuesText);
        std::string token;
        while (std::getline(stream, token, ',')) {
            const std::string clean = trimText(token);
            if (!clean.empty()) spec.values.push_back(clean);
        }
    }
    const std::string targetsText = specValue(values, "targets");
    if (!targetsText.empty()) {
        std::istringstream stream(targetsText);
        std::string token;
        while (std::getline(stream, token, ',')) {
            std::uint64_t target = 0;
            if (parseU64(trimText(token), &target)) spec.targets.push_back(target);
        }
    }
    const std::string addrsText = specValue(values, "addrs");
    if (!addrsText.empty()) {
        std::istringstream stream(addrsText);
        std::string token;
        while (std::getline(stream, token, ',')) {
            std::uint64_t target = 0;
            if (parseU64(trimText(token), &target)) spec.addrs.push_back(target);
        }
    }

    const std::uint32_t regionMask = spec.regions != 0 ? spec.regions : kRegionDefault;

    /* ---- address mask search: filters the previous result set ---- */
    if (spec.mode == "addr") {
        std::vector<ScanHit> currentResults;
        std::vector<SnapshotEntry> currentSnapshot;
        {
            std::lock_guard<std::mutex> lock(stateMutex);
            currentResults = results;
            currentSnapshot = snapshot;
        }
        // The very same predicate is applied to the result list and to the
        // refine working set, so both stay index aligned after the filter.
        std::vector<ScanHit> filteredHits;
        std::vector<SnapshotEntry> filteredSnapshot;
        for (const ScanHit& hit : currentResults) {
            if (!matchAddressMask(hit.address, spec.address, spec.mask)) continue;
            filteredHits.push_back(hit);
        }
        for (const SnapshotEntry& entry : currentSnapshot) {
            if (!matchAddressMask(entry.address, spec.address, spec.mask)) continue;
            filteredSnapshot.push_back(entry);
        }
        {
            std::lock_guard<std::mutex> lock(stateMutex);
            results = filteredHits;
            snapshot = filteredSnapshot;
            lastResultCount = filteredHits.size();
        }
        const std::size_t returnedCount = std::min(limit, filteredHits.size());
        std::vector<ScanHit> returned(filteredHits.begin(),
                                      filteredHits.begin() + static_cast<std::ptrdiff_t>(returnedCount));
        setResult(result, AccessStatus::Ok, "address filter applied", filteredHits.size());
        return returned;
    }

    bool typeOk = true;
    ValueType type = parseValueType(spec.type, &typeOk);
    if (!typeOk) {
        setResult(result, AccessStatus::InvalidLength, "unknown data type");
        return hits;
    }

    std::vector<ValueType> typeList;
    if (type == ValueType::Auto) {
        typeList.push_back(ValueType::Byte);
        typeList.push_back(ValueType::Word);
        typeList.push_back(ValueType::Dword);
        typeList.push_back(ValueType::Qword);
        typeList.push_back(ValueType::Float);
        typeList.push_back(ValueType::Double);
    } else {
        typeList.push_back(type);
    }

    /* 5.4.16: the result budget of EVERY data type.
     *
     * The BYTE width of a value matches 1 in every 256 bytes, so an AUTO
     * search in a game produces millions of byte hits while the DWORD that
     * really holds the value is ONE hit. With one shared budget the byte
     * hits fill the result set, the walk stops early and the wide match is
     * never even looked at: that is the "the coins never show up" bug.
     *
     * The narrow widths therefore only keep a small slice of the result set
     * and the walk goes on: the wide types are found and they stay in the
     * refine baseline, so the DECREASED and EQUAL filters work on them. */
    std::size_t typeBudgets[8] = {0, 0, 0, 0, 0, 0, 0, 0};
    std::size_t budgetedTypes = 0;
    bool stopOnExhausted = false;
    if (typeList.size() > 1) {
        const bool unlimited =
                spec.maxResults == std::numeric_limits<std::size_t>::max();
        const std::size_t reference =
                unlimited ? kAutoBudgetReference : spec.maxResults;
        const std::size_t narrow = std::max<std::size_t>(256, reference / 64);
        typeBudgets[static_cast<std::size_t>(ValueType::Byte)] = narrow;
        typeBudgets[static_cast<std::size_t>(ValueType::Word)] = narrow;
        if (unlimited) {
            /* Without a global cap the wide types need a cap of their own,
             * or the walk would keep going over the whole memory after the
             * result set is full. */
            typeBudgets[static_cast<std::size_t>(ValueType::Dword)] = reference / 4;
            typeBudgets[static_cast<std::size_t>(ValueType::Qword)] = reference / 8;
            typeBudgets[static_cast<std::size_t>(ValueType::Float)] = reference / 8;
            typeBudgets[static_cast<std::size_t>(ValueType::Double)] = reference / 8;
        }
        for (const ValueType candidate : typeList) {
            if (typeBudgets[static_cast<std::size_t>(candidate)] > 0) budgetedTypes++;
        }
        stopOnExhausted = budgetedTypes == typeList.size();
    }

    std::vector<std::uint8_t> aobBytes;
    std::vector<std::uint8_t> aobMask;
    if (spec.mode == "aob") {
        if (!buildAobPattern(spec.pattern, &aobBytes, &aobMask)) {
            setResult(result, AccessStatus::InvalidLength, "bad aob pattern");
            return hits;
        }
    }

    /* The needles of an exact search: one per data type that can hold the
     * searched value. The needles are grouped by their anchor byte, so one
     * memchr pass serves every type of a group. This is what makes FLOAT,
     * DOUBLE and AUTO as fast as a DWORD search. */
    std::vector<ExactNeedle> exactNeedles;
    std::vector<ExactGroup> exactGroups;
    if (spec.mode == "exact") {
        for (const ValueType candidate : typeList) {
            ExactNeedle needle;
            if (!buildExactNeedle(spec.value, candidate, spec.xorKey, &needle)) continue;
            exactNeedles.push_back(needle);
        }
        if (exactNeedles.empty()) {
            // The value does not fit ANY of the selected types.
            setResult(result, AccessStatus::NotFound, "value does not fit the data type");
            return hits;
        }
        // Group the needles by their anchor byte. The integer types share the
        // lowest byte of the value, so AUTO needs one pass for the whole
        // integer family plus one for float and one for double.
        for (std::size_t index = 0; index < exactNeedles.size(); ++index) {
            const ExactNeedle& needle = exactNeedles[index];
            // The anchor is the byte of the needle that memchr looks for. The
            // LOWEST byte of an integer value is shared by every width, the
            // HIGHEST byte of a float/double is the sign and the exponent.
            const std::size_t anchorOffset =
                    (needle.type == ValueType::Float || needle.type == ValueType::Double)
                            ? needle.width - 1
                            : 0;
            const std::uint8_t anchorByte = needle.bytes[anchorOffset];
            std::size_t group = exactGroups.size();
            for (std::size_t candidate = 0; candidate < exactGroups.size(); ++candidate) {
                if (exactGroups[candidate].anchorByte == anchorByte &&
                    exactGroups[candidate].anchorOffset == anchorOffset) {
                    group = candidate;
                    break;
                }
            }
            if (group == exactGroups.size()) {
                ExactGroup fresh;
                fresh.anchorByte = anchorByte;
                fresh.anchorOffset = anchorOffset;
                exactGroups.push_back(fresh);
            }
            exactGroups[group].needles.push_back(index);
        }
    }

    std::vector<std::vector<std::uint8_t>> needles;
    std::vector<std::vector<std::uint8_t>> needleMasks;
    if (spec.mode == "aob") {
        needles.push_back(aobBytes);
        needleMasks.push_back(aobMask);
    }
    if (spec.mode == "text") {
        if (spec.encoding == "utf16le") {
            needles.push_back(toUtf16Le(spec.text));
        } else if (spec.encoding == "auto") {
            needles.push_back(std::vector<std::uint8_t>(spec.text.begin(), spec.text.end()));
            const std::vector<std::uint8_t> wide = toUtf16Le(spec.text);
            if (wide != needles.front()) needles.push_back(wide);
        } else {
            needles.push_back(std::vector<std::uint8_t>(spec.text.begin(), spec.text.end()));
        }
        for (std::size_t index = 0; index < needles.size(); ++index) {
            needleMasks.push_back(std::vector<std::uint8_t>(needles[index].size(), 0xff));
        }
        if (needles.empty() || needles.front().empty()) {
            setResult(result, AccessStatus::InvalidLength, "empty search text");
            return hits;
        }
    }

    // The refine working set: every candidate slot for an unknown scan, one
    // entry per match for an exact/range scan, empty for the other modes.
    const bool unknownBaseline = spec.mode == "unknown";
    const bool numericBaseline = unknownBaseline || spec.mode == "exact" || spec.mode == "range";

    double wantedNumber = 0.0;
    std::uint64_t wantedInteger = 0;
    bool wantedIsInteger = parseU64(spec.value, &wantedInteger);
    if (!wantedIsInteger) wantedIsInteger = false;
    const bool wantedIsNumber = parseDouble(spec.value, &wantedNumber);
    float wantedFloat = 0.0f;
    if (wantedIsNumber) wantedFloat = static_cast<float>(wantedNumber);

    std::size_t maxMatchWidth = 1;
    for (const ValueType candidate : typeList) maxMatchWidth = std::max(maxMatchWidth, valueTypeWidth(candidate));
    if (spec.mode == "aob" || spec.mode == "text") {
        for (const std::vector<std::uint8_t>& needle : needles) maxMatchWidth = std::max(maxMatchWidth, needle.size());
    }
    if (spec.mode == "pointer") {
        maxMatchWidth = std::max(maxMatchWidth, static_cast<std::size_t>(spec.width == 8 ? 8 : 4));
    }
    const std::size_t overlap = maxMatchWidth > 0 ? maxMatchWidth - 1 : 0;

    /* ---- the work items of the walk ----
     * Every mapping is split into pieces of a few MB, so the workers really
     * run in parallel. One 1 GB heap region would leave every core but one
     * idle otherwise. The pieces overlap by the match width, so a value that
     * straddles a piece border is still found. */
    constexpr std::uint64_t kPieceBytes = 8ull * 1024ull * 1024ull;
    std::vector<MapRegion> scanRegions;
    scanRegions.reserve(maps.size());
    for (const MapRegion& region : maps) {
        if (!region.readable) continue;
        if (skipPseudoRegion(region)) continue;
        if ((classifyRegion(region) & regionMask) == 0) continue;
        scanRegions.push_back(region);
    }
    /* 5.4.3: the regions are walked in the order that pays off. The
     * anonymous, heap, stack, java and ashmem mappings come first, the
     * FILE-BACKED mappings come LAST: a value that lives in the heap is
     * found in the first milliseconds and the tail of the walk is only a
     * bonus. The sort is stable, so the regions of one class keep their
     * address order. */
    std::stable_sort(scanRegions.begin(), scanRegions.end(),
                     [](const MapRegion& left, const MapRegion& right) {
                         return regionScanPriority(left) < regionScanPriority(right);
                     });

    std::vector<ScanTask> tasks;
    tasks.reserve(scanRegions.size() * 2u);
    for (const MapRegion& region : scanRegions) {
        std::uint64_t begin = region.start;
        std::uint64_t end = region.end;
        if (hasAddressRange) {
            if (end <= rangeStart || begin >= rangeEnd) continue;
            if (begin < rangeStart) begin = rangeStart;
            if (end > rangeEnd) end = rangeEnd;
        }
        const std::uint64_t span = end - begin;
        if (span == 0) continue;
        if (spec.mode == "group") {
            // The group window needs the memory around the candidate, so the
            // pieces overlap by the group size.
            const std::size_t groupWidth = valueTypeWidth(typeList.empty() ? ValueType::Dword
                                                                          : typeList.front());
            const std::uint64_t groupOverlap =
                    static_cast<std::uint64_t>(std::max<std::size_t>(spec.groupSize, groupWidth + 1))
                    + groupWidth;
            if (span <= kPieceBytes) {
                ScanTask task;
                task.region = &region;
                task.pieceBegin = begin;
                task.pieceEnd = end;
                task.nominalBegin = begin;
                task.alignmentBase = begin;
                tasks.push_back(task);
                continue;
            }
            const std::uint64_t pieces = (span + kPieceBytes - 1) / kPieceBytes;
            for (std::uint64_t piece = 0; piece < pieces; ++piece) {
                const std::uint64_t nominal = begin + piece * kPieceBytes;
                ScanTask task;
                task.region = &region;
                task.pieceBegin = piece == 0 ? nominal : nominal - groupOverlap;
                task.pieceEnd = std::min(end, nominal + kPieceBytes);
                task.nominalBegin = nominal;
                task.alignmentBase = begin;
                tasks.push_back(task);
            }
            continue;
        }
        if (span <= kPieceBytes) {
            ScanTask task;
            task.region = &region;
            task.pieceBegin = begin;
            task.pieceEnd = end;
            task.nominalBegin = begin;
            task.alignmentBase = begin;
            tasks.push_back(task);
            continue;
        }
        const std::uint64_t pieces = (span + kPieceBytes - 1) / kPieceBytes;
        for (std::uint64_t piece = 0; piece < pieces; ++piece) {
            const std::uint64_t nominal = begin + piece * kPieceBytes;
            ScanTask task;
            task.region = &region;
            task.pieceBegin = piece == 0 ? nominal : nominal - overlap;
            task.pieceEnd = std::min(end, nominal + kPieceBytes);
            task.nominalBegin = nominal;
            task.alignmentBase = begin;
            tasks.push_back(task);
        }
    }

    /* When the work items are in address order (a scan that only walks one
     * region, for example), the merge of the workers is sorted already and
     * the rows do not have to be sorted again at the end. */
    bool addressOrdered = true;
    for (std::size_t index = 1; index < tasks.size(); ++index) {
        if (tasks[index].pieceBegin < tasks[index - 1].pieceBegin) {
            addressOrdered = false;
            break;
        }
    }

    /* ---- shared state of the parallel walk ----
     * The walk is split over several worker threads. Every worker owns its
     * read buffer and collects its own hits, so the only shared things are
     * the stop flag and the counters that cap the result set. */
    std::atomic<bool> stoppedFlag(false);
    std::atomic<std::size_t> totalHits(0);
    std::atomic<std::size_t> baselineCount(0);
    /* 5.4.16: one counter per data type, so the budget of every type is
     * tracked on its own. */
    std::atomic<std::size_t> typeCounters[8];
    for (std::size_t index = 0; index < 8; index++) {
        typeCounters[index].store(0, std::memory_order_relaxed);
    }

    ScanContext context;
    context.pid = pid;
    context.spec = &spec;
    context.typeList = &typeList;
    context.needles = &needles;
    context.needleMasks = &needleMasks;
    context.regionMask = regionMask;
    context.hasAddressRange = hasAddressRange;
    context.rangeStart = rangeStart;
    context.rangeEnd = rangeEnd;
    context.wantedNumber = wantedNumber;
    context.wantedInteger = wantedInteger;
    context.wantedIsInteger = wantedIsInteger;
    context.wantedIsNumber = wantedIsNumber;
    context.wantedFloat = wantedFloat;
    context.exactNeedles = &exactNeedles;
    context.exactGroups = &exactGroups;
    context.overlap = overlap;
    context.baselineLimit = baselineLimit;
    context.maxResults = spec.maxResults;
    context.typeBudgets = typeBudgets;
    context.typeCounts = typeCounters;
    context.budgetedTypes = budgetedTypes;
    // The pointer search follows the pointer size of the process, unless the
    // caller asked for a specific width.
    context.pointerWidth = values.count("width") > 0 ? (spec.width == 8 ? 8 : 4)
                                                     : sizeof(void*);
    context.stopped = &stoppedFlag;
    context.totalHits = &totalHits;
    context.baselineCount = &baselineCount;
    context.scannedBytes = &liveBytes;
    context.engine = this;

    /* ---- the live feed starts empty ---- */
    {
        std::lock_guard<std::mutex> lock(liveMutex);
        liveHits.clear();
        liveTotal = 0;
        liveBytes.store(0, std::memory_order_relaxed);
        // 5.4.3: the cold page telemetry belongs to this run.
        liveColdBytes.store(0, std::memory_order_relaxed);
        liveFileBytes.store(0, std::memory_order_relaxed);
        liveDone = false;
        liveError.clear();
    }

    // The guard catches a page that is unmapped while the scan runs.
    FaultGuard faultGuard;

    std::vector<ScanWorkerResult> workerResults;
    bool hitLimitReached = false;
    std::size_t scanned = 0;

    if (spec.mode == "group") {
        if (spec.values.size() < 2) {
            setResult(result, AccessStatus::InvalidLength, "group needs at least two values");
            return hits;
        }
        std::vector<std::vector<std::uint8_t>> patterns;
        for (const std::string& entry : spec.values) {
            std::uint8_t patternBuffer[8] = {0, 0, 0, 0, 0, 0, 0, 0};
            std::size_t width = 0;
            if (!buildPattern(entry, typeList.front(), spec.xorKey, patternBuffer, &width)) continue;
            patterns.push_back(std::vector<std::uint8_t>(patternBuffer, patternBuffer + width));
        }
        if (patterns.size() < 2) {
            setResult(result, AccessStatus::InvalidLength, "group needs at least two values");
            return hits;
        }
        const std::size_t workers = std::max<std::size_t>(
                1, std::min<std::size_t>(static_cast<std::size_t>(scanThreadCount()),
                                         tasks.size()));
        workerResults.resize(workers);
        std::vector<pthread_t> handles;
        std::vector<GroupWorker> groupWorkers(workers);
        for (std::size_t index = 0; index < workers; ++index) {
            groupWorkers[index].context = &context;
            groupWorkers[index].tasks = &tasks;
            groupWorkers[index].patterns = &patterns;
            groupWorkers[index].workerId = index;
            groupWorkers[index].workerCount = workers;
            groupWorkers[index].output = &workerResults[index];
            pthread_t handle = 0;
            if (pthread_create(&handle, nullptr, groupWorkerMain, &groupWorkers[index]) == 0) {
                handles.push_back(handle);
            } else {
                groupWorkerMain(&groupWorkers[index]);
            }
        }
        for (const pthread_t handle : handles) pthread_join(handle, nullptr);
    } else {
        const std::size_t workers = std::max<std::size_t>(
                1, std::min<std::size_t>(static_cast<std::size_t>(scanThreadCount()),
                                         tasks.size()));
        workerResults.resize(workers);
        std::vector<pthread_t> handles;
        std::vector<ScanWorker> scanWorkers(workers);
        for (std::size_t index = 0; index < workers; ++index) {
            scanWorkers[index].context = &context;
            scanWorkers[index].tasks = &tasks;
            scanWorkers[index].workerId = index;
            scanWorkers[index].workerCount = workers;
            scanWorkers[index].output = &workerResults[index];
            pthread_t handle = 0;
            if (pthread_create(&handle, nullptr, scanWorkerMain, &scanWorkers[index]) == 0) {
                handles.push_back(handle);
            } else {
                scanWorkerMain(&scanWorkers[index]);
            }
        }
        for (const pthread_t handle : handles) pthread_join(handle, nullptr);
    }

    /* ---- merge the workers ----
     * The workers do NOT walk their pieces in address order any more: the
     * regions are walked in the order that pays off (5.4.3), so the rows of a
     * worker follow that order. The merge is still a k-way merge (no big sort
     * of tens of thousands of rows), and the rows are sorted by address once
     * at the end: the result list and the refine working set stay index
     * aligned and the bulk actions (edit all, fill) hit the memory in one
     * direction. */
    std::vector<ScanHit> allHits;
    std::vector<SnapshotEntry> allSnapshot;
    const bool keepSnapshot = numericBaseline && !unknownBaseline;
    {
        std::vector<std::size_t> cursor(workerResults.size(), 0);
        while (true) {
            std::size_t best = workerResults.size();
            std::uint64_t bestAddress = 0;
            std::uint8_t bestType = 0;
            for (std::size_t index = 0; index < workerResults.size(); ++index) {
                const std::vector<ScanHit>& list = workerResults[index].hits;
                if (cursor[index] >= list.size()) continue;
                const ScanHit& hit = list[cursor[index]];
                if (best == workerResults.size() || hit.address < bestAddress ||
                    (hit.address == bestAddress && hit.typeId < bestType)) {
                    best = index;
                    bestAddress = hit.address;
                    bestType = hit.typeId;
                }
            }
            if (best == workerResults.size()) break;
            allHits.push_back(workerResults[best].hits[cursor[best]]);
            if (keepSnapshot) {
                allSnapshot.push_back(workerResults[best].snapshot[cursor[best]]);
            }
            ++cursor[best];
        }
        if (unknownBaseline) {
            // The baseline of an unknown scan holds every slot.
            std::vector<std::size_t> snapshotCursor(workerResults.size(), 0);
            while (true) {
                std::size_t best = workerResults.size();
                std::uint64_t bestAddress = 0;
                std::uint8_t bestType = 0;
                for (std::size_t index = 0; index < workerResults.size(); ++index) {
                    const std::vector<SnapshotEntry>& list = workerResults[index].snapshot;
                    if (snapshotCursor[index] >= list.size()) continue;
                    const SnapshotEntry& entry = list[snapshotCursor[index]];
                    if (best == workerResults.size() || entry.address < bestAddress ||
                        (entry.address == bestAddress && entry.type < bestType)) {
                        best = index;
                        bestAddress = entry.address;
                        bestType = entry.type;
                    }
                }
                if (best == workerResults.size()) break;
                allSnapshot.push_back(workerResults[best].snapshot[snapshotCursor[best]]);
                ++snapshotCursor[best];
            }
        }
    }
    for (const ScanWorkerResult& workerResult : workerResults) {
        scanned += workerResult.scanned;
        if (workerResult.hitLimitReached) hitLimitReached = true;
    }
    const bool stopped = stoppedFlag.load(std::memory_order_relaxed);

    /* 5.4.3: the regions are walked in the order that pays off, so the rows
     * are sorted by address once at the end. The sort is stable, so the rows
     * of one address keep their order and the result list stays index aligned
     * with the refine working set. When the priority order was the address
     * order, the merge is sorted already and nothing has to be sorted. */
    if (!addressOrdered) {
        if (unknownBaseline) {
            std::stable_sort(allSnapshot.begin(), allSnapshot.end(),
                             [](const SnapshotEntry& left, const SnapshotEntry& right) {
                                 return left.address < right.address;
                             });
        } else {
            std::stable_sort(allHits.begin(), allHits.end(),
                             [](const ScanHit& left, const ScanHit& right) {
                                 return left.address < right.address;
                             });
            if (keepSnapshot) {
                std::stable_sort(allSnapshot.begin(), allSnapshot.end(),
                                 [](const SnapshotEntry& left, const SnapshotEntry& right) {
                                     return left.address < right.address;
                                 });
            }
        }
    }

    if (unknownBaseline) {
        /* The visible rows are the first slots of the baseline, so the result
         * list and the refine working set stay index aligned. */
        const std::size_t visible = std::min(kMaxVisibleHits, allSnapshot.size());
        allHits.reserve(visible);
        for (std::size_t index = 0; index < visible; ++index) {
            const SnapshotEntry& entry = allSnapshot[index];
            ScanHit hit;
            hit.address = entry.address;
            hit.width = entry.width;
            hit.typeId = entry.type;
            hit.xorKey = entry.xorKey;
            std::memcpy(hit.bytes, entry.bytes, entry.width);
            allHits.push_back(hit);
        }
    }

    {
        std::lock_guard<std::mutex> lock(stateMutex);
        lastScanBytes = scanned;
        activeResultLimit = spec.maxResults;
        if (numericBaseline) {
            snapshot = std::move(allSnapshot);
        } else {
            // group/aob/text/pointer have no numeric baseline to refine.
            snapshot.clear();
        }
        results = std::move(allHits);
        lastResultCount = results.size();
    }
    /* 5.4.16: the breakdown per data type. The user needs to know WHICH
     * width really holds the value: an AUTO search of 213 finds thousands of
     * byte hits and one DWORD, and only the second one is the coin. */
    {
        std::size_t perType[8] = {0, 0, 0, 0, 0, 0, 0, 0};
        for (const ScanHit& hit : results) {
            if (hit.typeId > 7) continue;
            perType[hit.typeId]++;
        }
        std::ostringstream breakdown;
        for (std::size_t index = 0; index < 8; index++) {
            if (perType[index] == 0) continue;
            if (breakdown.tellp() > 0) breakdown << ',';
            breakdown << valueTypeName(static_cast<ValueType>(index))
                     << '=' << perType[index];
        }
        std::lock_guard<std::mutex> lock(stateMutex);
        lastTypeBreakdownValue = breakdown.str();
    }
    {
        std::lock_guard<std::mutex> lock(liveMutex);
        liveTotal = totalHits.load(std::memory_order_relaxed);
        liveDone = true;
    }
    // The caller only receives the first 'limit' rows, the engine keeps them all.
    const std::size_t returnedCount = std::min(limit, results.size());
    std::vector<ScanHit> returned(results.begin(),
                                  results.begin() + static_cast<std::ptrdiff_t>(returnedCount));
    const bool cancelled = cancelRequested.exchange(false, std::memory_order_relaxed);
    const char* message = cancelled ? "scan cancelled"
                                    : ((hitLimitReached || stopped) ? "hit limit reached"
                                                                   : "scan complete");
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        std::ostringstream detail;
        detail << message << ": " << results.size() << " matches kept, "
               << snapshot.size() << " in the refine baseline";
        lastMessageValue = detail.str();
    }
    setResult(result, AccessStatus::Ok, message, results.size());
    {
        // Telemetry: the app shows it and the log keeps it, so a slow run can
        // be told apart from a slow phone.
        const double elapsedMs = std::chrono::duration<double, std::milli>(
                steadyNow() - startedAt).count();
        std::lock_guard<std::mutex> lock(stateMutex);
        lastScanMillisValue = elapsedMs;
        lastScanWorkersValue = workerResults.size();
        lastScanPathValue = (pid == getpid()) ? "direct" : "process_vm";
    }
    return returned;
}

namespace {
/** Real byte width of a snapshot entry. */
std::size_t snapshotEntryWidth(const SnapshotEntry& entry) {
    const ValueType type = static_cast<ValueType>(entry.type);
    const std::size_t fallback = valueTypeWidth(type);
    return entry.width != 0 ? entry.width : fallback;
}
} // namespace

namespace {

/** Shared state of one refine run. */
    struct RefineContext {
    int pid = 0;
    std::string mode;
    double wanted = 0.0;
    double minDelta = 0.0;
    double maxDelta = 0.0;
    WantedInteger wantedInteger;
    std::atomic<bool>* stopped = nullptr;
    std::atomic<std::size_t>* totalHits = nullptr;
    MemoryEngine* engine = nullptr;
    /* 5.4.3: the file-backed ranges of the target and the cold page
     * telemetry of the refine. */
    const std::vector<std::pair<std::uint64_t, std::uint64_t>>* fileRanges = nullptr;
    std::atomic<std::size_t>* coldBytes = nullptr;
    std::atomic<std::size_t>* fileBytes = nullptr;
    /** Result cap inherited from the scan; SIZE_MAX means genuinely unlimited. */
    std::size_t maxResults = std::numeric_limits<std::size_t>::max();
    /** Target-map check for each remote candidate of a batch. */
    const std::vector<std::uint8_t>* remoteAllowed = nullptr;
};

inline bool refineStopped(const RefineContext& ctx) {
    return ctx.stopped->load(std::memory_order_relaxed) ||
           (ctx.engine != nullptr && ctx.engine->scanCancellationRequested());
}

/** Output of one refine worker. */
struct RefineWorkerResult {
    std::vector<SnapshotEntry> survivors;
    std::vector<ScanHit> hits;
    /* Telemetry of the worker: what was really read and what was dropped. */
    std::size_t read = 0;          // candidates that were really read
    std::size_t coldSkipped = 0;   // cold page of a file-backed mapping
    std::size_t failed = 0;        // the read failed: the page died under us
    bool hitLimitReached = false;
};

constexpr std::size_t kRefineBlockBytes = 64u * 1024u;
constexpr std::uint64_t kRefineMaxGap = 256u;
constexpr std::size_t kRefineIoBatch = 1024u;
constexpr std::size_t kRefineSlotBytes = 8u;

/** Last candidate of one nearby run. */
std::size_t refineRunLast(const std::vector<SnapshotEntry>& entries,
                                  std::size_t index, std::size_t to,
                                  std::uint64_t* runEndOutput) {
    const std::uint64_t runStart = entries[index].address;
    std::uint64_t runEnd = runStart + snapshotEntryWidth(entries[index]);
    std::size_t runLast = index;
    while (runLast + 1 < to) {
        const SnapshotEntry& next = entries[runLast + 1];
        const std::uint64_t nextEnd = next.address + snapshotEntryWidth(next);
        if (next.address < runEnd) { runEnd = nextEnd; ++runLast; continue; }
        if (next.address - runEnd > kRefineMaxGap) break;
        if (nextEnd - runStart > kRefineBlockBytes) break;
        runEnd = nextEnd;
        ++runLast;
    }
    *runEndOutput = runEnd;
    return runLast;
}

/**
 * Refines one slice of the baseline.
 *
 * The memory is read in blocks: one process_vm_readv per contiguous run
 * instead of one syscall per candidate. The block size and the maximum gap
 * are the same as before, only the bookkeeping around them changed.
 */
void refineRange(const RefineContext& ctx, const std::vector<SnapshotEntry>& entries,
                 std::size_t from, std::size_t to, RefineWorkerResult& out) {
    const bool selfPath = ctx.pid == getpid();
    std::vector<std::uint8_t> block;
    // The survivors of this worker, published to the live feed in batches.
    std::vector<ScanHit> pending;

    /* The external path keeps the bytes of the scattered candidates in a
     * small cache. One batch fills up to 1024 slots with one syscall. */
    std::vector<std::uint8_t> scatteredValues(
            selfPath ? 0u : (to - from) * kRefineSlotBytes, 0);
    std::vector<std::uint8_t> scatteredState(selfPath ? 0u : to - from, 0);
    std::vector<std::uint8_t> staging(
            selfPath ? 0u : kRefineIoBatch * kRefineSlotBytes, 0);
    std::vector<iovec> batchLocal;
    std::vector<iovec> batchRemote;
    std::vector<std::size_t> batchIndices;
    if (!selfPath) {
        batchLocal.reserve(kRefineIoBatch);
        batchRemote.reserve(kRefineIoBatch);
        batchIndices.reserve(kRefineIoBatch);
    }

    /* Reads one batch of scattered candidates. A short transfer or a failed
     * call marks the batch for the old one-candidate-at-a-time fallback. */
    const auto readScatteredBatch = [&](std::size_t start) {
        batchLocal.clear();
        batchRemote.clear();
        batchIndices.clear();
        std::size_t expected = 0;
        std::size_t probe = start;
        while (probe < to && batchIndices.size() < kRefineIoBatch) {
            std::uint64_t ignoredEnd = 0;
            const std::size_t runLast = refineRunLast(entries, probe, to, &ignoredEnd);
            if (runLast == probe) batchIndices.push_back(probe);
            probe = runLast + 1;
        }
        bool valid = true;
        std::size_t slot = 0;
        for (const std::size_t candidate : batchIndices) {
            const std::size_t width = snapshotEntryWidth(entries[candidate]);
            if (width == 0 || width > kRefineSlotBytes ||
                entries[candidate].address > std::numeric_limits<std::uint64_t>::max() - width) {
                valid = false;
                break;
            }
            if (ctx.remoteAllowed == nullptr ||
                (*ctx.remoteAllowed)[candidate] == 0) {
                valid = false;
                break;
            }
            batchLocal.push_back(iovec{staging.data() + slot * kRefineSlotBytes, width});
            batchRemote.push_back(iovec{
                reinterpret_cast<void*>(static_cast<std::uintptr_t>(entries[candidate].address)),
                width});
            expected += width;
            ++slot;
        }
        if (!valid || batchLocal.empty()) {
            for (const std::size_t candidate : batchIndices) {
                scatteredState[candidate - from] = 2;
            }
            return;
        }
        const ssize_t transferred = process_vm_readv(ctx.pid, batchLocal.data(),
                                                     static_cast<int>(batchLocal.size()),
                                                     batchRemote.data(),
                                                     static_cast<int>(batchRemote.size()), 0);
        if (transferred != static_cast<ssize_t>(expected)) {
            for (const std::size_t candidate : batchIndices) {
                scatteredState[candidate - from] = 2;
            }
            return;
        }
        for (std::size_t slot = 0; slot < batchIndices.size(); ++slot) {
            const std::size_t candidate = batchIndices[slot];
            const std::size_t width = snapshotEntryWidth(entries[candidate]);
            std::memcpy(scatteredValues.data() + (candidate - from) * kRefineSlotBytes,
                        staging.data() + slot * kRefineSlotBytes, width);
            scatteredState[candidate - from] = 1;
        }
    };

    std::size_t index = from;
    /* The pages of the current run that the game unmapped while the refine
     * was running. A page that is gone is skipped: it used to fail the whole
     * 64KB block read and the fallback read EVERY candidate of the run on its
     * own, so one dead page cost thousands of signals. */
    std::vector<std::uintptr_t> deadPages;
    const std::size_t pageSize = faultPageSize();
    while (index < to) {
        if (refineStopped(ctx)) break;
        const std::uint64_t runStart = entries[index].address;
        std::uint64_t runEnd = 0;
        const std::size_t runLast = refineRunLast(entries, index, to, &runEnd);

        const std::size_t span = static_cast<std::size_t>(runEnd - runStart);
        bool blockReady = false;
        deadPages.clear();
        // The external path reads nearby candidates as one block. A lone
        // candidate is scattered and uses the iovec batch below instead.
        if (!selfPath && runLast == index && scatteredState[index - from] == 0) {
            readScatteredBatch(index);
        }
        // Every nearby run is read as one block, including cold file pages.
        if (span > 0 && span <= kRefineBlockBytes) {
            block.assign(span, 0);
            if (selfPath) {
                /* Inside the target: the run is read PAGE BY PAGE.
                 *
                 * One page that the game unmapped while the refine ran used
                 * to fail the WHOLE 64KB read, and the fallback then read
                 * every candidate of the run on its own: 16k signals for one
                 * block, and that is where the "one minute for 14 addresses"
                 * came from. Now the page that is gone is skipped, the pages
                 * around it are read and the walk continues. */
                std::size_t offset = 0;
                bool anyReady = false;
                while (offset < span) {
                    const std::size_t pageOffset = offset & (pageSize - 1);
                    const std::size_t chunk = std::min(pageSize - pageOffset, span - offset);
                    const std::uint64_t chunkAddress = runStart + offset;
                    if (copySelfBlock(chunkAddress, chunk, block.data() + offset)) {
                        anyReady = true;
                    } else {
                        deadPages.push_back(static_cast<std::uintptr_t>(chunkAddress) &
                                           ~static_cast<std::uintptr_t>(pageSize - 1));
                        ++out.failed;
                    }
                    offset += chunk;
                }
                blockReady = anyReady;
            } else if (runLast > index) {
                iovec local {block.data(), span};
                iovec remote {
                    reinterpret_cast<void*>(static_cast<std::uintptr_t>(runStart)), span};
                blockReady = process_vm_readv(ctx.pid, &local, 1, &remote, 1, 0) ==
                             static_cast<ssize_t>(span);
            }
        }

        for (std::size_t cursor = index; cursor <= runLast; ++cursor) {
            if (refineStopped(ctx)) break;
            const SnapshotEntry& entry = entries[cursor];
            const ValueType entryType = static_cast<ValueType>(entry.type);
            const std::size_t width = snapshotEntryWidth(entry);
            std::uint8_t current[8] = {0, 0, 0, 0, 0, 0, 0, 0};
            bool fetched = false;

            /* The address is DEAD: the game unmapped it while the scan was
             * running. It is skipped BEFORE the read: no syscall, no fault,
             * no wait, no error. */
            if (ctx.remoteAllowed != nullptr && (*ctx.remoteAllowed)[cursor] == 0) {
                continue;
            }

            /* The page of this entry was unmapped WHILE the refine was
             * running: the block read could not reach it. The entry is
             * skipped without a read, so the walk never falls back to one
             * read (and one signal) per candidate. */
            if (!deadPages.empty()) {
                const std::uintptr_t entryPage = static_cast<std::uintptr_t>(entry.address) &
                                                ~static_cast<std::uintptr_t>(pageSize - 1);
                bool gone = false;
                for (const std::uintptr_t dead : deadPages) {
                    if (dead == entryPage) { gone = true; break; }
                }
                if (gone) continue;
            }

            if (blockReady) {
                const std::size_t offset = static_cast<std::size_t>(entry.address - runStart);
                if (offset + width <= span) {
                    std::memcpy(current, block.data() + offset, width);
                    fetched = true;
                }
            }
            if (!fetched && !selfPath && runLast == index &&
                scatteredState[cursor - from] == 1) {
                std::memcpy(current,
                            scatteredValues.data() + (cursor - from) * kRefineSlotBytes,
                            width);
                fetched = true;
            }
            if (!fetched) {
                if (ctx.pid == getpid()) {
                    if (!copySelfBlock(entry.address, width, current)) {
                        ++out.failed;
                        continue;
                    }
                } else {
                    iovec local {current, width};
                    iovec remote {
                        reinterpret_cast<void*>(static_cast<std::uintptr_t>(entry.address)), width};
                    if (process_vm_readv(ctx.pid, &local, 1, &remote, 1, 0) !=
                        static_cast<ssize_t>(width)) {
                        ++out.failed;
                        continue;
                    }
                }
            }
            ++out.read;
            bool fileBacked = false;
            if (ctx.fileRanges != nullptr && !ctx.fileRanges->empty()) {
                const auto& ranges = *ctx.fileRanges;
                const auto it = std::upper_bound(
                        ranges.begin(), ranges.end(), entry.address,
                        [](std::uint64_t value, const std::pair<std::uint64_t, std::uint64_t>& range) {
                            return value < range.first;
                        });
                if (it != ranges.begin()) {
                    const auto& range = *std::prev(it);
                    fileBacked = entry.address >= range.first && entry.address < range.second;
                }
            }
            if (fileBacked && ctx.fileBytes != nullptr) {
                ctx.fileBytes->fetch_add(width, std::memory_order_relaxed);
            }

            // Raw byte comparison: changed / unchanged work on the bytes and
            // need NONE of the decoding below. That is the hot path of every
            // refine, so it stays free of conversions.
            const bool rawChanged = std::memcmp(entry.bytes, current, width) != 0;
            bool keep = false;
            bool needsValue = true;
            if (ctx.mode == "changed") {
                keep = rawChanged;
                needsValue = false;
            } else if (ctx.mode == "unchanged") {
                keep = !rawChanged;
                needsValue = false;
            }

            std::uint8_t beforeBytes[8] = {0, 0, 0, 0, 0, 0, 0, 0};
            std::uint8_t afterBytes[8] = {0, 0, 0, 0, 0, 0, 0, 0};
            if (needsValue) {
                // Decoded values: the captured type, width and xor key always win.
                decodeSnapshotBytes(entry.bytes, width, entryType, entry.xorKey, beforeBytes);
                decodeSnapshotBytes(current, width, entryType, entry.xorKey, afterBytes);

                const bool integerType = isIntegerValueType(entryType);
                const double before = toDouble(beforeBytes, width, entryType);
                const double after = toDouble(afterBytes, width, entryType);
                double difference = after - before;
                std::int64_t beforeSigned = 0;
                std::int64_t afterSigned = 0;
                bool exactDifference = false;
                if (integerType) {
                    beforeSigned = readLittleSigned(beforeBytes, width);
                    afterSigned = readLittleSigned(afterBytes, width);
                    std::int64_t signedDifference = 0;
                    if (subtractSigned(afterSigned, beforeSigned, &signedDifference)) {
                        exactDifference = true;
                        difference = static_cast<double>(signedDifference);
                    }
                }

                if (ctx.mode == "increased" || ctx.mode == "bigger") {
                    if (integerType) keep = afterSigned > beforeSigned;
                    else keep = after > before;
                } else if (ctx.mode == "decreased" || ctx.mode == "smaller") {
                    if (integerType) keep = afterSigned < beforeSigned;
                    else keep = after < before;
                } else if (ctx.mode == "delta") {
                    if (integerType && exactDifference && ctx.wanted == std::floor(ctx.wanted) &&
                        ctx.wanted >= -9223372036854775808.0 && ctx.wanted < 9223372036854775808.0) {
                        keep = difference == ctx.wanted;
                    } else {
                        keep = nearlyEqual(difference, ctx.wanted, 1e-6);
                    }
                } else if (ctx.mode == "rangeDelta") {
                    keep = difference >= ctx.minDelta && difference <= ctx.maxDelta;
                } else if (ctx.mode == "exact" || ctx.mode == "notEqual") {
                    /* GG "= value" and GG "!= value": the same comparison, the
                     * second one keeps the candidates that are NOT the value. */
                    bool equals = false;
                    if (integerType && ctx.wantedInteger.ok) {
                        if (ctx.wantedInteger.negative) {
                            std::int64_t signedWanted = 0;
                            if (ctx.wantedInteger.magnitude == (1ull << 63)) {
                                signedWanted = std::numeric_limits<std::int64_t>::min();
                            } else {
                                signedWanted = -static_cast<std::int64_t>(ctx.wantedInteger.magnitude);
                            }
                            equals = afterSigned == signedWanted;
                        } else {
                            equals = readLittle(afterBytes, width) == ctx.wantedInteger.magnitude;
                        }
                    } else {
                        equals = nearlyEqual(after, ctx.wanted, 1e-6);
                    }
                    keep = ctx.mode == "exact" ? equals : !equals;
                } else if (ctx.mode == "valueRange") {
                    /* GG "value inside [min..max]": the LIVE value has to sit
                     * inside the window (not the difference). */
                    keep = after >= ctx.minDelta && after <= ctx.maxDelta;
                } else {
                    keep = rawChanged;
                }
            }

            if (!keep) continue;

            // The working set keeps the CURRENT bytes, but 'original' still
            // holds the bytes of the first scan so REVERT can restore them.
            SnapshotEntry updated = entry;
            std::memcpy(updated.bytes, current, width);
            out.survivors.push_back(updated);

            ScanHit hit;
            hit.address = entry.address;
            hit.width = static_cast<std::uint8_t>(width);
            hit.typeId = entry.type;
            hit.xorKey = entry.xorKey;
            std::memcpy(hit.bytes, current, width);
            out.hits.push_back(hit);
            // The live feed is published in batches: one lock per batch
            // instead of one lock per survivor.
            pending.push_back(hit);
            if (pending.size() >= 256) {
                if (ctx.engine != nullptr) {
                    ctx.engine->publishLiveHits(pending.data(), pending.size());
                }
                pending.clear();
            }
            ctx.totalHits->fetch_add(1, std::memory_order_relaxed);
            if (ctx.totalHits->load(std::memory_order_relaxed) >= ctx.maxResults) {
                ctx.stopped->store(true, std::memory_order_relaxed);
                out.hitLimitReached = true;
                break;
            }
        }
        index = runLast + 1;
    }
    if (!pending.empty() && ctx.engine != nullptr) {
        ctx.engine->publishLiveHits(pending.data(), pending.size());
    }
}

/** One refine worker: owns a slice of the baseline. */
struct RefineWorker {
    RefineContext* context = nullptr;
    const std::vector<SnapshotEntry>* entries = nullptr;
    std::size_t from = 0;
    std::size_t to = 0;
    RefineWorkerResult* output = nullptr;
};

void* refineWorkerMain(void* argument) {
    RefineWorker* worker = static_cast<RefineWorker*>(argument);
    // The game may have replaced the crash handler since the refine started.
    ensureFaultHandler();
    refineRange(*worker->context, *worker->entries, worker->from, worker->to, *worker->output);
    return nullptr;
}

} // namespace

std::vector<ScanHit> MemoryEngine::refineSpec(int pid, const std::string& specText,
                                               AccessResult* result) {
    std::vector<ScanHit> hits;
    const auto startedAt = steadyNow();
    cancelRequested.store(false, std::memory_order_relaxed);

    /* ------------------------------------------------------------------ spec */
    const std::map<std::string, std::string> values = parseSpecMap(specText);
    const std::string mode = specValue(values, "mode", "changed");
    const std::string valueText = specValue(values, "value", "0");
    double wanted = 0.0;
    parseDouble(valueText, &wanted);
    double minDelta = 0.0;
    double maxDelta = 0.0;
    parseDouble(specValue(values, "min", "0"), &minDelta);
    parseDouble(specValue(values, "max", "0"), &maxDelta);
    WantedInteger wantedInteger;
    parseWantedInteger(valueText, &wantedInteger);
    std::size_t limit = 4096;
    parseSize(specValue(values, "limit", "4096"), &limit);
    if (limit == 0) limit = 4096;

    /* The mode has to be one the engine really knows.
     *
     * An unknown mode used to fall through to the "changed" filter, so a
     * typo (or a filter the app does not know yet) silently dropped the
     * addresses that had NOT changed: the list looked like it refined
     * "randomly". Now the request is refused with the real reason and the
     * baseline stays untouched, so the next refine still works. */
    static const char* kRefineModes[] = {
            "changed", "unchanged", "increased", "decreased", "smaller", "bigger",
            "delta", "rangeDelta", "exact", "notEqual", "valueRange"};
    bool knownMode = false;
    for (const char* candidate : kRefineModes) {
        if (mode == candidate) { knownMode = true; break; }
    }
    if (!knownMode) {
        setResult(result, AccessStatus::InvalidLength, "unknown refine mode: " + mode);
        return hits;
    }

    /* ---------------------------------------------------------- the baseline */
    /* The baseline leaves the engine: the refine owns it while it runs. */
    std::vector<SnapshotEntry> ordered;
    std::size_t activeResultLimit = std::numeric_limits<std::size_t>::max();
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        activeResultLimit = this->activeResultLimit;
        ordered = std::move(snapshot);
        snapshot.clear();
    }
    if (ordered.empty()) {
        setResult(result, AccessStatus::NotFound, "no snapshot to refine");
        return hits;
    }

    /* Address order: the block reads need the candidates of one run next to
     * each other, and the dead ones are dropped before the walk starts.
     * The baseline is already sorted (the scan merges by address), so the
     * sort is only paid when something really is out of order: on a 200k
     * baseline the check is free and the sort costs 15 ms. */
    const auto byAddress = [](const SnapshotEntry& left, const SnapshotEntry& right) {
        return left.address < right.address;
    };
    if (!std::is_sorted(ordered.begin(), ordered.end(), byAddress)) {
        std::sort(ordered.begin(), ordered.end(), byAddress);
    }

    /* -------------------------------------------- the CURRENT map of the target */
    /* The phase times are the telemetry of the refine: "maps" is the map read
     * plus the dead address filter, "read" is the walk over the baseline and
     * "merge" is the join of the workers. A slow refine is told apart from a
     * slow phone with these three numbers instead of a guess. */
    const auto mapsStartedAt = steadyNow();
    /* The game unmaps the addresses it frees while the scan runs. Those
     * addresses are DEAD: they are dropped HERE, before a single byte is
     * read. No syscall, no fault, no wait. */
    std::vector<MapRegion> maps;
    AccessResult mapResult;
    /* The FRESH map, never the cached one: the refine is exactly the moment
     * where the map matters, because the game unmaps the addresses it frees
     * while the user is inside the game. A one second old map would still
     * list the dead addresses and the pre-filter would miss them. */
    maps = readMaps(pid, &mapResult);
    const bool mapsUsable = !maps.empty();

    std::vector<std::pair<std::uint64_t, std::uint64_t>> readableRanges;
    std::vector<std::pair<std::uint64_t, std::uint64_t>> fileRanges;
    if (mapsUsable) {
        for (const MapRegion& region : maps) {
            if (!region.readable || region.end <= region.start) continue;
            readableRanges.push_back({region.start, region.end});
            /* The file-backed ranges are the ones that can cost seconds of
             * storage I/O: their cold pages are skipped (5.4.3). */
            if (isFileBacked(region)) fileRanges.push_back({region.start, region.end});
        }
        std::sort(readableRanges.begin(), readableRanges.end());
        std::sort(fileRanges.begin(), fileRanges.end());
    }

    /* One binary search per candidate: the value has to sit completely inside
     * a readable mapping of the target. */
    const auto rangeIsReadable = [&readableRanges](std::uint64_t address,
                                                    std::size_t length) -> bool {
        if (readableRanges.empty()) return true; // no map: nothing is dropped
        if (length == 0 || address > std::numeric_limits<std::uint64_t>::max() - length) {
            return false;
        }
        const std::uint64_t end = address + length;
        const auto it = std::upper_bound(
                readableRanges.begin(), readableRanges.end(), address,
                [](std::uint64_t value, const std::pair<std::uint64_t, std::uint64_t>& range) {
                    return value < range.first;
                });
        if (it == readableRanges.begin()) return false;
        const std::pair<std::uint64_t, std::uint64_t>& range = *std::prev(it);
        return address >= range.first && end <= range.second;
    };

    std::vector<std::uint8_t> remoteAllowed(ordered.size(), 1);
    std::size_t deadAddresses = 0;
    for (std::size_t index = 0; index < ordered.size(); ++index) {
        const std::size_t width = snapshotEntryWidth(ordered[index]);
        if (width == 0 || width > kRefineSlotBytes ||
            !rangeIsReadable(ordered[index].address, width)) {
            remoteAllowed[index] = 0;
            ++deadAddresses;
        }
    }

    const double mapFilterMs = std::chrono::duration<double, std::milli>(
            steadyNow() - mapsStartedAt).count();

    /* ------------------------------------------------------------ the live feed */
    {
        std::lock_guard<std::mutex> lock(liveMutex);
        liveHits.clear();
        liveTotal = 0;
        liveBytes.store(0, std::memory_order_relaxed);
        liveColdBytes.store(0, std::memory_order_relaxed);
        liveFileBytes.store(0, std::memory_order_relaxed);
        liveDone = false;
        liveError.clear();
    }

    std::atomic<bool> stoppedFlag(false);
    std::atomic<std::size_t> totalHits(0);

    RefineContext context;
    context.pid = pid;
    context.mode = mode;
    context.wanted = wanted;
    context.minDelta = minDelta;
    context.maxDelta = maxDelta;
    context.wantedInteger = wantedInteger;
    context.stopped = &stoppedFlag;
    context.totalHits = &totalHits;
    context.engine = this;
    context.coldBytes = &liveColdBytes;
    context.fileBytes = &liveFileBytes;
    context.maxResults = activeResultLimit;
    context.fileRanges = &fileRanges;
    context.remoteAllowed = &remoteAllowed;

    /* The guard catches a page that the game unmaps while the refine runs. */
    FaultGuard faultGuard;

    /* -------------------------------------------------------------- the workers */
    const auto readStartedAt = steadyNow();
    /* The baseline is split over the workers. The slices are contiguous in
     * address order, so a run never crosses a slice border and the merge of
     * the workers is already sorted. */
    const std::size_t workerCount = std::max<std::size_t>(
            1, std::min<std::size_t>(static_cast<std::size_t>(scanThreadCount()), ordered.size()));
    std::vector<RefineWorkerResult> workerResults(workerCount);
    std::vector<RefineWorker> workers(workerCount);
    std::vector<pthread_t> handles;
    for (std::size_t index = 0; index < workerCount; ++index) {
        workers[index].context = &context;
        workers[index].entries = &ordered;
        workers[index].from = ordered.size() * index / workerCount;
        workers[index].to = ordered.size() * (index + 1) / workerCount;
        workers[index].output = &workerResults[index];
        pthread_t handle = 0;
        if (pthread_create(&handle, nullptr, refineWorkerMain, &workers[index]) == 0) {
            handles.push_back(handle);
        } else {
            /* No thread slot: the worker runs on this one. */
            refineWorkerMain(&workers[index]);
        }
    }
    for (const pthread_t handle : handles) pthread_join(handle, nullptr);
    const double readMs = std::chrono::duration<double, std::milli>(
            steadyNow() - readStartedAt).count();
    const auto mergeStartedAt = steadyNow();

    /* ---------------------------------------------------------------- the merge */
    std::vector<SnapshotEntry> newSnapshot;
    std::vector<ScanHit> allHits;
    newSnapshot.reserve(totalHits.load(std::memory_order_relaxed));
    allHits.reserve(totalHits.load(std::memory_order_relaxed));
    for (const RefineWorkerResult& workerResult : workerResults) {
        newSnapshot.insert(newSnapshot.end(), workerResult.survivors.begin(),
                           workerResult.survivors.end());
        allHits.insert(allHits.end(), workerResult.hits.begin(), workerResult.hits.end());
    }

    {
        std::lock_guard<std::mutex> lock(stateMutex);
        snapshot = std::move(newSnapshot);
        results = allHits;
        lastResultCount = allHits.size();
    }
    {
        std::lock_guard<std::mutex> lock(liveMutex);
        liveTotal = allHits.size();
        liveDone = true;
    }

    const double mergeMs = std::chrono::duration<double, std::milli>(
            steadyNow() - mergeStartedAt).count();

    /* The telemetry of the workers: what was really read, what was skipped
     * because the address was dead and what was skipped because the page of
     * the file was cold. */
    std::size_t readEntries = 0;
    std::size_t coldEntries = 0;
    std::size_t failedEntries = 0;
    bool hitLimitReached = false;
    for (const RefineWorkerResult& workerResult : workerResults) {
        readEntries += workerResult.read;
        coldEntries += workerResult.coldSkipped;
        failedEntries += workerResult.failed;
        if (workerResult.hitLimitReached) hitLimitReached = true;
    }

    /* The caller only receives the first 'limit' rows: the engine keeps every
     * survivor (the next refine walks all of them), the wire carries one
     * page. That is what keeps the refine instant. */
    const std::size_t returnedCount = std::min(limit, allHits.size());
    std::vector<ScanHit> returned(allHits.begin(),
                                  allHits.begin() + static_cast<std::ptrdiff_t>(returnedCount));

    const double elapsedMs = std::chrono::duration<double, std::milli>(
            steadyNow() - startedAt).count();
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        lastScanMillisValue = elapsedMs;
        lastScanWorkersValue = workerCount;
        lastScanPathValue = (pid == getpid()) ? "direct" : "process_vm";
        /* The refine does not walk the memory: it reads the baseline. */
        lastScanBytes = ordered.size() * kRefineSlotBytes;
    }

    /* The message is the telemetry of the refine. It says how many candidates
     * were in the baseline, how many survived, how long every phase took and
     * how many addresses were skipped (dead, cold or unreadable). The app and
     * the agent write it to the log, so a slow refine is explained instead of
     * guessed. */
    const bool cancelled = cancelRequested.exchange(false, std::memory_order_relaxed);
    std::ostringstream message;
    message << (cancelled ? "refine cancelled • " : "refined ")
            << allHits.size() << " of " << ordered.size()
            << " in " << std::fixed << std::setprecision(1) << elapsedMs << "ms"
            << " (maps " << mapFilterMs << "ms, read " << readMs
            << "ms, merge " << mergeMs << "ms, read " << readEntries
            << ", dead " << deadAddresses << ", cold " << coldEntries
            << ", failed " << failedEntries << ", workers " << workerCount << ")";
    if (hitLimitReached) message << " • result limit reached";
    {
        std::lock_guard<std::mutex> lock(stateMutex);
        lastMessageValue = message.str();
    }
    setResult(result, AccessStatus::Ok, message.str(), allHits.size());
    return returned;
}

std::string MemoryEngine::editSpec(int pid, const std::string& specText) {
    const std::map<std::string, std::string> values = parseSpecMap(specText);
    const std::string op = specValue(values, "op", specValue(values, "mode", "write"));
    bool typeOk = true;
    const ValueType type = parseValueType(specValue(values, "type", "dword"), &typeOk);
    if (!typeOk) return "ERR|bad data type";
    /* The panel type is only a FALLBACK. Every result is written with the
     * type it was found with, so an AUTO scan (byte, word, dword, qword,
     * float and double mixed) is written correctly. The old code refused the
     * whole command for `auto` (its width is 0), so "edit all" did nothing
     * at all on an AUTO scan. */
    (void)valueTypeWidth(type);

    /* ---------------------------------------------------------------- bulk IO
     * A bulk action used to run one process_vm_writev plus one verification
     * read plus one /proc/<pid>/maps parse PER TARGET. Fifty thousand results
     * meant a hundred and fifty thousand syscalls. Now the map file is parsed
     * once and one syscall carries up to 1024 remote iovecs, so the same job
     * needs 49 calls.
     */
    struct BulkTarget {
        std::uint64_t address = 0;
        std::size_t offset = 0;
        std::size_t width = 0;
    };
    const std::size_t kIoBatch = 1024;
    const auto writeBulk = [this, pid](const std::vector<BulkTarget>& targets,
                                                 const std::vector<std::uint8_t>& payload,
                                                 const std::vector<MapRegion>& maps) -> std::size_t {
        std::size_t written = 0;
        std::vector<iovec> local;
        std::vector<iovec> remote;
        local.reserve(kIoBatch);
        remote.reserve(kIoBatch);
        std::size_t index = 0;
        while (index < targets.size()) {
            local.clear();
            remote.clear();
            std::size_t batchStart = index;
            while (index < targets.size() && local.size() < kIoBatch) {
                const BulkTarget& item = targets[index];
                std::string reason;
                if (!rangeAllowed(maps, item.address, item.width, true, &reason)) {
                    ++index;
                    continue;
                }
                local.push_back(iovec{const_cast<std::uint8_t*>(payload.data() + item.offset), item.width});
                remote.push_back(iovec{reinterpret_cast<void*>(static_cast<std::uintptr_t>(item.address)), item.width});
                ++index;
            }
            if (local.empty()) continue;
            const ssize_t transferred = process_vm_writev(pid, local.data(),
                                                         static_cast<int>(local.size()),
                                                         remote.data(),
                                                         static_cast<int>(remote.size()), 0);
            if (transferred > 0) {
                std::size_t consumed = 0;
                for (std::size_t slot = 0; slot < local.size(); ++slot) {
                    if (consumed + local[slot].iov_len > static_cast<std::size_t>(transferred)) break;
                    consumed += local[slot].iov_len;
                    ++written;
                }
                continue;
            }
            /* The whole batch failed. A batch of 1024 addresses fails as a
             * unit when ONE of them is not writable any more, and the game
             * unmaps memory while it runs. The old code threw the whole
             * batch away, so a single dead address killed 1023 good writes.
             * Now the batch is retried one address at a time. */
            for (std::size_t slot = 0; slot < local.size(); ++slot) {
                const std::size_t target = batchStart + slot;
                if (target >= targets.size()) break;
                const BulkTarget& item = targets[target];
                iovec singleLocal {
                    const_cast<std::uint8_t*>(payload.data() + item.offset), item.width};
                iovec singleRemote {
                    reinterpret_cast<void*>(static_cast<std::uintptr_t>(item.address)), item.width};
                const ssize_t moved = process_vm_writev(pid, &singleLocal, 1, &singleRemote, 1, 0);
                if (moved == static_cast<ssize_t>(item.width)) ++written;
            }
        }
        return written;
    };

    if (op == "write") {
        std::uint64_t address = 0;
        if (!parseU64(specValue(values, "addr"), &address)) return "ERR|bad address";
        std::uint8_t buffer[8] = {0, 0, 0, 0, 0, 0, 0, 0};
        std::size_t patternWidth = 0;
        // A single write uses the type of the row it came from. The panel
        // type is only the fallback, and `auto` falls back to a DWORD.
        ValueType writeType = type;
        if (writeType == ValueType::Auto) writeType = ValueType::Dword;
        if (!buildPattern(specValue(values, "value"), writeType, 0, buffer, &patternWidth)) {
            return "ERR|bad value";
        }
        const std::vector<std::uint8_t> bytes(buffer, buffer + patternWidth);
        const AccessResult outcome = writeMemory(pid, address, bytes);
        if (outcome.status != AccessStatus::Ok) return "ERR|" + outcome.message;
        return "OK|1";
    }

    if (op == "editAll") {
        const std::string valueText = specValue(values, "value");
        std::vector<ScanHit> targets;
        {
            std::lock_guard<std::mutex> lock(stateMutex);
            targets = results;
        }
        if (targets.empty()) return "OK|0";
        AccessResult mapsResult;
        const std::vector<MapRegion> maps = readMaps(pid, &mapsResult);
        if (maps.empty()) return "ERR|" + mapsResult.message;
        /* Every result is written with the type it was FOUND with. The panel
         * type is only a fallback for rows without a type of their own. */
        std::vector<BulkTarget> bulk;
        std::vector<std::uint8_t> payload;
        bulk.reserve(targets.size());
        payload.reserve(targets.size() * 8);
        std::size_t skipped = 0;
        for (const ScanHit& hit : targets) {
            std::uint8_t buffer[8] = {0, 0, 0, 0, 0, 0, 0, 0};
            std::size_t patternWidth = 0;
            if (!buildResultPattern(valueText, hit, buffer, &patternWidth)) {
                ++skipped;
                continue;
            }
            BulkTarget item;
            item.address = hit.address;
            item.offset = payload.size();
            item.width = patternWidth;
            payload.insert(payload.end(), buffer, buffer + patternWidth);
            bulk.push_back(item);
        }
        if (bulk.empty()) return "ERR|no result carries a numeric value";
        const std::size_t edited = writeBulk(bulk, payload, maps);
        std::string reply = "OK|" + std::to_string(edited);
        if (skipped > 0) reply += "|" + std::to_string(skipped);
        return reply;
    }

    if (op == "fill") {
        const std::string incrementText = specValue(values, "increment");
        const std::string valueText = specValue(values, "value");
        double increment = 0.0;
        const bool hasIncrement = !incrementText.empty() && parseDouble(incrementText, &increment);

        /* The targets keep the type they were found with: an AUTO scan mixes
         * byte, word, dword, qword, float and double results, and the old
         * code read and wrote all of them with the panel type. */
        std::vector<ScanHit> targets;
        const std::string addrsText = specValue(values, "addrs");
        if (!addrsText.empty()) {
            std::istringstream stream(addrsText);
            std::string token;
            while (std::getline(stream, token, ',')) {
                std::uint64_t address = 0;
                if (!parseU64(trimText(token), &address)) continue;
                ScanHit hit;
                hit.address = address;
                hit.typeId = static_cast<std::uint8_t>(type);
                // An explicit address list has no type of its own: the panel
                // type is used for it. `auto` has no width, so a DWORD is
                // the fallback for it.
                const std::size_t fallback = valueTypeWidth(type) != 0
                        ? valueTypeWidth(type)
                        : valueTypeWidth(ValueType::Dword);
                hit.width = static_cast<std::uint8_t>(fallback);
                targets.push_back(hit);
            }
        }
        // An empty address list means every stored result.
        if (targets.empty()) {
            std::lock_guard<std::mutex> lock(stateMutex);
            targets = results;
        }
        if (targets.empty()) return "OK|0";
        AccessResult mapsResult;
        const std::vector<MapRegion> maps = readMaps(pid, &mapsResult);
        if (maps.empty()) return "ERR|" + mapsResult.message;

        std::vector<BulkTarget> bulk;
        std::vector<std::uint8_t> payload;
        bulk.reserve(targets.size());
        payload.reserve(targets.size() * 8);
        std::size_t skipped = 0;
        for (const ScanHit& hit : targets) {
            const ValueType hitType = static_cast<ValueType>(hit.typeId);
            const std::size_t natural = valueTypeWidth(hitType);
            if (natural == 0) { ++skipped; continue; }
            std::size_t hitWidth = (hit.width != 0 && hit.width <= natural) ? hit.width : natural;
            std::uint8_t stored[8] = {0, 0, 0, 0, 0, 0, 0, 0};
            if (hasIncrement) {
                // Read the current value with the type of THIS result.
                std::vector<std::uint8_t> current;
                const AccessResult read = readMemory(pid, hit.address, hitWidth, &current);
                if (read.status != AccessStatus::Ok || current.size() < hitWidth) {
                    ++skipped;
                    continue;
                }
                const double currentValue = toDouble(current.data(), hitWidth, hitType);
                const double nextValue = currentValue + increment;
                if (hitType == ValueType::Float) {
                    const float value = static_cast<float>(nextValue);
                    std::memcpy(stored, &value, sizeof(value));
                } else if (hitType == ValueType::Double) {
                    std::memcpy(stored, &nextValue, sizeof(nextValue));
                } else {
                    const std::int64_t value = static_cast<std::int64_t>(nextValue);
                    for (std::size_t byte = 0; byte < hitWidth; ++byte) {
                        stored[byte] = static_cast<std::uint8_t>(
                                (static_cast<std::uint64_t>(value) >> (8 * byte)) & 0xffu);
                    }
                }
            } else {
                std::size_t built = 0;
                if (!buildResultPattern(valueText, hit, stored, &built)) { ++skipped; continue; }
                hitWidth = built;
            }
            BulkTarget item;
            item.address = hit.address;
            item.offset = payload.size();
            item.width = hitWidth;
            payload.insert(payload.end(), stored, stored + hitWidth);
            bulk.push_back(item);
        }
        if (bulk.empty()) return "ERR|no result carries a numeric value";
        const std::size_t changed = writeBulk(bulk, payload, maps);
        std::string reply = "OK|" + std::to_string(changed);
        if (skipped > 0) reply += "|" + std::to_string(skipped);
        return reply;
    }

    if (op == "revert") {
        std::vector<ScanHit> currentResults;
        std::vector<SnapshotEntry> currentSnapshot;
        {
            std::lock_guard<std::mutex> lock(stateMutex);
            currentResults = results;
            currentSnapshot = snapshot;
        }
        if (currentResults.empty() || currentSnapshot.empty()) return "ERR|no snapshot to revert";
        // The result list and the working set are index aligned, so the bytes
        // captured by the FIRST scan can be restored for the current results.
        const std::size_t count = std::min(currentResults.size(), currentSnapshot.size());
        std::vector<BulkTarget> bulk;
        std::vector<std::uint8_t> payload;
        bulk.reserve(count);
        for (std::size_t index = 0; index < count; ++index) {
            const SnapshotEntry& entry = currentSnapshot[index];
            if (entry.address != currentResults[index].address) continue;
            const std::size_t entryWidth = snapshotEntryWidth(entry);
            if (entryWidth == 0 || entryWidth > 8) continue;
            BulkTarget item;
            item.address = entry.address;
            item.offset = payload.size();
            item.width = entryWidth;
            payload.insert(payload.end(), entry.original, entry.original + entryWidth);
            bulk.push_back(item);
        }
        if (bulk.empty()) return "OK|0";
        AccessResult mapsResult;
        const std::vector<MapRegion> maps = readMaps(pid, &mapsResult);
        if (maps.empty()) return "ERR|" + mapsResult.message;
        const std::size_t restored = writeBulk(bulk, payload, maps);
        return "OK|" + std::to_string(restored);
    }

    return "ERR|unknown edit operation";
}

std::string MemoryEngine::blockSpec(int pid, const std::string& specText) {
    const std::map<std::string, std::string> values = parseSpecMap(specText);
    const std::string op = specValue(values, "op", specValue(values, "mode", "mem"));

    std::uint64_t from = 0;
    std::uint64_t to = 0;
    parseU64(specValue(values, "from"), &from);
    parseU64(specValue(values, "to"), &to);

    if (op == "fillMem") {
        if (from == 0 || to <= from) return "ERR|bad range";
        std::uint64_t byteValue = 0;
        parseU64(specValue(values, "byte", "0"), &byteValue);
        const std::size_t length = static_cast<std::size_t>(to - from);
        if (length > kMaxTransferBytes) return "ERR|range too large";
        std::vector<std::uint8_t> payload(length, static_cast<std::uint8_t>(byteValue & 0xffu));
        const AccessResult outcome = writeMemory(pid, from, payload);
        if (outcome.status != AccessStatus::Ok) return "ERR|" + outcome.message;
        return "OK|" + std::to_string(length);
    }

    if (op == "copyMem") {
        if (from == 0 || to == 0) return "ERR|bad range";
        std::uint64_t length = 4096u;
        parseU64(specValue(values, "length", "4096"), &length);
        if (length == 0 || length > kMaxTransferBytes) return "ERR|bad copy length";
        if (from > std::numeric_limits<std::uint64_t>::max() - length
                || to > std::numeric_limits<std::uint64_t>::max() - length) {
            return "ERR|bad copy range";
        }
        std::vector<std::uint8_t> payload;
        const AccessResult outcome = readMemory(pid, from,
                static_cast<std::size_t>(length), &payload);
        if (outcome.status != AccessStatus::Ok) return "ERR|" + outcome.message;
        if (payload.size() != length) return "ERR|short read";
        const AccessResult writeOutcome = writeMemory(pid, to, payload);
        if (writeOutcome.status != AccessStatus::Ok) return "ERR|" + writeOutcome.message;
        return "OK|" + std::to_string(payload.size());
    }

    if (op == "dump") {
        const std::string path = specValue(values, "path");
        if (path.empty()) return "ERR|no dump path";
        if (from == 0 || to <= from) return "ERR|bad range";
        std::ofstream output(path, std::ios::binary | std::ios::trunc);
        if (!output) return "ERR|cannot open " + path;
        const std::size_t total = static_cast<std::size_t>(to - from);
        const std::size_t step = 64u * 1024u;
        std::vector<std::uint8_t> payload(step);
        std::size_t written = 0;
        while (written < total) {
            const std::size_t chunk = std::min(step, total - written);
            std::vector<std::uint8_t> block;
            const AccessResult outcome = readMemory(pid, from + written, chunk, &block);
            if (outcome.status != AccessStatus::Ok || block.empty()) break;
            output.write(reinterpret_cast<const char*>(block.data()),
                         static_cast<std::streamsize>(block.size()));
            written += block.size();
            if (!output) return "ERR|write failed";
        }
        output.close();
        if (written == 0 || written < total) {
            std::remove(path.c_str());
            return "ERR|dump incomplete";
        }
        return "OK|" + std::to_string(written);
    }

    if (op == "mem") {
        std::uint64_t address = from;
        std::size_t length = 256;
        parseSize(specValue(values, "length", "256"), &length);
        if (address == 0 || length == 0 || length > kMaxTransferBytes) return "ERR|bad block";
        std::vector<std::uint8_t> payload;
        const AccessResult outcome = readMemory(pid, address, length, &payload);
        if (outcome.status != AccessStatus::Ok) return "ERR|" + outcome.message;
        std::ostringstream stream;
        stream << std::hex << std::uppercase << std::setfill('0');
        for (const std::uint8_t byte : payload) {
            stream << std::setw(2) << static_cast<int>(byte);
        }
        return "OK|" + stream.str();
    }

    if (op == "neighbors") {
        // The typed slots around a base address: the neighbour capture.
        // The window is read ONCE and every slot is decoded from that buffer,
        // so the cost is one read plus a cheap loop over the bytes.
        if (from == 0) return "ERR|no base address";
        std::size_t span = 256;
        parseSize(specValue(values, "span", "256"), &span);
        if (span == 0 || span > kMaxNeighborSpan) return "ERR|bad span";
        bool typeOk = false;
        const ValueType type = parseValueType(specValue(values, "type", "dword"), &typeOk);
        if (!typeOk) return "ERR|bad type";
        const std::size_t width = valueTypeWidth(type);
        if (width == 0 || width > 8) return "ERR|bad type";
        std::size_t align = width;
        parseSize(specValue(values, "align", std::to_string(width)), &align);
        if (align == 0) align = 1;
        if (align > 8) align = 8;
        const bool isFloat = (type == ValueType::Float || type == ValueType::Double);
        // The filters: a wanted value, a range and the non zero switch.
        // The comparison uses the SIGNED value, the same number the panel
        // shows, so "value = -1" matches what the user sees.
        const bool nonZero = specValue(values, "nonZero", "0") == "1";
        const auto parseFilter = [](const std::string& text, std::int64_t* output) -> bool {
            const std::string value = trimText(text);
            if (value.empty()) return false;
            errno = 0;
            char* end = nullptr;
            const long long parsed = std::strtoll(value.c_str(), &end, 0);
            if (end != value.c_str() && errno == 0) {
                while (*end != '\0' && std::isspace(static_cast<unsigned char>(*end))) ++end;
                if (*end == '\0') {
                    if (output != nullptr) *output = static_cast<std::int64_t>(parsed);
                    return true;
                }
            }
            std::uint64_t unsignedValue = 0;
            if (parseU64(value, &unsignedValue)) {
                if (output != nullptr) *output = static_cast<std::int64_t>(unsignedValue);
                return true;
            }
            return false;
        };
        bool hasWanted = false;
        std::int64_t wantedValue = 0;
        double wantedNumber = 0.0;
        const std::string wantedText = specValue(values, "value", "");
        if (!wantedText.empty()) {
            if (isFloat) {
                if (!parseDouble(wantedText, &wantedNumber)) return "ERR|bad value";
            } else if (!parseFilter(wantedText, &wantedValue)) {
                return "ERR|bad value";
            }
            hasWanted = true;
        }
        bool hasMin = false;
        bool hasMax = false;
        std::int64_t minValue = 0;
        std::int64_t maxValue = 0;
        double minNumber = 0.0;
        double maxNumber = 0.0;
        const std::string minText = specValue(values, "min", "");
        const std::string maxText = specValue(values, "max", "");
        if (!minText.empty()) {
            if (isFloat) {
                if (!parseDouble(minText, &minNumber)) return "ERR|bad min";
            } else if (!parseFilter(minText, &minValue)) {
                return "ERR|bad min";
            }
            hasMin = true;
        }
        if (!maxText.empty()) {
            if (isFloat) {
                if (!parseDouble(maxText, &maxNumber)) return "ERR|bad max";
            } else if (!parseFilter(maxText, &maxValue)) {
                return "ERR|bad max";
            }
            hasMax = true;
        }
        std::vector<std::uint8_t> payload;
        const AccessResult outcome = readMemory(pid, from, span, &payload);
        if (outcome.status != AccessStatus::Ok) return "ERR|" + outcome.message;
        std::string out;
        out.reserve(payload.size() * 2u);
        std::size_t count = 0;
        char address[24];
        for (std::size_t offset = 0; offset + width <= payload.size(); offset += align) {
            const std::uint8_t* slot = payload.data() + offset;
            const std::int64_t signedValue = readLittleSigned(slot, width);
            const double number = isFloat ? toDouble(slot, width, type)
                                          : static_cast<double>(signedValue);
            if (isFloat) {
                if (nonZero && number == 0.0) continue;
                if (hasWanted && number != wantedNumber) continue;
                if (hasMin && number < minNumber) continue;
                if (hasMax && number > maxNumber) continue;
            } else {
                if (nonZero && signedValue == 0) continue;
                if (hasWanted && signedValue != wantedValue) continue;
                if (hasMin && signedValue < minValue) continue;
                if (hasMax && signedValue > maxValue) continue;
            }
            if (count >= kMaxNeighborRows) break;
            std::snprintf(address, sizeof(address), "0x%llx",
                          static_cast<unsigned long long>(from + offset));
            out.append(address);
            out.push_back('\t');
            out.append(formatValue(slot, width, type, 0));
            out.push_back('\t');
            out.append(valueTypeName(type));
            out.push_back('\n');
            ++count;
        }
        return "OK|" + std::to_string(count) + "|" + out;
    }

    return "ERR|unknown block operation";
}

std::string MemoryEngine::timeSpec(const std::string& specText) {
    const std::map<std::string, std::string> values = parseSpecMap(specText);
    const std::string op = specValue(values, "op", specValue(values, "mode", "speedGet"));

#if defined(YINETSU_HAS_TIME_HOOKS)
    // The hooks are installed on the first time control request. A game can
    // still be loading its libraries at that moment, so a failed install is
    // retried instead of being cached as "unavailable" forever.
    static bool hooksInstalled = false;
    if (!hooksInstalled) {
        hooksInstalled = yinetsu::installTimeHooks();
        if (!hooksInstalled) return "ERR|time hooks unavailable";
    } else {
        // A library that was loaded later can carry the clock of the game.
        // This never resets the virtual clock, so the speed and the jump the
        // user set stay where they are.
        yinetsu::patchNewModules();
    }
    if (op == "speed") {
        double speed = 1.0;
        if (!parseDouble(specValue(values, "value", "1"), &speed)) return "ERR|bad speed";
        if (speed <= 0.0 || speed > 100.0) return "ERR|speed out of range";
        yinetsu::setTimeScale(speed);
        std::ostringstream stream;
        stream << "OK|" << formatNumber(yinetsu::timeScale());
        return stream.str();
    }
    if (op == "speedGet") {
        std::ostringstream stream;
        stream << "OK|" << formatNumber(yinetsu::timeScale());
        return stream.str();
    }
    if (op == "timeJump") {
        double seconds = 0.0;
        if (!parseDouble(specValue(values, "seconds", "0"), &seconds)) return "ERR|bad seconds";
        if (seconds <= 0.0) return "ERR|time jump must be forward";
        yinetsu::jumpTime(seconds);
        return "OK|" + formatNumber(seconds);
    }
    if (op == "clockFreeze") {
        const std::string flag = specValue(values, "on", "false");
        const bool freeze = flag == "1" || flag == "true" || flag == "TRUE";
        yinetsu::freezeClock(freeze);
        return yinetsu::clockFrozen() ? "OK|1" : "OK|0";
    }
    if (op == "clockGet") {
        return yinetsu::clockFrozen() ? "OK|1" : "OK|0";
    }
    if (op == "audioSync") {
        // The sound follows the speed hack: the mixer reads the same libc
        // clocks as the game logic. "on=false" puts a DEDICATED audio library
        // back on the real clock while the game logic keeps running fast.
        const std::string flag = specValue(values, "on", "");
        if (!flag.empty()) {
            const bool on = flag == "1" || flag == "true" || flag == "TRUE";
            yinetsu::setAudioSync(on);
        }
        std::ostringstream stream;
        stream << "OK|" << (yinetsu::audioSync() ? 1 : 0) << "|"
               << yinetsu::audioClockModules() << "|"
               << (yinetsu::artClockHooked() ? 1 : 0);
        return stream.str();
    }
    if (op == "install") {
        return yinetsu::installTimeHooks() ? "OK|1" : "ERR|hooks unavailable";
    }
    return "ERR|unknown time operation";
#else
    (void)op;
    return "ERR|time hooks unavailable";
#endif
}

} // namespace yinetsu
