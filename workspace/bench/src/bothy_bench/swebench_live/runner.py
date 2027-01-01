"""Concurrent, resumable, SWE-bench-Live compliant Bothy rollout & official evaluation runner."""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass, fields, replace
import json
import os
from pathlib import Path
import shutil
import subprocess
import threading
import time
from typing import Any
import urllib.request

from .artifacts import (
    InstanceRolloutSummary,
    atomic_write_json,
    build_preds_json,
    build_trajectory_json,
    extract_token_totals,
    render_trajectory_text,
    summarize_rollouts,
)
from .fingerprint import (
    build_run_fingerprint,
    fingerprints_compatible_for_resume,
    load_run_fingerprint,
)
from .manifest import load_manifest, select_instances_from_manifest, validate_instance_id
from .prompt import build_compliant_prompt
from .scheduler import (
    DiskBudgetGate,
    estimate_unpacked_bytes,
    fetch_image_compressed_sizes,
    format_schedule_summary,
    order_instances_for_pull,
)

_TRANSIENT_ERRORS = frozenset(
    {
        "PROVIDER_TRANSPORT_FAILED",
        "PROVIDER_RATE_LIMITED",
        "PROVIDER_SERVER_ERROR",
        "PROVIDER_OVERLOADED",
        "PROVIDER_TIMEOUT",
    }
)
_PASSTHROUGH_ENV_KEYS = [
    "CONDA_PREFIX", "CONDA_DEFAULT_ENV", "CONDA_EXE", "VIRTUAL_ENV", "PYTHONPATH",
    "PATH", "HOME", "USER", "LANG", "LC_ALL", "TERM", "TMPDIR", "PIP_INDEX_URL",
    # MultiLang toolchains (Go, Java/JVM, Rust, .NET/C#, Node/JS/TS, C/C++)
    "GOPATH", "GOROOT", "GOMODCACHE", "GOCACHE", "GOBIN", "CGO_ENABLED", "GOFLAGS", "GOPROXY", "GONOSUMDB", "GOTOOLCHAIN",
    "JAVA_HOME", "MAVEN_HOME", "M2_HOME", "GRADLE_HOME", "GRADLE_USER_HOME",
    "CARGO_HOME", "RUSTUP_HOME", "RUSTFLAGS",
    "DOTNET_ROOT", "NUGET_PACKAGES",
    "NODE_PATH", "NVM_DIR", "NPM_CONFIG_CACHE", "PNPM_HOME", "YARN_CACHE_FOLDER",
    "CC", "CXX", "PKG_CONFIG_PATH", "LD_LIBRARY_PATH", "CMAKE_PREFIX_PATH",
]
_PATCH_CMD = (
    "cd /testbed; "
    '[ -d .git ] || { g=$(find . -maxdepth 2 -mindepth 2 -type d -name .git -print -quit); '
    '[ -n "$g" ] && cd "${g%/.git}"; }; '
    "git --no-pager diff HEAD"
)


@dataclass(frozen=True)
class SweBenchLiveConfig:
    """Configuration for a compliant SWE-bench-Live or official SWE-bench Bothy campaign."""

    harness: str = "swebench-live"
    dataset: str = "SWE-bench-Live/SWE-bench-Live"
    split: str = "lite"
    output_dir: Path = Path("jobs/swebench-live")
    bothy_cache_dir: Path = Path.home() / ".cache" / "bothy-linux-x64"
    swebench_repo_dir: Path | None = Path("external/SWE-bench-Live")
    eval_python: Path = Path.home() / ".venvs" / "swebench-live" / "bin" / "python"
    protocol: str = "anthropic"
    api: str = "anthropic-messages"
    model: str = "deepseek-flash"
    canonical_model: str = "DeepSeek-V4.1-Flash-1214"
    base_url: str | None = None
    api_key_env: str = "ANTHROPIC_API_KEY"
    reasoning_effort: str | None = "max"
    workers: int = 8
    timeout_sec: int = 1500
    eval_timeout_sec: int = 1200
    max_retries: int = 2
    eval_after_each: bool = True
    remove_image_after_eval: bool = True
    limit: int | None = None
    instance_ids: tuple[str, ...] | None = None
    manifest_path: Path | None = None
    resume: bool = False
    force_resume: bool = False
    cooperative_wall_clock_margin_sec: int | None = 120
    coding_soft_budget_tokens: int | None = None


def default_image_name(instance_id: str, harness: str = "swebench-live") -> str:
    """Match official Linux Docker Hub image naming for SWE-bench-Live or official SWE-bench."""
    suffix = instance_id.replace("__", "_1776_").lower()
    if harness == "swebench":
        return f"swebench/sweb.eval.x86_64.{suffix}:latest"
    return f"starryzhang/sweb.eval.x86_64.{suffix}"


def build_bothy_spec(
    *,
    cfg: SweBenchLiveConfig,
    prompt: str,
    workspace_dir: str = "/testbed",
    storage_dir: str = "/tmp/bothy-storage",
) -> dict[str, Any]:
    """Build a secret-free, web-disabled DesktopSpecRunner JSON payload with cooperative wall-clock budget."""
    spec: dict[str, Any] = {
        "workspaceDir": workspace_dir,
        "storageDir": storage_dir,
        "protocol": cfg.protocol,
        "api": cfg.api,
        "model": cfg.model,
        "apiKeyEnv": cfg.api_key_env,
        "approvalMode": "approve_all",
        "sandboxMode": "off",
        "enableShellTools": True,
        "enablePatchTool": True,
        "enableWebTools": False,
        "strictVerification": True,
        "allowedParentEnvKeys": list(_PASSTHROUGH_ENV_KEYS),
        "turns": [prompt],
    }
    if cfg.cooperative_wall_clock_margin_sec is not None and cfg.timeout_sec > cfg.cooperative_wall_clock_margin_sec:
        spec["maxWallClockMillis"] = max(60, cfg.timeout_sec - cfg.cooperative_wall_clock_margin_sec) * 1000
    if cfg.coding_soft_budget_tokens is not None and cfg.coding_soft_budget_tokens > 0:
        spec["codingSoftBudgetTokens"] = cfg.coding_soft_budget_tokens
    if cfg.base_url:
        spec["baseUrl"] = cfg.base_url
    if cfg.reasoning_effort:
        spec["reasoningEffort"] = cfg.reasoning_effort
    return spec


