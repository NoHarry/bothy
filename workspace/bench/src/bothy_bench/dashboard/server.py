"""FastAPI server exposing Bothy Harness Benchmark UI, runs, A/B compare, and live on-device runner."""

from __future__ import annotations

import asyncio
from pathlib import Path
import subprocess
from typing import Any

from fastapi import FastAPI, HTTPException, Query
from fastapi.responses import HTMLResponse, StreamingResponse
from pydantic import BaseModel

from ..environments.playground import PlaygroundClient
from ..metrics import compare_eval_logs
from ..paths import bench_jvm_bin, bench_root
from ..solvers.bothy_device import BothyProtocolClient, ensure_bothy_socket
from .runner import BenchJobManager
from .store import SUITE_CATALOG, RunStore

STATIC_DIR = Path(__file__).resolve().parent / "static"


class RunJobRequest(BaseModel):
    suite_key: str
    slice_id: str = "smoke"
    tag: str = "device-run"
    serial: str | None = None
    noise_tools: int | None = None
    profile_id: str | None = None
    backend_tools: str | None = None
    max_cost_cny: float | None = 40.0
    dataset_path: str | None = None
    ollama_port: int | None = None
    model: str | None = None


class ResumeJobRequest(BaseModel):
    run_id: str


def _list_adb_devices() -> list[dict[str, str]]:
    proc = subprocess.run(["adb", "devices", "-l"], capture_output=True, text=True, check=False)
    devices: list[dict[str, str]] = []
    for line in proc.stdout.splitlines()[1:]:
        parts = line.split()
        if len(parts) < 2:
            continue
        serial, state = parts[0], parts[1]
        model = next((p.split(":", 1)[1] for p in parts[2:] if p.startswith("model:")), "")
        devices.append({"serial": serial, "state": state, "model": model})
    return devices


async def _collect_doctor(serial: str | None, port: int = 8792, store: RunStore | None = None) -> dict[str, Any]:
    devices = await asyncio.to_thread(_list_adb_devices)
    chosen = serial or next((d["serial"] for d in devices if d["state"] == "device"), None)
    info: dict[str, Any] = {
        "devices": devices,
        "selected_serial": chosen,
        "bench_jvm_ready": bench_jvm_bin().is_file(),
        "bothy_socket_reachable": False,
        "accessibility_enabled": False,
        "active_model": None,
        "server_info": None,
    }
    if not chosen:
        return info

    acc_proc = await asyncio.to_thread(
        subprocess.run,
        ["adb", "-s", chosen, "shell", "settings", "get", "secure", "enabled_accessibility_services"],
        capture_output=True,
        text=True,
        check=False,
        timeout=3,
    )
    info["accessibility_enabled"] = "AndroidUseAccessibilityService" in (acc_proc.stdout or "")

    try:
        await asyncio.to_thread(
            subprocess.run,
            ["adb", "-s", chosen, "forward", f"tcp:{port}", "localabstract:bothy"],
            capture_output=True,
            text=True,
            check=False,
            timeout=3,
        )
        client = BothyProtocolClient(port=port)
        try:
            res = await asyncio.wait_for(client.connect(approvals=False), timeout=1.5)
            sections = {s["type"]: s for s in (res.get("snapshot") or {}).get("sections", []) if "type" in s}
            model_sec = sections.get("model", {})
            info["bothy_socket_reachable"] = True
            info["server_info"] = res.get("serverInfo")
            info["protocol_version"] = res.get("protocolVersion")
            editor = model_sec.get("configEditor") or {}
            info["active_model"] = {
                "provider": model_sec.get("providerLabel"),
                "model": editor.get("model"),
                "variant": editor.get("variant") or editor.get("defaultVariant") or "none",
                "service": editor.get("service"),
            }
        finally:
            await client.close()
    except Exception as err:
        info["bothy_socket_error"] = str(err)
        if store is not None:
            runs = await asyncio.to_thread(store.list_runs)
            latest = next((r for r in runs if r.get("status") == "started"), None) or (runs[0] if runs else None)
            if latest:
                s = latest.get("summary") or {}
                if latest.get("status") == "started":
                    info["bothy_socket_reachable"] = True
                    info["protocol_version"] = "2 (测试中)"
                if s.get("model"):
                    info["active_model"] = {
                        "provider": s.get("provider") or "",
                        "model": s.get("model"),
                        "variant": s.get("reasoning_effort") or "none",
                    }
    return info


