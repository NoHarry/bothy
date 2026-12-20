"""Plug 1: Inspect AI solver driving kmp-agent-runtime via samples/bench-jvm or Bothy Desktop Host (`bothy-tui run`)."""

from __future__ import annotations

import asyncio
import json
import os
from pathlib import Path
import re
import signal
import tempfile
from typing import Any
from urllib.parse import parse_qsl, unquote, urlsplit

from inspect_ai.model import ChatMessageAssistant, ModelOutput
from inspect_ai.solver import Generate, Solver, TaskState, solver

from ..environments.mock_mcp import LocalMcpServer, make_crud_mcp_server
from ..metrics import METRICS_EXPORT_FILENAME, load_metrics_export
from ..paths import bench_jvm_bin, bothy_desktop_bin, build_safe_sample_dir

VALID_RUNNERS = frozenset({"bench_jvm", "desktop_host"})
APPROVAL_POLICY_RANK: dict[str, int] = {
    "deny_all": 0,
    "ask": 1,
    "remember": 2,
    "approve_all": 3,
}


def _sample_turns(state: TaskState) -> list[str]:
    meta_turns = (state.metadata or {}).get("turns")
    if isinstance(meta_turns, list) and meta_turns:
        return [str(t) for t in meta_turns]
    return [state.input_text]


def _validate_runner(runner: str) -> str:
    norm = str(runner).strip().lower()
    if norm not in VALID_RUNNERS:
        raise ValueError(f"Unknown runner '{runner}'. Expected one of: {sorted(VALID_RUNNERS)}.")
    return norm


def _validate_policy(policy: str) -> str:
    norm = str(policy).strip().lower().replace("-", "_")
    if norm not in APPROVAL_POLICY_RANK:
        raise ValueError(f"Unknown approval_policy '{policy}'. Expected one of: {sorted(APPROVAL_POLICY_RANK)}.")
    return norm


def _strict_optional_bool(value: Any, name: str) -> bool | None:
    if value is None:
        return None
    if not isinstance(value, bool):
        raise ValueError(f"'{name}' must be a boolean, got {type(value).__name__}: {value!r}")
    return value


def _tighten_policy(trusted_policy: str, meta_policy: Any) -> str:
    """Metadata may only tighten (never escalate) the trusted solver approval policy."""
    ceiling = _validate_policy(trusted_policy)
    if meta_policy is None:
        return ceiling
    requested = _validate_policy(str(meta_policy))
    return requested if APPROVAL_POLICY_RANK[requested] < APPROVAL_POLICY_RANK[ceiling] else ceiling


def _tighten_flag(trusted: bool | None, meta_value: Any, name: str) -> bool | None:
    """Metadata may only disable (never enable) privileged tool capabilities."""
    ceiling = _strict_optional_bool(trusted, name)
    meta_bool = _strict_optional_bool(meta_value, f"metadata.{name}")
    if ceiling is not True:
        return False if (ceiling is False or meta_bool is False) else None
    return False if meta_bool is False else True


