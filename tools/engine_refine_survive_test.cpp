// Host side test for the REFINE SURVIVORS.
//
// The user complaint that started this test:
//   "pag nag refine na wawala yung address saka lang ulit babalik"
// The addresses that MUST survive a refine disappeared from the list, and
// they only came back with the next refine. That is the signature of a
// broken baseline: when the stored "before" bytes are wrong, a DOWN refine
// drops everything (nothing is smaller than the fake baseline) while a
// CHANGED refine keeps everything (the current bytes differ from the fake
// baseline), so the address "comes back".
//
// This test walks the exact cycle of the app:
//   1. unknown scan  -> the baseline is built
//   2. the values change in the process (some down, some up, some equal)
//   3. refine decreased / increased / changed / unchanged
//   4. the survivors MUST be exactly the addresses that changed that way
//
// Build:
//   g++ -std=c++17 -O2 -pthread -fno-stack-protector -I app/src/main/cpp \
//       -o /tmp/survive tools/engine_refine_survive_test.cpp app/src/main/cpp/native_engine.cpp \
//       /tmp/time_hooks_stub.cpp
#include "native_engine.h"
#include <cstdio>
#include <cstring>
#include <unistd.h>
#include <sys/mman.h>
#include <set>
using namespace yinetsu;

static int failures = 0;

static std::set<uint64_t> addressesOf(const std::vector<ScanHit>& hits) {
    std::set<uint64_t> out;
    for (const ScanHit& hit : hits) out.insert(hit.address);
    return out;
}

static void check(const char* label, const std::set<uint64_t>& got,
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

int main() {
    MemoryEngine& engine = MemoryEngine::instance();
    AccessResult result;
    const int pid = getpid();

    const std::size_t kBlock = 1u << 20;
    uint8_t* block = static_cast<uint8_t*>(mmap(nullptr, kBlock,
        PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
    if (block == MAP_FAILED) { printf("mmap failed\n"); return 1; }
    memset(block, 0, kBlock);

    const int kCount = 900;
    const std::size_t kBase = 0x4000;
    for (int i = 0; i < kCount; ++i) {
        uint32_t value = static_cast<uint32_t>(0x1000 + i);
        memcpy(block + kBase + static_cast<std::size_t>(i) * 4, &value, 4);
    }

    // The scan covers ONLY the slots with the test values, so the baseline
    // holds exactly them: every survivor can be counted.
    const uint64_t from = static_cast<uint64_t>(reinterpret_cast<uintptr_t>(block + kBase));
    const uint64_t to = from + static_cast<uint64_t>(kCount) * 4;

    char spec[512];
    snprintf(spec, sizeof(spec),
             "mode=unknown;type=dword;regions=all;from=%llu;to=%llu;limit=100000",
             static_cast<unsigned long long>(from), static_cast<unsigned long long>(to));
    const std::vector<ScanHit> scanned = engine.scanSpec(pid, spec, 100000, &result);
    printf("scan        : status=%d hits=%zu message=%s\n",
           static_cast<int>(result.status), scanned.size(), result.message.c_str());
    if (scanned.size() < static_cast<std::size_t>(kCount)) {
        printf("scan        : FAIL the baseline does not hold every value\n");
        ++failures;
    }

    // The game changes the values: every third one goes down, every third one
    // goes up, the rest stays the same.
    std::set<uint64_t> down;
    std::set<uint64_t> up;
    std::set<uint64_t> same;
    for (int i = 0; i < kCount; ++i) {
        uint8_t* slot = block + kBase + static_cast<std::size_t>(i) * 4;
        uint32_t value = 0;
        memcpy(&value, slot, 4);
        if (i % 3 == 0) {
            value -= 1;
            down.insert(static_cast<uint64_t>(reinterpret_cast<uintptr_t>(slot)));
        } else if (i % 3 == 1) {
            value += 1;
            up.insert(static_cast<uint64_t>(reinterpret_cast<uintptr_t>(slot)));
        } else {
            same.insert(static_cast<uint64_t>(reinterpret_cast<uintptr_t>(slot)));
        }
        memcpy(slot, &value, 4);
    }

    {
        const std::vector<ScanHit> refined =
            engine.refineSpec(pid, "mode=decreased;type=dword;value=0;limit=100000", &result);
        check("refine decreased", addressesOf(refined), down);
    }
    {
        // The baseline is now the survivors of the last refine, so the test
        // rebuilds it with a fresh scan for every mode.
        engine.scanSpec(pid, spec, 100000, &result);
        for (int i = 0; i < kCount; ++i) {
            uint8_t* slot = block + kBase + static_cast<std::size_t>(i) * 4;
            uint32_t value = 0;
            memcpy(&value, slot, 4);
            if (i % 3 == 0) value -= 1;
            else if (i % 3 == 1) value += 1;
            memcpy(slot, &value, 4);
        }
        const std::vector<ScanHit> refined =
            engine.refineSpec(pid, "mode=increased;type=dword;value=0;limit=100000", &result);
        check("refine increased", addressesOf(refined), up);
    }
    {
        engine.scanSpec(pid, spec, 100000, &result);
        for (int i = 0; i < kCount; ++i) {
            uint8_t* slot = block + kBase + static_cast<std::size_t>(i) * 4;
            uint32_t value = 0;
            memcpy(&value, slot, 4);
            if (i % 3 == 0) value -= 1;
            else if (i % 3 == 1) value += 1;
            memcpy(slot, &value, 4);
        }
        std::set<uint64_t> changed = down;
        changed.insert(up.begin(), up.end());
        const std::vector<ScanHit> refined =
            engine.refineSpec(pid, "mode=changed;type=dword;value=0;limit=100000", &result);
        check("refine changed", addressesOf(refined), changed);
    }
    {
        // A fresh scan and NO change at all: every baseline entry is still
        // the same, so every one of them survives.
        engine.scanSpec(pid, spec, 100000, &result);
        const std::vector<ScanHit> refined =
            engine.refineSpec(pid, "mode=unchanged;type=dword;value=0;limit=100000", &result);
        std::set<uint64_t> all;
        for (int i = 0; i < kCount; ++i) {
            all.insert(static_cast<uint64_t>(reinterpret_cast<uintptr_t>(
                block + kBase + static_cast<std::size_t>(i) * 4)));
        }
        check("refine unchanged", addressesOf(refined), all);
    }

    printf("== %s ==\n", failures == 0 ? "SURVIVORS OK" : "SURVIVOR FAILURES");
    return failures ? 1 : 0;
}
