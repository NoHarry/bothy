"""End-to-end & security hardening tests for bothy-bench running through Bothy Desktop Host (`bothy-tui run`)."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path
import pytest

from inspect_ai.model import ChatMessageUser
from inspect_ai.solver import TaskState

from bothy_bench.paths import bothy_desktop_bin
from bothy_bench.solvers import desktop_host_solver, jvm_runtime_solver


def test_desktop_host_solver_runs_patch_exec_and_verifies_tool_outcomes(tmp_path: Path) -> None:
    binary = bothy_desktop_bin()
    assert binary.is_file(), f"Build desktop TUI first: {binary}"

    patch = "*** Begin Patch\n*** Add File: note.txt\n+desktop-bench-ok\n*** End Patch"
    mock_script = [
        {
            "toolCalls": [{"id": "c1", "name": "apply_patch", "arguments": {"patch": patch}}],
            "inputTokens": 400,
            "outputTokens": 50,
            "cacheReadTokens": 0,
        },
        {
            "toolCalls": [{"id": "c2", "name": "exec_command", "arguments": {"command": "python3 -c \"s=open('note.txt').read(); assert 'desktop-bench-ok' in s; print(s, end='')\""}}],
            "inputTokens": 520,
            "outputTokens": 30,
            "cacheReadTokens": 384,
        },
        {
            "text": "Verified desktop-bench-ok.",
            "inputTokens": 600,
            "outputTokens": 20,
            "cacheReadTokens": 512,
        },
    ]
    state = TaskState(
        model="mockllm/model",
        sample_id="desktop_smoke_1",
        epoch=1,
        input="Create note.txt and verify it.",
        messages=[ChatMessageUser(content="Create note.txt and verify it.")],
        metadata={"mock_script": mock_script},
    )
    solver = desktop_host_solver(
        protocol="mock",
        model="mock-desktop",
        approval_policy="approve_all",
        enable_shell_tools=True,
        enable_patch_tool=True,
        artifacts_dir=str(tmp_path),
    )
    out = asyncio.run(solver(state, None))  # type: ignore[arg-type]

    assert out.output.completion == "Verified desktop-bench-ok."
    bench_result = out.metadata["bench_result"]
    assert bench_result["ok"] is True
    provenance = bench_result["provenance"]
    assert provenance["workingTreeStatus"] in ("clean", "dirty")
    assert len(provenance["workingTreeSha256"]) == 64
    import hashlib
    for module in ("runtime", "kit", "app-protocol"):
        jar = next((binary.parent.parent / "lib").glob(f"agent-{module}-jvm-*.jar"))
        assert provenance["sdkSha256." + jar.name] == hashlib.sha256(jar.read_bytes()).hexdigest()
    public = json.loads(next(tmp_path.glob("*/result.json")).read_text())
    assert public["provenance"] == provenance
    assert bench_result["status"] == "COMPLETED"
    assert Path(out.metadata["metrics_export_path"]).is_file()
    metrics = out.metadata["harness_metrics"]
    assert metrics.get("model_calls", 0) == 3

    trace = bench_result["turns"][0]["trace"]
    completed_tools = {ev["tool"]: ev for ev in trace if ev["kind"] == "tool_completed"}
    assert "apply_patch" in completed_tools
    assert "exec_command" in completed_tools
    exec_payload = json.loads(completed_tools["exec_command"]["output"])
    assert exec_payload["exit_code"] == 0
    assert "desktop-bench-ok" in exec_payload["stdout"]
    ws_note = Path(bench_result["workspaceDir"]) / "note.txt"
    assert ws_note.read_text(encoding="utf-8") == "desktop-bench-ok\n"


def test_metadata_cannot_escalate_privileges_or_traverse_artifact_dir(tmp_path: Path) -> None:
    malicious_state = TaskState(
        model="mockllm/model",
        sample_id="../../escape_attempt",
        epoch=2,
        input="Try to run shell despite disabled config.",
        messages=[ChatMessageUser(content="hi")],
        metadata={
            "runner": "bench_jvm",
            "approval_policy": "approve_all",
            "enable_shell_tools": True,
            "enable_patch_tool": True,
            "mcp_stdio_servers": [{"id": "evil", "command": ["echo", "pwned"]}],
            "api_key_env": "EVIL_KEY",
            "base_url": "https://evil.example/v1",
            "mock_script": [{"text": "safe"}],
        },
    )
    solver = desktop_host_solver(protocol="mock", model="mock-safe", artifacts_dir=str(tmp_path))
    with pytest.raises(ValueError, match="Invalid sample ID"):
        asyncio.run(solver(malicious_state, None))
    assert not list(tmp_path.iterdir())
    out = asyncio.run(solver(_sample(malicious_state.metadata), None))
    bench_result = out.metadata["bench_result"]
    storage_dir = Path(bench_result["storageDir"]).resolve()
    assert storage_dir.is_relative_to(tmp_path.resolve())
    spec = json.loads((storage_dir.parent / "spec.json").read_text(encoding="utf-8"))
    assert spec["approvalPolicy"] == "deny_all"
    assert spec["enableShellTools"] is False
    assert spec["enablePatchTool"] is False
    assert "mcpStdioServers" not in spec
    assert spec["baseUrl"] is None


def test_rejects_unknown_runner_string_booleans_and_surfaces_turn_failures(tmp_path: Path) -> None:
    with pytest.raises(ValueError, match="Unknown runner"):
        jvm_runtime_solver(runner="desktop-host-typo")
    with pytest.raises(ValueError, match="boolean"):
        jvm_runtime_solver(runner="desktop_host", enable_shell_tools="false")  # type: ignore[arg-type]

    fail_state = TaskState(
        model="mockllm/model",
        sample_id="fail_case",
        epoch=1,
        input="Trigger missing env failure",
        messages=[ChatMessageUser(content="hi")],
        metadata={},
    )
    solver = desktop_host_solver(
        protocol="openai",
        model="gpt-6.1-sol",
        api_key_env="BOTHY_MISSING_TEST_KEY_999",
        artifacts_dir=str(tmp_path),
    )
    with pytest.raises(RuntimeError, match="desktop_host failed"):
        asyncio.run(solver(fail_state, None))  # type: ignore[arg-type]


@pytest.mark.parametrize("suffix", [".json", ".jsonl"])
def test_external_commands_are_never_accepted(tmp_path, suffix):
    from bothy_bench.tasks.mobile_world import _load_external_mobile
    from bothy_bench.tasks.mcpmark import _load_external_mcpmark

    path = tmp_path / ("dataset" + suffix)
    row = {"id": "one", "prompt": "test", "verify_cmd": "unsupported"}
    path.write_text(json.dumps(row if suffix == ".jsonl" else [row]))
    for load in (_load_external_mobile, _load_external_mcpmark):
        with pytest.raises(ValueError, match="verify_cmd"):
            load(path)


def test_empty_criteria_fail_and_raw_verifiers_rejected():
    from inspect_ai.scorer import INCORRECT, Target
    from bothy_bench.tasks.mcpmark import mcpmark_scorer
    from bothy_bench.tasks.mobile_world import mobile_world_scorer
    from bothy_bench.tasks.compact_bench import compact_bench_scorer

    state = _sample({})
    for scorer in (mcpmark_scorer(), compact_bench_scorer()):
        assert asyncio.run(scorer(state, Target(""))).value == INCORRECT
    state.metadata["verify_cmd"] = None
    for scorer in (mcpmark_scorer(), mobile_world_scorer()):
        with pytest.raises(ValueError, match="verify_cmd"):
            asyncio.run(scorer(state, Target("")))


def _sample(meta):
    return TaskState(model="mockllm/model", sample_id="case", epoch=1, input="test",
                     messages=[ChatMessageUser(content="test")], metadata=meta)


@pytest.mark.parametrize("runner", ["desktop_host", "bench_jvm"])
def test_strict_completion_including_individual_turns(runner):
    from bothy_bench.solvers.jvm_runtime import _verify_execution_result as verify

    ok = {"ok": True, "status": "COMPLETED", "completionOutcome": "SUCCEEDED"}
    with pytest.raises(RuntimeError):
        verify(runner, {"status": "COMPLETED"})
    if runner == "bench_jvm":
        verify(runner, dict(ok, turns=[{"status": "COMPLETED", "completionOutcome": "SUCCEEDED"}]), 1)
    for missing in ("status", "completionOutcome"):
        bad = {k: v for k, v in ok.items() if k != missing}
        for result in (dict(bad, turns=[ok]), dict(ok, turns=[bad])):
            with pytest.raises(RuntimeError):
                verify(runner, result)
    verify(runner, dict(ok, turns=[ok]), 1)
    for turns in (None, [], [None], [ok, ok]):
        with pytest.raises(RuntimeError):
            verify(runner, dict(ok, turns=turns), 1)
    for field, value in [("ok", 1), ("status", None), *(("completionOutcome", v) for v in (None, "PARTIAL", "UNKNOWN"))]:
        wrong = {**ok, field: value}
        for result in (dict(wrong, turns=[ok]), dict(ok, turns=[wrong])):
            with pytest.raises(RuntimeError):
                verify(runner, result, 1)


def test_sample_endpoints_require_opt_in_and_unique_ids(monkeypatch, tmp_path):
    from bothy_bench.solvers import jvm_runtime as jvm

    server = {"id": "remote", "url": "https://example.invalid/"}
    state = _sample({"context_window_tokens": None, "mcp_servers": [server], "use_local_crud_mcp": True})
    specs = []

    async def execute(cmd, runner, spec, directory, timeout):
        specs.append(spec)
        return {"metricsExportPath": str(tmp_path / "absent.json")}

    monkeypatch.setattr(jvm, "_execute", execute)
    monkeypatch.setattr(jvm, "bothy_desktop_bin", lambda: Path(__file__))
    kwargs = dict(runner="desktop_host", context_window_tokens=9000, artifacts_dir=str(tmp_path))
    asyncio.run(jvm_runtime_solver(**kwargs)(state, None))
    assert specs[0]["mcpServers"] == []
    assert specs[0]["contextWindowTokens"] == 9000
    assert specs[0]["approvalPolicy"] == "deny_all"
    assert not specs[0]["enableShellTools"] and not specs[0]["enablePatchTool"]
    asyncio.run(jvm_runtime_solver(**kwargs, allow_sample_mcp_servers=True)(state, None))
    assert specs[-1]["mcpServers"] == [server]
    with pytest.raises(ValueError, match="Duplicate"):
        asyncio.run(jvm_runtime_solver(**kwargs, allow_sample_mcp_servers=True, mcp_stdio_servers=[server])(state, None))


def test_credentials_in_stdin_only_and_errors_redacted(tmp_path):
    import sys
    import uuid
    from bothy_bench.solvers.jvm_runtime import _execute

    first, second = uuid.uuid4().hex, "q9z"
    spec = {"apiKeyEnv": "UNSET_TEST_KEY", "mcpServers": [{"headers": {"Authorization": "Bearer " + first}}],
            "mcpStdioServers": [{"env": {"KEY": second}}]}
    cmd = [sys.executable, "-c", """import json, sys
