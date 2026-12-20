"""Offline experiment identity. Only hashes and allow-listed model fields go into Inspect logs."""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import subprocess
from typing import Any

from .paths import bench_root, runtime_repo_root


def _git(root: Path, *args: str) -> bytes:
    return subprocess.run(["git", "-C", str(root), *args], capture_output=True, check=True).stdout


def _digest_files(root: Path, paths: list[Path], initial: bytes = b"") -> str:
    digest = hashlib.sha256(initial)
    for path in sorted(paths):
        if path.is_file() and not path.is_symlink():
            digest.update(path.relative_to(root).as_posix().encode() + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    return digest.hexdigest()


def _revision(root: Path) -> str | None:
    try:
        return _git(root, "rev-parse", "HEAD").decode().strip()
    except (OSError, subprocess.CalledProcessError):
        return None


def _runtime_identity() -> dict[str, Any]:
    try:
        root = runtime_repo_root()
        sha = _revision(root)
        scope = ["--", ".", ":(exclude,glob)**/local.properties"]
        changes = _git(root, "diff", "--binary", "HEAD", *scope)
        untracked = _git(root, "ls-files", "-z", "--others", "--exclude-standard", *scope)
        paths = [root / name for name in untracked.decode().split("\0") if name]
        return {"runtime_git_sha": sha, "runtime_dirty": bool(changes or paths),
                "runtime_dirty_diff_sha256": _digest_files(root, paths, changes)}
    except (OSError, subprocess.CalledProcessError):
        return {"runtime_git_sha": None, "runtime_dirty_diff_sha256": None}


def experiment_metadata(samples, dataset, suite, profile_id, model_name, **settings):
    """Attach the same immutable source identity to the run and to every retriable sample."""
    root = bench_root()
    files = [root / "pyproject.toml", root / "uv.lock"]
    files.extend(p for p in (root / "src").rglob("*") if p.suffix in (".py", ".html", ".js"))
    manifest = {
        **_runtime_identity(),
        "bench_sha256": _digest_files(root, files),
        "dataset": dataset,
        "dataset_version": _revision(root / "external" / dataset),
        "suite": suite,
        "profile_id": profile_id,
        "requested_model": model_name,
        **settings,
    }
    for sample in samples:
        sample.metadata["experiment"] = manifest.copy()
        sample.metadata["isolate_user_memory"] = True
    return {"experiment": manifest}


def record_effective_model(meta, directory: Path, editor, metrics):
    """Record device-resolved model facts, also preserving mixed configurations across retries."""
    manifest = meta.get("experiment")
    if not manifest:
        return
    effective = {k: editor.get(k) for k in ("profileId", "provider", "model", "variant", "service")}
    if editor.get("reasoningEffort"):
        effective["reasoning_effort"] = editor["reasoningEffort"]
    observed = metrics.get("model") or {}
    for key in ("model", "provider", "reasoning_effort"):
        if observed.get(key) and (observed[key] != "unknown" or not effective.get(key)):
            effective[key] = observed[key]
    manifest["effective_model"] = effective
    body = json.dumps(manifest, sort_keys=True, ensure_ascii=False, indent=2)
    key = hashlib.sha256(body.encode()).hexdigest()[:16]
    (directory / f"experiment-{key}.json").write_text(body + "\n", encoding="utf-8")
