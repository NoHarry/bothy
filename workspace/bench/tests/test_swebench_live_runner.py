"""Unit tests for the compliant Bothy SWE-bench-Live runner."""

from __future__ import annotations

from pathlib import Path
import pytest

from bothy_bench.swebench_live.artifacts import (
    InstanceRolloutSummary,
    build_preds_json,
    build_trajectory_json,
    render_trajectory_text,
    summarize_rollouts,
)
from bothy_bench.swebench_live.prompt import build_compliant_prompt
from bothy_bench.swebench_live.scheduler import (
    DiskBudgetGate,
    GIB,
    estimate_unpacked_bytes,
    format_schedule_summary,
    order_instances_for_pull,
)
from bothy_bench.swebench_live.runner import (
    SweBenchLiveConfig,
    _disk_thresholds_bytes,
    _is_docker_rate_limit_error,
    _is_image_protected,
    _read_resolved,
    build_bothy_spec,
    default_image_name,
    select_instances,
)


def test_compliant_prompt_contains_only_issue_and_general_workflow() -> None:
    prompt = build_compliant_prompt("Fix crash when parser gets empty input.", workspace_dir="/testbed")
    assert "Fix crash when parser gets empty input." in prompt
    assert "/testbed" in prompt
    assert "FAIL_TO_PASS" not in prompt
    with pytest.raises(ValueError):
        build_compliant_prompt("   ")


def test_build_bothy_spec_is_unbounded_secret_free_and_disables_web_tools() -> None:
    cfg = SweBenchLiveConfig(
        protocol="anthropic",
        api="anthropic-messages",
        model="deepseek-flash",
        canonical_model="DeepSeek-V4.1-Flash-1214",
        base_url="https://api.noharry.cc/v1",
        api_key_env="ANTHROPIC_API_KEY",
        reasoning_effort="max",
    )
    spec = build_bothy_spec(cfg=cfg, prompt="Solve issue", workspace_dir="/testbed")
    assert spec["enableWebTools"] is False
    assert spec["enableShellTools"] is True
    assert spec["enablePatchTool"] is True
    assert spec["approvalMode"] == "approve_all"
    assert spec["sandboxMode"] == "off"
    assert spec["reasoningEffort"] == "max"
    assert "maxModelRounds" not in spec
    assert "maxToolCallsPerTurn" not in spec
    assert spec["maxWallClockMillis"] == (1500 - 120) * 1000
    assert "apiKey" not in spec

    unbounded_spec = build_bothy_spec(
        cfg=SweBenchLiveConfig(cooperative_wall_clock_margin_sec=None, coding_soft_budget_tokens=160_000),
        prompt="Solve issue",
    )
    assert "maxWallClockMillis" not in unbounded_spec
    assert unbounded_spec["codingSoftBudgetTokens"] == 160_000


def test_select_instances_interleaves_repos_and_respects_limit() -> None:
    rows = [
        {"instance_id": "z__repo-2", "repo": "z/repo"},
        {"instance_id": "a__repo-1", "repo": "a/repo"},
        {"instance_id": "a__repo-2", "repo": "a/repo"},
    ]
    selected = select_instances(rows, SweBenchLiveConfig(limit=2))
    assert [r["instance_id"] for r in selected] == ["a__repo-1", "z__repo-2"]
    assert default_image_name("aws-cloudformation__cfn-lint-3798") == (
        "starryzhang/sweb.eval.x86_64.aws-cloudformation_1776_cfn-lint-3798"
    )


