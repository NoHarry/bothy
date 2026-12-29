"""Strict manifest loader and neutral repo-disjoint stratified split builder for SWE-bench-Live."""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import random
import re
from typing import Any

from .artifacts import atomic_write_json

_SAFE_INSTANCE_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,200}$")

# Verified Lite-300 instances with external-network bit-rot, date drift, or broken base test environments
# (excluded purely for environmental stability, independent of agent behavior).
KNOWN_ENV_EXCLUDED_IDS: frozenset[str] = frozenset(
    {
        "geopandas__geopandas-3471",
        "huggingface__smolagents-285",
        "huggingface__smolagents-405",
        "huggingface__smolagents-731",
        "kedro-org__kedro-4406",
        "kedro-org__kedro-4408",
        "kedro-org__kedro-4427",
        "pypsa__pypsa-1091",
        "pypsa__pypsa-1112",
        "pypsa__pypsa-1195",
        "python-telegram-bot__python-telegram-bot-4626",
        "urllib3__urllib3-3527",
    }
)

HEAVY_OR_SLOW_EXCLUDED_REPOS: frozenset[str] = frozenset(
    {
        "conan-io/conan",
        "hiyouga/LLaMA-Factory",
        "vllm-project/vllm",
        "deepspeedai/DeepSpeed",
        "feast-dev/feast",
        "privacyidea/privacyidea",
    }
)

_ENV_LOG_MARKERS = (
    "403 Client Error",
    "404 Client Error",
    "403 Forbidden",
    "404 Not Found",
    "Ratelimit",
    "DuckDuckGoSearchException",
    "InvalidToken",
    "Temporary failure in name resolution",
    "NameResolutionError",
    "ConnectionRefusedError",
    "Failed to establish a new connection",
)


@dataclass(frozen=True)
class BenchmarkManifest:
    """Validated, ordered manifest of SWE-bench-Live instances."""

    name: str
    dataset: str
    split: str
    instance_ids: tuple[str, ...]
    manifest_sha256: str
    purpose: str = "neutral_regression"
    seed: int | None = None
    metadata: dict[str, Any] | None = None


def validate_instance_id(raw: str) -> str:
    """Enforce path-safe single-segment instance identifiers to prevent host filesystem traversal."""
    iid = str(raw).strip()
    if not iid or ".." in iid or "/" in iid or "\\" in iid or not _SAFE_INSTANCE_ID_RE.match(iid):
        raise ValueError(f"Unsafe or malformed instance_id: {raw!r}")
    return iid


def load_manifest(path: Path) -> BenchmarkManifest:
    """Load and strictly validate a benchmark manifest JSON file, preserving exact ID order."""
    raw = path.read_text(encoding="utf-8")
    data = json.loads(raw)
    if not isinstance(data, dict):
        raise ValueError(f"Manifest {path} must be a JSON object.")
    if data.get("schema_version") != 1:
        raise ValueError(f"Unsupported manifest schema_version in {path}: {data.get('schema_version')!r}")
    name = str(data.get("name") or path.stem).strip()
    dataset = str(data.get("dataset") or "").strip()
    split = str(data.get("split") or "").strip()
    raw_ids = data.get("instance_ids")
    if not dataset or not split:
        raise ValueError(f"Manifest {path} must define non-empty 'dataset' and 'split'.")
    if not isinstance(raw_ids, list) or not raw_ids:
        raise ValueError(f"Manifest {path} must define a non-empty 'instance_ids' list.")
    seen: set[str] = set()
    ordered: list[str] = []
    for item in raw_ids:
        iid = validate_instance_id(item)
        if iid in seen:
            raise ValueError(f"Manifest {path} contains duplicate instance_id: {iid}")
        seen.add(iid)
        ordered.append(iid)
    canonical = json.dumps(
        {"schema_version": 1, "name": name, "dataset": dataset, "split": split, "instance_ids": ordered},
        sort_keys=True,
        separators=(",", ":"),
    ).encode("utf-8")
    return BenchmarkManifest(
        name=name,
        dataset=dataset,
        split=split,
        instance_ids=tuple(ordered),
        manifest_sha256=hashlib.sha256(canonical).hexdigest(),
        purpose=str(data.get("purpose") or "neutral_regression"),
        seed=data.get("seed") if isinstance(data.get("seed"), int) else None,
        metadata=data,
    )


