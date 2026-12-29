"""Plug 2: Inspect AI solver driving Bothy on a real Android device/emulator via localabstract:bothy JSON-RPC."""

from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
import json
import logging
from pathlib import Path
import re
import subprocess
import tempfile
import time
from typing import Any

from inspect_ai.model import ChatMessageAssistant, ModelOutput
from inspect_ai.solver import Generate, Solver, TaskState, solver

from ..paths import build_safe_sample_dir
from ..budget import QuotaExhaustedError, RunBudgetGuard, detect_quota_error
from ..environments.filesystem_mcp import make_filesystem_mcp_server
from ..environments.mock_mcp import LocalMcpServer, make_crud_mcp_server
from ..environments.playground import PlaygroundClient
from ..experiment import record_effective_model
from .device_turns import UserResponder, reconcile_status, run_turns
from ..metrics import export_device_metrics

BOTHY_PACKAGE = "cc.noharry.bothy"
BOTHY_MAIN_ACTIVITY = f"{BOTHY_PACKAGE}/.MainActivity"
_DEVICE_LOCKS: dict[str, asyncio.Lock] = {}
_MCP_STATE_WAIT_SECONDS = 0.5
_MCP_SAVE_TIMEOUT_SECONDS = 30.0
logger = logging.getLogger(__name__)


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
        self.has_mcp_snapshot: bool = False
        self.uses_bothy_state: bool = False
        self._mcp_generation: int = 0
        self._mcp_changed = asyncio.Event()

    @property
    def is_disconnected(self) -> bool:
        return self._writer is None or (self._reader_task is not None and self._reader_task.done())

    async def connect(self, *, approvals: bool = True, on_approval: Any = None) -> dict[str, Any]:
        self._on_approval = on_approval
        self._reader, self._writer = await asyncio.open_connection(
            self.host,
            self.port,
            limit=64 * 1024 * 1024,
        )
        self.mcp_providers = []
        self.has_mcp_snapshot = False
        self._mcp_generation = 0
        self._mcp_changed.clear()
        self._reader_task = asyncio.create_task(self._read_loop())
        try:
            self.initialize_result = await self.request(
                "initialize",
                {
                    "clientName": "bothy-bench",
                    "clientVersion": "0.1.0",
                    "capabilities": ["approvals"] if approvals else [],
                },
            )
            await self.notify("initialized", {})
            if "snapshot" not in self.initialize_result:
                try:
                    domain = await self.request("bothy/state", {}, timeout=10.0)
                    if isinstance(domain, dict):
                        self.uses_bothy_state = True
                        if isinstance(domain.get("configEditor"), dict):
                            self.model_editor = domain["configEditor"]
                        self.initialize_result = _merge_bothy_domain_snapshot(self.initialize_result, domain)
                except Exception:
                    pass
            if self._mcp_generation == 0:
                self.has_mcp_snapshot = "mcp" in _index_sections(self.initialize_result)
                self.mcp_providers = _extract_mcp_providers(self.initialize_result)
                self._mcp_changed.clear()
            return self.initialize_result
        except BaseException:
            await self.close()
            raise

    async def close(self) -> None:
        task = self._reader_task
        self._reader_task = None
        writer = self._writer
        self._writer = None
        self._reader = None
        try:
            if task is not None:
                if not task.done():
                    task.cancel()
                try:
                    await task
                except (asyncio.CancelledError, OSError, EOFError, asyncio.IncompleteReadError):
                    pass
        finally:
            if writer is not None:
                try:
                    writer.close()
                except (OSError, EOFError, RuntimeError):
                    pass
                try:
                    await writer.wait_closed()
                except Exception:
                    pass
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_exception(ConnectionError("Bothy protocol connection closed"))
            self._pending.clear()

    async def request(self, method: str, params: dict[str, Any] | None = None, *, timeout: float = 30.0) -> Any:
        if self._reader_task is not None and self._reader_task.done() and not self._reader_task.cancelled():
            task_exc = self._reader_task.exception()
            if isinstance(task_exc, json.JSONDecodeError):
                raise json.JSONDecodeError(task_exc.msg, task_exc.doc, task_exc.pos)
        if self._writer is None or (self._reader_task is not None and self._reader_task.done()):
            raise ConnectionError("Bothy protocol connection closed")
        req_id = self._next_id
        self._next_id += 1
        fut: asyncio.Future[Any] = asyncio.get_running_loop().create_future()
        self._pending[req_id] = fut
        try:
            await self._send({"id": req_id, "method": method, "params": params or {}})
            return await asyncio.wait_for(fut, timeout=timeout)
        finally:
            self._pending.pop(req_id, None)

    async def notify(self, method: str, params: dict[str, Any] | None = None) -> None:
        await self._send({"method": method, "params": params or {}})

    async def next_notification(self, timeout: float) -> tuple[str, dict[str, Any]]:
        return await asyncio.wait_for(self._notifications.get(), timeout=timeout)

    async def _send(self, payload: dict[str, Any]) -> None:
        if self._writer is None:
            raise ConnectionError("Bothy protocol connection closed")
        self._writer.write((json.dumps(payload, ensure_ascii=False) + "\n").encode("utf-8"))
        await self._writer.drain()

    async def _read_loop(self) -> None:
        reader = self._reader
        assert reader is not None
        close_error_factory: Callable[[], Exception] | None = None
        try:
            while True:
                raw = await reader.readline()
                if not raw:
                    break
                if not raw.endswith(b"\n"):
                    close_error_factory = lambda: ConnectionError("Truncated JSON-RPC frame at EOF")
                    break
                text = raw.decode("utf-8", errors="replace").strip()
                if not text:
                    continue
                try:
                    msg = json.loads(text)
                except json.JSONDecodeError as exc:
                    err_msg, err_doc, err_pos = exc.msg, exc.doc, exc.pos
                    close_error_factory = lambda m=err_msg, d=err_doc, p=err_pos: json.JSONDecodeError(m, d, p)
                    raise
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
                            self.has_mcp_snapshot = True
                            self.mcp_providers = list(section.get("mcpProviders") or section.get("servers") or [])
                            self._mcp_generation += 1
                            self._mcp_changed.set()
                    elif msg["method"] == "bothy/domainChanged":
                        domain = params.get("domain")
                        if isinstance(domain, dict):
                            if isinstance(domain.get("configEditor"), dict):
                                self.model_editor = domain["configEditor"]
                            if isinstance(domain.get("mcpProviders"), list):
                                self.has_mcp_snapshot = True
                                self.mcp_providers = list(domain["mcpProviders"])
                                self._mcp_generation += 1
                                self._mcp_changed.set()
                    await self._notifications.put((str(msg["method"]), params))
                elif "id" in msg:
                    fut = self._pending.pop(msg["id"], None)
                    if fut is not None and not fut.done():
                        if "error" in msg and msg["error"]:
                            fut.set_exception(RuntimeError(str(msg["error"])))
                        else:
                            fut.set_result(msg.get("result"))
        except (OSError, EOFError, asyncio.IncompleteReadError) as exc:
            close_reason = str(exc) or type(exc).__name__
            close_error_factory = lambda r=close_reason: ConnectionError(f"Bothy protocol connection closed ({r})")
        finally:
            make_error = close_error_factory or (lambda: ConnectionError("Bothy protocol connection closed"))
            for fut in self._pending.values():
                if not fut.done():
                    fut.set_exception(make_error())
            self._pending.clear()


