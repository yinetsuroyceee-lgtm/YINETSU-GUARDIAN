#!/bin/sh
# Builds the Yinetsu native engine.
# Usage: sh build-native.sh <output-dir>
# Produces: <output-dir>/native/lib/<abi>/libyinetsu_native.so
#
# Environment:
#   YINETSU_ABIS="arm64-v8a armeabi-v7a x86 x86_64"
#                                          the ABIs to build (default: every ABI
#                                          the Guardian itself ships. A target
#                                          on an x86 emulator needs an x86
#                                          engine, and a missing engine asset
#                                          killed the patch with "native engine
#                                          asset missing for ABI x86")
#   YINETSU_NATIVE_CACHE=<dir>            the shared engine cache (default: app/build/native-cache)
#
# The payload build and the APK build need the SAME engine. Before the cache
# existed the engine was compiled eight times per cycle (four ABIs twice), which
# is the bulk of the build time. The cache is keyed by the hash of the sources,
# the compiler and the flags, so an unchanged engine is compiled once and then
# copied.
set -eu

ROOT=$(cd "$(dirname "$0")" && pwd)
CPP="$ROOT/app/src/main/cpp"
OUT=${1:-$ROOT/app/build/manual}
CACHE=${YINETSU_NATIVE_CACHE:-$ROOT/app/build/native-cache}
ABIS=${YINETSU_ABIS:-arm64-v8a armeabi-v7a x86 x86_64}

