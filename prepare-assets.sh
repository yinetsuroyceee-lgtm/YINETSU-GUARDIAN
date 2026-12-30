#!/bin/sh
# Prepares everything the in-app patcher needs inside the APK assets:
#   assets/patchlib/classes*.dex   - baksmali + smali + apksig, pre-dexed for Android
#   assets/payload/smali.zip       - the Yinetsu payload classes (smali source)
#   assets/native/<abi>/*.so       - the native memory engine per ABI
#   assets/signing/yinetsu.p12     - signing key for patched APKs
#
# Every step is skipped when its inputs did not change: the patchlib dexing is
# the slowest part of this script and it only changes when the tool jars change.
set -eu

ROOT=$(cd "$(dirname "$0")" && pwd)
ASSETS="$ROOT/app/src/main/assets"
OUT="$ROOT/app/build/assets-stage"
STAMP_DIR="$ROOT/app/build/stamps"

fail() { echo "prepare-assets: $*" >&2; exit 1; }
latest_dir() {
    for candidate in "$@"; do
        [ -d "$candidate" ] && printf '%s\n' "$candidate"
    done | sort -V | tail -n 1
}
now() { date +%s; }

D8=$(for candidate in /usr/lib/android-sdk/build-tools/*/d8 "$HOME"/android-sdk/build-tools/*/d8; do
    [ -x "$candidate" ] && printf '%s\n' "$candidate"
done | sort -V | tail -n 1)
[ -x "$D8" ] || fail "d8 is missing"

JARS="/usr/share/java/baksmali.jar
/usr/share/java/smali.jar
/usr/share/java/dexlib2.jar
/usr/share/java/smali-util.jar
/usr/share/java/guava.jar
/usr/share/java/commons-cli.jar
/usr/share/java/commons-io.jar
/usr/share/java/commons-lang3.jar
/usr/share/java/commons-text.jar
/usr/share/java/jcommander.jar
/usr/share/java/antlr3-runtime.jar"

APKSIGNER=$(ls -1 /usr/lib/android-sdk/build-tools/*/lib/apksigner.jar "$HOME"/android-sdk/build-tools/*/lib/apksigner.jar 2>/dev/null | sort -V | tail -n 1)
[ -n "$APKSIGNER" ] && [ -f "$APKSIGNER" ] || fail "apksigner.jar not found"

started=$(now)
mkdir -p "$STAMP_DIR" "$OUT/patchlib" "$OUT/assets/patchlib" "$OUT/assets/payload" "$OUT/assets/native" "$OUT/assets/signing"

# ---- the patch libraries -------------------------------------------------
PATCH_STAMP="$STAMP_DIR/patchlib.stamp"
PATCH_HASH=$({ sha256sum $JARS "$APKSIGNER" "$D8" 2>/dev/null; } | sha256sum | cut -d' ' -f1)
if [ "$PATCH_HASH" = "$(cat "$PATCH_STAMP" 2>/dev/null || true)" ] &&
   ls "$OUT"/patchlib/classes*.dex >/dev/null 2>&1; then
    echo "dexing patch libraries: up to date"
else
    echo "dexing patch libraries"
    # shellcheck disable=SC2086
    "$D8" --min-api 23 --lib /usr/lib/android-sdk/platforms/android-34/android.jar \
        --output "$OUT/patchlib" $JARS "$APKSIGNER"
    printf '%s' "$PATCH_HASH" > "$PATCH_STAMP.tmp"
    mv "$PATCH_STAMP.tmp" "$PATCH_STAMP"
fi
cp "$OUT"/patchlib/classes*.dex "$OUT/assets/patchlib/"

# ---- the payload smali ---------------------------------------------------
SMALI_SRC="$ROOT/payload/build/smali"
SMALI_ZIP="$OUT/assets/payload/smali.zip"
if [ -d "$SMALI_SRC" ]; then
    if [ -f "$SMALI_ZIP" ] &&
       [ -z "$(find "$SMALI_SRC" -type f -newer "$SMALI_ZIP" -print -quit)" ]; then
        echo "packaging payload smali: up to date"
    else
        echo "packaging payload smali"
        rm -f "$SMALI_ZIP"
        (cd "$SMALI_SRC" && zip -q -r "$SMALI_ZIP" .)
    fi
else
    fail "payload smali is missing: $SMALI_SRC (run build-payload.sh first)"
fi

# ---- the native engine ---------------------------------------------------
echo "copying native engine"
rm -rf "$OUT/assets/native"
mkdir -p "$OUT/assets/native"
for abi in arm64-v8a armeabi-v7a x86_64 x86; do
    source="$ROOT/payload/build/native/lib/$abi/libyinetsu_native.so"
    [ -f "$source" ] || continue
    mkdir -p "$OUT/assets/native/$abi"
    cp "$source" "$OUT/assets/native/$abi/libyinetsu_native.so"
done

# ---- the engine version ---------------------------------------------------
# The version travels WITH the engine. The app compares the version of the
# target with the version it really injects, and a hardcoded constant in the
# app drifted once: the app called a target with the old engine "FAST SCANNER
# READY" and the user waited a minute per refine without any warning.
ENGINE_VERSION=""
for abi in arm64-v8a armeabi-v7a; do
    source="$ROOT/payload/build/native/lib/$abi/libyinetsu_native.so"
    [ -f "$source" ] || continue
    # The minor number can have more than one digit (5.4.10-clockfix), so the
    # pattern takes a digit run and not a single digit.
    # The tag can carry more than one word ("5.4.13-universal-ads"), so the
    # pattern takes the whole tail and not only the letters up to the dash.
    ENGINE_VERSION=$(grep -ao '5\.[0-9][0-9]*\.[0-9][0-9]*-[a-z0-9][a-z0-9-]*' "$source" 2>/dev/null | head -n 1 || true)
    [ -n "$ENGINE_VERSION" ] && break
done
if [ -n "$ENGINE_VERSION" ]; then
    printf '%s\n' "$ENGINE_VERSION" > "$OUT/assets/native/engine_version.txt"
    echo "engine version: $ENGINE_VERSION"
else
    fail "the engine version could not be read from the native engine"
fi

# ---- the signing key -----------------------------------------------------
# The key must STAY THE SAME for every build.
#
# A new key per build means every patched APK has a different signature, so
# an update can never be installed over the previous build: Android refuses
# it with INSTALL_FAILED_UPDATE_INCOMPATIBLE and the game data would be lost
# to an uninstall. The canonical key lives in the assets folder and is only
# created when it is really missing.
KEYSTORE="$ASSETS/signing/yinetsu.p12"
mkdir -p "$(dirname "$KEYSTORE")"
if [ ! -f "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" -storetype PKCS12 -storepass yinetsu \
        -keypass yinetsu -alias yinetsu -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Yinetsu Patcher,O=Yinetsu Guardian,C=PH"
    echo "signing key created: $KEYSTORE"
else
    echo "signing key kept: $KEYSTORE"
fi
cp "$KEYSTORE" "$OUT/assets/signing/yinetsu.p12"

mkdir -p "$ASSETS"
# The signing folder is NOT wiped: the key has to survive the build.
rm -rf "$ASSETS/patchlib" "$ASSETS/payload" "$ASSETS/native"
cp -r "$OUT/assets/patchlib" "$ASSETS/patchlib"
cp -r "$OUT/assets/payload" "$ASSETS/payload"
cp -r "$OUT/assets/native" "$ASSETS/native"

du -sh "$ASSETS"/* 2>/dev/null || true
echo "assets ready in $ASSETS"
echo "assets: done in $(( $(now) - started ))s"
