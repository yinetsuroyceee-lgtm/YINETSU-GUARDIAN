// Host benchmark for the external and self refine paths.
//
// The external case scans a child process that owns a 192 MB heap. The hits
// are deliberately scattered so the old refine pays one process_vm_readv per
// candidate. The self case uses nearby hits so the guarded cluster copy is
// exercised.
//
// Build:
//   g++ -std=c++17 -O2 -pthread -fno-stack-protector -I app/src/main/cpp
//       -o /tmp/refine_after tools/engine_refine_bench.cpp
//       app/src/main/cpp/native_engine.cpp /tmp/yinetsu_host/time_hooks_stub.cpp

#include "native_engine.h"

#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include <csignal>
#include <sys/wait.h>
#include <unistd.h>

// Optional linker-wrapped counters used by the syscall-count build.
extern "C" unsigned long yinetsu_pvm_count_get() __attribute__((weak));
extern "C" void yinetsu_pvm_count_reset() __attribute__((weak));

namespace {

constexpr std::size_t kExternalHeapBytes = 192ull * 1024ull * 1024ull;
constexpr std::size_t kSelfHeapBytes = 8ull * 1024ull * 1024ull;
constexpr std::size_t kExternalStride = 4096u;
constexpr std::size_t kSelfStride = 64u;
constexpr std::uint32_t kExternalMarker = 0x13572468u;
constexpr std::uint32_t kSelfMarker = 0x2468ac35u;

struct ChildInfo {
    std::uint64_t address = 0;
    std::size_t size = 0;
};

double msSince(std::chrono::steady_clock::time_point start) {
    return std::chrono::duration<double, std::milli>(
               std::chrono::steady_clock::now() - start).count();
}

void fillHeap(void* memory, std::size_t size, std::size_t stride,
              std::uint32_t marker) {
    std::uint8_t* bytes = static_cast<std::uint8_t*>(memory);
    std::memset(bytes, 0xa5, size);
    for (std::size_t offset = 0; offset + sizeof(marker) <= size; offset += stride) {
        std::memcpy(bytes + offset, &marker, sizeof(marker));
    }
}

std::string exactSpec(std::uint64_t address, std::uint64_t end,
                      std::uint32_t marker) {
    std::string spec = "mode=exact;type=dword;value=" + std::to_string(marker);
    spec += ";from=" + std::to_string(address);
    spec += ";to=" + std::to_string(end);
    spec += ";limit=64;maxResults=50000";
    return spec;
}

} // namespace

