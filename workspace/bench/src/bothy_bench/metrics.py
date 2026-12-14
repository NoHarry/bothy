"""Bridge between Inspect AI scoring/metrics and android-agent-runtime/tools/harness_metrics.py."""

from __future__ import annotations

from functools import lru_cache
import json
import sqlite3
from pathlib import Path
import sys
from typing import Any

from inspect_ai.log import read_eval_log
from inspect_ai.scorer import CORRECT, Metric, SampleScore, metric, value_to_float

from .paths import runtime_tools_dir


def _load_runtime_module():
    tools = str(runtime_tools_dir())
    if tools not in sys.path:
        sys.path.insert(0, tools)
    import harness_metrics  # type: ignore[import-not-found]
    return harness_metrics


def extract_log_metrics(
    db_path: str | Path,
    thread_id: str | None = None,
    *,
    display_tool_prefixes: tuple[str, ...] = (),
) -> dict[str, Any]:
    mod = _load_runtime_module()
    return mod.extract_metrics(db_path, thread_id, display_tool_prefixes=display_tool_prefixes)


def pull_device_log_db(
    serial: str | None,
    package: str,
    out_dir: str | Path,
    *,
    thread_id: str | None = None,
    log_root: str = "no_backup/app-server",
    stop: bool = False,
) -> tuple[Path, str]:
    tools = str(runtime_tools_dir())
    if tools not in sys.path:
        sys.path.insert(0, tools)
    import session_cache  # type: ignore[import-not-found]

    session_cache.PACKAGE = package
    session_cache.LOG_ROOT = log_root
    selected = session_cache.pull(serial, thread_id or "latest", str(out_dir), stop=stop)
    return Path(out_dir) / "log.db", selected


def summarize_for_score_metadata(metrics: dict[str, Any] | None) -> dict[str, Any]:
    if not metrics:
        return {}
    tokens = metrics.get("tokens") or {}
    prefix = metrics.get("prefix") or {}
    latency = metrics.get("latency") or {}
    tools = metrics.get("tools") or {}
    return {
        "harness_metrics": metrics,
        "weighted_cost_tau": float(metrics.get("weighted_cost_tau") or 0.0),
        "cache_hit_rate": float(metrics.get("cache_hit_rate") or 0.0),
        "input_tokens": int(tokens.get("input") or 0),
        "cache_read_tokens": int(tokens.get("cache_read") or 0),
        "uncached_input_tokens": int(tokens.get("uncached_input") or 0),
        **{k: prefix.get(k) for k in ("header_changed", "deferred_tools_added", "effective_prefix_rewritten")},
        **{k: latency.get(k) for k in ("model_e2e_tps", "agent_wall_tps", "span_wall_seconds", "task_wall_seconds")},
        "output_tokens": int(tokens.get("output") or 0),
        "startup_overhead": int(tokens.get("startup_overhead") or 0),
        "prefix_diverged": int(prefix.get("diverged_count") or 0),
        "first_divergence_pointer": prefix.get("first_divergence_pointer"),
        "model_calls": int(metrics.get("model_calls") or 0),
        "tool_calls": int(tools.get("total_calls") or 0),
        "search_tools_calls": int(tools.get("search_tools_calls") or 0),
        "compaction_calls": int(metrics.get("compaction_calls") or 0),
        "ttft_ms_p50": latency.get("ttft_ms_p50"),
        "wall_seconds": latency.get("wall_seconds"),
        "db_bytes": int(metrics.get("db_bytes") or 0),
    }


def record_score(meta, score_meta, passed, *, error=False):
    """Keep scoring separate from execution, including environment passes after timeout."""
    meta["scorer_status"] = "ERROR" if error else "PASSED" if passed else "FAILED"
    for key in ("runtime_status", "app_server_outcome", "scorer_status", "timed_out",
                "max_sampled_post_turn_pss_mb", "experiment", "task_wall_seconds"):
        if key in meta:
            score_meta[key] = meta[key]


def _meta(sample_score: SampleScore) -> dict[str, Any]:
    return (sample_score.score.metadata or {}) if sample_score.score else {}


def quality_breakdown(samples):
    """Return rates with explicit denominators for the two τ² task groups."""
    summary = {}
    for key in ("raw_scorer_pass", "strict_pass", "db_match", "transfer_ok", "communicate_ok", "confirmation_ok"):
        values = [s[key] for s in samples if s.get(key) is not None]
        if values:
            summary[key + "_rate"] = round(sum(values) / len(values), 4)
    for expected, label in ((True, "db_mutation"), (False, "read_only")):
        group = [s for s in samples if s.get("expects_db_mutation") is expected]
        if group:
            passed = sum(s["passed"] for s in group)
            summary[label] = {"tasks": len(group), "passed": passed, "pass_rate": round(passed / len(group), 4),
                              "db_matches": sum(s.get("db_match") is True for s in group)}
    return summary


@metric
def protocol_metrics() -> Metric:
    """Persist both scorer and execution-aware rates in the Inspect result table."""
    to_float = value_to_float()

    def compute(scores: list[SampleScore]):
        samples = [dict(_meta(s), passed=float(to_float(s.score.value)) >= 1.0) for s in scores if s.score is not None]
        values = {}
        for name, value in quality_breakdown(samples).items():
            if isinstance(value, dict):
                values.update({f"{name}_{key}": count for key, count in value.items()})
            else:
                values[name] = value
        return values

    return compute


@metric
def weighted_cost_tau_total() -> Metric:
    def compute(scores: list[SampleScore]) -> float:
        return round(sum(float(_meta(s).get("weighted_cost_tau") or 0.0) for s in scores), 2)

    return compute


