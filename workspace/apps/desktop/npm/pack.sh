#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DESKTOP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_DIR="$(cd "$DESKTOP_DIR/../../.." && pwd)"

OUT_DIR="$DESKTOP_DIR/build/npm-dist"
STAGE_ONLY_DIR=""
VERSION=""
SKIP_BUILD=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out) OUT_DIR="$2"; shift 2 ;;
    --stage-only) STAGE_ONLY_DIR="${2:?--stage-only requires a directory}"; shift 2 ;;
    --version) VERSION="$2"; shift 2 ;;
    --skip-build) SKIP_BUILD=1; shift ;;
    -h|--help)
      echo "Usage: $0 [--out <dir>] [--stage-only <dir>] [--version <semver>] [--skip-build]"
      exit 0
      ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

validate_stage_only() {
  python3 - "$STAGE_ONLY_DIR" "$REPO_DIR" "$DESKTOP_DIR" <<'PY'
import os, sys
from pathlib import Path

raw, repo, desktop = sys.argv[1:]
target = Path.cwd() / Path(raw).expanduser()
forbidden = {Path("/"), Path.home().resolve(), Path(repo).resolve(), Path(desktop).resolve()}

def validate(path):
    if path in forbidden or "\n" in str(path):
        sys.exit(f"Error: refusing unsafe --stage-only target '{raw}'.")
    # Walk before resolving so a link followed by '..' cannot disappear.
    current = Path(path.anchor)
    for part in path.parts[1:]:
        current = current.parent if part == ".." else current / part
        if os.path.lexists(current):
            if current.is_symlink():
                sys.exit(f"Error: refusing symlink in --stage-only target '{raw}'.")
            if not current.is_dir():
                sys.exit(f"Error: refusing non-directory in --stage-only target '{raw}'.")
    if os.path.lexists(path) and any(path.iterdir()):
        sys.exit(f"Error: refusing non-empty --stage-only directory '{raw}'.")

validate(target)
resolved = target.resolve()
validate(resolved)
print(resolved)
PY
}

if [[ -n "$STAGE_ONLY_DIR" ]]; then
  validate_stage_only >/dev/null
fi

if [[ "$SKIP_BUILD" -eq 0 ]]; then
  (cd "$DESKTOP_DIR" && ./gradlew :bothy-desktop-server:installDist :bothy-tui:installDist)
fi

TUI_DIST="$DESKTOP_DIR/bothy-tui/build/install/bothy-tui"
if [[ ! -d "$TUI_DIST/lib" ]]; then
  echo "Error: $TUI_DIST/lib not found. Run without --skip-build first." >&2
  exit 1
fi

BUILT_AT="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
if [[ -z "$VERSION" ]]; then
  VERSION="0.1.0-dev.$(date -u +%Y%m%d%H%M%S)"
fi

GIT_COMMIT="$(git -C "$REPO_DIR" rev-parse HEAD 2>/dev/null || echo unknown)"
TREE_STATUS="clean"
if [[ -n "$(git -C "$REPO_DIR" status --porcelain 2>/dev/null || true)" ]]; then
  TREE_STATUS="dirty"
fi
SDK_VERSION="$(grep -m1 '^agentRuntimeVersion=' "$DESKTOP_DIR/gradle.properties" | cut -d= -f2- | tr -d '\r' || echo '1.0.0')"

if [[ -n "$STAGE_ONLY_DIR" ]]; then
  # The build may have populated the destination since the initial check.
  STAGE="$(validate_stage_only)"
  mkdir -p "$STAGE"
else
  STAGE="$(mktemp -d /tmp/bothy-npm-pack.XXXXXX)"
  trap 'rm -rf "$STAGE"' EXIT
fi

cp -a "$SCRIPT_DIR/package.json" "$SCRIPT_DIR/AGENTS.md" "$SCRIPT_DIR/config.example.json" "$SCRIPT_DIR/README.md" "$STAGE/"
cp -a "$SCRIPT_DIR/bin" "$SCRIPT_DIR/scripts" "$STAGE/"
chmod 755 "$STAGE/bin/bothy.js" "$STAGE/bin/bothy-desktop-server.js"
mkdir -p "$STAGE/lib"
cp -a "$TUI_DIST/lib/." "$STAGE/lib/"

python3 - "$STAGE" "$VERSION" "$BUILT_AT" "$GIT_COMMIT" "$SDK_VERSION" "$TREE_STATUS" <<'PY'
import json, pathlib, sys
stage, version, built_at, git_commit, sdk_ver, tree_status = sys.argv[1:7]
root = pathlib.Path(stage)
pkg_path = root / "package.json"
pkg = json.loads(pkg_path.read_text(encoding="utf-8"))
pkg["version"] = version
pkg_path.write_text(json.dumps(pkg, indent=2) + "\n", encoding="utf-8")

meta = {
    "name": pkg["name"],
    "version": version,
    "builtAt": built_at,
    "gitCommit": git_commit,
    "agentRuntimeVersion": sdk_ver,
    "workingTreeStatus": tree_status,
}
(root / "build-meta.json").write_text(json.dumps(meta, indent=2) + "\n", encoding="utf-8")
PY

if [[ -n "$STAGE_ONLY_DIR" ]]; then
  echo "Staged npm release:"
  echo "  Version : $VERSION"
  echo "  Dir     : $STAGE"
  exit 0
fi

mkdir -p "$OUT_DIR"
PACKED_NAME="$(cd "$STAGE" && npm pack --silent --pack-destination "$STAGE" | tail -n 1)"
LATEST_PATH="$OUT_DIR/bothy-latest.tgz"
mv -f "$STAGE/$PACKED_NAME" "$LATEST_PATH"
cp -f "$SCRIPT_DIR/README.md" "$OUT_DIR/README.md"
cp -f "$SCRIPT_DIR/config.example.json" "$OUT_DIR/config.example.json"

if command -v sha256sum >/dev/null 2>&1; then
  SHA256="$(sha256sum "$LATEST_PATH" | awk '{print $1}')"
else
  SHA256="$(shasum -a 256 "$LATEST_PATH" | awk '{print $1}')"
fi
printf '%s  bothy-latest.tgz\n' "$SHA256" > "$OUT_DIR/SHA256SUMS.txt"

echo "Packed npm release:"
echo "  Version : $VERSION"
echo "  Archive : $LATEST_PATH"
echo "  SHA-256 : $SHA256"
