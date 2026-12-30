#pragma once

#include <atomic>
#include <chrono>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>
#include <sys/types.h>

namespace yinetsu {

struct MapRegion {
    std::uint64_t start = 0;
    std::uint64_t end = 0;
    bool readable = false;
    bool writable = false;
    bool executable = false;
    std::string path;
};

struct ProcessRecord {
    int pid = 0;
    uid_t uid = 0;
    bool sameUid = false;
    bool mapsVisible = false;
    std::string name;
};

enum class AccessStatus : int {
    Ok = 0,
    InvalidPid = 1,
    InvalidAddress = 2,
    InvalidLength = 3,
    PermissionDenied = 4,
    MapsUnavailable = 5,
    ReadFailed = 6,
    WriteFailed = 7,
    NotFound = 8
};

struct AccessResult {
    AccessStatus status = AccessStatus::Ok;
    std::size_t bytesTransferred = 0;
    std::string message;
};

/** Value types supported by the scanner (GameGuardian compatible set). */
enum class ValueType : int {
    Byte = 0,
    Word = 1,
    Dword = 2,
    Qword = 3,
    Float = 4,
    Double = 5,
    Xor = 6,
    Auto = 7
};

/** Region classes used by the region filter. */
enum class RegionFlag : std::uint32_t {
    AppCode = 1u << 0,
    AppData = 1u << 1,
    Anonymous = 1u << 2,
    Heap = 1u << 3,
    Stack = 1u << 4,
    System = 1u << 5,
    Java = 1u << 6,
    Ashmem = 1u << 7
};

constexpr std::uint32_t kRegionAll = 0xFFu;
constexpr std::uint32_t kRegionDefault =
    static_cast<std::uint32_t>(RegionFlag::AppCode) |
    static_cast<std::uint32_t>(RegionFlag::AppData) |
    static_cast<std::uint32_t>(RegionFlag::Anonymous) |
    static_cast<std::uint32_t>(RegionFlag::Heap) |
    static_cast<std::uint32_t>(RegionFlag::Stack) |
    static_cast<std::uint32_t>(RegionFlag::Java) |
    static_cast<std::uint32_t>(RegionFlag::Ashmem);

/** One scanner hit. */
struct ScanHit {
    std::uint64_t address = 0;
    /**
     * The displayed value and type. They are filled lazily: a scan can find
     * 50000 matches and only a small page is ever shown, so formatting every
     * row was pure waste (one snprintf plus two string allocations per hit).
     *
     * width == 0 means "value/type are already final" (AoB, text, pointer and
     * group hits have no plain numeric value to decode).
     */
    std::string value;
    std::string type;
    std::uint8_t bytes[8] = {0, 0, 0, 0, 0, 0, 0, 0};
    std::uint8_t width = 0;
    std::uint8_t typeId = 0;
    std::uint32_t xorKey = 0;
};

/**
 * Fills the value/type strings of a hit when they are still empty.
 * Safe to call more than once: the second call is a no-op.
 */
void formatScanHit(ScanHit* hit);

/**
 * Snapshot entry kept for the refine working set and for revert.
 *
 * bytes    : raw bytes as of the last scan/refine
 * original : raw bytes captured by the FIRST scan (used by REVERT)
 */
struct SnapshotEntry {
    std::uint64_t address = 0;
    std::uint8_t bytes[8] = {0, 0, 0, 0, 0, 0, 0, 0};    // raw bytes as of the last scan/refine
    std::uint8_t original[8] = {0, 0, 0, 0, 0, 0, 0, 0}; // raw bytes captured by the FIRST scan (used by REVERT)
    std::uint32_t xorKey = 0;                             // xor key active when the entry was captured
    std::uint8_t width = 4;
    std::uint8_t type = static_cast<std::uint8_t>(ValueType::Dword);
};

class MemoryEngine {
public:
    static MemoryEngine& instance();

    std::vector<MapRegion> readMaps(int pid, AccessResult* result = nullptr) const;
    /**
     * Same as readMaps but served from a short lived cache. The editor reads
     * a block of memory on every tap and the process list touches every
     * process: parsing /proc/<pid>/maps again for each of those calls was
     * the "the editor takes forever" part of the UI.
     */
    std::vector<MapRegion> readMapsCached(int pid, AccessResult* result = nullptr) const;
    std::vector<ProcessRecord> listProcesses() const;
    AccessResult probeProcess(int pid, std::string* detail = nullptr) const;
    AccessResult readMemory(int pid, std::uint64_t address, std::size_t length,
                            std::vector<std::uint8_t>* output) const;
    AccessResult writeMemory(int pid, std::uint64_t address,
                             const std::vector<std::uint8_t>& input) const;
    AccessResult selfTest(std::string* detail = nullptr) const;
    std::string buildInfo() const;

    /** Scans every readable/writable mapping of a process for a little-endian value. */
    std::vector<std::uint64_t> scanValue(int pid, std::uint64_t value, std::size_t width,
                                         std::size_t limit, AccessResult* result = nullptr) const;

