"""Official MCPMark Filesystem benchmark (40 public tasks: 10 easy + 30 standard) on live Bothy."""

from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from typing import Any

from inspect_ai import Task, task
from inspect_ai.dataset import MemoryDataset, Sample
from inspect_ai.scorer import CORRECT, INCORRECT, Score, Scorer, Target, accuracy, scorer
from inspect_ai.solver import Generate, Solver, TaskState, solver

from bothy_bench.experiment import experiment_metadata
from bothy_bench.metrics import (
    record_score,
    cache_hit_rate_weighted,
    efficiency_eta_per_m_tau,
    prefix_diverged_total,
    summarize_for_score_metadata,
    weighted_cost_tau_total,
)
from bothy_bench.paths import bench_root
from bothy_bench.solvers.bothy_device import BOTHY_PACKAGE, bothy_device_solver


def _mcpmark_root() -> Path:
    return bench_root() / "external" / "mcpmark"


def discover_mcpmark_filesystem_samples(suite: str = "all") -> list[Sample]:
    """Load official MCPMark filesystem tasks from external/mcpmark/tasks/filesystem."""
    root = _mcpmark_root()
    tasks_base = root / "tasks" / "filesystem"
    if not tasks_base.is_dir():
        raise FileNotFoundError(f"MCPMark repo not found at {tasks_base}")

    tiers = ["easy", "standard"] if suite in ("all", "full") else (["easy"] if suite in ("easy", "smoke") else ["standard"])
    samples: list[Sample] = []
    for tier in tiers:
        tier_dir = tasks_base / tier
        if not tier_dir.is_dir():
            continue
        for verify_path in sorted(tier_dir.rglob("verify.py")):
            task_dir = verify_path.parent
            desc_path = task_dir / "description.md"
            meta_path = task_dir / "meta.json"
            if not desc_path.is_file():
                continue
            rel = task_dir.relative_to(tier_dir)
            category_id = rel.parts[0]
            task_id = rel.parts[-1]
            meta_json: dict[str, Any] = {}
            if meta_path.is_file():
                try:
                    meta_json = json.loads(meta_path.read_text(encoding="utf-8"))
                    category_id = str(meta_json.get("category_id") or category_id)
                except Exception:
                    pass
            description = desc_path.read_text(encoding="utf-8").strip()
            sample_id = f"mcpmark_fs_{tier}_{category_id}_{task_id}"
            samples.append(
                Sample(
                    id=sample_id,
                    input=description,
                    metadata={
                        "tier": tier,
                        "category_id": category_id,
                        "task_id": task_id,
                        "verify_script": str(verify_path),
                        "description_md": description,
                        "difficulty": meta_json.get("difficulty") or tier,
                        "use_playground": False,
                        "android_use": False,
                    },
                )
            )
    if suite == "smoke":
        return samples[:1]
    return samples


@solver
def prepare_mcpmark_filesystem_env() -> Solver:
    """Copy the pristine category fixture into an isolated working directory preserving timestamps."""

    async def solve(state: TaskState, _generate: Generate) -> TaskState:
        meta = dict(state.metadata or {})
        category_id = str(meta["category_id"])
        src_dir = _mcpmark_root() / "test_environments" / category_id
        if not src_dir.is_dir():
            raise FileNotFoundError(
                f"MCPMark filesystem fixture directory missing: {src_dir}. Download test_environments/{category_id} first."
            )
        work_parent = Path(tempfile.mkdtemp(prefix=f"mcpmark_{state.sample_id}_"))
        work_dir = work_parent / category_id
        shutil.copytree(src_dir, work_dir, copy_function=shutil.copy2)

        description = str(meta.get("description_md") or state.input_text)
        prompt = (
            "You have access to a `filesystem` MCP server exposing the test workspace.\n"
            f"Test environment root directory: `{work_dir}`\n"
            "First discover and activate the filesystem MCP tools (e.g. via `search_tools`), "
            "then perform all required file reads, edits, moves, and writes inside that directory.\n"
            "Do not fabricate outputs; ensure every required file/directory is actually written on disk before finishing.\n\n"
            f"{description}"
        )
        state.metadata["mcpmark_work_parent"] = str(work_parent)
        state.metadata["mcpmark_work_dir"] = str(work_dir)
        state.metadata["filesystem_root"] = str(work_dir)
        state.metadata["filesystem_server_id"] = "filesystem"
        state.metadata["turns"] = [prompt]
        return state

    return solve


