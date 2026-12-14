"""Path discovery bridging bothy-bench with android-agent-runtime tools and samples/bench-jvm."""

from __future__ import annotations

import os
from pathlib import Path


def bench_root() -> Path:
    return Path(__file__).resolve().parents[2]


def bothy_repo_root() -> Path:
    return bench_root().parents[1]


def runtime_repo_root() -> Path:
    env = os.environ.get("AGENT_RUNTIME_DIR")
    if env:
        return Path(env).expanduser().resolve()
    candidates = [
        bothy_repo_root().parent / "android-agent-runtime",
        Path.cwd() / "android-agent-runtime",
        Path.cwd(),
    ]
    for candidate in candidates:
        if (candidate / "tools" / "harness_metrics.py").is_file():
            return candidate.resolve()
    raise FileNotFoundError(
        "Cannot locate android-agent-runtime (set AGENT_RUNTIME_DIR to its checkout path)."
    )


def runtime_tools_dir() -> Path:
    return runtime_repo_root() / "tools"


def bench_jvm_bin() -> Path:
    env = os.environ.get("BENCH_JVM_BIN")
    if env:
        return Path(env).expanduser().resolve()
    return runtime_repo_root() / "samples" / "bench-jvm" / "build" / "install" / "bench-jvm" / "bin" / "bench-jvm"