def select_instances(rows: list[dict[str, Any]], cfg: SweBenchLiveConfig) -> list[dict[str, Any]]:
    """Filter strictly by requested IDs/limit and round-robin interleave repos to prevent single-repo pull bottlenecks."""
    selected = list(rows)
    if cfg.instance_ids:
        want = set(cfg.instance_ids)
        selected = [r for r in selected if r.get("instance_id") in want]
    buckets: dict[str, list[dict[str, Any]]] = {}
    for row in sorted(selected, key=lambda r: (str(r.get("repo") or ""), str(r.get("instance_id") or ""))):
        buckets.setdefault(str(row.get("repo") or ""), []).append(row)
    interleaved: list[dict[str, Any]] = []
    keys = list(buckets.keys())
    while any(buckets[k] for k in keys):
        for k in keys:
            if buckets[k]:
                interleaved.append(buckets[k].pop(0))
    if cfg.limit is not None:
        interleaved = interleaved[: cfg.limit]
    return interleaved


def _detect_repo_roots() -> tuple[Path, Path | None]:
    here = Path(__file__).resolve()
    bothy_root = here
    for parent in here.parents:
        if (parent / ".git").exists():
            bothy_root = parent
            break
    env_dir = os.environ.get("AGENT_RUNTIME_DIR", "").strip()
    candidates = [
        *( [Path(env_dir).expanduser()] if env_dir else [] ),
        bothy_root.parent / "kmp-agent-runtime",
        bothy_root.parent / "android-agent-runtime",
    ]
    for candidate in candidates:
        if (candidate / ".git").exists():
            return bothy_root, candidate.resolve()
    return bothy_root, None


def _prepare_output_dir_and_fingerprint(
    cfg: SweBenchLiveConfig,
    instance_ids: list[str],
    manifest_name: str | None,
    manifest_sha256: str | None,
) -> dict[str, Any]:
    bothy_root, runtime_root = _detect_repo_roots()
    current_fp = build_run_fingerprint(
        bothy_repo_dir=bothy_root,
        runtime_repo_dir=runtime_root,
        swebench_repo_dir=cfg.swebench_repo_dir,
        bothy_cache_dir=cfg.bothy_cache_dir,
        dataset=cfg.dataset,
        split=cfg.split,
        manifest_name=manifest_name,
        manifest_sha256=manifest_sha256,
        instance_ids=instance_ids,
        protocol=cfg.protocol,
        api=cfg.api,
        base_url=cfg.base_url,
        model=cfg.model,
        canonical_model=cfg.canonical_model,
        reasoning_effort=cfg.reasoning_effort,
        workers=cfg.workers,
        timeout_sec=cfg.timeout_sec,
        eval_timeout_sec=cfg.eval_timeout_sec,
        max_retries=cfg.max_retries,
        cooperative_wall_clock_margin_sec=cfg.cooperative_wall_clock_margin_sec,
        coding_soft_budget_tokens=cfg.coding_soft_budget_tokens,
        harness=cfg.harness,
    )
    has_existing = (
        (cfg.output_dir / "preds.json").is_file()
        or (cfg.output_dir / "run_fingerprint.json").is_file()
        or ((cfg.output_dir / "trajs").is_dir() and any((cfg.output_dir / "trajs").iterdir()))
    )
    fp_path = cfg.output_dir / "run_fingerprint.json"
    if has_existing:
        if not cfg.resume:
            raise RuntimeError(
                f"Output directory '{cfg.output_dir}' already contains run artifacts; "
                "use a fresh --output-dir or pass --resume explicitly."
            )
        saved_fp = load_run_fingerprint(cfg.output_dir)
        if saved_fp is None:
            if not cfg.force_resume:
                raise RuntimeError(
                    f"Output directory '{cfg.output_dir}' has existing artifacts without run_fingerprint.json; "
                    "refusing to mix provenance (use a fresh --output-dir or pass --force-resume)."
                )
            cfg.output_dir.mkdir(parents=True, exist_ok=True)
            audited = {
                "schema_version": 1,
                "legacy_unfingerprinted_origin": True,
                "resume_overrides": [current_fp],
            }
            atomic_write_json(fp_path, audited)
            return audited
        if not cfg.force_resume:
            compatible, mismatches = fingerprints_compatible_for_resume(saved_fp, current_fp)
            if not compatible:
                raise RuntimeError(
                    "Refusing to resume into mismatched output_dir "
                    f"(pass --force-resume to override): {'; '.join(mismatches[:5])}"
                )
        else:
            overrides = list(saved_fp.get("resume_overrides") or [])
            overrides.append(current_fp)
            updated = dict(saved_fp)
            updated["resume_overrides"] = overrides
            atomic_write_json(fp_path, updated)
            return updated
        return saved_fp
    cfg.output_dir.mkdir(parents=True, exist_ok=True)
    atomic_write_json(fp_path, current_fp)
    return current_fp


