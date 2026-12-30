// Host test for the GAMEGUARDIAN style refine filters.
//
// The filters that GameGuardian offers and that the engine has to answer
// exactly:
//   CHANGED / UNCHANGED  -> the live bytes differ from the captured ones
//   UP / DOWN            -> the live value is bigger / smaller
//   = VALUE              -> the live value is exactly the value
//   != VALUE             -> the live value is NOT the value
//   +N / -N              -> the value grew / shrank by exactly N
//   RANGE min..max       -> the live value sits inside the window
//
// It also proves that a filter the engine does not know is REFUSED and that
// the baseline survives it: the next refine still works. That is the "the
// address disappears and only comes back after the next refine" bug.
//
// Build:
//   g++ -std=c++17 -O2 -pthread -fno-stack-protector -I app/src/main/cpp \
//       -o /tmp/ggrefine tools/engine_refine_gg_test.cpp \
//       app/src/main/cpp/native_engine.cpp /tmp/time_hooks_stub.cpp
#include "native_engine.h"

#include <cstdio>
#include <cstring>
#include <set>
#include <string>
#include <sys/mman.h>
#include <unistd.h>

using namespace yinetsu;

namespace {

int failures = 0;

std::set<uint64_t> addressesOf(const std::vector<ScanHit>& hits) {
    std::set<uint64_t> out;
    for (const ScanHit& hit : hits) out.insert(hit.address);
    return out;
}

void check(const char* label, const std::set<uint64_t>& got,
           const std::set<uint64_t>& wanted) {
    std::size_t missing = 0;
    std::size_t extra = 0;
    for (uint64_t address : wanted) if (!got.count(address)) ++missing;
    for (uint64_t address : got) if (!wanted.count(address)) ++extra;
    const bool ok = missing == 0 && extra == 0;
    printf("%-22s got=%zu wanted=%zu missing=%zu extra=%zu  %s\n",
           label, got.size(), wanted.size(), missing, extra, ok ? "OK" : "FAIL");
    if (!ok) ++failures;
}

constexpr int kCount = 64;
constexpr uint32_t kFirst = 1000;

/** The block that holds the values of the test. */
uint8_t* gBlock = nullptr;
uint64_t gBase = 0;

void resetValues() {
    for (int i = 0; i < kCount; ++i) {
        uint32_t value = kFirst + static_cast<uint32_t>(i);
        memcpy(gBlock + static_cast<std::size_t>(i) * 4, &value, 4);
    }
}

/** The four slots the test changes: +5, -3, same, +1. */
void mutateValues() {
    uint32_t value = kFirst + 5;
    memcpy(gBlock, &value, 4);
    value = kFirst + 1 - 3;
    memcpy(gBlock + 4, &value, 4);
    value = kFirst + 3 + 1;
    memcpy(gBlock + 12, &value, 4);
}

uint64_t slotAddress(int index) {
    return static_cast<uint64_t>(reinterpret_cast<uintptr_t>(gBlock))
           + static_cast<uint64_t>(index) * 4u;
}

std::string scanSpec() {
    char spec[512];
    const uint64_t from = slotAddress(0);
    const uint64_t to = from + static_cast<uint64_t>(kCount) * 4u;
    snprintf(spec, sizeof(spec),
             "mode=unknown;type=dword;regions=all;from=%llu;to=%llu;limit=100000",
             static_cast<unsigned long long>(from),
             static_cast<unsigned long long>(to));
    return std::string(spec);
}

/** A fresh scan: the baseline is rebuilt and the values are mutated. */
void freshBaseline(MemoryEngine& engine, const std::string& spec, AccessResult* result) {
    resetValues();
    engine.scanSpec(getpid(), spec, 100000, result);
    mutateValues();
}

} // namespace