    /** Bytes read by the last scan, so the Guardian app can report the real work. */
    std::size_t scannedBytes() const {
        std::lock_guard<std::mutex> lock(stateMutex);
        return lastScanBytes;
    }

    /* ------------------------------------------------------------------ v2 */

    /**
     * Main scanner entry point. The spec is a ';' separated key=value list:
     *   mode=exact|range|group|unknown|aob|text|addr|pointer
     *   type=byte|word|dword|qword|float|double|xor|auto
     *   value=, min=, max=, outside=, values=, groupSize=, ordered=, pattern=,
     *   text=, encoding=, address=, mask=, targets=, maxOffset=, width=,
     *   regions=, xor=, maxResults=, baseline=
     *
     * 'limit' is the maximum number of rows returned to the caller, while
     * 'maxResults' caps how many matches are stored internally (default 50000).
     * maxResults=0 removes the storage cap; it does not increase the page size.
     * Every scan/refine reads cold pages and has no wall-clock or large-region
     * cutoff. No Limit also removes the unknown/refine baseline ceiling.
     */
    std::vector<ScanHit> scanSpec(int pid, const std::string& spec, std::size_t limit,
                                  AccessResult* result = nullptr);

    /** Refines the value baseline kept by the last exact/range/unknown scan. */
    std::vector<ScanHit> refineSpec(int pid, const std::string& spec, AccessResult* result = nullptr);

    /** Edits: op=write|editAll|fill|revert. Returns "OK|count" or "ERR|message". */
    std::string editSpec(int pid, const std::string& spec);

    /** Memory block operations: op=fillMem|copyMem|dump|mem. */
    std::string blockSpec(int pid, const std::string& spec);

    /** Time control: op=speed|speedGet|timeJump|clockFreeze. */
    std::string timeSpec(const std::string& spec);

    /** Results of the last scan, used by the Guardian app for paging. */
    std::vector<ScanHit> lastResults() const {
        std::lock_guard<std::mutex> lock(stateMutex);
        return results;
    }

    /** Snapshot size (refine working set kept in memory). */
    std::size_t snapshotSize() const {
        std::lock_guard<std::mutex> lock(stateMutex);
        return snapshot.size();
    }

    /** Legacy telemetry: always zero because full coverage skips no cold pages. */
    std::size_t coldBytesSkipped() const {
        return liveColdBytes.load(std::memory_order_relaxed);
    }

    /** File-backed bytes that were really walked by the last scan (5.4.3). */
    std::size_t fileBytesWalked() const {
        return liveFileBytes.load(std::memory_order_relaxed);
    }

    /** Adds to the cold page telemetry of the running scan (5.4.3). */
    void addColdBytes(std::size_t bytes) {
        liveColdBytes.fetch_add(bytes, std::memory_order_relaxed);
    }

    /** Adds to the file byte telemetry of the running scan (5.4.3). */
    void addFileBytes(std::size_t bytes) {
        liveFileBytes.fetch_add(bytes, std::memory_order_relaxed);
    }

    /** Full number of matches stored by the last scan/refine (not the rows returned). */
    std::size_t resultCount() const {
        std::lock_guard<std::mutex> lock(stateMutex);
        return lastResultCount;
    }

    /**
     * The number of matches of EVERY data type after the last scan (5.4.16).
     *
     * <p>An AUTO search looks for the value in six widths at once and the
     * byte width produces a match for every byte that equals the low byte of
     * the value. The breakdown tells the user which width really holds the
     * value they are after: "byte 781 / dword 1" means the DWORD is the one
     * to refine.</p>
     *
     * <p>The string is "byte=12,dword=1,float=0,..." — the types that found
     * nothing are left out.</p>
     */
    std::string typeBreakdown() const {
        std::lock_guard<std::mutex> lock(stateMutex);
        return lastTypeBreakdownValue;
    }

    /**
     * Telemetry of the last scan or refine.
     *
     * The Guardian app shows these numbers and writes them to the log, so a
     * slow run can be told apart from a slow phone: "direct" means the engine
     * walked the memory in process, "process_vm" means it went through the
     * kernel for every block.
     */
    double lastScanMillis() const {
        std::lock_guard<std::mutex> lock(stateMutex);
        return lastScanMillisValue;
    }

    std::string lastScanPath() const {
        std::lock_guard<std::mutex> lock(stateMutex);
        return lastScanPathValue;
    }

    std::size_t lastScanWorkers() const {
        std::lock_guard<std::mutex> lock(stateMutex);
        return lastScanWorkersValue;
    }

    /* ------------------------------------------------------- live scan feed */

    /** Snapshot of the running scan, used to stream rows while it works. */
    struct ScanProgress {
        std::size_t rows = 0;     // rows currently available in the live buffer
        std::size_t total = 0;    // matches found so far (whole result set)
        std::size_t bytes = 0;    // bytes walked so far
        bool done = false;
        std::string error;
        /* --- telemetry: this is what makes a slow scan explainable --- */
        double elapsedMs = 0.0;   // wall clock time of the run
        std::size_t workers = 0;  // threads that walked the memory
        std::string path;         // "direct" (in process) or "process_vm" (syscall)
        /* --- 5.4.3: the cold page telemetry --- */
        std::size_t coldBytesSkipped = 0; // file-backed bytes that were NOT read (cold pages)
        std::size_t fileBytesWalked = 0;  // file-backed bytes that were really walked
    };

