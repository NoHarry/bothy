#!/usr/bin/env bash
set -euo pipefail

# Unset git hook environment variables so Flutter's internal SDK version check inspects
# the Flutter SDK git repository rather than the outer repo during git pre-push hooks.
unset GIT_DIR GIT_WORK_TREE GIT_INDEX_FILE GIT_COMMON_DIR GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES GIT_PREFIX

# Portable verification runner for Bothy Mobile (Flutter Phone Edition).
# Resolves `flutter` from PATH, uses the tracked Android workspace Gradle wrapper
# (working cleanly on a fresh checkout without untracked flutter/android/gradlew),
# and runs static analysis, Dart tests, Android host unit tests, and APK builds.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
FLUTTER_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
ANDROID_WORKSPACE_DIR="$(cd "${FLUTTER_DIR}/../android" && pwd)"
ANDROID_GRADLEW="${ANDROID_WORKSPACE_DIR}/gradlew"

if ! command -v flutter >/dev/null 2>&1; then
  echo "Error: 'flutter' not found on PATH. Add the Flutter SDK bin directory to PATH and retry." >&2
  exit 1
fi

if [ ! -x "${ANDROID_GRADLEW}" ]; then
  echo "Error: tracked Android workspace Gradle wrapper not found at ${ANDROID_GRADLEW}." >&2
  exit 1
fi

SKIP_APK=0
APK_ONLY=0
for arg in "$@"; do
  case "$arg" in
    --skip-apk)
      SKIP_APK=1
      ;;
    --apk-only)
      APK_ONLY=1
      ;;
    -h|--help)
      echo "Usage: $(basename "$0") [--skip-apk | --apk-only]"
      echo "Runs flutter pub get, flutter analyze, flutter test, Android :app:testDebugUnitTest, and debug/release APK builds."
      exit 0
      ;;
    *)
      echo "Unknown option: $arg" >&2
      exit 2
      ;;
  esac
done

if [ "${SKIP_APK}" -eq 1 ] && [ "${APK_ONLY}" -eq 1 ]; then
  echo "Error: --skip-apk and --apk-only cannot be combined." >&2
  exit 2
fi

resolve_flutter_sdk() {
  local flutter_bin
  flutter_bin="$(command -v flutter)"
  if command -v python3 >/dev/null 2>&1; then
    python3 -c 'import os, sys; print(os.path.dirname(os.path.dirname(os.path.realpath(sys.argv[1]))))' "${flutter_bin}"
  elif command -v readlink >/dev/null 2>&1; then
    local resolved
    resolved="$(readlink -f "${flutter_bin}" 2>/dev/null || echo "${flutter_bin}")"
    (cd "$(dirname "${resolved}")/.." && pwd)
  else
    (cd "$(dirname "${flutter_bin}")/.." && pwd)
  fi
}

ensure_android_local_properties() {
  local props_file="${FLUTTER_DIR}/android/local.properties"
  local flutter_sdk
  flutter_sdk="$(resolve_flutter_sdk)"
  export FLUTTER_ROOT="${FLUTTER_ROOT:-${flutter_sdk}}"

  local android_sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
  if [ -z "${android_sdk}" ] && [ -f "${ANDROID_WORKSPACE_DIR}/local.properties" ]; then
    android_sdk="$(sed -n 's/^sdk\.dir=//p' "${ANDROID_WORKSPACE_DIR}/local.properties" | head -n 1 | tr -d '\r')"
  fi
  if [ -z "${android_sdk}" ] && [ -d "${HOME}/Android/Sdk" ]; then
    android_sdk="${HOME}/Android/Sdk"
  fi

  if [ ! -f "${props_file}" ]; then
    {
      echo "flutter.sdk=${flutter_sdk}"
      if [ -n "${android_sdk}" ]; then
        echo "sdk.dir=${android_sdk}"
      fi
    } > "${props_file}"
  elif ! grep -q '^flutter\.sdk=' "${props_file}"; then
    echo "flutter.sdk=${flutter_sdk}" >> "${props_file}"
  fi
}

cd "${FLUTTER_DIR}"

if [ "${APK_ONLY}" -eq 0 ]; then
  echo "==> [1/5] flutter pub get & analyze"
  flutter pub get
  flutter analyze

  echo "==> [2/5] flutter test"
  flutter test

  echo "==> [3/5] Android host :app:testDebugUnitTest (via tracked workspace/apps/android/gradlew)"
  ensure_android_local_properties
  "${ANDROID_GRADLEW}" -p "${FLUTTER_DIR}/android" :app:testDebugUnitTest
fi

if [ "${SKIP_APK}" -eq 1 ]; then
  echo "==> Skipping APK builds (--skip-apk)"
  exit 0
fi

ensure_android_local_properties

echo "==> [4/5] flutter build apk --debug"
flutter build apk --debug

echo "==> [5/5] flutter build apk --release"
flutter build apk --release

echo "==> All Bothy Mobile Flutter checks passed."
