"""Offline unit tests verifying MCPMark, tau2-bench, BEAM 100K, and AndroidWorld adapters without spending API quota."""

from __future__ import annotations

import json
from pathlib import Path
import tempfile
import urllib.request

from bothy_bench.environments.filesystem_mcp import make_filesystem_mcp_server
from bothy_bench.environments.tau2_mcp import Tau2McpSession, load_tau2_domain
from bothy_bench.tasks.android_world_external import discover_android_world_samples
from bothy_bench.tasks.beam_external import _score_single_probe, discover_beam_samples
from bothy_bench.tasks.mcpmark_external import discover_mcpmark_filesystem_samples
from bothy_bench.tasks.tau2_external import discover_tau2_samples


def _rpc(url: str, method: str, params: dict | None = None, req_id: int = 1) -> dict:
    body = json.dumps({"jsonrpc": "2.0", "id": req_id, "method": method, "params": params or {}}).encode("utf-8")
    req = urllib.request.Request(url, data=body, headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=10) as resp:
        return json.loads(resp.read().decode("utf-8"))


def test_filesystem_mcp_server_sandbox_and_crud() -> None:
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / "hello.txt").write_text("line1\nline2\n", encoding="utf-8")
        with make_filesystem_mcp_server(root) as srv:
            listed = _rpc(srv.url, "tools/list")["result"]["tools"]
            names = {t["name"] for t in listed}
            assert {"read_text_file", "write_file", "edit_file", "list_directory", "move_file", "search_files"} <= names

            res = _rpc(srv.url, "tools/call", {"name": "read_text_file", "arguments": {"path": "hello.txt"}})["result"]
            assert "line1\nline2" in res["content"][0]["text"]

            _rpc(srv.url, "tools/call", {"name": "write_file", "arguments": {"path": "out/upper.txt", "content": "HELLO"}})
            assert (root / "out" / "upper.txt").read_text(encoding="utf-8") == "HELLO"

            escape = _rpc(srv.url, "tools/call", {"name": "read_text_file", "arguments": {"path": "/etc/hosts"}})["result"]
            assert escape.get("isError") is True


def test_external_benchmark_discovery_counts() -> None:
    assert len(discover_mcpmark_filesystem_samples("all")) == 40
    assert len(discover_mcpmark_filesystem_samples("easy")) == 10
    assert len(discover_mcpmark_filesystem_samples("standard")) == 30

    assert len(discover_tau2_samples("airline")) == 50
    assert len(discover_tau2_samples("retail")) == 114
    assert len(discover_tau2_samples("all")) == 164

    assert len(discover_beam_samples("100k_full")) == 20
    assert len(discover_android_world_samples("all")) == 116


def test_tau2_mcp_session_tools_and_golden_hash() -> None:
    _, tasks = load_tau2_domain("airline")
    # Task 0 expects agent to refuse cancellation (no DB mutation)
    session = Tau2McpSession("airline", tasks[0])
    try:
        port = session.start()
        url = f"http://127.0.0.1:{port}/mcp"
        tools = _rpc(url, "tools/list")["result"]["tools"]
        assert len(tools) >= 10
        assert any(t["name"] == "get_reservation_details" for t in tools)
        call_res = _rpc(url, "tools/call", {"name": "get_reservation_details", "arguments": {"reservation_id": "EHGLP3"}})
        assert not call_res["result"].get("isError")
        passed, details = session.evaluate("I cannot cancel this reservation under our policy.")
        assert passed is True
        assert details["db_match"] is True
    finally:
        session.stop()


def test_beam_probe_scoring_smoke() -> None:
    ok_abs, _, _ = _score_single_probe("abstention", {"ideal_response": "No information"}, "There is no information in the chat about that.")
    assert ok_abs is True
    ok_ie, _, _ = _score_single_probe(
        "information_extraction",
        {"answer": "My first sprint ends on March 29.", "rubric": ["LLM response should state: March 29"]},
        "The first sprint ends on March 29.",
    )
    assert ok_ie is True
