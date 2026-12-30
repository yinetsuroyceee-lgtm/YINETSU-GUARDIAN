// End-to-end host regression test for the TOOLS speedhack backend.
//
// The production time_hooks.cpp is built as a separate shared library. In a
// forked child it patches the test executable's real GOT, then verifies speed,
// freeze/unfreeze and time jump through the ordinary clock_gettime PLT call.
// Nothing is patched in the parent process.
#include "time_hooks.h"

#include <cerrno>
#include <execinfo.h>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <signal.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

namespace {

std::uint64_t ns(const timespec& value) {
    return static_cast<std::uint64_t>(value.tv_sec) * 1000000000ULL +
           static_cast<std::uint64_t>(value.tv_nsec);
}

std::uint64_t hookedMonotonic(bool* ok = nullptr) {
    timespec value;
    std::memset(&value, 0, sizeof(value));
    const int rc = clock_gettime(CLOCK_MONOTONIC, &value);
    if (ok != nullptr) *ok = rc == 0 && value.tv_sec > 0;
    return rc == 0 ? ns(value) : 0;
}

std::uint64_t realMonotonic() {
    timespec value;
    std::memset(&value, 0, sizeof(value));
    if (syscall(SYS_clock_gettime, CLOCK_MONOTONIC, &value) != 0) return 0;
    return ns(value);
}

void trace(const char* stage) {
    if (std::getenv("YINETSU_TIME_HOOKS_TRACE") == nullptr) return;
    const ssize_t first = write(STDERR_FILENO, stage, std::strlen(stage));
    const ssize_t second = write(STDERR_FILENO, "\n", 1);
    (void)first;
    (void)second;
}

[[noreturn]] void crashTrace(int signalNumber) {
    void* frames[64];
    const int count = backtrace(frames, 64);
    backtrace_symbols_fd(frames, count, STDERR_FILENO);
    _exit(128 + signalNumber);
}

[[noreturn]] void child() {
    signal(SIGSEGV, crashTrace);
    signal(SIGABRT, crashTrace);
    bool clockOk = false;
    if (hookedMonotonic(&clockOk) == 0 || !clockOk) _exit(2);

    // This used to fail because every maps row was rejected and because the
    // ELF header was read from the r-x segment instead of the offset-zero map.
    trace("before install");
    if (!yinetsu::installTimeHooks()) _exit(10);
    trace("after first install");
    // A second install sees already-patched slots and must remain successful.
    if (!yinetsu::installTimeHooks()) _exit(11);
    trace("after repeat install");

    yinetsu::setTimeScale(4.0);
    if (yinetsu::timeScale() != 4.0) _exit(12);
    const std::uint64_t virtualStart = hookedMonotonic(&clockOk);
    const std::uint64_t realStart = realMonotonic();
    usleep(120000);
    const std::uint64_t virtualEnd = hookedMonotonic(&clockOk);
    const std::uint64_t realEnd = realMonotonic();
    if (!clockOk || virtualEnd <= virtualStart || realEnd <= realStart) _exit(13);
    const std::uint64_t virtualDelta = virtualEnd - virtualStart;
    const std::uint64_t realDelta = realEnd - realStart;
    // Generous bounds avoid scheduler flakes while still proving that the
    // actual PLT call is scaled (1x) rather than merely updating a variable.
    if (virtualDelta < realDelta * 2 || virtualDelta > realDelta * 7) _exit(14);
    trace("after 4x speed");

    yinetsu::freezeClock(true);
    if (!yinetsu::clockFrozen()) _exit(15);
    const std::uint64_t frozenStart = hookedMonotonic(&clockOk);
    usleep(30000);
    const std::uint64_t frozenEnd = hookedMonotonic(&clockOk);
    if (!clockOk || frozenStart != frozenEnd) _exit(16);
    yinetsu::freezeClock(false);
    if (yinetsu::clockFrozen()) _exit(17);

    yinetsu::setTimeScale(1.0);
    const std::uint64_t beforeJump = hookedMonotonic(&clockOk);
    yinetsu::jumpTime(30.5);
    const std::uint64_t afterJump = hookedMonotonic(&clockOk);
    if (!clockOk || afterJump < beforeJump + 30000000000ULL ||
        afterJump > beforeJump + 32000000000ULL) {
        _exit(18);
    }
    _exit(0);
}

} // namespace

int main() {
    setvbuf(stdout, nullptr, _IONBF, 0);
    if (std::getenv("YINETSU_TIME_HOOKS_DIRECT") != nullptr) child();
    const pid_t pid = fork();
    if (pid < 0) {
        std::printf("TIME HOOKS: fork failed: %s\n", std::strerror(errno));
        return 1;
    }
    if (pid == 0) child();

    int status = 0;
    for (int attempt = 0; attempt < 100; ++attempt) {
        const pid_t result = waitpid(pid, &status, WNOHANG);
        if (result == pid) {
            if (WIFEXITED(status) && WEXITSTATUS(status) == 0) {
                std::printf("TIME HOOKS: install + repeat install + 4x speed + "
                            "freeze/unfreeze + 30.5s jump OK\n");
                return 0;
            }
            if (WIFEXITED(status)) {
                std::printf("TIME HOOKS: child assertion failed (code %d)\n",
                            WEXITSTATUS(status));
            } else if (WIFSIGNALED(status)) {
                std::printf("TIME HOOKS: child died from signal %d\n", WTERMSIG(status));
            } else {
                std::printf("TIME HOOKS: unexpected child status %d\n", status);
            }
            return 1;
        }
        if (result < 0) {
            std::printf("TIME HOOKS: waitpid failed: %s\n", std::strerror(errno));
            return 1;
        }
        usleep(50000);
    }
    kill(pid, SIGKILL);
    waitpid(pid, &status, 0);
    std::printf("TIME HOOKS: timed out\n");
    return 1;
}
