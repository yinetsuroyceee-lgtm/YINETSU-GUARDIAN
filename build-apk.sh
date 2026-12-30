#!/bin/sh
# Gradle-less build for Yinetsu Guardian: aapt2 + javac + d8 + NDK/Clang + apksigner.
# Run from anywhere:  sh build-apk.sh
#
# The heavy steps (aapt2, javac, d8) are skipped when their inputs did not
# change, so an edit of one Java file costs one javac run and not a full
# rebuild of the resources.
set -eu

ROOT=$(cd "$(dirname "$0")" && pwd)
SRC="$ROOT/app/src/main"
CPP="$SRC/cpp"
OUT="$ROOT/app/build/manual"
STAMP_DIR="$ROOT/app/build/stamps"
# Vendored jars (Shizuku API 12.1.0 and its annotation helper). They are used
# from the classpath while compiling and are dexed into the app afterwards.
LIBS="$ROOT/app/libs"
SHIZUKU_API="$LIBS/shizuku-api-12.1.0.jar"
SHIZUKU_PROVIDER="$LIBS/shizuku-provider-12.1.0.jar"
SHIZUKU_AIDL="$LIBS/shizuku-aidl-12.1.0.jar"
SHIZUKU_SHARED="$LIBS/shizuku-shared-12.1.0.jar"
ANNOTATION_JAR="$LIBS/annotation-1.3.0.jar"
SHIZUKU_JARS="$SHIZUKU_API $SHIZUKU_PROVIDER $SHIZUKU_AIDL $SHIZUKU_SHARED $ANNOTATION_JAR"
# Same jars, colon separated for the javac classpath.
SHIZUKU_CP="$SHIZUKU_API:$SHIZUKU_PROVIDER:$SHIZUKU_AIDL:$SHIZUKU_SHARED:$ANNOTATION_JAR"

MIN_SDK=23
TARGET_SDK=28
VERSION_CODE=53
VERSION_NAME=1.0.0-beta-release
KEYSTORE=${KEYSTORE:-$HOME/.android/debug.keystore}
KS_ALIAS=${KS_ALIAS:-androiddebugkey}
KS_PASS=${KS_PASS:-android}
export KS_PASS

fail() { echo "build-apk: $*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || fail "$1 is missing. Run android_sdk_install first."; }
latest_dir() {
    # Print the lexicographically latest matching directory, or nothing.
    for candidate in "$@"; do
        [ -d "$candidate" ] && printf '%s\n' "$candidate"
    done | sort -V | tail -n 1
}
now() { date +%s; }

need aapt2
need javac
need jar
need apksigner
need keytool
need zip
need zipalign
need clang++

# The distro's older D8 cannot consume every classfile emitted by JDK 21.
# Prefer JDK 17's javac when present; the resulting Java 8 bytecode is stable.
JAVAC=$(command -v javac)
for candidate in /usr/lib/jvm/java-17-openjdk-*/bin/javac; do
    [ -x "$candidate" ] && JAVAC="$candidate"
done

D8=$(command -v d8 || true)
if [ -z "$D8" ]; then
    D8=$(for candidate in /usr/lib/android-sdk/build-tools/*/d8 "$HOME"/android-sdk/build-tools/*/d8; do
        [ -x "$candidate" ] && printf '%s\n' "$candidate"
    done | sort -V | tail -n 1)
fi
[ -n "$D8" ] && [ -x "$D8" ] || fail "d8 is missing. Install Android build-tools."

if [ -z "${ANDROID_JAR:-}" ]; then
    # The distro aapt2 (2.19) cannot link the android-35 resource table on this
    # aarch64 host, so prefer the newest platform it can still read.
    ANDROID_JAR=""
    for candidate in $(ls -1d "$HOME"/android-sdk/platforms/android-* /usr/lib/android-sdk/platforms/android-* 2>/dev/null | sort -V); do
        case "$(basename "$candidate")" in
            android-35|android-36|android-37|android-38) continue ;;
        esac
        [ -f "$candidate/android.jar" ] && ANDROID_JAR="$candidate/android.jar"
    done
fi
[ -n "$ANDROID_JAR" ] && [ -f "$ANDROID_JAR" ] || fail "android.jar not found. Run android_sdk_install."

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

started=$(now)
mkdir -p "$OUT" "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/native/lib" "$OUT/native-support" "$STAMP_DIR"

# ---- the native engine ---------------------------------------------------
# The stale ABIs are wiped: build-native.sh only builds the ABIs that were
# asked for, and an old .so of another ABI must never end up in the APK.
rm -rf "$OUT/native/lib"
sh "$ROOT/build-native.sh" "$OUT"

# ---- the injected payload and patch assets -------------------------------
# The patcher ships these inside the APK. They used to be refreshed only by a
# separate manual command, so an APK could carry an older agent than its Java
# source. The APK build now owns the whole payload -> assets -> APK chain.
sh "$ROOT/build-payload.sh"
sh "$ROOT/prepare-assets.sh"