    /** Progress of the scan that is running right now. */
    ScanProgress scanProgress() const;

    /**
     * Appends a hit to the live feed of the running scan. The feed is what
     * makes the results appear WHILE the scan is still walking the memory.
     */
    void publishLiveHit(const ScanHit& hit);

    /**
     * Appends a BATCH of hits to the live feed with ONE lock.
     *
     * The live feed is a preview, so it never needed a lock per hit. Fifty
     * thousand hits took fifty thousand locks and the eight scan workers
     * fought over that one mutex.
     */
    void publishLiveHits(const ScanHit* hits, std::size_t count);

    /** Empties the live feed (called before every scan). */
    void resetLiveFeed();

    /** Requests cooperative cancellation of the running scan/refine. */
    void cancelScan() { cancelRequested.store(true, std::memory_order_relaxed); }
    bool scanCancellationRequested() const {
        return cancelRequested.load(std::memory_order_relaxed);
    }

    /** Clears both paged results and the native refine baseline. */
    void clearResults();

    /**
     * Rows found by the running scan, starting at 'offset'. The rows are
     * formatted on demand, so only the rows that really travel over the wire
     * pay for the string formatting.
     */
    std::vector<ScanHit> liveRows(std::size_t offset, std::size_t max) const;

    /**
     * A page of the FULL result set of the last scan or refine.
     *
     * The wire only carries one page (the panel draws 60 rows), but the engine
     * keeps every match. Without this the user saw a result that "disappeared"
     * after a refine: it was simply outside the first page. The panel asks for
     * the next page when the user wants to see more.
     */
    std::vector<ScanHit> resultRows(std::size_t offset, std::size_t count) const;

    /**
     * The message of the last scan or refine.
     *
     * It carries the telemetry of the run (the phase times, the number of dead
     * and cold addresses), so a slow run can be told apart from a slow phone
     * without guessing.
     */
    std::string lastMessage() const;

private:
    MemoryEngine() = default;
    mutable std::mutex stateMutex;
    mutable std::size_t lastScanBytes = 0;
    mutable std::size_t lastResultCount = 0;
    /** The per-type breakdown of the last scan (5.4.16). */
    mutable std::string lastTypeBreakdownValue;
    /* Telemetry of the last run: milliseconds, read path and worker count. */
    mutable double lastScanMillisValue = 0.0;
    mutable std::string lastScanPathValue;
    mutable std::size_t lastScanWorkersValue = 0;
    /* The message of the last run: the telemetry of the scan or the refine. */
    mutable std::string lastMessageValue;
    std::vector<ScanHit> results;
    std::vector<SnapshotEntry> snapshot;
    /* Result storage selected by the scan that owns the current snapshot.
     * Refine inherits it, so No Limit cannot hit the retired 1M ceiling. */
    std::size_t activeResultLimit = 50000;

    /* Live feed of the running scan (progressive results). */
    mutable std::mutex liveMutex;
    mutable std::vector<ScanHit> liveHits;
    mutable std::size_t liveTotal = 0;
    mutable std::atomic<std::size_t> liveBytes{0};
    /* 5.4.3: the cold page telemetry of the running scan. */
    mutable std::atomic<std::size_t> liveColdBytes{0};
    mutable std::atomic<std::size_t> liveFileBytes{0};
    mutable bool liveDone = true;
    mutable std::string liveError;
    std::atomic<bool> cancelRequested{false};

    /* Short lived /proc/<pid>/maps cache. */
    mutable std::mutex mapsMutex;
    mutable int mapsPid = 0;
    mutable std::chrono::steady_clock::time_point mapsStamp;
    mutable std::vector<MapRegion> mapsCache;

    bool rangeAllowed(const std::vector<MapRegion>& maps, std::uint64_t address,
                      std::size_t length, bool forWrite, std::string* reason) const;
};

/* -------------------------------------------------------------- spec utils */

ValueType parseValueType(const std::string& text, bool* ok = nullptr);
std::size_t valueTypeWidth(ValueType type);
std::string valueTypeName(ValueType type);
/** Short class name of a mapping: ca, da, an, he, st, sy, js, as. */
std::string regionClassName(const MapRegion& region);
std::uint32_t parseRegionMask(const std::string& text);

/**
 * True when a mapping is backed by a FILE (5.4.3).
 *
 * The APK, its .so libraries, its .dex/.oat images and its extracted
 * resources are mapped from the flash. Touching a cold page of such a mapping
 * raises a major page fault and pulls the page from the storage one page at a
 * time, without readahead: that is what turned a scan into a 65 second walk.
 *
 * A mapping is file-backed when it has a path that is not a pseudo mapping:
 * the path is not empty, it does not start with '[' (anonymous, heap, stack,
 * ART spaces) and it is not a memfd or an ashmem mapping (those live in RAM).
 */
bool isFileBacked(const MapRegion& region);

} // namespace yinetsu