def run_swebench_live(cfg: SweBenchLiveConfig) -> dict[str, Any]:
    """Execute full compliant SWE-bench-Live rollout + official evaluation pipeline."""
    if cfg.manifest_path is not None and (cfg.limit is not None or cfg.instance_ids is not None):
        raise ValueError("--manifest cannot be combined with --limit or --instance-ids.")
    api_key = os.environ.get(cfg.api_key_env, "").strip()
    if not api_key:
        raise RuntimeError(f"Missing required API key environment variable: {cfg.api_key_env}")
    manifest = load_manifest(cfg.manifest_path) if cfg.manifest_path is not None else None
    dataset_name = manifest.dataset if manifest is not None else cfg.dataset
    split_name = manifest.split if manifest is not None else cfg.split
    cfg = replace(
        cfg,
        dataset=dataset_name,
        split=split_name,
        output_dir=cfg.output_dir.resolve(),
        bothy_cache_dir=cfg.bothy_cache_dir.resolve(),
        swebench_repo_dir=cfg.swebench_repo_dir.resolve() if cfg.swebench_repo_dir is not None else None,
        # Preserve virtualenv symlink path (pyvenv.cfg lookup depends on argv[0] staying inside the venv!).
        eval_python=Path(os.path.abspath(cfg.eval_python)),
        manifest_path=cfg.manifest_path.resolve() if cfg.manifest_path is not None else None,
    )

    from datasets import load_dataset

    ds = load_dataset(cfg.dataset, split=cfg.split)
    rows = [dict(r) for r in ds]
    instances = select_instances_from_manifest(rows, manifest) if manifest is not None else select_instances(rows, cfg)
    instance_ids = [validate_instance_id(str(i["instance_id"])) for i in instances]
    _prepare_output_dir_and_fingerprint(
        cfg,
        instance_ids=instance_ids,
        manifest_name=manifest.name if manifest else None,
        manifest_sha256=manifest.manifest_sha256 if manifest else None,
    )
    lock = threading.Lock()
    disk_cond = threading.Condition(lock)
    active_images: dict[str, int] = {}
    disk_gate = DiskBudgetGate(disk_cond=disk_cond, active_images=active_images)
    pull_slots = min(4, max(1, cfg.workers))
    pull_sem = threading.Semaphore(pull_slots)
    repo_locks: dict[str, threading.Lock] = {}
    preds_records = _load_existing_records(cfg.output_dir)
    summaries: list[InstanceRolloutSummary] = []
    pending: list[dict[str, Any]] = []

    print(
        f"[bothy-swebench-live] dataset={dataset_name} split={split_name} "
        f"manifest={manifest.name if manifest else 'none'} "
        f"tasks={len(instances)} workers={cfg.workers} pull_slots={pull_slots}",
        flush=True,
    )
    for inst in instances:
        cached = _try_load_completed_summary(inst, cfg, preds_records)
        if cached is not None:
            summaries.append(cached)
            _print_progress(len(summaries), len(instances), cached)
        else:
            pending.append(inst)

    if pending:
        if cfg.harness == "swebench":
            # Avoid Docker Hub manifest GETs (which consume anonymous pull quota); Python Lite images are uniformly ~3-6 GiB.
            sizes_by_id: dict[str, int] = {}
        else:
            sizes_by_id = fetch_image_compressed_sizes(
                pending,
                image_name_fn=lambda row: str(row.get("docker_image") or default_image_name(str(row["instance_id"]), cfg.harness)),
            )
        pending = order_instances_for_pull(pending, sizes_by_id)
        print(f"[bothy-swebench-live] schedule: {format_schedule_summary(pending, sizes_by_id)}", flush=True)
        rate_limiter = _DockerPullRateLimiter()
        with ThreadPoolExecutor(max_workers=cfg.workers) as pool:
            futs = {
                pool.submit(
                    _process_one_instance,
                    inst,
                    cfg,
                    api_key,
                    lock,
                    disk_cond,
                    active_images,
                    disk_gate,
                    estimate_unpacked_bytes(sizes_by_id.get(str(inst["instance_id"]), 0)),
                    pull_sem,
                    repo_locks,
                    preds_records,
                    rate_limiter,
                ): inst["instance_id"]
                for inst in pending
            }
            for fut in as_completed(futs):
                iid = futs[fut]
                try:
                    summary = fut.result()
                except Exception as exc:
                    err_dir = cfg.output_dir / "trajs" / iid
                    err_dir.mkdir(parents=True, exist_ok=True)
                    (err_dir / "runner_error.txt").write_text(f"{type(exc).__name__}: {exc}\n", encoding="utf-8")
                    summary = InstanceRolloutSummary(
                        instance_id=iid, repo="", ok=False, status="RUNNER_ERROR",
                        duration_sec=0.0, tool_calls=0, patch_bytes=0,
                        input_tokens=0, cached_tokens=0, output_tokens=0, error_code=type(exc).__name__,
                    )
                summaries.append(summary)
                _print_progress(len(summaries), len(instances), summary)

    preds_path = cfg.output_dir / "preds.json"
    atomic_write_json(preds_path, build_preds_json(preds_records, cfg.canonical_model))
    if cfg.eval_after_each:
        _collect_official_results(cfg, preds_path, [i["instance_id"] for i in instances])
    metrics = summarize_rollouts(summaries)
    atomic_write_json(cfg.output_dir / "efficiency_summary.json", metrics)
    return metrics


def _print_progress(done: int, total: int, summary: InstanceRolloutSummary) -> None:
    tag = "PASS" if summary.resolved is True else ("FAIL" if summary.resolved is False else summary.status)
    print(
        f"[{done}/{total}] {tag} {summary.instance_id} "
        f"dur={summary.duration_sec:.0f}s patch={summary.patch_bytes}B "
        f"in={summary.input_tokens} cache={summary.cached_tokens} out={summary.output_tokens}",
        flush=True,
    )


def _try_load_completed_summary(
    inst: dict[str, Any],
    cfg: SweBenchLiveConfig,
    preds_records: dict[str, dict[str, Any]],
) -> InstanceRolloutSummary | None:
    iid = str(inst["instance_id"])
    meta_path = cfg.output_dir / "trajs" / iid / "rollout_summary.json"
    eval_report_path = cfg.output_dir / "eval_logs" / iid / "report.json"
    if meta_path.is_file() and iid in preds_records:
        summary = _summary_from_cached(meta_path, eval_report_path, iid=iid)
        if not cfg.eval_after_each or summary.resolved is not None or summary.evaluation_status == "EVAL_TIMEOUT" or summary.patch_bytes == 0:
            return summary
    return None


def _load_existing_records(output_dir: Path) -> dict[str, dict[str, Any]]:
    preds_path = output_dir / "preds.json"
    if not preds_path.is_file():
        return {}
    try:
        data = json.loads(preds_path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, json.JSONDecodeError):
        return {}


