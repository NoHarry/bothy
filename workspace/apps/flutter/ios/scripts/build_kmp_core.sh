#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IOS_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ANDROID_DIR="$(cd "$IOS_DIR/../../android" && pwd)"

CONFIG_LOWER="$(printf '%s' "${CONFIGURATION:-Debug}" | tr '[:upper:]' '[:lower:]')"
if [[ "$CONFIG_LOWER" == "release" || "$CONFIG_LOWER" == "profile" ]]; then
  GRADLE_TASK=":bothy-mobile-core:assembleBothyMobileCoreReleaseXCFramework"
  OUT_VARIANT="release"
else
  GRADLE_TASK=":bothy-mobile-core:assembleBothyMobileCoreDebugXCFramework"
  OUT_VARIANT="debug"
fi

SRC_XCFRAMEWORK="$ANDROID_DIR/bothy-mobile-core/build/XCFrameworks/$OUT_VARIANT/BothyMobileCore.xcframework"
DST_DIR="$IOS_DIR/Frameworks"
DST_XCFRAMEWORK="$DST_DIR/BothyMobileCore.xcframework"

if [[ "${BOTHY_SKIP_KMP_GRADLE:-0}" != "1" ]]; then
  (cd "$ANDROID_DIR" && ./gradlew "$GRADLE_TASK" --max-workers=2)
fi

if [[ ! -d "$SRC_XCFRAMEWORK" ]]; then
  echo "error: BothyMobileCore.xcframework not found at $SRC_XCFRAMEWORK" >&2
  exit 1
fi

mkdir -p "$DST_DIR"
rm -rf "$DST_XCFRAMEWORK"
cp -R "$SRC_XCFRAMEWORK" "$DST_XCFRAMEWORK"
