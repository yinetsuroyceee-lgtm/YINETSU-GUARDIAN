// Every scanner mode must retain matches that straddle a direct-read seam.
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
const std::size_t kSegment = 256u * 1024u;

bool has(const yinetsu::MemoryEngine& engine, std::uint64_t address) {
    for (const yinetsu::ScanHit& hit : engine.lastResults()) {
        if (hit.address == address) return true;
    }
    return false;
}

void run(yinetsu::MemoryEngine& engine, const char* label, const std::string& spec,
         std::uint64_t address) {
    yinetsu::AccessResult result;
    engine.scanSpec(static_cast<int>(getpid()), spec, 512, &result);
    const bool found = has(engine, address);
    std::printf("%-8s found=%s stored=%zu message=%s\n", label, found ? "YES" : "NO",
                engine.resultCount(), result.message.c_str());
    if (!found) ++failures;
}
} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    constexpr std::size_t kBytes = 2ull * 1024ull * 1024ull;
    auto* block = static_cast<std::uint8_t*>(
            mmap(nullptr, kBytes, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (block == MAP_FAILED) return 2;
    std::memset(block, 0, kBytes);
    const std::uint64_t base = reinterpret_cast<std::uint64_t>(block);
    const auto range = [&](const std::string& body) {
        return std::string(body) + ";regions=all;maxResults=0;from=" +
               std::to_string(base) + ";to=" + std::to_string(base + kBytes);
    };
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();

    const std::uint32_t number = 0x51EA1234u;
    const std::size_t numberOffset = kSegment - 2;
    std::memcpy(block + numberOffset, &number, sizeof(number));
    run(engine, "range", range("mode=range;type=dword;min=1374294580;max=1374294580"),
        base + numberOffset);

    const std::uint8_t aob[] = {0xD1, 0x52, 0xA3, 0xB4, 0xC5, 0xE6};
    const std::size_t aobOffset = kSegment * 2 - 3;
    std::memcpy(block + aobOffset, aob, sizeof(aob));
    run(engine, "aob", range("mode=aob;pattern=D1 52 A3 B4 C5 E6"), base + aobOffset);

    const char* text = "YINETSUSEAM";
    const std::size_t textOffset = kSegment * 3 - 4;
    std::memcpy(block + textOffset, text, std::strlen(text));
    run(engine, "text", range("mode=text;text=YINETSUSEAM;encoding=utf8"), base + textOffset);

    volatile std::uint64_t pointee = 0x123456789abcdef0ull;
    const std::uint64_t pointer = reinterpret_cast<std::uint64_t>(&pointee);
    const std::size_t pointerOffset = kSegment * 5 - 3;
    std::memcpy(block + pointerOffset, &pointer, sizeof(pointer));
    run(engine, "pointer", range("mode=pointer;targets=" + std::to_string(pointer) +
                                 ";maxOffset=0;width=8"), base + pointerOffset);

    const std::uint32_t first = 0x10203040u, second = 0x50607080u;
    const std::size_t groupOffset = (1ull << 20) - 4;
    std::memcpy(block + groupOffset, &first, sizeof(first));
    std::memcpy(block + groupOffset + 16, &second, sizeof(second));
    run(engine, "group", range("mode=group;type=dword;values=270544960,1348497536;groupSize=64"),
        base + groupOffset);

    munmap(block, kBytes);
    std::printf("== SCAN SEAMS %s ==\n", failures == 0 ? "OK" : "FAILED");
    return failures == 0 ? 0 : 1;
}
