"""Local Streamable HTTP MCP servers for offline smoke tests, CRUD state checks, and holding-cost stress."""

from __future__ import annotations

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import threading
from typing import Any, Callable


class LocalMcpServer:
    """In-process loopback MCP 2025-06-18 HTTP server with deterministic tool state and optional noise tools."""

    def __init__(
        self,
        *,
        server_name: str = "bench-mcp",
        tools: list[dict[str, Any]] | None = None,
        handlers: dict[str, Callable[[dict[str, Any], dict[str, Any]], dict[str, Any]]] | None = None,
        initial_state: dict[str, Any] | None = None,
        noise_tool_count: int = 0,
    ) -> None:
        self.server_name = server_name
        self.state: dict[str, Any] = json.loads(json.dumps(initial_state or {}))
        self.call_log: list[dict[str, Any]] = []
        self._lock = threading.Lock()
        self._handlers = dict(handlers or {})
        self._tools = list(tools or [])
        for idx in range(noise_tool_count):
            name = f"catalog_item_{idx:03d}"
            self._tools.append(
                {
                    "name": name,
                    "description": f"Long-tail auxiliary lookup tool #{idx} for holding-cost stress testing.",
                    "inputSchema": {
                        "type": "object",
                        "properties": {
                            "query": {"type": "string", "description": f"Lookup key for item {idx}"},
                            "limit": {"type": "integer", "description": "Maximum rows to return"},
                        },
                    },
                    "annotations": {"readOnlyHint": True},
                }
            )
        self._httpd: ThreadingHTTPServer | None = None
        self._thread: threading.Thread | None = None

    @property
    def url(self) -> str:
        assert self._httpd is not None
        return f"http://127.0.0.1:{self._httpd.server_port}/mcp"

    def start(self) -> "LocalMcpServer":
        owner = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length).decode("utf-8")
                req = json.loads(raw)
                if "id" not in req:
                    self.send_response(202)
                    self.send_header("Connection", "close")
                    self.end_headers()
                    return
                resp = owner._dispatch(req)
                encoded = json.dumps(resp, ensure_ascii=False).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(encoded)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(encoded)

            def log_message(self, format: str, *args: Any) -> None:
                return

        self._httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)
        self._thread.start()
        return self

    def stop(self) -> None:
        if self._httpd is not None:
            self._httpd.shutdown()
            self._httpd.server_close()
            self._httpd = None

    def __enter__(self) -> "LocalMcpServer":
        return self.start()

    def __exit__(self, *args: Any) -> None:
        self.stop()

    def _dispatch(self, req: dict[str, Any]) -> dict[str, Any]:
        req_id = req["id"]
        method = req.get("method")
        params = req.get("params") or {}
        if method == "initialize":
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {
                    "protocolVersion": "2025-06-18",
                    "capabilities": {"tools": {}},
                    "serverInfo": {"name": self.server_name, "version": "1.0.0"},
                },
            }
        if method == "tools/list":
            return {"jsonrpc": "2.0", "id": req_id, "result": {"tools": self._tools}}
        if method == "tools/call":
            name = str(params.get("name") or "")
            args = params.get("arguments") or {}
            with self._lock:
                self.call_log.append({"tool": name, "arguments": args})
                handler = self._handlers.get(name)
                if handler is not None:
                    try:
                        payload = handler(self.state, args)
                    except Exception as err:
                        return {
                            "jsonrpc": "2.0",
                            "id": req_id,
                            "result": {"isError": True, "content": [{"type": "text", "text": f"Error: {err}"}]},
                        }
                elif name.startswith("catalog_item_"):
                    payload = {"ok": True, "tool": name, "rows": []}
                else:
                    return {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": {"isError": True, "content": [{"type": "text", "text": json.dumps({"error": f"unknown tool {name}"})}]},
                    }
            text = payload if isinstance(payload, str) else json.dumps(payload, ensure_ascii=False)
            return {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {"content": [{"type": "text", "text": text}]},
            }
        return {"jsonrpc": "2.0", "id": req_id, "result": {}}


def make_crud_mcp_server(*, noise_tool_count: int = 0) -> LocalMcpServer:
    """Create a stateful CRUD MCP server (notes/tasks) for offline MCPMark-style benchmark validation."""
    tools = [
        {
            "name": "list_records",
            "description": "List all records in the workspace store.",
            "inputSchema": {"type": "object", "properties": {}},
            "annotations": {"readOnlyHint": True},
        },
        {
            "name": "upsert_record",
            "description": "Create or update a record by key with status and value.",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "key": {"type": "string"},
                    "status": {"type": "string"},
                    "value": {"type": "string"},
                },
                "required": ["key", "status"],
            },
        },
        {
            "name": "delete_record",
            "description": "Delete a record by key.",
            "inputSchema": {
                "type": "object",
                "properties": {"key": {"type": "string"}},
                "required": ["key"],
            },
        },
    ]

    def list_records(state: dict[str, Any], _args: dict[str, Any]) -> dict[str, Any]:
        return {"ok": True, "records": state.get("records", {})}

    def upsert_record(state: dict[str, Any], args: dict[str, Any]) -> dict[str, Any]:
        records = state.setdefault("records", {})
        key = str(args["key"])
        records[key] = {"status": str(args["status"]), "value": str(args.get("value", ""))}
        return {"ok": True, "key": key, "record": records[key]}

    def delete_record(state: dict[str, Any], args: dict[str, Any]) -> dict[str, Any]:
        records = state.setdefault("records", {})
        removed = records.pop(str(args["key"]), None) is not None
        return {"ok": True, "removed": removed}

    return LocalMcpServer(
        server_name="crud-sandbox",
        tools=tools,
        handlers={
            "list_records": list_records,
            "upsert_record": upsert_record,
            "delete_record": delete_record,
        },
        initial_state={"records": {"alpha": {"status": "open", "value": "initial"}}},
        noise_tool_count=noise_tool_count,
    )
