#!/usr/bin/env bash
set -euo pipefail

# Builds and stages/packs a prerelease @noharry/bothy beta tarball using either:
#   1. A local source checkout of kmp-agent-runtime via --agent-runtime-dir (-PagentRuntimeDir)
#   2. A locally published Maven snapshot via --agent-runtime-version (mavenLocal())
# Zero Maven Central quota required.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DESKTOP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_DIR="$(cd "$DESKTOP_DIR/../../.." && pwd)"

OUT_DIR="$DESKTOP_DIR/build/npm-beta-dist"
STAGE_ONLY_DIR=""
VERSION=""
AGENT_RUNTIME_DIR=""
AGENT_RUNTIME_VERSION=""
SKIP_BUILD=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out) OUT_DIR="$2"; shift 2 ;;
    --stage-only) STAGE_ONLY_DIR="$2"; shift 2 ;;
    --version) VERSION="$2"; shift 2 ;;
    --agent-runtime-dir) AGENT_RUNTIME_DIR="$2"; shift 2 ;;
    --agent-runtime-version) AGENT_RUNTIME_VERSION="$2"; shift 2 ;;
    --skip-build) SKIP_BUILD=1; shift ;;
    -h|--help)
      cat <<EOF
Usage: $0 [options]
  --version <semver>              Prerelease semver (default: <sdk>-beta.<UTC-timestamp>)
  --agent-runtime-dir <path>      Local kmp-agent-runtime checkout (composite build)
  --agent-runtime-version <ver>   Local mavenLocal() runtime version (e.g. 1.1.0-SNAPSHOT)
  --stage-only <dir>              Stage unpacked npm package directory (for npm publish --tag beta)
  --out <dir>                     Output directory for packed .tgz (default: build/npm-beta-dist)
  --skip-build                    Reuse existing installDist artifacts
EOF
      exit 0
      ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

DEFAULT_SDK_VERSION="$(grep -m1 '^agentRuntimeVersion=' "$DESKTOP_DIR/gradle.properties" | cut -d= -f2- | tr -d '\r' || echo '1.1.0-SNAPSHOT')"
EFFECTIVE_SDK_VERSION="${AGENT_RUNTIME_VERSION:-$DEFAULT_SDK_VERSION}"

# Auto-detect sibling android-agent-runtime checkout if neither flag was explicitly supplied.
if [[ -z "$AGENT_RUNTIME_DIR" && -z "$AGENT_RUNTIME_VERSION" ]]; then
  for candidate in "$REPO_DIR/../android-agent-runtime" "$REPO_DIR/../kmp-agent-runtime"; do
    if [[ -f "$candidate/settings.gradle.kts" ]]; then
      AGENT_RUNTIME_DIR="$(cd "$candidate" && pwd)"
      break
    fi
  done
fi

GRADLE_FLAGS=("-PbothyDesktopGui=false")
RUNTIME_SOURCE="mavenLocal"
RUNTIME_COMMIT="unknown"

if [[ -n "$AGENT_RUNTIME_DIR" ]]; then
  AGENT_RUNTIME_DIR="$(cd "$AGENT_RUNTIME_DIR" && pwd)"
  if [[ ! -f "$AGENT_RUNTIME_DIR/settings.gradle.kts" ]]; then
    echo "Error: invalid --agent-runtime-dir '$AGENT_RUNTIME_DIR' (settings.gradle.kts missing)." >&2
    exit 1
  fi
  GRADLE_FLAGS+=("-PagentRuntimeDir=$AGENT_RUNTIME_DIR")
  RUNTIME_SOURCE="composite-checkout"
  RUNTIME_COMMIT="$(git -C "$AGENT_RUNTIME_DIR" rev-parse HEAD 2>/dev/null || echo unknown)"
  if [[ -f "$AGENT_RUNTIME_DIR/gradle.properties" ]]; then
    CHECKOUT_VER="$(grep -m1 '^VERSION_NAME=' "$AGENT_RUNTIME_DIR/gradle.properties" | cut -d= -f2- | tr -d '\r' || true)"
    if [[ -n "$CHECKOUT_VER" ]]; then
      EFFECTIVE_SDK_VERSION="$CHECKOUT_VER"
    fi
  fi
else
  GRADLE_FLAGS+=("-PagentRuntimeDir=" "-PagentRuntimeVersion=$EFFECTIVE_SDK_VERSION")
