"""Unit tests for neutral SWE-bench-Live manifests, fingerprinting, observations, health check, and A/B comparator."""

from __future__ import annotations

import json
from pathlib import Path
from types import SimpleNamespace
import pytest

from bothy_bench.swebench_live.artifacts import atomic_write_json
from bothy_bench.swebench_live.compare import compare_runs, exact_mcnemar_p_value, paired_bootstrap_ci
from bothy_bench.swebench_live.fingerprint import (
    build_run_fingerprint,
    fingerprints_compatible_for_resume,
    hash_deployed_jars,
)
from bothy_bench.swebench_live.health import _run_health_single
from bothy_bench.swebench_live.manifest import (
    build_neutral_manifests_from_baseline,
    load_manifest,
    select_instances_from_manifest,
)
from bothy_bench.swebench_live.observations import load_task_observation, parse_trajectory_steps
from bothy_bench.swebench_live.runner import (
    SweBenchLiveConfig,
    _prepare_output_dir_and_fingerprint,
    run_swebench_live,
)


def _write_fake_task(
    run_dir: Path,
    iid: str,
    repo: str,
    *,
    resolved: bool | None,
    eval_status: str = "OK",
    f2p_ok: list[str] | None = None,
    f2p_fail: list[str] | None = None,
    p2p_ok: list[str] | None = None,
    p2p_fail: list[str] | None = None,
    grep_budget_fail: bool = False,
    used_alias: bool = False,
    schema_err: bool = False,
    loop_notices: int = 1,
    completion_challenges: int | None = None,
    cost_scale: int = 1,
) -> None:
    traj_dir = run_dir / "trajs" / iid
    traj_dir.mkdir(parents=True, exist_ok=True)
    atomic_write_json(
        traj_dir / "rollout_summary.json",
        {
            "instance_id": iid,
            "repo": repo,
            "ok": True,
            "status": "COMPLETED",
            "duration_sec": 30.0 * cost_scale,
            "tool_calls": 4,
            "patch_bytes": 120,
            "input_tokens": 100_000 * cost_scale,
            "cached_tokens": 95_000 * cost_scale,
            "output_tokens": 2_000 * cost_scale,
            "error_code": None,
            "resolved": resolved,
            "evaluation_status": eval_status,
        },
    )
    metrics_payload = {
        "modelCalls": 3,
        "compactionCalls": 0,
        "loopNotices": loop_notices,
        "tokens": {"peakInputTokens": 45_000 * cost_scale},
        "rounds": [
            {"round": 1, "inputTokens": 20_000, "compacted": False},
            {"round": 2, "inputTokens": 30_000, "compacted": False},
            {"round": 3, "inputTokens": 45_000 * cost_scale, "compacted": False},
        ],
    }
    if completion_challenges is not None:
        metrics_payload["completionChallenges"] = completion_challenges
        metrics_payload["budgetLowNotices"] = 0
    atomic_write_json(traj_dir / "metrics-export.v1.json", metrics_payload)

    traj_lines = [
        "=== BOTHY SWE-BENCH-LIVE TRAJECTORY ===",
        "--- TURN 1 (status=COMPLETED, tools=3) ---",
        "[Step 1] TOOL grep (COMPLETED)",
        'ARGS: {"pattern":"foo"}',
        '{"ok":false,"code":"SEARCH_BUDGET_EXCEEDED"}' if grep_budget_fail else '{"ok":true,"matches":[]}',
        "[Step 2] TOOL exec_command (COMPLETED)",
        'ARGS: {"cmd":"pytest"}' if used_alias else 'ARGS: {"command":"pytest"}',
        '{"ok":false,"code":"INVALID_ARGUMENT"}' if schema_err else '{"ok":true,"exit_code":0}',
        "[Step 3] TOOL read_file (COMPLETED)",
        'ARGS: {"path":"a.py"}',
        '{"_truncated":true,"originalChars":20000,"ok":true,"preview":"..."}',
        "--- EXTRACTED GIT DIFF ---",
        "diff --git a/a.py b/a.py",
    ]
    (traj_dir / "trajectory.txt").write_text("\n".join(traj_lines) + "\n", encoding="utf-8")

    if eval_status == "OK":
        eval_dir = run_dir / "eval_logs" / iid
        eval_dir.mkdir(parents=True, exist_ok=True)
        atomic_write_json(
            eval_dir / "report.json",
            {
                "instance_id": iid,
                "resolved": bool(resolved),
                "FAIL_TO_PASS": {
                    "success": f2p_ok if f2p_ok is not None else (["t_f2p"] if resolved else []),
                    "failure": f2p_fail if f2p_fail is not None else ([] if resolved else ["t_f2p"]),
                },
                "PASS_TO_PASS": {
                    "success": p2p_ok if p2p_ok is not None else ["t_p2p_1", "t_p2p_2"],
                    "failure": p2p_fail if p2p_fail is not None else [],
                },
            },
        )


