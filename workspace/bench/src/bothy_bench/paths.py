"""Path discovery bridging bothy-bench with kmp-agent-runtime tools and samples/bench-jvm."""

from __future__ import annotations

import hashlib
import os
from pathlib import Path, PureWindowsPath
import re
import uuid

_SAFE_SLUG_RE = re.compile(r"[^A-Za-z0-9._-]+")


def build_safe_sample_dir(base_out: Path, sample_id: object, epoch: object) -> Path:
    resolved_base = base_out.resolve()
    raw_id = str(sample_id)
    if (Path(raw_id).is_absolute() or PureWindowsPath(raw_id).anchor
            or ".." in PureWindowsPath(raw_id).parts or "\0" in raw_id):
        raise ValueError("Invalid sample ID for artifact directory")
    slug = _SAFE_SLUG_RE.sub("_", raw_id).strip("._-")[:40] or "sample"
    digest = hashlib.sha256(raw_id.encode("utf-8")).hexdigest()[:8]
    epoch_str = _SAFE_SLUG_RE.sub("_", str(epoch or 1))[:12]
    candidate = (resolved_base / f"sample_{slug}_{digest}_e{epoch_str}_{uuid.uuid4().hex[:8]}").resolve()
    if candidate.parent != resolved_base:
        raise ValueError(f"Refusing sample artifact path outside base directory: {candidate}")
    return candidate


def bench_root() -> Path:
    return Path(__file__).resolve().parents[2]


def bothy_repo_root() -> Path:
    return bench_root().parents[1]


def runtime_repo_root() -> Path:
    env = os.environ.get("AGENT_RUNTIME_DIR")
    if env:
        return Path(env).expanduser().resolve()
    candidates = [
        bothy_repo_root().parent / "kmp-agent-runtime",
        Path.cwd() / "kmp-agent-runtime",
        bothy_repo_root().parent / "android-agent-runtime",
        Path.cwd() / "android-agent-runtime",
        Path.cwd(),
    ]
    for candidate in candidates:
        if (candidate / "tools" / "harness_metrics.py").is_file():
            return candidate.resolve()
    raise FileNotFoundError(
        "Cannot locate kmp-agent-runtime (set AGENT_RUNTIME_DIR to its checkout path)."
    )


def runtime_tools_dir() -> Path:
    return runtime_repo_root() / "tools"


def _bin_name(name: str) -> str:
    return f"{name}.bat" if os.name == "nt" else name


def bench_jvm_bin() -> Path:
    env = os.environ.get("BENCH_JVM_BIN")
    if env:
        return Path(env).expanduser().resolve()
    return runtime_repo_root() / "samples" / "bench-jvm" / "build" / "install" / "bench-jvm" / "bin" / _bin_name("bench-jvm")


def bothy_desktop_bin() -> Path:
    env = os.environ.get("BOTHY_DESKTOP_BIN")
    if env:
        return Path(env).expanduser().resolve()
    return (
        bothy_repo_root()
        / "workspace"
        / "apps"
        / "desktop"
        / "bothy-tui"
        / "build"
        / "install"
        / "bothy-tui"
        / "bin"
        / _bin_name("bothy-tui")
    )