class _WindowsJob:
    """Start the launcher suspended so no child can be spawned outside the job."""

    def __init__(self, pid: int):
        import ctypes as c
        from ctypes import wintypes as w

        class BasicLimits(c.Structure):
            _fields_ = [("process_time", c.c_longlong), ("job_time", c.c_longlong), ("flags", w.DWORD),
                        ("min_ws", c.c_size_t), ("max_ws", c.c_size_t), ("active", w.DWORD),
                        ("affinity", c.c_size_t), ("priority", w.DWORD), ("scheduling", w.DWORD)]

        class ExtendedLimits(c.Structure):
            _fields_ = [("basic", BasicLimits), ("io", c.c_ulonglong * 6), ("memory", c.c_size_t * 4)]

        kernel = c.WinDLL("kernel32", use_last_error=True)
        kernel.CreateJobObjectW.restype = kernel.OpenProcess.restype = w.HANDLE
        kernel.CloseHandle.argtypes = [w.HANDLE]
        kernel.AssignProcessToJobObject.argtypes = [w.HANDLE, w.HANDLE]
        kernel.SetInformationJobObject.argtypes = [w.HANDLE, c.c_int, c.c_void_p, w.DWORD]
        self.kernel = kernel
        self.handle = kernel.CreateJobObjectW(None, None)
        if not self.handle:
            raise c.WinError(c.get_last_error())
        child = kernel.OpenProcess(0x0100 | 0x0001 | 0x0800, False, pid)
        try:
            limits = ExtendedLimits()
            limits.basic.flags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
            if not (child and kernel.SetInformationJobObject(self.handle, 9, c.byref(limits), c.sizeof(limits))
                    and kernel.AssignProcessToJobObject(self.handle, child)):
                raise c.WinError(c.get_last_error())
            if c.WinDLL("ntdll").NtResumeProcess(w.HANDLE(child)) != 0:
                raise RuntimeError("Cannot resume benchmark job")
        except BaseException:
            self.close()
            raise
        finally:
            if child:
                kernel.CloseHandle(child)

    def close(self):
        if self.handle:
            self.kernel.CloseHandle(self.handle)
            self.handle = None


def _registered_groups(registry: Path | None) -> set[int]:
    groups: set[int] = set()
    if registry is not None:
        for line in registry.read_text(encoding="ascii").splitlines():
            group = int(line)
            if group > 1:
                groups.add(group)
            elif group < -1:
                groups.discard(-group)
    return groups


def _signal_group(pgid: int, sig: int) -> bool:
    try:
        os.killpg(pgid, sig)
        return True
    except ProcessLookupError:
        return False
    except PermissionError:
        # On macOS (XNU), killpg() raises EPERM for a process group with unreaped
        # zombies; treat as live (fail-closed) until reaping yields ESRCH.
        return True


async def _stop_group(proc: asyncio.subprocess.Process, pgid: int, registry: Path | None,
                      job: _WindowsJob | None) -> None:
    if os.name == "nt":
        if job:
            job.close()
        elif proc.returncode is None:
            proc.kill()
        await asyncio.wait_for(proc.wait(), timeout=3)
        return

    loop = asyncio.get_running_loop()
    start = loop.time()
    sent = {pgid}
    _signal_group(pgid, signal.SIGTERM)
    # Rescan while the JVM is shutting down, including groups registered during a racing spawn.
    while True:
        # Let shutdown hooks terminate leaves while their parents can still reap them.
        groups = {pgid}
        if proc.returncode is not None or loop.time() - start >= 0.25:
            groups.update(_registered_groups(registry))
        for group in groups - sent:
            _signal_group(group, signal.SIGTERM)
            sent.add(group)
        live = {group for group in sent if _signal_group(group, 0)}
        if not live and proc.returncode is not None and _registered_groups(registry) <= sent:
            break
        elapsed = loop.time() - start
        if elapsed > 1:
            for group in live:
                _signal_group(group, signal.SIGKILL)
        if elapsed > 4:
            raise RuntimeError(f"Benchmark process groups still alive after SIGKILL: {sorted(live)}")
        await asyncio.sleep(0.025)
    await asyncio.wait_for(proc.wait(), timeout=2)


async def _terminate_subprocess_group(proc: asyncio.subprocess.Process, pgid: int | None = None,
                                      registry: Path | None = None, job: _WindowsJob | None = None) -> None:
    cleanup = asyncio.create_task(_stop_group(proc, pgid or proc.pid, registry, job))
    cancelled = False
    while not cleanup.done():
        try:
            await asyncio.shield(cleanup)
        except asyncio.CancelledError:
            cancelled = True
    cleanup.result()
    if cancelled:
        raise asyncio.CancelledError


