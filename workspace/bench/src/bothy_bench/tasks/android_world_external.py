"""Official Google AndroidWorld benchmark (116 Android GUI tasks across 20 apps) driven by live Bothy."""

from __future__ import annotations

import atexit
import asyncio
import json
import os
from pathlib import Path
import subprocess
import threading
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
from bothy_bench.solvers.bothy_device import (
    BOTHY_PACKAGE,
    _restart_bothy_preserving_accessibility,
    bothy_device_solver,
)

WORKER_SCRIPT = Path(__file__).resolve().parent.parent / "environments" / "android_world_worker.py"


class _AndroidWorldClient:
    """Thread-safe JSON-line IPC client speaking to android_world_worker.py under Python 3.11 .venv."""

    def __init__(self) -> None:
        self._proc: subprocess.Popen[str] | None = None
        self._lock = threading.Lock()
        atexit.register(self.close)

    def _ensure_started(self) -> subprocess.Popen[str]:
        if self._proc is not None and self._proc.poll() is None:
            return self._proc
        aw_dir = bench_root() / "external" / "android_world"
        py_bin = aw_dir / ".venv" / "bin" / "python"
        if not py_bin.is_file():
            raise FileNotFoundError(f"AndroidWorld Python 3.11 venv not found at {py_bin}")
        env = dict(os.environ)
        env["GRPC_ENABLE_FORK_SUPPORT"] = "0"
        env["GRPC_VERBOSITY"] = "ERROR"
        env["ABSL_MIN_LOG_LEVEL"] = "2"
        self._proc = subprocess.Popen(
            [str(py_bin), "-u", str(WORKER_SCRIPT)],
            cwd=str(aw_dir),
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=None,
            text=True,
            bufsize=1,
            env=env,
        )
        return self._proc

    def call(self, payload: dict[str, Any]) -> dict[str, Any]:
        with self._lock:
            proc = self._ensure_started()
            assert proc.stdin is not None and proc.stdout is not None
            proc.stdin.write(json.dumps(payload, ensure_ascii=False) + "\n")
            proc.stdin.flush()
            line = proc.stdout.readline()
            if not line:
                raise RuntimeError("AndroidWorld worker exited unexpectedly")
            resp = json.loads(line)
            if not resp.get("ok"):
                raise RuntimeError(f"AndroidWorld worker error: {resp.get('error')}\n{resp.get('traceback', '')}")
            return resp

    def close(self) -> None:
        with self._lock:
            if self._proc is not None and self._proc.poll() is None:
                try:
                    assert self._proc.stdin is not None
                    self._proc.stdin.write(json.dumps({"cmd": "close"}) + "\n")
                    self._proc.stdin.flush()
                    self._proc.wait(timeout=10)
                except Exception:
                    self._proc.kill()
            self._proc = None


_AW_CLIENT = _AndroidWorldClient()


def _console_port_from_serial(serial: str | None) -> int:
    if serial and serial.startswith("emulator-"):
        try:
            return int(serial.split("-", 1)[1])
        except ValueError:
            pass
    return 5554