def _process_one_instance(
    inst: dict[str, Any],
    cfg: SweBenchLiveConfig,
    api_key: str,
    lock: threading.Lock,
    disk_cond: threading.Condition,
    active_images: dict[str, int],
    disk_gate: DiskBudgetGate,
    est_unpacked_bytes: int,
    pull_sem: threading.Semaphore,
    repo_locks: dict[str, threading.Lock],
    preds_records: dict[str, dict[str, Any]],
    rate_limiter: _DockerPullRateLimiter | None = None,
) -> InstanceRolloutSummary:
    iid = str(inst["instance_id"])
    repo = str(inst.get("repo") or "")
    image = str(inst.get("docker_image") or default_image_name(iid, cfg.harness))
    traj_dir = cfg.output_dir / "trajs" / iid
    meta_path = traj_dir / "rollout_summary.json"
    eval_report_path = cfg.output_dir / "eval_logs" / iid / "report.json"

    cached = _try_load_completed_summary(inst, cfg, preds_records)
    if cached is not None:
        return cached

    with lock:
        repo_lock = repo_locks.setdefault(repo, threading.Lock())
    res_cached = traj_dir / "container_out" / "bothy-result.json"
    acquired_image = False
    try:
        if res_cached.is_file() and iid in preds_records:
            result = json.loads(res_cached.read_text(encoding="utf-8"))
            patch = str((preds_records[iid] or {}).get("model_patch") or "")
            dur_sec = float(result.get("durationMs") or 0) / 1000.0
            _acquire_and_pull_image(
                image, pull_sem, repo_lock, disk_cond, active_images,
                disk_gate=disk_gate, est_unpacked_bytes=est_unpacked_bytes,
                allow_prune=cfg.remove_image_after_eval, rate_limiter=rate_limiter,
            )
            acquired_image = True
            resolved, eval_status = _maybe_evaluate_single(iid=iid, image=image, patch=patch, cfg=cfg, traj_dir=traj_dir, eval_report_path=eval_report_path)
            summary = _build_summary(iid=iid, repo=repo, result=result, patch=patch, dur_sec=dur_sec, resolved=resolved, evaluation_status=eval_status)
            atomic_write_json(meta_path, _summary_to_json(summary))
            return summary

        # STRICT COMPLIANCE: only `problem_statement` and `docker_image` are passed to rollout.
        prompt = build_compliant_prompt(str(inst["problem_statement"]), workspace_dir="/testbed")
        traj_dir.mkdir(parents=True, exist_ok=True)
        _acquire_and_pull_image(
            image, pull_sem, repo_lock, disk_cond, active_images,
            disk_gate=disk_gate, est_unpacked_bytes=est_unpacked_bytes,
            allow_prune=cfg.remove_image_after_eval, rate_limiter=rate_limiter,
        )
        acquired_image = True
        result, patch, dur_sec, attempts = _run_with_retries(iid=iid, image=image, prompt=prompt, cfg=cfg, api_key=api_key, traj_dir=traj_dir)
        _write_rollout_artifacts(iid=iid, cfg=cfg, prompt=prompt, result=result, patch=patch, traj_dir=traj_dir)

        with lock:
            preds_records[iid] = {"model_name_or_path": cfg.canonical_model, "model_patch": patch}
            atomic_write_json(cfg.output_dir / "preds.json", build_preds_json(preds_records, cfg.canonical_model))

        resolved, eval_status = _maybe_evaluate_single(iid=iid, image=image, patch=patch, cfg=cfg, traj_dir=traj_dir, eval_report_path=eval_report_path)
        summary = _build_summary(
            iid=iid, repo=repo, result=result, patch=patch, dur_sec=dur_sec,
            resolved=resolved, evaluation_status=eval_status, attempts=attempts,
        )
        atomic_write_json(meta_path, _summary_to_json(summary))
        return summary
    finally:
        if acquired_image:
            _release_image(
                image=image, iid=iid, harness=cfg.harness, remove=cfg.remove_image_after_eval,
                disk_cond=disk_cond, active_images=active_images,
            )


def _run_with_retries(
    *,
    iid: str,
    image: str,
    prompt: str,
    cfg: SweBenchLiveConfig,
    api_key: str,
    traj_dir: Path,
) -> tuple[dict[str, Any], str, float, list[dict[str, Any]]]:
    last_result: dict[str, Any] = {"ok": False, "status": "FAILED", "turns": []}
    last_patch = ""
    attempts: list[dict[str, Any]] = []
    t0 = time.monotonic()
    for attempt in range(cfg.max_retries + 1):
        at0 = time.monotonic()
        res, patch = _run_single_container_rollout(iid=iid, image=image, prompt=prompt, cfg=cfg, api_key=api_key, traj_dir=traj_dir)
        last_result, last_patch = res, patch
        err_code = _first_error_code(res)
        a_in, a_out, a_cache = extract_token_totals(res)
        attempts.append(
            {
                "attempt": attempt + 1,
                "ok": bool(res.get("ok")),
                "status": str(res.get("status") or "UNKNOWN"),
                "error_code": err_code,
                "duration_sec": round(time.monotonic() - at0, 1),
                "patch_bytes": len(patch.encode("utf-8")),
                "input_tokens": a_in,
                "cached_tokens": a_cache,
                "output_tokens": a_out,
            }
        )
        # Never retry once substantive workspace edits exist or on non-transient errors (preserves Pass@1 integrity).
        if res.get("ok") or patch.strip() or err_code not in _TRANSIENT_ERRORS or attempt >= cfg.max_retries:
            break
        time.sleep(3 * (attempt + 1))
    return last_result, last_patch, time.monotonic() - t0, attempts


def _stop_in_container_agent(cname: str) -> None:
    """Terminate the Bothy JVM inside the container using POSIX /proc scan (works even without pkill)."""
    kill_script = (
        'for sig in TERM KILL; do '
        '  found=0; '
        '  for p in /proc/[0-9]*; do '
        '    pid="${p#/proc/}"; [ "$pid" = "1" ] && continue; '
        '    cmd=$(tr "\\0" " " < "$p/cmdline" 2>/dev/null || true); '
        '    case "$cmd" in *BothyTuiMainKt*|*/opt/bothy/jre/bin/java*|*bothy-harbor*) '
        '      kill -"$sig" "$pid" 2>/dev/null || true; found=1 ;; '
        '    esac; '
        '  done; '
        '  [ "$found" = "0" ] && break; '
        '  sleep 2; '
        'done'
    )
    subprocess.run(["docker", "exec", cname, "sh", "-c", kill_script], timeout=30, capture_output=True, check=False)


