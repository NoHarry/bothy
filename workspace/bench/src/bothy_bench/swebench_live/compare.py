"""Paired A/B comparator and 4-state regression gate for SWE-bench-Live runs."""

from __future__ import annotations

import argparse
import csv
import json
import math
from pathlib import Path
import random
from typing import Any

from .artifacts import atomic_write_json
from .fingerprint import load_run_fingerprint
from .manifest import BenchmarkManifest, load_manifest
from .observations import TaskObservation, load_task_observation

_COMPARABLE_FINGERPRINT_KEYS = (
    "dataset",
    "split",
    "model",
    "canonical_model",
    "protocol",
    "api",
    "base_url_host",
    "reasoning_effort",
    "timeout_sec",
    "eval_timeout_sec",
    "cooperative_wall_clock_margin_sec",
)


def exact_mcnemar_p_value(n01: int, n10: int) -> float:
    """Exact two-sided binomial McNemar p-value over discordant pairs (zero SciPy dependency)."""
    n = n01 + n10
    if n == 0:
        return 1.0
    k = min(n01, n10)
    tail = sum(math.comb(n, i) for i in range(0, k + 1)) / (2.0**n)
    return min(1.0, 2.0 * tail)


def paired_bootstrap_ci(
    deltas: list[float],
    *,
    n_resamples: int = 10_000,
    seed: int = 20261224,
) -> dict[str, float]:
    """Deterministic paired bootstrap 95% CI on mean(B - A)."""
    n = len(deltas)
    if n == 0:
        return {"mean": 0.0, "ci95_low": 0.0, "ci95_high": 0.0}
    mean_val = sum(deltas) / n
    if all(abs(d - deltas[0]) < 1e-12 for d in deltas):
        return {"mean": mean_val, "ci95_low": mean_val, "ci95_high": mean_val}
    rng = random.Random(seed)
    means: list[float] = []
    for _ in range(n_resamples):
        total = 0.0
        for _ in range(n):
            total += deltas[rng.randrange(n)]
        means.append(total / n)
    means.sort()
    lo = means[int(0.025 * (n_resamples - 1))]
    hi = means[int(0.975 * (n_resamples - 1))]
    return {"mean": mean_val, "ci95_low": lo, "ci95_high": hi}


