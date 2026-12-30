// Cooperative scan cancellation and native result/baseline clearing.
#include "native_engine.h"
#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <pthread.h>
#include <string>
#include <sys/mman.h>
#include <unistd.h>

namespace {
struct ScanArgs {
    yinetsu::MemoryEngine* engine;
    std::string spec;
    std::string message;
};

void* scanMain(void* opaque) {
    ScanArgs* args = static_cast<ScanArgs*>(opaque);
    yinetsu::AccessResult result;
    args->engine->scanSpec(static_cast<int>(getpid()), args->spec, 16, &result);
    args->message = result.message;
    return nullptr;
}
} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    constexpr std::size_t kBytes = 128ull << 20;
    auto* block = static_cast<std::uint8_t*>(
            mmap(nullptr, kBytes, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (block == MAP_FAILED) return 2;
    std::memset(block, 0, kBytes);
    const std::uint64_t base = reinterpret_cast<std::uint64_t>(block);
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    engine.resetLiveFeed();

    ScanArgs args{&engine,
            "mode=range;type=dword;min=999999;max=1000000;regions=all;maxResults=0;from=" +
            std::to_string(base) + ";to=" + std::to_string(base + kBytes), ""};
    pthread_t thread = 0;
    if (pthread_create(&thread, nullptr, scanMain, &args) != 0) return 2;
    bool progress = false;
    for (int waited = 0; waited < 5000; ++waited) {
        if (engine.scanProgress().bytes > 0) { progress = true; break; }
        if (args.message.size() > 0) break;
        usleep(1000);
    }
    if (progress) engine.cancelScan();
    pthread_join(thread, nullptr);
    std::printf("cancel   : progress=%s message=%s\n", progress ? "YES" : "NO",
                args.message.c_str());
    int failures = 0;
    if (!progress || args.message != "scan cancelled") ++failures;

    const std::uint32_t marker = 0x12345678u;
    std::memcpy(block, &marker, sizeof(marker));
    const std::string exact = "mode=exact;type=dword;value=305419896;regions=all;maxResults=16;from=" +
            std::to_string(base) + ";to=" + std::to_string(base + 4096);
    yinetsu::AccessResult result;
    engine.scanSpec(static_cast<int>(getpid()), exact, 16, &result);
    if (engine.resultCount() == 0 || engine.snapshotSize() == 0) ++failures;
    engine.clearResults();
    const bool cleared = engine.resultCount() == 0 && engine.snapshotSize() == 0 &&
                         engine.lastResults().empty() && engine.resultRows(0, 16).empty();
    std::printf("clear    : rows=%zu baseline=%zu\n", engine.resultCount(), engine.snapshotSize());
    if (!cleared) ++failures;

    munmap(block, kBytes);
    std::printf("== CANCEL CLEAR %s ==\n", failures == 0 ? "OK" : "FAILED");
    return failures == 0 ? 0 : 1;
}