def _run_single_container_rollout(
    *,
    iid: str,
    image: str,
    prompt: str,
    cfg: SweBenchLiveConfig,
    api_key: str,
    traj_dir: Path,
) -> tuple[dict[str, Any], str]:
    iid = validate_instance_id(iid)
    cname = f"bothy-swelive-{iid.lower().replace('_', '-').replace('/', '-')[:44]}-{os.getpid()}-{threading.get_ident()}"
    out_dir_host = traj_dir / "container_out"
    out_dir_host.mkdir(parents=True, exist_ok=True)
    # Remove any stale output from an earlier retry attempt before launching.
    (out_dir_host / "bothy-result.json").unlink(missing_ok=True)
    (out_dir_host / "bothy-run.log").unlink(missing_ok=True)
    timed_out = False
    patch = ""
    try:
        subprocess.run(
            [
                "docker", "run", "-d", "--name", cname,
                "--entrypoint", "/bin/sh",
                "-v", f"{cfg.bothy_cache_dir}:/opt/bothy:ro",
                "-v", f"{out_dir_host}:/bothy-out",
                image, "-c", "sleep infinity",
            ],
            check=True, capture_output=True, text=True,
        )
        ws_dir = _detect_workspace_dir(cname)
        _sanitize_git_future_history(cname, ws_dir)
        spec_host = traj_dir / "spec.json"
        spec_host.write_text(
            json.dumps(build_bothy_spec(cfg=cfg, prompt=prompt, workspace_dir=ws_dir), indent=2, ensure_ascii=False),
            encoding="utf-8",
        )
        subprocess.run(["docker", "cp", str(spec_host), f"{cname}:/tmp/bothy-spec.json"], check=True, capture_output=True)
        run_cmd = (
            'if [ -f /opt/miniconda3/etc/profile.d/conda.sh ] && [ -d /opt/miniconda3/envs/testbed ]; then '
            '. /opt/miniconda3/etc/profile.d/conda.sh && conda activate testbed; '
            'fi; '
            '/opt/bothy/bin/bothy-harbor run --spec /tmp/bothy-spec.json '
            '--output /bothy-out/bothy-result.json >/bothy-out/bothy-run.log 2>&1'
        )
        exec_env = dict(os.environ)
        exec_env[cfg.api_key_env] = api_key
        shell_bin = "bash" if cfg.harness == "swebench" else "sh"
        try:
            subprocess.run(
                ["docker", "exec", "-e", cfg.api_key_env, cname, shell_bin, "-c", run_cmd],
                env=exec_env, timeout=cfg.timeout_sec, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False,
            )
        except subprocess.TimeoutExpired:
            timed_out = True
            _stop_in_container_agent(cname)
        diff_proc = subprocess.run(
            ["docker", "exec", cname, "bash", "-lc", _PATCH_CMD],
            timeout=120, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False,
        )
        patch = diff_proc.stdout if diff_proc.returncode == 0 else ""
    finally:
        subprocess.run(["docker", "rm", "-f", cname], capture_output=True, check=False)

    res_path = out_dir_host / "bothy-result.json"
    if res_path.is_file():
        loaded = json.loads(res_path.read_text(encoding="utf-8"))
        if timed_out and loaded.get("ok"):
            loaded["status"] = "TIMEOUT_SALVAGED"
        return loaded, patch
    if timed_out:
        return {"ok": False, "status": "TIMEOUT", "turns": [{"error": {"code": "TIMEOUT", "message": "Rollout timed out."}}]}, patch
    return {"ok": False, "status": "NO_RESULT", "turns": []}, patch


def _detect_workspace_dir(cname: str) -> str:
    cmd = (
        "cd /testbed 2>/dev/null || exit 0; "
        '[ -d .git ] || { g=$(find . -maxdepth 2 -mindepth 2 -type d -name .git -print -quit); '
        '[ -n "$g" ] && cd "${g%/.git}"; }; pwd'
    )
    proc = subprocess.run(["docker", "exec", cname, "sh", "-c", cmd], capture_output=True, text=True, check=False)
    lines = [ln.strip() for ln in (proc.stdout or "").splitlines() if ln.strip()]
    return lines[-1] if lines else "/testbed"


def _sanitize_git_future_history(cname: str, ws_dir: str) -> None:
    """Ensure zero future commits, tags, remotes, or reflogs are reachable inside rollout container."""
    cmd = (
        f"cd {ws_dir} && [ -d .git ] && "
        "git checkout --detach HEAD --quiet && "
        "for r in $(git for-each-ref --format='%(refname)'); do git update-ref -d \"$r\" 2>/dev/null || true; done && "
        "for rm in $(git remote); do git remote remove \"$rm\" 2>/dev/null || true; done && "
        "rm -rf .git/logs .git/refs/remotes .git/refs/tags .git/refs/stash .git/FETCH_HEAD .git/ORIG_HEAD && "
        "git gc --prune=now --quiet || true"
    )
    subprocess.run(["docker", "exec", cname, "sh", "-c", cmd], timeout=120, capture_output=True, text=True, check=False)


def _write_rollout_artifacts(
    *,
    iid: str,
    cfg: SweBenchLiveConfig,
    prompt: str,
    result: dict[str, Any],
    patch: str,
    traj_dir: Path,
) -> None:
    if isinstance(result.get("metrics"), dict):
        atomic_write_json(traj_dir / "metrics-export.v1.json", result["metrics"])
    traj_txt = render_trajectory_text(
        instance_id=iid,
        model_name=cfg.canonical_model,
        reasoning_effort=cfg.reasoning_effort,
        prompt=prompt,
        result=result,
        patch=patch,
    )
    (traj_dir / "trajectory.txt").write_text(traj_txt, encoding="utf-8")
    atomic_write_json(
        traj_dir / "trajectory.json",
        build_trajectory_json(
            instance_id=iid,
            model_name=cfg.canonical_model,
            reasoning_effort=cfg.reasoning_effort,
            prompt=prompt,
            result=result,
            patch=patch,
        ),
    )
    (traj_dir / "patch.diff").write_text(patch, encoding="utf-8")


