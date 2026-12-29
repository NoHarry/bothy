"""Canonical `metrics-export.v1.json` bridge for Inspect AI scoring, dashboard views, and A/B comparisons."""

from __future__ import annotations

from functools import lru_cache
import json
from pathlib import Path
import sys
from typing import Any

from inspect_ai.log import read_eval_log
from inspect_ai.scorer import Metric, SampleScore, metric, value_to_float

from .paths import runtime_tools_dir

METRICS_EXPORT_FILENAME = "metrics-export.v1.json"
METRICS_EXPORT_SCHEMA_VERSION = "metrics-export.v1"


def _load_runtime_module():
    tools = str(runtime_tools_dir())
    if tools not in sys.path:
        sys.path.insert(0, tools)
    import harness_metrics  # type: ignore[import-not-found]
    return harness_metrics


def _first_present(mapping: dict[str, Any], *keys: str, default: Any = None) -> Any:
    for key in keys:
        if key in mapping and mapping[key] is not None:
            return mapping[key]
    return default


def _normalize_tokens(raw_tokens: dict[str, Any], totals: dict[str, Any]) -> dict[str, Any]:
    inp = int(_first_present(raw_tokens, "input", default=totals.get("inputTokens") or 0))
    cache_read = int(_first_present(raw_tokens, "cache_read", "cacheRead", default=totals.get("cacheReadTokens") or 0))
    cache_write = int(_first_present(raw_tokens, "cache_write", "cacheWrite", default=totals.get("cacheWriteTokens") or 0))
    uncached = int(
        _first_present(
            raw_tokens,
            "uncached_input",
            "uncachedInput",
            default=totals.get("uncachedInputTokens", max(0, inp - cache_read)),
        )
    )
    out = int(_first_present(raw_tokens, "output", default=totals.get("outputTokens") or 0))
    reasoning = int(_first_present(raw_tokens, "reasoning", default=totals.get("reasoningTokens") or 0))
    startup = int(_first_present(raw_tokens, "startup_overhead", "startupOverhead", default=0))
    peak = int(_first_present(raw_tokens, "peak_input_tokens", "peakInputTokens", default=inp))
    total = int(_first_present(raw_tokens, "total_tokens", "totalTokens", default=inp + out + reasoning))
    return {
        "input": inp,
        "cache_read": cache_read,
        "cache_write": cache_write,
        "uncached_input": uncached,
        "output": out,
        "reasoning": reasoning,
        "startup_overhead": startup,
        "peak_input_tokens": peak,
        "total_tokens": total,
    }


def _normalize_prefix(raw_prefix: dict[str, Any]) -> dict[str, Any]:
    header_changed = int(_first_present(raw_prefix, "header_changed", "headerChanged", default=0))
    deferred = int(_first_present(raw_prefix, "deferred_tools_added", "deferredToolsAdded", default=0))
    rewritten = int(
        _first_present(
            raw_prefix,
            "effective_prefix_rewritten",
            "effectivePrefixRewritten",
            default=header_changed,
        )
    )
    diverged = int(_first_present(raw_prefix, "diverged_count", "divergedCount", default=header_changed))
    result = {
        "header_changed": header_changed,
        "deferred_tools_added": deferred,
        "effective_prefix_rewritten": rewritten,
        "diverged_count": diverged,
        "cache_hit_rounds": int(_first_present(raw_prefix, "cache_hit_rounds", "cacheHitRounds", default=0)),
        "cache_miss_rounds": int(_first_present(raw_prefix, "cache_miss_rounds", "cacheMissRounds", default=0)),
        "compaction_resets": int(_first_present(raw_prefix, "compaction_resets", "compactionResets", default=0)),
    }
    pointer = _first_present(raw_prefix, "first_divergence_pointer", "firstDivergencePointer")
    if pointer is not None:
        result["first_divergence_pointer"] = pointer
    return result


