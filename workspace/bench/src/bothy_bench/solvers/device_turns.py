"""Collect the canonical app-server stream (`session/*`, `turn/*`, `item/*`) and preserve execution results."""

from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
import time
from typing import Any

from inspect_ai.solver import TaskState

UserResponder = Callable[[TaskState, dict[str, Any]], Awaitable[str | None]]
_STATUS = {"WAITING_USER_INPUT": "WAITING_FOR_ANSWER", "CANCELLED": "INTERRUPTED"}


class TurnStream:
    """A snapshot replaces one item. Deltas extend only that item, including after retries."""

    def __init__(self, session_id: str) -> None:
        self.session_id = session_id
        self.request_id: str | None = None
        self.turn_id: str | None = None
        self.messages: dict[str, dict[str, Any]] = {}
        self.ignored: set[str] = set()
        self.status: str | None = None
        self.phase_status: dict[str | None, str] = {}
        self.board: dict[str | None, dict[str, Any]] = {}
        self.demo: dict[str, Any] = {}
        self.result: dict[str, Any] = {}

    def _is_assistant_message(self, item: dict[str, Any]) -> bool:
        kind = str(item.get("kind") or "").lower()
        if kind == "agent_message" or kind == "assistant_message" or kind == "agentmessage":
            return True
        return item.get("type") == "message" and item.get("role") == "ASSISTANT"

    def _item(self, item: dict[str, Any], turn_id_hint: str | None = None) -> None:
        key = str(item.get("id", item.get("itemId")))
        turn_id = item.get("turnId") or turn_id_hint
        if turn_id and (not self.turn_id or item.get("type") == "userMessage" or item.get("kind") == "user_message"):
            self.turn_id = turn_id
        if item.get("type") == "runtimePhase":
            title = item.get("title", "")
            if title.startswith("Runtime result "):
                self.phase_status[turn_id] = title.split()[-1]
        if not self._is_assistant_message(item):
            self.ignored.add(key)
            self.messages.pop(key, None)
            return
        self.ignored.discard(key)
        content = item.get("content") if item.get("content") is not None else item.get("text")
        is_final = bool(item.get("final")) or str(item.get("phase") or "").upper() == "FINAL"
        entry = dict(item, content=str(content or ""), final=is_final)
        if turn_id:
            entry.setdefault("turnId", turn_id)
        self.messages[key] = entry

    def accept(self, method: str, params: dict[str, Any]) -> bool:
        target_session = params.get("sessionId")
        if target_session and target_session != self.session_id:
            return False
        if method == "turn/started":
            self.request_id = params.get("turnId") or params.get("requestId")
            self.turn_id = self.request_id or self.turn_id
        elif method in ("item/started", "item/updated", "item/completed"):
            item = dict(params.get("item") or {})
            if "itemId" in params:
                item.setdefault("id", params["itemId"])
            self._item(item, turn_id_hint=params.get("turnId"))
        elif method == "item/delta":
            key = str(params.get("itemId"))
            if key not in self.ignored:
                message = self.messages.setdefault(key, {"id": params.get("itemId"), "content": ""})
                delta = params.get("text") if params.get("text") is not None else params.get("delta")
                message["content"] += str(delta or "")
        elif method == "item/removed":
            key = str(params.get("itemId"))
            if key in self.messages:
                self.messages[key]["removed"] = True
        elif method == "item/invalidated":
            for raw_id in params.get("itemIds") or []:
                key = str(raw_id)
                if key in self.messages:
                    self.messages[key]["removed"] = True
        elif method == "state/changed":
            section = params.get("section") or {}
            if section.get("runtimeDemo"):
                self.demo = section["runtimeDemo"]
            for turn in (section.get("board") or {}).get("recentTurns", []):
                if turn.get("sessionId") == self.session_id:
                    self.board[turn.get("turnId")] = turn
        elif method == "turn/completed":
            incoming_id = params.get("turnId") or params.get("requestId")
            if self.request_id and incoming_id not in (None, self.request_id):
                return False
            self.request_id = incoming_id or self.request_id
            self.result = dict(params.get("result") or {})
            if "finalResponse" in params and "finalResponse" not in self.result:
                self.result["finalResponse"] = params["finalResponse"]
            if "status" in params and "status" not in self.result:
                self.result["status"] = params["status"]
            self.status = (
                self.result.get("runtime_status")
                or self.result.get("runtimeStatus")
                or self.result.get("status")
                or self.result.get("finalStatus")
                or params.get("runtimeStatus")
            )
            return True
        elif method == "turn/failed":
            incoming_id = params.get("turnId") or params.get("requestId")
            if self.request_id and incoming_id not in (None, self.request_id):
                return False
            self.request_id = incoming_id or self.request_id
            self.result = {
                "outcome": "failed",
                "status": "FAILED",
                "errorCode": params.get("errorCode"),
                "errorMessage": params.get("errorMessage"),
            }
            self.status = "FAILED"
            return True
        return False

    def summary(self, timed_out: bool) -> dict[str, Any]:
        current = self.request_id or self.turn_id
        board = self.board.get(current) or {}
        demo_status = self.demo.get("finalStatus") if self.demo.get("runId") == current else None
        status = self.status or demo_status or board.get("finalStatus") or self.phase_status.get(current)
        if not status:
            status = self.phase_status.get(None)
        status = _STATUS.get(status, status)
        outcome = self.result.get("outcome")
        messages = [
            m for m in self.messages.values()
            if not m.get("removed") and (not current or m.get("turnId") in (None, current))
        ]
        selected = next((m for m in reversed(messages) if m.get("final")), messages[-1] if messages else {})
        answer = selected.get("content") or self.result.get("finalResponse") or ""
        if status in ("COMPLETED", "WAITING_FOR_ANSWER") and not selected.get("final"):
            answer = board.get("finalResponse") or answer
        return {
            "request_id": self.request_id,
            "turn_id": current,
            "runtime_status": "TIMEOUT" if timed_out else status or "UNKNOWN",
            "app_server_outcome": outcome,
            "app_server_result": self.result,
            "assistant_items": list(self.messages.values()),
            "has_final_item": bool(selected.get("final")),
            "final_item_id": selected.get("id", selected.get("itemId")),
            "final_answer": answer,
            "timed_out": timed_out,
        }