def test_manifest_validation_order_and_neutral_repo_disjoint_builder(tmp_path: Path) -> None:
    baseline = tmp_path / "baseline"
    for r_idx in range(10):
        repo = f"org/repo{r_idx}"
        for t_idx in range(2):
            iid = f"org__repo{r_idx}-{t_idx + 1}"
            _write_fake_task(baseline, iid, repo, resolved=(r_idx % 2 == 0))

    written = build_neutral_manifests_from_baseline(
        baseline_dir=baseline,
        out_dir=tmp_path / "manifests",
        dev_size=6,
        holdout_size=8,
        max_per_repo=2,
        seed=42,
    )
    dev_m = load_manifest(written["dev6.v1"])
    hold_m = load_manifest(written["holdout8.v1"])
    assert len(dev_m.instance_ids) == 6
    assert len(hold_m.instance_ids) == 8
    dev_repos = set((dev_m.metadata or {}).get("repos") or [])
    hold_repos = set((hold_m.metadata or {}).get("repos") or [])
    assert dev_repos.isdisjoint(hold_repos)

    # Exact manifest order preservation
    rows = [{"instance_id": iid} for iid in reversed(dev_m.instance_ids)]
    ordered = select_instances_from_manifest(rows, dev_m)
    assert [r["instance_id"] for r in ordered] == list(dev_m.instance_ids)

    # Duplicate ID rejected
    bad = tmp_path / "bad.json"
    atomic_write_json(bad, {"schema_version": 1, "name": "bad", "dataset": "d", "split": "lite", "instance_ids": ["a", "a"]})
    with pytest.raises(ValueError, match="duplicate"):
        load_manifest(bad)


def test_fingerprint_jar_hashing_and_resume_guard(tmp_path: Path) -> None:
    cache_dir = tmp_path / "cache"
    lib_dir = cache_dir / "lib"
    lib_dir.mkdir(parents=True)
    (lib_dir / "agent-runtime-1.0.0.jar").write_bytes(b"jar-v1")
    (lib_dir / "bothy-desktop-server.jar").write_bytes(b"srv-v1")
    jars = hash_deployed_jars(cache_dir)
    assert set(jars.keys()) == {"agent-runtime-1.0.0.jar", "bothy-desktop-server.jar"}

    fp1 = build_run_fingerprint(
        bothy_repo_dir=tmp_path, runtime_repo_dir=None, swebench_repo_dir=tmp_path,
        bothy_cache_dir=cache_dir, dataset="d", split="lite", manifest_name="dev", manifest_sha256="abc",
        instance_ids=["a", "b"], protocol="anthropic", api="anthropic-messages",
        model="m", canonical_model="M", reasoning_effort="max", workers=4, timeout_sec=1500, eval_timeout_sec=1200, max_retries=2,
    )
    fp2 = dict(fp1)
    fp2["workers"] = 8
    ok, mismatches = fingerprints_compatible_for_resume(fp1, fp2)
    assert ok and not mismatches

    (lib_dir / "agent-runtime-1.0.0.jar").write_bytes(b"jar-v2")
    fp3 = build_run_fingerprint(
        bothy_repo_dir=tmp_path, runtime_repo_dir=None, swebench_repo_dir=tmp_path,
        bothy_cache_dir=cache_dir, dataset="d", split="lite", manifest_name="dev", manifest_sha256="abc",
        instance_ids=["a", "b"], protocol="anthropic", api="anthropic-messages",
        model="m", canonical_model="M", reasoning_effort="max", workers=4, timeout_sec=1500, eval_timeout_sec=1200, max_retries=2,
    )
    ok2, mismatches2 = fingerprints_compatible_for_resume(fp1, fp3)
    assert not ok2 and any("deployed_jars" in m for m in mismatches2)

    out_dir = tmp_path / "out"
    out_dir.mkdir()
    atomic_write_json(out_dir / "run_fingerprint.json", fp1)
    with pytest.raises(RuntimeError, match="pass --resume"):
        _prepare_output_dir_and_fingerprint(
            SweBenchLiveConfig(output_dir=out_dir, bothy_cache_dir=cache_dir, swebench_repo_dir=tmp_path, resume=False),
            ["a", "b"], "dev", "abc",
        )
    with pytest.raises(RuntimeError, match="mismatched"):
        _prepare_output_dir_and_fingerprint(
            SweBenchLiveConfig(output_dir=out_dir, bothy_cache_dir=cache_dir, swebench_repo_dir=tmp_path, resume=True),
            ["a", "b"], "dev", "abc",
        )


