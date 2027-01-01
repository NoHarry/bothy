"""Trajectory rendering, atomic prediction persistence, and MiniMax-style efficiency reporting."""

from __future__ import annotations

import json
import os
from dataclasses import dataclass
from pathlib import Path
from typing import Any

# MiniMax-Code weighted token coefficients & DeepSeek CNY pricing (per 1M tokens).
_ALPHA_UNCACHED = 1.0
_ALPHA_CACHED = 0.2
_ALPHA_OUTPUT = 4.0
_DEEPSEEK_CNY_PER_M = {"uncached": 2.0, "cached": 0.2, "output": 3.0}


def extract_token_totals(result: dict[str, Any]) -> tuple[int, int, int]:
    """Return (input_tokens_incl_cache, output_tokens, cache_read_tokens)."""
    turns = result.get("turns") or []
    inp = sum(int((t.get("usage") or {}).get("inputTokens") or 0) for t in turns if isinstance(t, dict))
    out = sum(
        int((t.get("usage") or {}).get("outputTokens") or 0)
        + int((t.get("usage") or {}).get("reasoningTokens") or 0)
        for t in turns
        if isinstance(t, dict)
    )
    cache = sum(int((t.get("usage") or {}).get("cacheReadTokens") or 0) for t in turns if isinstance(t, dict))
    if inp == 0 and out == 0:
        tokens = ((result.get("metrics") or {}).get("tokens")) or {}
        if isinstance(tokens, dict):
            inp = int(tokens.get("input") or 0)
            cache = int(tokens.get("cache_read") or tokens.get("cacheRead") or 0)
            out = int(tokens.get("output") or 0) + int(tokens.get("reasoning") or 0)
    return max(inp, cache), out, cache


@dataclass(frozen=True)
class InstanceRolloutSummary:
    """Aggregated telemetry for one SWE-bench-Live rollout."""

    instance_id: str
    repo: str
    ok: bool
    status: str
    duration_sec: float
    tool_calls: int
    patch_bytes: int
    input_tokens: int
    cached_tokens: int
    output_tokens: int
    error_code: str | None = None
    resolved: bool | None = None
    evaluation_status: str = "OK"
    attempt_count: int = 1
    attempts: tuple[dict[str, Any], ...] = ()


def render_trajectory_text(
    *,
    instance_id: str,
    model_name: str,
    reasoning_effort: str | None,
    prompt: str,
    result: dict[str, Any],
    patch: str,
) -> str:
    """Render a complete human-readable raw trajectory for SWE-bench-Live compliance screening."""
    inp, out, cache = extract_token_totals(result)
    lines = [
        f"=== BOTHY SWE-BENCH-LIVE TRAJECTORY ===",
        f"instance_id: {instance_id}",
        f"agent: Bothy ({result.get('runtimeVersion', 'unknown')})",
        f"model: {model_name}",
        f"reasoning_effort: {reasoning_effort or 'default'}",
        f"status: {result.get('status')} (ok={result.get('ok')})",
        f"duration_ms: {result.get('durationMs', 0)}",
        f"tokens: input={inp} cached={cache} output={out}",
        "",
        "--- INITIAL USER PROMPT ---",
        prompt,
        "",
    ]
    for turn_idx, turn in enumerate(result.get("turns") or [], start=1):
        if not isinstance(turn, dict):
            continue
        lines.extend(_render_turn_lines(turn_idx, turn))
    lines.extend(["--- EXTRACTED GIT DIFF ---", patch.strip() or "<empty patch>", ""])
    return "\n".join(lines)


def _render_turn_lines(turn_idx: int, turn: dict[str, Any]) -> list[str]:
    out = [f"--- TURN {turn_idx} (status={turn.get('status')}, tools={turn.get('toolCallCount', 0)}) ---"]
    for step_idx, ev in enumerate(turn.get("trace") or [], start=1):
        if not isinstance(ev, dict):
            continue
        kind = ev.get("kind", "")
        if kind == "tool_completed":
            out.append(f"[Step {step_idx}] TOOL {ev.get('tool', 'unknown')} ({ev.get('status', 'ok')})")
            args_json = str(ev.get("argumentsJson") or "").strip()
            if args_json:
                out.append(f"ARGS: {args_json}")
            output = str(ev.get("output") or "").strip()
            if output:
                out.append(output)
        elif kind == "turn_failed":
            out.append(f"[Step {step_idx}] FAILED {ev.get('code', '')}: {ev.get('message', '')}")
    final_resp = str(turn.get("finalResponse") or "").strip()
    if final_resp:
        out.extend(["--- ASSISTANT FINAL RESPONSE ---", final_resp])
    out.append("")
    return out