def test_trajectory_text_preds_and_efficiency_summary(tmp_path: Path) -> None:
    result = {
        "ok": True,
        "status": "COMPLETED",
        "runtimeVersion": "1.0.0",
        "durationMs": 12000,
        "turns": [
            {
                "turnId": "t-1",
                "status": "COMPLETED",
                "toolCallCount": 1,
                "finalResponse": "Fixed parser edge case.",
                "usage": {"inputTokens": 100_000, "cacheReadTokens": 95_000, "outputTokens": 2_000},
                "trace": [
                    {
                        "kind": "tool_completed",
                        "tool": "apply_patch",
                        "status": "COMPLETED",
                        "argumentsJson": '{"patch":"*** Begin Patch"}',
                        "output": "ok",
                    }
                ],
            }
        ],
    }
    traj = render_trajectory_text(
        instance_id="demo__repo-1",
        model_name="DeepSeek-V4.1-Flash-1214",
        reasoning_effort="max",
        prompt="Fix empty input crash.",
        result=result,
        patch="diff --git a/a.py b/a.py\n+pass\n",
    )
    assert "DeepSeek-V4.1-Flash-1214" in traj
    assert "Fix empty input crash." in traj
    assert "TOOL apply_patch" in traj
    assert "ARGS: " in traj
    assert "Fixed parser edge case." in traj

    preds = build_preds_json({"demo__repo-1": {"model_patch": "diff"}}, "DeepSeek-V4.1-Flash-1214")
    assert preds["demo__repo-1"]["model_name_or_path"] == "DeepSeek-V4.1-Flash-1214"

    metrics = summarize_rollouts(
        [
            InstanceRolloutSummary(
                instance_id="demo__repo-1",
                repo="demo/repo",
                ok=True,
                status="COMPLETED",
                duration_sec=12.0,
                tool_calls=1,
                patch_bytes=30,
                input_tokens=100_000,
                cached_tokens=95_000,
                output_tokens=2_000,
                resolved=True,
            )
        ]
    )
    assert metrics["resolved"] == 1
    assert metrics["resolve_rate"] == 1.0
    assert abs(metrics["cache_hit_rate"] - 0.95) < 1e-6


def test_disk_thresholds_and_active_image_protection() -> None:
    gib = 1024**3
    assert _disk_thresholds_bytes(500 * gib) == (200 * gib, 30 * gib)
    assert _disk_thresholds_bytes(145 * gib) == (25 * gib, 18 * gib)
    protected = {
        "starryzhang/sweb.eval.x86_64.hiyouga_1776_llama-factory-7505@sha256:abc",
        "starryzhang/sweb.eval.x86_64.feast-dev_1776_feast-5036",
    }
    assert _is_image_protected(
        "starryzhang/sweb.eval.x86_64.hiyouga_1776_llama-factory-7505",
        "<none>",
        "sha256:abc",
        "sha256:img1",
        protected,
    )
    assert _is_image_protected(
        "starryzhang/sweb.eval.x86_64.feast-dev_1776_feast-5036",
        "latest",
        "<none>",
        "sha256:img2",
        protected,
    )
    assert not _is_image_protected(
        "starryzhang/sweb.eval.x86_64.other_1776_repo-1",
        "latest",
        "<none>",
        "sha256:img3",
        protected,
    )


def test_order_instances_clusters_repos_and_places_giants_last() -> None:
    instances = [
        {"instance_id": "stanfordnlp__dspy-1801", "repo": "stanfordnlp/dspy"},
        {"instance_id": "pallets__flask-5626", "repo": "pallets/flask"},
        {"instance_id": "cyclotruc__gitingest-134", "repo": "cyclotruc/gitingest"},
        {"instance_id": "keras-team__keras-20880", "repo": "keras-team/keras"},
        {"instance_id": "cyclotruc__gitingest-94", "repo": "cyclotruc/gitingest"},
    ]
    sizes = {
        "stanfordnlp__dspy-1801": int(16.5 * 1e9),
        "pallets__flask-5626": int(0.5 * 1e9),
        "cyclotruc__gitingest-134": int(0.46 * 1e9),
        "cyclotruc__gitingest-94": int(0.45 * 1e9),
        "keras-team__keras-20880": int(3.2 * 1e9),
    }
    ordered = order_instances_for_pull(instances, sizes)
    ids = [r["instance_id"] for r in ordered]
    # Small tier first, largest same-repo batch (gitingest x2) clustered consecutively, giant dspy last.
    assert ids[:2] == ["cyclotruc__gitingest-94", "cyclotruc__gitingest-134"]
    assert ids[2] == "pallets__flask-5626"
    assert ids[3] == "keras-team__keras-20880"
    assert ids[4] == "stanfordnlp__dspy-1801"
    summary = format_schedule_summary(ordered, sizes)
    assert "small(<5G)=3" in summary and "med(5-15G)=1" in summary and "giant(>25G)=1" in summary