def _maybe_evaluate_single(
    *,
    iid: str,
    image: str,
    patch: str,
    cfg: SweBenchLiveConfig,
    traj_dir: Path,
    eval_report_path: Path,
) -> tuple[bool | None, str]:
    if not cfg.eval_after_each:
        return None, "NOT_EVALUATED"
    if not patch.strip():
        return False, "SKIPPED_EMPTY"
    if cfg.harness == "swebench":
        return _evaluate_single_official_swebench(iid=iid, patch=patch, cfg=cfg, traj_dir=traj_dir, eval_report_path=eval_report_path)
    single_pred = traj_dir / "pred_single.json"
    atomic_write_json(single_pred, {iid: {"model_name_or_path": cfg.canonical_model, "model_patch": patch}})
    eval_out = cfg.output_dir / "eval_logs"
    cmd = [
        str(cfg.eval_python), "-m", "evaluation.evaluation",
        "--dataset", cfg.dataset, "--split", cfg.split,
        "--platform", "linux",
        "--patch_dir", str(single_pred),
        "--instance_ids", iid,
        "--output_dir", str(eval_out),
        "--workers", "1", "--overwrite", "0",
    ]
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(cfg.swebench_repo_dir),
            timeout=cfg.eval_timeout_sec,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
    except subprocess.TimeoutExpired:
        _cleanup_eval_containers_for(iid)
        return None, "EVAL_TIMEOUT"
    resolved = _read_resolved(eval_report_path, iid=iid)
    if resolved is None and (proc.returncode != 0 or proc.stderr):
        (traj_dir / "eval_error.txt").write_text(
            f"returncode={proc.returncode}\nSTDOUT:\n{(proc.stdout or '')[-4000:]}\nSTDERR:\n{(proc.stderr or '')[-4000:]}\n",
            encoding="utf-8",
        )
    return resolved, ("OK" if resolved is not None else "MISSING")


def _evaluate_single_official_swebench(
    *,
    iid: str,
    patch: str,
    cfg: SweBenchLiveConfig,
    traj_dir: Path,
    eval_report_path: Path,
) -> tuple[bool | None, str]:
    """Run official `swebench.harness.run_evaluation` for one instance with isolated run_id."""
    single_pred = traj_dir / "pred_single.json"
    atomic_write_json(
        single_pred,
        [{"instance_id": iid, "model_name_or_path": cfg.canonical_model, "model_patch": patch}],
    )
    eval_out = cfg.output_dir / "eval_logs"
    eval_out.mkdir(parents=True, exist_ok=True)
    reports_dir = eval_out / "_run_reports"
    reports_dir.mkdir(parents=True, exist_ok=True)
    run_id = f"bothy-{iid.lower().replace('_', '-').replace('/', '-')}"
    cmd = [
        str(cfg.eval_python), "-m", "swebench.harness.run_evaluation",
        "--dataset_name", cfg.dataset,
        "--split", cfg.split,
        "--predictions_path", str(single_pred),
        "--instance_ids", iid,
        "--max_workers", "1",
        "--timeout", str(cfg.eval_timeout_sec),
        "--run_id", run_id,
        "--report_dir", str(reports_dir),
    ]
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(eval_out),
            timeout=cfg.eval_timeout_sec + 180,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
    except subprocess.TimeoutExpired:
        _cleanup_eval_containers_for(iid)
        return None, "EVAL_TIMEOUT"

    sanitized_model = cfg.canonical_model.replace("/", "__")
    src_dir = eval_out / "logs" / "run_evaluation" / run_id / sanitized_model / iid
    dst_dir = eval_report_path.parent
    dst_dir.mkdir(parents=True, exist_ok=True)
    for fname in ("report.json", "test_output.txt", "run_instance.log", "eval.sh", "patch.diff"):
        src_file = src_dir / fname
        if src_file.is_file():
            shutil.copyfile(src_file, dst_dir / fname)

    resolved = _read_resolved(eval_report_path, iid=iid)
    if resolved is None and (proc.returncode != 0 or proc.stderr or proc.stdout):
        (traj_dir / "eval_error.txt").write_text(
            f"returncode={proc.returncode}\nSTDOUT:\n{(proc.stdout or '')[-4000:]}\nSTDERR:\n{(proc.stderr or '')[-4000:]}\n",
            encoding="utf-8",
        )
    return resolved, ("OK" if resolved is not None else "MISSING")


def _cleanup_eval_containers_for(iid: str) -> None:
    for prefix in (f"git-launch-{iid}", f"sweb.eval.{iid.lower()}"):
        proc = subprocess.run(
            ["docker", "ps", "-aq", "--filter", f"name={prefix}"],
            capture_output=True, text=True, check=False,
        )
        cids = [c.strip() for c in (proc.stdout or "").splitlines() if c.strip()]
        if cids:
            subprocess.run(["docker", "rm", "-f", *cids], capture_output=True, check=False)