async def collect_turn(client, session_id: str, prompt: str, timeout: float) -> dict[str, Any]:
    """One absolute deadline covers turn admission and all notifications, including unrelated ones."""
    stream = TurnStream(session_id)
    deadline = time.monotonic() + timeout
    try:
        async with asyncio.timeout(timeout):
            await client.request(
                "turn/start",
                {"sessionId": session_id, "inputText": prompt},
                timeout=timeout,
            )
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError
                method, params = await client.next_notification(timeout=remaining)
                if time.monotonic() >= deadline:
                    raise TimeoutError
                if stream.accept(method, params):
                    return stream.summary(False)
    except TimeoutError:
        result = stream.summary(True)
        result["timeoutSeconds"] = timeout
        try:
            async with asyncio.timeout(5):
                await client.request("turn/interrupt", {"sessionId": session_id}, timeout=5)
        except (TimeoutError, ConnectionError, RuntimeError) as error:
            result["interrupt_error"] = str(error)
        return result


async def run_turns(
    client,
    session_id: str,
    prompts,
    state,
    timeout: float,
    responder: UserResponder | None,
    max_replies: int,
    respond_on_completion: bool = False,
):
    """Keep a separate exchange log for controlled replies. Never advance a pending history batch."""
    records = state.metadata["turn_records"] = []
    replies = state.metadata["user_interactions"] = []
    outcomes = state.metadata["turn_outcomes"] = []
    for index, original in enumerate(prompts):
        prompt = str(original)
        while True:
            turn = await collect_turn(client, session_id, prompt, timeout)
            turn["prompt_index"] = index
            records.append(turn)
            outcomes.append(
                {"outcome": "timeout", "timeoutSeconds": timeout}
                if turn["timed_out"] else turn["app_server_result"]
            )
            state.metadata.update({
                key: turn[key] for key in ("runtime_status", "app_server_outcome", "final_answer", "timed_out")
            })
            status = turn["runtime_status"]
            failed = turn["app_server_outcome"] in ("failed", "stopped", "replayFailed")
            if failed or status in ("FAILED", "INTERRUPTED", "TIMEOUT"):
                return
            waiting = status == "WAITING_FOR_ANSWER"
            if not waiting and not (respond_on_completion and status == "COMPLETED"):
                break
            if not responder or len(replies) >= max_replies:
                state.metadata["reply_limit_reached"] = bool(responder)
                return
            reply = await responder(state, turn)
            if not reply or not reply.strip():
                return
            replies.append({"turn": len(records), "question": turn["final_answer"], "reply": reply})
            prompt = reply


def reconcile_status(meta: dict[str, Any], metrics: dict[str, Any]) -> None:
    """The metrics export is authoritative for raw runtime status. A late finish cannot undo a deadline."""
    lifecycle = metrics.get("lifecycle") or {}
    records = meta["turn_records"]
    statuses = lifecycle.get("run_statuses") or []
    by_turn = lifecycle.get("turn_statuses") or {}
    if by_turn and all(turn.get("turn_id") for turn in records):
        statuses = [by_turn.get(turn["turn_id"]) for turn in records]
    elif len(statuses) != len(records):
        statuses = [None] * (len(records) - 1) + [lifecycle.get("last_status")] if records else []
    for turn, raw in zip(records, statuses):
        turn["logged_runtime_status"] = raw
        if raw and raw != "UNKNOWN" and not turn["timed_out"]:
            turn["protocol_status"] = turn["runtime_status"]
            turn["runtime_status"] = raw
    if records:
        meta["runtime_status"] = records[-1]["runtime_status"]