async def _launch(cmd: list[str], desktop: bool, source: Path, out: Path, registry: Path,
                  spec: dict[str, Any], raw: str, timeout: float) -> tuple[int, bytes, bytes]:
    env = os.environ.copy()
    if "apiKeyEnv" not in spec and str(spec.get("protocol", "")).strip().lower().startswith("ollama"):
        env.pop("AGENT_API_KEY", None)
    if os.name != "nt":
        registry.touch(mode=0o600, exist_ok=False)
        env["BOTHY_CHILD_PGIDS_FILE"] = str(registry)
    start = asyncio.create_task(asyncio.create_subprocess_exec(
        *cmd, "--spec", "-" if desktop else str(source), "--output", str(out), env=env,
        stdin=asyncio.subprocess.PIPE if desktop else asyncio.subprocess.DEVNULL,
        stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE, start_new_session=os.name != "nt",
        creationflags=0x4 if os.name == "nt" else 0,  # CREATE_SUSPENDED
    ))
    cancelled = False
    while not start.done():
        try:
            await asyncio.shield(start)
        except asyncio.CancelledError:
            cancelled = True
    proc = start.result()
    job = None
    try:
        if os.name == "nt":
            job = _WindowsJob(proc.pid)
        if cancelled:
            raise asyncio.CancelledError
        stdout, stderr = await asyncio.wait_for(proc.communicate(raw.encode() if desktop else None), timeout)
        assert proc.returncode is not None
        return proc.returncode, stdout, stderr
    finally:
        await _terminate_subprocess_group(proc, registry=registry, job=job)


def _verify_execution_result(runner_name: str, result: dict[str, Any], expected_turns: int | None = None) -> None:
    if not isinstance(result, dict):
        raise RuntimeError(f"{runner_name} invalid result")
    turns = result.get("turns")
    if not isinstance(turns, list) or not turns or (expected_turns is not None and len(turns) != expected_turns):
        raise RuntimeError(f"{runner_name} invalid turn count")
    for index, record in enumerate([result, *turns]):
        # bench-jvm only publishes 'ok' at the top level.
        optional_ok = index > 0 and runner_name == "bench_jvm"
        if not (isinstance(record, dict) and record.get("ok", optional_ok) is True
                and record.get("status") == "COMPLETED" and record.get("completionOutcome") == "SUCCEEDED"):
            raise RuntimeError(f"{runner_name} unsuccessful result or turn (index={index})")


_CREDENTIAL_ENV = re.compile(
    r"(?:^|_)(?:KEY|API_?KEY|PRIVATE_KEY|TOKEN|PASSWORD|PASSWD|COOKIE|BEARER)$|SECRET|CREDENTIAL|AUTH", re.I)
_SENSITIVE_HEADER = re.compile(r"key|token|secret|auth|password|cookie|session", re.I)
_CREDENTIAL_NAME = re.compile(
    r"(?:.*[-_])?(?:key|apikey|token|secret|password|passwd|pwd|auth|authorization|sig|signature|session|credential|bearer)", re.I)


def _header_secrets(name: str, value: str) -> set[str]:
    if not _SENSITIVE_HEADER.search(name):
        return set()
    tokens = {value.strip()}
    if "cookie" in name.lower():
        parts = value.split(";")
        if name.lower() == "set-cookie":
            parts = parts[:1]
        tokens.update(part.partition("=")[2].strip() for part in parts)
    return tokens


def _argument_secrets(args: list[str]) -> set[str]:
    tokens = set()
    flags = iter(args)
    for arg in flags:
        if arg == "--":
            break
        if not arg.startswith("-"):
            continue
        name, sep, value = arg.partition("=")
        if name in ("--header", "-H") or arg.startswith("-H"):
            header = arg[2:].lstrip("=") if arg.startswith("-H") else value
            key, _, content = (header or next(flags, "")).partition(":")
            tokens.update(_header_secrets(key, content))
        elif _CREDENTIAL_NAME.fullmatch(name.lstrip("-")):
            tokens.add(value if sep else next(flags, ""))
    return tokens