# ---- the resources -------------------------------------------------------
AAPT_STAMP="$STAMP_DIR/aapt.stamp"
AAPT_HASH=$( { find "$SRC/res" -type f -exec sha256sum {} + 2>/dev/null;
              sha256sum "$SRC/AndroidManifest.xml" 2>/dev/null;
              # The version lives in the manifest, a new version must relink it.
              printf 'version:%s:%s\n' "$VERSION_CODE" "$VERSION_NAME"; } | sort | sha256sum | cut -d' ' -f1)
if [ "$AAPT_HASH" = "$(cat "$AAPT_STAMP" 2>/dev/null || true)" ] && [ -f "$OUT/base.apk" ]; then
    echo "aapt2: up to date"
else
    echo "aapt2: compiling resources"
    aapt2 compile --dir "$SRC/res" -o "$OUT/res.zip"
    # aapt2 needs the package attribute; AGP 8 injects it from the namespace, so patch it only for this build.
    sed 's|<manifest |<manifest package="zenx.yinetsu.guardian" |' "$SRC/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"
    aapt2 link -I "$ANDROID_JAR" --manifest "$OUT/AndroidManifest.xml" \
        --java "$OUT/gen" --min-sdk-version "$MIN_SDK" --target-sdk-version "$TARGET_SDK" \
        --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" \
        -o "$OUT/base.apk" "$OUT/res.zip"
    printf '%s' "$AAPT_HASH" > "$AAPT_STAMP.tmp"
    mv "$AAPT_STAMP.tmp" "$AAPT_STAMP"
fi

# ---- the java code -------------------------------------------------------
JAVAC_STAMP="$STAMP_DIR/javac.stamp"
# The vendored jars are part of the inputs: a change in app/libs must rebuild
# the dex as well, otherwise the app would keep the stale Shizuku classes.
JAVAC_HASH=$( { find "$SRC/java" "$OUT/gen" -type f -name '*.java' -exec sha256sum {} + 2>/dev/null;
                find "$ROOT/app/libs" -type f -name '*.jar' -exec sha256sum {} + 2>/dev/null; } | sort | sha256sum | cut -d' ' -f1)
if [ "$JAVAC_HASH" = "$(cat "$JAVAC_STAMP" 2>/dev/null || true)" ] &&
   ls "$OUT"/dex/classes*.dex >/dev/null 2>&1; then
    echo "javac+d8: up to date"
else
    echo "javac+d8: compiling"
    find "$SRC/java" "$OUT/gen" -name '*.java' | while IFS= read -r f; do printf '"%s"\n' "$f"; done > "$OUT/sources.txt"
    [ -s "$OUT/sources.txt" ] || fail "no java sources found"
    # Compile against the JDK with android.jar on the classpath: the public SDK stub hides
    # LambdaMetafactory.metafactory, which breaks lambda compilation when used as bootclasspath.
    rm -rf "$OUT/classes" "$OUT/dex"
    mkdir -p "$OUT/classes" "$OUT/dex"
    "$JAVAC" -source 8 -target 8 -classpath "$ANDROID_JAR:$SHIZUKU_CP" -Xlint:-options \
        -d "$OUT/classes" @"$OUT/sources.txt"
    jar cf "$OUT/classes.jar" -C "$OUT/classes" .
    # The Shizuku classes have to be dexed INTO the app, they are not a runtime
    # dependency that could be downloaded later.
    "$D8" --min-api "$MIN_SDK" --lib "$ANDROID_JAR" --output "$OUT/dex" \
        "$OUT/classes.jar" $SHIZUKU_JARS
    printf '%s' "$JAVAC_HASH" > "$JAVAC_STAMP.tmp"
    mv "$JAVAC_STAMP.tmp" "$JAVAC_STAMP"
fi

# ---- the package ---------------------------------------------------------
rm -f "$OUT/unsigned.apk" "$OUT/aligned.apk" "$OUT"/Yinetsu-Guardian-*.apk

# Appending the dex keeps resources.arsc stored and 4-byte aligned.
cp "$OUT/base.apk" "$OUT/unsigned.apk"
for dex in "$OUT"/dex/classes*.dex; do
    jar --update --file "$OUT/unsigned.apk" -C "$OUT/dex" "$(basename "$dex")"
done

# Native libraries must be stored uncompressed. zipalign runs after every archive
# update so PackageManager can mmap them directly on Android.
(cd "$OUT/native" && zip -0 -q -r "$OUT/unsigned.apk" lib)
# The in-app patcher ships its engine, payload and signing key as assets.
if [ -d "$SRC/assets" ]; then
    (cd "$SRC" && zip -q -r "$OUT/unsigned.apk" assets)
fi
zipalign -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ ! -f "$KEYSTORE" ]; then
    [ "$KEYSTORE" = "$HOME/.android/debug.keystore" ] || fail "keystore $KEYSTORE does not exist"
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KS_PASS" -keypass "$KS_PASS" \
        -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US"
fi

APK="$OUT/Yinetsu-Guardian-$VERSION_NAME.apk"
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" \
    --ks-pass env:KS_PASS --key-pass env:KS_PASS --out "$APK" "$OUT/aligned.apk"
apksigner verify "$APK"
zipalign -c -p 4 "$APK"

echo "APK: $APK"
echo "apk: done in $(( $(now) - started ))s"