def _normalize_latency(raw_latency: dict[str, Any]) -> dict[str, Any]:
    mapping = (
        ("wall_seconds", "wallSeconds"),
        ("span_wall_seconds", "spanWallSeconds"),
        ("task_wall_seconds", "taskWallSeconds"),
        ("model_wall_seconds", "modelWallSeconds"),
        ("model_duration_ms_total", "modelDurationMsTotal"),
        ("decode_ms_total", "decodeMsTotal"),
        ("tool_union_ms", "toolUnionMs"),
        ("ttft_ms_p50", "ttftMsP50"),
        ("ttft_ms_p95", "ttftMsP95"),
        ("model_window_ms_p50", "modelWindowMsP50"),
        ("model_window_ms_p95", "modelWindowMsP95"),
        ("agent_wall_tps", "agentWallTps"),
        ("model_e2e_tps", "modelE2eTps"),
        ("decode_tps", "decodeTps"),
    )
    out: dict[str, Any] = {}
    for snake, camel in mapping:
        val = _first_present(raw_latency, snake, camel)
        if val is not None:
            out[snake] = val
    if "model_e2e_tps" not in out and raw_latency.get("e2e_tps") is not None:
        out["model_e2e_tps"] = raw_latency["e2e_tps"]
    if "span_wall_seconds" not in out and "wall_seconds" in out:
        out["span_wall_seconds"] = out["wall_seconds"]
    return out


def _normalize_tools(raw_tools: dict[str, Any], totals: dict[str, Any]) -> dict[str, Any]:
    return {
        "total_calls": int(_first_present(raw_tools, "total_calls", "totalCalls", default=totals.get("toolCallCount") or 0)),
        "failed_calls": int(_first_present(raw_tools, "failed_calls", "failedCalls", default=totals.get("failedToolCallCount") or 0)),
        "search_tools_calls": int(_first_present(raw_tools, "search_tools_calls", "searchToolsCalls", default=0)),
        "business_calls": int(_first_present(raw_tools, "business_calls", "businessCalls", default=0)),
        "early_yields": int(_first_present(raw_tools, "early_yields", "earlyYields", default=0)),
        "poll_calls": int(_first_present(raw_tools, "poll_calls", "pollCalls", default=0)),
        "unpolled_running": int(_first_present(raw_tools, "unpolled_running", "unpolledRunning", default=0)),
        "schema_errors": int(_first_present(raw_tools, "schema_errors", "schemaErrors", default=0)),
        "phantom_paths": int(_first_present(raw_tools, "phantom_paths", "phantomPaths", default=0)),
        "redundant_cd": int(_first_present(raw_tools, "redundant_cd", "redundantCd", default=0)),
        "by_name": dict(_first_present(raw_tools, "by_name", "byName", default={}) or {}),
        "error_classes": dict(_first_present(raw_tools, "error_classes", "errorClasses", default={}) or {}),
    }


def _normalize_lifecycle(raw_lifecycle: dict[str, Any], turns: list[dict[str, Any]]) -> dict[str, Any]:
    turn_statuses = dict(_first_present(raw_lifecycle, "turn_statuses", "turnStatuses", default={}) or {})
    run_statuses = list(_first_present(raw_lifecycle, "run_statuses", "runStatuses", default=[]) or [])
    if not run_statuses and turns:
        run_statuses = [str(t.get("status") or "UNKNOWN") for t in turns if isinstance(t, dict)]
    return {
        "last_status": str(_first_present(raw_lifecycle, "last_status", "lastStatus", default="IDLE")),
        "recovered_runs": int(_first_present(raw_lifecycle, "recovered_runs", "recoveredRuns", default=0)),
        "turn_statuses": turn_statuses,
        "run_statuses": run_statuses,
    }


def _normalize_forensics(raw_forensics: dict[str, Any]) -> dict[str, Any]:
    return {
        "compaction_count": int(_first_present(raw_forensics, "compaction_count", "compactionCount", default=0)),
        "early_yields": int(_first_present(raw_forensics, "early_yields", "earlyYields", default=0)),
        "poll_calls": int(_first_present(raw_forensics, "poll_calls", "pollCalls", default=0)),
        "unpolled_running": int(_first_present(raw_forensics, "unpolled_running", "unpolledRunning", default=0)),
        "schema_errors": int(_first_present(raw_forensics, "schema_errors", "schemaErrors", default=0)),
        "phantom_paths": int(_first_present(raw_forensics, "phantom_paths", "phantomPaths", default=0)),
        "redundant_cd": int(_first_present(raw_forensics, "redundant_cd", "redundantCd", default=0)),
        "error_classes": dict(_first_present(raw_forensics, "error_classes", "errorClasses", default={}) or {}),
        "findings": list(raw_forensics.get("findings") or []),
    }


