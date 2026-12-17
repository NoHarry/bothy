"""Device protocol regressions using a recorded-event shape and no Android or model connection."""

import asyncio
import inspect
import json
from types import SimpleNamespace

from inspect_ai.dataset import Sample
import pytest

from bothy_bench.budget import BudgetLimitReachedError, PRICE_PROFILES_CNY, RunBudgetGuard, estimate_cost_cny
from bothy_bench.environments.android_world_worker import _evaluate
from bothy_bench.solvers import bothy_device, device_turns
from bothy_bench.tasks import (
    android_world_external as aw,
    beam_external,
    mcpmark_external,
    tau2_external,
)


def item(item_id, content, role="ASSISTANT", **kwargs):
    return "item/started", {"item": dict(type="message", id=item_id, content=content, role=role, **kwargs)}


class Client:
    def __init__(self, events):
        self.events = iter(events)
        self.calls = []

    async def request(self, method, params, **kwargs):
        self.calls.append((method, params))
        if method == "session/exportMetrics":
            return {
                "sessionId": params.get("sessionId", "s-1"),
                "schemaVersion": "metrics-export.v1",
                "metricsJson": json.dumps({
                    "schemaVersion": "metrics-export.v1",
                    "sessionId": params.get("sessionId", "s-1"),
                    "lifecycle": {"lastStatus": "COMPLETED"},
                }),
            }
        return {"sessionId": "t"}

    async def next_notification(self, timeout):
        return next(self.events)

    async def connect(self, **kwargs):
        return {"snapshot": {"sections": [{"type": "memory", "memory": {"enabled": True}}]}}

    async def close(self):
        self.closed = True


def test_item_deltas_retries_and_replacement_snapshots():
    events = [
        ("turn/started", {"sessionId": "t", "turnId": "r"}),
        item(0, "thinking", "THINKING"),
        item(1, ""),
        ("item/delta", {"itemId": 1, "delta": '{"Q1":"first"}'}),
        ("item/delta", {"itemId": 0, "delta": "private"}),
        ("item/delta", {"itemId": 2, "delta": '{"Q1":'}),
        ("item/delta", {"sessionId": "other", "itemId": 2, "delta": "garbage"}),
        ("turn/completed", {"sessionId": "t", "turnId": "old"}),
        ("item/delta", {"itemId": 2, "delta": '"new"}'}),
        ("item/updated", {**item(2, '{"Q1":"new"}', final=True)[1]}),
        ("turn/completed", {"turnId": "r", "result": {"status": "FAILED", "outcome": "failed"}}),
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


def test_disable_android_use_launches_activity_and_orders_before_setup(monkeypatch, tmp_path):
    events: list[object] = []

    class RecordingClient(Client):
        async def connect(self, **kwargs):
            return {
                "snapshot": {
                    "sections": [
                        {"type": "memory", "memory": {"enabled": True}},
                        {"type": "preferences", "preferences": {"androidUse": {"enabled": True, "state": "CONNECTED"}}},
                    ]
                }
            }

        async def request(self, method, params, **kwargs):
            events.append((method, params))
            return await super().request(method, params, **kwargs)

    async def fake_socket(*args, **kwargs):
        return None

    async def fast_sleep(_delay):
        return None

    def fake_adb(serial, *args, **kwargs):
        events.append(("adb", serial, args))
        return ""

    client = RecordingClient([item(1, "ok", final=True), ("turn/completed", {"result": {"outcome": "completed"}})])
    monkeypatch.setattr(bothy_device, "BothyProtocolClient", lambda **kwargs: client)
    monkeypatch.setattr(bothy_device, "_adb", fake_adb)
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))
    monkeypatch.setattr(bothy_device.asyncio, "sleep", fast_sleep)

    state = SimpleNamespace(
        sample_id="after_aw",
        input_text="hello",
        messages=[],
        metadata={"android_use": False, "isolate_user_memory": True, "use_playground": False},
    )
    solve = bothy_device.bothy_device_solver(
        serial="emulator-5554",
        profile_id="third_party",
        model_name="qwen4",
        android_use=False,
        use_playground=False,
        pull_log=False,
        artifacts_dir=str(tmp_path),
    )
    asyncio.run(solve(state, None))

    monkey_idx = next(i for i, e in enumerate(events) if e[0] == "adb" and "monkey" in e[2])
    set_idx = next(i for i, e in enumerate(events) if e == ("tools/setAndroidUse", {"on": False}))
    mem_idx = next(i for i, e in enumerate(events) if e == ("memory/setEnabled", {"on": False}))
    sel_idx = next(i for i, e in enumerate(events) if e[0] == "model/select")
    assert monkey_idx < set_idx < mem_idx < sel_idx


def test_disable_android_use_skips_activity_launch_when_already_off(monkeypatch, tmp_path):
    adb_calls: list[tuple[str, ...]] = []

    class AlreadyOffClient(Client):
        async def connect(self, **kwargs):
            return {
                "snapshot": {
                    "sections": [
                        {"type": "preferences", "preferences": {"androidUse": {"enabled": False, "state": "OFF"}}},
                    ]
                }
            }

    async def fake_socket(*args, **kwargs):
        return None

    client = AlreadyOffClient([item(1, "ok", final=True), ("turn/completed", {"result": {"outcome": "completed"}})])
    monkeypatch.setattr(bothy_device, "BothyProtocolClient", lambda **kwargs: client)
    monkeypatch.setattr(bothy_device, "_adb", lambda _serial, *args, **kwargs: (adb_calls.append(args) or ""))
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))

    state = SimpleNamespace(sample_id="already_off", input_text="hello", messages=[], metadata={"use_playground": False})
    solve = bothy_device.bothy_device_solver(
        serial="emulator-5554", android_use=False, use_playground=False, pull_log=False, artifacts_dir=str(tmp_path),
    )
    asyncio.run(solve(state, None))

    assert not any("monkey" in args for args in adb_calls)
    assert ("tools/setAndroidUse", {"on": False}) in client.calls


def test_disable_android_use_recovers_after_mid_rpc_connection_close(monkeypatch, tmp_path):
    socket_calls: list[tuple[str | None, int]] = []
    adb_calls: list[tuple[str, ...]] = []

    class KilledOnDisableClient(Client):
        def __init__(self):
            super().__init__([])
            self.closed = False

        async def connect(self, **kwargs):
            return {
                "snapshot": {
                    "sections": [
                        {"type": "preferences", "preferences": {"androidUse": {"enabled": True, "state": "CONNECTED"}}},
                    ]
                }
            }

        async def request(self, method, params, **kwargs):
            self.calls.append((method, params))
            if method == "tools/setAndroidUse" and params == {"on": False}:
                raise ConnectionError("Bothy protocol connection closed")
            return {}

    class RecoveredClient(Client):
        def __init__(self):
            super().__init__([item(1, "recovered", final=True), ("turn/completed", {"result": {"outcome": "completed"}})])
            self.closed = False

        async def connect(self, **kwargs):
            return {
                "serverInfo": {"name": "bothy", "version": "recovered"},
                "snapshot": {
                    "sections": [
                        {"type": "preferences", "preferences": {"androidUse": {"enabled": False, "state": "OFF"}}},
                    ]
                },
            }

    first_client = KilledOnDisableClient()
    second_client = RecoveredClient()
    clients = iter([first_client, second_client])

    async def fake_socket(serial, *, local_port=8791, **_kwargs):
        socket_calls.append((serial, local_port))

    async def fast_sleep(_delay):
        return None

    monkeypatch.setattr(bothy_device, "BothyProtocolClient", lambda **kwargs: next(clients))
    monkeypatch.setattr(bothy_device, "_adb", lambda _serial, *args, **kwargs: (adb_calls.append(args) or ""))
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))
    monkeypatch.setattr(bothy_device.asyncio, "sleep", fast_sleep)

    state = SimpleNamespace(sample_id="recover", input_text="hello", messages=[], metadata={"use_playground": False})
    solve = bothy_device.bothy_device_solver(
        serial="emulator-5554", android_use=False, use_playground=False, pull_log=False, artifacts_dir=str(tmp_path),
    )
    out = asyncio.run(solve(state, None))

    assert first_client.closed is True
    assert second_client.closed is True
    assert len(socket_calls) == 2
    assert sum(1 for args in adb_calls if "monkey" in args) == 2
    assert ("tools/setAndroidUse", {"on": False}) in second_client.calls
    assert out.output.completion == "recovered"
    assert out.metadata["bothy_server_info"] == {"name": "bothy", "version": "recovered"}


