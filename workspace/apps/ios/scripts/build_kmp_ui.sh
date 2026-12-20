#!/usr/bin/env bash
set -euo pipefail

export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IOS_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ANDROID_DIR="$(cd "$IOS_DIR/../android" && pwd)"

CONFIG_LOWER="$(printf '%s' "${CONFIGURATION:-Debug}" | tr '[:upper:]' '[:lower:]')"
if [[ "$CONFIG_LOWER" == "release" ]]; then
  GRADLE_TASK=":bothy-ios-framework:assembleBothyMobileUiReleaseXCFramework"
  OUT_VARIANT="release"
else
  GRADLE_TASK=":bothy-ios-framework:assembleBothyMobileUiDebugXCFramework"
  OUT_VARIANT="debug"
fi

SRC_XCFRAMEWORK="$ANDROID_DIR/bothy-ios-framework/build/XCFrameworks/$OUT_VARIANT/BothyMobileUi.xcframework"
DST_DIR="$IOS_DIR/Frameworks"
DST_XCFRAMEWORK="$DST_DIR/BothyMobileUi.xcframework"

if [[ "${BOTHY_SKIP_KMP_GRADLE:-0}" != "1" ]]; then
  # Redirect Gradle I/O to a regular file so any spawned Gradle daemon never inherits
  # Xcode Scheme PreAction's stdout/stderr pipe and stalls xcodebuild after exit.
  LOG_FILE="$(mktemp "${TMPDIR:-/tmp}/bothy-kmp-ui-build.XXXXXX")"
  trap 'rm -f "$LOG_FILE"' EXIT
  if ! (cd "$ANDROID_DIR" && ./gradlew "$GRADLE_TASK" --max-workers=2 </dev/null >"$LOG_FILE" 2>&1); then
    cat "$LOG_FILE" >&2
    exit 1
  fi
  cat "$LOG_FILE"
fi

if [[ ! -d "$SRC_XCFRAMEWORK" ]]; then
  echo "error: BothyMobileUi.xcframework not found at $SRC_XCFRAMEWORK" >&2
  exit 1
fi

mkdir -p "$DST_DIR"
rm -rf "$DST_XCFRAMEWORK"
cp -R "$SRC_XCFRAMEWORK" "$DST_XCFRAMEWORK"
