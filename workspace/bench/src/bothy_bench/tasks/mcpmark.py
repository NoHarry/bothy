"""Public MCPMark adapter + built-in CRUD & holding-cost stress suite on JvmRuntimeSolver."""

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
    summarize_for_score_metadata,
    weighted_cost_tau_total,
)
from bothy_bench.solvers.bothy_device import BOTHY_PACKAGE, bothy_device_solver
from bothy_bench.solvers.jvm_runtime import jvm_runtime_solver


def _builtin_samples(suite: str, noise_tools: int, protocol: str) -> list[Sample]:
    crud_mock_1 = [
        {"toolCalls": [{"id": "c0", "name": "search_tools", "arguments": {"query": "upsert_record"}}], "inputTokens": 400, "cacheReadTokens": 0, "outputTokens": 24},
        {"toolCalls": [{"id": "c1", "name": "mcp__crud__upsert_record", "arguments": {"key": "beta", "status": "done", "value": "v2"}}], "inputTokens": 520, "cacheReadTokens": 0, "outputTokens": 28},
        {"text": "Created beta with status done.", "inputTokens": 600, "cacheReadTokens": 450, "outputTokens": 18},
    ]
    crud_mock_2 = [
        {"toolCalls": [{"id": "c0", "name": "search_tools", "arguments": {"query": "delete_record"}}], "inputTokens": 1800, "cacheReadTokens": 0, "outputTokens": 24},
        {"toolCalls": [{"id": "c1", "name": "mcp__crud__delete_record", "arguments": {"key": "alpha"}}], "inputTokens": 1950, "cacheReadTokens": 1500, "outputTokens": 20},
        {"text": "Deleted record alpha.", "inputTokens": 2050, "cacheReadTokens": 1800, "outputTokens": 16},
    ]
    crud_mock_3 = [
        {"toolCalls": [{"id": "c0", "name": "search_tools", "arguments": {"query": "list_records upsert_record"}}], "inputTokens": 500, "cacheReadTokens": 0, "outputTokens": 24},
        {"toolCalls": [{"id": "c1", "name": "mcp__crud__list_records", "arguments": {}}], "inputTokens": 640, "cacheReadTokens": 480, "outputTokens": 16},
        {"toolCalls": [{"id": "c2", "name": "mcp__crud__upsert_record", "arguments": {"key": "alpha", "status": "closed", "value": "migrated"}}], "inputTokens": 780, "cacheReadTokens": 620, "outputTokens": 28},
        {"text": "Updated alpha to closed.", "inputTokens": 860, "cacheReadTokens": 740, "outputTokens": 16},
    ]

    samples = [
        Sample(
            id="mcpmark_crud_upsert",
            input="Use the CRUD MCP server to create record 'beta' with status 'done' and value 'v2'.",
            metadata={
                "use_local_crud_mcp": True,
                "noise_tool_count": 0,
                "state_assertions": [
                    {"path": "records.beta.status", "op": "eq", "value": "done"},
                    {"path": "records.beta.value", "op": "eq", "value": "v2"},
                ],
                **({"mock_script": crud_mock_1} if protocol == "mock" else {}),
            },
        ),
        Sample(
            id="mcpmark_holding_cost_delete",
            input="Find the delete tool on the CRUD MCP server and delete record 'alpha'.",
            metadata={
                "use_local_crud_mcp": True,
                "noise_tool_count": noise_tools,
                "state_assertions": [{"path": "records.alpha", "op": "eq", "value": None}],
                **({"mock_script": crud_mock_2} if protocol == "mock" else {}),
            },
        ),
        Sample(
            id="mcpmark_read_then_update",
            input="Inspect existing records first, then update 'alpha' to status 'closed' with value 'migrated'.",
            metadata={
                "use_local_crud_mcp": True,
                "noise_tool_count": noise_tools,
                "state_assertions": [
                    {"path": "records.alpha.status", "op": "eq", "value": "closed"},
                    {"path": "records.alpha.value", "op": "eq", "value": "migrated"},
                ],
                "required_tools": ["list_records", "upsert_record"],
                **({"mock_script": crud_mock_3} if protocol == "mock" else {}),
            },
        ),
    ]
    return samples[:1] if suite == "smoke" else samples


def _load_external_mcpmark(path: Path) -> list[Sample]:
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
                "mcp_servers": item.get("mcp_servers") or [],
                "verify_cmd": item.get("verify_cmd"),
                "state_assertions": item.get("state_assertions") or [],
                "turns": item.get("turns"),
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
def mcpmark_scorer() -> Scorer:
    async def score(state: TaskState, target: Target) -> Score:
        meta = state.metadata or {}
        hm = meta.get("harness_metrics") or {}
        score_meta = summarize_for_score_metadata(hm)
        checks: list[dict[str, Any]] = []
        passed = True

        assertions = meta.get("state_assertions") or []
        if assertions:
            mcp_state = meta.get("local_mcp_state") or {}
            ok, details = evaluate_state_assertions(mcp_state, assertions)
            checks.extend(details)
            passed = passed and ok

        required_tools = meta.get("required_tools") or []
        if required_tools:
            called = {c["tool"] for c in (meta.get("local_mcp_calls") or [])}
            for req_tool in required_tools:
                ok = req_tool in called
                checks.append({"required_tool": req_tool, "called": ok, "ok": ok})
                passed = passed and ok

        verify_cmd = meta.get("verify_cmd")
        if verify_cmd:
            proc = subprocess.run(verify_cmd, shell=True, capture_output=True, text=True, check=False)
            ok = proc.returncode == 0
            checks.append({"verify_cmd": verify_cmd, "rc": proc.returncode, "stdout": proc.stdout[-400:], "ok": ok})
            passed = passed and ok

        if not assertions and not required_tools and not verify_cmd and target.text:
            ok = target.text.lower() in (state.output.completion or "").lower()
            checks.append({"target_contains": target.text, "ok": ok})
            passed = passed and ok

        score_meta["checks"] = checks
        return Score(
            value=CORRECT if passed else INCORRECT,
            answer=state.output.completion,
            explanation=json.dumps(checks, ensure_ascii=False),
            metadata=score_meta,
        )

    return score


@task
def mcpmark(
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
    api_key_env: str = "AGENT_API_KEY",
    backend_tools: str = "direct",
    noise_tools: int = 80,
    max_cost_cny: float | None = 40.0,
    ollama_port: int | None = None,
    artifacts_dir: str | None = None,
) -> Task:
    """MCPMark CRUD + holding-cost stress benchmark (supports both plain-JVM and live Android device via adb reverse)."""
    samples = _load_external_mcpmark(Path(dataset_path)) if dataset_path else _builtin_samples(suite, noise_tools, protocol)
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
            backend_tools=backend_tools,
            artifacts_dir=artifacts_dir,
        )
    return Task(
        dataset=MemoryDataset(samples=samples, name=f"mcpmark-{target_env}-{suite}"),
        solver=active_solver,
        scorer=mcpmark_scorer(),
    )