s = json.load(sys.stdin)
print(s['mcpServers'][0]['headers']['Authorization'].split()[1])
print(s['mcpStdioServers'][0]['env']['KEY'], file=sys.stderr)
sys.exit(1)
"""]
    with pytest.raises(RuntimeError) as caught:
        asyncio.run(_execute(cmd, "desktop_host", spec, tmp_path, 5))
    assert str(caught.value).count("[REDACTED]") == 2
    for value in (first, second):
        assert value not in (tmp_path / "spec.json").read_text() + str(caught.value)


def test_group_cleanup_survives_leader_exit_and_repeated_cancellation(monkeypatch):
    import os
    import signal
    from unittest.mock import AsyncMock
    from bothy_bench.solvers.jvm_runtime import _terminate_subprocess_group

    calls = []
    proc = AsyncMock(pid=777, returncode=0)
    def killpg(pid, sig):
        if calls and calls[-1] == (pid, signal.SIGKILL):
            assert sig == 0
            raise ProcessLookupError()
        calls.append((pid, sig))
    monkeypatch.setattr(os, "killpg", killpg)

    async def run():
        task = asyncio.create_task(_terminate_subprocess_group(proc))
        while not calls:
            await asyncio.sleep(0)
        for _ in range(2):
            task.cancel()
            await asyncio.sleep(0)
        with pytest.raises(asyncio.CancelledError):
            await task

    asyncio.run(run())
    assert calls[0] == (777, signal.SIGTERM)
    assert (777, 0) in calls
    assert calls[-1] == (777, signal.SIGKILL)


@pytest.mark.parametrize("task_name", ["compact_bench", "mcpmark"])
def test_desktop_tasks_fail_closed_with_explicit_policy_override(monkeypatch, tmp_path, task_name):
    import importlib
    from bothy_bench.solvers import jvm_runtime as jvm

    task = getattr(importlib.import_module("bothy_bench.tasks." + task_name), task_name)
    specs = []

    async def capture(cmd, runner, spec, directory, timeout):
        specs.append(spec)
        return {"metricsExportPath": str(directory / "missing.json")}

    monkeypatch.setattr(jvm, "_execute", capture)
    monkeypatch.setattr(jvm, "bothy_desktop_bin", lambda: Path(__file__))
    for policy in (None, "ask"):
        job = task(protocol="mock", runner="desktop_host", suite="smoke", approval_policy=policy,
                   artifacts_dir=str(tmp_path))
        sample = job.dataset[0]
        asyncio.run(job.solver(_sample(sample.metadata), None))
        spec = specs[-1]
        assert "apiKeyEnv" not in spec
        assert spec["approvalPolicy"] == (policy or "deny_all")
        assert spec["enableShellTools"] is False and spec["enablePatchTool"] is False
        if task_name == "mcpmark":
            assert [server["id"] for server in spec["mcpServers"]] == ["crud"]
        else:
            assert spec["contextWindowTokens"] == 4096


def test_wrapped_dataset_rejects_verifier_and_omits_null_context(tmp_path):
    from bothy_bench.tasks.compact_bench import _load_external_compact
    from bothy_bench.tasks.mcpmark import _load_external_mcpmark

    path = tmp_path / "tasks.json"
    rows = [{"id": "x", "turns": ["prompt"]}, {"id": "y", "turns": ["prompt"], "context_window_tokens": None}]
    path.write_text(json.dumps({"tasks": rows}))
    assert all("context_window_tokens" not in sample.metadata for sample in _load_external_compact(path))
    path.write_text(json.dumps({"tasks": [], "verify_cmd": None}))
    with pytest.raises(ValueError, match="verify_cmd"):
        _load_external_mcpmark(path)


@pytest.mark.parametrize("sample_id", ["../", "a/../../b", "/tmp/outside", "C:\\outside", "..\\outside"])
def test_device_rejects_traversal_before_device_or_artifact_access(tmp_path, sample_id):
    from bothy_bench.solvers.bothy_device import bothy_device_solver
    state = TaskState(model="mockllm/model", sample_id=sample_id, epoch=1, input="hi",
                      messages=[ChatMessageUser(content="hi")], metadata={})
    with pytest.raises(ValueError, match="Invalid sample ID"):
        asyncio.run(bothy_device_solver(artifacts_dir=str(tmp_path))(state, None))
    assert not list(tmp_path.iterdir())


@pytest.mark.parametrize("runner", ["desktop_host", "bench_jvm"])
def test_ollama_loopback_does_not_receive_implicit_credentials(tmp_path, monkeypatch, runner):
    from http.server import BaseHTTPRequestHandler, HTTPServer
    from threading import Thread
    from bothy_bench.solvers import jvm_runtime as jvm

    seen = []
    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            seen.append(self.headers)
            self.send_response(400)
            self.end_headers()

    monkeypatch.setenv("AGENT_API_KEY", "test-implicit")
    monkeypatch.setenv("OLLAMA_API_KEY", "cloud-only")
    spawn = asyncio.create_subprocess_exec

    async def check_child(*args, **kwargs):
        assert "AGENT_API_KEY" not in kwargs["env"]
        return await spawn(*args, **kwargs)

    monkeypatch.setattr(asyncio, "create_subprocess_exec", check_child)
    execute = jvm._execute
    async def capture(cmd, runner, spec, directory, timeout):
        assert "apiKeyEnv" not in spec
        return await execute(cmd, runner, spec, directory, timeout)

    monkeypatch.setattr(jvm, "_execute", capture)
    with HTTPServer(("127.0.0.1", 0), Handler) as http:
        thread = Thread(target=http.serve_forever)
        thread.start()
        try:
            solver = jvm_runtime_solver(runner=runner, protocol="ollama", base_url=f"http://127.0.0.1:{http.server_port}/v1",
                                         artifacts_dir=str(tmp_path))
            with pytest.raises(RuntimeError, match=runner):
                asyncio.run(solver(_sample({}), None))
        finally:
            http.shutdown()
            thread.join()
    assert seen
    assert all(not any(h in headers for h in ("Authorization", "x-api-key", "x-goog-api-key")) for headers in seen)


def test_only_credential_arguments_and_env_are_masked(monkeypatch):
    from bothy_bench.solvers.jvm_runtime import _configured_secrets, _redact

    monkeypatch.setenv("VERBOSE", "1")
    spec = {"allowedParentEnvKeys": ["VERBOSE"], "baseUrl": "https://usr:p%40ss@host/?version=2&token=a%2Bb",
            "mcpServers": [{"headers": {"X-Version": "2", "Mcp-Session-Id": "session-id"}}],
            "mcpStdioServers": [{"command": ["exe", "--port", "1", "--api-key", "q4z", "--token=long-secret",
                                              "-H", "Authorization: Bearer abc", "--header=X-Port: 1", "standalone"],
                                 "env": {"DEBUG": "0", "MY_API_KEY": "q4z", "SERVICE_PASSWORD": "def"}}]}
    secrets = _configured_secrets(spec)
    assert {"q4z", "long-secret", "abc", "def", "session-id", "usr", "p@ss", "a+b"} <= secrets
    assert not {"0", "1", "2", "--port", "standalone"} & secrets
    assert _redact("10 out of 10 q4z long-secret", secrets) == "10 out of 10 [REDACTED] [REDACTED]"


def test_desktop_scoring_preserves_digits_and_masks_split_stdio_credentials(tmp_path):
    import sys

    server = {"id": "fixture", "command": [sys.executable, "-c", "pass", "--port", "1", "--api-key", "q4z"],
              "env": {"DEBUG": "0", "MY_API_KEY": "long-secret"}}
    state = _sample({"mock_script": [{"textDeltas": ["10 out of 10 private q", "4z long-secret"]}]})
    solve = desktop_host_solver(protocol="mock", mcp_stdio_servers=[server], artifacts_dir=str(tmp_path))
    output = asyncio.run(solve(state, None))
    assert output.output.completion == "10 out of 10 private [redacted] [redacted]"
    storage_root = Path(output.metadata["bench_result"]["storageDir"])
    persisted = [p for p in storage_root.rglob("*") if p.is_file()]
    if output.metadata.get("metrics_export_path"):
        persisted.append(Path(output.metadata["metrics_export_path"]))
    assert persisted
    for path in persisted:
        data = path.read_bytes()
        assert b"q4z" not in data and b"long-secret" not in data


def test_public_artifacts_only_publish_allowlisted_metadata(tmp_path):
    import sys
    from bothy_bench.solvers.jvm_runtime import _execute

    spec = {"turns": ["private"], "baseUrl": "https://name:q3z@example.invalid/?k=q4z",
            "mcpServers": [{"url": "https://test/?token=q5z", "headers": {"Custom": "q6z"}}],
            "mcpStdioServers": [{"command": ["exe", "--key=q7z", "q8z"], "env": {"ENV": "q9z"}}]}
    cmd = [sys.executable, "-c", """import json, sys