def test_enable_android_use_does_not_swallow_connection_error(monkeypatch, tmp_path):
    class FailingEnableClient(Client):
        async def request(self, method, params, **kwargs):
            self.calls.append((method, params))
            if method == "tools/setAndroidUse":
                raise ConnectionError("Bothy protocol connection closed")
            return {}

    async def fake_socket(*args, **kwargs):
        return None

    monkeypatch.setattr(bothy_device, "BothyProtocolClient", lambda **kwargs: FailingEnableClient([]))
    monkeypatch.setattr(bothy_device, "_adb", lambda *args, **kwargs: "")
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)

    state = SimpleNamespace(sample_id="fail_enable", input_text="hello", messages=[], metadata={"use_playground": False})
    solve = bothy_device.bothy_device_solver(
        serial="emulator-5554", android_use=True, use_playground=False, pull_log=False, artifacts_dir=str(tmp_path),
    )
    with pytest.raises(ConnectionError, match="Bothy protocol connection closed"):
        asyncio.run(solve(state, None))


def test_mcp_save_deduplicated_response_id_is_deleted_on_cleanup(monkeypatch, tmp_path):
    fs_root = tmp_path / "fs"
    fs_root.mkdir()

    class DedupResponseClient(Client):
        def __init__(self, events):
            super().__init__(events)
            self.has_mcp_snapshot = False
            self.mcp_providers: list[dict] = []

        async def connect(self, **kwargs):
            self.mcp_providers = [_make_mcp_provider("occupied_srv", "http://127.0.0.1:18767/mcp", "Occupied")]
            self.has_mcp_snapshot = True
            return {
                "snapshot": {
                    "sections": [
                        {"type": "memory", "memory": {"enabled": True}},
                        {
                            "type": "mcp",
                            "mcpProviders": list(self.mcp_providers),
                        },
                    ]
                }
            }

        async def request(self, method, params, **kwargs):
            self.calls.append((method, params))
            if method == "mcp/save":
                pref = params.get("preferredId")
                if pref == "filesystem":
                    self.mcp_providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
                    return {"id": "filesystem2"}
                if pref == "tau2_airline":
                    self.mcp_providers.append(_make_mcp_provider("tau2_airline2", params["url"], params["label"]))
                    return {"server": {"id": "tau2_airline2"}}
                if pref == "occupied_srv":
                    return {"id": "occupied_srv"}
                return {}
            if method == "mcp/delete":
                self.mcp_providers = [p for p in self.mcp_providers if p.get("id") != params.get("id")]
                return {}
            if method == "session/exportMetrics":
                return {
                    "sessionId": params.get("sessionId", "t"),
                    "schemaVersion": "metrics-export.v1",
                    "metricsJson": json.dumps({"schemaVersion": "metrics-export.v1", "lifecycle": {"lastStatus": "COMPLETED"}}),
                }
            return {"sessionId": "t"}

    async def fake_socket(*args, **kwargs):
        return None

    client = DedupResponseClient([item(1, "done", final=True), ("turn/completed", {"result": {"outcome": "completed"}})])
    monkeypatch.setattr(bothy_device, "BothyProtocolClient", lambda **kwargs: client)
    monkeypatch.setattr(bothy_device, "_adb", lambda *args, **kwargs: "")
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))

    state = SimpleNamespace(
        sample_id="mcp_dedup_resp",
        input_text="work",
        messages=[],
        metadata={
            "use_playground": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
            "extra_mcp_servers": [
                {"id": "tau2_airline", "label": "Tau2 Airline", "port": 18765, "path": "/mcp"},
                {"id": "fallback_srv", "label": "Fallback", "port": 18766, "path": "/mcp"},
                {"id": "occupied_srv", "label": "Occupied", "port": 18767, "path": "/mcp"},
            ],
        },
    )
    solve = bothy_device.bothy_device_solver(
        serial="emulator-5554", use_playground=False, pull_log=False, artifacts_dir=str(tmp_path),
    )
    asyncio.run(solve(state, None))

    deleted = [params["id"] for method, params in client.calls if method == "mcp/delete"]
    assert deleted == ["filesystem2", "tau2_airline2"]
    assert [p["id"] for p in client.mcp_providers] == ["occupied_srv"]
    assert state.metadata["mcp_cleanup_errors"] == [
        {
            "preferred_id": "fallback_srv",
            "url": "http://127.0.0.1:18766/mcp",
            "reason": "unresolved",
        },
        {
            "preferred_id": "occupied_srv",
            "url": "http://127.0.0.1:18767/mcp",
            "reason": "unresolved",
        },
    ]


def test_mcp_save_deduplicated_id_resolved_from_live_state_changed_notification(monkeypatch, tmp_path):
    """Live agent-app-server returns SaveResult(error=null) ({}) and publishes the assigned id via state/changed."""
    fs_root = tmp_path / "fs_live"
    fs_root.mkdir()
    deleted_ids: list[str] = []

    async def run_test() -> None:
        async def handle_conn(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
            providers = [
                {
                    "id": "filesystem",
                    "label": "Filesystem",
                    "enabled": True,
                    "server": {
                        "id": "filesystem",
                        "label": "Filesystem",
                        "kind": "HTTP",
                        "enabled": True,
                        "url": "http://127.0.0.1:41111/mcp",
                    },
                }
            ]

            async def send(obj: dict) -> None:
                writer.write((json.dumps(obj) + "\n").encode("utf-8"))
                await writer.drain()

            try:
                while True:
                    line = await reader.readline()
                    if not line:
                        break
                    msg = json.loads(line.decode("utf-8"))
                    method = msg.get("method")
                    req_id = msg.get("id")
                    params = msg.get("params") or {}
                    if req_id is None:
                        continue
                    if method == "initialize":
                        await send({
                            "id": req_id,
                            "result": {
                                "serverInfo": {"name": "bothy-stub"},
                                "snapshot": {
                                    "sections": [
                                        {"type": "mcp", "mcpProviders": list(providers)},
                                        {"type": "preferences", "preferences": {"androidUse": {"enabled": False, "state": "OFF"}}},
                                    ]
                                },
                            },
                        })
                    elif method == "mcp/save":
                        # First reply {} (SaveResult(error=null)), send an unrelated mcp state/changed,
                        # and then push the trailing state/changed containing deduplicated "filesystem2".
                        await send({"id": req_id, "result": {}})
                        await send({
                            "method": "state/changed",
                            "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}},
                        })
                        new_entry = {
                            "id": "filesystem2",
                            "label": params["label"],
                            "enabled": True,
                            "server": {
                                "id": "filesystem2",
                                "label": params["label"],
                                "kind": params["kind"],
                                "enabled": True,
                                "url": params["url"],
                            },
                        }
                        providers.append(new_entry)
                        await asyncio.sleep(0.02)
                        await send({
                            "method": "state/changed",
                            "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}},
                        })
                    elif method == "session/create":
                        await send({"id": req_id, "result": {"sessionId": "t-live"}})
                    elif method == "turn/start":
                        await send({"id": req_id, "result": {}})
                        await send({"method": "turn/started", "params": {"sessionId": "t-live", "turnId": "r1"}})
                        await send({
                            "method": "item/started",
                            "params": {
                                "sessionId": "t-live",
                                "item": {"type": "message", "id": 1, "role": "ASSISTANT", "content": "done", "final": True},
                            },
                        })
                        await send({
                            "method": "turn/completed",
                            "params": {"sessionId": "t-live", "turnId": "r1", "result": {"status": "COMPLETED", "outcome": "completed"}},
                        })
                    elif method == "mcp/delete":
                        deleted_ids.append(params["id"])
                        await send({"id": req_id, "result": {}})
                    else:
                        await send({"id": req_id, "result": {}})
            finally:
                writer.close()
                await writer.wait_closed()

        server = await asyncio.start_server(handle_conn, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]

        async def fake_socket(*args, **kwargs):
            return None

        monkeypatch.setattr(bothy_device, "_adb", lambda *args, **kwargs: "")
        monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
        monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))

        state = SimpleNamespace(
            sample_id="mcp_live_state",
            input_text="check files",
            messages=[],
            metadata={
                "use_playground": False,
                "android_use": False,
                "filesystem_root": str(fs_root),
                "filesystem_server_id": "filesystem",
            },
        )
        solve = bothy_device.bothy_device_solver(
            serial="emulator-5554", port=port, android_use=False, use_playground=False, pull_log=False, artifacts_dir=str(tmp_path),
        )
        try:
            out = await solve(state, None)
            assert out.output.completion == "done"
        finally:
            server.close()
            await server.wait_closed()

    asyncio.run(run_test())
    assert deleted_ids == ["filesystem2"]


