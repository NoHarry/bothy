"""Standalone no-patch container health check for SWE-bench-Live manifests."""

from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import threading
import time
from typing import Any

from .artifacts import atomic_write_json
from .manifest import load_manifest, select_instances_from_manifest
from .runner import default_image_name


@dataclass(frozen=True)
class InstanceHealthResult:
    instance_id: str
    repo: str
    image: str
    healthy: bool
    reason: str
    elapsed_sec: float
    test_patch_applied: bool
    rebuild_exit_code: int | None = None
    test_exit_code: int | None = None
    network_error_detected: bool = False


_NET_ERROR_MARKERS = (
    "Temporary failure in name resolution",
    "NameResolutionError",
    "Failed to establish a new connection",
    "ConnectionRefusedError",
    "Read timed out",
    "403 Client Error",
    "404 Client Error",
    "403 Forbidden",
    "404 Not Found",
    "HTTPError",
    "Ratelimit",
    "DuckDuckGoSearchException",
    "InvalidToken",
    "URLError",
    "ConnectionError",
)

_COLLECTION_OR_ENV_CRASH_MARKERS = (
    "ERROR collecting ",
    "Interrupted: ",
    "INTERNALERROR>",
    "ModuleNotFoundError:",
    "ImportError while importing test module",
    "command not found",
    "No module named pytest",
)

_PYTEST_SUMMARY_RE = re.compile(r"\b(\d+)\s+failed\b|\b(\d+)\s+passed\b")


def detect_network_error(text: str) -> bool:
    return any(marker in text for marker in _NET_ERROR_MARKERS)


def detect_env_or_collection_crash(exit_code: int, text: str) -> str | None:
    if exit_code in (126, 127):
        return f"missing_or_unexecutable_test_runner_exit_{exit_code}"
    if exit_code in (2, 3, 4):
        return f"test_runner_collection_or_usage_error_exit_{exit_code}"
    for marker in _COLLECTION_OR_ENV_CRASH_MARKERS:
        if marker in text:
            return f"env_or_collection_crash({marker.strip()})"
    return None


