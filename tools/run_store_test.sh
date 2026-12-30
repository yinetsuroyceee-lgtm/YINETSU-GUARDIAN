#!/bin/sh
# Runs the host tests of the SAVED LISTS store (5.7.0).
#
#   sh tools/run_store_test.sh
#
# The store is compiled from the real source: the parsing, the writing, the
# migration of a version 1 file and the list handling are checked on the
# host, without a phone.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=/tmp/ystore
rm -rf "$WORK"
mkdir -p "$WORK/src" "$WORK/classes"

cp "$ROOT/app/src/main/java/com/yinetsu/studio/ui/GgSavedLists.java" "$WORK/src/"
cp "$ROOT/app/src/main/java/com/yinetsu/studio/ui/GgMemValues.java" "$WORK/src/"
cp "$ROOT/tools/GgStoreTest.java" "$WORK/src/"

JAVAC=$(command -v javac)
for candidate in /usr/lib/jvm/java-17-openjdk-*/bin/javac; do
    [ -x "$candidate" ] && JAVAC="$candidate"
done

# The store mentions android.content.Context in its file methods, so the SDK
# stub is on the classpath. The test only calls the pure methods, so the stub
# is never executed.
ANDROID_JAR=${ANDROID_JAR:-$(ls -1d "$HOME"/android-sdk/platforms/android-* \
    /usr/lib/android-sdk/platforms/android-* 2>/dev/null | sort -V | tail -1)/android.jar}
[ -f "$ANDROID_JAR" ] || { echo "run_store_test: android.jar not found" >&2; exit 1; }

"$JAVAC" -nowarn -classpath "$ANDROID_JAR" -d "$WORK/classes" \
    "$WORK/src/GgSavedLists.java" "$WORK/src/GgMemValues.java" "$WORK/src/GgStoreTest.java"
java -cp "$WORK/classes:$ANDROID_JAR" GgStoreTest
