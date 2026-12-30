"""Convert Bothy DesktopSpecRunner result.json into Harbor AgentContext and ATIF 2.0."""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

from harbor.models.agent.context import AgentContext
from harbor.models.trajectories import (
    Agent,
    FinalMetrics,
    Metrics,
    Observation,
    ObservationResult,
    Step,
    ToolCall,
    Trajectory,
)
from harbor.utils.trajectory_utils import format_trajectory_json


def load_bothy_result(logs_dir: Path, filename: str = "bothy-result.json") -> dict[str, Any] | None:
    """Read and parse Bothy's JSON result artifact if present."""
    path = logs_dir / filename
    if not path.is_file():
        return None
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return None
    return data if isinstance(data, dict) else None


def extract_summarizer_tokens(result: dict[str, Any]) -> tuple[int, int]:
    """Return compaction LLM summarizer (input_tokens, output_tokens) recorded in metrics."""
    compaction = ((result.get("metrics") or {}).get("compaction")) or {}
    if not isinstance(compaction, dict):
        return 0, 0
    s_in = int(compaction.get("summarizerInputTokens") or compaction.get("summarizer_input_tokens") or 0)
    s_out = int(compaction.get("summarizerOutputTokens") or compaction.get("summarizer_output_tokens") or 0)
    return max(0, s_in), max(0, s_out)


def extract_token_totals(result: dict[str, Any]) -> tuple[int, int, int]:
    """Return (input_tokens_incl_cache_and_summarizer, output_tokens_incl_summarizer, cache_read_tokens)."""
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
    s_in, s_out = extract_summarizer_tokens(result)
    return max(inp, cache) + s_in, out + s_out, cache


def _parse_tool_arguments(raw: Any) -> dict[str, Any]:
    if isinstance(raw, dict):
        return raw
    if not isinstance(raw, str) or not raw.strip():
        return {}
    try:
        parsed = json.loads(raw)
        return parsed if isinstance(parsed, dict) else {"value": parsed}
    except json.JSONDecodeError:
        return {"raw": raw}


def build_atif_trajectory(
    result: dict[str, Any],
    *,
    instruction: str | None,
    agent_name: str,
    agent_version: str,
    model_name: str | None,
    reasoning_effort: str | None,
) -> Trajectory:
    """Build a schema-valid Harbor ATIF 2.0 Trajectory from Bothy's result JSON."""
    inp, out, cache = extract_token_totals(result)
    s_in, s_out = extract_summarizer_tokens(result)
    steps: list[Step] = []
    step_id = 1
    if instruction:
        steps.append(Step(step_id=step_id, source="user", message=instruction))
        step_id += 1
    for turn in result.get("turns") or []:
        if not isinstance(turn, dict):
            continue
        step_id = _append_turn_steps(steps, turn, step_id, model_name, reasoning_effort)
    return Trajectory(
        session_id=str(result.get("sessionId") or "bothy-session"),
        agent=Agent(name=agent_name, version=agent_version, model_name=model_name),
        steps=steps,
        final_metrics=FinalMetrics(
            total_prompt_tokens=inp,
            total_completion_tokens=out,
            total_cached_tokens=cache,
            total_steps=len(steps),
            extra={
                "duration_ms": result.get("durationMs"),
                "status": result.get("status"),
                "summarizer_input_tokens": s_in,
                "summarizer_output_tokens": s_out,
                "includes_summarizer_usage": True,
            },
        ),
    )


def _append_turn_steps(
    steps: list[Step],
    turn: dict[str, Any],
    step_id: int,
    model_name: str | None,
    reasoning_effort: str | None,
) -> int:
    for idx, event in enumerate(turn.get("trace") or [], start=1):
        if not isinstance(event, dict) or event.get("kind") != "tool_completed":
            continue
        call_id = f"{turn.get('turnId', 't')}-call-{idx}"
        tool_name = str(event.get("tool") or "unknown_tool")
        output = str(event.get("output") or "")
        arguments = _parse_tool_arguments(event.get("argumentsJson") if "argumentsJson" in event else event.get("arguments"))
        steps.append(
            Step(
                step_id=step_id,
                source="agent",
                model_name=model_name,
                reasoning_effort=reasoning_effort,
                message=f"Executed tool `{tool_name}` ({event.get('status', 'ok')}).",
                tool_calls=[ToolCall(tool_call_id=call_id, function_name=tool_name, arguments=arguments)],
                observation=Observation(results=[ObservationResult(source_call_id=call_id, content=output)]),
            )
        )
        step_id += 1
    usage = turn.get("usage") or {}
    final_msg = str(turn.get("finalResponse") or "")
    steps.append(
        Step(
            step_id=step_id,
            source="agent",
            model_name=model_name,
            reasoning_effort=reasoning_effort,
            message=final_msg,
            metrics=Metrics(
                prompt_tokens=int(usage.get("inputTokens") or 0),
                completion_tokens=int(usage.get("outputTokens") or 0) + int(usage.get("reasoningTokens") or 0),
                cached_tokens=int(usage.get("cacheReadTokens") or 0),
            ),
            extra={"turn_id": turn.get("turnId"), "status": turn.get("status"), "ok": turn.get("ok")},
        )
    )
    return step_id + 1


def write_post_run_artifacts(
    logs_dir: Path,
    context: AgentContext,
    *,
    instruction: str | None,
    agent_name: str,
    agent_version: str,
    model_name: str | None,
    reasoning_effort: str | None,
    result_filename: str = "bothy-result.json",
) -> bool:
    """Populate Harbor AgentContext, export metrics-export.v1.json, and write ATIF trajectory.json."""
    result = load_bothy_result(logs_dir, result_filename)
    if result is None:
        return False
    inp, out, cache = extract_token_totals(result)
    s_in, s_out = extract_summarizer_tokens(result)
    context.n_input_tokens = inp
    context.n_output_tokens = out
    context.n_cache_tokens = cache
    context.metadata = {
        "bothy_ok": bool(result.get("ok")),
        "bothy_status": result.get("status"),
        "bothy_session_id": result.get("sessionId"),
        "bothy_duration_ms": result.get("durationMs"),
        "bothy_runtime_version": result.get("runtimeVersion"),
        "bothy_summarizer_input_tokens": s_in,
        "bothy_summarizer_output_tokens": s_out,
        "bothy_includes_summarizer_usage": True,
    }
    metrics_payload = result.get("metrics")
    if isinstance(metrics_payload, dict):
        (logs_dir / "metrics-export.v1.json").write_text(
            json.dumps(metrics_payload, indent=2, ensure_ascii=False) + "\n",
            encoding="utf-8",
        )
    traj = build_atif_trajectory(
        result,
        instruction=instruction,
        agent_name=agent_name,
        agent_version=agent_version,
        model_name=model_name,
        reasoning_effort=reasoning_effort,
    )
    (logs_dir / "trajectory.json").write_text(format_trajectory_json(traj.to_json_dict()), encoding="utf-8")
    return True
