"""Unit tests for the compliant Bothy SWE-bench-Live runner."""

from __future__ import annotations

from pathlib import Path
import pytest

from bothy_bench.swebench_live.artifacts import (
    InstanceRolloutSummary,
    build_preds_json,
    render_trajectory_text,
    summarize_rollouts,
)
from bothy_bench.swebench_live.prompt import build_compliant_prompt
from bothy_bench.swebench_live.runner import (
    SweBenchLiveConfig,
    _disk_thresholds_bytes,
    _is_image_protected,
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