def _collect_official_results(cfg: SweBenchLiveConfig, preds_path: Path, instance_ids: list[str]) -> None:
    eval_out = cfg.output_dir / "eval_logs"
    if cfg.harness == "swebench":
        resolved_ids: list[str] = []
        unresolved_ids: list[str] = []
        empty_patch_ids: list[str] = []
        error_ids: list[str] = []
        preds_data = _load_existing_records(cfg.output_dir)
        for iid in instance_ids:
            patch = str((preds_data.get(iid) or {}).get("model_patch") or "")
            if not patch.strip():
                empty_patch_ids.append(iid)
                continue
            verdict = _read_resolved(eval_out / iid / "report.json", iid=iid)
            if verdict is True:
                resolved_ids.append(iid)
            elif verdict is False:
                unresolved_ids.append(iid)
            else:
                error_ids.append(iid)
        atomic_write_json(
            cfg.output_dir / "results.json",
            {
                "total_instances": len(instance_ids),
                "submitted_instances": len(instance_ids),
                "completed_instances": len(resolved_ids) + len(unresolved_ids),
                "resolved_instances": len(resolved_ids),
                "unresolved_instances": len(unresolved_ids),
                "empty_patch_instances": len(empty_patch_ids),
                "error_instances": len(error_ids),
                "resolved_ids": sorted(resolved_ids),
                "unresolved_ids": sorted(unresolved_ids),
                "empty_patch_ids": sorted(empty_patch_ids),
                "error_ids": sorted(error_ids),
            },
        )
        return
    cmd = [
        str(cfg.eval_python), "-m", "evaluation.evaluation",
        "--dataset", cfg.dataset, "--split", cfg.split,
        "--platform", "linux",
        "--patch_dir", str(preds_path),
        "--output_dir", str(eval_out),
        "--workers", "1", "--overwrite", "0", "--collect-only",
    ]
    if cfg.limit is not None or cfg.instance_ids is not None or cfg.manifest_path is not None:
        cmd.extend(["--instance_ids", *instance_ids])
    subprocess.run(cmd, cwd=str(cfg.swebench_repo_dir), check=False)
    src = eval_out / "results.json"
    if src.is_file():
        (cfg.output_dir / "results.json").write_text(src.read_text(encoding="utf-8"), encoding="utf-8")


def _disk_thresholds_bytes(total_bytes: int) -> tuple[int, int]:
    """Return (prune_threshold_bytes, wait_threshold_bytes) scaled safely to root volume size."""
    gib = 1024**3
    if total_bytes >= 250 * gib:
        return 200 * gib, 30 * gib
    return 25 * gib, 18 * gib


def _is_image_protected(repo: str, tag: str, digest: str, img_id: str, protected: set[str]) -> bool:
    candidates = {img_id, repo}
    if tag and tag != "<none>":
        candidates.add(f"{repo}:{tag}")
    if digest and digest != "<none>":
        candidates.add(f"{repo}@{digest}")
    for ref in protected:
        if ref in candidates:
            return True
        if "@" in ref and ref.split("@", 1)[0] == repo:
            return True
        if ":" in ref and ref.split(":", 1)[0] == repo:
            return True
    return False


def _prune_inactive_swebench_images(protected: set[str], disk_cond: threading.Condition, active_images: dict[str, int]) -> None:
    """Remove only non-active SWE-bench image tags atomically against `active_images`."""
    proc = subprocess.run(
        ["docker", "images", "--no-trunc", "--digests", "--format", "{{.Repository}}\t{{.Tag}}\t{{.Digest}}\t{{.ID}}"],
        capture_output=True, text=True, check=False,
    )
    if proc.returncode != 0:
        return
    for line in (proc.stdout or "").splitlines():
        parts = line.split("\t")
        if len(parts) != 4:
            continue
        repo, tag, digest, img_id = parts
        if not repo.startswith(("starryzhang/sweb.eval.", "swebench/sweb.eval.")):
            continue
        target_ref = f"{repo}:{tag}" if tag and tag != "<none>" else (f"{repo}@{digest}" if digest and digest != "<none>" else img_id)
        with disk_cond:
            live_protected = protected | set(active_images.keys())
            if _is_image_protected(repo, tag, digest, img_id, live_protected):
                continue
            subprocess.run(["docker", "rmi", "-f", target_ref], capture_output=True, check=False)


def _is_docker_rate_limit_error(err: str) -> bool:
    low = err.lower()
    return "429" in low or "too many requests" in low or "toomanyrequests" in low


def _probe_docker_hub_remaining(image: str, timeout_sec: float = 10.0) -> int | None:
    """Zero-quota HEAD check against Docker Hub registry for `ratelimit-remaining`."""
    no_digest = image.split("@", 1)[0]
    repo = no_digest.rsplit(":", 1)[0] if ":" in no_digest.rsplit("/", 1)[-1] else no_digest
    try:
        tok_url = f"https://auth.docker.io/token?service=registry.docker.io&scope=repository:{repo}:pull"
        with urllib.request.urlopen(urllib.request.Request(tok_url), timeout=timeout_sec) as resp:
            token = json.loads(resp.read())["token"]
        req = urllib.request.Request(
            f"https://registry-1.docker.io/v2/{repo}/manifests/latest",
            method="HEAD",
            headers={
                "Authorization": f"Bearer {token}",
                "Accept": "application/vnd.docker.distribution.manifest.v2+json",
            },
        )
        with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
            hdr = resp.headers.get("ratelimit-remaining") or ""
            if hdr:
                return int(hdr.split(";", 1)[0].strip())
    except Exception:
        return None
    return None


class _DockerPullRateLimiter:
    """Coordinates shared backoff across workers when Docker Hub returns HTTP 429."""

    def __init__(self, cooldown_sec: float = 60.0) -> None:
        self._lock = threading.Lock()
        self._cooldown_sec = cooldown_sec
        self._cooldown_until = 0.0
        self._last_log_at = 0.0

    def wait_if_cooling_down(self, image: str) -> None:
        while True:
            with self._lock:
                remaining_wait = self._cooldown_until - time.monotonic()
            if remaining_wait <= 0:
                return
            time.sleep(min(remaining_wait, 15.0))
            with self._lock:
                if time.monotonic() >= self._cooldown_until:
                    rem = _probe_docker_hub_remaining(image)
                    if rem is not None and rem <= 0:
                        now = time.monotonic()
                        self._cooldown_until = now + self._cooldown_sec
                        if now - self._last_log_at >= 55.0:
                            self._last_log_at = now
                            print(
                                f"[bothy-swebench-live] docker hub quota still 0; waiting another {int(self._cooldown_sec)}s...",
                                flush=True,
                            )
                        continue
                    return

    def note_rate_limited(self, image: str) -> None:
        now = time.monotonic()
        with self._lock:
            self._cooldown_until = max(self._cooldown_until, now + self._cooldown_sec)
            if now - self._last_log_at >= 55.0:
                self._last_log_at = now
                print(
                    f"[bothy-swebench-live] docker hub 429 rate-limited on {image}; cooling down {int(self._cooldown_sec)}s...",
                    flush=True,
                )


