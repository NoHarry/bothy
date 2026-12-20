"""Streamable HTTP MCP wrapper around official sierra-research/tau2-bench domain environments."""

from __future__ import annotations

import json
import os
import re
import sys
from typing import Any

from bothy_bench.environments.mock_mcp import LocalMcpServer
from bothy_bench.environments.tau2_user import explicit_yes, matches_confirmation, proposed_actions
from bothy_bench.paths import bench_root


def _ensure_tau2_on_path() -> None:
    os.environ.setdefault("LITELLM_LOCAL_MODEL_COST_MAP", "True")
    src_dir = str(bench_root() / "external" / "tau2-bench" / "src")
    if src_dir not in sys.path:
        sys.path.insert(0, src_dir)


def load_tau2_domain(domain: str) -> tuple[Any, list[Any]]:
    """Return (environment_constructor, tasks) for an official tau2-bench domain ('airline' or 'retail')."""
    _ensure_tau2_on_path()
    if domain == "airline":
        from tau2.domains.airline.environment import get_environment, get_tasks

        return get_environment, get_tasks(None)
    if domain == "retail":
        from tau2.domains.retail.environment import get_environment, get_tasks

        return get_environment, get_tasks(None)
    raise ValueError(f"Unsupported tau2 domain: {domain!r} (expected 'airline' or 'retail')")


def _apply_initial_state(env: Any, task: Any) -> None:
    if task.initial_state is None:
        return
    env.set_state(
        initialization_data=task.initial_state.initialization_data,
        initialization_actions=task.initial_state.initialization_actions,
        message_history=task.initial_state.message_history or [],
        strict=False,
    )


def _inline_json_schema_refs(schema: dict[str, Any]) -> dict[str, Any]:
    """Resolve local $defs/$ref references so strict MCP tool schema consumers never choke on $ref."""
    defs = dict(schema.get("$defs") or {})

    def walk(node: Any) -> Any:
        if isinstance(node, dict):
            if "$ref" in node and isinstance(node["$ref"], str) and node["$ref"].startswith("#/$defs/"):
                key = node["$ref"].split("/")[-1]
                if key in defs:
                    return walk(dict(defs[key]))
            return {k: walk(v) for k, v in node.items() if k != "$defs"}
        if isinstance(node, list):
            return [walk(item) for item in node]
        return node

    resolved = walk(schema)
    if isinstance(resolved, dict) and "type" not in resolved:
        resolved["type"] = "object"
    return resolved


def _toolkit_for_requestor(env: Any, requestor: Any) -> Any:
    if requestor == "assistant":
        return getattr(env, "tools", None)
    if requestor == "user":
        return getattr(env, "user_tools", None)
    return None


def _is_known_readonly_assistant_tool(env: Any, tool_name: str, requestor: Any) -> bool:
    """Return True only for a known non-mutating assistant tool (matching tau2 set_state replay)."""
    if requestor != "assistant":
        return False
    tools = getattr(env, "tools", None)
    if tools is None:
        return False
    has_tool = getattr(tools, "has_tool", None)
    if callable(has_tool) and not has_tool(tool_name):
        return False
    try:
        return not bool(tools.tool_mutates_state(tool_name))
    except (KeyError, ValueError):
        return False


def _action_mutates_state(env: Any, tool_name: str, requestor: Any) -> bool:
    """Safely check whether a golden action mutates state without crashing on unknown/user tools."""
    toolkit = _toolkit_for_requestor(env, requestor)
    if toolkit is None:
        return False
    has_tool = getattr(toolkit, "has_tool", None)
    if callable(has_tool) and not has_tool(tool_name):
        return False
    try:
        return bool(toolkit.tool_mutates_state(tool_name))
    except (KeyError, ValueError):
        return False


