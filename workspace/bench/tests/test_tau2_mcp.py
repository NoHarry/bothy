"""Self-contained unit tests for Tau2McpSession golden-action replay semantics (no external/tau2-bench required)."""

from __future__ import annotations

import asyncio
import hashlib
import json
from types import SimpleNamespace
from typing import Any

import pytest
from inspect_ai.scorer import CORRECT, INCORRECT

from bothy_bench.environments import tau2_mcp
from bothy_bench.environments.tau2_mcp import Tau2McpSession
from bothy_bench.tasks.tau2_external import tau2_scorer


class _StubToolkit:
    """In-memory toolkit mirroring tau2 ToolKitBase.has_tool / tool_mutates_state."""

    def __init__(self, handlers: dict[str, tuple[bool, Any]], *, expose_has_tool: bool = True) -> None:
        self._handlers = handlers
        self._expose_has_tool = expose_has_tool

    def __getattr__(self, name: str) -> Any:
        if name == "has_tool" and self._expose_has_tool:
            return lambda tool_name: tool_name in self._handlers
        raise AttributeError(name)

    def tool_mutates_state(self, tool_name: str) -> bool:
        if tool_name not in self._handlers:
            raise KeyError(tool_name)
        return self._handlers[tool_name][0]

    def use_tool(self, tool_name: str, **kwargs: Any) -> Any:
        if tool_name not in self._handlers:
            raise ValueError(f"Tool '{tool_name}' not found.")
        return self._handlers[tool_name][1](**kwargs)

    def get_tool_specs(self) -> list[SimpleNamespace]:
        return [
            SimpleNamespace(
                name=name,
                openai_schema={
                    "function": {
                        "name": name,
                        "description": f"Stub tool {name}",
                        "parameters": {"type": "object", "properties": {}},
                    }
                },
            )
            for name in self._handlers
        ]


class _StubEnv:
    """Minimal in-memory environment mirroring tau2 Environment."""

    def __init__(
        self,
        *,
        user_handlers: dict[str, tuple[bool, Any]] | None = None,
        expose_has_tool: bool = True,
        call_log: list[tuple[str, str, dict[str, Any]]] | None = None,
    ) -> None:
        self.db: dict[str, Any] = {
            "orders": {"#W2378156": {"status": "delivered"}},
            "products": {"9523456873": {"name": "Sneakers"}},
            "user_notes": [],
        }
        self._call_log = call_log if call_log is not None else []

        def get_product_details(product_id: str) -> dict[str, Any]:
            if product_id not in self.db["products"]:
                raise ValueError("Product not found")
            return self.db["products"][product_id]

        def return_delivered_order_items(order_id: str, item_ids: list[str] | None = None) -> dict[str, Any]:
            if order_id not in self.db["orders"]:
                raise ValueError("Order not found")
            order = self.db["orders"][order_id]
            if order["status"] != "delivered":
                raise ValueError("Non-delivered order cannot be returned")
            order["status"] = "return requested"
            order["return_items"] = list(item_ids or [])
            return order

        def transfer_to_human_agents(summary: str) -> str:
            return f"Transfer successful: {summary}"

        self.tools = _StubToolkit(
            {
                "get_product_details": (False, get_product_details),
                "return_delivered_order_items": (True, return_delivered_order_items),
                "transfer_to_human_agents": (False, transfer_to_human_agents),
            },
            expose_has_tool=expose_has_tool,
        )
        self.user_tools = (
            _StubToolkit(user_handlers, expose_has_tool=expose_has_tool) if user_handlers is not None else None
        )

    def get_policy(self) -> str:
        return "Stub retail policy."

    def get_tools(self) -> list[SimpleNamespace]:
        return self.tools.get_tool_specs()

    def get_db_hash(self) -> str:
        payload = json.dumps(self.db, sort_keys=True).encode("utf-8")
        return hashlib.sha256(payload).hexdigest()

    def use_tool(self, tool_name: str, **kwargs: Any) -> Any:
        self._call_log.append(("assistant", tool_name, dict(kwargs)))
        return self.tools.use_tool(tool_name, **kwargs)

    def make_tool_call(self, tool_name: str, requestor: str = "assistant", **kwargs: Any) -> Any:
        self._call_log.append((requestor, tool_name, dict(kwargs)))
        if requestor == "assistant":
            return self.tools.use_tool(tool_name, **kwargs)
        if requestor == "user":
            if self.user_tools is None:
                raise ValueError("User tools not available")
            return self.user_tools.use_tool(tool_name, **kwargs)
        raise ValueError(f"Invalid requestor: {requestor}")