def _percentile(values: list[float], pct: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    idx = (len(ordered) - 1) * pct
    lo = int(idx)
    hi = min(lo + 1, len(ordered) - 1)
    frac = idx - lo
    return ordered[lo] * (1.0 - frac) + ordered[hi] * frac


def _parse_expected_test_list(raw: Any) -> set[str]:
    if isinstance(raw, list):
        return {str(x) for x in raw if str(x).strip()}
    if isinstance(raw, str) and raw.strip():
        try:
            loaded = json.loads(raw)
            if isinstance(loaded, list):
                return {str(x) for x in loaded if str(x).strip()}
        except json.JSONDecodeError:
            pass
    return set()


def _load_expected_tests_from_dataset(
    manifest: BenchmarkManifest,
) -> dict[str, tuple[set[str], set[str]]]:
    """Load official expected F2P/P2P test IDs from local Hugging Face cache when available."""
    if "/" not in manifest.dataset:
        return {}
    try:
        from datasets import load_dataset

        ds = load_dataset(manifest.dataset, split=manifest.split)
    except Exception:
        return {}
    want = set(manifest.instance_ids)
    out: dict[str, tuple[set[str], set[str]]] = {}
    for row in ds:
        iid = str(row.get("instance_id") or "")
        if iid not in want:
            continue
        out[iid] = (
            _parse_expected_test_list(row.get("FAIL_TO_PASS")),
            _parse_expected_test_list(row.get("PASS_TO_PASS")),
        )
    return out


def _summarize_side(obs: list[TaskObservation]) -> dict[str, Any]:
    n = len(obs)
    evaluated = [o for o in obs if o.resolved is not None]
    resolved_cnt = sum(1 for o in evaluated if o.resolved is True)
    eval_timeouts = sum(1 for o in obs if o.evaluation_status == "EVAL_TIMEOUT")
    unevaluated = sum(1 for o in obs if o.resolved is None)
    empty_patches = sum(1 for o in obs if o.present and o.patch_bytes == 0)

    f2p_ratios = [o.f2p_ratio for o in obs if o.f2p_ratio is not None]
    multi_f2p = [o.f2p_ratio for o in obs if o.f2p_total >= 2 and o.f2p_ratio is not None]
    p2p_eval = [o for o in obs if o.p2p_intact is not None]
    p2p_intact_cnt = sum(1 for o in p2p_eval if o.p2p_intact is True)

    total_in = sum(o.input_tokens for o in obs)
    total_cache = sum(o.cached_tokens for o in obs)
    total_out = sum(o.output_tokens for o in obs)
    total_cost = sum(o.cost_cny for o in obs)
    total_tools = sum(o.tool_calls for o in obs)
    total_grep = sum(o.grep_calls for o in obs)
    total_grep_hard = sum(o.grep_budget_failures for o in obs)
    total_grep_scan_trunc = sum(o.grep_scan_truncated for o in obs)
    total_alias = sum(o.alias_arg_calls for o in obs)
    alias_sdk_vals = [o.alias_remapped_sdk_calls for o in obs if o.alias_remapped_sdk_calls is not None]
    total_schema_err = sum(o.schema_error_calls for o in obs)
    total_loop = sum(o.loop_notices for o in obs)
    comp_challenges_vals = [o.completion_challenges for o in obs if o.completion_challenges is not None]
    budget_low_vals = [o.budget_low_notices for o in obs if o.budget_low_notices is not None]
    raw_trunc = sum(o.raw_truncated_tool_outputs for o in obs)

    return {
        "tasks": n,
        "present": sum(1 for o in obs if o.present),
        "evaluated": len(evaluated),
        "unevaluated": unevaluated,
        "resolved": resolved_cnt,
        # Strictly divide by total manifest task count `n` so missing evaluations can never inflate resolve rate.
        "resolve_rate": (resolved_cnt / n) if n else 0.0,
        "eval_timeouts": eval_timeouts,
        "empty_patches": empty_patches,
        "macro_f2p": (sum(f2p_ratios) / len(f2p_ratios)) if f2p_ratios else None,
        "macro_f2p_multi_test": (sum(multi_f2p) / len(multi_f2p)) if multi_f2p else None,
        "p2p_checked": len(p2p_eval),
        "p2p_intact": p2p_intact_cnt,
        "p2p_intact_rate": (p2p_intact_cnt / len(p2p_eval)) if p2p_eval else None,
        "p2p_missing_tasks": sum(1 for o in obs if o.p2p_missing > 0),
        "total_tool_calls": total_tools,
        "grep_calls": total_grep,
        "grep_budget_failures": total_grep_hard,
        "grep_scan_truncated": total_grep_scan_trunc,
        "grep_scan_budget_hits": total_grep_hard + total_grep_scan_trunc,
        "grep_budget_failure_rate": (total_grep_hard / total_grep) if total_grep else 0.0,
        "grep_scan_budget_hit_rate": ((total_grep_hard + total_grep_scan_trunc) / total_grep) if total_grep else 0.0,
        "alias_arg_calls": total_alias,
        "alias_remapped_sdk_calls": sum(alias_sdk_vals) if alias_sdk_vals else None,
        "schema_error_calls": total_schema_err,
        "schema_error_rate": (total_schema_err / total_tools) if total_tools else 0.0,
        "compaction_calls": sum(o.compaction_calls for o in obs),
        "loop_notices": total_loop,
        "completion_challenges": sum(comp_challenges_vals) if comp_challenges_vals else None,
        "budget_low_notices": sum(budget_low_vals) if budget_low_vals else None,
        "cache_hit_rate": (total_cache / total_in) if total_in else 0.0,
        "total_input_tokens": total_in,
        "total_cached_tokens": total_cache,
        "total_output_tokens": total_out,
        "total_cost_cny": round(total_cost, 4),
        "cost_per_resolved_cny": round(total_cost / resolved_cnt, 4) if resolved_cnt else None,
        "duration_p50_sec": round(_percentile([o.duration_sec for o in obs], 0.50), 2),
        "duration_p95_sec": round(_percentile([o.duration_sec for o in obs], 0.95), 2),
        "peak_input_p50": round(_percentile([float(o.peak_input_tokens) for o in obs], 0.50), 1),
        "peak_input_p95": round(_percentile([float(o.peak_input_tokens) for o in obs], 0.95), 1),
        "round_input_growth_proxy_p95_median": round(_percentile([o.round_input_growth_tokens_proxy_p95 for o in obs], 0.50), 1),
        "max_observation_chars_p50": round(_percentile([float(o.max_observation_chars) for o in obs], 0.50), 1),
        "max_observation_chars_p95": round(_percentile([float(o.max_observation_chars) for o in obs], 0.95), 1),
        "observation_chars_censored_legacy": raw_trunc > 0,
        "unparseable_tool_outputs": sum(o.unparseable_tool_outputs for o in obs),
        "raw_truncated_tool_outputs": raw_trunc,
        "structured_truncated_tool_outputs": sum(o.structured_truncated_tool_outputs for o in obs),
    }


def _evaluate_gate(
    *,
    manifest: BenchmarkManifest,
    obs_a: list[TaskObservation],
    obs_b: list[TaskObservation],
    fp_a: dict[str, Any] | None,
    fp_b: dict[str, Any] | None,
    allow_legacy_baseline: bool,
    sum_a: dict[str, Any],
    sum_b: dict[str, Any],
    n01: int,
    n10: int,
    new_p2p_regressions: dict[str, dict[str, list[str]]],
) -> dict[str, Any]:
    reasons: list[str] = []
    missing_a = [o.instance_id for o in obs_a if not o.present]
    missing_b = [o.instance_id for o in obs_b if not o.present]
    if missing_a or missing_b:
        reasons.append(f"missing_tasks: A={len(missing_a)}, B={len(missing_b)}")

    uneval_a = [o.instance_id for o in obs_a if o.present and o.resolved is None]
    uneval_b = [o.instance_id for o in obs_b if o.present and o.resolved is None]
    if uneval_a or uneval_b:
        reasons.append(f"unevaluated_tasks: A={len(uneval_a)}, B={len(uneval_b)}")

    if fp_a and fp_b:
        for key in _COMPARABLE_FINGERPRINT_KEYS:
            if fp_a.get(key) != fp_b.get(key):
                reasons.append(f"fingerprint_mismatch({key}): A={fp_a.get(key)!r} vs B={fp_b.get(key)!r}")
        if fp_a.get("manifest_sha256") and fp_b.get("manifest_sha256") and fp_a.get("manifest_sha256") != fp_b.get("manifest_sha256"):
            reasons.append("fingerprint_mismatch(manifest_sha256)")
    elif not allow_legacy_baseline and (fp_a is None or fp_b is None):
        reasons.append("missing_run_fingerprint (pass --allow-legacy-baseline when comparing against pre-fingerprint baseline)")

    if reasons:
        return {"decision": "NOT_COMPARABLE", "reasons": reasons}

    net_delta = n01 - n10
    resolve_delta_pp = (sum_b["resolve_rate"] - sum_a["resolve_rate"]) * 100.0
    cache_delta_pp = (sum_b["cache_hit_rate"] - sum_a["cache_hit_rate"]) * 100.0
    cost_ratio = (sum_b["total_cost_cny"] / sum_a["total_cost_cny"]) if sum_a["total_cost_cny"] > 0 else 1.0

    fail_reasons: list[str] = []
    if resolve_delta_pp < -3.0 or (n10 - n01) >= 2:
        fail_reasons.append(f"resolve_regression: net={net_delta:+d} ({resolve_delta_pp:+.2f}pp)")
    if cache_delta_pp < -3.0:
        fail_reasons.append(f"cache_hit_regression: {cache_delta_pp:+.2f}pp")
    if cost_ratio > 1.25:
        fail_reasons.append(f"cost_explosion: ratio={cost_ratio:.2f}x")
    if new_p2p_regressions and net_delta <= 0:
        fail_reasons.append(f"uncompensated_p2p_regressions: {len(new_p2p_regressions)} task(s)")
    if fail_reasons:
        return {"decision": "FAIL", "reasons": fail_reasons}

    review_reasons: list[str] = []
    if n10 > 0:
        review_reasons.append(f"task_regressions_present: n10={n10} (n01={n01})")
    if new_p2p_regressions:
        review_reasons.append(f"new_p2p_failures_or_missing_in_{len(new_p2p_regressions)}_tasks")
    if cost_ratio > 1.10:
        review_reasons.append(f"moderate_cost_increase: ratio={cost_ratio:.2f}x")
    if review_reasons:
        return {"decision": "REVIEW", "reasons": review_reasons}

    return {
        "decision": "PASS",
        "reasons": [
            f"manifest={manifest.name} n={len(manifest.instance_ids)} net_resolved={net_delta:+d} ({resolve_delta_pp:+.2f}pp) "
            f"cache_delta={cache_delta_pp:+.2f}pp cost_ratio={cost_ratio:.2f}x",
        ],
    }


def compare_runs(
    *,
    run_a: Path,
    run_b: Path,
    manifest_path: Path,
    out_dir: Path | None = None,
    allow_legacy_baseline: bool = True,
    bootstrap_resamples: int = 10_000,
    seed: int = 20261224,
    expected_tests_override: dict[str, tuple[set[str], set[str]]] | None = None,
) -> dict[str, Any]:
    """Compare two SWE-bench-Live runs over an exact manifest and optionally persist reports."""
    manifest = load_manifest(manifest_path)
    expected_map = expected_tests_override if expected_tests_override is not None else _load_expected_tests_from_dataset(manifest)
    obs_a = [
        load_task_observation(
            run_a,
            iid,
            expected_f2p=expected_map[iid][0] if iid in expected_map else None,
            expected_p2p=expected_map[iid][1] if iid in expected_map else None,
        )
        for iid in manifest.instance_ids
    ]
    obs_b = [
        load_task_observation(
            run_b,
            iid,
            expected_f2p=expected_map[iid][0] if iid in expected_map else None,
            expected_p2p=expected_map[iid][1] if iid in expected_map else None,
        )
        for iid in manifest.instance_ids
    ]
    fp_a = load_run_fingerprint(run_a)
    fp_b = load_run_fingerprint(run_b)

    n11 = n01 = n10 = n00 = 0
    wins: list[str] = []
    regressions: list[str] = []
    new_p2p_regressions: dict[str, dict[str, list[str]]] = {}
    paired_rows: list[dict[str, Any]] = []

    resolve_deltas: list[float] = []
    cost_deltas: list[float] = []
    duration_deltas: list[float] = []
    token_deltas: list[float] = []

    for a, b in zip(obs_a, obs_b):
        if a.resolved is not None and b.resolved is not None:
            if a.resolved and b.resolved:
                n11 += 1
            elif (not a.resolved) and b.resolved:
                n01 += 1
                wins.append(a.instance_id)
            elif a.resolved and (not b.resolved):
                n10 += 1
                regressions.append(a.instance_id)
            else:
                n00 += 1
            resolve_deltas.append(float(int(b.resolved) - int(a.resolved)))
        if a.present and b.present:
            cost_deltas.append(b.cost_cny - a.cost_cny)
            duration_deltas.append(b.duration_sec - a.duration_sec)
            token_deltas.append(float((b.input_tokens + b.output_tokens) - (a.input_tokens + a.output_tokens)))
        new_p2p_failed = sorted(set(b.p2p_failed_ids) - set(a.p2p_failed_ids))
        new_p2p_missing = sorted(set(b.p2p_missing_ids) - set(a.p2p_missing_ids))
        if new_p2p_failed or new_p2p_missing:
            new_p2p_regressions[a.instance_id] = {
                "failed": new_p2p_failed,
                "missing": new_p2p_missing,
            }
        paired_rows.append(
            {
                "instance_id": a.instance_id,
                "repo": b.repo or a.repo,
                "a_resolved": a.resolved,
                "b_resolved": b.resolved,
                "flip": (
                    "WIN" if (a.resolved is False and b.resolved is True)
                    else ("REGRESSION" if (a.resolved is True and b.resolved is False) else "SAME")
                ),
                "a_eval_status": a.evaluation_status,
                "b_eval_status": b.evaluation_status,
                "a_f2p_ratio": a.f2p_ratio,
                "b_f2p_ratio": b.f2p_ratio,
                "a_p2p_failed": a.p2p_failed,
                "b_p2p_failed": b.p2p_failed,
                "a_p2p_missing": a.p2p_missing,
                "b_p2p_missing": b.p2p_missing,
                "new_p2p_regression_count": len(new_p2p_failed) + len(new_p2p_missing),
                "a_duration_sec": a.duration_sec,
                "b_duration_sec": b.duration_sec,
                "a_cost_cny": round(a.cost_cny, 4),
                "b_cost_cny": round(b.cost_cny, 4),
                "a_cache_hit_rate": round(a.cache_hit_rate, 4),
                "b_cache_hit_rate": round(b.cache_hit_rate, 4),
                "a_grep_budget_failures": a.grep_budget_failures,
                "b_grep_budget_failures": b.grep_budget_failures,
                "a_grep_scan_truncated": a.grep_scan_truncated,
                "b_grep_scan_truncated": b.grep_scan_truncated,
                "a_schema_error_calls": a.schema_error_calls,
                "b_schema_error_calls": b.schema_error_calls,
                "a_loop_notices": a.loop_notices,
                "b_loop_notices": b.loop_notices,
                "a_peak_input_tokens": a.peak_input_tokens,
                "b_peak_input_tokens": b.peak_input_tokens,
            }
        )

    sum_a = _summarize_side(obs_a)
    sum_b = _summarize_side(obs_b)
    gate = _evaluate_gate(
        manifest=manifest,
        obs_a=obs_a,
        obs_b=obs_b,
        fp_a=fp_a,
        fp_b=fp_b,
        allow_legacy_baseline=allow_legacy_baseline,
        sum_a=sum_a,
        sum_b=sum_b,
        n01=n01,
        n10=n10,
        new_p2p_regressions=new_p2p_regressions,
    )

    deltas_summary = {
        "net_resolved": n01 - n10,
        "resolve_rate_pp": round((sum_b["resolve_rate"] - sum_a["resolve_rate"]) * 100.0, 2),
        "cache_hit_rate_pp": round((sum_b["cache_hit_rate"] - sum_a["cache_hit_rate"]) * 100.0, 2),
        "cost_cny_delta": round(sum_b["total_cost_cny"] - sum_a["total_cost_cny"], 4),
        "grep_budget_failure_rate_pp": round((sum_b["grep_budget_failure_rate"] - sum_a["grep_budget_failure_rate"]) * 100.0, 2),
        "grep_scan_budget_hit_rate_pp": round((sum_b["grep_scan_budget_hit_rate"] - sum_a["grep_scan_budget_hit_rate"]) * 100.0, 2),
        "schema_error_rate_pp": round((sum_b["schema_error_rate"] - sum_a["schema_error_rate"]) * 100.0, 2),
        "unparseable_tool_outputs_delta": sum_b["unparseable_tool_outputs"] - sum_a["unparseable_tool_outputs"],
    }

    comparison = {
        "schema_version": 1,
        "manifest": {
            "name": manifest.name,
            "path": str(manifest_path),
            "dataset": manifest.dataset,
            "split": manifest.split,
            "count": len(manifest.instance_ids),
            "manifest_sha256": manifest.manifest_sha256,
            "expected_test_ids_loaded": len(expected_map),
        },
        "run_a": {"path": str(run_a), "fingerprint": fp_a, "summary": sum_a},
        "run_b": {"path": str(run_b), "fingerprint": fp_b, "summary": sum_b},
        "paired": {
            "n11": n11,
            "n01_wins": n01,
            "n10_regressions": n10,
            "n00": n00,
            "net_delta": n01 - n10,
            "mcnemar_p_exact": exact_mcnemar_p_value(n01, n10),
            "win_ids": wins,
            "regression_ids": regressions,
            "new_p2p_regressions": new_p2p_regressions,
        },
        "deltas": deltas_summary,
        "bootstrap": {
            "resamples": bootstrap_resamples,
            "resolve_rate_delta": paired_bootstrap_ci(resolve_deltas, n_resamples=bootstrap_resamples, seed=seed),
            "cost_cny_per_task_delta": paired_bootstrap_ci(cost_deltas, n_resamples=bootstrap_resamples, seed=seed + 1),
            "duration_sec_per_task_delta": paired_bootstrap_ci(duration_deltas, n_resamples=bootstrap_resamples, seed=seed + 2),
            "raw_tokens_per_task_delta": paired_bootstrap_ci(token_deltas, n_resamples=bootstrap_resamples, seed=seed + 3),
        },
        "gate": gate,
        "paired_tasks": paired_rows,
    }

    if out_dir is not None:
        out_dir.mkdir(parents=True, exist_ok=True)
        atomic_write_json(out_dir / "comparison.json", comparison)
        atomic_write_json(out_dir / "gate.json", gate)
        _write_paired_csv(out_dir / "paired_tasks.csv", paired_rows)
        (out_dir / "report.md").write_text(render_markdown_report(comparison), encoding="utf-8")
    return comparison


def _write_paired_csv(path: Path, rows: list[dict[str, Any]]) -> None:
    if not rows:
        path.write_text("", encoding="utf-8")
        return
    fieldnames = list(rows[0].keys())
    with path.open("w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=fieldnames)
        writer.writeheader()
        writer.writerows(rows)


def render_markdown_report(comp: dict[str, Any]) -> str:
    """Render concise 2-page Markdown A/B comparison report (Page 1 Outcome, Page 2 Process & Efficiency)."""
    m = comp["manifest"]
    sa = comp["run_a"]["summary"]
    sb = comp["run_b"]["summary"]
    p = comp["paired"]
    d = comp["deltas"]
    g = comp["gate"]
    bs = comp["bootstrap"]

    def _pct(val: float | None) -> str:
        return "N/A" if val is None else f"{val * 100.0:.2f}%"

    def _cny(val: float | None) -> str:
        return "N/A" if val is None else f"¥{val:.2f}"

    def _obs_label(s: dict[str, Any]) -> str:
        base = f"{s['max_observation_chars_p50']:.0f} / {s['max_observation_chars_p95']:.0f}"
        return f"{base} (censored@8192)" if s["observation_chars_censored_legacy"] else base

    lines = [
        f"# SWE-bench-Live A/B Comparison — `{m['name']}` (n={m['count']})",
        "",
        f"- **Gate**: **{g['decision']}** ({'; '.join(g['reasons'])})",
        f"- **Run A (Baseline)**: `{comp['run_a']['path']}`",
        f"- **Run B (Candidate)**: `{comp['run_b']['path']}`",
        "",
        "## Page 1 — Outcome",
        "",
        "| Metric | Run A | Run B | Delta |",
        "|---|---:|---:|---:|",
        f"| Resolved (over manifest n={m['count']}) | {sa['resolved']}/{sa['tasks']} ({_pct(sa['resolve_rate'])}) | {sb['resolved']}/{sb['tasks']} ({_pct(sb['resolve_rate'])}) | {d['net_resolved']:+d} ({d['resolve_rate_pp']:+.2f} pp) |",
        f"| Macro F2P | {_pct(sa['macro_f2p'])} | {_pct(sb['macro_f2p'])} | - |",
        f"| Macro F2P (multi-test >=2) | {_pct(sa['macro_f2p_multi_test'])} | {_pct(sb['macro_f2p_multi_test'])} | - |",
        f"| P2P Intact (0 failed & 0 missing) | {sa['p2p_intact']}/{sa['p2p_checked']} ({_pct(sa['p2p_intact_rate'])}) | {sb['p2p_intact']}/{sb['p2p_checked']} ({_pct(sb['p2p_intact_rate'])}) | new broken/missing tasks: {len(p['new_p2p_regressions'])} |",
        f"| Empty Patches / Unevaluated | {sa['empty_patches']} / {sa['unevaluated']} | {sb['empty_patches']} / {sb['unevaluated']} | {sb['empty_patches'] - sa['empty_patches']:+d} / {sb['unevaluated'] - sa['unevaluated']:+d} |",
        "",
        f"- **Paired Flip Matrix**: `n11={p['n11']}`, `n01(wins)={p['n01_wins']}`, `n10(regressions)={p['n10_regressions']}`, `n00={p['n00']}`, exact McNemar `p={p['mcnemar_p_exact']:.4f}`",
        f"- **Resolve Delta 95% Bootstrap CI ({bs['resamples']}x)**: `{bs['resolve_rate_delta']['mean'] * 100:+.2f} pp` (`[{bs['resolve_rate_delta']['ci95_low'] * 100:+.2f}, {bs['resolve_rate_delta']['ci95_high'] * 100:+.2f}]`)",
    ]
    if p["win_ids"]:
        lines.append(f"- **Wins (`n01`)**: {', '.join(f'`{x}`' for x in p['win_ids'])}")
    if p["regression_ids"]:
        lines.append(f"- **Regressions (`n10`)**: {', '.join(f'`{x}`' for x in p['regression_ids'])}")
    if p["new_p2p_regressions"]:
        lines.append(f"- **New P2P Regressions (failed/missing)**: {json.dumps(p['new_p2p_regressions'], ensure_ascii=False)}")

    lines.extend(
        [
            "",
            "## Page 2 — Process & Efficiency",
            "",
            "| Metric | Run A | Run B | Delta |",
            "|---|---:|---:|---:|",
            f"| Grep Hard Failures / Scan-Truncated | {sa['grep_budget_failures']}/{sa['grep_calls']} ({_pct(sa['grep_budget_failure_rate'])}) / {sa['grep_scan_truncated']} | {sb['grep_budget_failures']}/{sb['grep_calls']} ({_pct(sb['grep_budget_failure_rate'])}) / {sb['grep_scan_truncated']} | hard {d['grep_budget_failure_rate_pp']:+.2f} pp, total {d['grep_scan_budget_hit_rate_pp']:+.2f} pp |",
            f"| Alias (Raw / SDK Remapped) & Schema Errors | {sa['alias_arg_calls']} / {sa['alias_remapped_sdk_calls']} & {sa['schema_error_calls']} ({_pct(sa['schema_error_rate'])}) | {sb['alias_arg_calls']} / {sb['alias_remapped_sdk_calls']} & {sb['schema_error_calls']} ({_pct(sb['schema_error_rate'])}) | {d['schema_error_rate_pp']:+.2f} pp |",
            f"| Loop Notices / Compactions | {sa['loop_notices']} / {sa['compaction_calls']} | {sb['loop_notices']} / {sb['compaction_calls']} | {sb['loop_notices'] - sa['loop_notices']:+d} / {sb['compaction_calls'] - sa['compaction_calls']:+d} |",
            f"| Completion Challenges / BudgetLow | {sa['completion_challenges']} / {sa['budget_low_notices']} | {sb['completion_challenges']} / {sb['budget_low_notices']} | - |",
            f"| Peak Input Tokens (p50 / p95) | {sa['peak_input_p50']:.0f} / {sa['peak_input_p95']:.0f} | {sb['peak_input_p50']:.0f} / {sb['peak_input_p95']:.0f} | - |",
            f"| Round Input Growth Proxy p95 (median, apples-to-apples) | {sa['round_input_growth_proxy_p95_median']:.0f} | {sb['round_input_growth_proxy_p95_median']:.0f} | {sb['round_input_growth_proxy_p95_median'] - sa['round_input_growth_proxy_p95_median']:+.0f} |",
            f"| Max Observation Chars (p50 / p95) | {_obs_label(sa)} | {_obs_label(sb)} | - |",
            f"| Unparseable Tool Outputs | {sa['unparseable_tool_outputs']} | {sb['unparseable_tool_outputs']} | {d['unparseable_tool_outputs_delta']:+d} |",
            f"| Prompt Cache Hit Rate | {_pct(sa['cache_hit_rate'])} | {_pct(sb['cache_hit_rate'])} | {d['cache_hit_rate_pp']:+.2f} pp |",
            f"| Duration p50 / p95 (s) | {sa['duration_p50_sec']} / {sa['duration_p95_sec']} | {sb['duration_p50_sec']} / {sb['duration_p95_sec']} | - |",
            f"| Total Cost (CNY) | ¥{sa['total_cost_cny']:.2f} | ¥{sb['total_cost_cny']:.2f} | ¥{d['cost_cny_delta']:+.2f} |",
            f"| Cost per Resolved (CNY) | {_cny(sa['cost_per_resolved_cny'])} | {_cny(sb['cost_per_resolved_cny'])} | - |",
            "",
        ]
    )
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Paired A/B comparator for SWE-bench-Live runs.")
    parser.add_argument("run_a", type=Path, help="Baseline run directory")
    parser.add_argument("run_b", type=Path, help="Candidate run directory")
    parser.add_argument("--manifest", type=Path, required=True, help="Manifest JSON defining exact task set")
    parser.add_argument("--out-dir", type=Path, default=None, help="Directory to write report.md, comparison.json, paired_tasks.csv, gate.json")
    parser.add_argument("--strict-fingerprints", action="store_true", help="Require run_fingerprint.json on both runs")
    parser.add_argument("--resamples", type=int, default=10_000)
    args = parser.parse_args(argv)

    comp = compare_runs(
        run_a=args.run_a,
        run_b=args.run_b,
        manifest_path=args.manifest,
        out_dir=args.out_dir,
        allow_legacy_baseline=not args.strict_fingerprints,
        bootstrap_resamples=args.resamples,
    )
    print(render_markdown_report(comp))
    return 0 if comp["gate"]["decision"] in ("PASS", "REVIEW") else 2


if __name__ == "__main__":
    raise SystemExit(main())
