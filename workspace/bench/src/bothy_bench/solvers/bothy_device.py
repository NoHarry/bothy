"""Plug 2: Inspect AI solver driving Bothy on a real Android device/emulator via localabstract:bothy JSON-RPC."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path
import re
import sqlite3
import subprocess
import tempfile
import time
from typing import Any

from inspect_ai.model import ChatMessageAssistant, ModelOutput
from inspect_ai.solver import Generate, Solver, TaskState, solver

from ..budget import QuotaExhaustedError, RunBudgetGuard, detect_quota_error
from ..environments.filesystem_mcp import make_filesystem_mcp_server
from ..environments.mock_mcp import LocalMcpServer, make_crud_mcp_server
from ..environments.playground import PlaygroundClient
from ..experiment import record_effective_model
from .device_turns import UserResponder, reconcile_status, run_turns
from ..metrics import extract_log_metrics, pull_device_log_db

BOTHY_PACKAGE = "cc.noharry.bothy"
BOTHY_MAIN_ACTIVITY = f"{BOTHY_PACKAGE}/.MainActivity"
_DEVICE_LOCKS: dict[str, asyncio.Lock] = {}


def _device_lock(serial: str | None) -> asyncio.Lock:
    key = serial or "default"
    lock = _DEVICE_LOCKS.get(key)
    if lock is None:
        lock = asyncio.Lock()
        _DEVICE_LOCKS[key] = lock
    return lock


def _adb(serial: str | None, *args: str, check: bool = True) -> str:
    cmd = ["adb"] + (["-s", serial] if serial else []) + list(args)
    proc = subprocess.run(cmd, capture_output=True, text=True, check=check)
    return proc.stdout


def sample_device_mem_kb(serial: str | None, package: str = BOTHY_PACKAGE) -> tuple[int | None, int | None]:
    """Sample app (TOTAL PSS, Java Heap) memory in KiB via one dumpsys meminfo call."""
    try:
        out = _adb(serial, "shell", "dumpsys", "meminfo", package, check=False)
        pss_m = re.search(r"TOTAL PSS:\s+(\d+)", out) or re.search(r"TOTAL\s+(\d+)\s+", out)
        heap_m = re.search(r"Java Heap:\s+(\d+)", out)
        return (int(pss_m.group(1)) if pss_m else None), (int(heap_m.group(1)) if heap_m else None)
    except Exception:
        return None, None


def sample_device_pss_kb(serial: str | None, package: str = BOTHY_PACKAGE) -> int | None:
    """Sample app TOTAL PSS memory in KiB via dumpsys meminfo."""
    return sample_device_mem_kb(serial, package)[0]


def _dir_size_bytes(path: Path) -> int:
    if not path.is_dir():
        return 0
    return sum(p.stat().st_size for p in path.rglob("*") if p.is_file())


def _sha_hex(raw: Any) -> str | None:
    if isinstance(raw, (bytes, bytearray, memoryview)):
        return bytes(raw).hex().lower()
    if isinstance(raw, str) and raw:
        return raw.lower()
    return None


def _prune_cas_blobs_dir(blobs_dir: Path, keep_shas: set[str]) -> None:
    if not blobs_dir.is_dir():
        return
    for entry in list(blobs_dir.rglob("*")):
        if not entry.is_file():
            continue
        name = entry.name.lower()
        rel = entry.relative_to(blobs_dir)
        is_kept = len(rel.parts) == 2 and name in keep_shas and rel.parts[0].lower() == name[:2]
        if not is_kept:
            entry.unlink(missing_ok=True)
    for directory in sorted((p for p in blobs_dir.rglob("*") if p.is_dir()), key=lambda p: len(p.parts), reverse=True):
        try:
            directory.rmdir()
        except OSError:
            pass


def prune_sample_log_db(db_path: Path, thread_id: str) -> bool:
    """Prune unrelated threads and unreferenced blobs (Format 4 CAS + legacy v1) from a pulled log.db copy."""
    if not db_path.is_file():
        return False
    keep_shas: set[str] | None = None
    conn = sqlite3.connect(str(db_path))
    try:
        row = conn.execute("SELECT log FROM logs WHERE thread = ? ORDER BY log DESC LIMIT 1", (thread_id,)).fetchone()
        if row is None:
            return False
        keep_log = int(row[0])
        lo = keep_log << 40
        hi = (keep_log + 1) << 40
        user_version = int(conn.execute("PRAGMA user_version").fetchone()[0])
        tables = {r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()}
        conn.execute("PRAGMA journal_mode=DELETE")
        conn.execute("DELETE FROM records WHERE id < ? OR id >= ?", (lo, hi))
        conn.execute("DELETE FROM logs WHERE log != ?", (keep_log,))
        if "snapshots" in tables:
            conn.execute("DELETE FROM snapshots WHERE log != ?", (keep_log,))
        if "indexes" in tables:
            conn.execute("DELETE FROM indexes WHERE log != ?", (keep_log,))
        if user_version >= 2:
            if "blob_refs" in tables:
                conn.execute("DELETE FROM blob_refs WHERE log != ?", (keep_log,))
            if "blob_objects" in tables:
                if "blob_refs" in tables:
                    conn.execute("DELETE FROM blob_objects WHERE sha256 NOT IN (SELECT sha256 FROM blob_refs)")
                else:
                    conn.execute("DELETE FROM blob_objects")
            if "blob_gc" in tables:
                conn.execute("DELETE FROM blob_gc")
            keep_shas = set()
            if "blob_refs" in tables:
                for (raw_sha,) in conn.execute("SELECT DISTINCT sha256 FROM blob_refs").fetchall():
                    digest = _sha_hex(raw_sha)
                    if digest:
                        keep_shas.add(digest)
        else:
            if "blob_refs" in tables:
                conn.execute("DELETE FROM blob_refs WHERE log != ?", (keep_log,))
            if "blobs" in tables:
                if "blob_refs" in tables:
                    conn.execute("DELETE FROM blobs WHERE sha256 NOT IN (SELECT sha256 FROM blob_refs)")
                else:
                    conn.execute("DELETE FROM blobs")
        conn.commit()
        conn.execute("VACUUM")
    finally:
        conn.close()
    for suffix in ("-wal", "-shm"):
        p = db_path.with_name(db_path.name + suffix)
        if p.exists():
            p.unlink(missing_ok=True)
    if keep_shas is not None:
        _prune_cas_blobs_dir(db_path.parent / "blobs", keep_shas)
    return True


def _compact_pulled_log_db(db_path: Path, thread_id: str, *, min_bytes: int = 4 * 1024 * 1024) -> None:
    """Prune unrelated threads and large unreferenced blobs from a per-sample pulled log.db copy."""
    if not db_path.is_file():
        return
    total_bytes = db_path.stat().st_size + _dir_size_bytes(db_path.parent / "blobs")
    if total_bytes < min_bytes:
        return
    try:
        prune_sample_log_db(db_path, thread_id)
    except Exception:
        pass


class BothyProtocolClient:
    """Async line-delimited JSON-RPC client speaking Bothy's debug socket protocol."""

    def __init__(self, host: str = "127.0.0.1", port: int = 8791) -> None:
        self.host = host
        self.port = port
        self._reader: asyncio.StreamReader | None = None
        self._writer: asyncio.StreamWriter | None = None
        self._next_id = 1
        self._pending: dict[int, asyncio.Future[Any]] = {}
        self._reader_task: asyncio.Task[None] | None = None
        self._notifications: asyncio.Queue[tuple[str, dict[str, Any]]] = asyncio.Queue()
        self._on_approval: Any = None
        self.initialize_result: dict[str, Any] = {}
        self.model_editor: dict[str, Any] = {}
        self.mcp_providers: list[dict[str, Any]] = []
        self._mcp_changed = asyncio.Event()

    async def connect(self, *, approvals: bool = True, on_approval: Any = None) -> dict[str, Any]:
        self._on_approval = on_approval
        self._reader, self._writer = await asyncio.open_connection(
            self.host,
            self.port,
            limit=64 * 1024 * 1024,
        )
        self._reader_task = asyncio.create_task(self._read_loop())
        self.initialize_result = await self.request(
            "initialize",
            {
                "clientInfo": {"name": "bothy-bench", "version": "0.1.0"},
                "capabilities": {"approvals": approvals},
            },
        )
        self.mcp_providers = _extract_mcp_providers(self.initialize_result)
        self._mcp_changed.clear()
        await self.notify("initialized", {})
        return self.initialize_result

    async def close(self) -> None:
        if self._reader_task is not None:
            self._reader_task.cancel()
            try:
                await self._reader_task
            except asyncio.CancelledError:
                pass
            self._reader_task = None
        if self._writer is not None:
            self._writer.close()
            try:
                await self._writer.wait_closed()
            except Exception:
                pass
            self._writer = None

    async def request(self, method: str, params: dict[str, Any] | None = None, *, timeout: float = 30.0) -> Any:
        assert self._writer is not None
        req_id = self._next_id
        self._next_id += 1
        fut: asyncio.Future[Any] = asyncio.get_running_loop().create_future()
        self._pending[req_id] = fut
        await self._send({"id": req_id, "method": method, "params": params or {}})
        return await asyncio.wait_for(fut, timeout=timeout)

    async def notify(self, method: str, params: dict[str, Any] | None = None) -> None:
        await self._send({"method": method, "params": params or {}})

    async def next_notification(self, timeout: float) -> tuple[str, dict[str, Any]]:
        return await asyncio.wait_for(self._notifications.get(), timeout=timeout)

    async def _send(self, payload: dict[str, Any]) -> None:
        assert self._writer is not None
        self._writer.write((json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8"))
        await self._writer.drain()

    async def _read_loop(self) -> None:
        assert self._reader is not None
        try:
            while True:
                raw = await self._reader.readline()
                if not raw:
                    break
                text = raw.decode("utf-8", errors="replace").strip()
                if not text:
                    continue
                msg = json.loads(text)
                if "method" in msg and "id" in msg:
                    decision = {"decision": "approve"}
                    if self._on_approval is not None:
                        decision = self._on_approval(msg["method"], msg.get("params") or {})
                    if decision is None:
                        await self._send({"id": msg["id"], "error": {"code": -32001, "message": "unanswered"}})
                    else:
                        await self._send({"id": msg["id"], "result": decision})
                elif "method" in msg:
                    params = msg.get("params") or {}
                    if msg["method"] == "state/changed":
                        section = params.get("section") or {}
                        if section.get("type") == "model":
                            self.model_editor = section.get("configEditor") or {}
                        elif section.get("type") == "mcp":
                            self.mcp_providers = list(section.get("mcpProviders") or section.get("servers") or [])
                            self._mcp_changed.set()
                    await self._notifications.put((str(msg["method"]), params))
                elif "id" in msg:
                    fut = self._pending.pop(msg["id"], None)
                    if fut is not None and not fut.done():
                        if "error" in msg and msg["error"]:
                            fut.set_exception(RuntimeError(str(msg["error"])))
                        else:
                            fut.set_result(msg.get("result"))
        finally:
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_exception(ConnectionError("Bothy protocol connection closed"))
            self._pending.clear()


def _launch_bothy_activity(serial: str | None, package: str = BOTHY_PACKAGE) -> None:
    """Start Bothy's launcher activity so the process holds an active foreground task."""
    _adb(serial, "shell", "monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1", check=False)


def _index_sections(init_res: dict[str, Any] | None) -> dict[str, dict[str, Any]]:
    return {
        s["type"]: s
        for s in ((init_res or {}).get("snapshot") or {}).get("sections", [])
        if isinstance(s, dict) and "type" in s
    }


def _extract_mcp_providers(init_res: dict[str, Any] | None) -> list[dict[str, Any]]:
    mcp = _index_sections(init_res).get("mcp") or {}
    return list(mcp.get("mcpProviders") or mcp.get("servers") or [])


def _android_use_already_off(sections: dict[str, dict[str, Any]]) -> bool:
    prefs = (sections.get("preferences") or {}).get("preferences") or {}
    view = prefs.get("androidUse")
    if not isinstance(view, dict):
        return False
    return view.get("enabled") is False and str(view.get("state") or "").upper() == "OFF"


async def _configure_android_use(
    client: Any,
    init_res: dict[str, Any],
    *,
    want_on: bool,
    serial: str | None,
    port: int,
    package: str,
    on_approval: Any,
    foreground_settle_seconds: float = 0.5,
) -> tuple[Any, dict[str, Any]]:
    """Toggle tools/setAndroidUse safely, preventing or recovering from taskless SIGKILL on disable."""
    sections = _index_sections(init_res)
    if not want_on and not _android_use_already_off(sections):
        _launch_bothy_activity(serial, package)
        if foreground_settle_seconds > 0:
            await asyncio.sleep(foreground_settle_seconds)
    try:
        await client.request("tools/setAndroidUse", {"on": want_on})
        return client, init_res
    except (ConnectionError, OSError):
        if want_on:
            raise
    # Disabling AndroidUse unbinds AndroidUseAccessibilityService; if Bothy had no foreground task
    # (e.g. right after android_world), ActivityManager may SIGKILL it mid-RPC after persisting the switch.
    await client.close()
    _launch_bothy_activity(serial, package)
    await ensure_bothy_socket(serial, local_port=port, package=package)
    fresh = BothyProtocolClient(port=port)
    try:
        fresh_init = await fresh.connect(approvals=True, on_approval=on_approval)
        await fresh.request("tools/setAndroidUse", {"on": False})
    except BaseException:
        await fresh.close()
        raise
    return fresh, fresh_init


def _extract_saved_mcp_id(result: Any) -> str | None:
    """Extract a server-assigned MCP id directly from an mcp/save JSON-RPC response, if present."""
    if not isinstance(result, dict):
        return None
    for key in ("id", "serverId"):
        value = result.get(key)
        if isinstance(value, str) and value.strip():
            return value.strip()
    server = result.get("server")
    if isinstance(server, dict):
        value = server.get("id")
        if isinstance(value, str) and value.strip():
            return value.strip()
    return None


def _mcp_provider_url(provider: dict[str, Any]) -> str:
    server = provider.get("server")
    if isinstance(server, dict) and isinstance(server.get("url"), str):
        return server["url"].strip()
    if isinstance(provider.get("url"), str):
        return provider["url"].strip()
    return ""


def _match_saved_mcp_id_from_providers(
    providers: list[dict[str, Any]],
    *,
    before_ids: set[str],
    url: str,
    label: str,
) -> str | None:
    """Resolve the server-assigned MCP id from live mcpProviders state after mcp/save."""
    target_url = url.strip()
    added = [p for p in providers if isinstance(p, dict) and p.get("id") and str(p["id"]) not in before_ids]
    for provider in added:
        if target_url and _mcp_provider_url(provider) == target_url:
            return str(provider["id"])
    if len(added) == 1:
        return str(added[0]["id"])
    for provider in added:
        if str(provider.get("label") or "").strip() == label.strip():
            return str(provider["id"])
    for provider in providers:
        if isinstance(provider, dict) and provider.get("id") and target_url and _mcp_provider_url(provider) == target_url:
            return str(provider["id"])
    return None


async def _save_temp_mcp_server(
    client: Any,
    *,
    preferred_id: str,
    label: str,
    url: str,
    known_ids: set[str],
    state_wait_seconds: float = 0.5,
) -> str:
    """Register a temporary HTTP MCP server and return the actual server-assigned id for cleanup."""
    before_ids = set(known_ids)
    current_providers = getattr(client, "mcp_providers", None)
    if isinstance(current_providers, list):
        before_ids.update(str(p["id"]) for p in current_providers if isinstance(p, dict) and p.get("id"))
    mcp_changed = getattr(client, "_mcp_changed", None)

    res = await client.request(
        "mcp/save",
        {
            "preferredId": preferred_id,
            "label": label,
            "kind": "HTTP",
            "url": url,
        },
    )
    if isinstance(res, dict) and res.get("error"):
        raise RuntimeError(f"mcp/save rejected {preferred_id!r}: {res['error']}")

    assigned_id = _extract_saved_mcp_id(res)
    if assigned_id is None and isinstance(getattr(client, "mcp_providers", None), list):
        assigned_id = _match_saved_mcp_id_from_providers(
            client.mcp_providers,
            before_ids=before_ids,
            url=url,
            label=label,
        )
        if assigned_id is None and isinstance(mcp_changed, asyncio.Event) and state_wait_seconds > 0:
            deadline = time.monotonic() + state_wait_seconds
            while assigned_id is None:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                mcp_changed.clear()
                try:
                    await asyncio.wait_for(mcp_changed.wait(), timeout=remaining)
                except TimeoutError:
                    break
                assigned_id = _match_saved_mcp_id_from_providers(
                    client.mcp_providers,
                    before_ids=before_ids,
                    url=url,
                    label=label,
                )
    resolved = assigned_id or preferred_id
    known_ids.add(resolved)
    return resolved


def _restart_bothy_preserving_accessibility(serial: str | None, package: str = BOTHY_PACKAGE) -> None:
    """Cleanly restart Bothy when wedged/timed-out/high-PSS while preserving AndroidUse & AndroidWorld accessibility."""
    cur_acc = _adb(
        serial, "shell", "settings", "get", "secure", "enabled_accessibility_services", check=False
    ).strip()
    _adb(serial, "shell", "am", "force-stop", package, check=False)
    time.sleep(1.0)
    if cur_acc and cur_acc != "null":
        _adb(serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", cur_acc, check=False)
        _adb(serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1", check=False)
    _launch_bothy_activity(serial, package)


def maybe_restart_bothy_if_unhealthy(
    serial: str | None,
    package: str = BOTHY_PACKAGE,
    *,
    turn_outcomes: list[dict[str, Any]],
    pss_kb: int | None,
    java_heap_kb: int | None,
) -> bool:
    """Restart Bothy when timed out or memory pressure is high, preserving accessibility services."""
    if (
        any(o.get("outcome") == "timeout" for o in turn_outcomes)
        or pss_kb is None
        or pss_kb > 450 * 1024
        or (java_heap_kb or 0) > 120 * 1024
    ):
        _restart_bothy_preserving_accessibility(serial, package)
        return True
    return False


def _bothy_needs_restart(
    *,
    turn_outcomes: list[dict[str, Any]],
    pss_kb: int | None,
    java_heap_kb: int | None,
) -> bool:
    return (
        any(o.get("outcome") == "timeout" for o in turn_outcomes)
        or pss_kb is None
        or pss_kb > 450 * 1024
        or (java_heap_kb or 0) > 120 * 1024
    )


async def ensure_bothy_socket(
    serial: str | None,
    *,
    local_port: int = 8791,
    package: str = BOTHY_PACKAGE,
    socket_name: str = "bothy",
    wait_seconds: float = 20.0,
) -> None:
    """Forward localabstract:bothy to localhost and launch/recover Bothy if its server socket is unresponsive."""
    _adb(serial, "forward", f"tcp:{local_port}", f"localabstract:{socket_name}")

    async def probe() -> bool:
        client = BothyProtocolClient(port=local_port)
        try:
            await asyncio.wait_for(client.connect(approvals=False), timeout=4.0)
            return True
        except Exception:
            return False
        finally:
            await client.close()

    if await probe():
        return
    _launch_bothy_activity(serial, package)
    first_deadline = time.monotonic() + min(6.0, wait_seconds)
    while time.monotonic() < first_deadline:
        if await probe():
            return
        await asyncio.sleep(0.5)
    # Process may be wedged (e.g. runaway timed-out turn or memory pressure): clean restart preserving accessibility.
    _restart_bothy_preserving_accessibility(serial, package)
    _adb(serial, "forward", f"tcp:{local_port}", f"localabstract:{socket_name}")
    deadline = time.monotonic() + wait_seconds
    while time.monotonic() < deadline:
        if await probe():
            return
        await asyncio.sleep(0.5)
    raise RuntimeError(f"Bothy debug protocol socket localabstract:{socket_name} unreachable on port {local_port}")


@solver
def bothy_device_solver(
    *,
    serial: str | None = None,
    port: int = 8791,
    playground_port: int = 8790,
    package: str = BOTHY_PACKAGE,
    profile_id: str | None = None,
    model_name: str | None = None,
    variant: str | None = None,
    android_use: bool | None = None,
    use_playground: bool = True,
    artifacts_dir: str | None = None,
    turn_timeout_seconds: float = 240.0,
    pull_log: bool = True,
    max_cost_cny: float | None = 40.0,
    price_profile: str = "deepseek-flash",
    ollama_port: int | None = None,
    user_responder: UserResponder | None = None,
    max_user_replies: int = 2,
    respond_on_completion: bool = False,
    defer_post_sample_restart: bool = False,
) -> Solver:
    """Drive a live Bothy debug APK over JSON-RPC with strict device serialization, budget guard, and log.db pull."""

    if max_user_replies < 0:
        raise ValueError("max_user_replies must be nonnegative")
    base_out = Path(artifacts_dir) if artifacts_dir else Path(tempfile.mkdtemp(prefix="bothy-bench-device-"))
    budget = RunBudgetGuard(max_cost_cny, base_out / "budget_ledger.json", price_profile=price_profile)

    async def solve(state: TaskState, _generate: Generate) -> TaskState:
        async with _device_lock(serial):
            return await _solve_serialized(state)

    async def _solve_serialized(state: TaskState) -> TaskState:
        meta = dict(state.metadata or {})
        budget.check_before_sample(str(state.sample_id))
        sample_dir = base_out / f"sample_{state.sample_id}"
        sample_dir.mkdir(parents=True, exist_ok=True)
        if (sample_dir / "log.db").exists():
            sample_dir = Path(tempfile.mkdtemp(prefix="retry-", dir=sample_dir))
        state.metadata["scorer_status"] = "NOT_SCORED"

        playground: PlaygroundClient | None = None
        if use_playground and meta.get("use_playground", True):
            playground = PlaygroundClient(serial, local_port=playground_port)
            playground.reset(meta.get("playground_initial_patch"))

        local_servers: list[LocalMcpServer] = []
        reversed_ports: list[int] = []
        registered_mcp_ids: list[str] = []
        registered_mcp_urls: set[str] = set()

        if ollama_port:
            _adb(serial, "reverse", f"tcp:{ollama_port}", f"tcp:{ollama_port}")
            reversed_ports.append(int(ollama_port))

        if meta.get("wake_screen") or meta.get("android_use", android_use):
            _adb(serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP", check=False)

        await ensure_bothy_socket(serial, local_port=port, package=package)
        deny_tools = set(meta.get("deny_tools") or [])
        approval_events: list[dict[str, Any]] = []

        def handle_server_request(method: str, params: dict[str, Any]) -> dict[str, Any] | None:
            if method != "approval/request":
                return None
            tool = str(params.get("toolName") or params.get("domain") or "")
            decision = "deny" if any(d in tool for d in deny_tools) else "approve"
            approval_events.append({"tool": tool, "decision": decision, "params": params})
            return {"decision": decision}

        client = BothyProtocolClient(port=port)
        turns = meta.get("turns") if isinstance(meta.get("turns"), list) and meta.get("turns") else [state.input_text]
        restore_memory = False
        execution_error: Exception | None = None
        thread_id: str | None = None

        try:
            init_res = await client.connect(approvals=True, on_approval=handle_server_request)
            effective_android_use = meta.get("android_use", android_use)
            if effective_android_use is not None:
                client, init_res = await _configure_android_use(
                    client,
                    init_res,
                    want_on=bool(effective_android_use),
                    serial=serial,
                    port=port,
                    package=package,
                    on_approval=handle_server_request,
                )
            sections = _index_sections(init_res)
            editor = (sections.get("model") or {}).get("configEditor") or {}
            if meta.get("isolate_user_memory"):
                memory = sections.get("memory")
                if memory is None:
                    state.metadata["user_memory_isolation"] = "section_unavailable"
                elif (memory.get("memory") or {}).get("enabled", True):
                    restore_memory = True
                    await client.request("memory/setEnabled", {"on": False})
                    state.metadata["user_memory_isolation"] = "disabled_for_sample"
                else:
                    state.metadata["user_memory_isolation"] = "already_disabled"
            existing_mcps = {
                str(s.get("id")): bool(s.get("enabled", True))
                for s in _extract_mcp_providers(init_res)
                if s.get("id")
            }
            known_mcp_ids = set(existing_mcps)
            want_pg = bool(use_playground and meta.get("use_playground", True))
            if want_pg:
                for pg_id, pg_label, pg_path in (
                    ("cabin", "虚拟座舱", "/cabin/mcp"),
                    ("home", "虚拟小家", "/home/mcp"),
                ):
                    if pg_id not in existing_mcps:
                        await client.request(
                            "mcp/save",
                            {
                                "preferredId": pg_id,
                                "label": pg_label,
                                "kind": "HTTP",
                                "url": f"http://127.0.0.1:8790{pg_path}",
                            },
                        )
                        known_mcp_ids.add(pg_id)
                    elif not existing_mcps[pg_id]:
                        await client.request("mcp/setEnabled", {"id": pg_id, "enabled": True})
            else:
                for pg_id in ("cabin", "home"):
                    if existing_mcps.get(pg_id):
                        await client.request("mcp/setEnabled", {"id": pg_id, "enabled": False})

            if meta.get("use_local_crud_mcp") or int(meta.get("noise_tool_count") or 0) > 0:
                noise = int(meta.get("noise_tool_count") or 0)
                srv = (
                    make_crud_mcp_server(noise_tool_count=noise)
                    if meta.get("use_local_crud_mcp")
                    else LocalMcpServer(server_name="bench-noise", noise_tool_count=noise)
                ).start()
                local_servers.append(srv)
                assert srv._httpd is not None
                srv_port = srv._httpd.server_port
                _adb(serial, "reverse", f"tcp:{srv_port}", f"tcp:{srv_port}")
                reversed_ports.append(srv_port)
                mcp_id = str(meta.get("crud_server_id") or "bench_crud")
                mcp_url = f"http://127.0.0.1:{srv_port}/mcp"
                saved_id = await _save_temp_mcp_server(
                    client,
                    preferred_id=mcp_id,
                    label="Bench MCP",
                    url=mcp_url,
                    known_ids=known_mcp_ids,
                )
                registered_mcp_ids.append(saved_id)
                registered_mcp_urls.add(mcp_url)

            if meta.get("filesystem_root"):
                fs_srv = make_filesystem_mcp_server(meta["filesystem_root"], server_name="filesystem").start()
                local_servers.append(fs_srv)
                assert fs_srv._httpd is not None
                fs_port = fs_srv._httpd.server_port
                _adb(serial, "reverse", f"tcp:{fs_port}", f"tcp:{fs_port}")
                reversed_ports.append(fs_port)
                fs_id = str(meta.get("filesystem_server_id") or "filesystem")
                fs_url = f"http://127.0.0.1:{fs_port}/mcp"
                saved_fs_id = await _save_temp_mcp_server(
                    client,
                    preferred_id=fs_id,
                    label="Filesystem",
                    url=fs_url,
                    known_ids=known_mcp_ids,
                )
                registered_mcp_ids.append(saved_fs_id)
                registered_mcp_urls.add(fs_url)

            for extra_srv in meta.get("extra_mcp_servers") or []:
                ext_port = int(extra_srv["port"])
                ext_path = str(extra_srv.get("path") or "/mcp")
                ext_id = str(extra_srv["id"])
                ext_label = str(extra_srv.get("label") or ext_id)
                _adb(serial, "reverse", f"tcp:{ext_port}", f"tcp:{ext_port}")
                reversed_ports.append(ext_port)
                ext_url = f"http://127.0.0.1:{ext_port}{ext_path}"
                saved_ext_id = await _save_temp_mcp_server(
                    client,
                    preferred_id=ext_id,
                    label=ext_label,
                    url=ext_url,
                    known_ids=known_mcp_ids,
                )
                registered_mcp_ids.append(saved_ext_id)
                registered_mcp_urls.add(ext_url)

            if profile_id or model_name or variant:
                select_params: dict[str, Any] = {}
                if profile_id:
                    select_params["profileId"] = profile_id
                if model_name:
                    select_params["model"] = model_name
                if variant:
                    select_params["variant"] = variant
                await client.request("model/select", select_params)
                editor = {**editor, **select_params}

            started = await client.request("thread/start", {})
            thread_id = str(started["threadId"])
            await client.request("thread/subscribe", {"threadId": thread_id})

            started_at = time.monotonic()
            try:
                await run_turns(client, thread_id, turns, state, turn_timeout_seconds, user_responder,
                                max_user_replies, respond_on_completion)
            except Exception as error:
                # Earlier model calls still cost money if a later turn or the simulator fails.
                execution_error = error
                state.metadata["execution_error"] = type(error).__name__
                state.metadata["scorer_status"] = "ERROR"
            state.metadata["task_wall_seconds"] = round(time.monotonic() - started_at, 3)
            final_text = state.metadata.get("final_answer", "")
            turn_outcomes = state.metadata["turn_outcomes"]
            state.metadata["bothy_server_info"] = init_res.get("serverInfo")
        finally:
            if restore_memory:
                try:
                    await client.request("memory/setEnabled", {"on": True}, timeout=5)
                except (TimeoutError, ConnectionError, RuntimeError) as error:
                    state.metadata["user_memory_restore_error"] = str(error)
            cleanup_ids = list(dict.fromkeys(registered_mcp_ids))
            current_providers = getattr(client, "mcp_providers", None)
            if registered_mcp_urls and isinstance(current_providers, list):
                for provider in current_providers:
                    if isinstance(provider, dict) and provider.get("id") and _mcp_provider_url(provider) in registered_mcp_urls:
                        pid = str(provider["id"])
                        if pid not in cleanup_ids:
                            cleanup_ids.append(pid)
            for mcp_id in cleanup_ids:
                try:
                    await client.request("mcp/delete", {"id": mcp_id}, timeout=5.0)
                except Exception:
                    pass
            await client.close()
            for srv_port in reversed_ports:
                _adb(serial, "reverse", "--remove", f"tcp:{srv_port}", check=False)
            for srv in local_servers:
                srv.stop()

        if local_servers:
            state.metadata["local_mcp_state"] = local_servers[0].state
            state.metadata["local_mcp_calls"] = local_servers[0].call_log

        state.messages.append(ChatMessageAssistant(content=final_text))
        state.output = ModelOutput.from_content(model=model_name or profile_id or "bothy-device", content=final_text)
        state.metadata["thread_id"] = thread_id
        state.metadata["turn_outcomes"] = turn_outcomes
        state.metadata["approval_events"] = approval_events
        pss_kb, java_heap_kb = sample_device_mem_kb(serial, package)
        state.metadata["device_pss_kb"] = pss_kb
        state.metadata["max_sampled_post_turn_pss_mb"] = round(pss_kb / 1024, 3) if pss_kb is not None else None
        state.metadata["device_java_heap_kb"] = java_heap_kb

        if playground is not None:
            state.metadata["playground_state"] = playground.read_state()

        metrics = {}
        if pull_log and thread_id:
            db_path, pulled_thread = pull_device_log_db(serial, package, sample_dir, thread_id=thread_id)
            state.metadata["db_path"] = str(db_path)
            metrics = extract_log_metrics(
                db_path,
                pulled_thread,
                display_tool_prefixes=("mcp__app_ui__",),
            )
            reconcile_status(state.metadata, metrics)
            metrics.setdefault("latency", {})["task_wall_seconds"] = state.metadata["task_wall_seconds"]
            _compact_pulled_log_db(db_path, pulled_thread)
            sample_cny, total_cny = budget.record_sample(str(state.sample_id), metrics)
            metrics["estimated_cost_cny"] = sample_cny
            state.metadata["estimated_cost_cny"] = sample_cny
            state.metadata["cumulative_cost_cny"] = total_cny
            state.metadata["baseline_cost_cny"] = budget.baseline_cny()
            state.metadata["harness_metrics"] = metrics
        effective_editor = {**editor, **(getattr(client, "model_editor", None) or {})}
        record_effective_model(state.metadata, base_out, effective_editor, metrics)
        if execution_error:
            raise execution_error

        outcome_blob = json.dumps(turn_outcomes, ensure_ascii=False)
        if detect_quota_error(outcome_blob) or detect_quota_error(final_text):
            raise QuotaExhaustedError(
                f"Provider balance/quota exhausted during sample '{state.sample_id}'. "
                "Top up balance or switch profile (e.g. Ollama), then run `bothy-bench resume <eval_log>`."
            )
        needs_restart = _bothy_needs_restart(
            turn_outcomes=turn_outcomes,
            pss_kb=pss_kb,
            java_heap_kb=java_heap_kb,
        )
        state.metadata["needs_post_eval_restart"] = needs_restart
        if needs_restart and not defer_post_sample_restart:
            _restart_bothy_preserving_accessibility(serial, package)
        return state

    return solve
