"""End-to-end unit & integration tests for bothy-bench (Inspect AI + bench-jvm + harness_metrics + A/B compare)."""

from __future__ import annotations

import json
from pathlib import Path
from inspect_ai import eval as inspect_eval

from bothy_bench.environments.mock_mcp import make_crud_mcp_server
from bothy_bench.environments.playground import evaluate_state_assertions
from bothy_bench.metrics import compare_eval_logs, export_eval_log_to_arm
from bothy_bench.tasks.compact_bench import compact_bench
from bothy_bench.tasks.mcpmark import mcpmark


def test_world_state_assertions_operators():
    state = {
        "user_at": "cabin",
        "cabin": {"climate": {"on": True, "driver_temp_c": 22.0}},
        "home": {"door_locked": True, "rooms": {"living": {"light": {"on": False}}}},
    }
    ok, details = evaluate_state_assertions(
        state,
        [
            {"path": "cabin.climate.on", "op": "eq", "value": True},
            {"path": "cabin.climate.driver_temp_c", "op": "lte", "value": 23.0},
            {"path": "home.door_locked", "op": "eq", "value": True},
            {"path": "home.rooms.living.light.on", "op": "eq", "value": False},
        ],
    )
    assert ok is True
    assert all(d["ok"] for d in details)

    bad_ok, _ = evaluate_state_assertions(state, [{"path": "cabin.climate.driver_temp_c", "op": "gte", "value": 25.0}])
    assert bad_ok is False


def test_local_crud_mcp_generates_noise_tools():
    with make_crud_mcp_server(noise_tool_count=80) as srv:
        assert len(srv._tools) == 83
        assert srv.url.startswith("http://127.0.0.1:")


def test_inspect_eval_mcpmark_and_ab_compare(tmp_path: Path):
    log_dir = tmp_path / "logs"
    art_a = tmp_path / "arm_a"
    art_b = tmp_path / "arm_b"

    logs_a = inspect_eval(
        mcpmark(suite="quick", protocol="mock", model="mock-m1", backend_tools="direct", noise_tools=20, artifacts_dir=str(art_a)),
        model="mockllm/model",
        log_dir=str(log_dir),
    )
    logs_b = inspect_eval(
        mcpmark(suite="quick", protocol="mock", model="mock-m1", backend_tools="search", noise_tools=20, artifacts_dir=str(art_b)),
        model="mockllm/model",
        log_dir=str(log_dir),
    )

    assert len(logs_a) == 1 and logs_a[0].status == "success"
    assert len(logs_b) == 1 and logs_b[0].status == "success"

    arm_a = export_eval_log_to_arm(logs_a[0].location)
    arm_b = export_eval_log_to_arm(logs_b[0].location)
    assert len(arm_a["tasks"]) == 3
    assert all(t["passed"] for t in arm_a["tasks"])
    assert all(t["metrics"]["model_calls"] >= 2 for t in arm_a["tasks"])

    comparison, md = compare_eval_logs(logs_a[0].location, logs_b[0].location, resamples=200, seed=42)
    assert comparison["shared_tasks"] == 3
    assert comparison["verdict"] in ("IMPROVED", "NEUTRAL", "REGRESSION", "TRADE_OFF")
    assert "Prefix Cache Hit Rate" in md


def test_inspect_eval_compact_bench_mock(tmp_path: Path):
    logs = inspect_eval(
        compact_bench(suite="quick", protocol="mock", model="mock-m1", artifacts_dir=str(tmp_path / "compact")),
        model="mockllm/model",
        log_dir=str(tmp_path / "logs"),
    )
    assert len(logs) == 1 and logs[0].status == "success"
    arm = export_eval_log_to_arm(logs[0].location)
    assert len(arm["tasks"]) == 2
    assert all(t["passed"] for t in arm["tasks"])
    assert all(t["metrics"]["tokens"]["input"] > 0 for t in arm["tasks"])
