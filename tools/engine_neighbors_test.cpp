// Host test for the neighbour capture (the engine op "neighbors").
//
// The op reads one window and decodes the typed slots inside it. The test
// runs it against the process itself, so no target is needed.

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#include <unistd.h>

#include "../app/src/main/cpp/native_engine.h"

namespace {

int failures = 0;

void check(bool condition, const char* label) {
    if (condition) {
        std::printf("ok   %s\n", label);
    } else {
        std::printf("FAIL %s\n", label);
        ++failures;
    }
}

/** Splits "OK|<count>|<rows>" into the count and the rows. */
bool split(const std::string& response, long* count, std::string* rows) {
    if (response.compare(0, 3, "OK|") != 0) return false;
    const std::size_t first = response.find('|');
    if (first == std::string::npos) return false;
    const std::size_t second = response.find('|', first + 1);
    if (second == std::string::npos) return false;
    *count = std::strtol(response.substr(first + 1, second - first - 1).c_str(), nullptr, 10);
    *rows = response.substr(second + 1);
    return true;
}

/** Counts the rows of a packed answer. */
std::size_t rowCount(const std::string& rows) {
    std::size_t count = 0;
    for (std::size_t i = 0; i < rows.size(); ++i) {
        if (rows[i] == '\n') ++count;
    }
    return count;
}

} // namespace

int main() {
    yinetsu::MemoryEngine& engine = yinetsu::MemoryEngine::instance();
    const int pid = static_cast<int>(getpid());

    // A window with known values: 4 dwords, 100, 200, 300, 400.
    // The buffer is a real allocation: the test reads its own memory.
    unsigned char* window = static_cast<unsigned char*>(std::malloc(64));
    if (window == nullptr) return 2;
    std::memset(window, 0, 64);
    const unsigned long base = reinterpret_cast<unsigned long>(window);
    const int values[4] = {100, 200, 300, 400};
    for (int i = 0; i < 4; ++i) {
        const unsigned int packed = static_cast<unsigned int>(values[i]);
        window[i * 4 + 0] = static_cast<unsigned char>(packed & 0xffu);
        window[i * 4 + 1] = static_cast<unsigned char>((packed >> 8) & 0xffu);
        window[i * 4 + 2] = static_cast<unsigned char>((packed >> 16) & 0xffu);
        window[i * 4 + 3] = static_cast<unsigned char>((packed >> 24) & 0xffu);
    }
    char fromText[32];
    std::snprintf(fromText, sizeof(fromText), "0x%lx", base);
    // The address of one slot of the window.
    const auto addr = [base](int offset) {
        char text[32];
        std::snprintf(text, sizeof(text), "0x%lx", base + static_cast<unsigned long>(offset));
        return std::string(text);
    };

    long count = 0;
    std::string rows;

    // 1. The plain window: four dwords on a 4 byte alignment.
    std::string response = engine.blockSpec(pid,
        std::string("mode=neighbors;from=")+fromText+";span=16;type=dword;align=4");
    check(split(response, &count, &rows), "neighbors answers with OK|count|rows");
    check(count == 4, "neighbors reads four dwords");
    check(rowCount(rows) == 4, "neighbors packs four rows");
    check(rows.find(std::string(fromText)+"\t100\tdword") != std::string::npos, "neighbors keeps the first value");
    check(rows.find(addr(12)+"\t400\tdword") != std::string::npos, "neighbors keeps the last value");

    // 2. A wanted value: only the slot that holds it.
    response = engine.blockSpec(pid,
        std::string("mode=neighbors;from=")+fromText+";span=16;type=dword;align=4;value=300");
    check(split(response, &count, &rows), "neighbors answers the value filter");
    check(count == 1, "the value filter keeps one slot");
    check(rows.find(addr(8)+"\t300\tdword") != std::string::npos, "the value filter finds the slot");

    // 3. A range filter.
    response = engine.blockSpec(pid,
        std::string("mode=neighbors;from=")+fromText+";span=16;type=dword;align=4;min=200;max=300");
    check(split(response, &count, &rows), "neighbors answers the range filter");
    check(count == 2, "the range filter keeps two slots");

    // 4. The alignment decides the slots: 2 byte alignment reads the words.
    response = engine.blockSpec(pid,
        std::string("mode=neighbors;from=")+fromText+";span=16;type=word;align=2");
    check(split(response, &count, &rows), "neighbors answers the word read");
    check(count == 8, "the word read returns eight slots");
    check(rows.find(std::string(fromText)+"\t100\tword") != std::string::npos, "the word read decodes little endian");

    // 5. The non zero switch drops the empty slots.
    response = engine.blockSpec(pid,
        std::string("mode=neighbors;from=")+addr(16)+";span=16;type=dword;align=4;nonZero=1");
    check(split(response, &count, &rows), "neighbors answers the non zero switch");
    check(count == 0, "the non zero switch drops the empty window");

    // 6. A bad request is refused instead of guessing.
    response = engine.blockSpec(pid, "mode=neighbors;from=0;span=16;type=dword");
    check(response.compare(0, 4, "ERR|") == 0, "neighbors refuses a missing base address");
    response = engine.blockSpec(pid, std::string("mode=neighbors;from=")+fromText+";span=999999;type=dword");
    check(response.compare(0, 4, "ERR|") == 0, "neighbors refuses a window that is too big");
    response = engine.blockSpec(pid, std::string("mode=neighbors;from=")+fromText+";span=16;type=nonsense");
    check(response.compare(0, 4, "ERR|") == 0, "neighbors refuses a bad type");

    // 7. The engine stamp moved with the feature.
    check(yinetsu::MemoryEngine::instance().buildInfo().find("5.4.8-refine") != std::string::npos,
          "the engine stamp is 5.4.8-refine");

    if (failures == 0) {
        std::printf("NEIGHBORS OK\n");
        return 0;
    }
    std::printf("NEIGHBORS FAILED: %d\n", failures);
    return 1;
}
