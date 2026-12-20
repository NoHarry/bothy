#!/usr/bin/env bash
set -euo pipefail

export PATH="/opt/homebrew/bin:/usr/local/bin:$PATH"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
IOS_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ANDROID_DIR="$(cd "$IOS_DIR/../android" && pwd)"

MODE="${1:---all}"

run_build() {
  plutil -lint "$IOS_DIR/BothyKmp.xcodeproj/project.pbxproj"
  "$SCRIPT_DIR/build_kmp_ui.sh"
}

find_iphone_simulator_udid() {
  python3 - <<'PY'
import json
import subprocess
import sys

raw = subprocess.check_output(
    ["xcrun", "simctl", "list", "devices", "available", "-j"],
    text=True,
)
data = json.loads(raw)
candidates = []
for runtime, devices in data.get("devices", {}).items():
    if "iOS" not in runtime:
        continue
    for device in devices:
        if device.get("isAvailable") and "iPhone" in device.get("name", ""):
            booted_rank = 0 if device.get("state") == "Booted" else 1
            candidates.append((booted_rank, device.get("name", ""), device["udid"]))
candidates.sort()
if not candidates:
    sys.exit(1)
print(candidates[0][2])
PY
}

run_test() {
  (
    cd "$ANDROID_DIR"
    ./gradlew \
      :bothy-client:iosSimulatorArm64Test \
      :bothy-ui:iosSimulatorArm64Test \
      :bothy-mobile-core:iosSimulatorArm64Test \
      :agent-app-cards:iosSimulatorArm64Test \
      :agent-app-pages:iosSimulatorArm64Test \
      :agent-app-memory:iosSimulatorArm64Test \
      :agent-app-images:iosSimulatorArm64Test \
      --max-workers=2
  )

  if ! command -v xcodebuild >/dev/null 2>&1 || ! xcodebuild -version >/dev/null 2>&1; then
    echo "error: xcodebuild is required on macOS to verify workspace/apps/ios/BothyKmp.xcodeproj" >&2
    exit 1
  fi

  local sim_udid
  if ! sim_udid="$(find_iphone_simulator_udid)"; then
    echo "error: no available iPhone iOS Simulator device found via xcrun simctl" >&2
    exit 1
  fi

  xcodebuild \
    -project "$IOS_DIR/BothyKmp.xcodeproj" \
    -scheme BothyKmp \
    -sdk iphonesimulator \
    -destination "id=$sim_udid" \
    -derivedDataPath "$IOS_DIR/build/DerivedData" \
    test
}

case "$MODE" in
  --build)
    run_build
    ;;
  --test)
    run_test
    ;;
  --all)
    run_build
    run_test
    ;;
  *)
    echo "Usage: $0 [--build|--test|--all]" >&2
    exit 2
    ;;
esac
