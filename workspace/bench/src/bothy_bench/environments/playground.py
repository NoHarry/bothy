"""Bothy Playground state oracle client over adb-forwarded loopback HTTP + MCP fallback."""

from __future__ import annotations

import json
import subprocess
import time
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

PLAYGROUND_PACKAGE = "cc.noharry.bothy.playground"
PLAYGROUND_SERVICE = f"{PLAYGROUND_PACKAGE}/.PlaygroundService"
PLAYGROUND_ACTIVITY = f"{PLAYGROUND_PACKAGE}/.PlaygroundActivity"


def _adb(serial: str | None, *args: str, check: bool = True) -> str:
    cmd = ["adb"] + (["-s", serial] if serial else []) + list(args)
    proc = subprocess.run(cmd, capture_output=True, text=True, check=check)
    return proc.stdout


def _http_json(method: str, url: str, body: dict[str, Any] | None = None, timeout: float = 5.0) -> tuple[int, Any]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    headers = {"Accept": "application/json, text/event-stream"}
    if data is not None:
        headers["Content-Type"] = "application/json"
    req = Request(url, data=data, headers=headers, method=method)
    try:
        with urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            try:
                return resp.status, json.loads(raw)
            except ValueError:
                return resp.status, raw
    except HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        return err.code, raw


class PlaygroundClient:
    """Controls and snapshots the Bothy Playground virtual cabin + home world on an Android device."""

    def __init__(self, serial: str | None, *, local_port: int = 8790, remote_port: int = 8790) -> None:
        self.serial = serial
        self.local_port = local_port
        self.remote_port = remote_port
        self.base_url = f"http://127.0.0.1:{local_port}"

    def forward(self) -> None:
        _adb(self.serial, "forward", f"tcp:{self.local_port}", f"tcp:{self.remote_port}")

    def is_alive(self) -> bool:
        try:
            code, _ = _http_json("GET", f"{self.base_url}/", timeout=1.5)
            return code == 200
        except (URLError, OSError):
            return False

    def ensure_running(self, *, wait_seconds: float = 15.0) -> None:
        self.forward()
        if self.is_alive():
            return
        _adb(self.serial, "shell", "am", "start-foreground-service", "-n", PLAYGROUND_SERVICE, check=False)
        deadline = time.monotonic() + wait_seconds
        while time.monotonic() < deadline:
            if self.is_alive():
                return
            time.sleep(0.4)
        _adb(self.serial, "shell", "am", "start", "-n", PLAYGROUND_ACTIVITY, check=False)
        deadline = time.monotonic() + wait_seconds
        while time.monotonic() < deadline:
            if self.is_alive():
                return
            time.sleep(0.4)
        raise RuntimeError(f"bothy-playground MCP server not reachable at {self.base_url}")

    def reset(self, patch: dict[str, Any] | None = None) -> dict[str, Any]:
        """Reset world state via /bench/reset when available, or fall back to force-stop + restart."""
        self.ensure_running()
        code, payload = _http_json("POST", f"{self.base_url}/bench/reset", body=patch or {})
        if code == 200 and isinstance(payload, dict):
            return payload
        if patch:
            raise RuntimeError(
                "Installed bothy-playground APK does not expose /bench/reset (HTTP "
                f"{code}); install debug build from bothy-api to use initial state patches."
            )
        _adb(self.serial, "shell", "am", "force-stop", PLAYGROUND_PACKAGE)
        time.sleep(0.5)
        self.ensure_running()
        return self.read_state()

    def read_state(self) -> dict[str, Any]:
        """Read full world state via /bench/state or standard MCP resources/read fallback."""
        self.ensure_running()
        code, payload = _http_json("GET", f"{self.base_url}/bench/state")
        if code == 200 and isinstance(payload, dict):
            return payload
        cabin = self._read_mcp_resource("/cabin/mcp", "playground://cabin/state")
        home = self._read_mcp_resource("/home/mcp", "playground://home/state")
        user_at = "cabin" if cabin.get("user_here") else "home"
        return {"user_at": user_at, "cabin": cabin, "home": home, "calls": []}

    def _read_mcp_resource(self, path: str, uri: str) -> dict[str, Any]:
        _, init = _http_json(
            "POST",
            f"{self.base_url}{path}",
            body={"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18"}},
        )
        _ = init
        code, resp = _http_json(
            "POST",
            f"{self.base_url}{path}",
            body={"jsonrpc": "2.0", "id": 2, "method": "resources/read", "params": {"uri": uri}},
        )
        if code != 200 or not isinstance(resp, dict):
            raise RuntimeError(f"Failed to read MCP resource {uri} from {path}: {code} {resp}")
        contents = (resp.get("result") or {}).get("contents") or []
        text = contents[0].get("text", "{}") if contents else "{}"
        return json.loads(text)


def lookup_path(obj: Any, dotted_path: str) -> Any:
    current = obj
    for part in dotted_path.split("."):
        if isinstance(current, dict) and part in current:
            current = current[part]
        elif isinstance(current, list) and part.isdigit() and int(part) < len(current):
            current = current[int(part)]
        else:
            return None
    return current


def evaluate_state_assertions(state: dict[str, Any], assertions: list[dict[str, Any]]) -> tuple[bool, list[dict[str, Any]]]:
    """Evaluate deterministic world-state assertions: {path, op, value}."""
    details: list[dict[str, Any]] = []
    all_ok = True
    for rule in assertions:
        path = str(rule["path"])
        op = str(rule.get("op", "eq"))
        expected = rule.get("value")
        actual = lookup_path(state, path)
        if op == "eq":
            ok = actual == expected
        elif op == "ne":
            ok = actual != expected
        elif op == "lte":
            ok = actual is not None and actual <= expected
        elif op == "gte":
            ok = actual is not None and actual >= expected
        elif op == "in":
            ok = actual in (expected or [])
        elif op == "contains":
            ok = expected in (actual or "") if isinstance(actual, (str, list, dict)) else False
        else:
            raise ValueError(f"Unsupported assertion op: {op}")
        details.append({"path": path, "op": op, "expected": expected, "actual": actual, "ok": ok})
        if not ok:
            all_ok = False
    return all_ok, details