def _launch_bothy_activity(serial: str | None, package: str = BOTHY_PACKAGE) -> None:
    """Start Bothy's launcher activity so the process holds an active foreground task."""
    _adb(serial, "shell", "monkey", "-p", package, "-c", "android.intent.category.LAUNCHER", "1", check=False)


def _merge_bothy_domain_snapshot(init_res: dict[str, Any], domain: dict[str, Any]) -> dict[str, Any]:
    """Project Protocol v3 `bothy/state` domain snapshot into canonical sections expected by device helpers."""
    sections = [
        {
            "type": "model",
            "providerLabel": domain.get("providerLabel"),
            "configEditor": domain.get("configEditor") or {},
        },
        {
            "type": "mcp",
            "mcpProviders": list(domain.get("mcpProviders") or []),
        },
        {
            "type": "preferences",
            "preferences": {
                "androidUse": domain.get("androidUse") or {},
                "basicTools": list(domain.get("basicTools") or []),
            },
        },
        {
            "type": "memory",
            "memory": domain.get("memory") or {},
        },
    ]
    merged = dict(init_res)
    merged.setdefault("serverInfo", {"name": init_res.get("serverName"), "version": init_res.get("serverVersion")})
    merged["snapshot"] = {"sections": sections}
    merged["bothyDomain"] = domain
    return merged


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