def _make_task(actions: list[SimpleNamespace], *, communicate_info: list[str] | None = None) -> SimpleNamespace:
    return SimpleNamespace(
        id="stub_0",
        initial_state=None,
        evaluation_criteria=SimpleNamespace(
            actions=actions,
            communicate_info=communicate_info or [],
            nl_assertions=[],
        ),
    )


def _action(name: str, arguments: dict[str, Any] | None = None, requestor: str = "assistant") -> SimpleNamespace:
    return SimpleNamespace(name=name, arguments=arguments or {}, requestor=requestor)


def _score_details(passed: bool, details: dict[str, Any], reply: str = "Done."):
    state = SimpleNamespace(
        metadata={"domain": "retail", "tau2": details, "tau2_pass": passed, "user_simulator": "stub"},
        output=SimpleNamespace(completion=reply),
    )
    return asyncio.run(tau2_scorer()(state, None))


def test_readonly_golden_action_error_does_not_fail_db_match_or_scorer(monkeypatch: pytest.MonkeyPatch) -> None:
    created_logs: list[list[tuple[str, str, dict[str, Any]]]] = []

    def env_ctor() -> _StubEnv:
        log: list[tuple[str, str, dict[str, Any]]] = []
        created_logs.append(log)
        return _StubEnv(call_log=log)

    monkeypatch.setattr(tau2_mcp, "load_tau2_domain", lambda _domain: (env_ctor, []))
    task = _make_task(
        [
            _action("get_product_details", {"product_id": "6086499569"}),
            _action("return_delivered_order_items", {"order_id": "#W2378156", "item_ids": ["4602305039"]}),
        ]
    )
    session = Tau2McpSession("retail", task)
    proposal = "Please confirm returning item 4602305039 from order #W2378156."
    session.customer_reply(proposal, "Yes, please proceed.")
    res = session.server._dispatch(
        {
            "id": 1,
            "method": "tools/call",
            "params": {
                "name": "return_delivered_order_items",
                "arguments": {"order_id": "#W2378156", "item_ids": ["4602305039"]},
            },
        }
    )
    assert not res["result"].get("isError")

    passed, details = session.evaluate("Your return for #W2378156 has been requested.")
    assert passed is True
    assert details["db_match"] is True
    assert details["replay_errors"] == []
    assert details["expects_db_mutation"] is True
    assert details["expected_db_hash"] == details["actual_db_hash"]
    # Known read-only assistant lookup is skipped on gold_env (index 1), only mutating call replays.
    gold_calls = created_logs[1]
    assert [name for _, name, _ in gold_calls] == ["return_delivered_order_items"]

    score = _score_details(passed, details, "Your return for #W2378156 has been requested.")
    assert score.value == CORRECT
    assert score.metadata["scorer_status"] == "PASSED"