def _run_health_single(
    inst: dict[str, Any],
    *,
    timeout_sec: int,
    remove_image: bool,
) -> InstanceHealthResult:
    iid = str(inst["instance_id"])
    repo = str(inst.get("repo") or "")
    image = str(inst.get("docker_image") or default_image_name(iid))
    test_patch = str(inst.get("test_patch") or "")
    rebuild_cmds = [str(c) for c in (inst.get("rebuild_cmds") or []) if str(c).strip()]
    test_cmds = [str(c) for c in (inst.get("test_cmds") or []) if str(c).strip()]

    t0 = time.monotonic()
    if not test_cmds:
        return InstanceHealthResult(iid, repo, image, False, "missing_test_cmds", 0.0, False)

    cname = f"bothy-health-{iid.lower().replace('_', '-').replace('/', '-')[:40]}-{os.getpid()}-{threading.get_ident()}"
    pulled = False
    try:
        inspect = subprocess.run(["docker", "image", "inspect", image], capture_output=True, check=False)
        if inspect.returncode != 0:
            pull = subprocess.run(["docker", "pull", image], timeout=600, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False)
            if pull.returncode != 0:
                return InstanceHealthResult(iid, repo, image, False, f"docker_pull_failed: {(pull.stderr or pull.stdout).strip()[:200]}", round(time.monotonic() - t0, 1), False)
            pulled = True

        subprocess.run(
            ["docker", "run", "-d", "--name", cname, "--entrypoint", "/bin/sh", image, "-c", "sleep infinity"],
            check=True, capture_output=True, text=True,
        )
        ws_proc = subprocess.run(
            ["docker", "exec", cname, "sh", "-c", "cd /testbed && ([ -d .git ] || { g=$(find . -maxdepth 2 -mindepth 2 -type d -name .git -print -quit); [ -n \"$g\" ] && cd \"${g%/.git}\"; }); pwd"],
            capture_output=True, text=True, check=False,
        )
        ws_dir = ([ln.strip() for ln in (ws_proc.stdout or "").splitlines() if ln.strip()] or ["/testbed"])[-1]

        patch_applied = True
        if test_patch.strip():
            with tempfile.NamedTemporaryFile("w", encoding="utf-8", suffix=".diff", delete=False) as tmp:
                tmp.write(test_patch)
                tmp_path = Path(tmp.name)
            try:
                subprocess.run(["docker", "cp", str(tmp_path), f"{cname}:/tmp/health_test.patch"], check=True, capture_output=True)
            finally:
                tmp_path.unlink(missing_ok=True)
            ap = subprocess.run(
                ["docker", "exec", cname, "sh", "-c", f"cd {ws_dir} && (git apply -v /tmp/health_test.patch || patch --batch --fuzz=5 -p1 -i /tmp/health_test.patch)"],
                timeout=120, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False,
            )
            if ap.returncode != 0:
                return InstanceHealthResult(iid, repo, image, False, f"test_patch_apply_failed: {(ap.stderr or ap.stdout).strip()[:200]}", round(time.monotonic() - t0, 1), False)

        rebuild_rc: int | None = None
        if rebuild_cmds:
            rb = subprocess.run(
                ["docker", "exec", cname, "bash", "-lc", f"cd {ws_dir} && " + " && ".join(rebuild_cmds)],
                timeout=timeout_sec, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False,
            )
            rebuild_rc = rb.returncode
            if rb.returncode != 0:
                out_all = (rb.stdout or "") + "\n" + (rb.stderr or "")
                return InstanceHealthResult(
                    iid, repo, image, False, f"rebuild_failed_exit_{rb.returncode}",
                    round(time.monotonic() - t0, 1), patch_applied, rebuild_rc, None, detect_network_error(out_all),
                )

        tst = subprocess.run(
            ["docker", "exec", cname, "bash", "-lc", f"cd {ws_dir} && " + " ; ".join(test_cmds)],
            timeout=timeout_sec, capture_output=True, text=True, encoding="utf-8", errors="replace", check=False,
        )
        combined = (tst.stdout or "") + "\n" + (tst.stderr or "")
        net_err = detect_network_error(combined)
        if net_err:
            return InstanceHealthResult(iid, repo, image, False, "network_or_external_service_error_in_base_tests", round(time.monotonic() - t0, 1), patch_applied, rebuild_rc, tst.returncode, True)
        crash_reason = detect_env_or_collection_crash(tst.returncode, combined)
        if crash_reason is not None:
            return InstanceHealthResult(iid, repo, image, False, crash_reason, round(time.monotonic() - t0, 1), patch_applied, rebuild_rc, tst.returncode, False)
        if tst.returncode == 0:
            return InstanceHealthResult(iid, repo, image, False, "unexpected_zero_exit_without_fix_patch", round(time.monotonic() - t0, 1), patch_applied, rebuild_rc, tst.returncode, False)
        if "pytest" in " ".join(test_cmds) and not _PYTEST_SUMMARY_RE.search(combined):
            return InstanceHealthResult(iid, repo, image, False, "pytest_did_not_produce_test_summary", round(time.monotonic() - t0, 1), patch_applied, rebuild_rc, tst.returncode, False)
        return InstanceHealthResult(iid, repo, image, True, "ok_fails_as_expected_without_fix", round(time.monotonic() - t0, 1), patch_applied, rebuild_rc, tst.returncode, False)
    except subprocess.TimeoutExpired:
        return InstanceHealthResult(iid, repo, image, False, f"health_timeout_{timeout_sec}s", round(time.monotonic() - t0, 1), False)
    finally:
        subprocess.run(["docker", "rm", "-f", cname], capture_output=True, check=False)
        if remove_image and pulled:
            subprocess.run(["docker", "rmi", "-f", image], capture_output=True, check=False)


def run_manifest_health_check(
    *,
    manifest_path: Path,
    output_path: Path,
    workers: int = 2,
    timeout_sec: int = 300,
    remove_images: bool = False,
) -> dict[str, Any]:
    """Run standalone no-patch pre-fix health check across every instance in a manifest."""
    manifest = load_manifest(manifest_path)
    from datasets import load_dataset

    ds = load_dataset(manifest.dataset, split=manifest.split)
    selected = select_instances_from_manifest([dict(r) for r in ds], manifest)
    results: list[InstanceHealthResult] = []
    with ThreadPoolExecutor(max_workers=max(1, workers)) as pool:
        futs = {
            pool.submit(_run_health_single, inst, timeout_sec=timeout_sec, remove_image=remove_images): inst["instance_id"]
            for inst in selected
        }
        for fut in as_completed(futs):
            results.append(fut.result())

    by_id = {r.instance_id: r for r in results}
    ordered = [by_id[iid] for iid in manifest.instance_ids if iid in by_id]
    unhealthy = [r.instance_id for r in ordered if not r.healthy]
    report = {
        "schema_version": 1,
        "created_at_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "manifest_name": manifest.name,
        "manifest_sha256": manifest.manifest_sha256,
        "total": len(ordered),
        "healthy": len(ordered) - len(unhealthy),
        "unhealthy": len(unhealthy),
        "unhealthy_instance_ids": unhealthy,
        "results": [asdict(r) for r in ordered],
    }
    atomic_write_json(output_path, report)
    return report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Standalone no-patch container health checker for manifests.")
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--timeout-sec", type=int, default=300)
    parser.add_argument("--remove-images", action="store_true")
    args = parser.parse_args(argv)
    report = run_manifest_health_check(
        manifest_path=args.manifest,
        output_path=args.output,
        workers=args.workers,
        timeout_sec=args.timeout_sec,
        remove_images=args.remove_images,
    )
    print(json.dumps({k: v for k, v in report.items() if k != "results"}, indent=2))
    return 0 if report["unhealthy"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
