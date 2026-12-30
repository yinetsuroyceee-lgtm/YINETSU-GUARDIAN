#include <jni.h>

#include "native_engine.h"

#include <algorithm>
#include <cstdint>
#include <exception>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>
#include <unistd.h>

namespace {

std::string processSnapshot(const yinetsu::ProcessRecord& record) {
    std::ostringstream stream;
    stream << record.pid << '\t' << record.uid << '\t' << (record.sameUid ? 1 : 0) << '\t'
           << (record.mapsVisible ? 1 : 0) << '\t' << record.name;
    return stream.str();
}

/** Last native failure, so Java never has to guess why a call returned null. */
std::mutex g_errorMutex;
std::string g_lastError;

void recordError(const std::string& message) {
    std::lock_guard<std::mutex> lock(g_errorMutex);
    g_lastError = message;
}

std::string takeLastError() {
    std::lock_guard<std::mutex> lock(g_errorMutex);
    return g_lastError;
}

/**
 * A native exception must never reach the JNI boundary.
 *
 * An exception that leaves a JNI function is undefined behaviour: the runtime
 * calls std::terminate and the whole TARGET PROCESS dies with SIGABRT. That
 * is exactly what happened when the clock hook failed and
 * std::chrono::steady_clock::now() threw inside the engine.
 *
 * Every engine call is therefore wrapped: a failure becomes a normal error
 * response and the target keeps running.
 */
#define YINETSU_NATIVE_GUARD_BEGIN try {
#define YINETSU_NATIVE_GUARD_END(fallback)                        \
    } catch (const std::exception& error) {                       \
        recordError(std::string("native failure: ") + error.what()); \
        return fallback;                                          \
    } catch (...) {                                               \
        recordError("native failure");                            \
        return fallback;                                          \
    }

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeBuildInfo(JNIEnv* env, jclass) {
    YINETSU_NATIVE_GUARD_BEGIN
    return env->NewStringUTF(yinetsu::MemoryEngine::instance().buildInfo().c_str());
    YINETSU_NATIVE_GUARD_END(nullptr)
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativePid(JNIEnv*, jclass) {
    return static_cast<jint>(getpid());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeSelfTest(JNIEnv* env, jclass) {
    std::string detail;
    const yinetsu::AccessResult result = yinetsu::MemoryEngine::instance().selfTest(&detail);
    std::ostringstream stream;
    stream << static_cast<int>(result.status) << '\t' << detail;
    return env->NewStringUTF(stream.str().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeProbeProcess(JNIEnv* env, jclass, jint pid) {
    std::string detail;
    const yinetsu::AccessResult result = yinetsu::MemoryEngine::instance().probeProcess(pid, &detail);
    std::ostringstream stream;
    stream << static_cast<int>(result.status) << '\t' << detail;
    return env->NewStringUTF(stream.str().c_str());
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeProcessSnapshot(JNIEnv* env, jclass) {
    const std::vector<yinetsu::ProcessRecord> processes = yinetsu::MemoryEngine::instance().listProcesses();
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) return nullptr;

    const jsize count = static_cast<jsize>(std::min<std::size_t>(processes.size(), 512));
    jobjectArray output = env->NewObjectArray(count, stringClass, nullptr);
    if (output == nullptr) return nullptr;

    for (jsize index = 0; index < count; ++index) {
        const std::string value = processSnapshot(processes[static_cast<std::size_t>(index)]);
        jstring item = env->NewStringUTF(value.c_str());
        if (item == nullptr) return nullptr;
        env->SetObjectArrayElement(output, index, item);
        env->DeleteLocalRef(item);
    }
    env->DeleteLocalRef(stringClass);
    return output;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeMapSummary(JNIEnv* env, jclass, jint pid) {
    yinetsu::AccessResult result;
    const std::vector<yinetsu::MapRegion> maps =
        yinetsu::MemoryEngine::instance().readMaps(pid, &result);
    std::size_t readable = 0;
    std::size_t writable = 0;
    std::size_t executable = 0;
    for (const yinetsu::MapRegion& region : maps) {
        if (region.readable) ++readable;
        if (region.writable) ++writable;
        if (region.executable) ++executable;
    }

    std::ostringstream stream;
    stream << static_cast<int>(result.status) << '\t' << maps.size() << '\t' << readable << '\t'
           << writable << '\t' << executable << '\t' << result.message;
    return env->NewStringUTF(stream.str().c_str());
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeReadMemory(JNIEnv* env, jclass, jint pid,
                                                                    jlong address, jint length) {
    if (address <= 0 || length <= 0) return nullptr;
    YINETSU_NATIVE_GUARD_BEGIN
    std::vector<std::uint8_t> bytes;
    const yinetsu::AccessResult result = yinetsu::MemoryEngine::instance().readMemory(
        pid, static_cast<std::uint64_t>(address), static_cast<std::size_t>(length), &bytes);
    if (result.status != yinetsu::AccessStatus::Ok || bytes.empty()) return nullptr;

    jbyteArray output = env->NewByteArray(static_cast<jsize>(bytes.size()));
    if (output == nullptr) return nullptr;
    env->SetByteArrayRegion(output, 0, static_cast<jsize>(bytes.size()),
                            reinterpret_cast<const jbyte*>(bytes.data()));
    return output;
    YINETSU_NATIVE_GUARD_END(nullptr)
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeWriteMemory(JNIEnv* env, jclass, jint pid,
                                                                     jlong address, jbyteArray data) {
    if (address <= 0 || data == nullptr) {
        return static_cast<jint>(yinetsu::AccessStatus::InvalidAddress);
    }
    YINETSU_NATIVE_GUARD_BEGIN
    const jsize length = env->GetArrayLength(data);
    if (length <= 0) return static_cast<jint>(yinetsu::AccessStatus::InvalidLength);
    std::vector<std::uint8_t> bytes(static_cast<std::size_t>(length));
    env->GetByteArrayRegion(data, 0, length, reinterpret_cast<jbyte*>(bytes.data()));
    const yinetsu::AccessResult result = yinetsu::MemoryEngine::instance().writeMemory(
        pid, static_cast<std::uint64_t>(address), bytes);
    if (result.status != yinetsu::AccessStatus::Ok) recordError(result.message);
    return static_cast<jint>(result.status);
    YINETSU_NATIVE_GUARD_END(static_cast<jint>(yinetsu::AccessStatus::WriteFailed))
}

/**
 * The mappings of a process, packed: "start-end\tperms\tpath" per line.
 * One java string per mapping was a lot of JNI traffic for a game with
 * thousands of mappings.
 */
extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeMapList(JNIEnv* env, jclass, jint pid) {
    yinetsu::AccessResult result;
    const std::vector<yinetsu::MapRegion> maps =
        yinetsu::MemoryEngine::instance().readMaps(pid, &result);
    std::string packed;
    packed.reserve(maps.size() * 64u);
    char range[48];
    for (const yinetsu::MapRegion& region : maps) {
        std::snprintf(range, sizeof(range), "%llx-%llx",
                      static_cast<unsigned long long>(region.start),
                      static_cast<unsigned long long>(region.end));
        packed.append(range);
        packed.push_back('\t');
        packed.push_back(region.readable ? 'r' : '-');
        packed.push_back(region.writable ? 'w' : '-');
        packed.push_back(region.executable ? 'x' : '-');
        packed.push_back('\t');
        packed.append(region.path);
        packed.push_back('\n');
    }
    return env->NewStringUTF(packed.c_str());
}

/** The mappings with their region class, packed the same way. */
extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeMapClasses(JNIEnv* env, jclass, jint pid) {
    yinetsu::AccessResult result;
    const std::vector<yinetsu::MapRegion> maps =
        yinetsu::MemoryEngine::instance().readMaps(pid, &result);
    std::string packed;
    packed.reserve(maps.size() * 72u);
    char range[48];
    for (const yinetsu::MapRegion& region : maps) {
        std::snprintf(range, sizeof(range), "%llx-%llx",
                      static_cast<unsigned long long>(region.start),
                      static_cast<unsigned long long>(region.end));
        packed.append(range);
        packed.push_back('\t');
        packed.push_back(region.readable ? 'r' : '-');
        packed.push_back(region.writable ? 'w' : '-');
        packed.push_back(region.executable ? 'x' : '-');
        packed.push_back('\t');
        packed.append(region.path);
        packed.push_back('\t');
        packed.append(yinetsu::regionClassName(region));
        packed.push_back('\n');
    }
    return env->NewStringUTF(packed.c_str());
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeScanValue(JNIEnv* env, jclass, jint pid,
                                                                   jlong value, jint width, jint limit) {
    yinetsu::AccessResult result;
    const std::vector<std::uint64_t> hits = yinetsu::MemoryEngine::instance().scanValue(
        pid, static_cast<std::uint64_t>(value), static_cast<std::size_t>(width),
        static_cast<std::size_t>(limit), &result);
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) return nullptr;

    const jsize count = static_cast<jsize>(hits.size());
    jobjectArray output = env->NewObjectArray(count, stringClass, nullptr);
    if (output == nullptr) return nullptr;

    for (jsize index = 0; index < count; ++index) {
        std::ostringstream stream;
        stream << "0x" << std::hex << hits[static_cast<std::size_t>(index)] << '\t' << std::dec
               << value;
        jstring item = env->NewStringUTF(stream.str().c_str());
        if (item == nullptr) return nullptr;
        env->SetObjectArrayElement(output, index, item);
        env->DeleteLocalRef(item);
    }
    env->DeleteLocalRef(stringClass);
    return output;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeLastScanBytes(JNIEnv*, jclass) {
    return static_cast<jlong>(yinetsu::MemoryEngine::instance().scannedBytes());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeLastResultCount(JNIEnv*, jclass) {
    return static_cast<jlong>(yinetsu::MemoryEngine::instance().resultCount());
}

/**
 * The breakdown per data type of the last scan (5.4.16).
 *
 * "byte=781,dword=1" tells the user which width really holds the value they
 * are after. The AUTO search looks for the value in six widths at once and
 * the byte width produces a match for every byte that equals the low byte of
 * the value, so the counts are the difference between noise and the coin.
 */
extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeTypeBreakdown(JNIEnv* env, jclass) {
    return env->NewStringUTF(yinetsu::MemoryEngine::instance().typeBreakdown().c_str());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeWriteValue(JNIEnv* env, jclass, jint pid,
                                                                    jlong address, jlong value,
                                                                    jint width) {
    (void)env;
    if (address <= 0 || (width != 1 && width != 2 && width != 4 && width != 8)) {
        return static_cast<jint>(yinetsu::AccessStatus::InvalidAddress);
    }
    YINETSU_NATIVE_GUARD_BEGIN
    std::vector<std::uint8_t> bytes(static_cast<std::size_t>(width));
    const std::uint64_t raw = static_cast<std::uint64_t>(value);
    for (std::size_t index = 0; index < bytes.size(); ++index) {
        bytes[index] = static_cast<std::uint8_t>((raw >> (8 * index)) & 0xffu);
    }
    const yinetsu::AccessResult result = yinetsu::MemoryEngine::instance().writeMemory(
        pid, static_cast<std::uint64_t>(address), bytes);
    if (result.status != yinetsu::AccessStatus::Ok) recordError(result.message);
    return static_cast<jint>(result.status);
    YINETSU_NATIVE_GUARD_END(static_cast<jint>(yinetsu::AccessStatus::WriteFailed))
}

/* ------------------------------------------------------------------ v2 API */

namespace {

/**
 * Packs the hits into ONE string: "0xADDRESS\tVALUE\tTYPE" per line.
 *
 * The old code built one java.lang.String per row through an ostringstream.
 * A page of 512 rows meant 512 stream objects plus 512 JNI strings for
 * nothing: the rows travel as plain text anyway.
 */
std::string toPackedRows(std::vector<yinetsu::ScanHit>& hits) {
    std::string out;
    out.reserve(hits.size() * 40u);
    char address[24];
    for (yinetsu::ScanHit& hit : hits) {
        yinetsu::formatScanHit(&hit);
        std::snprintf(address, sizeof(address), "0x%llx",
                      static_cast<unsigned long long>(hit.address));
        out.append(address);
        out.push_back('\t');
        out.append(hit.value);
        out.push_back('\t');
        out.append(hit.type);
        out.push_back('\n');
    }
    return out;
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeScanSpec(JNIEnv* env, jclass, jint pid,
                                                                   jstring spec, jlong limit) {
    if (spec == nullptr) return nullptr;
    YINETSU_NATIVE_GUARD_BEGIN
    const char* raw = env->GetStringUTFChars(spec, nullptr);
    if (raw == nullptr) return nullptr;
    const std::string text(raw);
    env->ReleaseStringUTFChars(spec, raw);

    yinetsu::AccessResult result;
    std::vector<yinetsu::ScanHit> hits = yinetsu::MemoryEngine::instance().scanSpec(
        pid, text, static_cast<std::size_t>(limit > 0 ? limit : 4096), &result);
    if (result.status != yinetsu::AccessStatus::Ok && hits.empty()) {
        recordError(result.message);
        return nullptr;
    }
    recordError("");
    return env->NewStringUTF(toPackedRows(hits).c_str());
    YINETSU_NATIVE_GUARD_END(nullptr)
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeRefineSpec(JNIEnv* env, jclass, jint pid,
                                                                     jstring spec) {
    if (spec == nullptr) return nullptr;
    YINETSU_NATIVE_GUARD_BEGIN
    const char* raw = env->GetStringUTFChars(spec, nullptr);
    if (raw == nullptr) return nullptr;
    const std::string text(raw);
    env->ReleaseStringUTFChars(spec, raw);

    yinetsu::AccessResult result;
    std::vector<yinetsu::ScanHit> hits = yinetsu::MemoryEngine::instance().refineSpec(
        pid, text, &result);
    if (result.status != yinetsu::AccessStatus::Ok && hits.empty()) {
        recordError(result.message);
        return nullptr;
    }
    recordError("");
    return env->NewStringUTF(toPackedRows(hits).c_str());
    YINETSU_NATIVE_GUARD_END(nullptr)
}

/**
 * A page of the FULL result set of the last scan or refine.
 *
 * The wire carries one page, the engine keeps every match. Without this the
 * user saw a result that "disappeared" after a refine: it was simply outside
 * the first page that travelled over the wire.
 */
extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeResultRows(JNIEnv* env, jclass, jlong offset,
                                                                    jint max) {
    if (offset < 0 || max <= 0) return env->NewStringUTF("");
    YINETSU_NATIVE_GUARD_BEGIN
    std::vector<yinetsu::ScanHit> rows = yinetsu::MemoryEngine::instance().resultRows(
        static_cast<std::size_t>(offset), static_cast<std::size_t>(max));
    return env->NewStringUTF(toPackedRows(rows).c_str());
    YINETSU_NATIVE_GUARD_END(nullptr)
}

/**
 * The message of the last scan or refine.
 *
 * It carries the telemetry of the run (the phase times, the dead and cold
 * addresses), so the log explains a slow run instead of guessing.
 */
extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeLastMessage(JNIEnv* env, jclass) {
    return env->NewStringUTF(yinetsu::MemoryEngine::instance().lastMessage().c_str());
}

/**
 * Progress of the scan that runs right now:
 * "rows\ttotal\tbytes\tdone\terror\tms\tworkers\tpath\tcoldBytes\tfileBytes".
 *
 * The last three fields are the telemetry: the wall clock time of the run,
 * the number of worker threads and the read path ("direct" walks the memory
 * in process, "process_vm" goes through the kernel).
 *
 * The legacy fields are APPENDED at the end. Skipped cold bytes stay zero;
 * file-backed bytes walked remain real telemetry for a slow full scan.
 */
extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeScanProgress(JNIEnv* env, jclass) {
    YINETSU_NATIVE_GUARD_BEGIN
    const yinetsu::MemoryEngine::ScanProgress progress =
        yinetsu::MemoryEngine::instance().scanProgress();
    std::ostringstream stream;
    stream << progress.rows << '\t' << progress.total << '\t' << progress.bytes << '\t'
           << (progress.done ? 1 : 0) << '\t' << progress.error << '\t'
           << progress.elapsedMs << '\t' << progress.workers << '\t' << progress.path
           << '\t' << progress.coldBytesSkipped << '\t' << progress.fileBytesWalked;
    return env->NewStringUTF(stream.str().c_str());
    YINETSU_NATIVE_GUARD_END(nullptr)
}

/** Legacy skipped-cold counter: full coverage keeps this at zero. */
extern "C" JNIEXPORT jlong JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeColdBytesSkipped(JNIEnv*, jclass) {
    return static_cast<jlong>(
            yinetsu::MemoryEngine::instance().coldBytesSkipped());
}

/** File-backed bytes that were really walked by the last scan (5.4.3). */
extern "C" JNIEXPORT jlong JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeFileBytesWalked(JNIEnv*, jclass) {
    return static_cast<jlong>(
            yinetsu::MemoryEngine::instance().fileBytesWalked());
}

/** Empties the live feed of the running scan. */
extern "C" JNIEXPORT void JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeScanReset(JNIEnv*, jclass) {
    yinetsu::MemoryEngine::instance().resetLiveFeed();
}

extern "C" JNIEXPORT void JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeScanCancel(JNIEnv*, jclass) {
    yinetsu::MemoryEngine::instance().cancelScan();
}

extern "C" JNIEXPORT void JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeClearResults(JNIEnv*, jclass) {
    yinetsu::MemoryEngine::instance().clearResults();
}

/** Rows found by the running scan, starting at 'offset'. */
extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeLiveRows(JNIEnv* env, jclass, jlong offset,
                                                                  jint max) {
    if (offset < 0 || max <= 0) return env->NewStringUTF("");
    YINETSU_NATIVE_GUARD_BEGIN
    std::vector<yinetsu::ScanHit> rows = yinetsu::MemoryEngine::instance().liveRows(
        static_cast<std::size_t>(offset), static_cast<std::size_t>(max));
    return env->NewStringUTF(toPackedRows(rows).c_str());
    YINETSU_NATIVE_GUARD_END(nullptr)
}

/** Message of the last failed native call ("" when the last call succeeded). */
extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeLastError(JNIEnv* env, jclass) {
    return env->NewStringUTF(takeLastError().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeEditSpec(JNIEnv* env, jclass, jint pid,
                                                                   jstring spec) {
    if (spec == nullptr) return env->NewStringUTF("ERR|no spec");
    YINETSU_NATIVE_GUARD_BEGIN
    const char* raw = env->GetStringUTFChars(spec, nullptr);
    if (raw == nullptr) return env->NewStringUTF("ERR|bad spec");
    const std::string text(raw);
    env->ReleaseStringUTFChars(spec, raw);
    const std::string response = yinetsu::MemoryEngine::instance().editSpec(pid, text);
    return env->NewStringUTF(response.c_str());
    YINETSU_NATIVE_GUARD_END(env->NewStringUTF("ERR|native failure"))
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeBlockSpec(JNIEnv* env, jclass, jint pid,
                                                                    jstring spec) {
    if (spec == nullptr) return env->NewStringUTF("ERR|no spec");
    YINETSU_NATIVE_GUARD_BEGIN
    const char* raw = env->GetStringUTFChars(spec, nullptr);
    if (raw == nullptr) return env->NewStringUTF("ERR|bad spec");
    const std::string text(raw);
    env->ReleaseStringUTFChars(spec, raw);
    const std::string response = yinetsu::MemoryEngine::instance().blockSpec(pid, text);
    return env->NewStringUTF(response.c_str());
    YINETSU_NATIVE_GUARD_END(env->NewStringUTF("ERR|native failure"))
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yinetsu_studio_nativebridge_NativeBridge_nativeTimeSpec(JNIEnv* env, jclass, jstring spec) {
    if (spec == nullptr) return env->NewStringUTF("ERR|no spec");
    YINETSU_NATIVE_GUARD_BEGIN
    const char* raw = env->GetStringUTFChars(spec, nullptr);
    if (raw == nullptr) return env->NewStringUTF("ERR|bad spec");
    const std::string text(raw);
    env->ReleaseStringUTFChars(spec, raw);
    const std::string response = yinetsu::MemoryEngine::instance().timeSpec(text);
    return env->NewStringUTF(response.c_str());
    YINETSU_NATIVE_GUARD_END(env->NewStringUTF("ERR|native failure"))
}
