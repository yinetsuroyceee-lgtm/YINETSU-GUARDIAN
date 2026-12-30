// AUTO unknown baselines and full-width QWORD exact patterns.
#include "native_engine.h"
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <sys/mman.h>
#include <unistd.h>
#include <vector>

namespace {
int failures = 0;

bool has(const yinetsu::MemoryEngine& engine, std::uint64_t address) {
    for (const yinetsu::ScanHit& hit : engine.lastResults()) {
        if (hit.address == address) return true;
    }
    return false;
}

void exactQword(yinetsu::MemoryEngine& engine, const std::string& value,
                std::uint64_t base, std::size_t bytes) {
    const std::string spec = "mode=exact;type=qword;value=" + value +
            ";regions=all;maxResults=0;from=" + std::to_string(base) +
            ";to=" + std::to_string(base + bytes);
    yinetsu::AccessResult result;
    engine.scanSpec(static_cast<int>(getpid()), spec, 16, &result);
    const bool found = has(engine, base + 0x103);
    std::printf("qword %-20s found=%s message=%s\n", value.c_str(),
                found ? "YES" : "NO", result.message.c_str());
    if (!found) ++failures;
}
} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    constexpr std::size_t kBytes = 4096;
    auto* block = static_cast<std::uint8_t*>(
            mmap(nullptr, kBytes, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (block == MAP_FAILED) return 2;
    std::memset(block, 0, kBytes);
    const std::uint64_t marker = 0xffffffffffffffffull;
    std::memcpy(block + 0x103, &marker, sizeof(marker));
    const std::uint64_t base = reinterpret_cast<std::uint64_t>(block);
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();

    exactQword(engine, "18446744073709551615", base, kBytes);
    exactQword(engine, "0xFFFFFFFFFFFFFFFF", base, kBytes);
    exactQword(engine, "-1", base, kBytes);

    const std::string spec = "mode=unknown;type=auto;regions=all;maxResults=0;from=" +
            std::to_string(base) + ";to=" + std::to_string(base + kBytes);
    yinetsu::AccessResult result;
    engine.scanSpec(static_cast<int>(getpid()), spec, 512, &result);
    bool types[6] = {false, false, false, false, false, false};
    for (const yinetsu::ScanHit& hit : engine.lastResults()) {
        if (hit.typeId <= 5) types[hit.typeId] = true;
    }
    for (int type = 0; type < 6; ++type) {
        if (!types[type]) ++failures;
    }
    const std::size_t baseline = engine.snapshotSize();
    std::printf("auto     : baseline=%zu types=%d%d%d%d%d%d message=%s\n", baseline,
                types[0], types[1], types[2], types[3], types[4], types[5],
                result.message.c_str());
    if (baseline == 0) ++failures;
    engine.refineSpec(static_cast<int>(getpid()), "mode=unchanged;limit=512", &result);
    if (engine.resultCount() != baseline) ++failures;
    std::printf("refine   : before=%zu after=%zu\n", baseline, engine.resultCount());

    munmap(block, kBytes);
    std::printf("== AUTO UNKNOWN %s ==\n", failures == 0 ? "OK" : "FAILED");
    return failures == 0 ? 0 : 1;
}