def create_app(
    *,
    logs_dir: Path | None = None,
    artifacts_dir: Path | None = None,
    default_serial: str | None = None,
    bench_cwd: Path | None = None,
) -> FastAPI:
    root = bench_cwd or bench_root()
    resolved_logs = logs_dir or (root / "logs")
    resolved_artifacts = artifacts_dir or (root / "artifacts")
    store = RunStore(resolved_logs)
    jobs = BenchJobManager(root, resolved_logs, resolved_artifacts)

    app = FastAPI(title="Bothy Harness Benchmark Dashboard", version="0.1.0")

    @app.get("/", response_class=HTMLResponse)
    async def index() -> HTMLResponse:
        html_path = STATIC_DIR / "index.html"
        return HTMLResponse(html_path.read_text(encoding="utf-8"))

    @app.get("/api/doctor")
    async def api_doctor(serial: str | None = Query(default=default_serial)) -> dict[str, Any]:
        return await _collect_doctor(serial, store=store)

    @app.get("/api/suites")
    async def api_suites() -> dict[str, Any]:
        return {"suites": SUITE_CATALOG}

    @app.get("/api/runs")
    async def api_runs() -> dict[str, Any]:
        runs = await asyncio.to_thread(store.list_runs)
        rounds = store.list_rounds(runs)
        return {"runs": runs, "rounds": rounds, "trend": list(reversed(runs))}

    @app.get("/api/runs/{run_id}")
    async def api_run_detail(run_id: str) -> dict[str, Any]:
        run = await asyncio.to_thread(store.get_run, run_id)
        if run is None:
            raise HTTPException(status_code=404, detail="Run not found")
        return run

    @app.get("/api/compare")
    async def api_compare(
        baseline: str = Query(...),
        candidate: str = Query(...),
        epsilon: float = Query(default=0.05),
    ) -> dict[str, Any]:
        base_run = store.get_run(baseline)
        cand_run = store.get_run(candidate)
        if base_run is None or cand_run is None:
            raise HTTPException(status_code=404, detail="Baseline or candidate run not found")
        comparison, markdown = compare_eval_logs(base_run["path"], cand_run["path"], epsilon=epsilon)
        return {
            "baseline_run": {k: v for k, v in base_run.items() if k != "samples"},
            "candidate_run": {k: v for k, v in cand_run.items() if k != "samples"},
            "comparison": comparison,
            "markdown": markdown,
        }

    @app.get("/api/jobs")
    async def api_jobs() -> dict[str, Any]:
        return {"jobs": jobs.list_jobs()}

    @app.post("/api/jobs/run")
    async def api_start_job(req: RunJobRequest) -> dict[str, Any]:
        extra: dict[str, Any] = {}
        if req.noise_tools is not None:
            extra["noise_tools"] = req.noise_tools
        if req.profile_id:
            extra["profile_id"] = req.profile_id
        if req.backend_tools:
            extra["backend_tools"] = req.backend_tools
        if req.max_cost_cny is not None:
            extra["max_cost_cny"] = req.max_cost_cny
        if req.dataset_path:
            extra["dataset_path"] = req.dataset_path
        if req.ollama_port is not None:
            extra["ollama_port"] = req.ollama_port
        if req.model:
            extra["model"] = req.model
        try:
            job = jobs.start_job(
                suite_key=req.suite_key,
                slice_id=req.slice_id,
                tag=req.tag,
                serial=req.serial or default_serial,
                extra_params=extra,
            )
        except ValueError as err:
            raise HTTPException(status_code=400, detail=str(err))
        return {"job": job.to_dict()}

    @app.post("/api/jobs/resume")
    async def api_resume_job(req: ResumeJobRequest) -> dict[str, Any]:
        run = store.get_run(req.run_id)
        if run is None:
            raise HTTPException(status_code=404, detail="Run not found")
        job = jobs.resume_job(eval_log_path=run["path"], tag=run["tag"], serial=run.get("serial") or default_serial)
        return {"job": job.to_dict()}

    @app.post("/api/jobs/{job_id}/cancel")
    async def api_cancel_job(job_id: str) -> dict[str, Any]:
        cancelled = await jobs.cancel_job(job_id)
        if not cancelled:
            raise HTTPException(status_code=404, detail="Running job not found")
        return {"cancelled": True}

    @app.get("/api/jobs/{job_id}/stream")
    async def api_stream_job(job_id: str) -> StreamingResponse:
        return StreamingResponse(jobs.stream_sse(job_id), media_type="text/event-stream")

    return app