def test_observations_comparator_zero_delta_and_gates(tmp_path: Path) -> None:
    manifest_path = tmp_path / "m.json"
    ids = ["org__a-1", "org__b-2", "org__c-3", "org__d-4"]
    atomic_write_json(
        manifest_path,
        {"schema_version": 1, "name": "tiny4", "dataset": "d", "split": "lite", "instance_ids": ids},
    )
    run_a = tmp_path / "run_a"
    run_b = tmp_path / "run_b"

    _write_fake_task(run_a, "org__a-1", "org/a", resolved=True, grep_budget_fail=True, used_alias=True, schema_err=True, loop_notices=2)
    _write_fake_task(run_a, "org__b-2", "org/b", resolved=False, grep_budget_fail=True, used_alias=True, schema_err=True, loop_notices=3)
    _write_fake_task(run_a, "org__c-3", "org/c", resolved=False, loop_notices=1)
    _write_fake_task(run_a, "org__d-4", "org/d", resolved=True, loop_notices=1)

    _write_fake_task(run_b, "org__a-1", "org/a", resolved=True, grep_budget_fail=False, used_alias=True, schema_err=False, loop_notices=0, completion_challenges=0)
    _write_fake_task(run_b, "org__b-2", "org/b", resolved=True, grep_budget_fail=False, used_alias=False, schema_err=False, loop_notices=0, completion_challenges=0)
    _write_fake_task(run_b, "org__c-3", "org/c", resolved=False, loop_notices=0, completion_challenges=0)
    _write_fake_task(run_b, "org__d-4", "org/d", resolved=True, loop_notices=0, completion_challenges=0)

    # Zero-delta self-comparison A vs A
    self_comp = compare_runs(run_a=run_a, run_b=run_a, manifest_path=manifest_path, bootstrap_resamples=200)
    assert self_comp["deltas"]["net_resolved"] == 0
    assert self_comp["deltas"]["resolve_rate_pp"] == 0.0
    assert self_comp["deltas"]["cost_cny_delta"] == 0.0
    assert self_comp["deltas"]["cache_hit_rate_pp"] == 0.0
    assert self_comp["paired"]["mcnemar_p_exact"] == 1.0
    assert self_comp["gate"]["decision"] == "PASS"

    # Candidate B improves over A cleanly
    out_dir = tmp_path / "report"
    comp = compare_runs(run_a=run_a, run_b=run_b, manifest_path=manifest_path, out_dir=out_dir, bootstrap_resamples=200)
    assert comp["paired"]["n01_wins"] == 1
    assert comp["paired"]["n10_regressions"] == 0
    assert comp["gate"]["decision"] == "PASS"
    assert comp["run_a"]["summary"]["grep_budget_failures"] == 2
    assert comp["run_b"]["summary"]["grep_budget_failures"] == 0
    assert comp["run_a"]["summary"]["schema_error_calls"] == 2
    assert comp["run_b"]["summary"]["schema_error_calls"] == 0
    assert (out_dir / "report.md").is_file()
    assert (out_dir / "comparison.json").is_file()
    assert (out_dir / "paired_tasks.csv").is_file()
    assert (out_dir / "gate.json").is_file()

    # Exact McNemar & bootstrap sanity
    assert abs(exact_mcnemar_p_value(5, 0) - 0.0625) < 1e-9
    ci = paired_bootstrap_ci([1.0, 1.0, 0.0, 0.0], n_resamples=500, seed=7)
    assert ci["ci95_low"] <= ci["mean"] <= ci["ci95_high"]

    # Structured truncated payload parses as 'truncated', not unparseable 'invalid'
    obs_b1 = load_task_observation(run_b, "org__a-1")
    assert obs_b1.unparseable_tool_outputs == 0
    assert obs_b1.structured_truncated_tool_outputs == 1
    assert obs_b1.max_observation_chars == 20_000