def _make_mcp_provider(provider_id: str, url: str, label: str = "Filesystem") -> dict:
    return {
        "id": provider_id,
        "label": label,
        "enabled": True,
        "server": {
            "id": provider_id,
            "label": label,
            "kind": "HTTP",
            "enabled": True,
            "url": url,
        },
    }


def _run_live_mcp_protocol_scenario(
    monkeypatch,
    tmp_path,
    *,
    initial_providers: list[dict],
    on_mcp_save,
    metadata: dict,
    on_turn_start=None,
    on_mcp_delete=None,
    on_thread_start=None,
    on_memory_set_enabled=None,
    memory_state: dict[str, bool] | None = None,
    providers_out: list[dict] | None = None,
):
    """Run bothy_device_solver against a real local JSON-RPC TCP server to test live MCP lifecycle."""
    providers = [dict(p) for p in initial_providers]
    deleted_ids: list[str] = []
    initialize_count = 0

    async def run_test():
        nonlocal initialize_count

        async def handle_conn(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
            nonlocal initialize_count

            async def send(obj: dict) -> None:
                writer.write((json.dumps(obj) + "\n").encode("utf-8"))
                await writer.drain()

            try:
                while True:
                    line = await reader.readline()
                    if not line:
                        break
                    msg = json.loads(line.decode("utf-8"))
                    method = msg.get("method")
                    req_id = msg.get("id")
                    params = msg.get("params") or {}
                    if req_id is None:
                        continue
                    if method == "initialize":
                        initialize_count += 1
                        sections = [
                            {"type": "mcp", "mcpProviders": list(providers)},
                            {"type": "preferences", "preferences": {"androidUse": {"enabled": False, "state": "OFF"}}},
                        ]
                        if memory_state is not None:
                            sections.append({"type": "memory", "memory": {"enabled": memory_state["enabled"]}})
                        await send({
                            "id": req_id,
                            "result": {
                                "serverInfo": {"name": "bothy-stub"},
                                "snapshot": {
                                    "sections": sections,
                                },
                            },
                        })
                    elif method == "memory/setEnabled":
                        if on_memory_set_enabled is not None:
                            keep_open = await on_memory_set_enabled(
                                req_id, params, memory_state, send, writer, initialize_count
                            )
                            if keep_open is False:
                                break
                        else:
                            if memory_state is not None:
                                memory_state["enabled"] = bool(params.get("on"))
                            await send({"id": req_id, "result": {}})
                    elif method == "mcp/save":
                        keep_open = await on_mcp_save(req_id, params, providers, send)
                        if keep_open is False:
                            break
                    elif method == "session/create":
                        if on_thread_start is not None:
                            keep_open = await on_thread_start(req_id, params, providers, send, initialize_count)
                            if keep_open is False:
                                break
                        else:
                            await send({"id": req_id, "result": {"sessionId": "t-live"}})
                    elif method == "turn/start":
                        if on_turn_start is not None:
                            await on_turn_start(providers, send)
                        await send({"id": req_id, "result": {}})
                        await send({"method": "turn/started", "params": {"sessionId": "t-live", "turnId": "r1"}})
                        await send({
                            "method": "item/started",
                            "params": {
                                "sessionId": "t-live",
                                "item": {"type": "message", "id": 1, "role": "ASSISTANT", "content": "done", "final": True},
                            },
                        })
                        await send({
                            "method": "turn/completed",
                            "params": {"sessionId": "t-live", "turnId": "r1", "result": {"status": "COMPLETED", "outcome": "completed"}},
                        })
                    elif method == "mcp/delete":
                        if on_mcp_delete is not None:
                            keep_open = await on_mcp_delete(req_id, params, providers, send, initialize_count)
                            if keep_open is False:
                                break
                        else:
                            deleted_ids.append(params["id"])
                            providers[:] = [p for p in providers if p.get("id") != params["id"]]
                            await send({"id": req_id, "result": {}})
                    else:
                        await send({"id": req_id, "result": {}})
            finally:
                writer.close()
                try:
                    await writer.wait_closed()
                except Exception:
                    pass

        server = await asyncio.start_server(handle_conn, "127.0.0.1", 0)
        port = server.sockets[0].getsockname()[1]

        async def fake_socket(*args, **kwargs):
            return None

        monkeypatch.setattr(bothy_device, "_adb", lambda *args, **kwargs: "")
        monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
        monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))

        state = SimpleNamespace(
            sample_id="mcp_live_scenario",
            input_text="check files",
            messages=[],
            metadata=dict(metadata),
        )
        solve = bothy_device.bothy_device_solver(
            serial="emulator-5554",
            port=port,
            android_use=False,
            use_playground=False,
            pull_log=False,
            artifacts_dir=str(tmp_path),
        )
        error: Exception | None = None
        try:
            await solve(state, None)
        except Exception as exc:
            error = exc
        finally:
            server.close()
            await server.wait_closed()
        return state, error

    state, error = asyncio.run(run_test())
    if providers_out is not None:
        providers_out[:] = list(providers)
    return state, error, deleted_ids, [p["id"] for p in providers], initialize_count


def test_mcp_cleanup_delayed_state_changed_after_deadline_deletes_only_new_id(monkeypatch, tmp_path):
    """R6-05 scenario 2a: delayed state/changed after wait deadline must not delete preexisting 'filesystem'."""
    fs_root = tmp_path / "fs_delayed"
    fs_root.mkdir()
    monkeypatch.setattr(bothy_device, "_MCP_STATE_WAIT_SECONDS", 0.02)
    pending_entry: list[dict] = []

    async def on_save(req_id, params, _providers, send):
        await send({"id": req_id, "result": {}})
        pending_entry.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))

    async def on_turn_start(providers, send):
        # Arrives well after _save_temp_mcp_server's wait deadline, during turn execution.
        providers.extend(pending_entry)
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    state, error, deleted_ids, remaining_ids, _init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        on_turn_start=on_turn_start,
        metadata={
            "use_playground": False,
            "android_use": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert error is None
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_mcp_cleanup_reconciles_via_refreshed_snapshot_when_notification_never_arrives(monkeypatch, tmp_path):
    """R6-05 scenario 2b: if state/changed never arrives, cleanup reconnects for a fresh snapshot."""
    fs_root = tmp_path / "fs_refresh"
    fs_root.mkdir()
    monkeypatch.setattr(bothy_device, "_MCP_STATE_WAIT_SECONDS", 0.02)

    async def on_save(req_id, params, providers, send):
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"id": req_id, "result": {}})

    state, error, deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        metadata={
            "use_playground": False,
            "android_use": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert error is None
    assert init_count == 2
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_mcp_cleanup_ignores_unrelated_provider_appearing_first_during_wait(monkeypatch, tmp_path):
    """R6-05 scenario 3: unrelated provider with different URL appearing first must never be deleted."""
    fs_root = tmp_path / "fs_unrelated"
    fs_root.mkdir()

    async def on_save(req_id, params, providers, send):
        await send({"id": req_id, "result": {}})
        providers.append(_make_mcp_provider("unrelated", "http://127.0.0.1:49999/mcp", label="Other"))
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})
        await asyncio.sleep(0.02)
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    state, error, deleted_ids, remaining_ids, _init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        metadata={
            "use_playground": False,
            "android_use": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert error is None
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem", "unrelated"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_mcp_cleanup_preserves_preexisting_provider_sharing_same_url(monkeypatch, tmp_path):
    """R6-05 scenario 4: preexisting provider sharing the exact temp URL must never be deleted."""
    shared_port = 18777
    shared_url = f"http://127.0.0.1:{shared_port}/mcp"

    async def on_save(req_id, params, providers, send):
        assert params["url"] == shared_url
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"id": req_id, "result": {}})
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    state, error, deleted_ids, remaining_ids, _init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", shared_url)],
        on_mcp_save=on_save,
        metadata={
            "use_playground": False,
            "android_use": False,
            "extra_mcp_servers": [
                {"id": "filesystem", "label": "Filesystem", "port": shared_port, "path": "/mcp"},
            ],
        },
    )
    assert error is None
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_mcp_cleanup_leaves_ambiguous_new_providers_untouched_and_records_error(monkeypatch, tmp_path):
    """R6-05 ambiguity safety: two new providers matching the same temp URL are left untouched and reported."""
    shared_port = 18778
    shared_url = f"http://127.0.0.1:{shared_port}/mcp"
    monkeypatch.setattr(bothy_device, "_MCP_STATE_WAIT_SECONDS", 0.02)

    async def on_save(req_id, params, providers, send):
        providers.append(_make_mcp_provider("dup_a", params["url"], params["label"]))
        providers.append(_make_mcp_provider("dup_b", params["url"], params["label"]))
        await send({"id": req_id, "result": {}})
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    state, error, deleted_ids, remaining_ids, _init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        metadata={
            "use_playground": False,
            "android_use": False,
            "extra_mcp_servers": [
                {"id": "filesystem", "label": "Filesystem", "port": shared_port, "path": "/mcp"},
            ],
        },
    )
    assert error is None
    assert deleted_ids == []
    assert remaining_ids == ["filesystem", "dup_a", "dup_b"]
    assert state.metadata["mcp_cleanup_errors"] == [
        {
            "preferred_id": "filesystem",
            "url": shared_url,
            "reason": "ambiguous",
            "candidate_ids": ["dup_a", "dup_b"],
        }
    ]