@scorer(
    metrics=[
        accuracy(),
        weighted_cost_tau_total(),
        cache_hit_rate_weighted(),
        prefix_diverged_total(),
        efficiency_eta_per_m_tau(),
    ]
)
def mcpmark_filesystem_scorer() -> Scorer:
    """Evaluate final filesystem directory using official MCPMark verify.py, then clean up temp workspace."""

    async def score(state: TaskState, _target: Target) -> Score:
        meta = state.metadata or {}
        hm = meta.get("harness_metrics") or {}
        score_meta = summarize_for_score_metadata(hm)
        score_meta["device_pss_kb"] = meta.get("device_pss_kb")
        score_meta["tier"] = meta.get("tier")
        score_meta["category_id"] = meta.get("category_id")

        work_dir = meta.get("mcpmark_work_dir")
        work_parent = meta.get("mcpmark_work_parent")
        verify_script = meta.get("verify_script")
        passed = False
        details: dict[str, Any] = {}

        try:
            if not work_dir or not verify_script:
                details = {"error": "missing work_dir or verify_script"}
            else:
                env = os.environ.copy()
                env["FILESYSTEM_TEST_DIR"] = str(work_dir)
                proc = subprocess.run(
                    [sys.executable, str(verify_script)],
                    env=env,
                    capture_output=True,
                    text=True,
                    timeout=120,
                    check=False,
                )
                passed = proc.returncode == 0
                details = {
                    "returncode": proc.returncode,
                    "stdout": proc.stdout[-1200:],
                    "stderr": proc.stderr[-800:],
                }
        finally:
            if work_parent:
                shutil.rmtree(work_parent, ignore_errors=True)

        score_meta["verify"] = details
        record_score(meta, score_meta, passed, error="error" in details)
        return Score(
            value=CORRECT if passed else INCORRECT,
            answer=state.output.completion,
            explanation=json.dumps(details, ensure_ascii=False),
            metadata=score_meta,
        )

    return score


@task
def mcpmark_filesystem(
    suite: str = "all",
    serial: str | None = None,
    port: int = 8791,
    package: str = BOTHY_PACKAGE,
    profile_id: str | None = None,
    model_name: str | None = None,
    variant: str | None = None,
    max_cost_cny: float | None = 200.0,
    ollama_port: int | None = None,
    artifacts_dir: str | None = None,
    turn_timeout_seconds: float = 480.0,
    price_profile: str = "deepseek-flash",
) -> Task:
    """Official MCPMark Filesystem benchmark (10 easy + 30 standard = 40 tasks) running on Bothy."""
    samples = discover_mcpmark_filesystem_samples(suite=suite)
    return Task(
        metadata=experiment_metadata(samples, "mcpmark", suite, profile_id, model_name, variant=variant),
        dataset=MemoryDataset(samples=samples, name=f"mcpmark-filesystem-{suite}"),
        solver=[
            prepare_mcpmark_filesystem_env(),
            bothy_device_solver(
                serial=serial,
                port=port,
                package=package,
                profile_id=profile_id,
                model_name=model_name,
                variant=variant,
                android_use=False,
                use_playground=False,
                artifacts_dir=artifacts_dir,
                turn_timeout_seconds=turn_timeout_seconds,
                max_cost_cny=max_cost_cny,
                price_profile=price_profile,
                ollama_port=ollama_port,
            ),
        ],
        scorer=mcpmark_filesystem_scorer(),
    )
