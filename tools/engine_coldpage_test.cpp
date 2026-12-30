// Host side proof of the 5.4.3 cold page fix.
//
// The engine walks the memory of the target IN PLACE (the "direct" path). For
// a FILE-BACKED mapping every cold page that is read raises a major page
// fault and is pulled from the flash, one page at a time and without
// readahead: that is what turned the scan of a 500 MB game into a 65 second
// walk.
//
// The test maps a 64 MB file, leaves it completely untouched (the pages stay
// cold: they are not even in the page cache) and scans the own process for a
// value that lives in it. The scan has to skip the cold pages:
//   - the number of MAJOR faults must not grow (the old code faulted every
//     cold page in),
//   - the engine has to report the cold bytes it skipped,
//   - the cold value must NOT be found (the page was never read).
//
// The second case touches ONE page of the mapping: that page becomes
// resident, so the value inside it has to be found, and the rest of the
// mapping still has to be skipped.
//
// The third case is the DEEP path (cold=1): the file-backed mappings are
// walked completely, the cold pages are read too. The value inside the cold
// page has to be found and the major faults have to grow: that is the price
// of the deep path.
#include "native_engine.h"

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include <fcntl.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <unistd.h>

namespace {

constexpr std::size_t kFileBytes = 64ull * 1024ull * 1024ull;
/** The marker lives in the middle of the file, far away from the first page. */
constexpr std::size_t kMarkerOffset = 32ull * 1024ull * 1024ull;
constexpr std::uint32_t kMarkerValue = 0xC01DF00Du;

/** One cold file mapping: the data is there, the pages are not. */
struct ColdFile {
    std::string path;
    int fd = -1;
    void* map = MAP_FAILED;
    std::size_t bytes = 0;
    bool ready = false;
};

bool containsAddress(const std::vector<yinetsu::ScanHit>& hits, std::uint64_t address) {
    for (const yinetsu::ScanHit& hit : hits) {
        if (hit.address == address) return true;
    }
    return false;
}

/** Major page faults of this process so far. */
long majorFaults() {
    struct rusage usage;
    std::memset(&usage, 0, sizeof(usage));
    if (getrusage(RUSAGE_SELF, &usage) != 0) return -1;
    return usage.ru_majflt;
}

/**
 * Number of pages of a window that are really there (mincore).
 *
 * For a file-backed mapping the kernel answers with the pages that are in
 * the page cache: a page that is not there is a page that has to be read from
 * the storage, which is exactly the major fault the 5.4.3 fix avoids.
 */
std::size_t residentPages(const void* address, std::size_t length) {
    const std::size_t page = static_cast<std::size_t>(::sysconf(_SC_PAGESIZE));
    if (page == 0) return 0;
    const std::uintptr_t base = reinterpret_cast<std::uintptr_t>(address) &
            ~static_cast<std::uintptr_t>(page - 1);
    const std::size_t pages = (length + page - 1) / page;
    std::vector<unsigned char> vector(pages, 0);
    if (::mincore(reinterpret_cast<void*>(base), pages * page, vector.data()) != 0) {
        return 0;
    }
    std::size_t resident = 0;
    for (const unsigned char entry : vector) {
        if ((entry & 0x1u) != 0) ++resident;
    }
    return resident;
}

/**
 * Creates a file with REAL data, writes the marker into it, evicts the pages
 * from the page cache and maps it read only. The mapping is never touched, so
 * its pages stay cold.
 */
bool createColdMapping(const char* name, std::size_t bytes, std::uint32_t value,
                       std::size_t valueOffset, ColdFile* out) {
    if (out == nullptr) return false;
    std::string path = std::string("/tmp/") + name + "_XXXXXX";
    std::vector<char> buffer(path.begin(), path.end());
    buffer.push_back('\0');
    const int fd = mkstemp(buffer.data());
    if (fd < 0) {
        std::printf("%-11s: mkstemp failed (%s)\n", name, std::strerror(errno));
        return false;
    }
    out->path.assign(buffer.data());
    out->fd = fd;
    out->bytes = bytes;

    /* The file holds REAL data: a sparse hole is mapped with the shared zero
     * page, so reading it would never raise a major fault and the test would
     * not prove anything. */
    std::vector<std::uint8_t> chunk(1u << 20, 0);
    for (std::size_t offset = 0; offset < bytes; offset += chunk.size()) {
        if (pwrite(fd, chunk.data(), chunk.size(), static_cast<off_t>(offset)) !=
            static_cast<ssize_t>(chunk.size())) {
            std::printf("%-11s: pwrite failed (%s)\n", name, std::strerror(errno));
            return false;
        }
    }
    if (pwrite(fd, &value, sizeof(value), static_cast<off_t>(valueOffset)) !=
        static_cast<ssize_t>(sizeof(value))) {
        std::printf("%-11s: marker write failed (%s)\n", name, std::strerror(errno));
        return false;
    }
    // The pages have to LEAVE the page cache: a page that is in the cache is
    // a minor fault, a page that is not is the major fault (the storage read)
    // that the 5.4.3 fix avoids.
    if (fsync(fd) != 0) {
        std::printf("%-11s: fsync failed (%s)\n", name, std::strerror(errno));
    }
    if (posix_fadvise(fd, 0, static_cast<off_t>(bytes), POSIX_FADV_DONTNEED) != 0) {
        std::printf("%-11s: fadvise failed (%s)\n", name, std::strerror(errno));
    }
    out->map = mmap(nullptr, bytes, PROT_READ, MAP_PRIVATE, fd, 0);
    if (out->map == MAP_FAILED) {
        std::printf("%-11s: mmap failed (%s)\n", name, std::strerror(errno));
        return false;
    }
    out->ready = true;
    return true;
}

void releaseColdMapping(ColdFile* file) {
    if (file == nullptr) return;
    if (file->map != MAP_FAILED) munmap(file->map, file->bytes);
    if (file->fd >= 0) close(file->fd);
    if (!file->path.empty()) unlink(file->path.c_str());
    file->map = MAP_FAILED;
    file->fd = -1;
    file->ready = false;
}

/** Builds the spec of an exact dword search over a window. */
std::string exactSpec(std::uint32_t value, std::uint64_t from, std::uint64_t to,
                      const char* extra) {
    char spec[384];
    std::snprintf(spec, sizeof(spec),
                  "mode=exact;type=dword;value=%u;regions=all;"
                  "from=0x%llx;to=0x%llx;limit=64;maxResults=1000%s",
                  static_cast<unsigned int>(value),
                  static_cast<unsigned long long>(from),
                  static_cast<unsigned long long>(to),
                  extra != nullptr ? extra : "");
    return std::string(spec);
}

} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    yinetsu::AccessResult result;
    const int pid = static_cast<int>(getpid());
    int failures = 0;

    std::printf("== yinetsu cold page test (pid %d) ==\n", pid);

    /* ---- the cold file of the fast path ---- */
    ColdFile cold;
    if (!createColdMapping("yinetsu_coldpage", kFileBytes, kMarkerValue,
                           kMarkerOffset, &cold)) {
        std::printf("== CHECKS FAILED ==\n");
        return 1;
    }
    const std::size_t pages = kFileBytes / static_cast<std::size_t>(::sysconf(_SC_PAGESIZE));
    const std::size_t residentBefore = residentPages(cold.map, cold.bytes);
    std::printf("cold file : bytes=%zu pages=%zu resident=%zu\n",
                cold.bytes, pages, residentBefore);
    if (residentBefore != 0) {
        std::printf("cold file : FAIL the mapping is NOT cold, the test cannot prove anything\n");
        ++failures;
    }

    const std::uint64_t from = static_cast<std::uint64_t>(
            reinterpret_cast<std::uintptr_t>(cold.map));
    const std::uint64_t markerAddress = from + kMarkerOffset;
    const std::string spec = exactSpec(kMarkerValue, from, from + cold.bytes, nullptr);

    /* The first run of the scanner pulls its own code pages into the memory:
     * that is a one time cost of the binary and NOT the cold pages of the
     * mapping, so the warm up runs before the measurement. */
    {
        static std::uint64_t warmup[1024] = {0};
        const std::uint64_t warmFrom = static_cast<std::uint64_t>(
                reinterpret_cast<std::uintptr_t>(warmup));
        engine.scanSpec(pid, exactSpec(0x0BADF00Du, warmFrom,
                                        warmFrom + sizeof(warmup), nullptr).c_str(),
                        8, &result);
    }

    /* ---- case 1: the cold pages are skipped, no major fault is raised ---- */
    const long faultsBefore = majorFaults();
    std::vector<yinetsu::ScanHit> coldHits = engine.scanSpec(pid, spec.c_str(), 64, &result);
    const long faultsAfter = majorFaults();
    const std::size_t coldSkipped = engine.coldBytesSkipped();
    const std::size_t fileWalked = engine.fileBytesWalked();
    const bool coldFound = containsAddress(coldHits, markerAddress);
    std::printf("cold scan : status=%d hits=%zu majflt=%ld->%ld cold=%zu file=%zu marker=%s\n",
                static_cast<int>(result.status), coldHits.size(), faultsBefore, faultsAfter,
                coldSkipped, fileWalked, coldFound ? "FOUND" : "SKIPPED");
    if (faultsAfter < 0 || faultsBefore < 0) {
        std::printf("cold scan : FAIL getrusage failed\n");
        ++failures;
    } else if (faultsAfter != faultsBefore) {
        // The old code walked every cold page: that is where the 65 seconds
        // and the storage I/O came from.
        std::printf("cold scan : FAIL the scan raised %ld major faults\n",
                    faultsAfter - faultsBefore);
        ++failures;
    }
    if (coldSkipped == 0) {
        std::printf("cold scan : FAIL the engine reported no cold bytes\n");
        ++failures;
    }
    if (fileWalked != 0) {
        std::printf("cold scan : FAIL the engine walked %zu file bytes\n", fileWalked);
        ++failures;
    }
    if (coldFound) {
        std::printf("cold scan : FAIL the cold page was read\n");
        ++failures;
    }

    /* ---- case 2: one resident page, the value inside it is found ---- */
    const volatile unsigned char touched =
            *reinterpret_cast<const unsigned char*>(markerAddress);
    (void)touched;
    const long faultsBeforeWarm = majorFaults();
    std::vector<yinetsu::ScanHit> warmHits = engine.scanSpec(pid, spec.c_str(), 64, &result);
    const long faultsAfterWarm = majorFaults();
    const std::size_t warmCold = engine.coldBytesSkipped();
    const std::size_t warmFile = engine.fileBytesWalked();
    const bool warmFound = containsAddress(warmHits, markerAddress);
    std::printf("warm scan : status=%d hits=%zu majflt=%ld->%ld cold=%zu file=%zu marker=%s\n",
                static_cast<int>(result.status), warmHits.size(), faultsBeforeWarm,
                faultsAfterWarm, warmCold, warmFile, warmFound ? "FOUND" : "MISSING");
    if (!warmFound) {
        std::printf("warm scan : FAIL the resident page was not scanned\n");
        ++failures;
    }
    if (warmFile == 0) {
        std::printf("warm scan : FAIL the engine walked no file bytes\n");
        ++failures;
    }
    if (warmCold == 0) {
        std::printf("warm scan : FAIL the engine skipped no cold bytes\n");
        ++failures;
    }
    if (faultsAfterWarm < 0 || faultsBeforeWarm < 0 || faultsAfterWarm != faultsBeforeWarm) {
        std::printf("warm scan : FAIL the scan raised %ld major faults\n",
                    faultsAfterWarm - faultsBeforeWarm);
        ++failures;
    }
    releaseColdMapping(&cold);

    /* ---- case 3: the DEEP path (cold=1) reads the cold pages ---- */
    ColdFile deep;
    if (!createColdMapping("yinetsu_deeppage", kFileBytes, kMarkerValue,
                           kMarkerOffset, &deep)) {
        ++failures;
    } else {
        const std::uint64_t deepFrom = static_cast<std::uint64_t>(
                reinterpret_cast<std::uintptr_t>(deep.map));
        const std::uint64_t deepMarker = deepFrom + kMarkerOffset;
        const std::string deepSpec = exactSpec(kMarkerValue, deepFrom,
                                                deepFrom + deep.bytes, ";cold=1");
        const long faultsBeforeDeep = majorFaults();
        std::vector<yinetsu::ScanHit> deepHits = engine.scanSpec(pid, deepSpec.c_str(),
                                                                 64, &result);
        const long faultsAfterDeep = majorFaults();
        const std::size_t deepCold = engine.coldBytesSkipped();
        const std::size_t deepFile = engine.fileBytesWalked();
        const bool deepFound = containsAddress(deepHits, deepMarker);
        std::printf("deep scan : status=%d hits=%zu majflt=%ld->%ld cold=%zu file=%zu marker=%s\n",
                    static_cast<int>(result.status), deepHits.size(), faultsBeforeDeep,
                    faultsAfterDeep, deepCold, deepFile, deepFound ? "FOUND" : "MISSING");
        if (!deepFound) {
            std::printf("deep scan : FAIL the cold page was not read\n");
            ++failures;
        }
        if (deepCold != 0) {
            std::printf("deep scan : FAIL the engine skipped %zu cold bytes\n", deepCold);
            ++failures;
        }
        if (deepFile == 0) {
            std::printf("deep scan : FAIL the engine walked no file bytes\n");
            ++failures;
        }
        if (faultsAfterDeep <= faultsBeforeDeep) {
            // The deep path reads the cold pages: every one of them is a major
            // page fault. That is the price the user asks for.
            std::printf("deep scan : FAIL the deep path raised no major fault\n");
            ++failures;
        }
        releaseColdMapping(&deep);
    }

    std::printf("== %s ==\n", failures == 0 ? "ALL CHECKS PASSED" : "CHECKS FAILED");
    return failures == 0 ? 0 : 1;
}
