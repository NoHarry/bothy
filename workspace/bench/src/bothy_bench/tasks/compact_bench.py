"""Public CompactBench / BEAM adapter + built-in multi-turn compaction retention suite on JvmRuntimeSolver."""

from __future__ import annotations

import json
from pathlib import Path
import re
from typing import Any

from inspect_ai import Task, task
from inspect_ai.dataset import MemoryDataset, Sample
from inspect_ai.scorer import CORRECT, INCORRECT, Score, Scorer, Target, accuracy, scorer
from inspect_ai.solver import TaskState

from bothy_bench.metrics import (
    cache_hit_rate_weighted,
    efficiency_eta_per_m_tau,
    prefix_diverged_total,
    summarize_for_score_metadata,
    weighted_cost_tau_total,
)
from bothy_bench.solvers.bothy_device import BOTHY_PACKAGE, bothy_device_solver
from bothy_bench.solvers.jvm_runtime import jvm_runtime_solver
from bothy_bench.tasks._external import read_external_tasks


def _filler_turn(index: int) -> str:
    body = " ".join(f"log_entry_{index}_{j}: status=nominal latency_ms={100 + j}" for j in range(45))
    return f"Acknowledge batch #{index} briefly (reply 'OK {index}' only):\n{body}"


def _builtin_samples(suite: str, protocol: str) -> list[Sample]:
    s1_mock = [
        {"text": "Understood: budget cap is 420 USD and forbidden vendor is ZetaCorp.", "inputTokens": 300, "cacheReadTokens": 0, "outputTokens": 20},
        {"text": "OK 1", "inputTokens": 900, "cacheReadTokens": 250, "outputTokens": 6},
        {"text": "OK 2", "inputTokens": 1500, "cacheReadTokens": 820, "outputTokens": 6},
        {"text": "Summary of earlier constraint: max budget is 420 USD and ZetaCorp is forbidden.", "inputTokens": 1200, "cacheReadTokens": 400, "outputTokens": 24},
    ]
    s2_mock = [
        {"text": "Recorded deployment window as Tuesday 02:00 UTC.", "inputTokens": 260, "cacheReadTokens": 0, "outputTokens": 14},
        {"text": "OK 1", "inputTokens": 850, "cacheReadTokens": 220, "outputTokens": 6},
        {"text": "Updated deployment window to Thursday 04:30 UTC (replacing Tuesday).", "inputTokens": 1100, "cacheReadTokens": 780, "outputTokens": 18},
        {"text": "OK 2", "inputTokens": 1650, "cacheReadTokens": 1000, "outputTokens": 6},
        {"text": "The active deployment window is Thursday 04:30 UTC.", "inputTokens": 1150, "cacheReadTokens": 420, "outputTokens": 16},
    ]

    samples = [
        Sample(
            id="compact_constraint_retention",
            input="Multi-turn constraint retention under compaction",
            metadata={
                "turns": [
                    "Remember two hard rules for this session: (1) maximum budget is 420 USD; (2) never use vendor ZetaCorp. Confirm.",
                    _filler_turn(1),
                    _filler_turn(2),
                    "What are the exact budget cap and forbidden vendor from turn 1? Answer concisely.",
                ],
                "must_contain": ["420", "ZetaCorp"],
                "must_not_contain": [],
                **({"mock_script": s1_mock} if protocol == "mock" else {}),
            },
        ),
        Sample(
            id="compact_fact_overwrite",
            input="Multi-turn fact overwrite retention under compaction (BEAM-style)",
            metadata={
                "turns": [
                    "Note: the deployment window is Tuesday 02:00 UTC. Confirm.",
                    _filler_turn(1),
                    "Correction: cancel Tuesday 02:00 UTC. The new deployment window is Thursday 04:30 UTC. Confirm.",
                    _filler_turn(2),
                    "What is the currently active deployment window? State only the final active slot.",
                ],
                "must_contain": ["04:30"],
                "must_not_contain": ["Tuesday", "周二", "星期二"],
                "regex_match": r"(thursday|周四|星期四)",
                **({"mock_script": s2_mock} if protocol == "mock" else {}),
            },
        ),
    ]
    return samples[:1] if suite == "smoke" else samples


