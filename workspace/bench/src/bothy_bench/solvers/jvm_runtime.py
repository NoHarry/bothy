"""Plug 1: Inspect AI solver driving android-agent-runtime on plain JVM via samples/bench-jvm."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path
import tempfile
from typing import Any

from inspect_ai.model import ChatMessageAssistant, ModelOutput
from inspect_ai.solver import Generate, Solver, TaskState, solver

from ..environments.mock_mcp import LocalMcpServer, make_crud_mcp_server
from ..metrics import extract_log_metrics
from ..paths import bench_jvm_bin


def _sample_turns(state: TaskState) -> list[str]:
    meta_turns = (state.metadata or {}).get("turns")
    if isinstance(meta_turns, list) and meta_turns:
        return [str(t) for t in meta_turns]
    return [state.input_text]


@solver
def jvm_runtime_solver(
    *,
    protocol: str = "openai",
    model: str = "gpt-4o-mini",
    base_url: str | None = None,
    api_key_env: str = "AGENT_API_KEY",
    backend_tools: str = "direct",
    context_window_tokens: int | None = None,
    compaction_threshold_ratio: float = 0.8,
    max_model_rounds: int | None = None,
    max_tool_calls_per_turn: int | None = None,
    approval_policy: str = "approve_all",
    mcp_servers: list[dict[str, Any]] | None = None,
    system_prompt: str | None = None,
    artifacts_dir: str | None = None,
    timeout_seconds: float = 300.0,
) -> Solver:
    """Run each Inspect sample through samples/bench-jvm and attach log.db harness metrics."""

    async def solve(state: TaskState, _generate: Generate) -> TaskState:
        binary = bench_jvm_bin()
        if not binary.is_file():
            raise FileNotFoundError(
                f"bench-jvm binary not found at {binary}. Run `./gradlew :samples:bench-jvm:installDist` in android-agent-runtime."
            )

        meta = dict(state.metadata or {})
        base_out = Path(artifacts_dir) if artifacts_dir else Path(tempfile.mkdtemp(prefix="bothy-bench-jvm-"))
        sample_dir = base_out / f"sample_{state.sample_id}"
        storage_dir = sample_dir / "storage"
        workspace_dir = sample_dir / "workspace"
        storage_dir.mkdir(parents=True, exist_ok=True)
        workspace_dir.mkdir(parents=True, exist_ok=True)

        local_servers: list[LocalMcpServer] = []
        effective_mcp: list[dict[str, Any]] = list(mcp_servers or []) + list(meta.get("mcp_servers") or [])

        try:
            if meta.get("use_local_crud_mcp"):
                noise = int(meta.get("noise_tool_count") or 0)
                srv = make_crud_mcp_server(noise_tool_count=noise).start()
                local_servers.append(srv)
                effective_mcp.append({"id": meta.get("crud_server_id", "crud"), "url": srv.url})
            elif int(meta.get("noise_tool_count") or 0) > 0:
                srv = LocalMcpServer(server_name="noise", noise_tool_count=int(meta["noise_tool_count"])).start()
                local_servers.append(srv)
                effective_mcp.append({"id": "noise", "url": srv.url})

            spec: dict[str, Any] = {
                "storageDir": str(storage_dir),
                "workspaceDir": str(workspace_dir),
                "protocol": meta.get("protocol", protocol),
                "model": meta.get("model", model),
                "baseUrl": meta.get("base_url", base_url),
                "apiKeyEnv": meta.get("api_key_env", api_key_env),
                "backendTools": meta.get("backend_tools", backend_tools),
                "contextWindowTokens": meta.get("context_window_tokens", context_window_tokens),
                "compactionThresholdRatio": meta.get("compaction_threshold_ratio", compaction_threshold_ratio),
                "maxModelRounds": meta.get("max_model_rounds", max_model_rounds),
                "maxToolCallsPerTurn": meta.get("max_tool_calls_per_turn", max_tool_calls_per_turn),
                "approvalPolicy": meta.get("approval_policy", approval_policy),
                "systemPrompt": meta.get("system_prompt", system_prompt),
                "mcpServers": effective_mcp,
                "turns": _sample_turns(state),
            }
            if meta.get("mock_script"):
                spec["mockScript"] = meta["mock_script"]

            spec_path = sample_dir / "spec.json"
            out_path = sample_dir / "result.json"
            spec_path.write_text(json.dumps(spec, ensure_ascii=False, indent=2), encoding="utf-8")

            proc = await asyncio.create_subprocess_exec(
                str(binary),
                "--spec",
                str(spec_path),
                "--output",
                str(out_path),
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
            try:
                stdout_b, stderr_b = await asyncio.wait_for(proc.communicate(), timeout=timeout_seconds)
            except asyncio.TimeoutError:
                proc.kill()
                await proc.communicate()
                raise TimeoutError(f"bench-jvm timed out after {timeout_seconds}s for sample {state.sample_id}")

            if proc.returncode != 0:
                raise RuntimeError(
                    f"bench-jvm failed (rc={proc.returncode}): {stderr_b.decode('utf-8', errors='replace')}\n"
                    f"{stdout_b.decode('utf-8', errors='replace')}"
                )

            result = json.loads(out_path.read_text(encoding="utf-8"))
            final_text = str(result.get("finalResponse") or "")
            state.messages.append(ChatMessageAssistant(content=final_text))
            state.output = ModelOutput.from_content(model=str(spec["model"]), content=final_text)

            db_path = Path(result["dbPath"])
            metrics = extract_log_metrics(db_path, result.get("threadId")) if db_path.is_file() else {}
            state.metadata["bench_result"] = result
            state.metadata["db_path"] = str(db_path)
            state.metadata["harness_metrics"] = metrics
            if local_servers:
                state.metadata["local_mcp_state"] = local_servers[0].state
                state.metadata["local_mcp_calls"] = local_servers[0].call_log
            return state
        finally:
            for srv in local_servers:
                srv.stop()

    return solve