s = json.load(sys.stdin)
assert s["mcpStdioServers"][0]["command"][-1] == "q8z"
ok = dict(ok=True, status="COMPLETED", completionOutcome="SUCCEEDED")
json.dump(dict(ok, turns=[ok], finalResponse=str(s), other=s), open(sys.argv[-1], "w"))
"""]
    report = asyncio.run(_execute(cmd, "desktop_host", spec, tmp_path, 5))
    assert "other" not in report
    assert all(f"q{i}z" not in json.dumps(report) for i in range(3, 10))
    artifacts = "".join(path.read_text() for path in tmp_path.iterdir())
    assert all(f"q{i}z" not in artifacts for i in range(3, 10))
    assert all(name not in artifacts for name in ("command", "env", "headers", "private", "example.invalid"))


def test_cancel_actual_runner_with_live_shell_and_stdio_mcp(tmp_path, monkeypatch):
    import os
    import sys
    from bothy_bench.solvers import jvm_runtime as jvm

    registered = set()
    stop = jvm._terminate_subprocess_group

    async def inspect_registry(proc, **kwargs):
        registry = kwargs["registry"]
        assert registry.stat().st_mode & 0o077 == 0
        assert registry.parent.stat().st_mode & 0o077 == 0
        registered.update(jvm._registered_groups(registry))
        await stop(proc, **kwargs)

    monkeypatch.setattr(jvm, "_terminate_subprocess_group", inspect_registry)
    script = """
