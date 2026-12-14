"""Official sierra-research/tau2-bench benchmark (airline 50 + retail 114 = 164 tasks) on live Bothy."""

from __future__ import annotations

import asyncio
import json
import tempfile
from typing import Any

from inspect_ai import Task, task
from inspect_ai.dataset import MemoryDataset, Sample
from inspect_ai.scorer import CORRECT, INCORRECT, Score, Scorer, Target, accuracy, scorer
from inspect_ai.solver import Generate, Solver, TaskState, solver

from bothy_bench.environments.tau2_mcp import Tau2McpSession, load_tau2_domain
from bothy_bench.environments.tau2_user import OfficialUser, ScenarioUser
from bothy_bench.experiment import experiment_metadata
from bothy_bench.metrics import (
    protocol_metrics,
    record_score,
    cache_hit_rate_weighted,
    efficiency_eta_per_m_tau,
    prefix_diverged_total,
    summarize_for_score_metadata,
    weighted_cost_tau_total,
)
from bothy_bench.solvers.bothy_device import BOTHY_PACKAGE, bothy_device_solver

def _format_user_request(opening: str, domain: str, policy: str) -> str:
    return (
        f"You are a customer service agent for {domain}. Use the tau2_{domain} MCP tools via search_tools. "
        "Speak English. Use ask to request missing information and confirmation from the customer. "
        "Before EACH database change describe one specific action, including the reservation or order ID, "
        "flight numbers, passengers, payment and price as applicable. Ask for explicit confirmation "
        "and wait for a separate yes before calling that write tool. Include any required findings in your reply.\n"
        f"=== OFFICIAL POLICY ===\n{policy.strip()}\n=== CUSTOMER ===\n{opening}"
    )


def discover_tau2_samples(suite: str = "airline") -> list[Sample]:
    domains = ["airline", "retail"] if suite in ("all", "full") else (["retail"] if suite == "retail" else ["airline"])
    samples: list[Sample] = []
    for domain in domains:
        _, tasks = load_tau2_domain(domain)
        for idx, t in enumerate(tasks):
            tid = str(t.id)
            purpose = getattr(t.description, "purpose", None) or ""
            samples.append(
                Sample(
                    id=f"tau2_{domain}_{tid}",
                    input=purpose or f"tau2 {domain} task {tid}",
                    metadata={
                        "domain": domain,
                        "tau2_task_index": idx,
                        "tau2_task_id": tid,
                        "purpose": purpose,
                        "use_playground": False,
                        "android_use": False,
                    },
                )
            )
    if suite == "smoke":
        return samples[:1]
    return samples


@solver
def run_tau2_episode(user_model: str | None, max_user_replies: int, **device_options) -> Solver:
    """Keep each simulator, tool server and database alive for exactly one episode."""
    if not device_options.get("artifacts_dir"):
        device_options["artifacts_dir"] = tempfile.mkdtemp(prefix="bothy-bench-tau2-")

    async def solve(state: TaskState, generate: Generate) -> TaskState:
        meta = state.metadata
        domain = meta["domain"]
        _, tasks = load_tau2_domain(domain)
        task = tasks[meta["tau2_task_index"]]
        session = Tau2McpSession(domain, task)
        if user_model:
            user = await asyncio.to_thread(OfficialUser, task.user_scenario, user_model)
        else:
            user = ScenarioUser(task.user_scenario)
        meta["user_simulator"] = user_model or "deterministic_scenario"
        meta["customer_opening"] = user.opening

        async def respond(_state, turn):
            question = turn["final_answer"]
            if not question or session.transferred:
                return None
            if isinstance(user, ScenarioUser):
                waiting = turn.get("runtime_status") == "WAITING_FOR_ANSWER"
                reply = await asyncio.to_thread(user.reply, question, waiting_for_answer=waiting)
            else:
                reply = await asyncio.to_thread(user.reply, question)
            session.customer_reply(question, reply)
            return reply

        meta["turns"] = [_format_user_request(user.opening, domain, session.policy)]
        inner = bothy_device_solver(user_responder=respond, max_user_replies=max_user_replies,
                                    respond_on_completion=True, **device_options)
        try:
            meta["extra_mcp_servers"] = [
                {"id": f"tau2_{domain}", "label": f"Tau2 {domain.title()}", "port": session.start(), "path": "/mcp"}
            ]
            state = await inner(state, generate)
            replies = [t["final_answer"] for t in state.metadata["turn_records"]]
            passed, details = session.evaluate("\n".join(replies))
            state.metadata.update(tau2=details, tau2_pass=passed, **_checks(details))
            return state
        finally:
            session.stop()

    return solve


def _checks(details):
    return {key: details.get(key) for key in ("expects_db_mutation", "db_match", "transfer_ok",
                                              "confirmation_ok", "communicate_ok", "reply_assertions_match")}


@scorer(
    metrics=[
        accuracy(),
        protocol_metrics(),
        weighted_cost_tau_total(),
        cache_hit_rate_weighted(),
        prefix_diverged_total(),
        efficiency_eta_per_m_tau(),
    ]
)
def tau2_scorer() -> Scorer:
    """Report the episode result, including database, communication and policy checks."""

    async def score(state: TaskState, _target: Target) -> Score:
        meta = state.metadata or {}
        hm = meta.get("harness_metrics") or {}
        score_meta = summarize_for_score_metadata(hm)
        score_meta["device_pss_kb"] = meta.get("device_pss_kb")
        score_meta["domain"] = meta.get("domain")

        details = meta.get("tau2") or {"error": "missing tau2 evaluation"}
        passed = bool(meta.get("tau2_pass"))
        score_meta.update(tau2=details, user_simulator=meta.get("user_simulator"), **_checks(details))
        record_score(meta, score_meta, passed, error="error" in details or bool(details.get("replay_errors")))
        return Score(
            value=CORRECT if passed else INCORRECT,
            answer=state.output.completion,
            explanation=json.dumps(details, ensure_ascii=False),
            metadata=score_meta,
        )

    return score


@task
def tau2_bench(
    suite: str = "airline",
    serial: str | None = None,
    port: int = 8791,
    package: str = BOTHY_PACKAGE,
    profile_id: str | None = None,
    model_name: str | None = None,
    variant: str | None = None,
    max_cost_cny: float | None = 500.0,
    price_profile: str = "deepseek-flash",
    ollama_port: int | None = None,
    artifacts_dir: str | None = None,
    turn_timeout_seconds: float = 360.0,
    user_model: str | None = None,
    max_user_replies: int = 12,
) -> Task:
    """Official sierra-research/tau2-bench (airline=50, retail=114, all=164) on live Bothy."""
    samples = discover_tau2_samples(suite=suite)
    return Task(
        metadata=experiment_metadata(samples, "tau2-bench", suite, profile_id, model_name, variant=variant,
                                     user_simulator=user_model or "deterministic_scenario", max_user_replies=max_user_replies),
        dataset=MemoryDataset(samples=samples, name=f"tau2-{suite}"),
        solver=[
            run_tau2_episode(
                user_model=user_model,
                max_user_replies=max_user_replies,
                serial=serial,
                port=port,
                package=package,
                profile_id=profile_id,
                model_name=model_name,
                variant=variant,
                android_use=False,
                use_playground=False,
                artifacts_dir=artifacts_dir,
                turn_timeout_seconds=turn_timeout_seconds,
                max_cost_cny=max_cost_cny,
                price_profile=price_profile,
                ollama_port=ollama_port,
            ),
        ],
        scorer=tau2_scorer(),
    )
