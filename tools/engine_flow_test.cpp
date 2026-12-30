// End to end test of the workflow the user reported as broken:
//   scan -> refine -> edit all -> the value in the "game" really changed.
//
// It runs against the same native_engine.cpp that ships inside the target
// APK and plays the role of the game: a value that the game keeps rewriting
// every frame, and a frozen value that the game must not be able to take
// back.
//
// Build:
//   g++ -std=c++17 -O2 -pthread -fno-stack-protector -I app/src/main/cpp \
//       -o /tmp/flow tools/engine_flow_test.cpp app/src/main/cpp/native_engine.cpp \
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
#include <thread>

namespace {

double msSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(
               std::chrono::steady_clock::now() - start).count();
}

} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    yinetsu::AccessResult result;
    const int pid = static_cast<int>(getpid());
    int failures = 0;

    /* The "game": a heap with a coin counter that the game rewrites every
       frame, plus some noise so the scan has real work to do. */
    const std::size_t kHeap = 8ull << 20;
    std::uint8_t* heap = static_cast<std::uint8_t*>(
            mmap(nullptr, kHeap, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (heap == MAP_FAILED) {
        std::printf("flow      : mmap failed\n");
        return 1;
    }
    for (std::size_t index = 0; index < kHeap; index += 4) {
        *reinterpret_cast<std::uint32_t*>(heap + index) =
                static_cast<std::uint32_t>(0x1000 + (index * 2654435761u));
    }
    const std::size_t coinOffset = 0x123456;
    std::uint32_t coin = 100;
    *reinterpret_cast<std::uint32_t*>(heap + coinOffset) = coin;

    const std::uint64_t from = reinterpret_cast<std::uint64_t>(heap);
    const std::uint64_t to = from + kHeap;

    /* 1. the user scans for the value 100 with the AUTO type.
       The scan keeps 50000 matches, so the coin is not in the first page of
       the panel: the engine holds it, the panel shows a slice. */
    {
        char spec[320];
        std::snprintf(spec, sizeof(spec),
                      "mode=exact;type=auto;value=100;regions=all;"
                      "from=0x%llx;to=0x%llx;limit=512;maxResults=50000",
                      (unsigned long long)from, (unsigned long long)to);
        const auto start = std::chrono::steady_clock::now();
        std::vector<yinetsu::ScanHit> hits = engine.scanSpec(pid, spec, 512, &result);
        const double elapsed = msSince(start);
        // The coin has to be in the RESULT SET of the engine, not only in the
        // page that the panel draws.
        bool found = false;
        for (const yinetsu::ScanHit& hit : engine.lastResults()) {
            if (hit.address == from + coinOffset) found = true;
        }
        std::printf("scan auto : %8.1f ms  rows=%zu total=%zu coin=%s\n",
                    elapsed, hits.size(), engine.resultCount(), found ? "FOUND" : "MISSING");
        if (!found) ++failures;
    }

    /* 2. the user changes the value in the game and refines "changed" */
    {
        coin = 250;
        *reinterpret_cast<std::uint32_t*>(heap + coinOffset) = coin;
        const auto start = std::chrono::steady_clock::now();
        std::vector<yinetsu::ScanHit> hits = engine.refineSpec(pid, "mode=changed;type=dword;value=0;limit=512",
                                                               &result);
        const double elapsed = msSince(start);
        bool found = false;
        for (const yinetsu::ScanHit& hit : hits) {
            if (hit.address == from + coinOffset) found = true;
        }
        std::printf("refine    : %8.1f ms  rows=%zu total=%zu coin=%s\n",
                    elapsed, hits.size(), engine.resultCount(), found ? "FOUND" : "MISSING");
        if (!found) ++failures;
    }

    /* 3. the user hits EDIT ALL with the value 9999: the coin must change */
    {
        const std::string reply = engine.editSpec(pid, "op=editAll;type=auto;value=9999;");
        const std::uint32_t now = *reinterpret_cast<std::uint32_t*>(heap + coinOffset);
        std::printf("edit all  : %-18s coin=%u (want 9999)\n", reply.c_str(), now);
        if (now != 9999u) ++failures;
    }

    /* 4. the game rewrites the value every frame: the freeze has to win.
       The freeze is the same loop the agent runs: write, wait, write again. */
    {
        const std::uint64_t coinAddress = from + coinOffset;
        const auto start = std::chrono::steady_clock::now();
        // 120 frames at 60 FPS = two seconds.
        for (int frame = 0; frame < 120; ++frame) {
            // The game puts its own value back.
            *reinterpret_cast<std::uint32_t*>(heap + coinOffset) = 7;
            // The freeze puts the frozen value back, every 8 ms.
            for (int tick = 0; tick < 2; ++tick) {
                engine.writeMemory(pid, coinAddress, std::vector<std::uint8_t>{0x0F, 0x27, 0x00, 0x00});
                std::this_thread::sleep_for(std::chrono::milliseconds(8));
            }
        }
        const double elapsed = msSince(start);
        const std::uint32_t now = *reinterpret_cast<std::uint32_t*>(heap + coinOffset);
        std::printf("freeze    : %8.1f ms  coin=%u (want 9999)\n", elapsed, now);
        if (now != 9999u) ++failures;
    }

    /* 5. the value survives a refine: the baseline keeps the NEW bytes */
    {
        std::vector<yinetsu::ScanHit> hits = engine.refineSpec(pid, "mode=exact;type=dword;value=9999;limit=512",
                                                               &result);
        bool found = false;
        for (const yinetsu::ScanHit& hit : hits) {
            if (hit.address == from + coinOffset) found = true;
        }
        std::printf("next value: rows=%zu coin=%s\n", hits.size(), found ? "FOUND" : "MISSING");
        if (!found) ++failures;
    }

    munmap(heap, kHeap);
    std::printf("== %s ==\n", failures == 0 ? "FLOW OK" : "FLOW FAILED");
    return failures == 0 ? 0 : 1;
}