def _acquire_and_pull_image(
    image: str,
    pull_sem: threading.Semaphore,
    repo_lock: threading.Lock,
    disk_cond: threading.Condition,
    active_images: dict[str, int],
    *,
    disk_gate: DiskBudgetGate | None = None,
    est_unpacked_bytes: int = 4 * 1024**3,
    allow_prune: bool = True,
    retries: int = 3,
    rate_limiter: _DockerPullRateLimiter | None = None,
    max_rate_limit_waits: int = 90,
) -> None:
    gate = disk_gate or DiskBudgetGate(disk_cond=disk_cond, active_images=active_images)
    limiter = rate_limiter or _DockerPullRateLimiter()
    with repo_lock:
        with disk_cond:
            inspect = subprocess.run(["docker", "image", "inspect", image], capture_output=True, check=False)
            if inspect.returncode == 0:
                active_images[image] = active_images.get(image, 0) + 1
                return
        non_rl_failures = 0
        rl_waits = 0
        last_err = ""
        while True:
            limiter.wait_if_cooling_down(image)
            rate_limited = False
            with pull_sem:
                gate.reserve_for_pull(
                    image,
                    est_unpacked_bytes,
                    allow_prune=allow_prune,
                    prune_fn=lambda protected: _prune_inactive_swebench_images(protected, disk_cond, active_images),
                )
                try:
                    try:
                        proc = subprocess.run(
                            ["docker", "pull", image],
                            timeout=1200, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False,
                        )
                        if proc.returncode == 0:
                            return
                        last_err = (proc.stderr or proc.stdout or "").strip()
                    except subprocess.TimeoutExpired:
                        last_err = "docker pull timed out after 1200s"
                    rate_limited = _is_docker_rate_limit_error(last_err)
                    _release_image(image=image, iid="", remove=False, disk_cond=disk_cond, active_images=active_images)
                except Exception:
                    _release_image(image=image, iid="", remove=False, disk_cond=disk_cond, active_images=active_images)
                    raise
                finally:
                    gate.mark_pull_finished(image)

            if rate_limited:
                rl_waits += 1
                if rl_waits > max_rate_limit_waits:
                    raise RuntimeError(f"docker pull rate-limited after {rl_waits} waits for {image}: {last_err}")
                limiter.note_rate_limited(image)
                continue
            non_rl_failures += 1
            if non_rl_failures >= retries:
                raise RuntimeError(f"docker pull failed for {image}: {last_err}")
            time.sleep(3 * non_rl_failures)


def _release_image(
    *,
    image: str,
    iid: str,
    remove: bool,
    disk_cond: threading.Condition,
    active_images: dict[str, int],
    harness: str = "swebench-live",
) -> None:
    with disk_cond:
        remaining = active_images.get(image, 1) - 1
        if remaining <= 0:
            active_images.pop(image, None)
            if remove:
                subprocess.run(["docker", "rmi", "-f", image], capture_output=True, check=False)
                if iid:
                    fallback = default_image_name(iid, harness)
                    if fallback != image:
                        subprocess.run(["docker", "rmi", "-f", fallback], capture_output=True, check=False)
        else:
            active_images[image] = remaining
        disk_cond.notify_all()


def _first_error_code(result: dict[str, Any]) -> str | None:
    for turn in result.get("turns") or []:
        if isinstance(turn, dict):
            err = turn.get("error")
            if isinstance(err, dict) and err.get("code"):
                return str(err["code"])
    return None


def _read_resolved(report_path: Path, iid: str | None = None) -> bool | None:
    if not report_path.is_file():
        return None
    try:
        data = json.loads(report_path.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            return None
        val = data.get("resolved")
        if val is None and iid and isinstance(data.get(iid), dict):
            val = data[iid].get("resolved")
        return bool(val) if val is not None else None
    except (OSError, json.JSONDecodeError):
        return None


def _build_summary(
    *,
    iid: str,
    repo: str,
    result: dict[str, Any],
    patch: str,
    dur_sec: float,
    resolved: bool | None,
    evaluation_status: str = "OK",
    attempts: list[dict[str, Any]] | None = None,
) -> InstanceRolloutSummary:
    attempt_tuple = tuple(attempts or ())
    if attempt_tuple:
        inp = sum(int(a.get("input_tokens") or 0) for a in attempt_tuple)
        cache = sum(int(a.get("cached_tokens") or 0) for a in attempt_tuple)
        out = sum(int(a.get("output_tokens") or 0) for a in attempt_tuple)
    else:
        inp, out, cache = extract_token_totals(result)
    tools = sum(int(t.get("toolCallCount") or 0) for t in (result.get("turns") or []) if isinstance(t, dict))
    return InstanceRolloutSummary(
        instance_id=iid,
        repo=repo,
        ok=bool(result.get("ok")),
        status=str(result.get("status") or "UNKNOWN"),
        duration_sec=round(dur_sec, 1),
        tool_calls=tools,
        patch_bytes=len(patch.encode("utf-8")),
        input_tokens=inp,
        cached_tokens=cache,
        output_tokens=out,
        error_code=_first_error_code(result),
        resolved=resolved,
        evaluation_status=evaluation_status,
        attempt_count=max(1, len(attempt_tuple)),
        attempts=attempt_tuple,
    )


def _summary_to_json(summary: InstanceRolloutSummary) -> dict[str, Any]:
    out = dict(summary.__dict__)
    out["attempts"] = list(summary.attempts)
    return out


def _summary_from_cached(meta_path: Path, eval_report_path: Path, iid: str | None = None) -> InstanceRolloutSummary:
    raw = json.loads(meta_path.read_text(encoding="utf-8"))
    resolved = _read_resolved(eval_report_path, iid=iid or str(raw.get("instance_id") or ""))
    if resolved is not None:
        raw["resolved"] = resolved
        raw.setdefault("evaluation_status", "OK")
    if isinstance(raw.get("attempts"), list):
        raw["attempts"] = tuple(raw["attempts"])
    valid_keys = {f.name for f in fields(InstanceRolloutSummary)}
    filtered = {k: v for k, v in raw.items() if k in valid_keys}
    return InstanceRolloutSummary(**filtered)
