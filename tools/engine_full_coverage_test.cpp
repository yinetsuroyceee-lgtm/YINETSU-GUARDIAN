// Full-coverage regressions: cold file pages and an unlimited >1M baseline.
#include "native_engine.h"

#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>
#include <vector>

namespace {
int failures = 0;

void check(bool condition, const char* message) {
    if (!condition) {
        std::printf("FAIL: %s\n", message);
        ++failures;
    }
}

bool contains(const std::vector<yinetsu::ScanHit>& hits, std::uint64_t address) {
    for (const yinetsu::ScanHit& hit : hits) {
        if (hit.address == address) return true;
    }
    return false;
}
} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    const int pid = static_cast<int>(getpid());
    const std::size_t page = static_cast<std::size_t>(sysconf(_SC_PAGESIZE));

    // A value in a file-backed page must be found even when the caller sends
    // the legacy cold=0 flag. MADV_PAGEOUT makes the page cold where supported.
    char path[] = "/tmp/yinetsu-full-coverage.XXXXXX";
    const int fd = mkstemp(path);
    check(fd >= 0, "create file-backed fixture");
    if (fd >= 0) {
        const std::uint32_t marker = 0x51A7C0DEu;
        check(ftruncate(fd, static_cast<off_t>(page * 2)) == 0, "size file fixture");
        check(pwrite(fd, &marker, sizeof(marker), static_cast<off_t>(page + 17)) ==
              static_cast<ssize_t>(sizeof(marker)), "write cold-page marker");
        fsync(fd);
        posix_fadvise(fd, 0, static_cast<off_t>(page * 2), POSIX_FADV_DONTNEED);
        auto* mapped = static_cast<std::uint8_t*>(
                mmap(nullptr, page * 2, PROT_READ, MAP_PRIVATE, fd, 0));
        check(mapped != MAP_FAILED, "map file fixture");
        if (mapped != MAP_FAILED) {
#ifdef MADV_PAGEOUT
            madvise(mapped, page * 2, MADV_PAGEOUT);
#else
            madvise(mapped, page * 2, MADV_DONTNEED);
#endif
            unsigned char residency[2] = {1, 1};
            const bool cold = mincore(mapped, page * 2, residency) == 0 &&
                              (residency[1] & 1u) == 0;
            const std::uint64_t from = reinterpret_cast<std::uint64_t>(mapped);
            char spec[512];
            std::snprintf(spec, sizeof(spec),
                          "mode=exact;type=dword;value=%u;regions=all;cold=0;"
                          "from=0x%llx;to=0x%llx;maxResults=16",
                          static_cast<unsigned int>(marker),
                          static_cast<unsigned long long>(from),
                          static_cast<unsigned long long>(from + page * 2));
            yinetsu::AccessResult result;
            const auto hits = engine.scanSpec(pid, spec, 16, &result);
            const bool found = contains(hits, from + page + 17);
            std::printf("cold page : fixture_cold=%s found=%s skipped=%zu message=%s\n",
                        cold ? "YES" : "NO", found ? "YES" : "NO",
                        engine.coldBytesSkipped(), result.message.c_str());
            check(found, "cold=0 excluded a file-backed value");
            check(engine.coldBytesSkipped() == 0, "scanner still reports skipped cold bytes");

            const auto refined = engine.refineSpec(pid, "mode=unchanged;cold=0;limit=16", &result);
            check(contains(refined, from + page + 17), "refine dropped the cold-page candidate");
            munmap(mapped, page * 2);
        }
        close(fd);
        unlink(path);
    }

    // 1,048,576 slots: one above the retired unknown-baseline ceiling.
    constexpr std::size_t kBytes = 4ull * 1024ull * 1024ull;
    constexpr std::size_t kExpected = kBytes / sizeof(std::uint32_t);
    auto* block = static_cast<std::uint32_t*>(
            mmap(nullptr, kBytes, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    check(block != MAP_FAILED, "map unlimited baseline");
    if (block != MAP_FAILED) {
        for (std::size_t index = 0; index < kExpected; ++index) {
            block[index] = static_cast<std::uint32_t>(index * 17u + 11u);
        }
        const std::uint64_t from = reinterpret_cast<std::uint64_t>(block);
        char spec[512];
        std::snprintf(spec, sizeof(spec),
                      "mode=unknown;type=dword;regions=all;maxResults=0;"
                      "from=0x%llx;to=0x%llx",
                      static_cast<unsigned long long>(from),
                      static_cast<unsigned long long>(from + kBytes));
        yinetsu::AccessResult result;
        engine.scanSpec(pid, spec, 16, &result);
        std::printf("baseline  : expected=%zu actual=%zu message=%s\n",
                    kExpected, engine.snapshotSize(), result.message.c_str());
        check(engine.snapshotSize() == kExpected, "No Limit retained the old 1M baseline cap");
        const auto refined = engine.refineSpec(pid, "mode=unchanged;limit=16", &result);
        std::printf("refine    : survivors=%zu message=%s\n",
                    engine.resultCount(), result.message.c_str());
        check(engine.resultCount() == kExpected, "No Limit refine truncated survivors");
        check(refined.size() <= 16, "refine confused page size with storage");
        munmap(block, kBytes);
    }

    std::printf("== FULL COVERAGE %s ==\n", failures == 0 ? "OK" : "FAILED");
    return failures == 0 ? 0 : 1;
}