def build_trajectory_json(
    *,
    instance_id: str,
    model_name: str,
    reasoning_effort: str | None,
    prompt: str,
    result: dict[str, Any],
    patch: str,
) -> dict[str, Any]:
    """Build a structured chat/mini-SWE-agent-compatible trajectory JSON with full tool args, outputs, and stats."""
    inp, out, cache = extract_token_totals(result)
    uncached = max(inp - cache, 0)
    cost_usd = round(
        (uncached * 0.28 + cache * 0.028 + out * 0.42) / 1_000_000.0,
        6,
    )
    messages: list[dict[str, Any]] = [{"role": "user", "content": prompt}]
    tool_calls = 0
    for turn in result.get("turns") or []:
        if not isinstance(turn, dict):
            continue
        for ev in turn.get("trace") or []:
            if not isinstance(ev, dict):
                continue
            kind = ev.get("kind", "")
            if kind == "tool_completed":
                tool_calls += 1
                tool_name = str(ev.get("tool") or "unknown")
                args_json = str(ev.get("argumentsJson") or "").strip()
                output = str(ev.get("output") or "").strip()
                messages.append(
                    {
                        "role": "assistant",
                        "content": f"Tool call: `{tool_name}`\n```json\n{args_json}\n```",
                    }
                )
                messages.append(
                    {
                        "role": "user",
                        "content": f"<tool_output name=\"{tool_name}\" status=\"{ev.get('status', 'ok')}\">\n{output}\n</tool_output>",
                    }
                )
            elif kind == "turn_failed":
                messages.append(
                    {
                        "role": "assistant",
                        "content": f"[FAILED] {ev.get('code', '')}: {ev.get('message', '')}",
                    }
                )
        final_resp = str(turn.get("finalResponse") or "").strip()
        if final_resp:
            messages.append({"role": "assistant", "content": final_resp})
    metrics = result.get("metrics") if isinstance(result.get("metrics"), dict) else {}
    model_calls = int(metrics.get("modelCalls") or 0)
    if model_calls <= 0 and isinstance(metrics.get("turns"), list):
        model_calls = sum(int(t.get("modelRounds") or 0) for t in metrics["turns"] if isinstance(t, dict))
    api_calls = model_calls if model_calls > 0 else max(1, tool_calls + 1)
    return {
        "instance_id": instance_id,
        "info": {
            "agent": f"Bothy ({result.get('runtimeVersion', 'unknown')})",
            "model": model_name,
            "reasoning_effort": reasoning_effort or "default",
            "status": result.get("status"),
            "ok": bool(result.get("ok")),
            "duration_ms": result.get("durationMs", 0),
            "submission": patch,
            "model_stats": {
                "api_calls": api_calls,
                "tool_calls": tool_calls,
                "input_tokens": inp,
                "cached_tokens": cache,
                "output_tokens": out,
                "instance_cost": cost_usd,
            },
        },
        "messages": messages,
    }


def atomic_write_json(path: Path, payload: Any) -> None:
    """Write JSON atomically via temp file + os.replace to survive interruption safely."""
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def build_preds_json(records: dict[str, dict[str, Any]], canonical_model: str) -> dict[str, dict[str, str]]:
    """Build SWE-bench-Live `preds.json`, preserving each retained record's original model_name_or_path."""
    return {
        iid: {
            "model_name_or_path": str(rec.get("model_name_or_path") or canonical_model),
            "model_patch": str(rec.get("model_patch") or ""),
        }
        for iid, rec in sorted(records.items())
    }


def summarize_rollouts(summaries: list[InstanceRolloutSummary]) -> dict[str, Any]:
    """Compute MiniMax-Code-style efficiency metrics over a set of SWE-bench-Live rollouts."""
    n = len(summaries)
    if n == 0:
        return {"tasks": 0}
    total_in = sum(s.input_tokens for s in summaries)
    total_cache = sum(s.cached_tokens for s in summaries)
    total_out = sum(s.output_tokens for s in summaries)
    uncached = max(total_in - total_cache, 0)
    raw_total = total_in + total_out
    weighted_tau = _ALPHA_UNCACHED * uncached + _ALPHA_CACHED * total_cache + _ALPHA_OUTPUT * total_out
    cost_cny = (
        uncached * _DEEPSEEK_CNY_PER_M["uncached"]
        + total_cache * _DEEPSEEK_CNY_PER_M["cached"]
        + total_out * _DEEPSEEK_CNY_PER_M["output"]
    ) / 1_000_000.0
    resolved_count = sum(1 for s in summaries if s.resolved is True)
    evaluated_count = sum(1 for s in summaries if s.resolved is not None)
    eval_timeouts = sum(1 for s in summaries if s.evaluation_status == "EVAL_TIMEOUT")
    non_empty = sum(1 for s in summaries if s.patch_bytes > 0)
    return {
        "tasks": n,
        "evaluated": evaluated_count,
        "resolved": resolved_count,
        "eval_timeouts": eval_timeouts,
        "resolve_rate": (resolved_count / evaluated_count) if evaluated_count else None,
        "non_empty_patches": non_empty,
        "cache_hit_rate": (total_cache / total_in) if total_in else 0.0,
        "raw_tokens_per_task_m": (raw_total / n) / 1e6,
        "weighted_tau_per_task_m": (weighted_tau / n) / 1e6,
        "tps_m_per_resolved": ((raw_total / resolved_count) / 1e6) if resolved_count else None,
        "total_cost_cny": round(cost_cny, 2),
        "cost_per_task_cny": round(cost_cny / n, 3),
        "avg_duration_sec": round(sum(s.duration_sec for s in summaries) / n, 1),
    }