def _configured_secrets(spec: dict[str, Any]) -> set[str]:
    # The SDK can resolve provider keys implicitly. Other variables must be explicitly inherited.
    values = {value for name, value in os.environ.items() if name.endswith(("_API_KEY", "_TOKEN", "_SECRET_ACCESS_KEY"))}
    inherited = set(spec.get("allowedParentEnvKeys", []))
    if spec.get("apiKeyEnv"):
        values.add(os.getenv(spec["apiKeyEnv"], ""))
    servers = spec.get("mcpServers", []) + spec.get("mcpStdioServers", [])
    for server in servers:
        inherited.update(server.get("allowedParentEnvKeys", []))
        for name, value in (server.get("headers") or {}).items():
            values.update(_header_secrets(name, str(value)))
        values.update(str(v) for k, v in (server.get("env") or {}).items() if _CREDENTIAL_ENV.search(k))
        values.update(_argument_secrets([*server.get("command", [])[1:], *server.get("args", [])]))
    values.update(os.getenv(name, "") for name in inherited if _CREDENTIAL_ENV.search(name))
    for url in [spec.get("baseUrl"), *(server.get("url") for server in servers)]:
        if url:
            parsed = urlsplit(url)
            values.update((parsed.username or "", parsed.password or ""))
            for pair in parsed.query.split("&"):
                for name, value in parse_qsl(pair):
                    if _CREDENTIAL_NAME.fullmatch(name):
                        values.update((value, pair.partition("=")[2]))
    for value in tuple(values):
        values.add(unquote(value))
        values.add(re.sub(r"(?i)^(bearer|basic)\s+", "", value.strip()))
    return {value for value in values if value.strip()}


def _redact(text: str, secrets: set[str]) -> str:
    candidates = [secret for secret in secrets if len(secret) <= len(text)]
    if not candidates:
        return text
    return re.sub("|".join(map(re.escape, sorted(candidates, key=len, reverse=True))), "[REDACTED]", text)


def _public_spec(spec: dict[str, Any], secrets: set[str]) -> dict[str, Any]:
    fields = ("protocol", "model", "backendTools", "approvalPolicy", "enableShellTools",
              "enablePatchTool", "contextWindowTokens", "compactionThresholdRatio",
              "maxModelRounds", "maxToolCallsPerTurn")
    public = {k: _redact(v, secrets) if isinstance(v, str) else v for k, v in spec.items()
              if k in fields and isinstance(v, (str, bool, int, float))}
    public["baseUrl"] = None if not spec.get("baseUrl") else "[REDACTED]"
    public["turnCount"] = len(spec.get("turns", []))
    return public


def _public_result(result: dict[str, Any], secrets: set[str]) -> dict[str, Any]:
    # Only publish execution metadata. Free-form output, traces and diagnostics stay private.
    fields = ("ok", "status", "completionOutcome", "durationMs", "toolCallCount", "runtimeVersion")

    def summary(record: dict[str, Any]) -> dict[str, Any]:
        return {k: _redact(v, secrets) if isinstance(v, str) else v for k, v in record.items()
                if k in fields and isinstance(v, (str, bool, int, float))}

    public = summary(result)
    public["turns"] = [summary(turn) for turn in result["turns"]]
    public["provenance"] = {
        key: value for key, value in result.get("provenance", {}).items()
        if (key in {"agentRuntimeVersion", "buildRevision", "workingTreeStatus", "workingTreeSha256"}
            or re.fullmatch(r"sdkSha256\.agent-[\w.-]+\.jar", key))
        and isinstance(value, str) and re.fullmatch(r"[\w.-]+", value)
    }
    return public