def test_mcp_save_timeout_reconciles_and_deletes_leaked_temp_server(monkeypatch, tmp_path):
    """R6-07: if mcp/save persists a server and times out before replying, cleanup still deletes ONLY it."""
    fs_root = tmp_path / "fs_timeout"
    fs_root.mkdir()
    monkeypatch.setattr(bothy_device, "_MCP_SAVE_TIMEOUT_SECONDS", 0.05)

    async def on_save(_req_id, params, providers, send):
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})
        # Deliberately omit the JSON-RPC response for mcp/save so client.request times out.

    state, error, deleted_ids, remaining_ids, _init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        metadata={
            "use_playground": False,
            "android_use": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert isinstance(error, TimeoutError)
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_mcp_save_dropped_connection_reconciles_via_refresh_and_deletes_leaked_server(monkeypatch, tmp_path):
    """R6-07: if mcp/save persists and drops the socket without replying or notifying, cleanup reconnects and deletes it."""
    fs_root = tmp_path / "fs_drop"
    fs_root.mkdir()

    async def on_save(_req_id, params, providers, _send):
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        return False

    state, error, deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        metadata={
            "use_playground": False,
            "android_use": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert isinstance(error, ConnectionError)
    assert init_count == 2
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_protocol_client_close_and_android_use_recovery_survive_connection_reset(monkeypatch, tmp_path):
    """R6-06: real BothyProtocolClient + StreamReader.set_exception(ConnectionResetError) closes cleanly and recovers."""

    class ScriptedWriter:
        def __init__(self, reader: asyncio.StreamReader, on_message):
            self.reader = reader
            self.on_message = on_message
            self.closed = False
            self.wait_closed_called = False
            self._buf = bytearray()

        def write(self, data: bytes) -> None:
            self._buf.extend(data)
            while b"\n" in self._buf:
                raw, _, rest = self._buf.partition(b"\n")
                self._buf = bytearray(rest)
                self.on_message(json.loads(raw.decode("utf-8")), self.reader)

        async def drain(self) -> None:
            return None

        def close(self) -> None:
            self.closed = True

        async def wait_closed(self) -> None:
            self.wait_closed_called = True

    def feed_json(reader: asyncio.StreamReader, obj: dict) -> None:
        reader.feed_data((json.dumps(obj) + "\n").encode("utf-8"))

    # Part 1: direct BothyProtocolClient.close() after StreamReader receives ConnectionResetError is clean and idempotent.
    async def check_direct_close() -> None:
        reader = asyncio.StreamReader()
        writer = ScriptedWriter(reader, lambda _msg, _r: None)
        client = bothy_device.BothyProtocolClient(port=8791)
        client._reader = reader
        client._writer = writer
        client._reader_task = asyncio.create_task(client._read_loop())
        await asyncio.sleep(0)
        reader.set_exception(ConnectionResetError(104, "Connection reset by peer"))
        await asyncio.sleep(0)
        await client.close()
        await client.close()
        assert writer.closed is True
        assert writer.wait_closed_called is True

    asyncio.run(check_direct_close())

    # Part 2: end-to-end AndroidUse disable recovery when ConnectionResetError hits during tools/setAndroidUse.
    writers: list[ScriptedWriter] = []
    adb_calls: list[tuple[str, ...]] = []
    socket_calls: list[int] = []

    def on_first_conn(msg: dict, reader: asyncio.StreamReader) -> None:
        method = msg.get("method")
        req_id = msg.get("id")
        if method == "initialize":
            feed_json(reader, {
                "id": req_id,
                "result": {
                    "serverInfo": {"name": "bothy", "version": "before-reset"},
                    "snapshot": {
                        "sections": [
                            {"type": "preferences", "preferences": {"androidUse": {"enabled": True, "state": "CONNECTED"}}},
                        ]
                    },
                },
            })
        elif method == "tools/setAndroidUse":
            reader.set_exception(ConnectionResetError(104, "Connection reset by peer"))

    def on_second_conn(msg: dict, reader: asyncio.StreamReader) -> None:
        method = msg.get("method")
        req_id = msg.get("id")
        if req_id is None:
            return
        if method == "initialize":
            feed_json(reader, {
                "id": req_id,
                "result": {
                    "serverInfo": {"name": "bothy", "version": "after-reset"},
                    "snapshot": {
                        "sections": [
                            {"type": "preferences", "preferences": {"androidUse": {"enabled": False, "state": "OFF"}}},
                        ]
                    },
                },
            })
        elif method == "session/create":
            feed_json(reader, {"id": req_id, "result": {"sessionId": "t-recovered"}})
        elif method == "turn/start":
            feed_json(reader, {"id": req_id, "result": {}})
            feed_json(reader, {"method": "turn/started", "params": {"sessionId": "t-recovered", "turnId": "r1"}})
            feed_json(reader, {
                "method": "item/started",
                "params": {
                    "sessionId": "t-recovered",
                    "item": {"type": "message", "id": 1, "role": "ASSISTANT", "content": "recovered-ok", "final": True},
                },
            })
            feed_json(reader, {
                "method": "turn/completed",
                "params": {"sessionId": "t-recovered", "turnId": "r1", "result": {"status": "COMPLETED", "outcome": "completed"}},
            })
        else:
            feed_json(reader, {"id": req_id, "result": {}})

    handlers = iter([on_first_conn, on_second_conn])

    async def fake_open_connection(_host, _port, **_kwargs):
        reader = asyncio.StreamReader()
        writer = ScriptedWriter(reader, next(handlers))
        writers.append(writer)
        return reader, writer

    async def fake_socket(_serial, *, local_port=8791, **_kwargs):
        socket_calls.append(local_port)

    async def fast_sleep(_delay):
        return None

    monkeypatch.setattr(bothy_device.asyncio, "open_connection", fake_open_connection)
    monkeypatch.setattr(bothy_device, "_adb", lambda _serial, *args, **kwargs: (adb_calls.append(args) or ""))
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))
    monkeypatch.setattr(bothy_device.asyncio, "sleep", fast_sleep)

    state = SimpleNamespace(sample_id="reset_recover", input_text="hello", messages=[], metadata={"use_playground": False})
    solve = bothy_device.bothy_device_solver(
        serial="emulator-5554",
        android_use=False,
        use_playground=False,
        pull_log=False,
        artifacts_dir=str(tmp_path),
    )
    out = asyncio.run(solve(state, None))

    assert len(writers) == 2
    assert all(w.closed and w.wait_closed_called for w in writers)
    assert len(socket_calls) == 2
    assert sum(1 for args in adb_calls if "monkey" in args) == 2
    assert out.output.completion == "recovered-ok"
    assert out.metadata["bothy_server_info"] == {"name": "bothy", "version": "after-reset"}