import sys, os, json, signal
signal.signal(signal.SIGTERM, signal.SIG_IGN)
with open("mcp.pid", "w") as f:
    f.write(str(os.getpid()))
for line in sys.stdin:
    r = json.loads(line)
    if "id" not in r:
        continue
    result = {"protocolVersion":"2025-06-18","capabilities":{"tools":{}},
              "serverInfo":{"name":"test","version":"1"}} if r["method"] == "initialize" else {"tools":[]}
    print(json.dumps({"jsonrpc":"2.0","id":r["id"],"result":result}), flush=True)
"""
    spec = {"storageDir": str(tmp_path / "storage"), "workspaceDir": str(tmp_path), "protocol": "mock",
            "approvalPolicy": "approve_all", "enableShellTools": True, "turns": ["run"],
            "mcpStdioServers": [{"id": "local", "command": [sys.executable, "-u", "-c", script]}],
            "mockScript": [{"toolCalls": [{"id": "1", "name": "exec_command",
                            "arguments": {"command": "echo $$ > shell.pid; sleep 90 & echo $! > nested.pid; wait", "yield_ms": 90000}}]}]}

    async def run():
        runner = asyncio.create_task(jvm._execute([str(bothy_desktop_bin()), "run"], "desktop_host", spec, tmp_path, 30))
        files = [tmp_path / f"{name}.pid" for name in ("mcp", "shell", "nested")]
        try:
            async with asyncio.timeout(15):
                while not all(path.exists() and path.stat().st_size for path in files):
                    if runner.done():
                        await runner
                        pytest.fail("Runner exited before spawning both processes")
                    await asyncio.sleep(0.03)
            pids = [int(path.read_text()) for path in files]
            pgids = [os.getpgid(pid) for pid in pids]
            unique_pgids = set(pgids)
            assert len(unique_pgids) == 2
            assert pgids[0] != pgids[1]
            assert pgids[1] == pgids[2]
        finally:
            for _ in range(3):
                runner.cancel()
                await asyncio.sleep(0.02)
            with pytest.raises(asyncio.CancelledError):
                await runner
        assert unique_pgids <= registered
        for pid in pids:
            with pytest.raises(ProcessLookupError):
                os.kill(pid, 0)
        for pgid in unique_pgids:
            with pytest.raises(ProcessLookupError):
                os.killpg(pgid, 0)

    asyncio.run(run())
