// AUTO exact search: a byte-width flood must not starve the wide matches.
//
// Real bug report: searching a coin value in a game returned nothing. The
// AUTO type searches BYTE, WORD, DWORD, QWORD, FLOAT and DOUBLE. Every byte
// 0xD5 in the memory is a BYTE hit, so a game with a few hundred MB of memory
// produces millions of byte hits. The engine stopped the WHOLE walk as soon as
// the result cap was reached, so the DWORD that actually held the value was
// never even looked at.
//
// This test builds that exact fixture: a block full of 0xD5 bytes with one
// DWORD 213 at the end, and the search must still report the DWORD.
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

void check(bool condition, const char* message) {
    if (!condition) {
        std::printf("FAIL: %s\n", message);
        ++failures;
    }
}

bool contains(const std::vector<yinetsu::ScanHit>& hits, std::uint64_t address,
              yinetsu::ValueType type) {
    for (const yinetsu::ScanHit& hit : hits) {
        if (hit.address == address && hit.typeId == static_cast<std::uint8_t>(type)) return true;
    }
    return false;
}

std::size_t countOfType(const std::vector<yinetsu::ScanHit>& hits, yinetsu::ValueType type) {
    std::size_t count = 0;
    for (const yinetsu::ScanHit& hit : hits) {
        if (hit.typeId == static_cast<std::uint8_t>(type)) ++count;
    }
    return count;
}

} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    const std::size_t page = static_cast<std::size_t>(sysconf(_SC_PAGESIZE));
    // 8 MB of 0xD5: one byte hit every 16 bytes -> 524288 byte hits, far more
    // than the result cap. The DWORD sits at the very end of the block.
    const std::size_t size = 8u * 1024u * 1024u;
    auto* bytes = static_cast<std::uint8_t*>(
            mmap(nullptr, size, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    check(bytes != MAP_FAILED, "map the flood fixture");
    if (bytes == MAP_FAILED) return 1;
    std::memset(bytes, 0xD5, size);

    const std::uint64_t base = reinterpret_cast<std::uint64_t>(bytes);
    const std::size_t kDwordOffset = size - 64;
    const std::uint32_t wanted = 213;
    std::memcpy(bytes + kDwordOffset, &wanted, sizeof(wanted));

    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    const int pid = static_cast<int>(getpid());
    char spec[512];
    std::snprintf(spec, sizeof(spec),
                  "mode=exact;type=auto;value=213;regions=all;maxResults=50000;"
                  "from=0x%llx;to=0x%llx",
                  static_cast<unsigned long long>(base),
                  static_cast<unsigned long long>(base + size));
    yinetsu::AccessResult result;
    const auto hits = engine.scanSpec(pid, spec, 4096, &result);
    const std::size_t byteHits = countOfType(hits, yinetsu::ValueType::Byte);
    const std::size_t dwordHits = countOfType(hits, yinetsu::ValueType::Dword);
    std::printf("AUTO flood: kept=%zu byte=%zu dword=%zu detail=%s\n",
                hits.size(), byteHits, dwordHits, result.message.c_str());
    check(result.status == yinetsu::AccessStatus::Ok, "the flood scan failed");
    check(contains(hits, base + kDwordOffset, yinetsu::ValueType::Dword),
          "the DWORD 213 was starved by the byte hits");
    check(byteHits > 0, "the byte hits are still reported");

    /* The same block with the DWORD near the FRONT: the engine must report
     * the same value, no matter where in the memory it sits. */
    std::memset(bytes, 0xD5, size);
    const std::size_t kEarlyOffset = 64;
    std::memcpy(bytes + kEarlyOffset, &wanted, sizeof(wanted));
    engine.clearResults();
    const auto early = engine.scanSpec(pid, spec, 4096, &result);
    std::printf("AUTO early: kept=%zu detail=%s\n", early.size(), result.message.c_str());
    check(contains(early, base + kEarlyOffset, yinetsu::ValueType::Dword),
          "the DWORD 213 near the front was not reported");

    munmap(bytes, size);
    std::printf("AUTO BYTE FLOOD %s (%d failures)\n",
                failures == 0 ? "OK" : "FAILED", failures);
    return failures == 0 ? 0 : 1;
}