def test_solver_finally_removes_reverse_ports_and_stops_local_servers_when_close_fails(monkeypatch, tmp_path):
    """R6-06: ADB reverse removal and local MCP server shutdown must run even if client.close() raises."""
    fs_root = tmp_path / "fs_teardown"
    fs_root.mkdir()
    adb_calls: list[tuple[str, ...]] = []
    started_servers: list[object] = []

    class BrokenCloseClient(Client):
        async def close(self):
            raise RuntimeError("broken close")

    real_make_fs = bothy_device.make_filesystem_mcp_server

    def tracking_make_fs(*args, **kwargs):
        srv = real_make_fs(*args, **kwargs)
        started_servers.append(srv)
        return srv

    async def fake_socket(*args, **kwargs):
        return None

    client = BrokenCloseClient([item(1, "done", final=True), ("turn/completed", {"result": {"outcome": "completed"}})])
    monkeypatch.setattr(bothy_device, "BothyProtocolClient", lambda **kwargs: client)
    monkeypatch.setattr(bothy_device, "_adb", lambda _serial, *args, **kwargs: (adb_calls.append(args) or ""))
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))
    monkeypatch.setattr(bothy_device, "make_filesystem_mcp_server", tracking_make_fs)

    state = SimpleNamespace(
        sample_id="teardown_guard",
        input_text="hello",
        messages=[],
        metadata={"use_playground": False, "filesystem_root": str(fs_root)},
    )
    solve = bothy_device.bothy_device_solver(
        serial="emulator-5554",
        ollama_port=11434,
        use_playground=False,
        pull_log=False,
        artifacts_dir=str(tmp_path),
    )
    with pytest.raises(RuntimeError, match="broken close"):
        asyncio.run(solve(state, None))

    assert len(started_servers) == 1
    srv = started_servers[0]
    assert srv._httpd is None
    removed_ports = [args[-1] for args in adb_calls if len(args) >= 3 and args[0] == "reverse" and args[1] == "--remove"]
    assert "tcp:11434" in removed_ports
    assert len(removed_ports) == 2


def test_budget_zero_cost_qwen4_and_local_profiles(tmp_path):
    metrics = {"tokens": {"uncached_input": 200_000, "cache_read": 800_000, "output": 50_000}}
    assert "qwen4" in PRICE_PROFILES_CNY
    assert "local" in PRICE_PROFILES_CNY
    assert estimate_cost_cny(metrics, "qwen4") == 0.0
    assert estimate_cost_cny(metrics, "local") == 0.0
    assert estimate_cost_cny(metrics, "ollama") == 0.0
    assert estimate_cost_cny(metrics, "deepseek-flash") > 0.0

    ledger = tmp_path / "budget_ledger.json"
    guard = RunBudgetGuard(max_cost_cny=1.0, ledger_path=ledger, price_profile="qwen4")
    sample_cny, total_cny = guard.record_sample("s1", metrics)
    assert (sample_cny, total_cny) == (0.0, 0.0)
    guard.check_before_sample("s2")
    saved = json.loads(ledger.read_text(encoding="utf-8"))
    assert saved["price_profile"] == "qwen4"
    assert saved["total_cny"] == 0.0


def test_external_tasks_forward_price_profile(monkeypatch):
    """R6-08 & R6-09: price_profile forwarding works without external/ datasets and preserves positional order."""
    seen: dict[str, dict] = {}

    def capture(name: str):
        def fake_solver(**kwargs):
            seen[name] = kwargs
            return lambda state, _gen: state

        return fake_solver

    def fake_samples(prefix: str):
        return lambda *_args, **_kwargs: [Sample(id=f"{prefix}_1", input="stub", metadata={})]

    monkeypatch.setattr(mcpmark_external, "discover_mcpmark_filesystem_samples", fake_samples("mcpmark"))
    monkeypatch.setattr(beam_external, "discover_beam_samples", fake_samples("beam"))
    monkeypatch.setattr(aw, "discover_android_world_samples", fake_samples("aw"))
    monkeypatch.setattr(tau2_external, "discover_tau2_samples", fake_samples("tau2"))

    monkeypatch.setattr(mcpmark_external, "bothy_device_solver", capture("mcpmark_filesystem"))
    monkeypatch.setattr(beam_external, "bothy_device_solver", capture("beam_100k"))
    monkeypatch.setattr(aw, "bothy_device_solver", capture("android_world"))
    monkeypatch.setattr(tau2_external, "run_tau2_episode", capture("tau2_bench"))

    mcpmark_external.mcpmark_filesystem(suite="smoke", price_profile="qwen4")
    beam_external.beam_100k(suite="smoke", price_profile="qwen4")
    aw.android_world(suite="smoke", price_profile="qwen4")
    tau2_external.tau2_bench(suite="smoke", price_profile="qwen4")

    for task_name in ("mcpmark_filesystem", "beam_100k", "android_world", "tau2_bench"):
        assert seen[task_name]["price_profile"] == "qwen4"

    # Also verify default matches bothy_full ("deepseek-flash").
    seen.clear()
    mcpmark_external.mcpmark_filesystem(suite="smoke")
    beam_external.beam_100k(suite="smoke")
    aw.android_world(suite="smoke")
    tau2_external.tau2_bench(suite="smoke")
    for task_name in ("mcpmark_filesystem", "beam_100k", "android_world", "tau2_bench"):
        assert seen[task_name]["price_profile"] == "deepseek-flash"

    # R6-09: price_profile must be last so pre-existing positional call sites stay backward-compatible.
    for fn in (
        mcpmark_external.mcpmark_filesystem,
        beam_external.beam_100k,
        aw.android_world,
        tau2_external.tau2_bench,
    ):
        assert list(inspect.signature(fn).parameters)[-1] == "price_profile"

    seen.clear()
    mcpmark_external.mcpmark_filesystem("smoke", "s1", 8791, "pkg", "prof", "mod", "var", 100.0, 11434, "/tmp/m", 321.0)
    beam_external.beam_100k("smoke", "s1", 8791, "pkg", "prof", "mod", "var", 100.0, 11434, "/tmp/b", 321.0, "lexical_fallback", 65536)
    aw.android_world("smoke", 30, "s1", 8554, 8791, "pkg", "prof", "mod", "var", 100.0, 11434, "/tmp/a", 321.0)
    tau2_external.tau2_bench("smoke", "s1", 8791, "pkg", "prof", "mod", "var", 100.0, 11434, "/tmp/t", 321.0, None, 6)
    for task_name in ("mcpmark_filesystem", "beam_100k", "android_world", "tau2_bench"):
        assert seen[task_name]["ollama_port"] == 11434
        assert seen[task_name]["turn_timeout_seconds"] == 321.0
        assert seen[task_name]["price_profile"] == "deepseek-flash"
    assert seen["tau2_bench"]["max_user_replies"] == 6


def test_tau2_episode_forwards_price_profile_to_device_solver(monkeypatch, tmp_path):
    tau2_device_kwargs: dict = {}

    class FakeSession:
        policy = "policy"
        transferred = False

        def __init__(self, _domain, _task):
            pass

        def start(self):
            return 19876

        def stop(self):
            pass

        def evaluate(self, _text):
            return True, {"db_match": True}

    def fake_tau2_device_solver(**kwargs):
        tau2_device_kwargs.update(kwargs)

        async def inner(state, _gen):
            state.metadata["turn_records"] = [{"final_answer": "ok"}]
            return state

        return inner

    monkeypatch.setattr(tau2_external, "load_tau2_domain", lambda _d: (None, [SimpleNamespace(user_scenario="s")]))
    monkeypatch.setattr(tau2_external, "Tau2McpSession", FakeSession)
    monkeypatch.setattr(tau2_external, "ScenarioUser", lambda _s: SimpleNamespace(opening="hi"))
    monkeypatch.setattr(tau2_external, "bothy_device_solver", fake_tau2_device_solver)

    solve = tau2_external.run_tau2_episode(
        user_model=None,
        max_user_replies=2,
        artifacts_dir=str(tmp_path),
        price_profile="qwen4",
    )
    state = SimpleNamespace(metadata={"domain": "airline", "tau2_task_index": 0})
    asyncio.run(solve(state, None))
    assert tau2_device_kwargs["price_profile"] == "qwen4"


