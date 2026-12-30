// Verifies maxResults against the real native scanner, including values above
// the retired 500K clamp and the explicit maxResults=0 unlimited mode.
#include "native_engine.h"

#include <cstdint>
#include <cstdio>
#include <string>
#include <sys/mman.h>
#include <unistd.h>

namespace {

int failures = 0;

void check(bool condition, const char* message) {
    if (!condition) {
        std::printf("FAIL: %s\n", message);
        ++failures;
    }
}

} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    const int pid = static_cast<int>(getpid());

    // 563200 equal dwords: enough to prove that 550000 is no longer clamped
    // to 500000, while keeping the host test's memory use modest.
    constexpr std::size_t kBytes = 2200u * 1024u;
    constexpr std::size_t kExpected = kBytes / sizeof(std::uint32_t);
    auto* block = static_cast<std::uint32_t*>(
            mmap(nullptr, kBytes, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (block == MAP_FAILED) {
        std::printf("mmap failed\n");
        return 1;
    }
    for (std::size_t index = 0; index < kExpected; ++index) block[index] = 0x00c0ffeeu;

    const std::uint64_t from = reinterpret_cast<std::uint64_t>(block);
    const std::uint64_t to = from + kBytes;

    const auto run = [&](const std::string& maxResults) {
        char spec[512];
        std::snprintf(spec, sizeof(spec),
                      "mode=exact;type=dword;value=12648430;regions=all;"
                      "from=0x%llx;to=0x%llx;maxResults=%s",
                      static_cast<unsigned long long>(from),
                      static_cast<unsigned long long>(to), maxResults.c_str());
        yinetsu::AccessResult result;
        const std::vector<yinetsu::ScanHit> page = engine.scanSpec(pid, spec, 16, &result);
        std::printf("maxResults=%-6s stored=%zu page=%zu message=%s\n",
                    maxResults.c_str(), engine.resultCount(), page.size(),
                    result.message.c_str());
        return std::pair<std::size_t, std::size_t>(engine.resultCount(), page.size());
    };

    const auto tiny = run("7");
    check(tiny.first == 7 && tiny.second == 7, "custom limit below the old 1000 minimum");

    const auto standard = run("50000");
    check(standard.first == 50000 && standard.second == 16, "default 50K storage cap");

    const auto custom = run("550000");
    check(custom.first == 550000 && custom.second == 16,
          "custom limit above the retired 500K clamp");

    const auto unlimited = run("0");
    check(unlimited.first == kExpected, "unlimited scan did not retain every match");
    check(unlimited.second == 16, "unlimited storage changed the caller page size");

    munmap(block, kBytes);
    std::printf("== ENGINE RESULT LIMIT %s ==\n", failures == 0 ? "OK" : "FAILED");
    return failures == 0 ? 0 : 1;
}
