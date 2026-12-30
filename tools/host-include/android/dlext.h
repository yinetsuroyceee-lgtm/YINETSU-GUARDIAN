#pragma once

// Minimal host-build compatibility shim for tools/run_time_hooks_test.sh.
// Android uses android_dlopen_ext; the Linux regression test only needs the
// equivalent ordinary dlopen behaviour.
#include <dlfcn.h>

static inline void* android_dlopen_ext(const char* filename, int flags, const void*) {
    return dlopen(filename, flags);
}
