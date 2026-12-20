"""Async subprocess job manager with SSE live log streaming for on-device & JVM benchmark runs."""

from __future__ import annotations

import asyncio
from collections import deque
from dataclasses import dataclass, field
import json
from pathlib import Path
import re
import sys
import time
from typing import Any, AsyncIterator
import uuid

from .store import SUITE_CATALOG

SAFE_TAG_RE = re.compile(r"[^A-Za-z0-9._-]+")


def _sanitize_tag(raw: str) -> str:
    cleaned = SAFE_TAG_RE.sub("-", raw.strip()).strip("-")
    return cleaned or f"run-{int(time.time())}"


@dataclass
class BenchJob:
    id: str
    suite_key: str
    slice_id: str
    tag: str
    serial: str | None
    command: list[str]
    status: str = "queued"
    created_at: float = field(default_factory=time.time)
    started_at: float | None = None
    finished_at: float | None = None
    return_code: int | None = None
    error: str | None = None
    lines: deque[str] = field(default_factory=lambda: deque(maxlen=600))
    _process: asyncio.subprocess.Process | None = field(default=None, repr=False)
    _subscribers: set[asyncio.Queue[dict[str, Any] | None]] = field(default_factory=set, repr=False)

    def to_dict(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "suite_key": self.suite_key,
            "slice_id": self.slice_id,
            "tag": self.tag,
            "serial": self.serial,
            "status": self.status,
            "created_at": self.created_at,
            "started_at": self.started_at,
            "finished_at": self.finished_at,
            "return_code": self.return_code,
            "error": self.error,
            "tail": list(self.lines)[-40:],
        }

    def publish(self, event: dict[str, Any] | None) -> None:
        for q in list(self._subscribers):
            q.put_nowait(event)


