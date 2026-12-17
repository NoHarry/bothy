"""All-in-One on-device full baseline suite combining Bothy-World, 80-tool Holding Cost MCP, CompactBench, and Bothy-GUI."""

from __future__ import annotations

import json
import re
from typing import Any

from inspect_ai import Task, task
from inspect_ai.dataset import MemoryDataset, Sample
from inspect_ai.scorer import CORRECT, INCORRECT, Score, Scorer, Target, accuracy, scorer
from inspect_ai.solver import TaskState

from bothy_bench.environments.playground import evaluate_state_assertions
from bothy_bench.metrics import (
    cache_hit_rate_weighted,
    efficiency_eta_per_m_tau,
    prefix_diverged_total,
    record_score,
    summarize_for_score_metadata,
    weighted_cost_tau_total,
)
from bothy_bench.solvers.bothy_device import BOTHY_PACKAGE, bothy_device_solver
from bothy_bench.tasks.bothy_world import _bothy_world_samples
from bothy_bench.tasks.compact_bench import _builtin_samples as _compact_samples
from bothy_bench.tasks.mcpmark import _builtin_samples as _mcpmark_samples
from bothy_bench.tasks.mobile_world import _builtin_gui_samples


def _build_full_samples(suite: str, *, noise_tools: int, include_gui: bool) -> list[Sample]:
    world = _bothy_world_samples("quick" if suite == "full" else "core")
    for s in world:
        s.metadata = dict(s.metadata or {}, category="bothy_world", use_playground=True)

    mcp = _mcpmark_samples("quick" if suite == "full" else "smoke", noise_tools=noise_tools, protocol="openai")
    for s in mcp:
        s.metadata = dict(s.metadata or {}, category="mcpmark_holding_cost", use_playground=False, android_use=False)

    compact = _compact_samples("quick" if suite == "full" else "smoke", protocol="openai")
    for s in compact:
        s.metadata = dict(s.metadata or {}, category="compact_bench", use_playground=False, android_use=False)

    combined = [*world, *mcp, *compact]
    if include_gui:
        gui = _builtin_gui_samples("smoke")
        for s in gui:
            s.metadata = dict(s.metadata or {}, category="bothy_gui", use_playground=True, android_use=True, wake_screen=True)
        combined.extend(gui)
    return combined


@scorer(
    metrics=[
        accuracy(),
        weighted_cost_tau_total(),
        cache_hit_rate_weighted(),
        prefix_diverged_total(),
        efficiency_eta_per_m_tau(),
    ]
)
def bothy_full_scorer() -> Scorer:
    async def score(state: TaskState, _target: Target) -> Score:
        meta = state.metadata or {}
        hm = meta.get("harness_metrics") or {}
        score_meta = summarize_for_score_metadata(hm)
        score_meta["category"] = meta.get("category")
        score_meta["device_pss_kb"] = meta.get("device_pss_kb")
        score_meta["session_id"] = meta.get("session_id") or meta.get("thread_id")
        score_meta["estimated_cost_cny"] = meta.get("estimated_cost_cny")
        score_meta["cumulative_cost_cny"] = meta.get("cumulative_cost_cny")

        checks: list[dict[str, Any]] = []
        passed = True

        world_assertions = meta.get("world_assertions") or []
        if world_assertions:
            ok, details = evaluate_state_assertions(meta.get("playground_state") or {}, world_assertions)
            checks.extend(details)
            passed = passed and ok

        mcp_assertions = meta.get("state_assertions") or []
        if mcp_assertions:
            ok, details = evaluate_state_assertions(meta.get("local_mcp_state") or {}, mcp_assertions)
            checks.extend(details)
            passed = passed and ok

        required_tools = meta.get("required_tools") or []
        if required_tools:
            called = {c["tool"] for c in (meta.get("local_mcp_calls") or [])}
            for req_tool in required_tools:
                ok = req_tool in called
                checks.append({"required_tool": req_tool, "called": ok, "ok": ok})
                passed = passed and ok

        answer = state.output.completion or ""
        lowered = answer.lower()
        for needle in meta.get("must_contain") or []:
            ok = str(needle).lower() in lowered
            checks.append({"must_contain": needle, "ok": ok})
            passed = passed and ok
        for forbidden in meta.get("must_not_contain") or []:
            ok = str(forbidden).lower() not in lowered
            checks.append({"must_not_contain": forbidden, "ok": ok})
            passed = passed and ok
        pattern = meta.get("regex_match")
        if pattern:
            ok = re.search(str(pattern), answer, re.IGNORECASE) is not None
            checks.append({"regex_match": pattern, "ok": ok})
            passed = passed and ok

        score_meta["checks"] = checks
        record_score(meta, score_meta, passed)
        return Score(
            value=CORRECT if passed else INCORRECT,
            answer=answer,
            explanation=json.dumps(checks, ensure_ascii=False),
            metadata=score_meta,
        )

    return score


@task
def bothy_full(
    suite: str = "full",
    serial: str | None = None,
    port: int = 8791,
    playground_port: int = 8790,
    package: str = BOTHY_PACKAGE,
    profile_id: str | None = None,
    model_name: str | None = None,
    noise_tools: int = 80,
    include_gui: bool = True,
    max_cost_cny: float | None = 40.0,
    price_profile: str = "deepseek-flash",
    ollama_port: int | None = None,
    artifacts_dir: str | None = None,
    turn_timeout_seconds: float = 240.0,
) -> Task:
    """All-in-One on-device harness baseline across Bothy-World, 80-tool MCP Holding Cost, CompactBench, and Bothy-GUI."""
    samples = _build_full_samples(suite, noise_tools=noise_tools, include_gui=include_gui)
    return Task(
        dataset=MemoryDataset(samples=samples, name=f"bothy-full-{suite}"),
        solver=bothy_device_solver(
            serial=serial,
            port=port,
            playground_port=playground_port,
            package=package,
            profile_id=profile_id,
            model_name=model_name,
            android_use=False,
            use_playground=True,
            artifacts_dir=artifacts_dir,
            turn_timeout_seconds=turn_timeout_seconds,
            max_cost_cny=max_cost_cny,
            price_profile=price_profile,
            ollama_port=ollama_port,
        ),
        scorer=bothy_full_scorer(),
    )