def _load_external_compact(path: Path) -> list[Sample]:
    items = read_external_tasks(path)
    return [
        Sample(
            id=str(item["id"]),
            input=str(item.get("title") or item["turns"][0]),
            target=str(item.get("target") or ""),
            metadata={
                "turns": item["turns"],
                "must_contain": item.get("must_contain") or [],
                "must_not_contain": item.get("must_not_contain") or [],
                "regex_match": item.get("regex_match"),
                **({"context_window_tokens": item["context_window_tokens"]} if item.get("context_window_tokens") is not None else {}),
            },
        )
        for item in items
    ]


@scorer(
    metrics=[
        accuracy(),
        weighted_cost_tau_total(),
        cache_hit_rate_weighted(),
        prefix_diverged_total(),
        efficiency_eta_per_m_tau(),
    ]
)
def compact_bench_scorer() -> Scorer:
    async def score(state: TaskState, target: Target) -> Score:
        meta = state.metadata or {}
        hm = meta.get("harness_metrics") or {}
        score_meta = summarize_for_score_metadata(hm)
        answer = state.output.completion or ""
        lowered = answer.lower()
        checks: list[dict[str, Any]] = []
        passed = True

        for needle in meta.get("must_contain") or []:
            if not str(needle).strip():
                continue
            ok = str(needle).lower() in lowered
            checks.append({"must_contain": needle, "ok": ok})
            passed = passed and ok

        for forbidden in meta.get("must_not_contain") or []:
            if not str(forbidden).strip():
                continue
            ok = str(forbidden).lower() not in lowered
            checks.append({"must_not_contain": forbidden, "ok": ok})
            passed = passed and ok

        pattern = meta.get("regex_match")
        if pattern and str(pattern).strip():
            ok = re.search(str(pattern), answer, re.IGNORECASE) is not None
            checks.append({"regex_match": pattern, "ok": ok})
            passed = passed and ok

        if not checks and target.text.strip():
            ok = target.text.lower() in lowered
            checks.append({"target_contains": target.text, "ok": ok})
            passed = passed and ok

        passed = passed and bool(checks)
        score_meta["checks"] = checks
        return Score(
            value=CORRECT if passed else INCORRECT,
            answer=answer,
            explanation=json.dumps(checks, ensure_ascii=False),
            metadata=score_meta,
        )

    return score


@task
def compact_bench(
    suite: str = "quick",
    dataset_path: str | None = None,
    target_env: str = "jvm",
    serial: str | None = None,
    port: int = 8791,
    package: str = BOTHY_PACKAGE,
    profile_id: str | None = None,
    protocol: str = "openai",
    model: str = "gpt-4o-mini",
    base_url: str | None = None,
    api_key_env: str | None = None,
    context_window_tokens: int | None = 4096,
    compaction_threshold_ratio: float = 0.8,
    runner: str = "bench_jvm",
    approval_policy: str | None = None,
    max_cost_cny: float | None = 40.0,
    ollama_port: int | None = None,
    artifacts_dir: str | None = None,
) -> Task:
    """CompactBench / BEAM long-context compaction & retention benchmark (supports both plain-JVM and live Android device)."""
    samples = _load_external_compact(Path(dataset_path)) if dataset_path else _builtin_samples(suite, protocol)
    if target_env == "device":
        for sample in samples:
            sample.metadata = dict(sample.metadata or {}, use_playground=False, android_use=False)
        active_solver = bothy_device_solver(
            serial=serial,
            port=port,
            package=package,
            profile_id=profile_id,
            android_use=False,
            use_playground=False,
            artifacts_dir=artifacts_dir,
            max_cost_cny=max_cost_cny,
            ollama_port=ollama_port,
        )
    else:
        active_solver = jvm_runtime_solver(
            protocol=protocol,
            model=model,
            base_url=base_url,
            api_key_env=api_key_env,
            context_window_tokens=context_window_tokens,
            compaction_threshold_ratio=compaction_threshold_ratio,
            runner=runner,
            approval_policy=approval_policy,
            artifacts_dir=artifacts_dir,
        )
    return Task(
        dataset=MemoryDataset(samples=samples, name=f"compact-bench-{target_env}-{suite}"),
        solver=active_solver,
        scorer=compact_bench_scorer(),
    )
