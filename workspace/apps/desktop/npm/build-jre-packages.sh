#!/usr/bin/env bash
set -euo pipefail

# Cross-build minimal Eclipse Temurin 21 jlink JRE npm packages for all 5 desktop targets:
#   @noharry/bothy-jre-win32-x64
#   @noharry/bothy-jre-darwin-arm64
#   @noharry/bothy-jre-darwin-x64
#   @noharry/bothy-jre-linux-x64
#   @noharry/bothy-jre-linux-arm64
#
# Usage:
#   bash build-jre-packages.sh [--out <dir>] [--version <semver>] [--targets "win32-x64 darwin-arm64 ..."]

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DESKTOP_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
OUT_DIR="$DESKTOP_DIR/build/npm-jre-stage"
JRE_FEATURE="21"
PKG_VERSION=""
TARGETS="darwin-arm64 darwin-x64 win32-x64 linux-x64 linux-arm64"
MODULES="java.base,java.instrument,java.logging,java.management,java.naming,java.net.http,java.xml,jdk.charsets,jdk.crypto.ec,jdk.unsupported,jdk.zipfs"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --out) OUT_DIR="$2"; shift 2 ;;
    --version) PKG_VERSION="$2"; shift 2 ;;
    --targets) TARGETS="$2"; shift 2 ;;
    -h|--help)
      echo "Usage: $0 [--out <dir>] [--version <semver>] [--targets \"win32-x64 darwin-arm64 ...\"]"
      exit 0
      ;;
    *) echo "Unknown argument: $1" >&2; exit 2 ;;
  esac
done

HOST_OS="$(uname -s | tr '[:upper:]' '[:lower:]')"
HOST_ARCH="$(uname -m)"
case "$HOST_OS" in
  darwin) HOST_ADOPTIUM_OS="mac" ;;
  linux) HOST_ADOPTIUM_OS="linux" ;;
  *) echo "Unsupported build host OS: $HOST_OS (use macOS or Linux)" >&2; exit 1 ;;
esac
case "$HOST_ARCH" in
  arm64|aarch64) HOST_ADOPTIUM_ARCH="aarch64" ;;
  x86_64|amd64) HOST_ADOPTIUM_ARCH="x64" ;;
  *) echo "Unsupported build host arch: $HOST_ARCH" >&2; exit 1 ;;
esac

WORK="$(mktemp -d /tmp/bothy-jre-build.XXXXXX)"
trap 'rm -rf "$WORK"' EXIT

mkdir -p "$OUT_DIR"

python3 - "$JRE_FEATURE" "$HOST_ADOPTIUM_OS" "$HOST_ADOPTIUM_ARCH" "$TARGETS" "$WORK" <<'PY'
import hashlib, json, os, pathlib, sys, urllib.request

feat, host_os, host_arch, targets_raw, work_dir = sys.argv[1:6]
work = pathlib.Path(work_dir)
target_map = {
    "darwin-arm64": ("mac", "aarch64"),
    "darwin-x64": ("mac", "x64"),
    "win32-x64": ("windows", "x64"),
    "linux-x64": ("linux", "x64"),
    "linux-arm64": ("linux", "aarch64"),
}
requested = targets_raw.split()
needed = {(host_os, host_arch)}
for t in requested:
    if t not in target_map:
        raise SystemExit(f"Unsupported target: {t}")
    needed.add(target_map[t])

url = f"https://api.adoptium.net/v3/assets/latest/{feat}/hotspot?image_type=jdk"
req = urllib.request.Request(url, headers={"User-Agent": "bothy-jre-builder/1.0"})
with urllib.request.urlopen(req, timeout=30) as r:
    assets = json.load(r)

by_key = {}
for item in assets:
    b = item["binary"]
    k = (b["os"], b["architecture"])
    if k in needed:
        by_key[k] = {
            "release_name": item["release_name"],
            "semver": item["version"]["semver"],
            "major": item["version"]["major"],
            "minor": item["version"]["minor"],
            "security": item["version"]["security"],
            "url": b["package"]["link"],
            "name": b["package"]["name"],
            "sha256": b["package"]["checksum"],
        }

missing = needed - set(by_key.keys())
if missing:
    raise SystemExit(f"Missing Adoptium JDK assets for: {sorted(missing)}")

releases = {v["release_name"] for v in by_key.values()}
if len(releases) != 1:
    raise SystemExit(f"Cross-jlink requires identical JDK release across targets, got: {releases}")

manifest = {"host": [host_os, host_arch], "targets": {}, "assets": {}}
for k, info in sorted(by_key.items()):
    dest = work / info["name"]
    print(f"Downloading {info['name']} ({info['release_name']})...", flush=True)
    req_dl = urllib.request.Request(info["url"], headers={"User-Agent": "bothy-jre-builder/1.0"})
    h = hashlib.sha256()
    with urllib.request.urlopen(req_dl, timeout=300) as resp, open(dest, "wb") as out:
        while True:
            chunk = resp.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
            out.write(chunk)
    actual = h.hexdigest().lower()
    if actual != info["sha256"].lower():
        raise SystemExit(f"SHA-256 mismatch for {info['name']}: expected {info['sha256']}, got {actual}")
    info["local_path"] = str(dest)
    manifest["assets"][f"{k[0]}-{k[1]}"] = info

for t in requested:
    os_name, arch_name = target_map[t]
    manifest["targets"][t] = f"{os_name}-{arch_name}"