def test_mcp_cleanup_skips_delete_when_temp_provider_replaced_before_cleanup(monkeypatch, tmp_path):
    """R7-01 repro 1: replacing filesystem2 with a different URL before cleanup must issue 0 deletes."""
    fs_root = tmp_path / "fs_replaced"
    fs_root.mkdir()
    replacement_url = "https://user-replacement.example.com/mcp"
    saved_url: list[str] = []
    providers_out: list[dict] = []

    async def on_save(req_id, params, providers, send):
        saved_url.append(params["url"])
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"id": req_id, "result": {}})
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    async def on_turn_start(providers, send):
        providers[:] = [
            _make_mcp_provider("filesystem2", replacement_url, "User Replacement")
            if p.get("id") == "filesystem2"
            else p
            for p in providers
        ]
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    state, error, deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        on_turn_start=on_turn_start,
        providers_out=providers_out,
        metadata={
            "use_playground": False,
            "android_use": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert error is None
    assert init_count == 1
    assert deleted_ids == []
    assert remaining_ids == ["filesystem", "filesystem2"]
    fs2 = next(p for p in providers_out if p["id"] == "filesystem2")
    assert fs2["server"]["url"] == replacement_url
    assert state.metadata["mcp_cleanup_errors"] == [
        {
            "id": "filesystem2",
            "preferred_id": "filesystem",
            "url": saved_url[0],
            "observed_url": replacement_url,
            "reason": "ownership_changed",
        }
    ]


def test_mcp_cleanup_skips_retry_delete_when_reconnected_provider_url_changed(monkeypatch, tmp_path):
    """R7-01 repro 2: if first mcp/delete drops and reconnect sees a different URL at filesystem2, do not retry delete."""
    fs_root = tmp_path / "fs_retry_replaced"
    fs_root.mkdir()
    replacement_url = "https://user-replacement.example.com/mcp"
    saved_url: list[str] = []
    delete_attempts: list[tuple[int, str]] = []
    providers_out: list[dict] = []

    async def on_save(req_id, params, providers, send):
        saved_url.append(params["url"])
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"id": req_id, "result": {}})
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    async def on_delete(req_id, params, providers, send, conn_num):
        delete_attempts.append((conn_num, params["id"]))
        if conn_num == 1:
            providers[:] = [
                _make_mcp_provider("filesystem2", replacement_url, "User Replacement")
                if p.get("id") == "filesystem2"
                else p
                for p in providers
            ]
            return False
        providers[:] = [p for p in providers if p.get("id") != params["id"]]
        await send({"id": req_id, "result": {}})
        return True

    state, error, _deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        on_mcp_delete=on_delete,
        providers_out=providers_out,
        metadata={
            "use_playground": False,
            "android_use": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert error is None
    assert init_count == 2
    assert delete_attempts == [(1, "filesystem2")]
    assert remaining_ids == ["filesystem", "filesystem2"]
    fs2 = next(p for p in providers_out if p["id"] == "filesystem2")
    assert fs2["server"]["url"] == replacement_url
    assert state.metadata["mcp_cleanup_errors"] == [
        {
            "id": "filesystem2",
            "preferred_id": "filesystem",
            "url": saved_url[0],
            "observed_url": replacement_url,
            "reason": "ownership_changed",
        }
    ]


def test_mcp_cleanup_treats_absent_provider_on_reconnect_as_cleanly_gone(monkeypatch, tmp_path):
    """R7-01: if first mcp/delete actually deleted filesystem2 before dropping, reconnect skips retry with no error."""
    fs_root = tmp_path / "fs_retry_absent"
    fs_root.mkdir()
    delete_attempts: list[tuple[int, str]] = []

    async def on_save(req_id, params, providers, send):
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"id": req_id, "result": {}})
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    async def on_delete(req_id, params, providers, send, conn_num):
        delete_attempts.append((conn_num, params["id"]))
        providers[:] = [p for p in providers if p.get("id") != params["id"]]
        if conn_num == 1:
            return False
        await send({"id": req_id, "result": {}})
        return True

    state, error, _deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        on_mcp_delete=on_delete,
        metadata={
            "use_playground": False,
            "android_use": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert error is None
    assert init_count == 2
    assert delete_attempts == [(1, "filesystem2")]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_protocol_client_truncated_eof_frame_closes_cleanly_and_recovers_android_use(monkeypatch, tmp_path):
    """R7-06: truncated JSON-RPC frame at EOF fails pending request with ConnectionError, closes cleanly, and recovers."""

    class ScriptedWriter:
        def __init__(self, reader: asyncio.StreamReader, on_message):
            self.reader = reader
            self.on_message = on_message
            self.closed = False
            self.wait_closed_called = False
            self._buf = bytearray()

        def write(self, data: bytes) -> None:
            self._buf.extend(data)
            while b"\n" in self._buf:
                raw, _, rest = self._buf.partition(b"\n")
                self._buf = bytearray(rest)
                self.on_message(json.loads(raw.decode("utf-8")), self.reader)

        async def drain(self) -> None:
            return None

        def close(self) -> None:
            self.closed = True

        async def wait_closed(self) -> None:
            self.wait_closed_called = True

    def feed_json(reader: asyncio.StreamReader, obj: dict) -> None:
        reader.feed_data((json.dumps(obj) + "\n").encode("utf-8"))

    # Part 1: direct BothyProtocolClient fed truncated JSON-RPC frame + EOF fails pending request with ConnectionError
    # and closes cleanly without raising JSONDecodeError.
    async def check_direct_truncated_eof() -> None:
        reader = asyncio.StreamReader()

        def on_msg(_msg: dict, r: asyncio.StreamReader) -> None:
            r.feed_data(b'{"id": 1, "res')
            r.feed_eof()

        writer = ScriptedWriter(reader, on_msg)
        client = bothy_device.BothyProtocolClient(port=8791)
        client._reader = reader
        client._writer = writer
        client._reader_task = asyncio.create_task(client._read_loop())
        with pytest.raises(ConnectionError, match="Truncated JSON-RPC frame at EOF"):
            await client.request("tools/setAndroidUse", {"on": False})
        await client.close()
        await client.close()
        assert writer.closed is True
        assert writer.wait_closed_called is True

    asyncio.run(check_direct_truncated_eof())

    # Part 2: end-to-end AndroidUse disable recovery when peer disconnects mid-line during tools/setAndroidUse.
    writers: list[ScriptedWriter] = []
    adb_calls: list[tuple[str, ...]] = []
    socket_calls: list[int] = []

    def on_first_conn(msg: dict, reader: asyncio.StreamReader) -> None:
        method = msg.get("method")
        req_id = msg.get("id")
        if method == "initialize":
            feed_json(reader, {
                "id": req_id,
                "result": {
                    "serverInfo": {"name": "bothy", "version": "before-truncated-eof"},
                    "snapshot": {
                        "sections": [
                            {"type": "preferences", "preferences": {"androidUse": {"enabled": True, "state": "CONNECTED"}}},
                        ]
                    },
                },
            })
        elif method == "tools/setAndroidUse":
            reader.feed_data(b'{"id": 1, "res')
            reader.feed_eof()

    def on_second_conn(msg: dict, reader: asyncio.StreamReader) -> None:
        method = msg.get("method")
        req_id = msg.get("id")
        if req_id is None:
            return
        if method == "initialize":
            feed_json(reader, {
                "id": req_id,
                "result": {
                    "serverInfo": {"name": "bothy", "version": "after-truncated-eof"},
                    "snapshot": {
                        "sections": [
                            {"type": "preferences", "preferences": {"androidUse": {"enabled": False, "state": "OFF"}}},
                        ]
                    },
                },
            })
        elif method == "session/create":
            feed_json(reader, {"id": req_id, "result": {"sessionId": "t-recovered"}})
        elif method == "turn/start":
            feed_json(reader, {"id": req_id, "result": {}})
            feed_json(reader, {"method": "turn/started", "params": {"sessionId": "t-recovered", "turnId": "r1"}})
            feed_json(reader, {
                "method": "item/started",
                "params": {
                    "sessionId": "t-recovered",
                    "item": {"type": "message", "id": 1, "role": "ASSISTANT", "content": "recovered-truncated", "final": True},
                },
            })
            feed_json(reader, {
                "method": "turn/completed",
                "params": {"sessionId": "t-recovered", "turnId": "r1", "result": {"status": "COMPLETED", "outcome": "completed"}},
            })
        else:
            feed_json(reader, {"id": req_id, "result": {}})

    handlers = iter([on_first_conn, on_second_conn])

    async def fake_open_connection(_host, _port, **_kwargs):
        reader = asyncio.StreamReader()
        writer = ScriptedWriter(reader, next(handlers))
        writers.append(writer)
        return reader, writer

    async def fake_socket(_serial, *, local_port=8791, **_kwargs):
        socket_calls.append(local_port)

    async def fast_sleep(_delay):
        return None

    monkeypatch.setattr(bothy_device.asyncio, "open_connection", fake_open_connection)
    monkeypatch.setattr(bothy_device, "_adb", lambda _serial, *args, **kwargs: (adb_calls.append(args) or ""))
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))
    monkeypatch.setattr(bothy_device.asyncio, "sleep", fast_sleep)

    state = SimpleNamespace(sample_id="truncated_recover", input_text="hello", messages=[], metadata={"use_playground": False})
    solve = bothy_device.bothy_device_solver(
        serial="emulator-5554",
        android_use=False,
        use_playground=False,
        pull_log=False,
        artifacts_dir=str(tmp_path),
    )
    out = asyncio.run(solve(state, None))

    assert len(writers) == 2
    assert all(w.closed and w.wait_closed_called for w in writers)
    assert len(socket_calls) == 2
    assert sum(1 for args in adb_calls if "monkey" in args) == 2
    assert out.output.completion == "recovered-truncated"
    assert out.metadata["bothy_server_info"] == {"name": "bothy", "version": "after-truncated-eof"}