def discover_android_world_samples(suite: str = "all", seed: int = 30) -> list[Sample]:
    """Load official AndroidWorld 116-task catalog (cached on disk per seed for fast startup)."""
    cache_path = bench_root() / "external" / "android_world" / f".catalog_seed{seed}.json"
    if cache_path.is_file():
        tasks_data = json.loads(cache_path.read_text(encoding="utf-8"))
    else:
        resp = _AW_CLIENT.call({"cmd": "list", "seed": seed})
        tasks_data = resp["tasks"]
        cache_path.write_text(json.dumps(tasks_data, ensure_ascii=False, indent=2), encoding="utf-8")

    if suite == "smoke":
        selected = [t for t in tasks_data if t["name"] == "ContactsAddContact"] or tasks_data[:1]
    elif suite == "core30":
        step = max(1, len(tasks_data) // 30)
        selected = tasks_data[::step][:30]
    else:
        selected = tasks_data

    return [
        Sample(
            id=f"aw_{t['name']}",
            input=str(t["goal"]),
            metadata={
                "aw_task_name": t["name"],
                "aw_seed": seed,
                "aw_complexity": t.get("complexity", 1.0),
                "use_playground": False,
                "android_use": True,
                "wake_screen": True,
            },
        )
        for t in selected
    ]


_AW_ASYNC_LOCK: asyncio.Lock | None = None


def _aw_lock() -> asyncio.Lock:
    global _AW_ASYNC_LOCK
    if _AW_ASYNC_LOCK is None:
        _AW_ASYNC_LOCK = asyncio.Lock()
    return _AW_ASYNC_LOCK


async def confirm_android_goal(state, turn):
    """Limit authorization to the initialized task, even when the screen suggests extra steps."""
    if state.metadata.get("aw_qa") or not turn["final_answer"].strip():
        return None
    return ("Yes, I confirm only the actions required for this exact task. "
            "Do not make any other changes. Task goal: " + state.metadata["aw_goal"])


@solver
def run_android_world_episode(
    *,
    serial: str | None = None,
    grpc_port: int = 8554,
    port: int = 8791,
    package: str = BOTHY_PACKAGE,
    profile_id: str | None = None,
    model_name: str | None = None,
    variant: str | None = None,
    artifacts_dir: str | None = None,
    turn_timeout_seconds: float = 420.0,
    max_cost_cny: float | None = 500.0,
    price_profile: str = "deepseek-flash",
    ollama_port: int | None = None,
) -> Solver:
    """Atomically serialize AndroidWorld init -> Bothy live execution -> official task.is_successful(env) eval."""
    inner = bothy_device_solver(
        serial=serial,
        port=port,
        package=package,
        profile_id=profile_id,
        model_name=model_name,
        variant=variant,
        android_use=True,
        user_responder=confirm_android_goal,
        max_user_replies=2,
        use_playground=False,
        artifacts_dir=artifacts_dir,
        turn_timeout_seconds=turn_timeout_seconds,
        max_cost_cny=max_cost_cny,
        price_profile=price_profile,
        ollama_port=ollama_port,
        defer_post_sample_restart=True,
    )

    async def solve(state: TaskState, generate: Generate) -> TaskState:
        async with _aw_lock():
            meta = dict(state.metadata or {})
            task_name = str(meta["aw_task_name"])
            seed = int(meta.get("aw_seed", 30))
            console_port = _console_port_from_serial(serial)
            res = await asyncio.to_thread(
                _AW_CLIENT.call,
                {"cmd": "init", "task_name": task_name, "seed": seed, "console_port": console_port, "grpc_port": grpc_port},
            )
            goal = str(res["goal"])
            prompt = (
                "Complete the following task on this Android device using screen control tools (`android_observe` and `android_action`).\n"
                "Inspect the screen carefully before acting, navigate to the right app, perform all required actions, "
                "and verify the final on-screen state before finishing.\n\n"
                f"Task Goal: {goal}"
            )
            state.metadata["aw_goal"] = goal
            state.metadata["aw_clock"] = res.get("clock")
            state.metadata["aw_qa"] = bool(res.get("qa"))
            if res.get("qa"):
                prompt += (
                    "\nFor this lookup, return only the answer, in English, without commentary or units. "
                    "Separate multiple answers with commas. Use plain numbers, dates like October 15 2023, "
                    "and 24-hour times like 14:30. For combined dates and times use October 15 2023 14:30."
                )
            state.metadata["turns"] = [prompt]
            try:
                state = await inner(state, generate)
            except BaseException:
                await asyncio.to_thread(_AW_CLIENT.call, {"cmd": "abort"})
                raise
            state.metadata["aw_confirmations"] = state.metadata.get("user_interactions", [])
            state.metadata["aw_confirmation_count"] = len(state.metadata["aw_confirmations"])
            try:
                eval_res = await asyncio.to_thread(
                    _AW_CLIENT.call, {"cmd": "eval", "answer": state.output.completion or ""}
                )
            finally:
                if state.metadata.get("needs_post_eval_restart"):
                    await asyncio.to_thread(_restart_bothy_preserving_accessibility, serial, package)
            state.metadata["aw_eval_result"] = eval_res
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
def android_world_scorer() -> Scorer:
    """Evaluate final Android device state using official AndroidWorld task.is_successful(env)."""

    async def score(state: TaskState, _target: Target) -> Score:
        meta = state.metadata or {}
        hm = meta.get("harness_metrics") or {}
        score_meta = summarize_for_score_metadata(hm)
        score_meta["device_pss_kb"] = meta.get("device_pss_kb")
        score_meta["aw_task_name"] = meta.get("aw_task_name")
        score_meta["aw_complexity"] = meta.get("aw_complexity")
        by_name = (hm.get("tools") or {}).get("by_name") or {}
        score_meta["android_observe_calls"] = sum(v for k, v in by_name.items() if "android_observe" in k)
        score_meta["android_action_calls"] = sum(v for k, v in by_name.items() if "android_action" in k)

        res = meta.get("aw_eval_result") or {"eval_error": "missing episode result"}
        aw_score = float(res.get("score", 0.0))
        passed = bool(res.get("passed"))
        record_score(meta, score_meta, passed, error=bool(res.get("eval_error")))
        score_meta.update(android_world_score=aw_score, environment_pass=passed, aw_qa=meta.get("aw_qa"),
                          aw_clock=meta.get("aw_clock"), aw_confirmation_count=meta.get("aw_confirmation_count"))
        exp_obj: dict[str, Any] = {"task": meta.get("aw_task_name"), "score": aw_score, "passed": passed}
        if res.get("eval_error"):
            exp_obj["eval_error"] = res["eval_error"]
        return Score(
            value=CORRECT if passed else INCORRECT,
            answer=state.output.completion,
            explanation=json.dumps(exp_obj, ensure_ascii=False),
            metadata=score_meta,
        )

    return score


@task
def android_world(
    suite: str = "all",
    seed: int = 30,
    serial: str | None = "emulator-5554",
    grpc_port: int = 8554,
    port: int = 8791,
    package: str = BOTHY_PACKAGE,
    profile_id: str | None = None,
    model_name: str | None = None,
    variant: str | None = None,
    max_cost_cny: float | None = 500.0,
    ollama_port: int | None = None,
    artifacts_dir: str | None = None,
    turn_timeout_seconds: float = 420.0,
    price_profile: str = "deepseek-flash",
) -> Task:
    """Official Google AndroidWorld benchmark (116 Android GUI tasks across 20 apps) on emulator + Bothy."""
    samples = discover_android_world_samples(suite=suite, seed=seed)
    return Task(
        metadata=experiment_metadata(samples, "android_world", suite, profile_id, model_name, variant=variant, seed=seed),
        dataset=MemoryDataset(samples=samples, name=f"android-world-{suite}"),
        solver=[
            run_android_world_episode(
                serial=serial,
                grpc_port=grpc_port,
                port=port,
                package=package,
                profile_id=profile_id,
                model_name=model_name,
                variant=variant,
                artifacts_dir=artifacts_dir,
                turn_timeout_seconds=turn_timeout_seconds,
                max_cost_cny=max_cost_cny,
                price_profile=price_profile,
                ollama_port=ollama_port,
            ),
        ],
        scorer=android_world_scorer(),
    )