def test_disk_budget_gate_prevents_concurrent_giant_oversubscription() -> None:
    import threading

    lock = threading.Lock()
    cond = threading.Condition(lock)
    active: dict[str, int] = {}
    free_bytes = 55 * GIB
    gate = DiskBudgetGate(
        disk_cond=cond,
        active_images=active,
        total_bytes_fn=lambda: 145 * GIB,
        free_bytes_fn=lambda: free_bytes,
    )
    assert estimate_unpacked_bytes(0) == 4 * GIB
    # Admit one 40 GiB giant image cleanly when 55 GiB is free (55 >= 40 + 8).
    gate.reserve_for_pull("img-dspy-1", 40 * GIB, allow_prune=False, prune_fn=lambda _: None)
    assert gate.in_flight_pull_bytes() == 40 * GIB
    # A second 20 GiB image must NOT be admitted while 40 GiB pull is in-flight (effective free = 15 < 20 + 8).
    assert not gate.can_admit_locked(20 * GIB, free_bytes)
    # A tiny 2 GiB image CAN still fit alongside it (effective free = 15 >= 2 + 8)!
    assert gate.can_admit_locked(2 * GIB, free_bytes)
    gate.mark_pull_finished("img-dspy-1")
    assert gate.in_flight_pull_bytes() == 0
    # Even a 50 GiB giant image solo when nothing is active never deadlocks.
    active.clear()
    assert gate.can_admit_locked(50 * GIB, free_bytes)


def test_official_swebench_image_naming_nested_report_and_trajectory_json(tmp_path: Path) -> None:
    assert default_image_name("django__django-11133", harness="swebench") == (
        "swebench/sweb.eval.x86_64.django_1776_django-11133:latest"
    )
    nested_report = tmp_path / "nested_report.json"
    nested_report.write_text('{"django__django-11133": {"resolved": true}}', encoding="utf-8")
    assert _read_resolved(nested_report, iid="django__django-11133") is True

    flat_report = tmp_path / "flat_report.json"
    flat_report.write_text('{"resolved": false}', encoding="utf-8")
    assert _read_resolved(flat_report, iid="django__django-11133") is False

    traj = build_trajectory_json(
        instance_id="django__django-11133",
        model_name="DeepSeek-V4.1-Flash-1214",
        reasoning_effort="max",
        prompt="Fix memoryview handling.",
        result={
            "ok": True,
            "status": "COMPLETED",
            "runtimeVersion": "1.1.0-SNAPSHOT",
            "durationMs": 5000,
            "metrics": {"modelCalls": 4, "turns": [{"modelRounds": 4}]},
            "turns": [
                {
                    "status": "COMPLETED",
                    "finalResponse": "Fixed memoryview handling in HttpResponse.",
                    "usage": {"inputTokens": 50_000, "cacheReadTokens": 40_000, "outputTokens": 1_000},
                    "trace": [
                        {
                            "kind": "tool_completed",
                            "tool": "exec_command",
                            "status": "COMPLETED",
                            "argumentsJson": '{"command":"pytest"}',
                            "output": "1 passed",
                        }
                    ],
                }
            ],
        },
        patch="diff --git a/a.py b/a.py\n+pass\n",
    )
    assert traj["info"]["model_stats"]["api_calls"] == 4
    assert traj["info"]["model_stats"]["tool_calls"] == 1
    assert traj["info"]["model_stats"]["instance_cost"] > 0
    assert len(traj["messages"]) == 4
    assert "pytest" in traj["messages"][1]["content"]
    assert "1 passed" in traj["messages"][2]["content"]
    assert "Fixed memoryview" in traj["messages"][3]["content"]
    assert _is_docker_rate_limit_error("429 Too Many Requests") is True
    assert _is_docker_rate_limit_error("toomanyrequests: You have reached your pull rate limit") is True
    assert _is_docker_rate_limit_error("manifest unknown") is False