int main() {
    MemoryEngine& engine = MemoryEngine::instance();
    AccessResult result;
    const std::size_t blockBytes = 4096;
    gBlock = static_cast<uint8_t*>(mmap(nullptr, blockBytes,
        PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (gBlock == MAP_FAILED) { printf("mmap failed\n"); return 1; }
    memset(gBlock, 0, blockBytes);
    gBase = slotAddress(0);
    (void) gBase;

    const std::string spec = scanSpec();

    std::set<uint64_t> all;
    std::set<uint64_t> changed;
    for (int i = 0; i < kCount; ++i) all.insert(slotAddress(i));
    changed.insert(slotAddress(0));
    changed.insert(slotAddress(1));
    changed.insert(slotAddress(3));

    // = VALUE: the live value is exactly 1005 (slot 0 grew into it, slot 5
    // was born with it).
    {
        freshBaseline(engine, spec, &result);
        const std::vector<ScanHit> refined =
            engine.refineSpec(getpid(), "mode=exact;type=dword;value=1005;limit=100000", &result);
        std::set<uint64_t> wanted;
        wanted.insert(slotAddress(0));
        wanted.insert(slotAddress(5));
        check("refine = value", addressesOf(refined), wanted);
    }
    // != VALUE: everything except the slots that hold 1005.
    {
        freshBaseline(engine, spec, &result);
        const std::vector<ScanHit> refined =
            engine.refineSpec(getpid(), "mode=notEqual;type=dword;value=1005;limit=100000", &result);
        std::set<uint64_t> wanted = all;
        wanted.erase(slotAddress(0));
        wanted.erase(slotAddress(5));
        check("refine != value", addressesOf(refined), wanted);
    }
    // RANGE 1000..1002: only slot 2 still holds 1002.
    {
        freshBaseline(engine, spec, &result);
        const std::vector<ScanHit> refined =
            engine.refineSpec(getpid(), "mode=valueRange;type=dword;min=1000;max=1002;limit=100000", &result);
        std::set<uint64_t> wanted; wanted.insert(slotAddress(2));
        check("refine range", addressesOf(refined), wanted);
    }
    // +5: only slot 0 grew by exactly five.
    {
        freshBaseline(engine, spec, &result);
        const std::vector<ScanHit> refined =
            engine.refineSpec(getpid(), "mode=delta;type=dword;value=5;limit=100000", &result);
        std::set<uint64_t> wanted; wanted.insert(slotAddress(0));
        check("refine +5", addressesOf(refined), wanted);
    }
    // -3: only slot 1 shrank by exactly three.
    {
        freshBaseline(engine, spec, &result);
        const std::vector<ScanHit> refined =
            engine.refineSpec(getpid(), "mode=delta;type=dword;value=-3;limit=100000", &result);
        std::set<uint64_t> wanted; wanted.insert(slotAddress(1));
        check("refine -3", addressesOf(refined), wanted);
    }
    // CHANGED: the three slots that moved.
    {
        freshBaseline(engine, spec, &result);
        const std::vector<ScanHit> refined =
            engine.refineSpec(getpid(), "mode=changed;type=dword;value=0;limit=100000", &result);
        check("refine changed", addressesOf(refined), changed);
    }
    // UNKNOWN MODE: the run is refused and the baseline is kept, so the next
    // refine still answers with the right addresses.
    {
        freshBaseline(engine, spec, &result);
        const std::vector<ScanHit> refused =
            engine.refineSpec(getpid(), "mode=notAFilter;type=dword;value=0;limit=100000", &result);
        const bool refusedOk = refused.empty() && result.status != AccessStatus::Ok;
        printf("%-22s refused=%s message=%s  %s\n", "refine unknown mode",
               refusedOk ? "yes" : "no", result.message.c_str(),
               refusedOk ? "OK" : "FAIL");
        if (!refusedOk) ++failures;
        // The baseline is still there: the next refine really filters it.
        const std::vector<ScanHit> refined =
            engine.refineSpec(getpid(), "mode=changed;type=dword;value=0;limit=100000", &result);
        check("refine after refusal", addressesOf(refined), changed);
    }
    // The baseline follows the survivors: a second CHANGED after the first
    // one finds nothing, because nothing moved since the last refine.
    {
        freshBaseline(engine, spec, &result);
        engine.refineSpec(getpid(), "mode=changed;type=dword;value=0;limit=100000", &result);
        const std::vector<ScanHit> again =
            engine.refineSpec(getpid(), "mode=changed;type=dword;value=0;limit=100000", &result);
        std::set<uint64_t> none;
        check("refine twice changed", addressesOf(again), none);
    }

    printf("== %s ==\n", failures == 0 ? "GG FILTERS OK" : "GG FILTER FAILURES");
    return failures ? 1 : 0;
}
