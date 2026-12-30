// AUTO exact 213 -> DECREASED -> EQUAL 201, including overlapping value widths.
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

} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    const std::size_t page = static_cast<std::size_t>(sysconf(_SC_PAGESIZE));
    auto* bytes = static_cast<std::uint8_t*>(
            mmap(nullptr, page, PROT_READ | PROT_WRITE,
                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    check(bytes != MAP_FAILED, "map AUTO fixture");
    if (bytes == MAP_FAILED) return 1;
    std::memset(bytes, 0, page);

    const std::uint64_t base = reinterpret_cast<std::uint64_t>(bytes);
    constexpr std::size_t kIntOffset = 64;
    constexpr std::size_t kFloatOffset = 128;
    constexpr std::size_t kDoubleOffset = 192;
    constexpr std::size_t kSameOffset = 256;
    constexpr std::size_t kUpOffset = 320;

    const std::uint32_t oldInt = 213;
    const float oldFloat = 213.0f;
    const double oldDouble = 213.0;
    std::memcpy(bytes + kIntOffset, &oldInt, sizeof(oldInt));
    std::memcpy(bytes + kFloatOffset, &oldFloat, sizeof(oldFloat));
    std::memcpy(bytes + kDoubleOffset, &oldDouble, sizeof(oldDouble));
    std::memcpy(bytes + kSameOffset, &oldInt, sizeof(oldInt));
    std::memcpy(bytes + kUpOffset, &oldInt, sizeof(oldInt));

    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    const int pid = static_cast<int>(getpid());
    char scanSpec[512];
    std::snprintf(scanSpec, sizeof(scanSpec),
                  "mode=exact;type=auto;value=213;regions=all;maxResults=0;"
                  "from=0x%llx;to=0x%llx",
                  static_cast<unsigned long long>(base),
                  static_cast<unsigned long long>(base + page));
    yinetsu::AccessResult result;
    const auto initial = engine.scanSpec(pid, scanSpec, 512, &result);
    std::printf("initial AUTO: count=%zu snapshot=%zu detail=%s\n",
                engine.resultCount(), engine.snapshotSize(), result.message.c_str());
    check(result.status == yinetsu::AccessStatus::Ok, "initial AUTO scan failed");
    check(contains(initial, base + kIntOffset, yinetsu::ValueType::Dword),
          "AUTO missed DWORD 213");
    check(contains(initial, base + kFloatOffset, yinetsu::ValueType::Float),
          "AUTO missed FLOAT 213");
    check(contains(initial, base + kDoubleOffset, yinetsu::ValueType::Double),
          "AUTO missed DOUBLE 213");

    const std::uint32_t newInt = 201;
    const float newFloat = 201.0f;
    const double newDouble = 201.0;
    const std::uint32_t upInt = 214;
    std::memcpy(bytes + kIntOffset, &newInt, sizeof(newInt));
    std::memcpy(bytes + kFloatOffset, &newFloat, sizeof(newFloat));
    std::memcpy(bytes + kDoubleOffset, &newDouble, sizeof(newDouble));
    std::memcpy(bytes + kUpOffset, &upInt, sizeof(upInt));

    const auto decreased = engine.refineSpec(
            pid, "mode=decreased;type=auto;value=0;limit=512", &result);
    std::printf("DECREASED: count=%zu snapshot=%zu detail=%s\n",
                engine.resultCount(), engine.snapshotSize(), result.message.c_str());
    check(result.status == yinetsu::AccessStatus::Ok, "DECREASED request failed");
    check(contains(decreased, base + kIntOffset, yinetsu::ValueType::Dword),
          "DECREASED dropped DWORD 213 -> 201");
    check(contains(decreased, base + kFloatOffset, yinetsu::ValueType::Float),
          "DECREASED dropped FLOAT 213 -> 201");
    check(contains(decreased, base + kDoubleOffset, yinetsu::ValueType::Double),
          "DECREASED dropped DOUBLE 213 -> 201");
    check(!contains(decreased, base + kSameOffset, yinetsu::ValueType::Dword),
          "DECREASED kept an unchanged DWORD");
    check(!contains(decreased, base + kUpOffset, yinetsu::ValueType::Dword),
          "DECREASED kept an increased DWORD");

    const auto equal = engine.refineSpec(
            pid, "mode=exact;type=auto;value=201;limit=512", &result);
    std::printf("EQUAL 201: count=%zu snapshot=%zu detail=%s\n",
                engine.resultCount(), engine.snapshotSize(), result.message.c_str());
    check(contains(equal, base + kIntOffset, yinetsu::ValueType::Dword),
          "EQUAL 201 dropped DWORD");
    check(contains(equal, base + kFloatOffset, yinetsu::ValueType::Float),
          "EQUAL 201 dropped FLOAT");
    check(contains(equal, base + kDoubleOffset, yinetsu::ValueType::Double),
          "EQUAL 201 dropped DOUBLE");

    munmap(bytes, page);
    std::printf("AUTO EXACT REFINE %s (%d failures)\n",
                failures == 0 ? "OK" : "FAILED", failures);
    return failures == 0 ? 0 : 1;
}