class BenchJobManager:
    """Runs inspect eval jobs sequentially (protecting shared Android devices) and streams live logs via SSE."""

    def __init__(self, bench_cwd: Path, logs_dir: Path, artifacts_dir: Path) -> None:
        self.bench_cwd = bench_cwd
        self.logs_dir = logs_dir
        self.artifacts_dir = artifacts_dir
        self._jobs: dict[str, BenchJob] = {}
        self._order: list[str] = []
        self._device_lock = asyncio.Lock()

    def list_jobs(self) -> list[dict[str, Any]]:
        return [self._jobs[jid].to_dict() for jid in reversed(self._order)]

    def get_job(self, job_id: str) -> BenchJob | None:
        return self._jobs.get(job_id)

    def start_job(
        self,
        *,
        suite_key: str,
        slice_id: str,
        tag: str,
        serial: str | None = None,
        extra_params: dict[str, Any] | None = None,
    ) -> BenchJob:
        catalog = {item["key"]: item for item in SUITE_CATALOG}
        if suite_key not in catalog:
            raise ValueError(f"Unknown suite_key: {suite_key}")
        spec = catalog[suite_key]
        safe_tag = _sanitize_tag(tag)
        log_subdir = self.logs_dir / safe_tag
        art_subdir = self.artifacts_dir / safe_tag
        log_subdir.mkdir(parents=True, exist_ok=True)
        art_subdir.mkdir(parents=True, exist_ok=True)

        inspect_bin = str(Path(sys.executable).parent / "inspect")
        cmd = [
            inspect_bin,
            "eval",
            str(spec["inspect_task"]),
            "--model",
            "mockllm/model",
            "--display",
            "plain",
            "--log-dir",
            str(log_subdir),
            "-T",
            f"suite={slice_id}",
            "-T",
            f"artifacts_dir={art_subdir}",
        ]
        merged: dict[str, Any] = dict(spec.get("extra_params") or {})
        if extra_params:
            for k, v in extra_params.items():
                if v is None or v == "":
                    continue
                if k == "noise_tools" and suite_key not in ("bothy_full", "mcpmark_device", "mcpmark_jvm_ollama", "mcpmark_jvm_mock"):
                    continue
                if k == "dataset_path" and suite_key not in ("mcpmark_device", "compact_device", "mobile_world", "mcpmark_jvm_ollama", "mcpmark_jvm_mock"):
                    continue
                if k in ("max_cost_cny", "ollama_port") and spec["target_env"] != "device":
                    continue
                merged[k] = v
        if spec["target_env"] == "device" and serial:
            merged["serial"] = serial
        for key, value in merged.items():
            cmd.extend(["-T", f"{key}={value}"])

        job_id = uuid.uuid4().hex[:10]
        job = BenchJob(
            id=job_id,
            suite_key=suite_key,
            slice_id=slice_id,
            tag=safe_tag,
            serial=serial,
            command=cmd,
        )
        self._jobs[job_id] = job
        self._order.append(job_id)
        asyncio.create_task(self._execute(job))
        return job

    def resume_job(self, *, eval_log_path: str | Path, tag: str, serial: str | None = None) -> BenchJob:
        """Resume an interrupted/failed Inspect .eval log via `inspect eval-retry`, skipping completed samples."""
        inspect_bin = str(Path(sys.executable).parent / "inspect")
        log_path = Path(eval_log_path)
        cmd = [inspect_bin, "eval-retry", str(log_path), "--log-dir", str(log_path.parent), "--display", "plain"]
        job_id = uuid.uuid4().hex[:10]
        job = BenchJob(
            id=job_id,
            suite_key="resume",
            slice_id="retry",
            tag=_sanitize_tag(tag),
            serial=serial,
            command=cmd,
        )
        self._jobs[job_id] = job
        self._order.append(job_id)
        asyncio.create_task(self._execute(job))
        return job

    async def cancel_job(self, job_id: str) -> bool:
        job = self._jobs.get(job_id)
        if job is None:
            return False
        if job._process is not None and job.status == "running":
            job._process.terminate()
            job.status = "cancelled"
            job.publish({"type": "status", "status": "cancelled"})
            return True
        return False

    async def _execute(self, job: BenchJob) -> None:
        async with self._device_lock:
            if job.status == "cancelled":
                job.publish(None)
                return
            job.status = "running"
            job.started_at = time.time()
            job.publish({"type": "status", "status": "running", "command": " ".join(job.command)})
            try:
                proc = await asyncio.create_subprocess_exec(
                    *job.command,
                    cwd=str(self.bench_cwd),
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.STDOUT,
                )
                job._process = proc
                assert proc.stdout is not None
                while True:
                    raw = await proc.stdout.readline()
                    if not raw:
                        break
                    line = raw.decode("utf-8", errors="replace").rstrip("\r\n")
                    job.lines.append(line)
                    job.publish({"type": "log", "line": line})
                rc = await proc.wait()
                job.return_code = rc
                job.finished_at = time.time()
                if job.status != "cancelled":
                    job.status = "completed" if rc == 0 else "failed"
                    if rc != 0:
                        job.error = f"inspect eval exited with code {rc}"
                job.publish({"type": "done", "status": job.status, "return_code": rc, "error": job.error})
            except Exception as err:
                job.finished_at = time.time()
                job.status = "failed"
                job.error = str(err)
                job.publish({"type": "done", "status": "failed", "error": str(err)})
            finally:
                job._process = None
                job.publish(None)

    async def stream_sse(self, job_id: str) -> AsyncIterator[str]:
        job = self._jobs.get(job_id)
        if job is None:
            yield f"data: {json.dumps({'type': 'error', 'error': 'job not found'})}\n\n"
            return
        queue: asyncio.Queue[dict[str, Any] | None] = asyncio.Queue()
        job._subscribers.add(queue)
        try:
            for existing in list(job.lines):
                yield f"data: {json.dumps({'type': 'log', 'line': existing}, ensure_ascii=False)}\n\n"
            if job.status in ("completed", "failed", "cancelled"):
                yield f"data: {json.dumps({'type': 'done', 'status': job.status, 'return_code': job.return_code, 'error': job.error})}\n\n"
                return
            while True:
                item = await queue.get()
                if item is None:
                    break
                yield f"data: {json.dumps(item, ensure_ascii=False)}\n\n"
        finally:
            job._subscribers.discard(queue)
