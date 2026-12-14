"""Device protocol regressions using a recorded-event shape and no Android or model connection."""

import asyncio
import json
from types import SimpleNamespace

import pytest

from bothy_bench.budget import BudgetLimitReachedError, RunBudgetGuard
from bothy_bench.environments.android_world_worker import _evaluate
from bothy_bench.solvers import bothy_device, device_turns
from bothy_bench.tasks import android_world_external as aw


def item(item_id, content, role="ASSISTANT", **kwargs):
    return "item/started", {"item": dict(type="message", id=item_id, content=content, role=role, **kwargs)}


class Client:
    def __init__(self, events):
        self.events = iter(events)
        self.calls = []

    async def request(self, method, params, **kwargs):
        self.calls.append((method, params))
        return {"threadId": "t"}

    async def next_notification(self, timeout):
        return next(self.events)

    async def connect(self, **kwargs):
        return {"snapshot": {"sections": [{"type": "memory", "memory": {"enabled": True}}]}}

    async def close(self):
        self.closed = True


def test_item_deltas_retries_and_replacement_snapshots():
    events = [
        ("turn/started", {"threadId": "t", "requestId": "r"}),
        item(0, "thinking", "THINKING"),
        item(1, ""),
        ("item/delta", {"itemId": 1, "delta": '{"Q1":"first"}'}),
        ("item/delta", {"itemId": 0, "delta": "private"}),
        ("item/delta", {"itemId": 2, "delta": '{"Q1":'}),
        ("item/delta", {"threadId": "other", "itemId": 2, "delta": "garbage"}),
        ("turn/completed", {"threadId": "t", "requestId": "old"}),
        ("item/delta", {"itemId": 2, "delta": '"new"}'}),
        ("item/updated", {**item(2, '{"Q1":"new"}', final=True)[1]}),
        ("turn/completed", {"requestId": "r", "result": {"status": "FAILED", "outcome": "failed"}}),
    ]
    turn = asyncio.run(device_turns.collect_turn(Client(events), "t", "test", 1))
    assert turn["runtime_status"] == "FAILED"
    assert turn["final_item_id"] == 2
    assert json.loads(turn["final_answer"]) == {"Q1": "new"}
    assert [m["id"] for m in turn["assistant_items"]] == [1, 2]


def test_absolute_deadline_even_when_queue_never_blocks(monkeypatch):
    ticks = iter([0, 0.3, 0.9, 1.0])
    monkeypatch.setattr(device_turns, "time", SimpleNamespace(monotonic=lambda: next(ticks)))
    client = Client([("state/changed", {})])
    turn = asyncio.run(device_turns.collect_turn(client, "t", "test", 1))
    meta = {"turn_records": [turn]}
    device_turns.reconcile_status(meta, {"lifecycle": {"last_status": "INTERRUPTED"}})
    assert meta["runtime_status"] == "TIMEOUT"
    assert turn["logged_runtime_status"] == "INTERRUPTED"
    assert turn["app_server_outcome"] is None
    assert client.calls[-1][0] == "turn/interrupt"


def test_waiting_replies_are_bounded_and_distinct_from_outcome():
    events = []
    for index in range(3):
        events.extend([
            item(index, "Confirm?", turnId=str(index)),
            ("state/changed", {"section": {"runtimeDemo": {"runId": str(index), "finalStatus": "WAITING_FOR_ANSWER"}}}),
            ("turn/completed", {"result": {"outcome": "completed"}}),
        ])
    state = SimpleNamespace(metadata={"aw_goal": "Delete the named note."})
    client = Client(events)
    asyncio.run(device_turns.run_turns(client, "t", ["goal"], state, 5, aw.confirm_android_goal, 2))
    meta = state.metadata
    assert meta["runtime_status"] == "WAITING_FOR_ANSWER"
    assert meta["app_server_outcome"] == "completed"
    assert meta["reply_limit_reached"] and len(meta["user_interactions"]) == 2
    assert all(meta["aw_goal"] in entry["reply"] for entry in meta["user_interactions"])
    assert len(client.calls) == 3


@pytest.mark.parametrize(("answer", "expected"), [(0, "0"), ("", ""), (None, ""), ('["a", "b"]', "a, b"), ([1, 2], "1, 2")])
def test_aw_interaction_cache(answer, expected):
    env = SimpleNamespace(interaction_cache="stale")
    task = SimpleNamespace(is_successful=lambda env: bool(env.interaction_cache))
    assert _evaluate(task, env, answer, True) == float(bool(expected))
    assert env.interaction_cache == expected
    _evaluate(task, env, "unrelated", False)
    assert env.interaction_cache == expected


