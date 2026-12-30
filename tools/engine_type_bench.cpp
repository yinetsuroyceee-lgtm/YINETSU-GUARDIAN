// Host side benchmark for the DATA TYPE paths of the Yinetsu memory engine.
//
// The user report: "the scan is fast until I pick a data type, then it is
// super slow, and the refine is slow too". This benchmark measures the same
// walk for every data type so the difference is a number, not a feeling:
//
//   1. exact dword   (the old fast path)
//   2. exact float   (no fast path in the old engine)
//   3. exact auto    (six comparisons per byte in the old engine)
//   4. refine over the baseline of an unknown scan
//   5. refine over the baseline of an exact scan
//
// Build:
//   g++ -std=c++17 -O2 -pthread -fno-stack-protector -I app/src/main/cpp \
//       -o /tmp/typebench tools/engine_type_bench.cpp app/src/main/cpp/native_engine.cpp \
//       /tmp/yinetsu_host/time_hooks_stub.cpp
#include "native_engine.h"

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include <sys/mman.h>
#include <unistd.h>

namespace {

double msSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(
               std::chrono::steady_clock::now() - start).count();
}

} // namespace

int main() {
    const std::size_t kWindow = 192ull << 20;   // 192 MB
    void* block = mmap(nullptr, kWindow, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (block == MAP_FAILED) {
        std::printf("mmap failed\n");
        return 1;
    }
    std::uint8_t* bytes = static_cast<std::uint8_t*>(block);
    // Random-ish data: the anchor byte of every needle is rare, so the cost
    // is the walk itself and not the number of candidates.
    std::uint64_t rng = 0x9e3779b97f4a7c15ULL;
    for (std::size_t i = 0; i < kWindow; i += 8) {
        rng ^= rng << 13; rng ^= rng >> 7; rng ^= rng << 17;
        std::memcpy(bytes + i, &rng, 8);
    }

    const std::uint64_t from = reinterpret_cast<std::uint64_t>(block);
    const std::uint64_t to = from + kWindow;
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    yinetsu::AccessResult result;

    const struct { const char* label; const char* spec; } cases[] = {
        {"exact dword", "mode=exact;type=dword;value=305419896"},
        {"exact float", "mode=exact;type=float;value=3.14159265"},
        {"exact double", "mode=exact;type=double;value=3.14159265"},
        {"exact auto", "mode=exact;type=auto;value=305419896"},
        {"unknown dword", "mode=unknown;type=dword"},
    };

    for (const auto& item : cases) {
        std::string spec = std::string(item.spec) +
                           ";regions=all;from=" + std::to_string(from) +
                           ";to=" + std::to_string(to) +
                           ";limit=64;maxResults=50000;baseline=200000";
        const auto start = std::chrono::steady_clock::now();
        std::vector<yinetsu::ScanHit> hits = engine.scanSpec(getpid(), spec, 64, &result);
        const double elapsed = msSince(start);
        std::printf("%-14s: %8.1f ms  %7.0f MB/s  rows=%zu total=%zu\n",
                    item.label, elapsed, (kWindow / 1048576.0) / (elapsed / 1000.0),
                    hits.size(), engine.resultCount());
    }

    // Refine over the baseline of an unknown scan.
    {
        std::string spec = "mode=changed;type=dword;value=0;limit=64";
        const auto start = std::chrono::steady_clock::now();
        std::vector<yinetsu::ScanHit> hits = engine.refineSpec(getpid(), spec, &result);
        const double elapsed = msSince(start);
        std::printf("%-14s: %8.1f ms  rows=%zu total=%zu\n", "refine unknown",
                    elapsed, hits.size(), engine.resultCount());
    }

    // Refine over a BIG baseline: the unknown scan of a real game keeps
    // hundreds of thousands of slots, so the refine has to walk all of them.
    {
        // Fill the window with a value that never appears, so the unknown scan
        // keeps every slot of the window in its baseline.
        std::string spec = "mode=unknown;type=dword;regions=all;from=" +
                           std::to_string(from) + ";to=" + std::to_string(to) +
                           ";limit=64;baseline=1000000";
        engine.scanSpec(getpid(), spec, 64, &result);
        const std::size_t baseline = engine.snapshotSize();
        std::string refine = "mode=changed;type=dword;value=0;limit=64";
        const auto start = std::chrono::steady_clock::now();
        std::vector<yinetsu::ScanHit> hits = engine.refineSpec(getpid(), refine, &result);
        const double elapsed = msSince(start);
        std::printf("%-14s: %8.1f ms  baseline=%zu rows=%zu\n", "refine big",
                    elapsed, baseline, hits.size());
    }

    // Refine over the baseline of an exact scan.
    {
        std::string spec = "mode=exact;type=dword;value=305419896;regions=all;from=" +
                           std::to_string(from) + ";to=" + std::to_string(to) +
                           ";limit=64;maxResults=50000";
        engine.scanSpec(getpid(), spec, 64, &result);
        std::string refine = "mode=changed;type=dword;value=0;limit=64";
        const auto start = std::chrono::steady_clock::now();
        std::vector<yinetsu::ScanHit> hits = engine.refineSpec(getpid(), refine, &result);
        const double elapsed = msSince(start);
        std::printf("%-14s: %8.1f ms  rows=%zu total=%zu\n", "refine exact",
                    elapsed, hits.size(), engine.resultCount());
    }

    munmap(block, kWindow);
    return 0;
}