def test_protocol_client_malformed_complete_line_surfaces_json_decode_error_and_closes_writer():
    """R7-06 control: a malformed complete newline-terminated frame must still report JSONDecodeError and close writer."""

    class RecordingWriter:
        def __init__(self, reader: asyncio.StreamReader) -> None:
            self.reader = reader
            self.closed = False
            self.wait_closed_called = False

        def write(self, _data: bytes) -> None:
            self.reader.feed_data(b"not-json\n")

        async def drain(self) -> None:
            return None

        def close(self) -> None:
            self.closed = True

        async def wait_closed(self) -> None:
            self.wait_closed_called = True

    async def run_check() -> None:
        reader = asyncio.StreamReader()
        writer = RecordingWriter(reader)
        client = bothy_device.BothyProtocolClient(port=8791)
        client._reader = reader
        client._writer = writer
        client._reader_task = asyncio.create_task(client._read_loop())
        with pytest.raises(json.JSONDecodeError):
            await client.request("ping", {})
        with pytest.raises(json.JSONDecodeError):
            await client.close()
        assert writer.closed is True
        assert writer.wait_closed_called is True

    asyncio.run(run_check())


def test_cleanup_reconnects_once_to_restore_memory_and_delete_leaked_temp_mcp(monkeypatch, tmp_path):
    """R7-07 repro 1: dropped mcp/save reconnects ONCE to restore user memory and delete the leaked temp MCP server."""
    fs_root = tmp_path / "fs_mem_drop"
    fs_root.mkdir()
    memory_state = {"enabled": True}

    async def on_save(_req_id, params, providers, _send):
        assert memory_state["enabled"] is False
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        return False

    state, error, deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        memory_state=memory_state,
        metadata={
            "use_playground": False,
            "android_use": False,
            "isolate_user_memory": True,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert isinstance(error, ConnectionError)
    assert init_count == 2
    assert memory_state["enabled"] is True
    assert "user_memory_restore_error" not in state.metadata
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_cleanup_reconnects_to_restore_memory_with_zero_temp_mcps(monkeypatch, tmp_path):
    """R7-07 repro 2: connection drop with zero temp MCP registrations still reconnects to restore user memory."""
    memory_state = {"enabled": True}

    async def on_save(_req_id, _params, _providers, _send):
        raise AssertionError("No mcp/save should be issued when there are zero temporary MCP registrations")

    async def on_thread_start(_req_id, _params, _providers, _send, _conn_num):
        assert memory_state["enabled"] is False
        return False

    state, error, deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[],
        on_mcp_save=on_save,
        on_thread_start=on_thread_start,
        memory_state=memory_state,
        metadata={
            "use_playground": False,
            "android_use": False,
            "isolate_user_memory": True,
        },
    )
    assert isinstance(error, ConnectionError)
    assert init_count == 2
    assert memory_state["enabled"] is True
    assert "user_memory_restore_error" not in state.metadata
    assert deleted_ids == []
    assert remaining_ids == []