def select_instances_from_manifest(
    rows: list[dict[str, Any]],
    manifest: BenchmarkManifest,
) -> list[dict[str, Any]]:
    """Select rows strictly matching `manifest.instance_ids`, preserving exact manifest order."""
    by_id = {str(r.get("instance_id") or ""): r for r in rows}
    missing = [iid for iid in manifest.instance_ids if iid not in by_id]
    if missing:
        raise ValueError(
            f"Manifest '{manifest.name}' references {len(missing)} instance(s) missing from dataset: "
            f"{', '.join(missing[:5])}"
        )
    return [by_id[iid] for iid in manifest.instance_ids]


def _has_external_env_failure_in_eval(baseline_dir: Path, iid: str) -> bool:
    """Detect objective network/external-service P2P breakage in historical eval logs."""
    eval_dir = baseline_dir / "eval_logs" / iid
    report_path = eval_dir / "report.json"
    log_path = eval_dir / "post_patch_log.txt"
    if not report_path.is_file():
        return False
    try:
        report = json.loads(report_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return False
    p2p_fail = (report.get("PASS_TO_PASS") or {}).get("failure") or []
    if not p2p_fail or not log_path.is_file():
        return False
    text = log_path.read_text(encoding="utf-8", errors="replace")
    return any(marker in text for marker in _ENV_LOG_MARKERS)


def build_neutral_manifests_from_baseline(
    *,
    baseline_dir: Path,
    out_dir: Path,
    dataset: str = "SWE-bench-Live/SWE-bench-Live",
    split: str = "lite",
    dev_size: int = 32,
    holdout_size: int = 40,
    max_per_repo: int = 3,
    max_baseline_duration_sec: float = 900.0,
    seed: int = 20261224,
) -> dict[str, Path]:
    """
    Build deterministic, repo-disjoint, neutral regression manifests (`dev32.v1.json`, `holdout40.v1.json`)
    purely from the clean fast pool of a baseline run (zero failure-mode cherry-picking).
    """
    trajs_dir = baseline_dir / "trajs"
    if not trajs_dir.is_dir():
        raise FileNotFoundError(f"Missing trajs directory under {baseline_dir}")

    by_repo: dict[str, list[dict[str, Any]]] = {}
    excluded_reasons: dict[str, str] = {}
    for summary_path in sorted(trajs_dir.glob("*/rollout_summary.json")):
        rec = json.loads(summary_path.read_text(encoding="utf-8"))
        iid = validate_instance_id(str(rec.get("instance_id") or summary_path.parent.name))
        repo = str(rec.get("repo") or iid.split("__")[0])
        dur = float(rec.get("duration_sec") or 0.0)
        resolved = rec.get("resolved")
        if iid in KNOWN_ENV_EXCLUDED_IDS:
            excluded_reasons[iid] = "known_env_or_network_risk"
            continue
        if repo in HEAVY_OR_SLOW_EXCLUDED_REPOS:
            excluded_reasons[iid] = "heavy_or_slow_repo"
            continue
        if dur > max_baseline_duration_sec:
            excluded_reasons[iid] = f"baseline_duration_gt_{int(max_baseline_duration_sec)}s"
            continue
        if resolved is None or int(rec.get("patch_bytes") or 0) == 0:
            excluded_reasons[iid] = "unevaluated_or_empty_baseline"
            continue
        if _has_external_env_failure_in_eval(baseline_dir, iid):
            excluded_reasons[iid] = "historical_p2p_external_network_error"
            continue
        by_repo.setdefault(repo, []).append({"instance_id": iid, "repo": repo, "resolved": bool(resolved)})

    rng = random.Random(seed)
    repo_groups: list[tuple[str, list[dict[str, Any]]]] = []
    for repo in sorted(by_repo.keys()):
        items = list(by_repo[repo])
        rng.shuffle(items)
        repo_groups.append((repo, items[:max_per_repo]))

    rng.shuffle(repo_groups)
    dev_items: list[dict[str, Any]] = []
    holdout_items: list[dict[str, Any]] = []
    dev_repos: set[str] = set()
    holdout_repos: set[str] = set()

    for repo, items in repo_groups:
        need_dev = dev_size - len(dev_items)
        need_holdout = holdout_size - len(holdout_items)
        if need_dev <= 0 and need_holdout <= 0:
            break
        choose_dev = need_dev >= need_holdout and need_dev > 0
        if choose_dev:
            dev_items.extend(items[:need_dev])
            dev_repos.add(repo)
        elif need_holdout > 0:
            holdout_items.extend(items[:need_holdout])
            holdout_repos.add(repo)

    if len(dev_items) < dev_size or len(holdout_items) < holdout_size:
        raise RuntimeError(
            f"Clean pool too small for requested sizes: got dev={len(dev_items)}/{dev_size}, "
            f"holdout={len(holdout_items)}/{holdout_size}."
        )
    assert dev_repos.isdisjoint(holdout_repos), "Dev and holdout manifests must be strictly repo-disjoint."

    def _interleave(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
        buckets: dict[str, list[dict[str, Any]]] = {}
        for row in sorted(items, key=lambda r: (r["repo"], r["instance_id"])):
            buckets.setdefault(row["repo"], []).append(row)
        ordered: list[dict[str, Any]] = []
        keys = list(buckets.keys())
        while any(buckets[k] for k in keys):
            for k in keys:
                if buckets[k]:
                    ordered.append(buckets[k].pop(0))
        return ordered

    out_dir.mkdir(parents=True, exist_ok=True)
    written: dict[str, Path] = {}
    for name, items, purpose in (
        (f"dev{dev_size}.v1", _interleave(dev_items), "neutral_repo_disjoint_dev_yardstick"),
        (f"holdout{holdout_size}.v1", _interleave(holdout_items), "neutral_repo_disjoint_holdout_verification"),
    ):
        resolved_cnt = sum(1 for r in items if r["resolved"])
        repos_used = sorted({r["repo"] for r in items})
        payload = {
            "schema_version": 1,
            "name": name,
            "purpose": purpose,
            "dataset": dataset,
            "split": split,
            "seed": seed,
            "created_at_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "selection_policy": {
                "repo_disjoint": True,
                "max_per_repo": max_per_repo,
                "max_baseline_duration_sec": max_baseline_duration_sec,
                "excluded_repos": sorted(HEAVY_OR_SLOW_EXCLUDED_REPOS),
                "excluded_instance_count": len(excluded_reasons),
            },
            "summary": {
                "instance_count": len(items),
                "repo_count": len(repos_used),
                "baseline_resolved": resolved_cnt,
                "baseline_failed": len(items) - resolved_cnt,
            },
            "repos": repos_used,
            "instance_ids": [r["instance_id"] for r in items],
        }
        path = out_dir / f"{name}.json"
        atomic_write_json(path, payload)
        written[name] = path
    return written


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Build or validate neutral SWE-bench-Live manifests.")
    sub = parser.add_subparsers(dest="cmd", required=True)

    b = sub.add_parser("build", help="Build repo-disjoint dev/holdout manifests from a baseline run.")
    b.add_argument("--baseline-dir", type=Path, required=True)
    b.add_argument("--out-dir", type=Path, required=True)
    b.add_argument("--dev-size", type=int, default=32)
    b.add_argument("--holdout-size", type=int, default=40)
    b.add_argument("--max-per-repo", type=int, default=3)
    b.add_argument("--seed", type=int, default=20261224)

    v = sub.add_parser("validate", help="Validate a manifest JSON file.")
    v.add_argument("manifest", type=Path)

    args = parser.parse_args(argv)
    if args.cmd == "build":
        written = build_neutral_manifests_from_baseline(
            baseline_dir=args.baseline_dir,
            out_dir=args.out_dir,
            dev_size=args.dev_size,
            holdout_size=args.holdout_size,
            max_per_repo=args.max_per_repo,
            seed=args.seed,
        )
        print(json.dumps({k: str(v) for k, v in written.items()}, indent=2))
        return 0
    manifest = load_manifest(args.manifest)
    print(
        json.dumps(
            {
                "name": manifest.name,
                "dataset": manifest.dataset,
                "split": manifest.split,
                "count": len(manifest.instance_ids),
                "manifest_sha256": manifest.manifest_sha256,
            },
            indent=2,
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
