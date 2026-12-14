"""Public MobileWorld / AndroidWorld adapter + Bothy-GUI screen-use benchmark via BothyDeviceSolver."""

from __future__ import annotations

import json
from pathlib import Path
import subprocess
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


def _builtin_gui_samples(suite: str) -> list[Sample]:
    samples = [
        Sample(
            id="bothy_gui_playground_reset_and_cabin",
            input="请直接通过屏幕操作工具（android_observe / android_action，不要调用 cabin 或 home 的 MCP 工具）进入 Bothy Playground 虚拟座舱界面，点击打开车内空调。",
            metadata={
                "use_playground": True,
                "android_use": True,
                "wake_screen": True,
                "world_assertions": [
                    {"path": "cabin.climate.on", "op": "eq", "value": True},
                ],
            },
        ),
    ]
    return samples[:1] if suite == "smoke" else samples


def _load_external_mobile(path: Path) -> list[Sample]:
    raw_lines = [line for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    items = [json.loads(line) for line in raw_lines] if path.suffix == ".jsonl" else json.loads(path.read_text(encoding="utf-8"))
    if isinstance(items, dict) and "tasks" in items:
        items = items["tasks"]
    return [
        Sample(
            id=str(item["id"]),
            input=str(item["prompt"]),
            target=str(item.get("target") or ""),
            metadata={
                "use_playground": bool(item.get("use_playground", False)),
                "android_use": True,
                "verify_cmd": item.get("verify_cmd"),
                "world_assertions": item.get("world_assertions") or [],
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
def mobile_world_scorer() -> Scorer:
    async def score(state: TaskState, target: Target) -> Score:
        meta = state.metadata or {}
        hm = meta.get("harness_metrics") or {}
        score_meta = summarize_for_score_metadata(hm)
        score_meta["device_pss_kb"] = meta.get("device_pss_kb")
        by_name = (hm.get("tools") or {}).get("by_name") or {}
        score_meta["android_observe_calls"] = sum(v for k, v in by_name.items() if "android_observe" in k)
        score_meta["android_action_calls"] = sum(v for k, v in by_name.items() if "android_action" in k)

        checks: list[dict[str, Any]] = []
        passed = True

        assertions = meta.get("world_assertions") or []
        if assertions:
            ok, details = evaluate_state_assertions(meta.get("playground_state") or {}, assertions)
            checks.extend(details)
            passed = passed and ok

        verify_cmd = meta.get("verify_cmd")
        if verify_cmd:
            proc = subprocess.run(verify_cmd, shell=True, capture_output=True, text=True, check=False)
            ok = proc.returncode == 0
            checks.append({"verify_cmd": verify_cmd, "rc": proc.returncode, "stdout": proc.stdout[-400:], "ok": ok})
            passed = passed and ok

        if not assertions and not verify_cmd and target.text:
            ok = target.text.lower() in (state.output.completion or "").lower()
            checks.append({"target_contains": target.text, "ok": ok})
            passed = passed and ok

        score_meta["checks"] = checks
        record_score(meta, score_meta, passed)
        return Score(
            value=CORRECT if passed else INCORRECT,
            answer=state.output.completion,
            explanation=json.dumps(checks, ensure_ascii=False),
            metadata=score_meta,
        )

    return score


@task
def mobile_world(
    suite: str = "smoke",
    dataset_path: str | None = None,
    serial: str | None = None,
    port: int = 8791,
    playground_port: int = 8790,
    package: str = BOTHY_PACKAGE,
    profile_id: str | None = None,
    model_name: str | None = None,
    max_cost_cny: float | None = 40.0,
    ollama_port: int | None = None,
    artifacts_dir: str | None = None,
    turn_timeout_seconds: float = 300.0,
) -> Task:
    """MobileWorld / AndroidWorld & Bothy-GUI screen-operation benchmark with agent-android-use telemetry."""
    samples = _load_external_mobile(Path(dataset_path)) if dataset_path else _builtin_gui_samples(suite)
    return Task(
        dataset=MemoryDataset(samples=samples, name=f"mobile-world-{suite}"),
        solver=bothy_device_solver(
            serial=serial,
            port=port,
            playground_port=playground_port,
            package=package,
            profile_id=profile_id,
            model_name=model_name,
            android_use=True,
            use_playground=not bool(dataset_path),
            artifacts_dir=artifacts_dir,
            turn_timeout_seconds=turn_timeout_seconds,
            max_cost_cny=max_cost_cny,
            ollama_port=ollama_port,
        ),
        scorer=mobile_world_scorer(),
    )
