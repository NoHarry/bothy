"""Canonical metrics-export.v1.json parity tests across bothy_bench, device RPC export, and RSI forensics."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path
from types import SimpleNamespace

from bothy_bench.metrics import (
    METRICS_EXPORT_FILENAME,
    METRICS_EXPORT_SCHEMA_VERSION,
    aggregate_observations,
    export_device_metrics,
    load_metrics_export,
    normalize_metrics_export_v1,
    sample_metrics,
    summarize_for_score_metadata,
)
from bothy_bench.solvers.device_turns import reconcile_status
from bothy_bench.solvers.jvm_runtime import _resolve_runner_metrics


def canonical_metrics_export_v1_fixture() -> dict:
    """Exact payload produced by Kotlin `MetricsExportV1` in `MetricsExportParityTest.kt`."""
    return {
        "schemaVersion": METRICS_EXPORT_SCHEMA_VERSION,
        "treeId": "tree-parity-1",
        "streamId": "sess-parity-1",
        "sessionId": "sess-parity-1",
        "title": "TB Parity Fixture",
        "workspaceId": "ws-bench",
        "headSeq": 23,
        "totalEvents": 23,
        "createdAtEpochMillis": 1000,
        "updatedAtEpochMillis": 3500,
        "model": {"provider": "openai", "model": "gpt-5.2"},
        "modelCalls": 3,
        "compactionCalls": 1,
        "retryCount": 0,
        "loopNotices": 1,
        "weightedCostTau": 3850.0,
        "cacheHitRate": 0.5,
        "cacheHitPct": 50.0,
        "firstCallCacheHitRate": 0.0,
        "totals": {
            "turnCount": 1,
            "completedTurns": 1,
            "failedTurns": 0,
            "interruptedTurns": 0,
            "repairedTurns": 0,
            "modelRounds": 3,
            "compactionCount": 1,
            "toolCallCount": 6,
            "failedToolCallCount": 1,
            "durationMillis": 2500,
            "inputTokens": 4000,
            "uncachedInputTokens": 2000,
            "outputTokens": 300,
            "reasoningTokens": 70,
            "cacheReadTokens": 2000,
            "cacheWriteTokens": 200,
            "totalTokens": 4370,
            "cacheHitRate": 0.5,
            "weightedCostTau": 3850.0,
        },
        "tokens": {
            "input": 4000,
            "cacheRead": 2000,
            "cacheWrite": 200,
            "uncachedInput": 2000,
            "output": 300,
            "reasoning": 70,
            "startupOverhead": 1000,
            "peakInputTokens": 2000,
            "totalTokens": 4370,
        },
        "prefix": {
            "headerChanged": 0,
            "deferredToolsAdded": 0,
            "effectivePrefixRewritten": 0,
            "divergedCount": 0,
            "cacheHitRounds": 1,
            "cacheMissRounds": 0,
            "compactionResets": 1,
        },
        "latency": {
            "wallSeconds": 2.5,
            "spanWallSeconds": 2.5,
            "taskWallSeconds": 2.5,
            "modelWallSeconds": 1.2,
            "modelDurationMsTotal": 1200,
            "decodeMsTotal": 940,
            "toolUnionMs": 440,
            "ttftMsP50": 80,
            "ttftMsP95": 120,
            "modelWindowMsP50": 400,
            "modelWindowMsP95": 500,
            "agentWallTps": 120.0,
            "modelE2eTps": 250.0,
            "decodeTps": 319.1,
        },
        "tools": {
            "totalCalls": 6,
            "failedCalls": 1,
            "searchToolsCalls": 1,
            "businessCalls": 1,
            "earlyYields": 2,
            "pollCalls": 1,
            "unpolledRunning": 1,
            "schemaErrors": 1,
            "phantomPaths": 1,
            "redundantCd": 1,
            "byName": {
                "exec_command": 2,
                "mcp__github__list_issues": 1,
                "poll_process": 1,
                "read_file": 1,
                "search_tools": 1,
            },
            "errorClasses": {"SCHEMA_VALIDATION_FAILED": 1},
        },
        "subagents": {
            "count": 1,
            "completed": 1,
            "failed": 0,
            "cancelled": 0,
            "totalInput": 300,
            "totalOutput": 75,
        },
        "lifecycle": {
            "lastStatus": "COMPLETED",
            "recoveredRuns": 0,
            "turnStatuses": {"t-1": "COMPLETED"},
        },
        "forensics": {
            "compactionCount": 1,
            "earlyYields": 2,
            "pollCalls": 1,
            "unpolledRunning": 1,
            "schemaErrors": 1,
            "phantomPaths": 1,
            "redundantCd": 1,
            "errorClasses": {"SCHEMA_VALIDATION_FAILED": 1},
            "findings": [
                {"code": "PHANTOM_PATH", "seq": 10, "detail": "read_file: /context/notes.md"},
                {"code": "SCHEMA_ERROR", "seq": 11, "detail": "SCHEMA_VALIDATION_FAILED: bad path"},
            ],
        },
        "extensionEventCounts": {},
        "rounds": [
            {
                "turnId": "t-1",
                "round": 1,
                "seq": 2,
                "modelId": "gpt-5.2",
                "providerId": "openai",
                "headerDigest": "hdr-aaa",
                "startedAtEpochMillis": 1050,
                "completedAtEpochMillis": 1550,
                "durationMillis": 500,
                "firstEventMillis": 120,
                "inputTokens": 1000,
                "cacheReadTokens": 0,
                "cacheWriteTokens": 200,
                "uncachedInputTokens": 1000,
                "outputTokens": 100,
                "reasoningTokens": 50,
                "cacheHitRate": 0.0,
                "prefixCacheStatus": "FIRST",
                "headerChanged": False,
                "compacted": False,
                "status": "COMPLETED",
            },
            {
                "turnId": "t-1",
                "round": 2,
                "seq": 16,
                "modelId": "gpt-5.2",
                "providerId": "openai",
                "headerDigest": "hdr-aaa",
                "startedAtEpochMillis": 2250,
                "completedAtEpochMillis": 2650,
                "durationMillis": 400,
                "firstEventMillis": 80,
                "inputTokens": 2000,
                "cacheReadTokens": 1600,
                "cacheWriteTokens": 0,
                "uncachedInputTokens": 400,
                "outputTokens": 150,
                "reasoningTokens": 20,
                "cacheHitRate": 0.8,
                "prefixCacheStatus": "HIT",
                "headerChanged": False,
                "compacted": False,
                "status": "COMPLETED",
            },
            {
                "turnId": "t-1",
                "round": 3,
                "seq": 18,
                "modelId": "gpt-5.2",
                "providerId": "openai",
                "headerDigest": "hdr-aaa",
                "startedAtEpochMillis": 2700,
                "completedAtEpochMillis": 3000,
                "durationMillis": 300,
                "firstEventMillis": 60,
                "inputTokens": 1000,
                "cacheReadTokens": 400,
                "cacheWriteTokens": 0,
                "uncachedInputTokens": 600,
                "outputTokens": 50,
                "reasoningTokens": 0,
                "cacheHitRate": 0.4,
                "prefixCacheStatus": "COMPACTION_RESET",
                "headerChanged": False,
                "compacted": True,
                "beforeMessages": 30,
                "afterMessages": 10,
                "summaryChars": 420,
                "status": "COMPLETED",
            },
        ],
        "turns": [
            {
                "turnId": "t-1",
                "spanId": "sp-1",
                "startedSeq": 1,
                "finishedSeq": 23,
                "status": "COMPLETED",
                "outcome": "SUCCEEDED",
                "modelRounds": 3,
                "toolCallCount": 6,
                "failedToolCallCount": 1,
                "repaired": False,
                "unresolvedCodes": [],
                "startedAtEpochMillis": 1000,
                "finishedAtEpochMillis": 3500,
                "durationMillis": 2500,
                "usage": {
                    "inputTokens": 4000,
                    "outputTokens": 300,
                    "reasoningTokens": 70,
                    "cacheReadTokens": 2000,
                    "cacheWriteTokens": 200,
                    "totalTokens": 4370,
                },
                "rounds": [],
                "toolCalls": [],
            }
        ],
    }


def test_load_and_normalize_metrics_export_v1_fixture(tmp_path: Path) -> None:
    fixture = canonical_metrics_export_v1_fixture()
    export_path = tmp_path / METRICS_EXPORT_FILENAME
    export_path.write_text(json.dumps(fixture), encoding="utf-8")

    metrics = load_metrics_export(export_path)
    assert metrics["schema_version"] == METRICS_EXPORT_SCHEMA_VERSION
    assert metrics["session_id"] == "sess-parity-1"
    assert metrics["model"] == {"provider": "openai", "model": "gpt-5.2"}
    assert metrics["model_calls"] == 3
    assert metrics["compaction_calls"] == 1
    assert metrics["weighted_cost_tau"] == 3850.0
    assert metrics["cache_hit_rate"] == 0.5
    assert metrics["tokens"]["input"] == 4000
    assert metrics["tokens"]["cache_read"] == 2000
    assert metrics["tokens"]["uncached_input"] == 2000
    assert metrics["tokens"]["startup_overhead"] == 1000
    assert metrics["tokens"]["peak_input_tokens"] == 2000
    assert metrics["prefix"]["header_changed"] == 0
    assert metrics["prefix"]["effective_prefix_rewritten"] == 0
    assert metrics["latency"]["ttft_ms_p50"] == 80
    assert metrics["latency"]["model_e2e_tps"] == 250.0
    assert metrics["tools"]["total_calls"] == 6
    assert metrics["tools"]["search_tools_calls"] == 1
    assert metrics["tools"]["early_yields"] == 2
    assert metrics["tools"]["unpolled_running"] == 1
    assert metrics["lifecycle"]["last_status"] == "COMPLETED"
    assert metrics["lifecycle"]["turn_statuses"] == {"t-1": "COMPLETED"}
    assert metrics["export_bytes"] > 0

    # Normalization is idempotent on already-normalized dicts.
    assert normalize_metrics_export_v1(metrics)["weighted_cost_tau"] == 3850.0

    score_meta = summarize_for_score_metadata(metrics)
    assert score_meta["weighted_cost_tau"] == 3850.0
    assert score_meta["input_tokens"] == 4000
    assert score_meta["cache_read_tokens"] == 2000
    assert score_meta["tool_calls"] == 6
    assert score_meta["search_tools_calls"] == 1
    assert score_meta["ttft_ms_p50"] == 80

    # Reconcile turn status and aggregate observations work cleanly on normalized metrics.
    meta = {"turn_records": [{"turn_id": "t-1", "runtime_status": "UNKNOWN", "timed_out": False}]}
    reconcile_status(meta, metrics)
    assert meta["runtime_status"] == "COMPLETED"

    obs = aggregate_observations([{"metrics": metrics, "passed": True}])
    assert obs["cache_read_tokens"] == 2000
    assert obs["uncached_input_tokens"] == 2000
    assert obs["model_e2e_tps"] == 250.0


def test_export_device_metrics_uses_session_export_metrics_rpc(tmp_path: Path) -> None:
    fixture = canonical_metrics_export_v1_fixture()
    calls: list[tuple[str, dict]] = []

    class FakeClient:
        async def request(self, method: str, params: dict) -> dict:
            calls.append((method, params))
            assert method == "session/exportMetrics"
            return {
                "sessionId": params["sessionId"],
                "schemaVersion": METRICS_EXPORT_SCHEMA_VERSION,
                "metricsJson": json.dumps(fixture),
            }

    out_path, metrics = asyncio.run(export_device_metrics(FakeClient(), "sess-parity-1", tmp_path))
    assert calls == [("session/exportMetrics", {"sessionId": "sess-parity-1"})]
    assert out_path == tmp_path / METRICS_EXPORT_FILENAME
    assert out_path.is_file()
    assert metrics["model_calls"] == 3
    assert metrics["tools"]["schema_errors"] == 1


def test_resolve_runner_metrics_and_sample_metrics_hydration(tmp_path: Path) -> None:
    fixture = canonical_metrics_export_v1_fixture()
    sample_dir = tmp_path / "sample_1"
    storage_dir = sample_dir / "storage"
    sample_dir.mkdir(parents=True)
    storage_dir.mkdir(parents=True)

    path, metrics = _resolve_runner_metrics({"metrics": fixture}, sample_dir, storage_dir)
    assert path == sample_dir / METRICS_EXPORT_FILENAME
    assert path.is_file()
    assert metrics["model_calls"] == 3

    sample = SimpleNamespace(metadata={"metrics_export_path": str(path), "task_wall_seconds": 3.2})
    hydrated = sample_metrics(sample, {}, tmp_path)
    assert hydrated["model_calls"] == 3
    assert hydrated["latency"]["task_wall_seconds"] == 3.2
    assert hydrated["prefix"]["effective_prefix_rewritten"] == 0
