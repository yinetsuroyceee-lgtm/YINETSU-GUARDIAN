#!/bin/sh
# Prepare the two files that must be attached to a public GitHub Release.
# Usage: sh prepare-release.sh /path/to/Yinetsu-Guardian.apk
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
APK_INPUT=${1:-}
if [ -z "$APK_INPUT" ]; then
  for candidate in \
    "$ROOT/app/build/outputs/apk/debug/app-debug.apk" \
    "$ROOT/app/build/manual/Yinetsu-Guardian-1.0.0-beta-release.apk"; do
    if [ -f "$candidate" ]; then APK_INPUT=$candidate; break; fi
  done
fi
[ -n "$APK_INPUT" ] && [ -f "$APK_INPUT" ] || { echo "Usage: sh prepare-release.sh /path/to/Yinetsu-Guardian.apk" >&2; exit 1; }
VERSION_CODE=$(sed -n 's/^[[:space:]]*versionCode[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$ROOT/app/build.gradle" | head -n 1)
VERSION_NAME=$(sed -n "s/^[[:space:]]*versionName[[:space:]]*'\\([^']*\\)'.*/\\1/p" "$ROOT/app/build.gradle" | head -n 1)
[ -n "$VERSION_CODE" ] && [ -n "$VERSION_NAME" ] || { echo "Could not read versionCode/versionName from app/build.gradle" >&2; exit 1; }
mkdir -p "$ROOT/release"
APK_NAME="Yinetsu-Guardian-${VERSION_NAME}.apk"
cp "$APK_INPUT" "$ROOT/release/$APK_NAME"
SHA256=$(sha256sum "$ROOT/release/$APK_NAME" | awk '{print $1}')
RELEASE_DATE=$(date -u +%Y-%m-%d)
cat > "$ROOT/release/update.json" <<JSON
{
  "versionName": "$VERSION_NAME",
  "versionCode": $VERSION_CODE,
  "apkFile": "$APK_NAME",
  "sha256": "$SHA256",
  "releaseDate": "$RELEASE_DATE",
  "minSdk": 23,
  "required": false,
  "changelog": "See the GitHub Release notes."
}
JSON
printf '\nRelease files prepared:\n  %s\n  %s\n\nAttach BOTH files to the same GitHub Release.\n' "$ROOT/release/$APK_NAME" "$ROOT/release/update.json"
