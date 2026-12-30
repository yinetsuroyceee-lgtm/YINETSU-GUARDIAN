#!/bin/sh
# Host regression test for the REMOVE ADS option.
#
# It builds real smali fixtures of an ad SDK, runs the single pass of the
# patch engine over them and assembles the result with the real smali tool:
# the output has to be valid smali, not only valid looking text.
set -eu

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d /tmp/yinetsu-ad-strip.XXXXXX)
JAVAC=${JAVAC:-javac}

trap 'rm -rf "$WORK"' EXIT INT TERM

SMALI_JAR=/usr/share/java/smali.jar
[ -f "$SMALI_JAR" ] || { echo "run_ad_strip_test: smali.jar not found" >&2; exit 1; }

"$JAVAC" -source 8 -target 8 -Xlint:-options \
    -d "$WORK" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AdStripper.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/AdConfigWriter.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/SignatureCallRewriter.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/PlayWallGuard.java" \
    "$ROOT/app/src/main/java/com/yinetsu/studio/patch/SmaliPass.java" \
    "$ROOT/tools/AdStripperTest.java"

java -cp "$WORK" AdStripperTest "$WORK"

# ---- the rewritten smali really assembles -------------------------------
mkdir -p "$WORK/dex"
java -jar "$SMALI_JAR" assemble "$WORK/assembled-src" -o "$WORK/dex/classes.dex" >/dev/null
[ -s "$WORK/dex/classes.dex" ] || { echo "the rewritten smali produced no dex" >&2; exit 1; }
echo "REWRITE OK (the rewritten tree assembled)"

# ---- the generated ad switch really assembles ---------------------------
mkdir -p "$WORK/config-src/com/yinetsu/inject"
cp "$WORK/payload/com/yinetsu/inject/AdConfig.smali" "$WORK/config-src/com/yinetsu/inject/AdConfig.smali"
java -jar "$SMALI_JAR" assemble "$WORK/config-src" -o "$WORK/dex/adconfig.dex" >/dev/null
[ -s "$WORK/dex/adconfig.dex" ] || { echo "the ad switch produced no dex" >&2; exit 1; }
echo "AD CONFIG OK (the generated switch assembled)"
