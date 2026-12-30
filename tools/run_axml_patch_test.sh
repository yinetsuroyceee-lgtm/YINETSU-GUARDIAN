#!/bin/sh
# Host regression test for the binary manifest patcher.
#
# A base APK that declares "android:requiredSplitTypes" (the "base__abi" type
# of the new AGP ABI splits) cannot be installed alone: the package manager
# answers with INSTALL_FAILED_MISSING_SPLIT. The patcher has to take that
# requirement out of the binary manifest, and the patched manifest has to stay
# a valid document.
#
# The test builds two fixtures with aapt2 (one that demands the splits, one
# that does not), runs the patcher over them and checks the result with aapt2
# again. When a real Play Store build is available it is patched too.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-axml.XXXXXX)
JAVAC=${JAVAC:-javac}
AAPT2=${AAPT2:-/usr/lib/android-sdk/build-tools/debian/aapt2}
ANDROID_JAR=${ANDROID_JAR:-/usr/lib/android-sdk/platforms/android-34/android.jar}

trap 'rm -rf "$WORK"' EXIT INT TERM

cat > "$WORK/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.example.fixture"
    android:versionCode="7"
    android:versionName="1.2.3"
    android:isSplitRequired="true"
    android:requiredSplitTypes="base__abi">
    <uses-split android:name="com.example.fixture.config.arm64_v8a"/>
    <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="36"/>
    <application android:label="Fixture">
        <activity android:name="com.example.fixture.MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>
    </application>
</manifest>
XML

cat > "$WORK/CleanManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.example.clean"
    android:versionCode="9"
    android:versionName="2.0">
    <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="36"/>
    <application android:label="Clean">
        <activity android:name="com.example.clean.MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity>
    </application>
</manifest>
XML

"$AAPT2" link -I "$ANDROID_JAR" --manifest "$WORK/AndroidManifest.xml" -o "$WORK/fixture.apk" \
    >/dev/null 2>&1
"$AAPT2" link -I "$ANDROID_JAR" --manifest "$WORK/CleanManifest.xml" -o "$WORK/clean.apk" \
    >/dev/null 2>&1

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK/classes" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AxmlPatcher.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AxmlReader.java" \
    "$ROOT/tools/AxmlPatchTest.java"

cat > "$WORK/AliasManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.example.alias"
    android:versionCode="3"
    android:versionName="1.0">
    <uses-sdk android:minSdkVersion="24" android:targetSdkVersion="36"/>
    <application android:label="Alias" android:name="com.example.alias.GameApplication">
        <activity android:name="com.example.alias.RealLauncher" android:exported="true"/>
        <activity-alias android:name="com.example.alias.Shortcut"
            android:targetActivity="com.example.alias.RealLauncher"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN"/>
                <category android:name="android.intent.category.LAUNCHER"/>
            </intent-filter>
        </activity-alias>
    </application>
</manifest>
XML

"$AAPT2" link -I "$ANDROID_JAR" --manifest "$WORK/AliasManifest.xml" -o "$WORK/alias.apk" \
    >/dev/null 2>&1

REAL=""
for candidate in \
    "/sdcard/YINETSU WORKSPACE/PATCHED/Pet Simulator - Surprise Eggs com.mini.pets.cute.animal.simulator.games Yinetsu.apk" \
    "/sdcard/YINETSU WORKSPACE/PATCHED/Zombie Tsunami net.mobigame.zombietsunami Yinetsu.apk" \
    "/sdcard/YINETSU WORKSPACE/PATCHED/Pou me.pou.app Yinetsu.apk"
do
    if [ -f "$candidate" ]; then
        REAL="$candidate"
        break
    fi
done

if [ -n "$REAL" ]; then
    java -cp "$WORK/classes" AxmlPatchTest "$WORK/fixture.apk" "$WORK/clean.apk" "$WORK/out" "$REAL" "$WORK/alias.apk"
else
    # No real package is around: the case is skipped and the test only runs
    # its own fixtures.
    java -cp "$WORK/classes" AxmlPatchTest "$WORK/fixture.apk" "$WORK/clean.apk" "$WORK/out" "$WORK/alias.apk"
fi

# The platform itself has to accept the patched manifest.
echo "== patched fixture, read back by aapt2 =="
"$AAPT2" dump xmltree --file AndroidManifest.xml "$WORK/out/patched-fixture.apk" \
    | grep -E "manifest|uses-split|requiredSplitTypes|isSplitRequired|versionCode|package=" \
    | head -12

if "$AAPT2" dump xmltree --file AndroidManifest.xml "$WORK/out/patched-fixture.apk" \
    | grep -qE "requiredSplitTypes|isSplitRequired|uses-split"; then
    echo "FAIL: the split requirement is still in the patched manifest"
    exit 1
fi
echo "ok: the patched manifest carries no split requirement"

if [ -n "$REAL" ]; then
    echo "== patched real manifest, read back by aapt2 =="
    "$AAPT2" dump xmltree --file AndroidManifest.xml "$WORK/out/patched-real.apk" \
        | grep -E "manifest |requiredSplitTypes|isSplitRequired|uses-split|package=" | head -8
    if "$AAPT2" dump xmltree --file AndroidManifest.xml "$WORK/out/patched-real.apk" \
        | grep -qE "requiredSplitTypes|isSplitRequired"; then
        echo "FAIL: the real manifest still demands the split"
        exit 1
    fi
    echo "ok: the real manifest installs on its own now"
fi
