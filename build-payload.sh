#!/bin/sh
# Builds the Yinetsu injected payload:
#   payload/build/classes.dex        - payload dex (for direct injection)
#   payload/build/smali/...          - payload smali (copied into a decoded APK)
#   payload/build/native/lib/<abi>/  - the native memory engine shipped inside the target
#
# The javac/d8/baksmali part is skipped when the payload sources did not change:
# only the native engine is rebuilt then. That is what makes the edit -> build
# cycle short.
set -eu

ROOT=$(cd "$(dirname "$0")" && pwd)
SRC="$ROOT/payload/src"
OUT="$ROOT/payload/build"
STAMP_DIR="$ROOT/app/build/stamps"
STAMP="$STAMP_DIR/payload.stamp"

fail() { echo "build-payload: $*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || fail "$1 is missing"; }
latest_dir() {
    for candidate in "$@"; do
        [ -d "$candidate" ] && printf '%s\n' "$candidate"
    done | sort -V | tail -n 1
}
now() { date +%s; }

need javac
need jar
need baksmali

ANDROID_JAR=${ANDROID_JAR:-$(latest_dir /usr/lib/android-sdk/platforms/android-* "$HOME"/android-sdk/platforms/android-* 2>/dev/null || true)}
[ -n "${ANDROID_JAR:-}" ] || fail "android.jar not found"
ANDROID_JAR="$ANDROID_JAR/android.jar"
[ -f "$ANDROID_JAR" ] || fail "android.jar not found at $ANDROID_JAR"

D8=$(for candidate in /usr/lib/android-sdk/build-tools/*/d8 "$HOME"/android-sdk/build-tools/*/d8; do
    [ -x "$candidate" ] && printf '%s\n' "$candidate"
done | sort -V | tail -n 1)
[ -n "$D8" ] && [ -x "$D8" ] || fail "d8 is missing"

JAVAC=$(command -v javac)
for candidate in /usr/lib/jvm/java-17-openjdk-*/bin/javac; do
    [ -x "$candidate" ] && JAVAC="$candidate"
done

# The payload shares the native bridge with the Guardian app so both APKs use the same JNI symbols.
BRIDGE="$ROOT/app/src/main/java/com/yinetsu/studio/nativebridge/NativeBridge.java"

# The hash covers every source that ends up in the dex.
source_hash() {
    {
        find "$SRC" -type f -name '*.java' -exec sha256sum {} + 2>/dev/null
        [ -f "$BRIDGE" ] && sha256sum "$BRIDGE"
    } | sort | sha256sum | cut -d' ' -f1
}

started=$(now)
mkdir -p "$STAMP_DIR"
HASH=$(source_hash)
PREVIOUS=$(cat "$STAMP" 2>/dev/null || true)

if [ "$HASH" = "$PREVIOUS" ] && [ -f "$OUT/dex/classes.dex" ] && [ -d "$OUT/smali" ]; then
    echo "payload dex: up to date (sources unchanged)"
else
    rm -rf "$OUT"
    mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/smali" "$OUT/src"

    mkdir -p "$OUT/src/com/yinetsu/studio/nativebridge"
    cp "$BRIDGE" "$OUT/src/com/yinetsu/studio/nativebridge/NativeBridge.java"

    find "$SRC" "$OUT/src" -name '*.java' | while IFS= read -r f; do printf '"%s"\n' "$f"; done > "$OUT/sources.txt"
    [ -s "$OUT/sources.txt" ] || fail "no payload sources found"

    "$JAVAC" -source 8 -target 8 -classpath "$ANDROID_JAR" -Xlint:-options \
        -d "$OUT/classes" @"$OUT/sources.txt"

    jar cf "$OUT/classes.jar" -C "$OUT/classes" .
    "$D8" --min-api 23 --lib "$ANDROID_JAR" --output "$OUT/dex" "$OUT/classes.jar"
    baksmali d "$OUT/dex/classes.dex" -o "$OUT/smali"

    printf '%s' "$HASH" > "$STAMP.tmp"
    mv "$STAMP.tmp" "$STAMP"
    echo "payload dex: rebuilt"
fi

sh "$ROOT/build-native.sh" "$OUT"

echo "payload dex: $OUT/dex/classes.dex"
echo "payload smali: $OUT/smali"
echo "payload: done in $(( $(now) - started ))s"