def test_manifest_cli_mutex_and_health_checker_mock(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    manifest_path = tmp_path / "m.json"
    atomic_write_json(manifest_path, {"schema_version": 1, "name": "m", "dataset": "d", "split": "lite", "instance_ids": ["a__b-1"]})
    with pytest.raises(ValueError, match="cannot be combined"):
        run_swebench_live(SweBenchLiveConfig(manifest_path=manifest_path, limit=1))

    # Mock docker calls for no-patch health check
    calls: list[list[str]] = []

    def fake_run(cmd, **kwargs):
        calls.append(list(cmd))
        joined = " ".join(cmd)
        if "image inspect" in joined:
            return SimpleNamespace(returncode=0, stdout="", stderr="")
        if "pwd" in joined:
            return SimpleNamespace(returncode=0, stdout="/testbed\n", stderr="")
        if "pytest" in joined:
            return SimpleNamespace(returncode=1, stdout="1 failed", stderr="")
        return SimpleNamespace(returncode=0, stdout="", stderr="")

    monkeypatch.setattr("bothy_bench.swebench_live.health.subprocess.run", fake_run)
    res = _run_health_single(
        {"instance_id": "demo__pkg-1", "repo": "demo/pkg", "test_patch": "", "rebuild_cmds": [], "test_cmds": ["pytest"]},
        timeout_sec=30,
        remove_image=False,
    )
    assert res.healthy is True
    assert res.test_exit_code == 1

    # Missing test_cmds must be rejected as unhealthy.
    missing_cmds = _run_health_single(
        {"instance_id": "demo__pkg-2", "repo": "demo/pkg", "test_patch": "", "rebuild_cmds": [], "test_cmds": []},
        timeout_sec=30,
        remove_image=False,
    )
    assert missing_cmds.healthy is False and missing_cmds.reason == "missing_test_cmds"


def test_codex_review_regressions_missing_eval_missing_p2p_strict_fp_and_path_traversal(tmp_path: Path) -> None:
    # 1. Path traversal in manifest instance_id must be rejected.
    bad_path = tmp_path / "trav.json"
    atomic_write_json(bad_path, {"schema_version": 1, "name": "t", "dataset": "d", "split": "lite", "instance_ids": ["../escape"]})
    with pytest.raises(ValueError, match="Unsafe or malformed"):
        load_manifest(bad_path)

    # 2. Missing evaluations in candidate B MUST return NOT_COMPARABLE (never inflated PASS).
    manifest_path = tmp_path / "m2.json"
    ids = ["org__a-1", "org__b-2"]
    atomic_write_json(manifest_path, {"schema_version": 1, "name": "m2", "dataset": "d", "split": "lite", "instance_ids": ids})
    run_a = tmp_path / "a_full"
    run_b = tmp_path / "b_missing_eval"
    _write_fake_task(run_a, "org__a-1", "org/a", resolved=True)
    _write_fake_task(run_a, "org__b-2", "org/b", resolved=False)
    _write_fake_task(run_b, "org__a-1", "org/a", resolved=True)
    _write_fake_task(run_b, "org__b-2", "org/b", resolved=None, eval_status="MISSING")

    comp_missing = compare_runs(run_a=run_a, run_b=run_b, manifest_path=manifest_path, bootstrap_resamples=100)
    assert comp_missing["gate"]["decision"] == "NOT_COMPARABLE"
    assert comp_missing["run_b"]["summary"]["resolve_rate"] == 0.5  # denominator stays manifest size 2, never 1

    # 3. Missing expected P2P test IDs must mark p2p_intact=False and trigger new_p2p_regressions.
    run_b_p2p = tmp_path / "b_missing_p2p"
    _write_fake_task(run_b_p2p, "org__a-1", "org/a", resolved=True, p2p_ok=["t_p2p_1"], p2p_fail=[])
    _write_fake_task(run_b_p2p, "org__b-2", "org/b", resolved=False, p2p_ok=["t_p2p_1", "t_p2p_2"], p2p_fail=[])
    expected = {
        "org__a-1": ({"t_f2p"}, {"t_p2p_1", "t_p2p_2"}),
        "org__b-2": ({"t_f2p"}, {"t_p2p_1", "t_p2p_2"}),
    }
    comp_p2p = compare_runs(
        run_a=run_a, run_b=run_b_p2p, manifest_path=manifest_path,
        bootstrap_resamples=100, expected_tests_override=expected,
    )
    assert "org__a-1" in comp_p2p["paired"]["new_p2p_regressions"]
    assert comp_p2p["paired"]["new_p2p_regressions"]["org__a-1"]["missing"] == ["t_p2p_2"]
    assert comp_p2p["gate"]["decision"] == "FAIL"

    # 4. Strict fingerprints catch model/api/timeout mismatches.
    fp_a = build_run_fingerprint(
        bothy_repo_dir=tmp_path, runtime_repo_dir=None, swebench_repo_dir=tmp_path,
        bothy_cache_dir=tmp_path, dataset="d", split="lite", manifest_name="m2", manifest_sha256="x",
        instance_ids=ids, protocol="anthropic", api="anthropic-messages",
        model="m-v1", canonical_model="M", reasoning_effort="max", workers=4, timeout_sec=1500, eval_timeout_sec=1200, max_retries=2,
    )
    fp_b = dict(fp_a, model="m-v2", timeout_sec=900)
    atomic_write_json(run_a / "run_fingerprint.json", fp_a)
    run_b_fp = tmp_path / "b_fp"
    _write_fake_task(run_b_fp, "org__a-1", "org/a", resolved=True)
    _write_fake_task(run_b_fp, "org__b-2", "org/b", resolved=False)
    atomic_write_json(run_b_fp / "run_fingerprint.json", fp_b)
    comp_fp = compare_runs(run_a=run_a, run_b=run_b_fp, manifest_path=manifest_path, allow_legacy_baseline=False, bootstrap_resamples=100)
    assert comp_fp["gate"]["decision"] == "NOT_COMPARABLE"
    assert any("fingerprint_mismatch(model)" in r for r in comp_fp["gate"]["reasons"])

    # 5. Legacy unfingerprinted directory refuses --resume without --force-resume.
    legacy_dir = tmp_path / "legacy_run"
    legacy_dir.mkdir()
    atomic_write_json(legacy_dir / "preds.json", {"org__a-1": {"model_name_or_path": "OldModel", "model_patch": "diff"}})
    with pytest.raises(RuntimeError, match="without run_fingerprint.json"):
        _prepare_output_dir_and_fingerprint(
            SweBenchLiveConfig(output_dir=legacy_dir, bothy_cache_dir=tmp_path, swebench_repo_dir=tmp_path, resume=True, force_resume=False),
            ids, "m2", "x",
        )