fail() { echo "build-native: $*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || fail "$1 is missing"; }
latest_dir() {
    for candidate in "$@"; do
        [ -d "$candidate" ] && printf '%s\n' "$candidate"
    done | sort -V | tail -n 1
}
now() { date +%s; }

need clang++

# ccache turns the second build of the same engine into a cache hit.
# CXX_CMD is intentionally unquoted: it holds the optional "ccache" prefix.
if command -v ccache >/dev/null 2>&1; then
    CXX_CMD="ccache clang++"
    export CCACHE_DIR=${CCACHE_DIR:-$HOME/.cache/ccache}
    # The default compiler check compares the mtime of the compiler: the NDK
    # clang is newer than any ccache release, so every call was classified as
    # "uncacheable" and the cache stayed empty. The content check hashes the
    # compiler itself and makes the cache work.
    export CCACHE_COMPILERCHECK=${CCACHE_COMPILERCHECK:-content}
    mkdir -p "$CCACHE_DIR" 2>/dev/null || true
else
    CXX_CMD="clang++"
fi

NDK_ROOT=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}
if [ -z "$NDK_ROOT" ]; then
    NDK_ROOT=$(latest_dir "$HOME"/android-sdk/ndk/* /usr/lib/android-sdk/ndk/* /opt/android-sdk/ndk/* 2>/dev/null || true)
fi
[ -n "$NDK_ROOT" ] && [ -d "$NDK_ROOT" ] || fail "Android NDK not found. Set ANDROID_NDK_HOME."

PREBUILT=$(latest_dir "$NDK_ROOT"/toolchains/llvm/prebuilt/* 2>/dev/null || true)
[ -n "$PREBUILT" ] && [ -d "$PREBUILT/sysroot" ] || fail "NDK LLVM prebuilt directory not found."
SYSROOT="$PREBUILT/sysroot"
CLANG_RESOURCE=$(latest_dir "$PREBUILT"/lib/clang/* 2>/dev/null || true)
[ -n "$CLANG_RESOURCE" ] && [ -d "$CLANG_RESOURCE" ] || fail "NDK Clang resource directory not found."

# The version stamp lives in the source. It is read from there so the flag can
# never drift away from the engine: a stale stamp makes the Guardian think the
# target still runs an old engine.
ENGINE_VERSION=$(sed -n 's/.*#define YINETSU_NATIVE_VERSION "\([^"]*\)".*/\1/p' \
    "$CPP/native_engine.cpp" | head -n 1)
[ -n "$ENGINE_VERSION" ] || fail "engine version stamp not found in native_engine.cpp"
VERSION_FLAG="-DYINETSU_NATIVE_VERSION=\"$ENGINE_VERSION\""

COMPILER_ID=$(ccache clang++ --version 2>/dev/null | head -n 1 || clang++ --version 2>/dev/null | head -n 1 || printf 'unknown')

# The hash covers everything that changes the binary: the sources, the engine
# version, the compiler and the per ABI flags.
HASH_LIST="$CPP/native_engine.cpp $CPP/native_engine.h $CPP/jni_bridge.cpp"
[ -f "$CPP/time_hooks.cpp" ] && HASH_LIST="$HASH_LIST $CPP/time_hooks.cpp"
# Only the translation units go to the compiler: a header is never an input.
COMPILE_LIST="$CPP/native_engine.cpp $CPP/jni_bridge.cpp"
[ -f "$CPP/time_hooks.cpp" ] && COMPILE_LIST="$COMPILE_LIST $CPP/time_hooks.cpp"

base_hash() {
    {
        for file in $HASH_LIST; do
            [ -f "$file" ] && cat "$file"
        done
        printf '%s' "$ENGINE_VERSION|$COMPILER_ID|$CXX_CMD|$extra_flags|$page_flags"
    } | sha256sum | cut -d' ' -f1
}

build_native() {
    abi=$1
    triple=$2
    builtins=$3
    extra_flags=$4
    # The segment alignment follows the ABI: a 32 bit process always runs on
    # 4 KB pages, so a 32 bit library must not demand a 16 KB aligned PT_LOAD
    # (the loader refuses it with "invalid alignment").
    page_flags=$5
    runtime_dir="$PREBUILT/lib/clang/$(basename "$CLANG_RESOURCE")/lib/linux"
    output_dir="$OUT/native/lib/$abi"
    cache_dir="$CACHE/$abi"
    stamp=$(base_hash)

    mkdir -p "$cache_dir"
    cached_so="$cache_dir/libyinetsu_native.so"
    cached_stamp="$cache_dir/stamp"

    if [ -f "$cached_so" ] && [ -f "$cached_stamp" ] &&
       [ "$(cat "$cached_stamp" 2>/dev/null || true)" = "$stamp" ]; then
        # The engine did not change: copy it, never compile it twice.
        rm -rf "$output_dir"
        mkdir -p "$output_dir"
        cp "$cached_so" "$output_dir/libyinetsu_native.so"
        echo "native: $abi (cache hit)"
        return 0
    fi

    support_dir="$OUT/native-support/$abi"
    mkdir -p "$support_dir" "$output_dir"
    [ -f "$runtime_dir/$builtins" ] || fail "compiler runtime not found: $runtime_dir/$builtins"
    # /sdcard cannot create symlinks, so stage the compatibility archive as a real file.
    cp "$runtime_dir/$builtins" "$support_dir/libgcc.a"

    # The source list is passed as positional arguments: the project path can
    # contain spaces, so word splitting must never happen here.
    set -- $COMPILE_LIST
    # shellcheck disable=SC2086
    $CXX_CMD --target="$triple" --sysroot="$SYSROOT" -resource-dir="$CLANG_RESOURCE" \
        -fuse-ld=lld -stdlib=libc++ -static-libstdc++ -L"$support_dir" \
        -shared -fPIC -O2 -fvisibility=hidden -ffunction-sections -fdata-sections \
        -Wall -Wextra -Wpedantic $VERSION_FLAG \
        -Wl,--gc-sections $page_flags \
        $extra_flags "$@" \
        -o "$output_dir/libyinetsu_native.so.tmp"
    # The binary is moved into place: a reader never sees a half written .so.
    mv "$output_dir/libyinetsu_native.so.tmp" "$output_dir/libyinetsu_native.so"
    cp "$output_dir/libyinetsu_native.so" "$cache_dir/libyinetsu_native.so.tmp"
    mv "$cache_dir/libyinetsu_native.so.tmp" "$cached_so"
    printf '%s' "$stamp" > "$cached_stamp.tmp"
    mv "$cached_stamp.tmp" "$cached_stamp"
    rm -rf "$support_dir"
    echo "native: $abi (compiled)"
}

started=$(now)
mkdir -p "$OUT/native/lib"
for abi in $ABIS; do
    case "$abi" in
        arm64-v8a) build_native arm64-v8a aarch64-linux-android23 libclang_rt.builtins-aarch64-android.a "" "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384" ;;
        armeabi-v7a) build_native armeabi-v7a armv7a-linux-androideabi23 libclang_rt.builtins-arm-android.a "-mfpu=vfpv3-d16 -mfloat-abi=softfp" "-Wl,-z,max-page-size=4096 -Wl,-z,common-page-size=4096" ;;
        x86_64) build_native x86_64 x86_64-linux-android23 libclang_rt.builtins-x86_64-android.a "" "-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384" ;;
        x86) build_native x86 i686-linux-android23 libclang_rt.builtins-i686-android.a "" "-Wl,-z,max-page-size=4096 -Wl,-z,common-page-size=4096" ;;
        *) fail "unknown ABI: $abi" ;;
    esac
done
rm -rf "$OUT/native-support"
echo "native: done in $(( $(now) - started ))s (engine $ENGINE_VERSION, ABIs: $ABIS)"
