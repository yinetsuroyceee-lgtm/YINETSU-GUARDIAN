// Host side performance benchmark for the Yinetsu memory engine.
//
// It benchmarks the same native_engine.cpp that ships inside the target APK:
//   1. throughput of an exact dword scan over a big anonymous window
//   2. cost of storing a huge number of matches (hit + baseline push)
//   3. cost of a refine pass over that baseline
//   4. cost of writing every stored result (edit all)
//
// Build:
//   g++ -std=c++17 -O2 -pthread -fno-stack-protector -I app/src/main/cpp \
//       -o /tmp/bench tools/engine_bench.cpp app/src/main/cpp/native_engine.cpp /tmp/time_hooks_stub.cpp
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

std::uint64_t nowMicros() {
    return static_cast<std::uint64_t>(
        std::chrono::duration_cast<std::chrono::microseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count());
}

} // namespace

int main() {
    const std::size_t kBig = 256ull << 20;   // 256 MB scan window
    const std::size_t kMany = 16ull << 20;   // 16 MB dense hit window
    void* big = mmap(nullptr, kBig, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    void* many = mmap(nullptr, kMany, PROT_READ | PROT_WRITE,
                      MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (big == MAP_FAILED || many == MAP_FAILED) {
        std::printf("mmap failed\n");
        return 1;
    }

    std::uint8_t* bigBytes = static_cast<std::uint8_t*>(big);
    std::uint64_t rng = 0x123456789abcdefULL;
    for (std::size_t i = 0; i < kBig; i += 8) {
        rng ^= rng << 13; rng ^= rng >> 7; rng ^= rng << 17;
        std::memcpy(bigBytes + i, &rng, 8);
    }
    std::memset(many, 0x41, kMany);

    const std::uint32_t marker = 0x13572468u;
    std::memcpy(bigBytes + kBig / 2, &marker, 4);

    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    yinetsu::AccessResult result;

    // 1. raw scan throughput
    {
        const std::uint64_t from = reinterpret_cast<std::uint64_t>(big);
        const std::uint64_t to = from + kBig;
        std::string spec = "mode=exact;type=dword;value=" + std::to_string(marker) +
                           ";from=" + std::to_string(from) + ";to=" + std::to_string(to) +
                           ";limit=64;maxResults=50000";
        const auto start = std::chrono::steady_clock::now();
        std::vector<yinetsu::ScanHit> hits = engine.scanSpec(getpid(), spec, 64, &result);
        const double elapsed = msSince(start);
        std::printf("scan throughput : %8.1f ms  %7.0f MB/s  hits=%zu status=%d\n",
                    elapsed, (kBig / 1048576.0) / (elapsed / 1000.0),
                    hits.size(), static_cast<int>(result.status));
    }

    // 2. dense match set (hit + baseline cost)
    {
        const std::uint64_t from = reinterpret_cast<std::uint64_t>(many);
        const std::uint64_t to = from + kMany;
        std::string spec = "mode=exact;type=dword;value=" + std::to_string(0x41414141u) +
                           ";from=" + std::to_string(from) + ";to=" + std::to_string(to) +
                           ";limit=64;maxResults=50000";
        const auto start = std::chrono::steady_clock::now();
        std::vector<yinetsu::ScanHit> hits = engine.scanSpec(getpid(), spec, 64, &result);
        const double elapsed = msSince(start);
        std::printf("dense matches   : %8.1f ms  rows=%zu total=%zu\n",
                    elapsed, hits.size(), engine.resultCount());
    }

    // 3. refine over the stored baseline
    {
        std::string spec = "mode=changed;type=dword;value=0;limit=64";
        const auto start = std::chrono::steady_clock::now();
        std::vector<yinetsu::ScanHit> hits = engine.refineSpec(getpid(), spec, &result);
        const double elapsed = msSince(start);
        std::printf("refine changed  : %8.1f ms  rows=%zu total=%zu\n",
                    elapsed, hits.size(), engine.resultCount());
    }

    // 4. write every stored result
    {
        const std::uint64_t from = reinterpret_cast<std::uint64_t>(many);
        const std::uint64_t to = from + kMany;
        std::string spec = "mode=exact;type=dword;value=" + std::to_string(0x41414141u) +
                           ";from=" + std::to_string(from) + ";to=" + std::to_string(to) +
                           ";limit=64;maxResults=50000";
        engine.scanSpec(getpid(), spec, 64, &result);
        const std::size_t targets = engine.resultCount();
        std::string edit = "op=editAll;type=dword;value=" + std::to_string(0x42424242u);
        const auto start = std::chrono::steady_clock::now();
        const std::string reply = engine.editSpec(getpid(), edit);
        const double elapsed = msSince(start);
        std::printf("edit all        : %8.1f ms  targets=%zu reply=%s\n",
                    elapsed, targets, reply.c_str());
    }

    munmap(big, kBig);
    munmap(many, kMany);
    return 0;
}