int main(int argc, char** argv) {
    const bool scanOnly = argc > 1 && std::strcmp(argv[1], "--scan-only") == 0;
    int channel[2] = {-1, -1};
    if (::pipe(channel) != 0) {
        std::printf("pipe failed\n");
        return 1;
    }

    const pid_t child = ::fork();
    if (child < 0) {
        std::printf("fork failed\n");
        return 1;
    }
    if (child == 0) {
        ::close(channel[0]);
        void* heap = std::malloc(kExternalHeapBytes);
        ChildInfo info;
        if (heap != nullptr) {
            fillHeap(heap, kExternalHeapBytes, kExternalStride, kExternalMarker);
            info.address = reinterpret_cast<std::uint64_t>(heap);
            info.size = kExternalHeapBytes;
        }
        const ssize_t written = ::write(channel[1], &info, sizeof(info));
        (void)written;
        ::close(channel[1]);
        while (true) ::pause();
    }

    ::close(channel[1]);
    ChildInfo info;
    ssize_t received = 0;
    while (received < static_cast<ssize_t>(sizeof(info))) {
        const ssize_t count = ::read(channel[0],
                                     reinterpret_cast<std::uint8_t*>(&info) + received,
                                     sizeof(info) - static_cast<std::size_t>(received));
        if (count <= 0) break;
        received += count;
    }
    ::close(channel[0]);
    if (received != static_cast<ssize_t>(sizeof(info)) || info.address == 0) {
        std::printf("child allocation failed\n");
        ::kill(child, SIGKILL);
        ::waitpid(child, nullptr, 0);
        return 1;
    }

    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    yinetsu::AccessResult result;

    const std::string externalSpec = exactSpec(info.address,
                                                info.address + info.size,
                                                kExternalMarker);
    const auto externalEndToEndStart = std::chrono::steady_clock::now();
    const auto externalScanStart = std::chrono::steady_clock::now();
    const std::vector<yinetsu::ScanHit> externalHits =
            engine.scanSpec(child, externalSpec, 64, &result);
    const double externalScanMillis = msSince(externalScanStart);
    std::printf("external scan   : %8.3f ms status=%d rows=%zu stored=%zu path=%s\n",
                externalScanMillis, static_cast<int>(result.status), externalHits.size(),
                engine.snapshotSize(), engine.lastScanPath().c_str());
    if (scanOnly) {
        ::kill(child, SIGKILL);
        ::waitpid(child, nullptr, 0);
        return 0;
    }

    std::uint32_t changedMarker = kExternalMarker + 1u;
    const yinetsu::AccessResult writeResult = engine.writeMemory(
            child, info.address, std::vector<std::uint8_t>(
                    reinterpret_cast<const std::uint8_t*>(&changedMarker),
                    reinterpret_cast<const std::uint8_t*>(&changedMarker) + sizeof(changedMarker)));
    std::printf("external mutate : status=%d\n", static_cast<int>(writeResult.status));

    if (yinetsu_pvm_count_reset != nullptr) yinetsu_pvm_count_reset();
    const auto externalStart = std::chrono::steady_clock::now();
    const std::vector<yinetsu::ScanHit> externalRefined = engine.refineSpec(
            child, "mode=changed;type=dword;value=0;limit=64", &result);
    const double externalMillis = msSince(externalStart);
    const double externalEndToEndMillis = msSince(externalEndToEndStart);
    std::printf("external refine : %8.3f ms survivors=%zu returned=%zu status=%d\n",
                externalMillis, engine.resultCount(), externalRefined.size(),
                static_cast<int>(result.status));
    if (yinetsu_pvm_count_get != nullptr) {
        std::printf("external readv  : %lu process_vm_readv calls\n",
                    yinetsu_pvm_count_get());
    }
    std::printf("external e2e    : %8.3f ms (scan + filter + read + copy)\n",
                externalEndToEndMillis);

    ::kill(child, SIGKILL);
    ::waitpid(child, nullptr, 0);

    void* selfHeap = std::malloc(kSelfHeapBytes);
    if (selfHeap == nullptr) {
        std::printf("self allocation failed\n");
        return 1;
    }
    fillHeap(selfHeap, kSelfHeapBytes, kSelfStride, kSelfMarker);
    const std::uint64_t selfAddress = reinterpret_cast<std::uint64_t>(selfHeap);
    const std::string selfSpec = exactSpec(selfAddress,
                                            selfAddress + kSelfHeapBytes,
                                            kSelfMarker);
    const auto selfEndToEndStart = std::chrono::steady_clock::now();
    const auto selfScanStart = std::chrono::steady_clock::now();
    const std::vector<yinetsu::ScanHit> selfHits =
            engine.scanSpec(getpid(), selfSpec, 64, &result);
    const double selfScanMillis = msSince(selfScanStart);
    std::printf("self scan      : %8.3f ms status=%d rows=%zu stored=%zu path=%s\n",
                selfScanMillis, static_cast<int>(result.status), selfHits.size(),
                engine.snapshotSize(), engine.lastScanPath().c_str());

    changedMarker = kSelfMarker + 1u;
    std::memcpy(selfHeap, &changedMarker, sizeof(changedMarker));
    if (yinetsu_pvm_count_reset != nullptr) yinetsu_pvm_count_reset();
    const auto selfStart = std::chrono::steady_clock::now();
    const std::vector<yinetsu::ScanHit> selfRefined = engine.refineSpec(
            getpid(), "mode=changed;type=dword;value=0;limit=64", &result);
    const double selfMillis = msSince(selfStart);
    const double selfEndToEndMillis = msSince(selfEndToEndStart);
    std::printf("self refine    : %8.3f ms survivors=%zu returned=%zu status=%d\n",
                selfMillis, engine.resultCount(), selfRefined.size(),
                static_cast<int>(result.status));
    if (yinetsu_pvm_count_get != nullptr) {
        std::printf("self readv     : %lu process_vm_readv calls\n",
                    yinetsu_pvm_count_get());
    }
    std::printf("self e2e       : %8.3f ms (scan + filter + read + copy)\n",
                selfEndToEndMillis);

    std::free(selfHeap);
    return 0;
}