def test_connect_preserves_state_changed_over_initialize_and_skips_stale_retry_delete(monkeypatch, tmp_path):
    """R8-01: initialize reply + replacement state/changed in a single feed_data must not clobber newer ownership."""

    class ScriptedWriter:
        def __init__(self, reader: asyncio.StreamReader, on_message):
            self.reader = reader
            self.on_message = on_message
            self.closed = False
            self.wait_closed_called = False
            self._buf = bytearray()

        def write(self, data: bytes) -> None:
            self._buf.extend(data)
            while b"\n" in self._buf:
                raw, _, rest = self._buf.partition(b"\n")
                self._buf = bytearray(rest)
                self.on_message(json.loads(raw.decode("utf-8")), self.reader)

        async def drain(self) -> None:
            return None

        def close(self) -> None:
            self.closed = True

        async def wait_closed(self) -> None:
            self.wait_closed_called = True

    def encode_frames(*objs: dict) -> bytes:
        return "".join(json.dumps(obj) + "\n" for obj in objs).encode("utf-8")

    replacement_url = "https://user-replacement.example.com/mcp"

    # Part 1: direct BothyProtocolClient.connect() preserves state/changed delivered with initialize reply.
    async def check_direct_connect() -> None:
        old_url = "http://127.0.0.1:45555/mcp"

        def on_msg(msg: dict, reader: asyncio.StreamReader) -> None:
            if msg.get("method") == "initialize":
                reader.feed_data(
                    encode_frames(
                        {
                            "id": msg["id"],
                            "result": {
                                "serverInfo": {"name": "bothy-stub"},
                                "snapshot": {
                                    "sections": [
                                        {
                                            "type": "mcp",
                                            "mcpProviders": [
                                                _make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp"),
                                                _make_mcp_provider("filesystem2", old_url),
                                            ],
                                        }
                                    ]
                                },
                            },
                        },
                        {
                            "method": "state/changed",
                            "params": {
                                "section": {
                                    "type": "mcp",
                                    "mcpProviders": [
                                        _make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp"),
                                        _make_mcp_provider("filesystem2", replacement_url, "User Replacement"),
                                    ],
                                }
                            },
                        },
                    )
                )

        async def fake_open(_host, _port, **_kwargs):
            reader = asyncio.StreamReader()
            writer = ScriptedWriter(reader, on_msg)
            return reader, writer

        monkeypatch.setattr(bothy_device.asyncio, "open_connection", fake_open)
        client = bothy_device.BothyProtocolClient(port=8791)
        await client.connect(approvals=False)
        try:
            assert client.has_mcp_snapshot is True
            assert client._mcp_generation == 1
            assert client._mcp_changed.is_set() is True
            fs2 = next(p for p in client.mcp_providers if p["id"] == "filesystem2")
            assert fs2["server"]["url"] == replacement_url
        finally:
            await client.close()

    asyncio.run(check_direct_connect())

    # Part 2: end-to-end reconnect after a lost mcp/delete response where initialize (stale temp URL)
    # and replacement state/changed arrive in a single StreamReader.feed_data(...) call.
    fs_root = tmp_path / "fs_r8_01"
    fs_root.mkdir()
    saved_url: list[str] = []
    delete_attempts: list[tuple[int, str]] = []
    writers: list[ScriptedWriter] = []
    preexisting = _make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")

    def on_first_conn(msg: dict, reader: asyncio.StreamReader) -> None:
        method = msg.get("method")
        req_id = msg.get("id")
        params = msg.get("params") or {}
        if req_id is None:
            return
        if method == "initialize":
            reader.feed_data(
                encode_frames(
                    {
                        "id": req_id,
                        "result": {
                            "serverInfo": {"name": "bothy-stub"},
                            "snapshot": {
                                "sections": [
                                    {"type": "mcp", "mcpProviders": [preexisting]},
                                    {"type": "preferences", "preferences": {"androidUse": {"enabled": False, "state": "OFF"}}},
                                ]
                            },
                        },
                    }
                )
            )
        elif method == "mcp/save":
            saved_url.append(params["url"])
            reader.feed_data(
                encode_frames(
                    {"id": req_id, "result": {}},
                    {
                        "method": "state/changed",
                        "params": {
                            "section": {
                                "type": "mcp",
                                "mcpProviders": [
                                    preexisting,
                                    _make_mcp_provider("filesystem2", params["url"], params["label"]),
                                ],
                            }
                        },
                    },
                )
            )
        elif method == "session/create":
            reader.feed_data(encode_frames({"id": req_id, "result": {"sessionId": "t-r8-01"}}))
        elif method == "turn/start":
            reader.feed_data(
                encode_frames(
                    {"id": req_id, "result": {}},
                    {"method": "turn/started", "params": {"sessionId": "t-r8-01", "turnId": "r1"}},
                    {
                        "method": "item/started",
                        "params": {
                            "sessionId": "t-r8-01",
                            "item": {"type": "message", "id": 1, "role": "ASSISTANT", "content": "done", "final": True},
                        },
                    },
                    {
                        "method": "turn/completed",
                        "params": {
                            "sessionId": "t-r8-01",
                            "turnId": "r1",
                            "result": {"status": "COMPLETED", "outcome": "completed"},
                        },
                    },
                )
            )
        elif method == "mcp/delete":
            delete_attempts.append((1, params["id"]))
            reader.feed_eof()
        else:
            reader.feed_data(encode_frames({"id": req_id, "result": {}}))

    def on_second_conn(msg: dict, reader: asyncio.StreamReader) -> None:
        method = msg.get("method")
        req_id = msg.get("id")
        params = msg.get("params") or {}
        if req_id is None:
            return
        if method == "initialize":
            reader.feed_data(
                encode_frames(
                    {
                        "id": req_id,
                        "result": {
                            "serverInfo": {"name": "bothy-stub"},
                            "snapshot": {
                                "sections": [
                                    {
                                        "type": "mcp",
                                        "mcpProviders": [
                                            preexisting,
                                            _make_mcp_provider("filesystem2", saved_url[0], "Filesystem"),
                                        ],
                                    },
                                    {"type": "preferences", "preferences": {"androidUse": {"enabled": False, "state": "OFF"}}},
                                ]
                            },
                        },
                    },
                    {
                        "method": "state/changed",
                        "params": {
                            "section": {
                                "type": "mcp",
                                "mcpProviders": [
                                    preexisting,
                                    _make_mcp_provider("filesystem2", replacement_url, "User Replacement"),
                                ],
                            }
                        },
                    },
                )
            )
        elif method == "mcp/delete":
            delete_attempts.append((2, params["id"]))
            reader.feed_data(encode_frames({"id": req_id, "result": {}}))
        else:
            reader.feed_data(encode_frames({"id": req_id, "result": {}}))

    handlers = iter([on_first_conn, on_second_conn])

    async def fake_open_connection(_host, _port, **_kwargs):
        reader = asyncio.StreamReader()
        writer = ScriptedWriter(reader, next(handlers))
        writers.append(writer)
        return reader, writer

    async def fake_socket(*args, **kwargs):
        return None

    monkeypatch.setattr(bothy_device.asyncio, "open_connection", fake_open_connection)
    monkeypatch.setattr(bothy_device, "_adb", lambda *args, **kwargs: "")
    monkeypatch.setattr(bothy_device, "ensure_bothy_socket", fake_socket)
    monkeypatch.setattr(bothy_device, "sample_device_mem_kb", lambda *args: (1024, 512))

    state = SimpleNamespace(
        sample_id="r8_01_reconnect_race",
        input_text="check files",
        messages=[],
        metadata={
            "use_playground": False,
            "android_use": False,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    solve = bothy_device.bothy_device_solver(
        serial="emulator-5554",
        android_use=False,
        use_playground=False,
        pull_log=False,
        artifacts_dir=str(tmp_path),
    )
    out = asyncio.run(solve(state, None))

    assert out.output.completion == "done"
    assert len(writers) == 2
    assert all(w.closed and w.wait_closed_called for w in writers)
    assert delete_attempts == [(1, "filesystem2")]
    assert state.metadata["mcp_cleanup_errors"] == [
        {
            "id": "filesystem2",
            "preferred_id": "filesystem",
            "url": saved_url[0],
            "observed_url": replacement_url,
            "reason": "ownership_changed",
        }
    ]


def test_restore_memory_malformed_complete_frame_reconnects_and_cleans_temp_mcp(monkeypatch, tmp_path):
    """R8-03 scenario 1: malformed complete restore reply with temp MCPs reconnects, restores memory, and deletes temp MCP."""
    fs_root = tmp_path / "fs_r8_03_with_mcp"
    fs_root.mkdir()
    memory_state = {"enabled": True}

    async def on_save(req_id, params, providers, send):
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"id": req_id, "result": {}})
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    async def on_memory(req_id, params, mem_state, send, writer, conn_num):
        if params.get("on") is True and conn_num == 1:
            writer.write(b"not-json\n")
            await writer.drain()
            return True
        mem_state["enabled"] = bool(params.get("on"))
        await send({"id": req_id, "result": {}})
        return True

    state, error, deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        on_memory_set_enabled=on_memory,
        memory_state=memory_state,
        metadata={
            "use_playground": False,
            "android_use": False,
            "isolate_user_memory": True,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert error is None
    assert init_count == 2
    assert memory_state["enabled"] is True
    assert "user_memory_restore_error" not in state.metadata
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_restore_memory_malformed_complete_frame_reconnects_without_temp_mcp(monkeypatch, tmp_path):
    """R8-03 scenario 2: malformed complete restore reply without temp MCPs still reconnects and restores user memory."""
    memory_state = {"enabled": True}

    async def on_save(_req_id, _params, _providers, _send):
        raise AssertionError("No mcp/save should be issued when there are zero temporary MCP registrations")

    async def on_memory(req_id, params, mem_state, send, writer, conn_num):
        if params.get("on") is True and conn_num == 1:
            writer.write(b"not-json\n")
            await writer.drain()
            return True
        mem_state["enabled"] = bool(params.get("on"))
        await send({"id": req_id, "result": {}})
        return True

    state, error, deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[],
        on_mcp_save=on_save,
        on_memory_set_enabled=on_memory,
        memory_state=memory_state,
        metadata={
            "use_playground": False,
            "android_use": False,
            "isolate_user_memory": True,
        },
    )
    assert error is None
    assert init_count == 2
    assert memory_state["enabled"] is True
    assert "user_memory_restore_error" not in state.metadata
    assert deleted_ids == []
    assert remaining_ids == []


def test_restore_memory_malformed_reconnect_failure_records_error_and_still_cleans_temp_mcp(monkeypatch, tmp_path):
    """R8-03 scenario 3a: if reconnect restoration also receives a malformed frame, record error and still clean temp MCP."""
    fs_root = tmp_path / "fs_r8_03_both_fail"
    fs_root.mkdir()
    memory_state = {"enabled": True}

    async def on_save(req_id, params, providers, send):
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"id": req_id, "result": {}})
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    async def on_memory(req_id, params, mem_state, send, writer, conn_num):
        if params.get("on") is True and conn_num in (1, 2):
            writer.write(b"not-json\n")
            await writer.drain()
            return True
        mem_state["enabled"] = bool(params.get("on"))
        await send({"id": req_id, "result": {}})
        return True

    state, error, deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        on_memory_set_enabled=on_memory,
        memory_state=memory_state,
        metadata={
            "use_playground": False,
            "android_use": False,
            "isolate_user_memory": True,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert error is None
    assert init_count == 3
    assert memory_state["enabled"] is False
    assert "Expecting value" in state.metadata["user_memory_restore_error"]
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata


def test_restore_memory_unexpected_exception_still_cleans_temp_mcp(monkeypatch, tmp_path):
    """R8-03 scenario 3b: unexpected error from _restore_user_memory cannot bypass _cleanup_temp_mcp_servers."""
    fs_root = tmp_path / "fs_r8_03_unexpected"
    fs_root.mkdir()
    memory_state = {"enabled": True}

    async def on_save(req_id, params, providers, send):
        providers.append(_make_mcp_provider("filesystem2", params["url"], params["label"]))
        await send({"id": req_id, "result": {}})
        await send({"method": "state/changed", "params": {"section": {"type": "mcp", "mcpProviders": list(providers)}}})

    async def exploding_restore(_cleanup_session, *, metadata):
        raise ValueError("unexpected restore crash")

    monkeypatch.setattr(bothy_device, "_restore_user_memory", exploding_restore)

    state, error, deleted_ids, remaining_ids, init_count = _run_live_mcp_protocol_scenario(
        monkeypatch,
        tmp_path,
        initial_providers=[_make_mcp_provider("filesystem", "http://127.0.0.1:41111/mcp")],
        on_mcp_save=on_save,
        memory_state=memory_state,
        metadata={
            "use_playground": False,
            "android_use": False,
            "isolate_user_memory": True,
            "filesystem_root": str(fs_root),
            "filesystem_server_id": "filesystem",
        },
    )
    assert isinstance(error, ValueError)
    assert "unexpected restore crash" in str(error)
    assert init_count == 1
    assert deleted_ids == ["filesystem2"]
    assert remaining_ids == ["filesystem"]
    assert "mcp_cleanup_errors" not in state.metadata