@metric
def cache_hit_rate_weighted() -> Metric:
    def compute(scores: list[SampleScore]) -> float:
        total_in = sum(int(_meta(s).get("input_tokens") or 0) for s in scores)
        total_cache = sum(int(_meta(s).get("cache_read_tokens") or 0) for s in scores)
        return round(total_cache / total_in, 4) if total_in > 0 else 0.0

    return compute


@metric
def prefix_diverged_total() -> Metric:
    def compute(scores: list[SampleScore]) -> float:
        return float(sum(int(_meta(s).get("prefix_diverged") or 0) for s in scores))

    return compute


@metric
def efficiency_eta_per_m_tau() -> Metric:
    """Total-ratio efficiency η = W / (total_tau / 1e6), avoiding per-task mean distortion."""
    to_float = value_to_float()

    def compute(scores: list[SampleScore]) -> float:
        total_w = sum(float(to_float(s.score.value)) for s in scores if s.score is not None)
        total_tau = sum(float(_meta(s).get("weighted_cost_tau") or 0.0) for s in scores)
        return round(total_w / (total_tau / 1_000_000.0), 4) if total_tau > 0 else 0.0

    return compute


@lru_cache(maxsize=512)
def _replay(path: Path, thread: str, mtime_ns: int):
    """Cache only matching per-thread observations. Retried samples can reuse a database path."""
    return extract_log_metrics(path, thread)


def sample_metrics(sample, score_meta, base: Path):
    """Upgrade v1 measurements in memory, preserving the recorded token usage and scorer result."""
    meta = sample.metadata or {}
    metrics = dict(score_meta.get("harness_metrics") or meta.get("harness_metrics") or {})
    prefix = dict(metrics.get("prefix") or {})
    latency = dict(metrics.get("latency") or {})
    thread = meta.get("thread_id") or metrics.get("thread_id")
    db = meta.get("db_path")
    if "effective_prefix_rewritten" not in prefix and db and thread:
        path = base / db
        try:
            replay = _replay(path, thread, path.stat().st_mtime_ns)
        except (OSError, ImportError, sqlite3.Error, ValueError, KeyError, IndexError):
            replay = {}
        if replay:
            metrics["legacy_prefix"] = prefix
            prefix = replay["prefix"]
            metrics["model"] = replay["model"]
            latency = {**replay["latency"], **latency}
    if "effective_prefix_rewritten" not in prefix and "diverged_count" in prefix:
        metrics["legacy_prefix"] = dict(prefix)
        prefix["header_changed"] = prefix["diverged_count"]
        prefix["comparisons"] = [
            dict(c, status="HEADER_CHANGED") if c.get("status") == "DIVERGED" else c
            for c in prefix.get("comparisons") or []
        ]
        prefix["legacy_header_only"] = True
    latency.setdefault("model_e2e_tps", latency.get("e2e_tps"))
    latency.setdefault("span_wall_seconds", latency.get("wall_seconds"))
    if latency.get("span_wall_seconds"):
        output = (metrics.get("tokens") or {}).get("output", 0)
        latency.setdefault("agent_wall_tps", round(output / latency["span_wall_seconds"], 1))
    if meta.get("task_wall_seconds") is not None:
        latency["task_wall_seconds"] = meta["task_wall_seconds"]
    metrics.update(prefix=prefix, latency=latency)
    return metrics


def aggregate_observations(samples):
    """Use the same token-weighted denominators and latency quantiles as the A/B report."""
    return _load_runtime_module().aggregate_observations(
        [s["metrics"] for s in samples], sum(s["passed"] for s in samples)
    )


def export_eval_log_to_arm(eval_log_path: str | Path) -> dict[str, Any]:
    """Convert an Inspect AI .eval log into the arm JSON schema expected by harness_metrics.compare."""
    log = read_eval_log(str(eval_log_path))
    to_float = value_to_float()
    tasks: list[dict[str, Any]] = []
    path = Path(eval_log_path).resolve()
    base = next((p.parent for p in path.parents if p.name == "logs"), path.parent)
    for sample in log.samples or []:
        score_obj = next(iter((sample.scores or {}).values()), None)
        score_val = float(to_float(score_obj.value)) if score_obj is not None else 0.0
        meta = (score_obj.metadata if score_obj and score_obj.metadata else {}) or {}
        hm = sample_metrics(sample, meta, base)
        tasks.append(
            {
                "task_id": str(sample.id),
                "passed": score_val >= 1.0,
                "score": score_val,
                "metrics": hm,
            }
        )
    return {
        "eval_file": str(eval_log_path),
        "task": log.eval.task if log.eval else "",
        "tasks": tasks,
    }


def compare_eval_logs(
    baseline_path: str | Path,
    candidate_path: str | Path,
    *,
    epsilon: float = 0.05,
    resamples: int = 2000,
    seed: int = 42,
) -> tuple[dict[str, Any], str]:
    mod = _load_runtime_module()

    def load_tasks(p: Path) -> list[dict[str, Any]]:
        if p.suffix == ".json":
            raw = json.loads(p.read_text(encoding="utf-8"))
            return raw["tasks"] if isinstance(raw, dict) and "tasks" in raw else raw
        return export_eval_log_to_arm(p)["tasks"]

    result = mod.compare_arms(
        load_tasks(Path(baseline_path)),
        load_tasks(Path(candidate_path)),
        epsilon=epsilon,
        resamples=resamples,
        seed=seed,
    )
    return result, mod.render_comparison_markdown(result)