fi

if [[ -z "$VERSION" ]]; then
  BASE_SEMVER="${EFFECTIVE_SDK_VERSION%%-*}"
  VERSION="${BASE_SEMVER}-beta.$(date -u +%Y%m%d%H%M%S)"
fi

if [[ "$SKIP_BUILD" -eq 0 ]]; then
  (cd "$DESKTOP_DIR" && ./gradlew :bothy-desktop-server:installDist :bothy-tui:installDist "${GRADLE_FLAGS[@]}")
fi

if [[ -n "$STAGE_ONLY_DIR" ]]; then
  bash "$SCRIPT_DIR/pack.sh" --version "$VERSION" --skip-build --stage-only "$STAGE_ONLY_DIR"
  TARGET_META="$STAGE_ONLY_DIR/build-meta.json"
  python3 - "$TARGET_META" "$EFFECTIVE_SDK_VERSION" "$RUNTIME_SOURCE" "$RUNTIME_COMMIT" <<'PY'
import json, pathlib, sys
meta_path, sdk_ver, source, commit = sys.argv[1:5]
p = pathlib.Path(meta_path)
meta = json.loads(p.read_text(encoding="utf-8"))
meta["channel"] = "beta"
meta["agentRuntimeVersion"] = sdk_ver
meta["agentRuntimeSource"] = source
meta["agentRuntimeCommit"] = commit
p.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
PY
  echo "  Channel : beta"
  echo "  Runtime : $EFFECTIVE_SDK_VERSION ($RUNTIME_SOURCE @ ${RUNTIME_COMMIT:0:12})"
  exit 0
fi

# /tmp is a symlink on macOS. Use its physical path only for our own temporary directory.
TMP_STAGE="$(cd -P /tmp && mktemp -d "$PWD/bothy-npm-beta.XXXXXX")"
trap 'rm -rf "$TMP_STAGE"' EXIT

bash "$SCRIPT_DIR/pack.sh" --version "$VERSION" --skip-build --stage-only "$TMP_STAGE"
python3 - "$TMP_STAGE/build-meta.json" "$EFFECTIVE_SDK_VERSION" "$RUNTIME_SOURCE" "$RUNTIME_COMMIT" <<'PY'
import json, pathlib, sys
meta_path, sdk_ver, source, commit = sys.argv[1:5]
p = pathlib.Path(meta_path)
meta = json.loads(p.read_text(encoding="utf-8"))
meta["channel"] = "beta"
meta["agentRuntimeVersion"] = sdk_ver
meta["agentRuntimeSource"] = source
meta["agentRuntimeCommit"] = commit
p.write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
PY

mkdir -p "$OUT_DIR"
PACKED_NAME="$(cd "$TMP_STAGE" && npm pack --silent --pack-destination "$TMP_STAGE" | tail -n 1)"
LATEST_PATH="$OUT_DIR/bothy-beta-latest.tgz"
VERSIONED_PATH="$OUT_DIR/$PACKED_NAME"
cp -f "$TMP_STAGE/$PACKED_NAME" "$VERSIONED_PATH"
mv -f "$TMP_STAGE/$PACKED_NAME" "$LATEST_PATH"
cp -f "$SCRIPT_DIR/README.md" "$OUT_DIR/README.md"
cp -f "$SCRIPT_DIR/config.example.json" "$OUT_DIR/config.example.json"

if command -v sha256sum >/dev/null 2>&1; then
  SHA256="$(sha256sum "$LATEST_PATH" | awk '{print $1}')"
else
  SHA256="$(shasum -a 256 "$LATEST_PATH" | awk '{print $1}')"
fi
printf '%s  bothy-beta-latest.tgz\n' "$SHA256" > "$OUT_DIR/SHA256SUMS.txt"

echo "Packed beta npm release:"
echo "  Version : $VERSION"
echo "  Channel : beta"
echo "  Runtime : $EFFECTIVE_SDK_VERSION ($RUNTIME_SOURCE @ ${RUNTIME_COMMIT:0:12})"
echo "  Archive : $LATEST_PATH"
echo "  File    : $VERSIONED_PATH"
echo "  SHA-256 : $SHA256"
echo "  Publish : npm publish --access public --tag beta \"$VERSIONED_PATH\""