(work / "manifest.json").write_text(json.dumps(manifest, indent=2), encoding="utf-8")
PY

extract_jdk() {
  local archive="$1"
  local dest="$2"
  mkdir -p "$dest"
  case "$archive" in
    *.tar.gz|*.tgz) tar -xzf "$archive" -C "$dest" ;;
    *.zip) unzip -q "$archive" -d "$dest" ;;
    *) echo "Unsupported archive format: $archive" >&2; exit 1 ;;
  esac
  local home
  home="$(find "$dest" -maxdepth 4 -type d -name jmods | head -n 1)"
  if [[ -z "$home" ]]; then
    echo "Could not find jmods inside $archive" >&2
    exit 1
  fi
  dirname "$home"
}

HOST_KEY="${HOST_ADOPTIUM_OS}-${HOST_ADOPTIUM_ARCH}"
HOST_ARCHIVE="$(python3 -c "import json; print(json.load(open('$WORK/manifest.json'))['assets']['$HOST_KEY']['local_path'])")"
RELEASE_NAME="$(python3 -c "import json; print(json.load(open('$WORK/manifest.json'))['assets']['$HOST_KEY']['release_name'])")"
if [[ -z "$PKG_VERSION" ]]; then
  PKG_VERSION="$(python3 -c "import json; a=json.load(open('$WORK/manifest.json'))['assets']['$HOST_KEY']; print(f\"{a['major']}.{a['minor']}.{a['security']}\")")"
fi

echo "Extracting host JDK ($HOST_KEY / $RELEASE_NAME)..."
HOST_JDK_HOME="$(extract_jdk "$HOST_ARCHIVE" "$WORK/host-jdk")"
JLINK="$HOST_JDK_HOME/bin/jlink"
echo "Using jlink: $JLINK ($("$JLINK" --version))"

for target in $TARGETS; do
  npm_os="${target%-*}"
  npm_cpu="${target#*-}"
  asset_key="$(python3 -c "import json; print(json.load(open('$WORK/manifest.json'))['targets']['$target'])")"
  archive="$(python3 -c "import json; print(json.load(open('$WORK/manifest.json'))['assets']['$asset_key']['local_path'])")"

  echo "=== Building @noharry/bothy-jre-${target}@${PKG_VERSION} ==="
  if [[ "$asset_key" == "$HOST_KEY" ]]; then
    target_jdk_home="$HOST_JDK_HOME"
  else
    target_jdk_home="$(extract_jdk "$archive" "$WORK/target-$target")"
  fi

  pkg_dir="$OUT_DIR/bothy-jre-${target}"
  rm -rf "$pkg_dir"
  mkdir -p "$pkg_dir"

  "$JLINK" \
    --module-path "$target_jdk_home/jmods" \
    --add-modules "$MODULES" \
    --strip-debug \
    --no-man-pages \
    --no-header-files \
    --compress=zip-6 \
    --output "$pkg_dir/jre"

  if [[ "$npm_os" == "win32" ]]; then
    test -f "$pkg_dir/jre/bin/java.exe"
    test -f "$pkg_dir/jre/bin/server/jvm.dll"
  else
    chmod 755 "$pkg_dir/jre/bin/java"
    test -x "$pkg_dir/jre/bin/java"
  fi
  test -f "$pkg_dir/jre/lib/security/cacerts"

  cat >"$pkg_dir/index.js" <<'JS'
'use strict';
const path = require('path');
const bin = process.platform === 'win32' ? 'java.exe' : 'java';
module.exports = {
  javaPath: path.join(__dirname, 'jre', 'bin', bin),
};
JS

  cat >"$pkg_dir/README.md" <<MD
# @noharry/bothy-jre-${target}

Bundled minimal Eclipse Temurin ${RELEASE_NAME} JRE runtime image for [\`@noharry/bothy\`](https://www.npmjs.com/package/@noharry/bothy) on \`${target}\`.

This package is installed automatically as an optional dependency of \`@noharry/bothy\` and is not intended to be used directly.
MD

  python3 - "$pkg_dir" "$target" "$npm_os" "$npm_cpu" "$PKG_VERSION" "$RELEASE_NAME" <<'PY'
import json, pathlib, sys
pkg_dir, target, npm_os, npm_cpu, version, release_name = sys.argv[1:7]
pkg = {
    "name": f"@noharry/bothy-jre-{target}",
    "version": version,
    "description": f"Bundled minimal Temurin {release_name} JRE runtime for @noharry/bothy ({target})",
    "license": "GPL-2.0-with-classpath-exception",
    "author": "NoHarry",
    "homepage": "https://github.com/NoHarry/bothy#readme",
    "repository": {
        "type": "git",
        "url": "git+https://github.com/NoHarry/bothy.git",
        "directory": "workspace/apps/desktop/npm",
    },
    "bugs": {
        "url": "https://github.com/NoHarry/bothy/issues",
    },
    "os": [npm_os],
    "cpu": [npm_cpu],
    "main": "index.js",
    "preferUnplugged": True,
    "publishConfig": {
        "access": "public",
    },
    "files": [
        "index.js",
        "jre/",
        "README.md",
    ],
}
(pathlib.Path(pkg_dir) / "package.json").write_text(json.dumps(pkg, indent=2) + "\n", encoding="utf-8")
PY

  du -sh "$pkg_dir/jre"
done

echo "All JRE packages staged in $OUT_DIR (version $PKG_VERSION, Temurin $RELEASE_NAME)."
