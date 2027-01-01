"""Experiment provenance and deploy-artifact fingerprinting for SWE-bench-Live runs."""

from __future__ import annotations

from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import subprocess
from typing import Any
from urllib.parse import urlparse


_NON_SEMANTIC_KEYS = frozenset({"created_at_utc", "workers", "output_dir", "resume", "resume_overrides"})


def _git_output(repo: Path, *args: str) -> bytes | None:
    if not (repo / ".git").exists():
        return None
    try:
        proc = subprocess.run(
            ["git", "-C", str(repo), *args],
            capture_output=True,
            check=True,
            timeout=15,
        )
        return proc.stdout
    except (OSError, subprocess.SubprocessError):
        return None


def _git_identity(repo: Path, prefix: str) -> dict[str, Any]:
    sha_raw = _git_output(repo, "rev-parse", "HEAD")
    if sha_raw is None:
        return {f"{prefix}_git_sha": None, f"{prefix}_dirty": None, f"{prefix}_dirty_diff_sha256": None}
    sha = sha_raw.decode("utf-8", errors="replace").strip()
    scope = ["--", ".", ":(exclude,glob)**/local.properties"]
    diff_bytes = _git_output(repo, "diff", "--binary", "HEAD", *scope) or b""
    untracked_raw = _git_output(repo, "ls-files", "-z", "--others", "--exclude-standard", *scope) or b""
    digest = hashlib.sha256(diff_bytes)
    dirty = bool(diff_bytes)
    for rel in sorted(p for p in untracked_raw.decode("utf-8", errors="replace").split("\0") if p):
        path = repo / rel
        if path.is_file() and not path.is_symlink():
            dirty = True
            digest.update(rel.encode("utf-8") + b"\0")
            digest.update(hashlib.sha256(path.read_bytes()).digest())
    return {
        f"{prefix}_git_sha": sha,
        f"{prefix}_dirty": dirty,
        f"{prefix}_dirty_diff_sha256": digest.hexdigest() if dirty else None,
    }


def hash_deployed_jars(cache_dir: Path) -> dict[str, str]:
    """Hash key deployed SDK and Bothy JARs in `~/.cache/bothy-linux-x64/lib`."""
    lib_dir = cache_dir / "lib"
    if not lib_dir.is_dir():
        return {}
    out: dict[str, str] = {}
    prefixes = ("agent-runtime", "agent-kit", "agent-app-protocol", "bothy-")
    for jar in sorted(lib_dir.glob("*.jar")):
        if jar.name.startswith(prefixes) and jar.is_file():
            out[jar.name] = hashlib.sha256(jar.read_bytes()).hexdigest()
    return out


def sanitize_endpoint_host(base_url: str | None) -> str | None:
    """Return only `scheme://host[:port]` (zero userinfo, path tokens, or query params)."""
    if not base_url:
        return None
    parsed = urlparse(base_url.strip())
    if not parsed.hostname:
        return None
    port = f":{parsed.port}" if parsed.port else ""
    scheme = parsed.scheme or "https"
    return f"{scheme}://{parsed.hostname}{port}"


def build_run_fingerprint(
    *,
    bothy_repo_dir: Path,
    runtime_repo_dir: Path | None,
    swebench_repo_dir: Path | None,
    bothy_cache_dir: Path,
    dataset: str,
    split: str,
    manifest_name: str | None,
    manifest_sha256: str | None,
    instance_ids: list[str],
    protocol: str,
    api: str,
    model: str,
    canonical_model: str,
    reasoning_effort: str | None,
    workers: int,
    timeout_sec: int,
    eval_timeout_sec: int,
    max_retries: int,
    base_url: str | None = None,
    cooperative_wall_clock_margin_sec: int | None = 120,
    strict_verification: bool = True,
    coding_soft_budget_tokens: int | None = None,
    harness: str | None = None,
) -> dict[str, Any]:
    """Build a secret-free run fingerprint persisted as `run_fingerprint.json`."""
    ids_digest = hashlib.sha256("\n".join(instance_ids).encode("utf-8")).hexdigest()
    fp: dict[str, Any] = {
        "schema_version": 1,
        "created_at_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        **_git_identity(bothy_repo_dir, "bothy"),
        **(
            _git_identity(runtime_repo_dir, "runtime")
            if runtime_repo_dir is not None
            else {"runtime_git_sha": None, "runtime_dirty": None, "runtime_dirty_diff_sha256": None}
        ),
        **(
            _git_identity(swebench_repo_dir, "swebench")
            if swebench_repo_dir is not None
            else {"swebench_git_sha": None, "swebench_dirty": None, "swebench_dirty_diff_sha256": None}
        ),
        "deployed_jars": hash_deployed_jars(bothy_cache_dir),
        "dataset": dataset,
        "split": split,
        "manifest_name": manifest_name,
        "manifest_sha256": manifest_sha256,
        "instance_count": len(instance_ids),
        "instance_ids_sha256": ids_digest,
        "protocol": protocol,
        "api": api,
        "base_url_host": sanitize_endpoint_host(base_url),
        "model": model,
        "canonical_model": canonical_model,
        "reasoning_effort": reasoning_effort,
        "workers": workers,
        "timeout_sec": timeout_sec,
        "eval_timeout_sec": eval_timeout_sec,
        "max_retries": max_retries,
        "cooperative_wall_clock_margin_sec": cooperative_wall_clock_margin_sec,
        "strict_verification": strict_verification,
        "coding_soft_budget_tokens": coding_soft_budget_tokens,
    }
    if harness and harness != "swebench-live":
        fp["harness"] = harness
    return fp


def fingerprints_compatible_for_resume(
    saved: dict[str, Any],
    current: dict[str, Any],
) -> tuple[bool, list[str]]:
    """Verify two run fingerprints match on all semantic code, JAR, model, policy, and manifest fields."""
    mismatches: list[str] = []
    keys = sorted((set(saved.keys()) | set(current.keys())) - _NON_SEMANTIC_KEYS)
    for key in keys:
        if saved.get(key) != current.get(key):
            mismatches.append(f"{key}: saved={saved.get(key)!r} != current={current.get(key)!r}")
    return (len(mismatches) == 0), mismatches


def load_run_fingerprint(run_dir: Path) -> dict[str, Any] | None:
    path = run_dir / "run_fingerprint.json"
    if not path.is_file():
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else None
    except (OSError, json.JSONDecodeError):
        return None