def test_mutating_golden_action_error_records_replay_error_and_fails(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(tau2_mcp, "load_tau2_domain", lambda _domain: (_StubEnv, []))
    task = _make_task([_action("return_delivered_order_items", {"order_id": "#W_MISSING"})])
    session = Tau2McpSession("retail", task)

    passed, details = session.evaluate("I could not find that order.")
    assert passed is False
    assert details["db_match"] is False
    assert details["expects_db_mutation"] is True
    assert len(details["replay_errors"]) == 1
    assert "return_delivered_order_items" in details["replay_errors"][0]
    assert "Order not found" in details["replay_errors"][0]

    score = _score_details(passed, details)
    assert score.value == INCORRECT
    assert score.metadata["scorer_status"] == "ERROR"


@pytest.mark.parametrize("expose_has_tool", [True, False])
def test_unknown_golden_tool_name_records_replay_error_without_crashing(
    monkeypatch: pytest.MonkeyPatch, expose_has_tool: bool
) -> None:
    monkeypatch.setattr(
        tau2_mcp,
        "load_tau2_domain",
        lambda _domain: (lambda: _StubEnv(expose_has_tool=expose_has_tool), []),
    )
    task = _make_task([_action("nonexistent_tool", {"foo": "bar"})])
    session = Tau2McpSession("retail", task)

    passed, details = session.evaluate("Done.")
    assert passed is False
    assert details["db_match"] is False
    assert details["expects_db_mutation"] is False
    assert len(details["replay_errors"]) == 1
    assert "nonexistent_tool" in details["replay_errors"][0]

    score = _score_details(passed, details)
    assert score.value == INCORRECT
    assert score.metadata["scorer_status"] == "ERROR"


def test_non_assistant_golden_action_error_not_skipped_and_does_not_crash(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(tau2_mcp, "load_tau2_domain", lambda _domain: (_StubEnv, []))
    # Same name as a read-only assistant tool, but requestor="user" (user_tools is None -> fails replay).
    task = _make_task([_action("get_product_details", {"product_id": "9523456873"}, requestor="user")])
    session = Tau2McpSession("retail", task)

    passed, details = session.evaluate("Done.")
    assert passed is False
    assert details["db_match"] is False
    assert details["expects_db_mutation"] is False
    assert len(details["replay_errors"]) == 1
    assert "User tools not available" in details["replay_errors"][0]


def test_non_assistant_user_tool_mutating_replay_supported(monkeypatch: pytest.MonkeyPatch) -> None:
    def env_ctor() -> _StubEnv:
        env: _StubEnv

        def set_note(text: str) -> str:
            if not text:
                raise ValueError("Empty note")
            env.db["user_notes"].append(text)
            return "ok"

        env = _StubEnv(user_handlers={"set_note": (True, set_note)})
        return env

    monkeypatch.setattr(tau2_mcp, "load_tau2_domain", lambda _domain: (env_ctor, []))
    task_fail = _make_task([_action("set_note", {"text": ""}, requestor="user")])
    session = Tau2McpSession("retail", task_fail)

    passed, details = session.evaluate("Done.")
    assert passed is False
    assert details["db_match"] is False
    assert details["expects_db_mutation"] is True
    assert len(details["replay_errors"]) == 1
    assert "Empty note" in details["replay_errors"][0]


def test_transfer_to_human_agents_detected_and_enforced_when_non_mutating(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(tau2_mcp, "load_tau2_domain", lambda _domain: (_StubEnv, []))
    task = _make_task(
        [
            _action("get_product_details", {"product_id": "6086499569"}),
            _action("transfer_to_human_agents", {"summary": "Customer requested human agent."}),
        ]
    )
    session = Tau2McpSession("retail", task)

    # Missing transfer must fail even though db_match is True and replay_errors is empty.
    passed_no_transfer, details_no_transfer = session.evaluate("Sorry, I cannot help with that.")
    assert passed_no_transfer is False
    assert details_no_transfer["db_match"] is True
    assert details_no_transfer["replay_errors"] == []
    assert details_no_transfer["expected_transfer"] is True
    assert details_no_transfer["transfer_ok"] is False
    assert details_no_transfer["expects_db_mutation"] is False

    # Performing the transfer tool call + required transfer message must pass.
    res = session.server._dispatch(
        {
            "id": 1,
            "method": "tools/call",
            "params": {
                "name": "transfer_to_human_agents",
                "arguments": {"summary": "Customer requested human agent."},
            },
        }
    )
    assert not res["result"].get("isError")
    passed, details = session.evaluate("YOU ARE BEING TRANSFERRED TO A HUMAN AGENT. PLEASE HOLD ON.")
    assert passed is True
    assert details["db_match"] is True
    assert details["replay_errors"] == []
    assert details["expected_transfer"] is True
    assert details["transfer_ok"] is True
    assert details["expects_db_mutation"] is False