async def _ensure_android_use_accessibility_connected(
    client: Any,
    serial: str | None,
    package: str,
    timeout_seconds: float = 6.0,
) -> None:
    """Ensure AndroidUseAccessibilityService is enabled and connected when want_on=True."""
    service = f"{package}/cc.noharry.agent.androiduse.AndroidUseAccessibilityService"
    try:
        domain = await client.request("bothy/state", {}, timeout=5.0)
        if str(((domain or {}).get("androidUse") or {}).get("state") or "").upper() == "CONNECTED":
            return
    except Exception:
        pass
    cur = _adb(serial, "shell", "settings", "get", "secure", "enabled_accessibility_services", check=False).strip()
    parts = [p for p in cur.split(":") if p and p != "null"]
    if service not in parts:
        parts.append(service)
        _adb(serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", ":".join(parts), check=False)
    _adb(serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1", check=False)
    deadline = time.monotonic() + timeout_seconds
    while time.monotonic() < deadline:
        try:
            domain = await client.request("bothy/state", {}, timeout=5.0)
            if str(((domain or {}).get("androidUse") or {}).get("state") or "").upper() == "CONNECTED":
                return
        except Exception:
            break
        await asyncio.sleep(0.3)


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
        if want_on and getattr(client, "uses_bothy_state", False):
            await _ensure_android_use_accessibility_connected(client, serial, package)
        return client, init_res
    except (ConnectionError, OSError):
        if want_on:
            raise
    # Disabling AndroidUse unbinds AndroidUseAccessibilityService; if Bothy had no foreground task
    # (e.g. right after android_world), ActivityManager may SIGKILL it mid-RPC after persisting the switch.
    try:
        await client.close()
    except (OSError, EOFError, asyncio.IncompleteReadError):
        pass
    _launch_bothy_activity(serial, package)
    await ensure_bothy_socket(serial, local_port=port, package=package)
    fresh = BothyProtocolClient(port=port)
    try:
        fresh_init = await fresh.connect(approvals=True, on_approval=on_approval)
        await fresh.request("tools/setAndroidUse", {"on": False})
    except BaseException:
        try:
            await fresh.close()
        except (OSError, EOFError, asyncio.IncompleteReadError):
            pass
        raise
    return fresh, fresh_init


def _collect_provider_ids(providers: Any) -> set[str]:
    if not isinstance(providers, list):
        return set()
    ids: set[str] = set()
    for provider in providers:
        if not isinstance(provider, dict):
            continue
        raw_id = provider.get("id")
        if isinstance(raw_id, str) and raw_id.strip():
            ids.add(raw_id.strip())
    return ids


@dataclass
class _TempMcpRegistration:
    preferred_id: str
    url: str
    before_ids: frozenset[str]
    resolved_id: str | None = None
    save_succeeded: bool = False
    observed_in_snapshot: bool = False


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


def _find_matching_new_mcp_ids(
    providers: Any,
    *,
    preexisting_ids: frozenset[str],
    before_ids: frozenset[str],
    url: str,
) -> list[str]:
    """Return newly observed provider IDs whose exact URL matches `url`, excluding preexisting and pre-save IDs."""
    target_url = url.strip()
    if not target_url or not isinstance(providers, list):
        return []
    excluded = preexisting_ids | before_ids
    matches: list[str] = []
    for provider in providers:
        if not isinstance(provider, dict):
            continue
        raw_id = provider.get("id")
        if not isinstance(raw_id, str) or not raw_id.strip():
            continue
        pid = raw_id.strip()
        if pid in excluded:
            continue
        if _mcp_provider_url(provider) == target_url and pid not in matches:
            matches.append(pid)
    return matches


def _match_saved_mcp_id_from_providers(
    providers: Any,
    *,
    preexisting_ids: frozenset[str],
    before_ids: frozenset[str],
    url: str,
) -> str | None:
    """Resolve an unambiguous newly created MCP id matching `url` from live mcpProviders state."""
    matches = _find_matching_new_mcp_ids(
        providers,
        preexisting_ids=preexisting_ids,
        before_ids=before_ids,
        url=url,
    )
    return matches[0] if len(matches) == 1 else None


async def _save_temp_mcp_server(
    client: Any,
    *,
    preferred_id: str,
    label: str,
    url: str,
    preexisting_ids: frozenset[str],
    claimed_ids: set[str],
    registrations: list[_TempMcpRegistration],
    state_wait_seconds: float | None = None,
) -> str | None:
    """Register a temporary HTTP MCP server, recording it before mcp/save so cleanup can reconcile lost responses."""
    wait_seconds = _MCP_STATE_WAIT_SECONDS if state_wait_seconds is None else state_wait_seconds
    before_ids = frozenset(
        preexisting_ids
        | claimed_ids
        | _collect_provider_ids(getattr(client, "mcp_providers", None))
    )
    registration = _TempMcpRegistration(
        preferred_id=preferred_id,
        url=url.strip(),
        before_ids=before_ids,
    )
    registrations.append(registration)
    mcp_changed = getattr(client, "_mcp_changed", None)
    if isinstance(mcp_changed, asyncio.Event):
        mcp_changed.clear()

    res = await client.request(
        "mcp/save",
        {
            "preferredId": preferred_id,
            "label": label,
            "kind": "HTTP",
            "url": url,
        },
        timeout=_MCP_SAVE_TIMEOUT_SECONDS,
    )
    if isinstance(res, dict) and res.get("error"):
        registrations.remove(registration)
        raise RuntimeError(f"mcp/save rejected {preferred_id!r}: {res['error']}")
    registration.save_succeeded = True

    assigned_id = _extract_saved_mcp_id(res)
    if assigned_id is not None and assigned_id in (preexisting_ids | before_ids):
        assigned_id = None

    if assigned_id is None and isinstance(getattr(client, "mcp_providers", None), list):
        assigned_id = _match_saved_mcp_id_from_providers(
            client.mcp_providers,
            preexisting_ids=preexisting_ids,
            before_ids=before_ids,
            url=url,
        )
        if assigned_id is None and getattr(client, "uses_bothy_state", False):
            try:
                domain = await client.request("bothy/state", {}, timeout=5.0)
                if isinstance(domain, dict) and isinstance(domain.get("mcpProviders"), list):
                    client.has_mcp_snapshot = True
                    client.mcp_providers = list(domain["mcpProviders"])
                    assigned_id = _match_saved_mcp_id_from_providers(
                        client.mcp_providers,
                        preexisting_ids=preexisting_ids,
                        before_ids=before_ids,
                        url=url,
                    )
            except Exception:
                pass
        if assigned_id is None and isinstance(mcp_changed, asyncio.Event) and wait_seconds > 0:
            deadline = time.monotonic() + wait_seconds
            while assigned_id is None:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                try:
                    await asyncio.wait_for(mcp_changed.wait(), timeout=remaining)
                except TimeoutError:
                    break
                mcp_changed.clear()
                assigned_id = _match_saved_mcp_id_from_providers(
                    client.mcp_providers,
                    preexisting_ids=preexisting_ids,
                    before_ids=before_ids,
                    url=url,
                )

    if assigned_id is not None:
        registration.resolved_id = assigned_id
        live_now = getattr(client, "mcp_providers", None)
        if isinstance(live_now, list) and _matching_providers_by_id(live_now, assigned_id):
            registration.observed_in_snapshot = True
        claimed_ids.add(assigned_id)
    return assigned_id


def _is_client_disconnected(client: Any) -> bool:
    """Return True if a protocol client is already known to be disconnected."""
    return bool(getattr(client, "is_disconnected", False))


def _matching_providers_by_id(providers: list[dict[str, Any]], provider_id: str) -> list[dict[str, Any]]:
    matched: list[dict[str, Any]] = []
    for provider in providers:
        if not isinstance(provider, dict):
            continue
        raw_id = provider.get("id")
        if isinstance(raw_id, str) and raw_id.strip() == provider_id:
            matched.append(provider)
    return matched


def _check_mcp_ownership(
    providers: list[dict[str, Any]],
    *,
    mcp_id: str,
    reg: _TempMcpRegistration,
    preexisting_ids: frozenset[str],
) -> tuple[str, str | None]:
    """Validate whether `mcp_id` in `providers` is absent, still owned by `reg`, or changed ownership."""
    if mcp_id in preexisting_ids or mcp_id in reg.before_ids:
        return "forbidden", None
    entries = _matching_providers_by_id(providers, mcp_id)
    if not entries:
        return "absent", None
    urls = [_mcp_provider_url(provider) for provider in entries]
    if all(url == reg.url for url in urls):
        return "owned", reg.url
    observed_url = next((url for url in urls if url != reg.url), urls[0])
    return "ownership_changed", observed_url


class _CleanupSession:
    """Shared lazy reconnect manager for post-sample user-memory restoration and temporary MCP cleanup."""

    def __init__(
        self,
        primary_client: Any,
        *,
        port: int,
        reconnect_socket: Callable[[], Awaitable[None]] | None = None,
    ) -> None:
        self.primary_client = primary_client
        self.port = port
        self.reconnect_socket = reconnect_socket
        self.refresh_client: Any = None
        self.refreshed_providers: list[dict[str, Any]] | None = None
        self.refresh_has_mcp_section = False
        self.refresh_error: Exception | None = None

    def current_refreshed_providers(self) -> list[dict[str, Any]] | None:
        if self.refresh_client is not None:
            if _is_client_disconnected(self.refresh_client):
                return None
            if getattr(self.refresh_client, "has_mcp_snapshot", False):
                providers = getattr(self.refresh_client, "mcp_providers", None)
                if isinstance(providers, list):
                    self.refresh_has_mcp_section = True
                    self.refreshed_providers = list(providers)
                    return list(providers)
        return list(self.refreshed_providers) if self.refreshed_providers is not None else None

    async def ensure_refresh_client(self, *, force_reconnect: bool = False) -> Any:
        if force_reconnect:
            await self.close_refresh_client()
            self.refresh_error = None
        if self.refresh_client is not None and not _is_client_disconnected(self.refresh_client):
            return self.refresh_client
        if self.refresh_client is not None:
            await self.close_refresh_client()
        if self.refresh_error is not None:
            return None
        for attempt in range(2):
            candidate: Any = None
            try:
                candidate = BothyProtocolClient(port=self.port)
                if candidate is self.primary_client:
                    return None
                refresh_init = await asyncio.wait_for(candidate.connect(approvals=False), timeout=5.0)
                self.refresh_client = candidate
                if getattr(candidate, "has_mcp_snapshot", False) and isinstance(
                    getattr(candidate, "mcp_providers", None), list
                ):
                    self.refresh_has_mcp_section = True
                    self.refreshed_providers = list(candidate.mcp_providers)
                else:
                    self.refresh_has_mcp_section = "mcp" in _index_sections(refresh_init)
                    self.refreshed_providers = (
                        _extract_mcp_providers(refresh_init) if self.refresh_has_mcp_section else None
                    )
                return self.refresh_client
            except Exception as exc:
                if candidate is not None and candidate is not self.primary_client:
                    try:
                        await candidate.close()
                    except Exception:
                        pass
                if (
                    attempt == 0
                    and self.reconnect_socket is not None
                    and isinstance(exc, (OSError, ConnectionError, TimeoutError))
                ):
                    try:
                        await self.reconnect_socket()
                        continue
                    except Exception as reconnect_exc:
                        self.refresh_error = reconnect_exc
                        return None
                self.refresh_error = exc
                return None
        return None

    async def close_refresh_client(self) -> None:
        client = self.refresh_client
        self.refresh_client = None
        self.refreshed_providers = None
        self.refresh_has_mcp_section = False
        if client is not None and client is not self.primary_client:
            try:
                await client.close()
            except Exception:
                pass


async def _restore_user_memory(
    cleanup_session: _CleanupSession,
    *,
    metadata: dict[str, Any],
) -> None:
    """Restore user memory on the current client or via a shared cleanup reconnect."""
    primary = cleanup_session.primary_client
    last_error: Exception | None = None
    if primary is not None and not _is_client_disconnected(primary):
        try:
            await primary.request("memory/setEnabled", {"on": True}, timeout=5.0)
            metadata.pop("user_memory_restore_error", None)
            return
        except (TimeoutError, ConnectionError, OSError, RuntimeError, json.JSONDecodeError) as exc:
            last_error = exc
    refreshed = await cleanup_session.ensure_refresh_client()
    if refreshed is not None and refreshed is not primary:
        try:
            await refreshed.request("memory/setEnabled", {"on": True}, timeout=5.0)
            metadata.pop("user_memory_restore_error", None)
            return
        except (TimeoutError, ConnectionError, OSError, RuntimeError, json.JSONDecodeError) as exc:
            last_error = exc
    elif cleanup_session.refresh_error is not None:
        last_error = cleanup_session.refresh_error
    metadata["user_memory_restore_error"] = (
        str(last_error) if last_error is not None else "Bothy protocol connection closed"
    )


async def _cleanup_temp_mcp_servers(
    client: Any,
    *,
    port: int,
    preexisting_ids: frozenset[str],
    registrations: list[_TempMcpRegistration],
    metadata: dict[str, Any],
    reconnect_socket: Callable[[], Awaitable[None]] | None = None,
    cleanup_session: _CleanupSession | None = None,
) -> None:
    """Reconcile and delete ONLY temporary MCP servers created by this sample; never touch preexisting/unrelated ones."""
    if not registrations:
        return

    owns_session = cleanup_session is None
    session = cleanup_session or _CleanupSession(client, port=port, reconnect_socket=reconnect_socket)

    def get_live_snapshot() -> list[dict[str, Any]] | None:
        if _is_client_disconnected(client):
            return None
        providers = getattr(client, "mcp_providers", None)
        if not isinstance(providers, list):
            return None
        if not getattr(client, "has_mcp_snapshot", False):
            return None
        return list(providers)

    def resolve_from_snapshot(snapshot: list[dict[str, Any]], targets: list[_TempMcpRegistration]) -> None:
        for reg in targets:
            if reg.resolved_id is not None:
                continue
            matched = _match_saved_mcp_id_from_providers(
                snapshot,
                preexisting_ids=preexisting_ids,
                before_ids=reg.before_ids | claimed_ids,
                url=reg.url,
            )
            if matched is not None:
                reg.resolved_id = matched
                reg.observed_in_snapshot = True
                claimed_ids.add(matched)

    claimed_ids: set[str] = set()
    for reg in registrations:
        if reg.resolved_id is not None:
            if reg.resolved_id in preexisting_ids or reg.resolved_id in reg.before_ids:
                reg.resolved_id = None
            else:
                claimed_ids.add(reg.resolved_id)

    try:
        initial_refreshed = session.current_refreshed_providers()
        if initial_refreshed is not None:
            resolve_from_snapshot(initial_refreshed, registrations)
        else:
            live_snapshot = get_live_snapshot()
            if live_snapshot is not None:
                resolve_from_snapshot(live_snapshot, registrations)

        unresolved = [reg for reg in registrations if reg.resolved_id is None]
        if unresolved:
            await session.ensure_refresh_client()
            refreshed_providers = session.current_refreshed_providers()
            if refreshed_providers is not None:
                resolve_from_snapshot(refreshed_providers, unresolved)

        cleanup_errors: list[dict[str, Any]] = []
        deleted_ids: set[str] = set()
        for reg in registrations:
            if reg.resolved_id is None:
                refreshed_now = session.current_refreshed_providers()
                latest_providers = refreshed_now if refreshed_now is not None else get_live_snapshot()
                matches = (
                    _find_matching_new_mcp_ids(
                        latest_providers,
                        preexisting_ids=preexisting_ids,
                        before_ids=reg.before_ids | claimed_ids,
                        url=reg.url,
                    )
                    if latest_providers is not None
                    else []
                )
                if len(matches) > 1:
                    cleanup_errors.append(
                        {
                            "preferred_id": reg.preferred_id,
                            "url": reg.url,
                            "reason": "ambiguous",
                            "candidate_ids": matches,
                        }
                    )
                elif (
                    not reg.save_succeeded
                    and refreshed_now is not None
                    and session.refresh_has_mcp_section
                    and len(matches) == 0
                ):
                    continue
                else:
                    entry: dict[str, Any] = {
                        "preferred_id": reg.preferred_id,
                        "url": reg.url,
                        "reason": "refresh_failed" if session.refresh_error is not None else "unresolved",
                    }
                    if session.refresh_error is not None:
                        entry["error"] = str(session.refresh_error)
                    cleanup_errors.append(entry)
                continue

            mcp_id = reg.resolved_id
            if mcp_id in preexisting_ids or mcp_id in reg.before_ids or mcp_id in deleted_ids:
                continue

            target_client: Any
            target_snapshot: list[dict[str, Any]] | None
            if session.refresh_client is not None and not _is_client_disconnected(session.refresh_client):
                target_client = session.refresh_client
                target_snapshot = session.current_refreshed_providers()
            else:
                live_snapshot = get_live_snapshot()
                if live_snapshot is not None and _matching_providers_by_id(live_snapshot, mcp_id):
                    target_client = client
                    target_snapshot = live_snapshot
                else:
                    refreshed_client = await session.ensure_refresh_client()
                    if refreshed_client is not None:
                        target_client = refreshed_client
                        target_snapshot = session.current_refreshed_providers()
                    else:
                        if live_snapshot is not None and reg.observed_in_snapshot:
                            deleted_ids.add(mcp_id)
                            continue
                        cleanup_errors.append(
                            {
                                "id": mcp_id,
                                "preferred_id": reg.preferred_id,
                                "url": reg.url,
                                "reason": "refresh_failed",
                                "error": str(session.refresh_error) if session.refresh_error is not None else "unknown",
                            }
                        )
                        continue

            if target_snapshot is None:
                cleanup_errors.append(
                    {
                        "id": mcp_id,
                        "preferred_id": reg.preferred_id,
                        "url": reg.url,
                        "reason": "unverified_snapshot",
                    }
                )
                continue
            ownership, observed_url = _check_mcp_ownership(
                target_snapshot,
                mcp_id=mcp_id,
                reg=reg,
                preexisting_ids=preexisting_ids,
            )
            if ownership == "absent":
                deleted_ids.add(mcp_id)
                continue
            if ownership == "forbidden":
                continue
            if ownership == "ownership_changed":
                cleanup_errors.append(
                    {
                        "id": mcp_id,
                        "preferred_id": reg.preferred_id,
                        "url": reg.url,
                        "observed_url": observed_url,
                        "reason": "ownership_changed",
                    }
                )
                continue

            deleted = False
            delete_error: Exception | None = None
            try:
                await target_client.request("mcp/delete", {"id": mcp_id}, timeout=5.0)
                deleted = True
            except Exception as exc:
                delete_error = exc

            if not deleted:
                retry_client: Any = None
                if target_client is client:
                    retry_client = await session.ensure_refresh_client(force_reconnect=False)
                elif isinstance(delete_error, (ConnectionError, OSError, TimeoutError, json.JSONDecodeError)):
                    retry_client = await session.ensure_refresh_client(force_reconnect=True)

                if retry_client is not None:
                    retry_snapshot = session.current_refreshed_providers()
                    if retry_snapshot is None:
                        cleanup_errors.append(
                            {
                                "id": mcp_id,
                                "preferred_id": reg.preferred_id,
                                "url": reg.url,
                                "reason": "unverified_snapshot",
                                "error": str(delete_error) if delete_error is not None else "missing mcp snapshot",
                            }
                        )
                        continue
                    retry_ownership, retry_observed_url = _check_mcp_ownership(
                        retry_snapshot,
                        mcp_id=mcp_id,
                        reg=reg,
                        preexisting_ids=preexisting_ids,
                    )
                    if retry_ownership == "absent":
                        deleted_ids.add(mcp_id)
                        continue
                    if retry_ownership == "forbidden":
                        continue
                    if retry_ownership == "ownership_changed":
                        cleanup_errors.append(
                            {
                                "id": mcp_id,
                                "preferred_id": reg.preferred_id,
                                "url": reg.url,
                                "observed_url": retry_observed_url,
                                "reason": "ownership_changed",
                            }
                        )
                        continue
                    try:
                        await retry_client.request("mcp/delete", {"id": mcp_id}, timeout=5.0)
                        deleted = True
                        delete_error = None
                    except Exception as exc:
                        delete_error = exc

            if deleted:
                deleted_ids.add(mcp_id)
            else:
                cleanup_errors.append(
                    {
                        "id": mcp_id,
                        "preferred_id": reg.preferred_id,
                        "url": reg.url,
                        "reason": "delete_failed",
                        "error": str(delete_error) if delete_error is not None else "unknown",
                    }
                )

        if cleanup_errors:
            metadata["mcp_cleanup_errors"] = cleanup_errors
            logger.warning("Temporary MCP cleanup incomplete: %s", cleanup_errors)
    finally:
        if owns_session:
            await session.close_refresh_client()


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
    """Drive a live Bothy debug APK over canonical JSON-RPC with strict device serialization, budget guard, and session/exportMetrics."""

    if max_user_replies < 0:
        raise ValueError("max_user_replies must be nonnegative")
    base_out = Path(artifacts_dir) if artifacts_dir else Path(tempfile.mkdtemp(prefix="bothy-bench-device-"))
    budget = RunBudgetGuard(max_cost_cny, base_out / "budget_ledger.json", price_profile=price_profile)

    async def solve(state: TaskState, _generate: Generate) -> TaskState:
        async with _device_lock(serial):
            return await _solve_serialized(state)

    async def _solve_serialized(state: TaskState) -> TaskState:
        meta = dict(state.metadata or {})
        sample_dir = build_safe_sample_dir(base_out, state.sample_id, getattr(state, "epoch", 1))
        budget.check_before_sample(str(state.sample_id))
        sample_dir.mkdir(mode=0o700, parents=True)
        state.metadata["scorer_status"] = "NOT_SCORED"

        playground: PlaygroundClient | None = None
        if use_playground and meta.get("use_playground", True):
            playground = PlaygroundClient(serial, local_port=playground_port)
            playground.reset(meta.get("playground_initial_patch"))

        local_servers: list[LocalMcpServer] = []
        reversed_ports: list[int] = []
        preexisting_mcp_ids: frozenset[str] = frozenset()
        claimed_temp_mcp_ids: set[str] = set()
        temp_mcp_registrations: list[_TempMcpRegistration] = []
        deny_tools = set(meta.get("deny_tools") or [])
        approval_events: list[dict[str, Any]] = []

        def handle_server_request(method: str, params: dict[str, Any]) -> dict[str, Any] | None:
            if method != "approval/request":
                return None
            tool = str(params.get("tool") or params.get("toolName") or params.get("domain") or "")
            decision = "DENY" if any(d in tool for d in deny_tools) else "APPROVE_ONCE"
            approval_events.append({"tool": tool, "decision": decision, "params": params})
            return {
                "sessionId": params.get("sessionId"),
                "approvalId": params.get("approvalId"),
                "decision": decision,
            }

        client: Any = None
        turns = meta.get("turns") if isinstance(meta.get("turns"), list) and meta.get("turns") else [state.input_text]
        restore_memory = False
        execution_error: Exception | None = None
        session_id: str | None = None
        metrics: dict[str, Any] = {}
        metrics_export_path: Path | None = None

        try:
            if ollama_port:
                _adb(serial, "reverse", f"tcp:{ollama_port}", f"tcp:{ollama_port}")
                reversed_ports.append(int(ollama_port))

            if meta.get("wake_screen") or meta.get("android_use", android_use):
                _adb(serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP", check=False)

            await ensure_bothy_socket(serial, local_port=port, package=package)
            client = BothyProtocolClient(port=port)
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
            initial_mcp_providers = (
                list(client.mcp_providers)
                if getattr(client, "has_mcp_snapshot", False)
                and isinstance(getattr(client, "mcp_providers", None), list)
                else _extract_mcp_providers(init_res)
            )
            existing_mcps = {
                str(s.get("id")): bool(s.get("enabled", True))
                for s in initial_mcp_providers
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

            preexisting_mcp_ids = frozenset(
                known_mcp_ids
                | _collect_provider_ids(_extract_mcp_providers(init_res))
                | _collect_provider_ids(getattr(client, "mcp_providers", None))
            )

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
                await _save_temp_mcp_server(
                    client,
                    preferred_id=mcp_id,
                    label="Bench MCP",
                    url=mcp_url,
                    preexisting_ids=preexisting_mcp_ids,
                    claimed_ids=claimed_temp_mcp_ids,
                    registrations=temp_mcp_registrations,
                )

            if meta.get("filesystem_root"):
                fs_srv = make_filesystem_mcp_server(meta["filesystem_root"], server_name="filesystem").start()
                local_servers.append(fs_srv)
                assert fs_srv._httpd is not None
                fs_port = fs_srv._httpd.server_port
                _adb(serial, "reverse", f"tcp:{fs_port}", f"tcp:{fs_port}")
                reversed_ports.append(fs_port)
                fs_id = str(meta.get("filesystem_server_id") or "filesystem")
                fs_url = f"http://127.0.0.1:{fs_port}/mcp"
                await _save_temp_mcp_server(
                    client,
                    preferred_id=fs_id,
                    label="Filesystem",
                    url=fs_url,
                    preexisting_ids=preexisting_mcp_ids,
                    claimed_ids=claimed_temp_mcp_ids,
                    registrations=temp_mcp_registrations,
                )

            for extra_srv in meta.get("extra_mcp_servers") or []:
                ext_port = int(extra_srv["port"])
                ext_path = str(extra_srv.get("path") or "/mcp")
                ext_id = str(extra_srv["id"])
                ext_label = str(extra_srv.get("label") or ext_id)
                _adb(serial, "reverse", f"tcp:{ext_port}", f"tcp:{ext_port}")
                reversed_ports.append(ext_port)
                ext_url = f"http://127.0.0.1:{ext_port}{ext_path}"
                await _save_temp_mcp_server(
                    client,
                    preferred_id=ext_id,
                    label=ext_label,
                    url=ext_url,
                    preexisting_ids=preexisting_mcp_ids,
                    claimed_ids=claimed_temp_mcp_ids,
                    registrations=temp_mcp_registrations,
                )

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
                if getattr(client, "uses_bothy_state", False):
                    pinned = str(init_res.get("canonicalEndpoint") or "").rstrip("/")
                    refreshed_domain = await client.request("bothy/state", {}, timeout=10.0)
                    new_base = str(((refreshed_domain or {}).get("configEditor") or {}).get("baseUrl") or "").rstrip("/")
                    if pinned and new_base and pinned != new_base:
                        await client.close()
                        client = BothyProtocolClient(port=port)
                        init_res = await client.connect(approvals=True, on_approval=handle_server_request)
                        editor = {**((_index_sections(init_res).get("model") or {}).get("configEditor") or {}), **select_params}

            started = await client.request("session/create", {})
            session_id = str(started.get("sessionId") or (started.get("session") or {}).get("sessionId") or "")
            if not session_id:
                raise RuntimeError(f"session/create returned no sessionId: {started!r}")
            await client.request("session/subscribe", {"sessionId": session_id, "focus": True})

            started_at = time.monotonic()
            try:
                await run_turns(client, session_id, turns, state, turn_timeout_seconds, user_responder,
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
            if pull_log and session_id:
                metrics_export_path, metrics = await export_device_metrics(client, session_id, sample_dir)
        finally:
            try:
                if client is not None and (restore_memory or temp_mcp_registrations):
                    cleanup_session = _CleanupSession(
                        client,
                        port=port,
                        reconnect_socket=lambda: ensure_bothy_socket(
                            serial,
                            local_port=port,
                            package=package,
                            wait_seconds=5.0,
                        ),
                    )
                    try:
                        try:
                            if restore_memory:
                                await _restore_user_memory(cleanup_session, metadata=state.metadata)
                        finally:
                            if temp_mcp_registrations:
                                await _cleanup_temp_mcp_servers(
                                    client,
                                    port=port,
                                    preexisting_ids=preexisting_mcp_ids,
                                    registrations=temp_mcp_registrations,
                                    metadata=state.metadata,
                                    cleanup_session=cleanup_session,
                                )
                    finally:
                        await cleanup_session.close_refresh_client()
            finally:
                try:
                    if client is not None:
                        try:
                            await client.close()
                        except (OSError, EOFError, asyncio.IncompleteReadError, json.JSONDecodeError) as error:
                            logger.warning("BothyProtocolClient.close() error during cleanup: %s", error)
                finally:
                    for srv_port in reversed_ports:
                        try:
                            _adb(serial, "reverse", "--remove", f"tcp:{srv_port}", check=False)
                        except Exception as error:
                            logger.warning("Failed to remove adb reverse tcp:%s: %s", srv_port, error)
                    for srv in local_servers:
                        try:
                            srv.stop()
                        except Exception as error:
                            logger.warning("Failed to stop local MCP server: %s", error)

        if local_servers:
            state.metadata["local_mcp_state"] = local_servers[0].state
            state.metadata["local_mcp_calls"] = local_servers[0].call_log

        state.messages.append(ChatMessageAssistant(content=final_text))
        state.output = ModelOutput.from_content(model=model_name or profile_id or "bothy-device", content=final_text)
        state.metadata["session_id"] = session_id
        state.metadata["turn_outcomes"] = turn_outcomes
        state.metadata["approval_events"] = approval_events
        pss_kb, java_heap_kb = sample_device_mem_kb(serial, package)
        state.metadata["device_pss_kb"] = pss_kb
        state.metadata["max_sampled_post_turn_pss_mb"] = round(pss_kb / 1024, 3) if pss_kb is not None else None
        state.metadata["device_java_heap_kb"] = java_heap_kb

        if playground is not None:
            state.metadata["playground_state"] = playground.read_state()

        if pull_log and session_id and metrics:
            if metrics_export_path is not None:
                state.metadata["metrics_export_path"] = str(metrics_export_path)
            reconcile_status(state.metadata, metrics)
            metrics.setdefault("latency", {})["task_wall_seconds"] = state.metadata["task_wall_seconds"]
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
