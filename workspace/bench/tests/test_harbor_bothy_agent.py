"""Unit and local JVM round-trip tests for BothyHarborAgent."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path, PurePosixPath
import subprocess
from typing import Any
import pytest

from harbor.agents.installed.base import NetworkConnectionError
from harbor.environments.base import ExecResult
from harbor.models.agent.context import AgentContext
from harbor.models.trajectories import Trajectory

from bothy_bench.harbor import BothyHarborAgent


class _FakeEnvironment:
    """Minimal async Harbor BaseEnvironment test double."""

    def __init__(self, pwd: str = "/app") -> None:
        self.default_user: str | None = None
        self.pwd = pwd
        self.installed = False
        self.uploaded: list[tuple[Path, str]] = []
        self.uploaded_contents: dict[str, str] = {}
        self.commands: list[tuple[str, str | int | None, dict[str, str] | None]] = []

    async def upload_file(self, source_path: Path | str, target_path: str) -> None:
        src = Path(source_path)
        self.uploaded.append((src, target_path))
        if src.suffix == ".json":
            self.uploaded_contents[target_path] = src.read_text(encoding="utf-8")

    async def upload_dir(self, source_path: Path | str, target_path: str) -> None:
        self.uploaded.append((Path(source_path), target_path))

    async def exec(
        self,
        command: str,
        cwd: str | None = None,
        env: dict[str, str] | None = None,
        timeout_sec: int | None = None,
        user: str | int | None = None,
    ) -> ExecResult:
        self.commands.append((command, user, env))
        if command.endswith("; pwd") or command == "pwd":
            return ExecResult(stdout=f"{self.pwd}\n", stderr="", return_code=0)
        if "tar -xzf" in command:
            self.installed = True
            return ExecResult(stdout="bothy-tui 0.1.0\n", stderr="", return_code=0)
        if "--version" in command and not self.installed:
            return ExecResult(stdout="", stderr="not installed", return_code=127)
        return ExecResult(stdout="bothy-tui 0.1.0\n", stderr="", return_code=0)


def test_install_uploads_local_tarballs_without_node(tmp_path: Path) -> None:
    bundle = tmp_path / "pack"
    bundle.mkdir()
    (bundle / "noharry-bothy-0.6.1.tgz").write_bytes(b"app")
    (bundle / "noharry-bothy-jre-linux-x64-21.0.13.tgz").write_bytes(b"jre")
    local_lib = tmp_path / "custom-lib"
    local_lib.mkdir()
    (local_lib / "bothy-desktop-server.jar").write_bytes(b"jar")

    agent = BothyHarborAgent(
        logs_dir=tmp_path / "logs",
        model_name="openai/gpt-5",
        bundle_dir=str(bundle),
        local_lib_dir=str(local_lib),
    )
    env = _FakeEnvironment()
    asyncio.run(agent.install(env))

    remote_targets = [target for _, target in env.uploaded]
    assert remote_targets == ["/tmp/bothy-app.tgz", "/tmp/bothy-jre.tgz", "/opt/bothy/lib"]
    root_cmds = [cmd for cmd, user, _ in env.commands if user == "root"]
    assert any("tar -xzf /tmp/bothy-app.tgz" in cmd and "/usr/local/bin/bothy-harbor" in cmd for cmd in root_cmds)
    assert any("rm -rf /opt/bothy/lib && mkdir -p /opt/bothy/lib" in cmd for cmd in root_cmds)
    assert any("chmod -R a+rX /opt/bothy/lib && /usr/local/bin/bothy-harbor --version" in cmd for cmd in root_cmds)


def test_run_writes_secret_free_spec_and_passes_key_in_env(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("OPENAI_API_KEY", "sk-secret-test-value")
    agent = BothyHarborAgent(
        logs_dir=tmp_path / "logs",
        model_name="openai/deepseek-chat",
        base_url="https://api.noharry.cc/v1",
        api="openai-responses",
        reasoning_effort="medium",
        max_model_rounds=90,
        environment_logs_dir=PurePosixPath("/logs/agent"),
    )
    env = _FakeEnvironment(pwd="/testbed")
    ctx = AgentContext()
    asyncio.run(agent.run("Fix the bug in parser.py", env, ctx))

    raw_spec = env.uploaded_contents["/tmp/bothy-harbor-spec.json"]
    assert "sk-secret-test-value" not in raw_spec
    spec = json.loads(raw_spec)
    assert spec["workspaceDir"] == "/testbed"
    assert spec["storageDir"] == "/logs/agent/bothy-storage"
    assert spec["protocol"] == "openai"
    assert spec["api"] == "openai-responses"
    assert spec["model"] == "deepseek-chat"
    assert spec["baseUrl"] == "https://api.noharry.cc/v1"
    assert spec["approvalMode"] == "approve_all"
    assert spec["sandboxMode"] == "off"
    assert spec["enableShellTools"] is True
    assert spec["enablePatchTool"] is True
    assert spec["enableWebTools"] is False
    assert spec["maxModelRounds"] == 90
    assert spec["turns"] == ["Fix the bug in parser.py"]

    run_call = [c for c in env.commands if "bothy-harbor run --spec" in c[0]][-1]
    assert run_call[2] == {"OPENAI_API_KEY": "sk-secret-test-value"}


def test_populate_context_and_atif_roundtrip_with_local_bothy_jvm(tmp_path: Path) -> None:
    npm_bothy = Path.home() / "AppData" / "Roaming" / "npm" / "node_modules" / "@noharry" / "bothy"
    java_exe = npm_bothy / "node_modules" / "@noharry" / "bothy-jre-win32-x64" / "jre" / "bin" / "java.exe"
    lib_dir = npm_bothy / "lib"
    if not java_exe.is_file() or not lib_dir.is_dir():
        pytest.skip("Local bundled Win32 Bothy JRE not present")

    logs_dir = tmp_path / "agent_logs"
    ws_dir = tmp_path / "ws"
    logs_dir.mkdir()
    ws_dir.mkdir()
    agent = BothyHarborAgent(logs_dir=logs_dir, model_name="mock/mock-harbor", reasoning_effort="low")
    spec: dict[str, Any] = agent.build_spec(
        instruction="Create hello.txt with harbor-ok",
        workspace_dir=str(ws_dir),
        api_key_env="OPENAI_API_KEY",
    )
    spec["storageDir"] = str(logs_dir / "bothy-storage")
    spec["strictVerification"] = False
    spec["mockScript"] = [
        {
            "toolCalls": [
                {
                    "id": "c1",
                    "name": "apply_patch",
                    "arguments": {"patch": "*** Begin Patch\n*** Add File: hello.txt\n+harbor-ok\n*** End Patch"},
                }
            ],
            "inputTokens": 300,
            "outputTokens": 45,
            "cacheReadTokens": 0,
        },
        {"text": "Created hello.txt.", "inputTokens": 420, "outputTokens": 20, "cacheReadTokens": 256},
    ]
    spec_path = tmp_path / "spec.json"
    out_path = logs_dir / "bothy-result.json"
    spec_path.write_text(json.dumps(spec), encoding="utf-8")

    proc = subprocess.run(
        [
            str(java_exe),
            "-Dfile.encoding=UTF-8",
            "-cp",
            str(lib_dir / "*"),
            "cc.noharry.bothy.tui.BothyTuiMainKt",
            "run",
            "--spec",
            str(spec_path),
            "--output",
            str(out_path),
        ],
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 0, f"stderr={proc.stderr}\nstdout={proc.stdout}"
    assert (ws_dir / "hello.txt").read_text(encoding="utf-8").strip() == "harbor-ok"

    ctx = AgentContext()
    agent._last_instruction = "Create hello.txt with harbor-ok"
    agent.populate_context_post_run(ctx)

    assert ctx.n_input_tokens == 720
    assert ctx.n_output_tokens == 65
    assert ctx.n_cache_tokens == 256
    assert (logs_dir / "metrics-export.v1.json").is_file()
    traj = Trajectory.model_validate_json((logs_dir / "trajectory.json").read_text(encoding="utf-8"))
    assert traj.agent.name == "bothy"
    assert len(traj.steps) == 3
    assert traj.final_metrics is not None
    assert traj.final_metrics.total_cached_tokens == 256


def test_classify_bothy_transport_failure_as_network_error(tmp_path: Path) -> None:
    agent = BothyHarborAgent(logs_dir=tmp_path / "logs", model_name="openai/deepseek-v4.1-flash:1214")
    failed = ExecResult(
        stdout="",
        stderr='{"turns":[{"error":{"code":"PROVIDER_TRANSPORT_FAILED","message":"OpenAI provider transport failed."}}]}',
        return_code=1,
    )
    err = agent._classify_exec_error("bothy-harbor run", failed)
    assert isinstance(err, NetworkConnectionError)


def test_deepseek_official_unbounded_spec_ignores_openai_base_url(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("DEEPSEEK_API_KEY", "sk-ds-official")
    monkeypatch.setenv("OPENAI_BASE_URL", "https://api.noharry.cc/v1")
    agent = BothyHarborAgent(logs_dir=tmp_path / "logs", model_name="deepseek/deepseek-chat")
    env = _FakeEnvironment(pwd="/app")
    asyncio.run(agent.run("Solve task", env, AgentContext()))

    spec = json.loads(env.uploaded_contents["/tmp/bothy-harbor-spec.json"])
    assert spec["protocol"] == "deepseek"
    assert spec["model"] == "deepseek-chat"
    assert spec["apiKeyEnv"] == "DEEPSEEK_API_KEY"
    assert "baseUrl" not in spec
    assert "maxModelRounds" not in spec
    assert "maxToolCallsPerTurn" not in spec
    assert "maxWallClockMillis" not in spec
    run_call = [c for c in env.commands if "bothy-harbor run --spec" in c[0]][-1]
    assert run_call[2] == {"DEEPSEEK_API_KEY": "sk-ds-official"}


def test_token_extraction_falls_back_to_metrics_when_turn_usage_zero(tmp_path: Path) -> None:
    logs_dir = tmp_path / "logs"
    logs_dir.mkdir()
    (logs_dir / "bothy-result.json").write_text(
        json.dumps(
            {
                "ok": False,
                "status": "FAILED",
                "sessionId": "s-1",
                "durationMs": 1200,
                "turns": [{"turnId": "t-1", "ok": False, "status": "FAILED", "usage": {"inputTokens": 0, "outputTokens": 0}}],
                "metrics": {"tokens": {"input": 5000, "cache_read": 4000, "output": 300, "reasoning": 100}},
            }
        ),
        encoding="utf-8",
    )
    agent = BothyHarborAgent(
        logs_dir=logs_dir,
        model_name="openai/deepseek-flash",
        canonical_model_name="DeepSeek-V4.1-Flash-1214",
    )
    ctx = AgentContext()
    agent.populate_context_post_run(ctx)
    assert ctx.n_input_tokens == 5000
    assert ctx.n_cache_tokens == 4000
    assert ctx.n_output_tokens == 400
    traj = Trajectory.model_validate_json((logs_dir / "trajectory.json").read_text(encoding="utf-8"))
    assert traj.agent.model_name == "DeepSeek-V4.1-Flash-1214"


def test_trajectory_includes_summarizer_usage_and_tool_arguments_without_double_counting(tmp_path: Path) -> None:
    from bothy_bench.harbor.report import format_markdown_table, summarize_job

    job_dir = tmp_path / "job"
    trial_dir = job_dir / "task-a__1"
    logs_dir = trial_dir / "agent"
    logs_dir.mkdir(parents=True)
    (logs_dir / "bothy-result.json").write_text(
        json.dumps(
            {
                "ok": True,
                "status": "COMPLETED",
                "sessionId": "s-comp",
                "durationMs": 5000,
                "turns": [
                    {
                        "turnId": "t-1",
                        "ok": True,
                        "status": "COMPLETED",
                        "usage": {"inputTokens": 10000, "cacheReadTokens": 8000, "outputTokens": 500, "reasoningTokens": 0},
                        "trace": [
                            {
                                "kind": "tool_completed",
                                "tool": "exec_command",
                                "status": "COMPLETED",
                                "argumentsJson": '{"command":"pytest -q","cwd":"."}',
                                "output": '{"ok":true}',
                            }
                        ],
                        "finalResponse": "All passed.",
                    }
                ],
                "metrics": {
                    "modelCalls": 3,
                    "tokens": {"input": 10000, "cacheRead": 8000, "output": 500, "reasoning": 0},
                    "compaction": {"checkpointCount": 1, "summarizerInputTokens": 1500, "summarizerOutputTokens": 200},
                },
            }
        ),
        encoding="utf-8",
    )
    agent = BothyHarborAgent(logs_dir=logs_dir, model_name="anthropic/deepseek-v4.1-flash:1214")
    ctx = AgentContext()
    agent.populate_context_post_run(ctx)

    # Summarizer usage is included once in AgentContext & ATIF trajectory, and tool arguments are preserved.
    assert ctx.n_input_tokens == 11500
    assert ctx.n_cache_tokens == 8000
    assert ctx.n_output_tokens == 700
    assert ctx.metadata["bothy_includes_summarizer_usage"] is True
    assert ctx.metadata["bothy_summarizer_input_tokens"] == 1500
    assert ctx.metadata["bothy_summarizer_output_tokens"] == 200
    traj = Trajectory.model_validate_json((logs_dir / "trajectory.json").read_text(encoding="utf-8"))
    assert traj.steps[0].tool_calls is not None
    assert traj.steps[0].tool_calls[0].arguments == {"command": "pytest -q", "cwd": "."}

    # report.py must NOT double-count summarizer tokens when already included in result.json!
    (trial_dir / "result.json").write_text(
        json.dumps(
            {
                "task_name": "task-a",
                "verifier_result": {"rewards": {"reward": 1.0}},
                "agent_execution": {"duration_sec": 5.0},
                "agent_result": {
                    "n_input_tokens": ctx.n_input_tokens,
                    "n_cache_tokens": ctx.n_cache_tokens,
                    "n_output_tokens": ctx.n_output_tokens,
                    "metadata": ctx.metadata,
                },
            }
        ),
        encoding="utf-8",
    )
    summary = summarize_job(job_dir, label="bothy")
    assert summary.total_uncached == 3500  # (10000 - 8000) + 1500
    assert summary.total_cache_read == 8000
    assert summary.total_output == 700
    assert summary.total_summarizer_tokens == 1700
    assert summary.tau_p50_m > 0
    assert summary.tau_p90_m == summary.tau_p50_m
    md = format_markdown_table([summary])
    assert "τ P50 (M)" in md and "SumTok (K)" in md
