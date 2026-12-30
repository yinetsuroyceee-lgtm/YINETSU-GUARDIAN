// Host side smoke test for the Yinetsu memory engine.
//
// It runs the exact same native_engine.cpp that ships inside the target APK,
// but against this process, so the scan / refine / write logic can be verified
// without an Android device. The engine only uses /proc/<pid>/maps and
// process_vm_readv / process_vm_writev, both of which work on a self target.
#include "native_engine.h"

#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include <unistd.h>
#include <sys/mman.h>

namespace {
std::uint32_t g_target = 0x12345678u;
std::uint32_t g_second = 0x0BADF00Du;
std::uint32_t g_third = 0x0C0FFEE0u;

bool containsAddress(const std::vector<yinetsu::ScanHit>& hits, const void* address) {
    const std::uint64_t wanted = static_cast<std::uint64_t>(reinterpret_cast<std::uintptr_t>(address));
    for (const yinetsu::ScanHit& hit : hits) {
        if (hit.address == wanted) return true;
    }
    return false;
}
} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    yinetsu::AccessResult result;
    const int pid = static_cast<int>(getpid());
    int failures = 0;

    std::printf("== yinetsu engine smoke test (pid %d) ==\n", pid);

    /* 1. exact scan finds the known dword */
    std::vector<yinetsu::ScanHit> exact = engine.scanSpec(
            pid, "mode=exact;type=dword;value=305419896;regions=all;limit=4096", 4096, &result);
    const bool exactFound = containsAddress(exact, &g_target);
    std::printf("exact      : status=%d hits=%zu bytes=%zu target=%s\n",
                static_cast<int>(result.status), exact.size(), result.bytesTransferred,
                exactFound ? "FOUND" : "MISSING");
    if (!exactFound) ++failures;

    /* 2. exact scan with a float value keeps the float precision */
    float marker = 3.14159265f;
    std::vector<yinetsu::ScanHit> floats = engine.scanSpec(
            pid, "mode=exact;type=float;value=3.14159265;regions=all;limit=4096", 4096, &result);
    const bool floatFound = containsAddress(floats, &marker);
    std::printf("float      : status=%d hits=%zu target=%s\n",
                static_cast<int>(result.status), floats.size(), floatFound ? "FOUND" : "MISSING");
    if (!floatFound) ++failures;

    /* 3. the maps parser must produce real ranges, not 18 exabyte regions */
    std::vector<yinetsu::MapRegion> maps = engine.readMaps(pid, &result);
    bool mapsSane = !maps.empty();
    bool targetMapped = false;
    const std::uint64_t targetAddress = static_cast<std::uint64_t>(
            reinterpret_cast<std::uintptr_t>(&g_target));
    for (const yinetsu::MapRegion& region : maps) {
        if (region.end <= region.start) mapsSane = false;
        if (region.end - region.start > (4ull * 1024ull * 1024ull * 1024ull)) mapsSane = false;
        if (targetAddress >= region.start && targetAddress < region.end) targetMapped = true;
    }
    std::printf("maps       : regions=%zu sane=%s target_mapped=%s\n",
                maps.size(), mapsSane ? "YES" : "NO", targetMapped ? "YES" : "NO");
    if (!mapsSane || !targetMapped) ++failures;

    /* 4. unknown scan walks one slot per dword, not one hit per byte */
    char unknownSpec[192];
    const std::uint64_t windowStart = targetAddress & ~static_cast<std::uint64_t>(0xfff);
    std::snprintf(unknownSpec, sizeof(unknownSpec),
                  "mode=unknown;type=dword;regions=all;from=0x%llx;to=0x%llx;limit=100000",
                  static_cast<unsigned long long>(windowStart),
                  static_cast<unsigned long long>(windowStart + 0x1000));
    std::vector<yinetsu::ScanHit> unknown = engine.scanSpec(
            pid, unknownSpec, 100000, &result);
    bool aligned = unknown.size() > 1;
    for (std::size_t index = 1; index < unknown.size(); ++index) {
        const std::uint64_t gap = unknown[index].address - unknown[index - 1].address;
        if (gap % 4 != 0) { aligned = false; break; }
    }
    std::printf("unknown    : status=%d hits=%zu aligned=%s\n",
                static_cast<int>(result.status), unknown.size(), aligned ? "YES" : "NO");
    if (unknown.empty() || !aligned) ++failures;

    /* 4. refine keeps only the slots that changed */
    g_target = 0x87654321u;
    std::vector<yinetsu::ScanHit> refined = engine.refineSpec(
            pid, "mode=changed;type=dword;value=0", &result);
    const bool refineFound = containsAddress(refined, &g_target);
    std::printf("refine     : status=%d survivors=%zu target=%s msg=%s\n",
                static_cast<int>(result.status), refined.size(),
                refineFound ? "FOUND" : "MISSING", result.message.c_str());
    if (!refineFound) ++failures;

    /* 5. an EXACT scan keeps a value baseline, so refine works after it too.
       The scan is windowed to the marker page: REVERT writes the captured
       bytes back, so an unscoped scan would restore random heap/stack
       copies of the same constant and smash the host process. */
    g_target = 0x12345678u;
    g_third = 0x0C0FFEE0u;
    const std::uint64_t markerAddress = static_cast<std::uint64_t>(
            reinterpret_cast<std::uintptr_t>(&g_third));
    const std::uint64_t markerWindow = markerAddress & ~static_cast<std::uint64_t>(0xfff);
    char exactSpec[256];
    std::snprintf(exactSpec, sizeof(exactSpec),
                  "mode=exact;type=dword;value=202374880;regions=all;"
                  "from=0x%llx;to=0x%llx;limit=64;maxResults=1000",
                  static_cast<unsigned long long>(markerWindow),
                  static_cast<unsigned long long>(markerWindow + 0x1000));
    std::vector<yinetsu::ScanHit> exactBaseline = engine.scanSpec(pid, exactSpec, 64, &result);
    const bool baselineFound = containsAddress(exactBaseline, &g_third);
    std::printf("baseline   : status=%d hits=%zu stored=%zu target=%s\n",
                static_cast<int>(result.status), exactBaseline.size(), engine.resultCount(),
                baselineFound ? "FOUND" : "MISSING");
    if (!baselineFound) ++failures;

    /* 6. refine after an exact scan: only the changed address survives */
    g_third = 0x0C0FFEE1u;
    std::vector<yinetsu::ScanHit> exactRefined = engine.refineSpec(
            pid, "mode=changed;type=dword;value=0", &result);
    const bool exactRefineFound = containsAddress(exactRefined, &g_third);
    std::printf("exact ref  : status=%d survivors=%zu target=%s msg=%s\n",
                static_cast<int>(result.status), exactRefined.size(),
                exactRefineFound ? "FOUND" : "MISSING", result.message.c_str());
    if (!exactRefineFound) ++failures;

    /* 7. revert restores the value captured by the FIRST scan */
    const std::string revert = engine.editSpec(pid, "op=revert;");
    const bool revertRestored = g_third == 0x0C0FFEE0u;
    std::printf("revert     : %s restored=%s\n", revert.c_str(),
                revertRestored ? "YES" : "NO");
    if (!revertRestored) ++failures;

    /* 8. the GG "next value" filter: keep the address that now holds the value */
    engine.scanSpec(pid, exactSpec, 64, &result);
    g_third = 0x0C0FFEE1u;
    std::vector<yinetsu::ScanHit> nextValue = engine.refineSpec(
            pid, "mode=exact;type=dword;value=202374881", &result);
    const bool nextValueFound = containsAddress(nextValue, &g_third);
    std::printf("next value : status=%d survivors=%zu target=%s\n",
                static_cast<int>(result.status), nextValue.size(),
                nextValueFound ? "FOUND" : "MISSING");
    if (!nextValueFound) ++failures;

    /* 9. refine without a baseline is an explicit error, not a silent success */
    engine.scanSpec(pid, "mode=aob;pattern=00 00 00 00 00 00 00 00;regions=all;limit=16",
                    16, &result);
    std::vector<yinetsu::ScanHit> noSnapshot = engine.refineSpec(
            pid, "mode=changed;type=dword;value=0", &result);
    std::printf("no baseline: status=%d (expect %d) msg=%s\n",
                static_cast<int>(result.status),
                static_cast<int>(yinetsu::AccessStatus::NotFound), result.message.c_str());
    if (result.status != yinetsu::AccessStatus::NotFound) ++failures;

    /* 10. a value that straddles the 1 MB chunk border must still be found.
       The scanner reads the memory in 1 MB chunks, so a match that starts in
       the last bytes of a chunk was lost before the overlap was fixed. */
    {
        const std::size_t kWindowBytes = 4ull << 20;
        void* block = mmap(nullptr, kWindowBytes, PROT_READ | PROT_WRITE,
                           MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (block == MAP_FAILED) {
            std::printf("boundary   : mmap failed\n");
            ++failures;
        } else {
            std::memset(block, 0, kWindowBytes);
            const std::uint32_t boundaryMarker = 0xAABBCCDDu;
            const std::size_t offsets[3] = {(1ull << 20) - 4, (2ull << 20) - 4, (3ull << 20) + 128};
            for (std::size_t index = 0; index < 3; ++index) {
                std::memcpy(static_cast<std::uint8_t*>(block) + offsets[index],
                            &boundaryMarker, sizeof(boundaryMarker));
            }
            const std::uint64_t from = static_cast<std::uint64_t>(
                    reinterpret_cast<std::uintptr_t>(block));
            char boundarySpec[256];
            std::snprintf(boundarySpec, sizeof(boundarySpec),
                          "mode=exact;type=dword;value=%u;regions=all;"
                          "from=0x%llx;to=0x%llx;limit=64;maxResults=1000",
                          static_cast<unsigned int>(boundaryMarker),
                          static_cast<unsigned long long>(from),
                          static_cast<unsigned long long>(from + kWindowBytes));
            std::vector<yinetsu::ScanHit> boundary = engine.scanSpec(pid, boundarySpec, 64, &result);
            bool boundaryOk = true;
            for (std::size_t index = 0; index < 3; ++index) {
                if (!containsAddress(boundary, static_cast<std::uint8_t*>(block) + offsets[index])) {
                    boundaryOk = false;
                }
            }
            std::printf("boundary   : status=%d hits=%zu chunk_border=%s\n",
                        static_cast<int>(result.status), boundary.size(),
                        boundaryOk ? "FOUND" : "MISSING");
            if (!boundaryOk) ++failures;
            munmap(block, kWindowBytes);
        }
    }

    /* 6. write lands and is verified by a read-back */
    std::vector<std::uint8_t> payload;
    payload.push_back(0xEF); payload.push_back(0xBE);
    payload.push_back(0xAD); payload.push_back(0xDE);
    const yinetsu::AccessResult write = engine.writeMemory(
            pid, static_cast<std::uint64_t>(reinterpret_cast<std::uintptr_t>(&g_second)), payload);
    const bool landed = g_second == 0xDEADBEEFu;
    std::printf("write      : status=%d msg=%s landed=%s\n",
                static_cast<int>(write.status), write.message.c_str(), landed ? "YES" : "NO");
    if (write.status != yinetsu::AccessStatus::Ok || !landed) ++failures;

    /* 7. writing outside a mapped range is refused */
    const yinetsu::AccessResult refused = engine.writeMemory(
            pid, 0x10u, payload);
    std::printf("bad write  : status=%d (expect %d) msg=%s\n",
                static_cast<int>(refused.status),
                static_cast<int>(yinetsu::AccessStatus::InvalidAddress), refused.message.c_str());
    if (refused.status == yinetsu::AccessStatus::Ok) ++failures;

    /* 8. the telemetry has to count the walked bytes.
       The direct path (the agent lives inside the target) walks the memory in
       place, so it has to count the bytes itself. Without that the app
       showed "0 B SCANNED" and no MB/s after a fast scan. */
    {
        engine.scanSpec(pid, "mode=exact;type=dword;value=305419896;regions=all;limit=4096",
                        4096, &result);
        const std::size_t walked = engine.scannedBytes();
        const yinetsu::MemoryEngine::ScanProgress progress = engine.scanProgress();
        std::printf("telemetry  : bytes=%zu workers=%zu path=%s\n",
                    walked, progress.workers, progress.path.c_str());
        if (walked == 0) ++failures;
        if (progress.workers < 1) ++failures;
        if (progress.path != "direct") ++failures;
    }

    /* 11. EDIT ALL writes EVERY result with the type it was found with.
       The old code wrote every result with the type of the panel, so an
       AUTO scan (byte, word, dword, qword, float and double mixed) wrote a
       DWORD pattern on a BYTE address and smashed the bytes behind it. */
    {
        const std::size_t kEditWindow = 1ull << 20;
        void* block = mmap(nullptr, kEditWindow, PROT_READ | PROT_WRITE,
                           MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (block == MAP_FAILED) {
            std::printf("edit all  : mmap failed\n");
            ++failures;
        } else {
            std::memset(block, 0, kEditWindow);
            // A byte result, a word result and a dword result, side by side.
            const std::uint8_t byteValue = 0x2A;
            const std::uint16_t wordValue = 0xBEEF;
            const std::uint32_t dwordValue = 0xDEADBEEF;
            std::uint8_t* byteSlot = static_cast<std::uint8_t*>(block) + 0x100;
            std::uint8_t* wordSlot = static_cast<std::uint8_t*>(block) + 0x200;
            std::uint8_t* dwordSlot = static_cast<std::uint8_t*>(block) + 0x300;
            std::memcpy(byteSlot, &byteValue, 1);
            std::memcpy(wordSlot, &wordValue, 2);
            std::memcpy(dwordSlot, &dwordValue, 4);
            // A guard byte behind the byte result: it must survive.
            const std::uint8_t guard = 0x77;
            std::memcpy(byteSlot + 1, &guard, 1);

            const std::uint64_t from = reinterpret_cast<std::uint64_t>(block);
            char editSpec[256];
            std::snprintf(editSpec, sizeof(editSpec),
                          "mode=exact;type=auto;value=42;regions=all;"
                          "from=0x%llx;to=0x%llx;limit=64;maxResults=1000",
                          (unsigned long long)from,
                          (unsigned long long)(from + kEditWindow));
            engine.scanSpec(pid, editSpec, 64, &result);
            // The scan finds the byte 42 at the byte slot AND inside the word
            // and the dword, so the result set mixes the widths.
            const std::string editAll = engine.editSpec(pid, "op=editAll;type=auto;value=99;");
            const bool byteOk = byteSlot[0] == 99;
            const bool guardOk = byteSlot[1] == guard;
            std::printf("edit all  : %s byte=%s guard=%s\n", editAll.c_str(),
                        byteOk ? "WRITTEN" : "MISSING",
                        guardOk ? "INTACT" : "SMASHED");
            if (!byteOk || !guardOk) ++failures;

            /* The count is the number of addresses that were really written. */
            const bool counted = editAll.rfind("OK|", 0) == 0 &&
                                 editAll.find("|0") == std::string::npos;
            std::printf("edit count: %s\n", counted ? "OK" : "BAD");
            if (!counted) ++failures;
            munmap(block, kEditWindow);
        }
    }

    /* 12. a NEGATIVE value is searched as a signed value. The old code
       parsed it with strtoull, which wrapped it, so "-5" found nothing. */
    {
        const std::size_t kNegativeWindow = 1ull << 20;
        void* block = mmap(nullptr, kNegativeWindow, PROT_READ | PROT_WRITE,
                           MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (block == MAP_FAILED) {
            std::printf("negative  : mmap failed\n");
            ++failures;
        } else {
            std::memset(block, 0, kNegativeWindow);
            const std::int32_t negative = -5;
            std::memcpy(static_cast<std::uint8_t*>(block) + 0x100, &negative, 4);
            const std::uint64_t from = reinterpret_cast<std::uint64_t>(block);
            char negativeSpec[256];
            std::snprintf(negativeSpec, sizeof(negativeSpec),
                          "mode=exact;type=dword;value=-5;regions=all;"
                          "from=0x%llx;to=0x%llx;limit=64;maxResults=1000",
                          (unsigned long long)from,
                          (unsigned long long)(from + kNegativeWindow));
            std::vector<yinetsu::ScanHit> negatives = engine.scanSpec(pid, negativeSpec, 64, &result);
            const bool negativeFound = containsAddress(negatives,
                    static_cast<std::uint8_t*>(block) + 0x100);
            std::printf("negative  : status=%d hits=%zu target=%s\n",
                        static_cast<int>(result.status), negatives.size(),
                        negativeFound ? "FOUND" : "MISSING");
            if (!negativeFound) ++failures;
            munmap(block, kNegativeWindow);
        }
    }

    /* 13. one dead address must not kill a whole batch of writes.
       process_vm_writev fails AS A UNIT when one of its remote addresses is
       not writable any more, and the game unmaps memory while it runs. The
       old code threw the whole batch away, so a single dead address killed
       1023 good writes: "edit all" changed nothing in the game.

       The results are one per page, so the dead page lands INSIDE a batch
       together with live pages: the batch dies as a unit and every live
       address in it is lost with it. */
    {
        const std::size_t kPages = 64;
        const std::size_t kPageSize = 4096;
        void* block = mmap(nullptr, kPages * kPageSize, PROT_READ | PROT_WRITE,
                           MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (block == MAP_FAILED) {
            std::printf("dead addr : mmap failed\n");
            ++failures;
        } else {
            const std::uint32_t wanted = 0x11223344;
            // One result at the start of every page.
            for (std::size_t page = 0; page < kPages; ++page) {
                std::memcpy(static_cast<std::uint8_t*>(block) + page * kPageSize,
                            &wanted, sizeof(wanted));
            }
            const std::uint64_t from = reinterpret_cast<std::uint64_t>(block);
            char scanSpec[320];
            std::snprintf(scanSpec, sizeof(scanSpec),
                          "mode=exact;type=dword;value=%u;regions=all;"
                          "from=0x%llx;to=0x%llx;limit=64;maxResults=1000",
                          static_cast<unsigned int>(wanted),
                          (unsigned long long)from,
                          (unsigned long long)(from + kPages * kPageSize));
            engine.scanSpec(pid, scanSpec, 64, &result);
            const std::size_t found = engine.resultCount();
            // Unmap page 1: it is INSIDE the first batch of 1024 addresses.
            munmap(static_cast<std::uint8_t*>(block) + kPageSize, kPageSize);
            const std::string reply = engine.editSpec(pid, "op=editAll;type=dword;value=170;");
            long written = -1;
            if (reply.rfind("OK|", 0) == 0) {
                written = std::strtol(reply.c_str() + 3, nullptr, 10);
            }
            // Every page but the dead one has to be written.
            const bool complete = written >= static_cast<long>(kPages) - 1;
            std::printf("dead addr : %s  (%s, found=%zu, wrote=%ld of %zu)\n",
                        complete ? "BATCH SURVIVED" : "BATCH LOST",
                        reply.c_str(), found, written, kPages);
            if (!complete) ++failures;
            munmap(block, kPages * kPageSize);
        }
    }

    std::printf("== %s ==\n", failures == 0 ? "ALL CHECKS PASSED" : "CHECKS FAILED");
    return failures == 0 ? 0 : 1;
}