def normalize_metrics_export_v1(raw: dict[str, Any], *, export_bytes: int | None = None) -> dict[str, Any]:
    """Normalize a `MetricsExportV1` JSON payload (camelCase or already snake_case) into `harness_metrics` shape."""
    if not isinstance(raw, dict) or not raw:
        return {}
    schema = _first_present(raw, "schemaVersion", "schema_version")
    if schema is not None and schema != METRICS_EXPORT_SCHEMA_VERSION:
        raise ValueError(f"Unsupported metrics export schemaVersion: {schema!r}")

    totals = raw.get("totals") or {}
    turns = [t for t in (raw.get("turns") or []) if isinstance(t, dict)]
    tokens = _normalize_tokens(raw.get("tokens") or {}, totals)
    prefix = _normalize_prefix(raw.get("prefix") or {})
    latency = _normalize_latency(raw.get("latency") or {})
    tools = _normalize_tools(raw.get("tools") or {}, totals)
    lifecycle = _normalize_lifecycle(raw.get("lifecycle") or {}, turns)
    forensics = _normalize_forensics(raw.get("forensics") or {})
    raw_sub = raw.get("subagents") or {}
    subagents = {
        "count": int(raw_sub.get("count") or 0),
        "completed": int(raw_sub.get("completed") or 0),
        "failed": int(raw_sub.get("failed") or 0),
        "cancelled": int(raw_sub.get("cancelled") or 0),
        "total_input": int(_first_present(raw_sub, "total_input", "totalInput", default=0)),
        "total_output": int(_first_present(raw_sub, "total_output", "totalOutput", default=0)),
    }
    raw_comp = raw.get("compaction") or {}
    compaction = {
        "checkpoint_count": int(_first_present(raw_comp, "checkpoint_count", "checkpointCount", default=0)),
        "modes": dict(raw_comp.get("modes") or {}),
        "total_before_chars": int(_first_present(raw_comp, "total_before_chars", "totalBeforeChars", default=0)),
        "total_after_chars": int(_first_present(raw_comp, "total_after_chars", "totalAfterChars", default=0)),
        "avg_compression_ratio": float(_first_present(raw_comp, "avg_compression_ratio", "avgCompressionRatio", default=0.0)),
        "summarizer_input_tokens": int(_first_present(raw_comp, "summarizer_input_tokens", "summarizerInputTokens", default=0)),
        "summarizer_output_tokens": int(_first_present(raw_comp, "summarizer_output_tokens", "summarizerOutputTokens", default=0)),
        "post_compaction_rounds": int(_first_present(raw_comp, "post_compaction_rounds", "postCompactionRounds", default=0)),
        "post_compaction_cache_hit_rate": float(_first_present(raw_comp, "post_compaction_cache_hit_rate", "postCompactionCacheHitRate", default=0.0)),
    }
    cache_hit_rate = float(_first_present(raw, "cache_hit_rate", "cacheHitRate", default=totals.get("cacheHitRate") or 0.0))
    model_calls = int(_first_present(raw, "model_calls", "modelCalls", default=totals.get("modelRounds") or 0))
    compaction_calls = int(
        _first_present(raw, "compaction_calls", "compactionCalls", default=totals.get("compactionCount") or 0)
    )
    normalized: dict[str, Any] = {
        "schema_version": METRICS_EXPORT_SCHEMA_VERSION,
        "tree_id": _first_present(raw, "tree_id", "treeId"),
        "stream_id": _first_present(raw, "stream_id", "streamId"),
        "session_id": _first_present(raw, "session_id", "sessionId"),
        "head_seq": int(_first_present(raw, "head_seq", "headSeq", default=0)),
        "total_events": int(_first_present(raw, "total_events", "totalEvents", default=0)),
        "model": dict(raw.get("model") or {}),
        "model_calls": model_calls,
        "compaction_calls": compaction_calls,
        "retry_count": int(_first_present(raw, "retry_count", "retryCount", default=0)),
        "loop_notices": int(_first_present(raw, "loop_notices", "loopNotices", default=0)),
        "weighted_cost_tau": float(
            _first_present(raw, "weighted_cost_tau", "weightedCostTau", default=totals.get("weightedCostTau") or 0.0)
        ),
        "cache_hit_rate": cache_hit_rate,
        "cache_hit_pct": float(_first_present(raw, "cache_hit_pct", "cacheHitPct", default=round(cache_hit_rate * 100.0, 1))),
        "first_call_cache_hit_rate": float(_first_present(raw, "first_call_cache_hit_rate", "firstCallCacheHitRate", default=0.0)),
        "tokens": tokens,
        "prefix": prefix,
        "latency": latency,
        "tools": tools,
        "subagents": subagents,
        "compaction": compaction,
        "lifecycle": lifecycle,
        "forensics": forensics,
        "rounds": list(raw.get("rounds") or []),
        "turns": turns,
        "export_bytes": int(export_bytes if export_bytes is not None else _first_present(raw, "export_bytes", "db_bytes", default=0)),
    }
    return normalized


