// On device benchmark for the refine path.
//
// The host benchmark proves the algorithm, but the phone is where the user
// felt the pain: 200000+ candidates in a real game and a refine that took a
// minute. This binary runs the SAME engine on the phone, against a memory
// layout that looks like a game:
//
//   1. a big anonymous region (the heap of the game)
//   2. a big file backed region that was NEVER touched (the cold pages of an
//      APK: reading them is a major page fault, the thing that burned the
//      minute)
//
// It prints the real times of the scan and of the refine.
//
// Build (arm64, NDK 26):
//   clang++ --target=aarch64-linux-android23 --sysroot=$SYSROOT \
//       -fuse-ld=lld -stdlib=libc++ -static-libstdc++ -O2 -pthread \
//       -I app/src/main/cpp -o /data/local/tmp/ygbench \
//       tools/engine_refine_device_bench.cpp app/src/main/cpp/native_engine.cpp \
//       app/src/main/cpp/time_hooks.cpp
#include "native_engine.h"
#include <cstdio>
#include <cstring>
#include <ctime>
#include <unistd.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
using namespace yinetsu;

static double nowMs() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000.0 + ts.tv_nsec / 1000000.0;
}

int main(int argc, char** argv) {
    MemoryEngine& engine = MemoryEngine::instance();
    AccessResult result;
    const int pid = getpid();

    const std::size_t kAnon = 192u << 20;     // 192 MB of "heap"
    const std::size_t kFile = 64u << 20;      // 64 MB of cold file pages
    const char* path = "/data/local/tmp/ygbench.bin";

    uint8_t* anon = static_cast<uint8_t*>(mmap(nullptr, kAnon,
        PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (anon == MAP_FAILED) { printf("mmap anon failed\n"); return 1; }
    // Every dword is different from zero: an unknown scan finds a candidate
    // in every slot, exactly like a game full of counters.
    for (std::size_t offset = 0; offset < kAnon; offset += 4) {
        uint32_t value = static_cast<uint32_t>(offset / 4 + 1);
        memcpy(anon + offset, &value, 4);
    }

    const int fd = open(path, O_RDWR | O_CREAT | O_TRUNC, 0600);
    if (fd >= 0) {
        if (ftruncate(fd, static_cast<off_t>(kFile)) != 0) { /* sparse is fine */ }
        close(fd);
    }
    uint8_t* file = static_cast<uint8_t*>(mmap(nullptr, kFile,
        PROT_READ, MAP_PRIVATE, fd < 0 ? -1 : fd, 0));
    if (file == MAP_FAILED) { printf("mmap file failed\n"); return 1; }
    // The file pages are NEVER touched: they stay cold.

    printf("pid=%d anon=%zuMB coldfile=%zuMB\n", pid, kAnon >> 20, kFile >> 20);

    char spec[512];
    const uint64_t from = static_cast<uint64_t>(reinterpret_cast<uintptr_t>(anon));
    const uint64_t to = from + kAnon;
    snprintf(spec, sizeof(spec),
             "mode=unknown;type=dword;regions=all;from=%llu;to=%llu;limit=512",
             static_cast<unsigned long long>(from), static_cast<unsigned long long>(to));

    double started = nowMs();
    const std::vector<ScanHit> scanned = engine.scanSpec(pid, spec, 512, &result);
    double scanMs = nowMs() - started;
    printf("scan        : %8.1f ms rows=%zu total=%llu message=%s\n", scanMs,
           scanned.size(), static_cast<unsigned long long>(engine.resultCount()),
           result.message.c_str());

    // Half of the candidates go down, half stay: the refine has to keep the
    // ones that really decreased.
    const std::size_t count = engine.resultCount();
    std::size_t changed = 0;
    for (std::size_t index = 0; index < count && index < 200000; index += 2) {
        uint8_t* slot = anon + (static_cast<std::size_t>(index) * 4);
        uint32_t value = 0;
        memcpy(&value, slot, 4);
        value -= 1;
        memcpy(slot, &value, 4);
        ++changed;
    }
    printf("changed     : %zu values lowered\n", changed);

    started = nowMs();
    const std::vector<ScanHit> down =
        engine.refineSpec(pid, "mode=decreased;type=dword;value=0;limit=512", &result);
    double downMs = nowMs() - started;
    printf("refine down : %8.1f ms rows=%zu total=%llu message=%s\n", downMs,
           down.size(), static_cast<unsigned long long>(engine.resultCount()),
           result.message.c_str());

    started = nowMs();
    const std::vector<ScanHit> again =
        engine.refineSpec(pid, "mode=changed;type=dword;value=0;limit=512", &result);
    double againMs = nowMs() - started;
    printf("refine again: %8.1f ms rows=%zu total=%llu message=%s\n", againMs,
           again.size(), static_cast<unsigned long long>(engine.resultCount()),
           result.message.c_str());

    const MemoryEngine::ScanProgress progress = engine.scanProgress();
    printf("telemetry   : workers=%d path=%s coldSkipped=%llu fileWalked=%llu\n",
           static_cast<int>(progress.workers), progress.path.c_str(),
           static_cast<unsigned long long>(progress.coldBytesSkipped),
           static_cast<unsigned long long>(progress.fileBytesWalked));
    printf("engine      : %s\n", YINETSU_NATIVE_VERSION);
    return 0;
}
