// The AUTO search flow of the scanner, on any target:
//   AUTO + EXACT <value> -> the value changes -> DECREASED -> EQUAL <new value>
//
// The fixture is the real shape of the problem: a big block of memory that
// looks like a game heap, with the searched value in it and thousands of
// byte-width matches of the low byte everywhere. Before 5.4.16 the byte hits
// filled the result set, the walk stopped and the wide match was never found.
//
// Nothing here is specific to one game: it is the engine that has to work on
// every target.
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
    const std::size_t size = 16u * 1024u * 1024u;
    auto* bytes = static_cast<std::uint8_t*>(
            mmap(nullptr, size, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    check(bytes != MAP_FAILED, "map the game fixture");
    if (bytes == MAP_FAILED) return 1;

    // The memory of a target: mostly random data, and the low byte of the
    // value (0xD5) shows up all over it.
    std::uint32_t noise = 0x12345678u;
    for (std::size_t offset = 0; offset < size; offset += 4) {
        noise = noise * 1664525u + 1013904223u;
        std::memcpy(bytes + offset, &noise, 4);
    }
    // The value itself: a DWORD somewhere in the middle of the block, and a
    // copy of the same value as a float (a lot of engines use floats).
    const std::size_t kValueOffset = size / 2;
    const std::size_t kFloatValueOffset = kValueOffset + 4096;
    const std::uint32_t value = 213;
    const float valueFloat = 213.0f;
    std::memcpy(bytes + kValueOffset, &value, sizeof(value));
    std::memcpy(bytes + kFloatValueOffset, &valueFloat, sizeof(valueFloat));

    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    const int pid = static_cast<int>(getpid());
    char spec[512];
    std::snprintf(spec, sizeof(spec),
                  "mode=exact;type=auto;value=213;regions=all;maxResults=50000;"
                  "from=0x%llx;to=0x%llx",
                  static_cast<unsigned long long>(reinterpret_cast<std::uint64_t>(bytes)),
                  static_cast<unsigned long long>(reinterpret_cast<std::uint64_t>(bytes) + size));
    yinetsu::AccessResult result;
    const auto hits = engine.scanSpec(pid, spec, 4096, &result);
    const std::size_t byteHits = countOfType(hits, yinetsu::ValueType::Byte);
    const std::size_t dwordHits = countOfType(hits, yinetsu::ValueType::Dword);
    const std::size_t floatHits = countOfType(hits, yinetsu::ValueType::Float);
    std::printf("AUTO value: kept=%zu byte=%zu dword=%zu float=%zu\n",
                hits.size(), byteHits, dwordHits, floatHits);
    std::printf("breakdown: %s\n", engine.typeBreakdown().c_str());
    check(result.status == yinetsu::AccessStatus::Ok, "the value scan failed");
    check(contains(hits, reinterpret_cast<std::uint64_t>(bytes) + kValueOffset,
                   yinetsu::ValueType::Dword),
          "the value DWORD was not found");
    check(contains(hits, reinterpret_cast<std::uint64_t>(bytes) + kFloatValueOffset,
                   yinetsu::ValueType::Float),
          "the value float was not found");
    check(byteHits > 0, "the byte hits are still reported");
    check(dwordHits > 0, "the dword hits are still reported");
    check(engine.typeBreakdown().find("dword=") != std::string::npos,
          "the breakdown names the dword hits");

    /* The value changes in the target: 213 -> 201. The refine has to keep the
     * value and drop everything that stayed the same. */
    const std::uint32_t newValue = 201;
    const float newValueFloat = 201.0f;
    std::memcpy(bytes + kValueOffset, &newValue, sizeof(newValue));
    std::memcpy(bytes + kFloatValueOffset, &newValueFloat, sizeof(newValueFloat));

    const auto decreased = engine.refineSpec(pid, "mode=decreased;type=auto;value=0;limit=4096",
                                             &result);
    std::printf("DECREASED: kept=%zu detail=%s\n", decreased.size(), result.message.c_str());
    check(result.status == yinetsu::AccessStatus::Ok, "the DECREASED refine failed");
    check(contains(decreased, reinterpret_cast<std::uint64_t>(bytes) + kValueOffset,
                   yinetsu::ValueType::Dword),
          "the value DWORD did not survive DECREASED");
    check(contains(decreased, reinterpret_cast<std::uint64_t>(bytes) + kFloatValueOffset,
                   yinetsu::ValueType::Float),
          "the value float did not survive DECREASED");

    const auto equal = engine.refineSpec(pid, "mode=exact;type=auto;value=201;limit=4096",
                                         &result);
    std::printf("EQUAL 201: kept=%zu detail=%s\n", equal.size(), result.message.c_str());
    check(contains(equal, reinterpret_cast<std::uint64_t>(bytes) + kValueOffset,
                   yinetsu::ValueType::Dword),
          "the value DWORD did not survive EQUAL 201");
    check(contains(equal, reinterpret_cast<std::uint64_t>(bytes) + kFloatValueOffset,
                   yinetsu::ValueType::Float),
          "the value float did not survive EQUAL 201");

    munmap(bytes, size);
    std::printf("AUTO REFINE FLOW %s (%d failures)\n",
                failures == 0 ? "OK" : "FAILED", failures);
    return failures == 0 ? 0 : 1;
}