def _inspect_result(result: dict[str, Any], summary: dict[str, Any], secrets: set[str]) -> dict[str, Any]:
    """Keep Inspect scoring fields and sanitized tool evidence without copying arbitrary runner data."""
    report = dict(summary)
    for key in ("metricsExportPath", "metricsPath", "flogPath", "storageDir", "workspaceDir", "sessionId"):
        if isinstance(result.get(key), str):
            report[key] = result[key]
    if isinstance(result.get("metrics"), dict):
        report["metrics"] = result["metrics"]
    report["turns"] = []
    usage_keys = {"inputTokens", "outputTokens", "reasoningTokens", "cacheReadTokens", "cacheWriteTokens"}
    event_keys = {"kind", "tool", "server", "status", "internal", "output", "path", "added", "removed",
                  "attemptId", "reason", "requestId", "choice", "respondResult", "completionOutcome", "code", "message"}
    for source, target in [(result, report), *zip(result["turns"], summary["turns"], strict=True)]:
        if source is not result:
            target = dict(target)
            report["turns"].append(target)
        for key in ("turnId", "finalResponse", "protocol", "model"):
            if isinstance(source.get(key), str):
                target[key] = _redact(source[key], secrets)
        for key in ("usage", "totalUsage"):
            if isinstance(source.get(key), dict):
                target[key] = {k: v for k, v in source[key].items() if k in usage_keys and isinstance(v, int)}
        if isinstance(source.get("trace"), list):
            target["trace"] = [{k: _redact(v, secrets) if isinstance(v, str) else v
                                for k, v in event.items() if k in event_keys and isinstance(v, (str, int, bool))}
                               for event in source["trace"] if isinstance(event, dict)]
    return report


