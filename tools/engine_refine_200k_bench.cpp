// Host benchmark for the REAL user case: a huge baseline (200k+ slots), a
// "DOWN" refine, and addresses that the target unmapped while the scan was
// running.
//
// Build:
//   g++ -std=c++17 -O2 -pthread -fno-stack-protector -I app/src/main/cpp
//       -o /tmp/refine_200k tools/engine_refine_200k_bench.cpp
//       app/src/main/cpp/native_engine.cpp /tmp/yinetsu_host/time_hooks_stub.cpp
//
// What it proves:
//   1. the refine walks the WHOLE baseline (not just the visible page),
//   2. it does it in well under a second,
//   3. an unmapped (dead) address is skipped without a crash and without a
//      per-address syscall storm.

#include "native_engine.h"

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include <sys/mman.h>
#include <unistd.h>

namespace {

constexpr std::size_t kRegionBytes = 256ull * 1024ull * 1024ull;
/* The baseline of an unknown scan keeps the FIRST slots of the walk, so the
 * hole has to sit inside the first megabyte: 200000 dword slots are 800 KB. */
constexpr std::size_t kHoleOffset = 64ull * 1024ull;
constexpr std::size_t kHoleBytes = 256ull * 1024ull;
constexpr std::size_t kBaseline = 200000;

double msSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(
               std::chrono::steady_clock::now() - start).count();
}

void pattern(std::uint8_t* raw, std::size_t bytes, std::uint32_t seed) {
    std::uint32_t state = seed | 1u;
    for (std::size_t offset = 0; offset + 4 <= bytes; offset += 4) {
        state = state * 1664525u + 1013904223u;
        const std::uint32_t value = 1000u + (state % 900000u);
        std::memcpy(raw + offset, &value, 4);
    }
}

} // namespace

int main() {
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    yinetsu::AccessResult result;

    /* One region with a HOLE in the middle. The hole is mapped while the
     * scan runs (so its slots belong to the baseline) and unmapped right
     * after: those addresses are dead when the refine starts. */
    std::uint8_t* region = static_cast<std::uint8_t*>(
            ::mmap(nullptr, kRegionBytes, PROT_READ | PROT_WRITE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0));
    if (region == MAP_FAILED) {
        std::printf("mmap failed\n");
        return 1;
    }
    pattern(region, kRegionBytes, 0x1234u);

    // The hole: mapped on top of the region, then freed again.
    void* hole = ::mmap(region + kHoleOffset, kHoleBytes, PROT_READ | PROT_WRITE,
                        MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED | MAP_NORESERVE, -1, 0);
    if (hole == MAP_FAILED) {
        std::printf("hole mmap failed\n");
        return 1;
    }
    pattern(static_cast<std::uint8_t*>(hole), kHoleBytes, 0x9876u);

    const std::uint64_t begin = reinterpret_cast<std::uint64_t>(region);
    const std::uint64_t end = begin + kRegionBytes;

    /* 1. the unknown scan: the baseline keeps EVERY slot (200k). */
    const std::string scanSpec =
            "mode=unknown;type=dword;value=0;from=" + std::to_string(begin) +
            ";to=" + std::to_string(end) +
            ";baseline=" + std::to_string(kBaseline) +
            ";limit=64;maxResults=500000";
    const auto scanStart = std::chrono::steady_clock::now();
    const std::vector<yinetsu::ScanHit> scanHits = engine.scanSpec(getpid(), scanSpec, 64, &result);
    const double scanMs = msSince(scanStart);
    const std::size_t baseline = engine.snapshotSize();
    std::printf("unknown scan : %8.1f ms status=%d stored=%zu baseline=%zu\n",
                scanMs, static_cast<int>(result.status), scanHits.size(), baseline);
    if (baseline < 100000) {
        std::printf("FAIL: the baseline is too small\n");
        return 1;
    }

    /* 2. the game changes some values: every 64th slot loses coins. */
    std::size_t changed = 0;
    for (std::size_t offset = 0; offset + 4 <= kRegionBytes; offset += 4 * 64) {
        const std::uint32_t value = 1000u + (changed % 500u);
        std::memcpy(region + offset, &value, 4);
        ++changed;
    }
    std::printf("mutated     : %zu slots decreased\n", changed);

    /* 3. the target frees the mapping: those addresses are DEAD now. */
    ::munmap(hole, kHoleBytes);
    std::printf("unmapped    : %llu bytes of dead addresses (inside the baseline)\n",
                static_cast<unsigned long long>(kHoleBytes));

    /* 4. the refine: the whole baseline, dead addresses included. */
    const std::string refineSpec = "mode=decreased;type=dword;value=0;limit=512";
    const auto refineStart = std::chrono::steady_clock::now();
    const std::vector<yinetsu::ScanHit> refined =
            engine.refineSpec(getpid(), refineSpec, &result);
    const double refineMs = msSince(refineStart);
    std::printf("refine DOWN : %8.1f ms status=%d survivors=%zu returned=%zu msg=%s\n",
                refineMs, static_cast<int>(result.status), engine.resultCount(),
                refined.size(), result.message.c_str());
    std::printf("telemetry   : workers=%zu path=%s ms=%.1f\n",
                engine.lastScanWorkers(), engine.lastScanPath().c_str(),
                engine.lastScanMillis());

    /* 5. the refine of the survivors has to be instant too. */
    const auto secondStart = std::chrono::steady_clock::now();
    const std::vector<yinetsu::ScanHit> second =
            engine.refineSpec(getpid(), "mode=changed;type=dword;value=0;limit=512", &result);
    const double secondMs = msSince(secondStart);
    std::printf("refine #2   : %8.1f ms survivors=%zu returned=%zu\n",
                secondMs, engine.resultCount(), second.size());

    ::munmap(region, kRegionBytes);

    const bool fast = refineMs < 1000.0;
    std::printf("\n%s: refine of a %zu slot baseline (with dead addresses) in %.1f ms (limit 1000 ms)\n",
                fast ? "PASS" : "FAIL", baseline, refineMs);
    return fast ? 0 : 1;
}