class Tau2McpSession:
    """Isolated live tau2 Environment + Streamable HTTP MCP server + official DB hash verifier."""

    def __init__(self, domain: str, task: Any) -> None:
        self.domain = domain
        self.task = task
        self.env_ctor, _ = load_tau2_domain(domain)
        self.env = self.env_ctor()
        _apply_initial_state(self.env, task)
        self.policy: str = self.env.get_policy()
        self.initial_db_hash: str = self.env.get_db_hash()
        self.proposal = ""
        self.confirmations = []
        self.unconfirmed_writes = []
        self.transferred = False
        self.server: LocalMcpServer = self._build_server()

    def customer_reply(self, question, reply):
        """A yes is valid for just the proposed write in the next agent turn."""
        self.proposal = ""
        if explicit_yes(reply) and proposed_actions(question):
            self.proposal = question
            self.confirmations.append({"question": question, "reply": reply})

    def _use_tool(self, name, args):
        if self.env.tools.tool_mutates_state(name):
            proposal, self.proposal = self.proposal, ""
            if not matches_confirmation(proposal, name, args):
                self.unconfirmed_writes.append(name)
                raise ValueError("List the action details and identifiers and obtain explicit customer confirmation first.")
        result = self.env.use_tool(name, **args)
        if name == "transfer_to_human_agents":
            self.transferred = True
        return result

    def _build_server(self) -> LocalMcpServer:
        mcp_tools: list[dict[str, Any]] = []
        handlers: dict[str, Any] = {}
        for tool in self.env.get_tools():
            fn = tool.openai_schema.get("function") or {}
            name = str(fn.get("name") or tool.name)
            desc = str(fn.get("description") or "")
            params = _inline_json_schema_refs(dict(fn.get("parameters") or {"type": "object", "properties": {}}))
            mcp_tools.append({"name": name, "description": desc, "inputSchema": params})

            def _make_handler(tool_name: str):
                def _call(_state: dict[str, Any], args: dict[str, Any]) -> str:
                    res = self._use_tool(tool_name, args)
                    if isinstance(res, str):
                        return res
                    if hasattr(res, "model_dump_json"):
                        return res.model_dump_json()
                    return json.dumps(res, ensure_ascii=False, default=str)

                return _call

            handlers[name] = _make_handler(name)

        return LocalMcpServer(
            server_name=f"tau2-{self.domain}",
            tools=mcp_tools,
            handlers=handlers,
            initial_state={"domain": self.domain, "task_id": str(self.task.id)},
        )

    def start(self) -> int:
        self.server.start()
        assert self.server._httpd is not None
        return self.server._httpd.server_port

    def stop(self) -> None:
        self.server.stop()

    def evaluate(self, assistant_reply: str) -> tuple[bool, dict[str, Any]]:
        """Evaluate live DB end-state against official golden actions replay + communicate_info."""
        criteria = self.task.evaluation_criteria
        if criteria is None:
            return True, {"note": "no evaluation criteria"}

        gold_env = self.env_ctor()
        _apply_initial_state(gold_env, self.task)
        golden_actions = list(criteria.actions or [])
        replay_errors: list[str] = []
        expected_transfer = False
        for action in golden_actions:
            requestor = getattr(action, "requestor", "assistant")
            if action.name == "transfer_to_human_agents":
                expected_transfer = True
            if _is_known_readonly_assistant_tool(gold_env, action.name, requestor):
                continue
            try:
                gold_env.make_tool_call(
                    tool_name=action.name,
                    requestor=requestor,
                    **dict(action.arguments or {}),
                )
            except Exception as err:
                replay_errors.append(f"{action.name}: {err}")

        expected_hash = gold_env.get_db_hash()
        actual_hash = self.env.get_db_hash()
        db_match = not replay_errors and expected_hash == actual_hash
        expects_mutation = any(
            _action_mutates_state(gold_env, a.name, getattr(a, "requestor", "assistant"))
            for a in golden_actions
        )

        called_tools = [c["tool"] for c in self.server.call_log]
        transfer_text = "YOU ARE BEING TRANSFERRED TO A HUMAN AGENT. PLEASE HOLD ON."
        transfer_message = transfer_text in " ".join(assistant_reply.upper().split())
        transfer_ok = (expected_transfer == self.transferred and expected_transfer == transfer_message
                       and called_tools.count("transfer_to_human_agents") == int(expected_transfer))

        comm_checks: list[dict[str, Any]] = []
        comm_ok = True
        norm_reply = " ".join((assistant_reply or "").lower().replace(",", "").split())
        for info in criteria.communicate_info or []:
            needle = " ".join(str(info).lower().replace(",", "").split())
            hit = bool(re.search(r"(?<!\d)" + re.escape(needle) + r"(?!\d)", norm_reply)) if needle else True
            comm_checks.append({"info": str(info), "ok": hit})
            comm_ok = comm_ok and hit

        passed = db_match and transfer_ok and comm_ok and not self.unconfirmed_writes
        details = {
            "expects_db_mutation": expects_mutation,
            "db_match": db_match,
            "db_mutated": actual_hash != self.initial_db_hash,
            "confirmation_ok": not self.unconfirmed_writes,
            "unconfirmed_writes": self.unconfirmed_writes,
            "confirmations": self.confirmations,
            "transferred": self.transferred,
            "transfer_message": transfer_message,
            "reply_assertions_match": comm_ok,
            "reply_assertion_mode": "communicate_info",
            "nl_assertions_unscored": list(getattr(criteria, "nl_assertions", None) or []),
            "initial_db_hash": self.initial_db_hash[:12],
            "expected_db_hash": expected_hash[:12],
            "actual_db_hash": actual_hash[:12],
            "expected_transfer": expected_transfer,
            "transfer_ok": transfer_ok,
            "communicate_ok": comm_ok,
            "communicate_checks": comm_checks,
            "called_tools": called_tools,
            "golden_action_names": [a.name for a in golden_actions],
            "replay_errors": replay_errors,
        }
        return passed, details