async def _execute(cmd: list[str], runner: str, spec: dict[str, Any], directory: Path, timeout: float) -> dict[str, Any]:
    secrets = _configured_secrets(spec)
    path = directory / "spec.json"
    raw = json.dumps(spec, ensure_ascii=False, indent=2)
    # A runner may echo the entire private request, including non-credential configuration.
    secrets.update((str(spec), json.dumps(spec), raw))
    public = _public_spec(spec, secrets)
    with path.open("x", encoding="utf-8") as stream:
        json.dump(public, stream, ensure_ascii=False, indent=2)
    desktop = runner == "desktop_host"
    with tempfile.TemporaryDirectory(prefix="bothy-input-") as private:
        # The legacy JVM CLI requires a file. Keep it inside a temporary owner-only directory.
        out = Path(private) / "result.json"
        source = Path(private) / "input.json"
        if not desktop:
            source.write_text(raw, encoding="utf-8")
        rc, stdout, stderr = await _launch(cmd, desktop, source, out, Path(private) / "groups", spec, raw, timeout)
        if rc != 0:
            detail = _redact((stderr + b"\n" + stdout).decode(errors="replace"), secrets)
            raise RuntimeError(f"{runner} failed (rc={rc}): {detail}")
        try:
            result = json.loads(out.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            raise RuntimeError(f"{runner} exited 0 but did not write valid JSON") from None
    _verify_execution_result(runner, result, len(spec["turns"]))
    summary = _public_result(result, secrets)
    with (directory / "result.json").open("x", encoding="utf-8") as stream:
        json.dump(summary, stream)
    return _inspect_result(result, summary, secrets)


def _resolve_runner_metrics(
    result: dict[str, Any],
    sample_dir: Path,
    storage_dir: Path,
) -> tuple[Path | None, dict[str, Any]]:
    """Resolve canonical `metrics-export.v1.json` from inline runner output or exported file."""
    inline = result.get("metrics")
    if isinstance(inline, dict) and inline:
        out_path = sample_dir / METRICS_EXPORT_FILENAME
        out_path.write_text(json.dumps(inline, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        return out_path, load_metrics_export(out_path)
    candidates: list[Path] = []
    for key in ("metricsExportPath", "metricsPath"):
        raw_path = result.get(key)
        if isinstance(raw_path, str) and raw_path.strip():
            candidates.append(Path(raw_path))
    candidates.extend([sample_dir / METRICS_EXPORT_FILENAME, storage_dir / METRICS_EXPORT_FILENAME])
    for path in candidates:
        if path.is_file():
            return path, load_metrics_export(path)
    return None, {}


@solver
def jvm_runtime_solver(
    *,
    protocol: str = "openai",
    model: str = "gpt-4o-mini",
    base_url: str | None = None,
    api_key_env: str | None = None,
    backend_tools: str = "direct",
    context_window_tokens: int | None = None,
    compaction_threshold_ratio: float = 0.8,
    max_model_rounds: int | None = None,
    max_tool_calls_per_turn: int | None = None,
    approval_policy: str | None = None,
    allow_sample_mcp_servers: bool = False,
    allow_local_crud_mcp: bool = False,
    mcp_servers: list[dict[str, Any]] | None = None,
    mcp_stdio_servers: list[dict[str, Any]] | None = None,
    enable_shell_tools: bool | None = None,
    enable_patch_tool: bool | None = None,
    runner: str = "bench_jvm",
    system_prompt: str | None = None,
    artifacts_dir: str | None = None,
    timeout_seconds: float = 300.0,
) -> Solver:
    """Run each Inspect sample through samples/bench-jvm or bothy-tui (`runner='desktop_host'`) and attach metrics-export.v1.json."""
    effective_runner = _validate_runner(runner)
    desktop = effective_runner == "desktop_host"
    default_policy = "deny_all" if desktop else "approve_all"
    trusted_policy = _validate_policy(default_policy if approval_policy is None else approval_policy)
    _strict_optional_bool(allow_sample_mcp_servers, "allow_sample_mcp_servers")
    _strict_optional_bool(allow_local_crud_mcp, "allow_local_crud_mcp")
    trusted_shell = _strict_optional_bool(enable_shell_tools, "enable_shell_tools")
    trusted_patch = _strict_optional_bool(enable_patch_tool, "enable_patch_tool")

    def runner_command() -> list[str]:
        if effective_runner == "desktop_host":
            binary = bothy_desktop_bin()
            if not binary.is_file():
                raise FileNotFoundError(
                    f"bothy-tui binary not found at {binary}. Run `./gradlew :bothy-tui:installDist` in workspace/apps/desktop."
                )
            cmd_prefix = [str(binary), "run"]
        else:
            binary = bench_jvm_bin()
            if not binary.is_file():
                raise FileNotFoundError(
                    f"bench-jvm binary not found at {binary}. Run `./gradlew :samples:bench-jvm:installDist` in kmp-agent-runtime."
                )
            cmd_prefix = [str(binary)]
        return cmd_prefix

    async def solve(state: TaskState, _generate: Generate) -> TaskState:
        meta = dict(state.metadata or {})
        cmd_prefix = runner_command()
        base_out = Path(artifacts_dir) if artifacts_dir else Path(tempfile.mkdtemp(prefix="bothy-bench-jvm-"))
        sample_dir = build_safe_sample_dir(base_out, state.sample_id, getattr(state, "epoch", 1))
        sample_dir.mkdir(mode=0o700, parents=True)
        storage_dir = sample_dir / "storage"
        workspace_dir = sample_dir / "workspace"
        storage_dir.mkdir(parents=True, exist_ok=True)
        workspace_dir.mkdir(parents=True, exist_ok=True)

        local_servers: list[LocalMcpServer] = []
        effective_mcp: list[dict[str, Any]] = list(mcp_servers or [])
        if allow_sample_mcp_servers:
            effective_mcp.extend(meta.get("mcp_servers") or [])

        try:
            if allow_local_crud_mcp and meta.get("use_local_crud_mcp"):
                noise = int(meta.get("noise_tool_count") or 0)
                srv = make_crud_mcp_server(noise_tool_count=noise).start()
                local_servers.append(srv)
                effective_mcp.append({"id": meta.get("crud_server_id", "crud"), "url": srv.url})
            elif allow_local_crud_mcp and int(meta.get("noise_tool_count") or 0) > 0:
                srv = LocalMcpServer(server_name="noise", noise_tool_count=int(meta["noise_tool_count"])).start()
                local_servers.append(srv)
                effective_mcp.append({"id": "noise", "url": srv.url})

            ids = [str(server["id"]).strip() for server in effective_mcp + list(mcp_stdio_servers or [])]
            if len(ids) != len(set(ids)) or "" in ids:
                raise ValueError("Duplicate or empty MCP server ID")

            # Security ceiling (P0-2): protocol/model/base_url/api_key_env/runner/mcp_stdio_servers come strictly
            # from trusted solver config; untrusted sample metadata may only tighten permissions, never escalate.
            spec: dict[str, Any] = {
                "storageDir": str(storage_dir),
                "workspaceDir": str(workspace_dir),
                "protocol": protocol,
                "model": model,
                "baseUrl": base_url,
                **({"apiKeyEnv": api_key_env} if api_key_env else {}),
                "backendTools": backend_tools,
                "contextWindowTokens": (context_window_tokens if meta.get("context_window_tokens") is None
                                        else meta["context_window_tokens"]),
                "compactionThresholdRatio": compaction_threshold_ratio,
                "maxModelRounds": meta.get("max_model_rounds", max_model_rounds),
                "maxToolCallsPerTurn": meta.get("max_tool_calls_per_turn", max_tool_calls_per_turn),
                "approvalPolicy": _tighten_policy(trusted_policy, meta.get("approval_policy")),
                "systemPrompt": system_prompt,
                "mcpServers": effective_mcp,
                "turns": _sample_turns(state),
            }
            if meta.get("mock_script"):
                spec["mockScript"] = meta["mock_script"]
            if mcp_stdio_servers:
                spec["mcpStdioServers"] = list(mcp_stdio_servers)
            eff_shell = _tighten_flag(trusted_shell, meta.get("enable_shell_tools"), "enable_shell_tools")
            if desktop or eff_shell is not None:
                spec["enableShellTools"] = bool(eff_shell)
            eff_patch = _tighten_flag(trusted_patch, meta.get("enable_patch_tool"), "enable_patch_tool")
            if desktop or eff_patch is not None:
                spec["enablePatchTool"] = bool(eff_patch)

            result = await _execute(cmd_prefix, effective_runner, spec, sample_dir, timeout_seconds)
            state.metadata["bench_result"] = result
            final_text = str(result.get("finalResponse") or "")
            state.messages.append(ChatMessageAssistant(content=final_text))
            state.output = ModelOutput.from_content(model=str(spec["model"]), content=final_text)

            metrics_export_path, metrics = _resolve_runner_metrics(result, sample_dir, storage_dir)
            if metrics_export_path is not None:
                state.metadata["metrics_export_path"] = str(metrics_export_path)
            if result.get("sessionId"):
                state.metadata["session_id"] = str(result["sessionId"])
            if result.get("flogPath"):
                state.metadata["flog_path"] = str(result["flogPath"])
            state.metadata["harness_metrics"] = metrics
            if local_servers:
                state.metadata["local_mcp_state"] = local_servers[0].state
                state.metadata["local_mcp_calls"] = local_servers[0].call_log
            return state
        finally:
            for srv in local_servers:
                srv.stop()

    return solve


def desktop_host_solver(**kwargs: Any) -> Solver:
    """
    Fail-closed Inspect solver running samples through Bothy Desktop Host (`bothy-tui run`).
    Defaults `approval_policy='deny_all'`, `enable_shell_tools=False`, and `enable_patch_tool=False`;
    callers must opt in explicitly to privileged capabilities.
    """
    kwargs["runner"] = "desktop_host"
    kwargs.setdefault("approval_policy", "deny_all")
    kwargs.setdefault("enable_shell_tools", False)
    kwargs.setdefault("enable_patch_tool", False)
    return jvm_runtime_solver(**kwargs)
