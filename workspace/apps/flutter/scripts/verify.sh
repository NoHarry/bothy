#!/usr/bin/env bash
set -euo pipefail

# Portable verification runner for Bothy Mobile (Flutter Phone Edition).
# Resolves `flutter` from PATH and runs static analysis, Dart tests,
# Android host bridge/device-channel unit tests, and debug/release APK builds.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FLUTTER_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

if ! command -v flutter >/dev/null 2>&1; then
  echo "Error: 'flutter' not found on PATH. Add the Flutter SDK bin directory to PATH and retry." >&2
  exit 1
fi

SKIP_APK=0
for arg in "$@"; do
  case "$arg" in
    --skip-apk)
      SKIP_APK=1
      ;;
    -h|--help)
      echo "Usage: $(basename "$0") [--skip-apk]"
      echo "Runs flutter analyze, flutter test, Android :app:testDebugUnitTest, and debug/release APK builds."
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

cd "${FLUTTER_DIR}"

echo "==> [1/5] flutter analyze"
flutter analyze

echo "==> [2/5] flutter test"
flutter test

echo "==> [3/5] android/gradlew :app:testDebugUnitTest"
(cd "${FLUTTER_DIR}/android" && ./gradlew :app:testDebugUnitTest)

if [ "${SKIP_APK}" -eq 1 ]; then
  echo "==> Skipping APK builds (--skip-apk)"
  exit 0
fi

echo "==> [4/5] flutter build apk --debug"
flutter build apk --debug

echo "==> [5/5] flutter build apk --release"
flutter build apk --release

echo "==> All Bothy Mobile Flutter checks passed."