def load_metrics_export(source: str | Path | dict[str, Any]) -> dict[str, Any]:
    """Load and normalize a canonical `metrics-export.v1.json` file, JSON string, or parsed dict."""
    if isinstance(source, dict):
        return normalize_metrics_export_v1(source)
    if isinstance(source, Path):
        raw_bytes = source.read_bytes()
        payload = json.loads(raw_bytes.decode("utf-8"))
        return normalize_metrics_export_v1(payload, export_bytes=len(raw_bytes))
    text = str(source).strip()
    if text.startswith("{"):
        payload = json.loads(text)
        return normalize_metrics_export_v1(payload, export_bytes=len(text.encode("utf-8")))
    path = Path(text)
    raw_bytes = path.read_bytes()
    payload = json.loads(raw_bytes.decode("utf-8"))
    return normalize_metrics_export_v1(payload, export_bytes=len(raw_bytes))


async def export_device_metrics(
    client: Any,
    session_id: str,
    out_dir: str | Path,
) -> tuple[Path, dict[str, Any]]:
    """Fetch canonical `metrics-export.v1.json` via JSON-RPC `session/exportMetrics` and persist it locally."""
    response = await client.request("session/exportMetrics", {"sessionId": session_id})
    raw_json = response.get("metricsJson") if isinstance(response, dict) else None
    if isinstance(raw_json, str) and raw_json.strip():
        payload = json.loads(raw_json)
        serialized = raw_json
    elif isinstance(response, dict) and isinstance(response.get("metrics"), dict):
        payload = response["metrics"]
        serialized = json.dumps(payload, ensure_ascii=False, indent=2)
    else:
        raise ValueError(f"session/exportMetrics returned invalid payload for session '{session_id}': {response!r}")

    out_path = Path(out_dir) / METRICS_EXPORT_FILENAME
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(serialized + ("" if serialized.endswith("\n") else "\n"), encoding="utf-8")
    return out_path, normalize_metrics_export_v1(payload, export_bytes=out_path.stat().st_size)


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
        "compaction_checkpoints": int((metrics.get("compaction") or {}).get("checkpoint_count") or 0),
        "compaction_modes": dict((metrics.get("compaction") or {}).get("modes") or {}),
        "compaction_summarizer_input_tokens": int((metrics.get("compaction") or {}).get("summarizer_input_tokens") or 0),
        "post_compaction_cache_hit_rate": float((metrics.get("compaction") or {}).get("post_compaction_cache_hit_rate") or 0.0),
        "ttft_ms_p50": latency.get("ttft_ms_p50"),
        "wall_seconds": latency.get("wall_seconds"),
        "export_bytes": int(metrics.get("export_bytes") or metrics.get("db_bytes") or 0),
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
def _load_cached_export(path: Path, mtime_ns: int) -> dict[str, Any]:
    return load_metrics_export(path)


def sample_metrics(sample, score_meta, base: Path):
    """Hydrate and normalize sample metrics from `metrics-export.v1.json` or stored score metadata."""
    meta = sample.metadata or {}
    raw_metrics = dict(score_meta.get("harness_metrics") or meta.get("harness_metrics") or {})
    if raw_metrics.get("schemaVersion") == METRICS_EXPORT_SCHEMA_VERSION:
        metrics = normalize_metrics_export_v1(raw_metrics)
    else:
        metrics = raw_metrics

    export_ref = meta.get("metrics_export_path") or meta.get("metrics_path")
    if (not metrics or "effective_prefix_rewritten" not in (metrics.get("prefix") or {})) and export_ref:
        candidate = Path(export_ref)
        path = candidate if candidate.is_absolute() else (base / candidate)
        if path.is_file():
            try:
                loaded = _load_cached_export(path, path.stat().st_mtime_ns)
            except (OSError, ValueError, KeyError, IndexError):
                loaded = {}
            if loaded:
                metrics = {**loaded, **metrics}
                metrics["prefix"] = loaded["prefix"]
                metrics["model"] = loaded["model"]
                metrics["latency"] = {**loaded["latency"], **(metrics.get("latency") or {})}

    prefix = dict(metrics.get("prefix") or {})
    latency = dict(metrics.get("latency") or {})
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
