"""MiniMax-Code-style Agent Efficiency & Pareto Reporter for Harbor job directories.

Implements Eq. (1), (3), (4), (18) and Table 2 non-inferiority gate (10,000-resample
paired task-bootstrap 95% CI) over any Harbor job directory (Bothy, OpenCode, Codex,
Claude Code, pi, Hermes, DeepSeek Harness).
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from datetime import datetime
import json
from pathlib import Path
import random
from typing import Any

DEFAULT_ALPHA_U = 1.0
DEFAULT_ALPHA_C = 0.2
DEFAULT_ALPHA_O = 4.0
DEFAULT_NON_INFERIORITY_MARGIN = 0.05
# DeepSeek official peak pricing per 1M tokens in CNY (input/cache_read/output).
DEEPSEEK_CNY_PER_M = (2.0, 0.04, 8.0)


@dataclass(frozen=True)
class TrialMetrics:
    task_name: str
    reward: float
    passed: bool
    errored: bool
    uncached_input: int
    cache_read: int
    output: int
    requests: int
    duration_sec: float
    summarizer_input: int = 0
    summarizer_output: int = 0

    @property
    def raw_tokens(self) -> int:
        return self.uncached_input + self.cache_read + self.output

    def weighted_tau(self, alpha_u: float = DEFAULT_ALPHA_U, alpha_c: float = DEFAULT_ALPHA_C, alpha_o: float = DEFAULT_ALPHA_O) -> float:
        return alpha_u * self.uncached_input + alpha_c * self.cache_read + alpha_o * self.output


@dataclass(frozen=True)
class JobEfficiencySummary:
    label: str
    job_dir: Path
    n_planned: int
    n_passed: int
    n_errored: int
    mean_q: float
    total_uncached: int
    total_cache_read: int
    total_output: int
    total_raw_tokens: int
    total_tau: float
    total_requests: int
    cache_hit_rate: float
    raw_per_task_m: float
    tau_per_task_m: float
    tps_m: float | None
    rps: float | None
    cost_cny_per_task: float
    trials: tuple[TrialMetrics, ...]
    tau_p50_m: float = 0.0
    tau_p90_m: float = 0.0
    total_summarizer_tokens: int = 0
    mean_duration_sec: float = 0.0


def _load_json(path: Path) -> dict[str, Any] | None:
    if not path.is_file():
        return None
    try:
        obj = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    return obj if isinstance(obj, dict) else None


def _extract_tokens_and_requests(trial_dir: Path, trial_result: dict[str, Any]) -> tuple[int, int, int, int, int, int]:
    agent_res = trial_result.get("agent_result") or {}
    meta = agent_res.get("metadata") or {}
    total_in = int(agent_res.get("n_input_tokens") or 0)
    cache = int(agent_res.get("n_cache_tokens") or 0)
    out = int(agent_res.get("n_output_tokens") or 0)
    s_in = int(meta.get("bothy_summarizer_input_tokens") or 0)
    s_out = int(meta.get("bothy_summarizer_output_tokens") or 0)
    already_incl = bool(meta.get("bothy_includes_summarizer_usage"))
    reqs = 0
    metrics = _load_json(trial_dir / "agent" / "metrics-export.v1.json")
    if metrics:
        toks = metrics.get("tokens") or {}
        if total_in == 0 and out == 0:
            total_in = int(toks.get("input") or 0)
            cache = int(toks.get("cache_read") or toks.get("cacheRead") or 0)
            out = int(toks.get("output") or 0) + int(toks.get("reasoning") or 0)
            already_incl = False
        comp = metrics.get("compaction") or {}
        if isinstance(comp, dict):
            s_in = max(s_in, int(comp.get("summarizerInputTokens") or comp.get("summarizer_input_tokens") or 0))
            s_out = max(s_out, int(comp.get("summarizerOutputTokens") or comp.get("summarizer_output_tokens") or 0))
        reqs = int(metrics.get("model_calls") or metrics.get("modelCalls") or 0)
    if not already_incl and (s_in > 0 or s_out > 0):
        total_in += s_in
        out += s_out
    if reqs == 0:
        traj = _load_json(trial_dir / "agent" / "trajectory.json")
        if traj and isinstance(traj.get("steps"), list):
            reqs = sum(1 for s in traj["steps"] if isinstance(s, dict) and s.get("source") == "agent")
    uncached = max(0, total_in - cache)
    return uncached, cache, out, reqs, s_in, s_out


def _percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    idx = (len(ordered) - 1) * p
    lo = int(idx)
    hi = min(lo + 1, len(ordered) - 1)
    frac = idx - lo
    return ordered[lo] * (1.0 - frac) + ordered[hi] * frac


def _parse_trial_dir(trial_dir: Path, pass_threshold: float) -> TrialMetrics | None:
    res = _load_json(trial_dir / "result.json")
    if res is None:
        return None
    task_name = str(res.get("task_name") or trial_dir.name.split("__", 1)[0])
    rewards = ((res.get("verifier_result") or {}).get("rewards")) or {}
    reward_vals = [float(v) for v in rewards.values() if isinstance(v, (int, float))]
    reward = sum(reward_vals) / len(reward_vals) if reward_vals else 0.0
    errored = res.get("exception_info") is not None
    uncached, cache, out, reqs, s_in, s_out = _extract_tokens_and_requests(trial_dir, res)
    ae = res.get("agent_execution") or {}
    dur = float(ae.get("duration_sec") or 0.0)
    if dur <= 0.0 and ae.get("started_at") and ae.get("finished_at"):
        try:
            dur = max(0.0, (datetime.fromisoformat(ae["finished_at"]) - datetime.fromisoformat(ae["started_at"])).total_seconds())
        except ValueError:
            dur = 0.0
    return TrialMetrics(
        task_name=task_name,
        reward=reward,
        passed=reward >= pass_threshold,
        errored=errored,
        uncached_input=uncached,
        cache_read=cache,
        output=out,
        requests=reqs,
        duration_sec=dur,
        summarizer_input=s_in,
        summarizer_output=s_out,
    )


def summarize_job(
    job_dir: Path,
    *,
    label: str | None = None,
    pass_threshold: float = 0.999,
    alpha_u: float = DEFAULT_ALPHA_U,
    alpha_c: float = DEFAULT_ALPHA_C,
    alpha_o: float = DEFAULT_ALPHA_O,
    rates_cny_per_m: tuple[float, float, float] = DEEPSEEK_CNY_PER_M,
) -> JobEfficiencySummary:
    """Aggregate a Harbor job directory using MiniMax Code total-ratio efficiency equations."""
    trials = tuple(
        parsed
        for sub in sorted(job_dir.iterdir())
        if sub.is_dir() and (parsed := _parse_trial_dir(sub, pass_threshold)) is not None
    )
    n = len(trials)
    w = sum(1 for t in trials if t.passed)
    u = sum(t.uncached_input for t in trials)
    r = sum(t.cache_read for t in trials)
    o = sum(t.output for t in trials)
    raw = u + r + o
    taus = [t.weighted_tau(alpha_u, alpha_c, alpha_o) for t in trials]
    tau = sum(taus)
    reqs = sum(t.requests for t in trials)
    s_tot = sum(t.summarizer_input + t.summarizer_output for t in trials)
    mean_dur = (sum(t.duration_sec for t in trials) / n) if n else 0.0
    cny_total = (u * rates_cny_per_m[0] + r * rates_cny_per_m[1] + o * rates_cny_per_m[2]) / 1_000_000.0
    return JobEfficiencySummary(
        label=label or job_dir.name,
        job_dir=job_dir,
        n_planned=n,
        n_passed=w,
        n_errored=sum(1 for t in trials if t.errored),
        mean_q=(sum(t.reward for t in trials) / n) if n else 0.0,
        total_uncached=u,
        total_cache_read=r,
        total_output=o,
        total_raw_tokens=raw,
        total_tau=tau,
        total_requests=reqs,
        cache_hit_rate=(r / (u + r)) if (u + r) > 0 else 0.0,
        raw_per_task_m=(raw / n / 1_000_000.0) if n else 0.0,
        tau_per_task_m=(tau / n / 1_000_000.0) if n else 0.0,
        tps_m=(raw / w / 1_000_000.0) if w else None,
        rps=(reqs / w) if w else None,
        cost_cny_per_task=(cny_total / n) if n else 0.0,
        trials=trials,
        tau_p50_m=_percentile(taus, 0.50) / 1_000_000.0,
        tau_p90_m=_percentile(taus, 0.90) / 1_000_000.0,
        total_summarizer_tokens=s_tot,
        mean_duration_sec=mean_dur,
    )


def paired_non_inferiority_gate(
    baseline: JobEfficiencySummary,
    candidate: JobEfficiencySummary,
    *,
    margin: float = DEFAULT_NON_INFERIORITY_MARGIN,
    resamples: int = 10_000,
    seed: int = 20261221,
) -> dict[str, Any]:
    """Paired task-bootstrap 95% CI & Table 2 non-inferiority verdict (candidate vs baseline)."""
    b_map = {t.task_name: t for t in baseline.trials}
    c_map = {t.task_name: t for t in candidate.trials}
    common = sorted(set(b_map) & set(c_map))
    if not common:
        return {"paired_tasks": 0, "verdict": "no_overlap"}
    deltas = [c_map[k].reward - b_map[k].reward for k in common]
    rng = random.Random(seed)
    n = len(deltas)
    boot = sorted(sum(deltas[rng.randrange(n)] for _ in range(n)) / n for _ in range(resamples))
    lo, hi = boot[int(0.025 * resamples)], boot[int(0.975 * resamples)]
    delta_q = sum(deltas) / n
    b_tau = sum(b_map[k].weighted_tau() for k in common)
    c_tau = sum(c_map[k].weighted_tau() for k in common)
    cheaper = c_tau < b_tau
    verdict = _classify_gate(lo, hi, margin, cheaper, c_tau <= b_tau)
    return {
        "paired_tasks": n,
        "delta_q": round(delta_q, 4),
        "ci95": [round(lo, 4), round(hi, 4)],
        "margin": margin,
        "tau_ratio": round(c_tau / b_tau, 4) if b_tau > 0 else None,
        "verdict": verdict,
    }


def _classify_gate(lo: float, hi: float, margin: float, cheaper: bool, not_costlier: bool) -> str:
    if lo > 0 and not_costlier:
        return "valid_optimization_superior"
    if -margin < lo <= 0 and cheaper:
        return "valid_optimization_non_inferior"
    if lo > 0 and not not_costlier:
        return "quality_cost_tradeoff"
    if hi <= -margin and cheaper:
        return "cost_quality_tradeoff_inferior"
    if cheaper:
        return "inconclusive_margin_crossed"
    return "not_an_optimization"


def per_task_tau_wins(summaries: list[JobEfficiencySummary]) -> dict[str, int]:
    """Count per-task lowest-tau wins among tasks passed by all compared runs."""
    if len(summaries) < 2:
        return {}
    maps = [{t.task_name: t for t in s.trials} for s in summaries]
    common = sorted(set.intersection(*(set(m) for m in maps))) if maps else []
    wins = {s.label: 0 for s in summaries}
    for task in common:
        passing = [(s.label, m[task].weighted_tau()) for s, m in zip(summaries, maps) if m[task].passed]
        if len(passing) == len(summaries):
            winner = min(passing, key=lambda x: x[1])[0]
            wins[winner] += 1
    return wins


def format_markdown_table(summaries: list[JobEfficiencySummary]) -> str:
    """Render a MiniMax Table 15 style Markdown leaderboard comparison table."""
    wins = per_task_tau_wins(summaries)
    lines = [
        "| Run | Tasks | Pass (W) | Err | Mean Q | Cache Hit | Raw/Task (M) | τ/Task (M) | τ P50 (M) | τ P90 (M) | TPS (M/pass) | RPS | SumTok (K) | Avg Dur | τ Wins | ¥/Task |",
        "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for s in summaries:
        tps = f"{s.tps_m:.2f}" if s.tps_m is not None else "—"
        rps = f"{s.rps:.1f}" if s.rps is not None else "—"
        win_str = str(wins[s.label]) if s.label in wins else "—"
        lines.append(
            f"| {s.label} | {s.n_planned} | {s.n_passed} | {s.n_errored} | {s.mean_q*100:.1f}% | {s.cache_hit_rate*100:.1f}% | "
            f"{s.raw_per_task_m:.2f} | {s.tau_per_task_m:.2f} | {s.tau_p50_m:.2f} | {s.tau_p90_m:.2f} | "
            f"{tps} | {rps} | {s.total_summarizer_tokens/1000.0:.1f} | {s.mean_duration_sec:.0f}s | {win_str} | ¥{s.cost_cny_per_task:.2f} |"
        )
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Summarize Harbor jobs with MiniMax-style efficiency metrics.")
    parser.add_argument("job_dirs", nargs="+", type=Path, help="One or more Harbor job directories.")
    parser.add_argument("--pass-threshold", type=float, default=0.999, help="Reward threshold for binary pass W.")
    parser.add_argument("--json", action="store_true", help="Emit JSON instead of Markdown.")
    args = parser.parse_args(argv)
    summaries = [summarize_job(p, pass_threshold=args.pass_threshold) for p in args.job_dirs]
    if args.json:
        payload: dict[str, Any] = {"runs": [s.__dict__ | {"job_dir": str(s.job_dir), "trials": len(s.trials)} for s in summaries]}
        if len(summaries) == 2:
            payload["gate"] = paired_non_inferiority_gate(summaries[0], summaries[1])
        print(json.dumps(payload, indent=2, ensure_ascii=False))
    else:
        print(format_markdown_table(summaries))
        if len(summaries) == 2:
            gate = paired_non_inferiority_gate(summaries[0], summaries[1])
            print(f"\nPaired gate ({summaries[1].label} vs {summaries[0].label}): {json.dumps(gate, ensure_ascii=False)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