def test_aw_episode_delivers_final_answer_and_restores_memory(monkeypatch, tmp_path):
    calls = []

    def worker(payload):
        calls.append(payload)
        return {"goal": "How many?", "qa": True, "clock": {"mode": "host_realtime_tls"}, "score": 1, "passed": True}

    async def socket(*args, **kwargs):
        return None

    client = Client([
        item(1, "0", final=True),
        ("turn/completed", {"result": {"outcome": "completed"}}),
    ])
    monkeypatch.setattr(aw._AW_CLIENT, "call", worker)
    monkeypatch.setattr(bothy_device, "BothyProtocolClient", lambda **kwargs: client)
    monkeypatch.setattr(bothy_device, "_adb", lambda *args, **kwargs: "")
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))
    monkeypatch.setattr(bothy_device, "pull_device_log_db", lambda *a, **kw: (tmp_path / "log.db", "t"))
    monkeypatch.setattr(bothy_device, "extract_log_metrics", lambda *a, **kw: {"lifecycle": {"last_status": "COMPLETED"}})
    state = SimpleNamespace(sample_id="qa", messages=[], metadata={"aw_task_name": "lookup", "isolate_user_memory": True})
    asyncio.run(aw.run_android_world_episode(artifacts_dir=str(tmp_path))(state, None))
    result = asyncio.run(aw.android_world_scorer()(state, None))
    assert calls[-1] == {"cmd": "eval", "answer": "0"}
    assert result.metadata["scorer_status"] == "PASSED"
    assert result.metadata["runtime_status"] == "COMPLETED"
    assert result.metadata["max_sampled_post_turn_pss_mb"] == 1.0
    assert [p["on"] for m, p in client.calls if m == "memory/setEnabled"] == [False, True]


def test_retry_budget_migrates_prior_ledger_and_guards_total(tmp_path):
    path = tmp_path / "budget_ledger.json"
    path.write_text(json.dumps({"samples": {"a": 2.0}, "total_cny": 2.0}))
    guard = RunBudgetGuard(3, path)
    assert guard.record_sample("a", {"tokens": {"uncached_input": 500_000}}) == (1, 3)
    assert guard.baseline_cny() == 1
    assert len(json.loads(path.read_text())["attempts"]) == 2
    with pytest.raises(BudgetLimitReachedError):
        guard.check_before_sample("b")


def test_model_selection_preserves_initial_editor_without_model_notification(monkeypatch, tmp_path):
    editor = {"model": "old", "profileId": "old-profile", "variant": "low",
              "provider": "anthropic", "reasoningEffort": "high"}

    async def connect(**kwargs):
        return {"snapshot": {"sections": [{"type": "model", "configEditor": editor}]}}

    async def socket(*args, **kwargs):
        return None

    client = Client([item(1, "done", final=True), ("turn/completed", {"result": {"outcome": "completed"}})])
    monkeypatch.setattr(client, "connect", connect)
    monkeypatch.setattr(bothy_device, "BothyProtocolClient", lambda **kwargs: client)
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))
    state = SimpleNamespace(sample_id="model", input_text="test", messages=[], metadata={"experiment": {"suite": "mock"}})
    solve = bothy_device.bothy_device_solver(
        profile_id="new-profile", model_name="new", artifacts_dir=str(tmp_path), use_playground=False, pull_log=False,
    )
    asyncio.run(solve(state, None))
    assert ("model/select", {"profileId": "new-profile", "model": "new"}) in client.calls
    effective = state.metadata["experiment"]["effective_model"]
    assert (effective["profileId"], effective["model"]) == ("new-profile", "new")
    assert (effective["variant"], effective["provider"], effective["reasoning_effort"]) == ("low", "anthropic", "high")


def test_run_fingerprint_and_effective_model_are_serializable(tmp_path):
    from bothy_bench.experiment import experiment_metadata, record_effective_model

    sample = SimpleNamespace(metadata={})
    run = experiment_metadata([sample], "beam", "smoke", "p", "configured")
    manifest = sample.metadata["experiment"]
    assert manifest == run["experiment"]
    assert len(manifest["bench_sha256"]) == 64
    assert manifest["dataset_version"] and manifest["runtime_git_sha"]
    assert len(manifest["runtime_dirty_diff_sha256"]) == 64
    editor = {"variant": "low", "model": "configured", "extra": "unrelated-field"}
    metrics = {"model": {"model": "resolved", "reasoning_effort": "high"}}
    record_effective_model(sample.metadata, tmp_path, editor, metrics)
    effective = json.loads(next(tmp_path.glob("experiment-*.json")).read_text())["effective_model"]
    assert effective["model"] == "resolved"
    assert effective["variant"] == "low" and effective["reasoning_effort"] == "high"
    assert "extra" not in effective


def test_prior_turn_snapshot_cannot_replace_the_current_answer():
    stream = device_turns.TurnStream("t")
    stream.accept("turn/started", {"requestId": "new"})
    stream.accept(*item(1, "current", turnId="new"))
    stream.accept(*item(2, "previous", turnId="old", final=True))
    stream.accept("state/changed", {"section": {"board": {"recentTurns": [
        {"sessionId": "t", "turnId": "new", "finalStatus": "WAITING_USER_INPUT"},
        {"sessionId": "t", "turnId": "old", "finalStatus": "COMPLETED"},
    ]}}})
    stream.accept("turn/completed", {"requestId": "new", "result": {"outcome": "completed"}})
    turn = stream.summary(False)
    assert turn["final_answer"] == "current"
    assert turn["runtime_status"] == "WAITING_FOR_ANSWER"
