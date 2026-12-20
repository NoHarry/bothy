"""Tests for the FastAPI benchmark dashboard (runs, detail, A/B compare, and live job trigger)."""

from __future__ import annotations

from pathlib import Path
import time

from fastapi.testclient import TestClient
from inspect_ai import eval as inspect_eval
import pytest

from bothy_bench.budget import BudgetLimitReachedError, RunBudgetGuard, detect_quota_error, estimate_cost_cny
from bothy_bench.dashboard.server import create_app
from bothy_bench.tasks.mcpmark import mcpmark


def test_budget_guard_tracks_cny_spend_and_trips_before_limit(tmp_path: Path):
    ledger = tmp_path / "budget_ledger.json"
    guard = RunBudgetGuard(max_cost_cny=0.05, ledger_path=ledger, price_profile="deepseek-flash")
    metrics = {"tokens": {"uncached_input": 15_000, "cache_read": 37_500, "output": 500}}
    c1 = estimate_cost_cny(metrics, "deepseek-flash")
    assert 0.03 < c1 < 0.04
    guard.check_before_sample("s1")
    _, total1 = guard.record_sample("s1", metrics)
    assert total1 == c1
    guard.check_before_sample("s2")
    _, total2 = guard.record_sample("s2", metrics)
    assert total2 > 0.05
    with pytest.raises(BudgetLimitReachedError):
        guard.check_before_sample("s3")
    assert detect_quota_error("HTTP 402 Insufficient Balance")
    assert detect_quota_error("账户余额不足，请充值")
    assert not detect_quota_error("Completed normally")


def test_dashboard_lists_runs_detail_and_compare(tmp_path: Path):
    logs_dir = tmp_path / "logs"
    artifacts_dir = tmp_path / "artifacts"

    inspect_eval(
        mcpmark(suite="quick", protocol="mock", model="mock-m1", backend_tools="direct", noise_tools=10, artifacts_dir=str(artifacts_dir / "base")),
        model="mockllm/model",
        log_dir=str(logs_dir / "baseline-v1"),
    )
    inspect_eval(
        mcpmark(suite="quick", protocol="mock", model="mock-m1", backend_tools="search", noise_tools=10, artifacts_dir=str(artifacts_dir / "cand")),
        model="mockllm/model",
        log_dir=str(logs_dir / "candidate-v2"),
    )

    app = create_app(logs_dir=logs_dir, artifacts_dir=artifacts_dir)
    client = TestClient(app)

    html = client.get("/")
    assert html.status_code == 200
    assert "Bothy Harness Benchmark" in html.text

    suites = client.get("/api/suites").json()["suites"]
    suite_keys = {s["key"] for s in suites}
    assert suite_keys == {"mcpmark_filesystem", "tau2_bench", "beam_100k", "android_world"}
    assert all(s["target_env"] == "device" for s in suites)

    runs_payload = client.get("/api/runs").json()
    runs = runs_payload["runs"]
    assert len(runs) == 2
    assert len(runs_payload["rounds"]) == 2
    tags = {r["tag"] for r in runs}
    assert tags == {"baseline-v1", "candidate-v2"}

    base_id = next(r["id"] for r in runs if r["tag"] == "baseline-v1")
    cand_id = next(r["id"] for r in runs if r["tag"] == "candidate-v2")

    detail = client.get(f"/api/runs/{base_id}").json()
    assert len(detail["samples"]) == 3
    sample0_metrics = detail["samples"][0]["metrics"]
    assert "diverged_count" in sample0_metrics["prefix"]
    assert sample0_metrics["prefix"]["diverged_count"] >= 0
    assert sample0_metrics["model_calls"] >= 2

    cmp_resp = client.get("/api/compare", params={"baseline": base_id, "candidate": cand_id})
    assert cmp_resp.status_code == 200
    body = cmp_resp.json()
    assert body["comparison"]["shared_tasks"] == 3
    assert "Harness Benchmark A/B Comparison" in body["markdown"]


def test_dashboard_groups_rounds_by_manifest_and_dedups_retries(tmp_path: Path):
    logs_dir = tmp_path / "logs"
    artifacts_dir = tmp_path / "artifacts"
    logs_dir.mkdir(parents=True, exist_ok=True)
    (logs_dir / "rounds.json").write_text(
        '{"rounds":[{"id":"r1","title":"第一轮摸底","subtitle":"基线","match_prefixes":["baseline-0.6.1"]}]}',
        encoding="utf-8",
    )
    inspect_eval(
        mcpmark(suite="quick", protocol="mock", model="mock-m1", backend_tools="direct", noise_tools=5, artifacts_dir=str(artifacts_dir / "a")),
        model="mockllm/model",
        log_dir=str(logs_dir / "baseline-0.6.1-mcpmark-fs"),
    )
    inspect_eval(
        mcpmark(suite="quick", protocol="mock", model="mock-m1", backend_tools="search", noise_tools=5, artifacts_dir=str(artifacts_dir / "b")),
        model="mockllm/model",
        log_dir=str(logs_dir / "baseline-0.6.1-mcpmark-fs"),
    )
    app = create_app(logs_dir=logs_dir, artifacts_dir=artifacts_dir)
    client = TestClient(app)
    payload = client.get("/api/runs").json()
    assert len(payload["rounds"]) == 1
    rd = payload["rounds"][0]
    assert rd["title"] == "第一轮摸底"
    mcpmark_suite = next(st for st in rd["suites"] if st["suite_key"] == "mcpmark_filesystem")
    assert mcpmark_suite["primary_run"] is not None
    assert len(mcpmark_suite["history_runs"]) == 2
