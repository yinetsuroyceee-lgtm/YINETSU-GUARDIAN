#!/bin/sh
# Builds the demo patch target (com.yinetsu.testtarget).
set -eu

ROOT=$(cd "$(dirname "$0")" && pwd)
SRC="$ROOT/testtarget"
OUT="$ROOT/testtarget/build"

fail() { echo "build-testtarget: $*" >&2; exit 1; }
latest_dir() {
    for candidate in "$@"; do
        [ -d "$candidate" ] && printf '%s\n' "$candidate"
    done | sort -V | tail -n 1
}

ANDROID_JAR=$(latest_dir /usr/lib/android-sdk/platforms/android-* "$HOME"/android-sdk/platforms/android-* 2>/dev/null || true)
ANDROID_JAR="$ANDROID_JAR/android.jar"
[ -f "$ANDROID_JAR" ] || fail "android.jar not found"

D8=$(for candidate in /usr/lib/android-sdk/build-tools/*/d8 "$HOME"/android-sdk/build-tools/*/d8; do
    [ -x "$candidate" ] && printf '%s\n' "$candidate"
done | sort -V | tail -n 1)
[ -x "$D8" ] || fail "d8 is missing"

JAVAC=$(command -v javac)
for candidate in /usr/lib/jvm/java-17-openjdk-*/bin/javac; do
    [ -x "$candidate" ] && JAVAC="$candidate"
done

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen"

aapt2 compile --dir "$SRC/res" -o "$OUT/res.zip"
aapt2 link -I "$ANDROID_JAR" --manifest "$SRC/AndroidManifest.xml" \
    --java "$OUT/gen" --min-sdk-version 23 --target-sdk-version 28 \
    --version-code 1 --version-name 1.0 -o "$OUT/base.apk" "$OUT/res.zip"

find "$SRC/src" "$OUT/gen" -name '*.java' | while IFS= read -r f; do printf '"%s"\n' "$f"; done > "$OUT/sources.txt"
"$JAVAC" -source 8 -target 8 -classpath "$ANDROID_JAR" -Xlint:-options -d "$OUT/classes" @"$OUT/sources.txt"
jar cf "$OUT/classes.jar" -C "$OUT/classes" .
"$D8" --min-api 23 --lib "$ANDROID_JAR" --output "$OUT/dex" "$OUT/classes.jar"

cp "$OUT/base.apk" "$OUT/unsigned.apk"
for dex in "$OUT"/dex/classes*.dex; do
    jar --update --file "$OUT/unsigned.apk" -C "$OUT/dex" "$(basename "$dex")"
done
zipalign -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

KEYSTORE=${KEYSTORE:-$HOME/.android/debug.keystore}
KS_ALIAS=${KS_ALIAS:-androiddebugkey}
KS_PASS=${KS_PASS:-android}
export KS_PASS
if [ ! -f "$KEYSTORE" ]; then
    mkdir -p "$(dirname "$KEYSTORE")"
    keytool -genkeypair -keystore "$KEYSTORE" -storepass "$KS_PASS" -keypass "$KS_PASS" \
        -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US"
fi

APK="$OUT/RetroWorldDemo.apk"
apksigner sign --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" \
    --ks-pass env:KS_PASS --key-pass env:KS_PASS --out "$APK" "$OUT/aligned.apk"
apksigner verify "$APK"
zipalign -c -p 4 "$APK"
echo "APK: $APK"
