"""Offline checks for the complete public archives, terminal gating and customer authorization."""

import asyncio
import json
from pathlib import Path
from types import SimpleNamespace

import pytest
from inspect_ai.scorer import CORRECT, INCORRECT

from bothy_bench.dashboard.store import _observations, _sample_outcomes
from bothy_bench.environments.tau2_mcp import Tau2McpSession, load_tau2_domain
from bothy_bench.environments.tau2_user import ScenarioUser
from bothy_bench.metrics import sample_metrics
from bothy_bench.tasks import beam_external as beam
from bothy_bench.tasks.tau2_external import _format_user_request


def test_every_beam_archive_is_lossless_including_oversized_messages():
    samples = beam.discover_beam_samples()
    assert len(samples) == 20
    for sample in samples:
        chat = json.loads((Path(sample.metadata["conv_dir"]) / "chat.json").read_text())
        batches = list(beam._history_batches(chat, beam.DEFAULT_BATCH_BYTES))
        assert all(len(batch.encode()) <= beam.DEFAULT_BATCH_BYTES for batch in batches)
        expected = "".join(msg for batch in chat for msg in beam._history_messages(batch))
        assert "".join(batch.split("\n", 2)[2] for batch in batches) == expected
        assert not any("batch truncated" in b for b in batches)
    assert "".join(beam._history_chunks(["🙂" * 9, "xyz"], 7)) == "🙂" * 9 + "xyz"


def _beam_score(status="COMPLETED", count=20, judge="lexical_fallback", outcome="completed"):
    probes = [{"qid": f"Q{i}", "category": "abstention", "item": {"question": "Where?", "rubric": ["absent"]}}
              for i in range(1, 21)]
    answers = {p["qid"]: "No information." for p in probes[:count]}
    state = SimpleNamespace(
        output=SimpleNamespace(completion=json.dumps(answers)),
        metadata={"beam_probes": probes, "runtime_status": status, "app_server_outcome": outcome},
    )
    return asyncio.run(beam.beam_scorer(judge)(state, None))


def test_beam_strict_pass_needs_success_and_all_ids():
    result = _beam_score()
    assert result.value == CORRECT and result.metadata["beam_judge"] == "lexical_fallback"
    for result in [_beam_score("FAILED"), _beam_score("WAITING_FOR_ANSWER"), _beam_score(count=19),
                   _beam_score(outcome="partial"), _beam_score("TIMEOUT")]:
        assert result.value == INCORRECT
        assert result.metadata["raw_scorer_pass"] is True
        assert result.metadata["strict_pass"] is False
    assert beam._extract_json_answers('{"Q1":"old"}\n{"Q2":"new"}') == {"Q2": "new"}
    assert beam._extract_json_answers('{"Q1":"old","q1":"new"}') == {}
    assert beam._extract_json_answers('Q1: line one\nline two\nQ2: next')["Q2"] == "next"


def test_beam_skips_invalid_braces_and_keeps_last_valid_object():
    text = 'Note {from batch 2}: {"Q1": "first"}\n{retry} {"Q2": "last {value}"} {unfinished'
    assert beam._extract_json_answers(text) == {"Q2": "last {value}"}


def test_category_judge_receives_official_arguments(monkeypatch):
    def judge(*, rubric, llm_response, probing_question, model):
        assert (rubric, llm_response, probing_question, model) == (["absent"], "No information.", "Where?", "fake")
        return {"llm_judge_score": 0.75}

    monkeypatch.setattr(beam, "_JUDGES", {})
    beam.register_beam_judge("calibrated-v1", {"abstention": judge}, "fake")
    result = _beam_score(judge="calibrated-v1")
    assert result.metadata["beam_probe_mean_score"] == 0.75
    assert result.metadata["beam_judge"] == "calibrated-v1"


@pytest.mark.parametrize(("preference", "confirmed"), [
    ("I paid more than $500.", True),
    ("I expect a refund of more than $100.", True),
    ("I can pay no more than $100.", False),
    ("I am not willing to pay more than $100.", False),
    ("I can pay up to $100.", False),
])
def test_scenario_user_distinguishes_spending_caps_from_past_prices_and_refunds(preference, confirmed):
    instructions = SimpleNamespace(reason_for_call="I want to change my flight.", task_instructions=preference)
    user = ScenarioUser(SimpleNamespace(instructions=instructions))
    reply = user.reply("Confirm changing reservation M05KNL for $600?")
    assert reply.startswith("Yes") is confirmed


def test_airline_write_requires_scoped_single_use_confirmation():
    ctor, tasks = load_tau2_domain("airline")
    env = ctor()
    assert sum(any(env.tools.tool_mutates_state(a.name) for a in t.evaluation_criteria.actions or [])
               for t in tasks) == 26
    task = tasks[16]
    user = ScenarioUser(task.user_scenario)
    session = Tau2McpSession("airline", task)
    prompt = _format_user_request(user.opening, "airline", session.policy)
    assert "already confirmed" not in prompt
    assert "aarav_garcia_1177" not in prompt
    assert "aarav_garcia_1177" in user.reply("What is your user id?")
    action = task.evaluation_criteria.actions[-1]
    args = action.arguments
    proposal = "Confirm changing M05KNL to economy HAT110 and HAT172 on May 24, refund to original payment?"
    assert not user.reply("Can you confirm?").startswith("Yes")
    for question, reply in [("", ""), (proposal, "No"), (proposal, "Yes, but change the date"),
                            (proposal.replace("M05KNL", "ABC123"), "Yes")]:
        session.customer_reply(question, reply)
        with pytest.raises(ValueError, match="confirmation"):
            session._use_tool(action.name, args)
        assert session.env.get_db_hash() == session.initial_db_hash
    session = Tau2McpSession("airline", task)
    session.customer_reply(proposal, user.reply(proposal))
    session._use_tool(action.name, args)
    passed, details = session.evaluate("The booking has been changed.")
    assert passed and details["db_match"] and details["expects_db_mutation"]
    with pytest.raises(ValueError, match="confirmation"):
        session._use_tool(action.name, args)


def test_airline_unexpected_transfer_is_not_compliant():
    _, tasks = load_tau2_domain("airline")
    session = Tau2McpSession("airline", tasks[0])
    session._use_tool("transfer_to_human_agents", {"summary": "Unrequested transfer"})
    passed, details = session.evaluate("YOU ARE BEING TRANSFERRED TO A HUMAN AGENT. PLEASE HOLD ON.")
    assert not passed and not details["transfer_ok"]
    assert details["db_match"] and not details["expects_db_mutation"]


def test_legacy_dashboard_keeps_unverified_headers_and_timeout_separate(tmp_path):
    raw = {
        "latency": {"wall_seconds": 4, "e2e_tps": 10},
        "tokens": {"output": 20, "input": 200, "cache_read": 50},
        "prefix": {"diverged_count": 1, "first_divergence_pointer": "/tools/21"},
        "lifecycle": {"last_status": "INTERRUPTED"},
    }
    meta = {"turn_outcomes": [{"outcome": "timeout"}], "device_pss_kb": 2048, "harness_metrics": raw,
            "session_id": "test", "metrics_export_path": "missing.json"}
    sample = SimpleNamespace(metadata=meta)
    score = SimpleNamespace(metadata={}, answer="")
    hm = sample_metrics(sample, {}, tmp_path)
    outcomes = _sample_outcomes(sample, score, hm, True)
    summary = _observations([dict(outcomes, metrics=hm, passed=True)])
    assert outcomes["runtime_status"] == "TIMEOUT"
    assert outcomes["logged_runtime_status"] == "INTERRUPTED"
    assert outcomes["scorer_status"] == "PASSED"
    assert outcomes["max_sampled_post_turn_pss_mb"] == 2
    assert hm["latency"]["model_e2e_tps"] == 10 and hm["latency"]["agent_wall_tps"] == 5
    assert summary["uncached_input_per_success"] == 150
    assert summary["header_changed"] == 1 and summary["effective_prefix_rewritten"] is None
    assert "header_changed" not in raw["prefix"]

def test_official_user_simulator_keeps_turn_history_with_mock_generation(monkeypatch):
    from bothy_bench.environments.tau2_user import OfficialUser

    _, tasks = load_tau2_domain("airline")
    from tau2.data_model.message import AssistantMessage
    from tau2.user import user_simulator

    generations = iter(["I want to change my flight.", "Yes.", user_simulator.STOP])
    sizes = []

    def generate(*, messages, **kwargs):
        sizes.append(len(messages))
        return AssistantMessage(role="assistant", content=next(generations))

    monkeypatch.setattr(user_simulator, "generate", generate)
    user = OfficialUser(tasks[16].user_scenario, "offline-fake")
    assert user.opening == "I want to change my flight."
    assert user.reply("Confirm changing M05KNL?") == "Yes."
    assert user.reply("Done.") is None
    assert sizes == [2, 4, 6]


def test_inspect_rates_keep_task_and_db_outcomes_separate():
    from bothy_bench.metrics import protocol_metrics

    def sample(passed, mutation, matched, *, numeric=False):
        val = (1.0 if passed else 0.0) if numeric else (CORRECT if passed else INCORRECT)
        score = SimpleNamespace(value=val,
                                metadata={"expects_db_mutation": mutation, "db_match": matched})
        return SimpleNamespace(score=score)

    results = protocol_metrics()([sample(False, True, True), sample(True, True, True, numeric=True), sample(True, False, True, numeric=True)])
    assert results["db_mutation_pass_rate"] == 0.5
    assert results["db_mutation_passed"] == 1
    assert results["db_mutation_db_matches"] == 2
    assert results["read_only_pass_rate"] == 1


def test_tau2_episode_uses_one_session_for_questions_confirmation_and_scoring(monkeypatch, tmp_path):
    from bothy_bench.tasks import tau2_external

    _, tasks = load_tau2_domain("airline")
    task = tasks[16]
    session = Tau2McpSession("airline", task)
    stopped = []
    monkeypatch.setattr(tau2_external, "Tau2McpSession", lambda domain, task: session)
    monkeypatch.setattr(session, "start", lambda: 12345)
    monkeypatch.setattr(session, "stop", lambda: stopped.append(True))

    def fake_device(*, user_responder, **kwargs):
        async def solve(state, generate):
            assert kwargs["respond_on_completion"]
            records = state.metadata["turn_records"] = [
                {"final_answer": "May I have your user ID?"},
                {"final_answer": "Confirm changing M05KNL to economy HAT110 and HAT172 on May 24?"},
            ]
            assert "aarav_garcia_1177" in await user_responder(state, records[0])
            assert (await user_responder(state, records[1])).startswith("Yes")
            action = task.evaluation_criteria.actions[-1]
            call = session.server._dispatch({"method": "tools/call", "id": 1,
                                             "params": {"name": action.name, "arguments": action.arguments}})
            assert not call["result"].get("isError")
            records.append({"final_answer": "Done."})
            return state

        return solve

    monkeypatch.setattr(tau2_external, "bothy_device_solver", fake_device)
    state = SimpleNamespace(metadata={"domain": "airline", "tau2_task_index": 16},
                            output=SimpleNamespace(completion="Done."))
    solve = tau2_external.run_tau2_episode(None, 2, artifacts_dir=str(tmp_path))
    asyncio.run(solve(state, None))
    result = asyncio.run(tau2_external.tau2_scorer()(state, None))
    assert result.value == CORRECT and stopped == [True]
    assert result.metadata["db_match"] and result.metadata["confirmation_ok"]
    assert result.metadata["expects_db_mutation"]


def test_scenario_user_answers_multi_question_clarifications_instead_of_auto_confirming():
    _, tasks = load_tau2_domain("airline")
    user = ScenarioUser(tasks[8].user_scenario)
    prompt = (
        "I found flight HAT045 (ORD to PHL on May 26). Before booking, please confirm:\n"
        "1. Passenger names and dates of birth?\n"
        "2. Cabin class and seat preference?\n"
        "3. Number of checked bags and travel insurance?\n"
        "4. Which payment method would you like to use?"
    )
    reply = user.reply(prompt)
    assert reply and not reply.startswith("Yes")
    assert "Kevin Smith" in reply
    assert "economy" in reply
    assert "insurance" in reply
    assert "certificate" in reply

    over_budget = user.reply("Please confirm booking HAT045 for Sophia Silva and Kevin Smith in economy for $650?")
    assert over_budget.startswith("No, the price exceeds my limit.")
    assert "drop the second passenger" in over_budget

    concrete = user.reply("Please confirm booking HAT045 for Sophia Silva in economy for $350 using certificate?")
    assert concrete.startswith("Yes")

    # Declarative "what" ("Here's what I found...") must not block a concrete confirmation proposal.
    user2 = ScenarioUser(tasks[8].user_scenario)
    assert user2.reply(
        "Here's what I found: flight HAT271 on May 26, economy, $348 charged to certificate_8045380. "
        "Please reply yes to confirm this booking."
    ).startswith("Yes")


def test_scenario_user_ignores_rejected_upgrade_price_and_handles_chinese_ask():
    from bothy_bench.environments.tau2_user import matches_confirmation

    _, tasks = load_tau2_domain("airline")
    # Task 12: agent explains $1,200 upgrade exceeds $650 limit and proposes $0 free bags only.
    user12 = ScenarioUser(tasks[12].user_scenario)
    assert "chen_lee_6825" in user12.reply("What's your airline user ID?")
    bag_proposal = (
        "Business class is available on both flights, but upgrading Chen Lee and Noah Hernandez would cost $600 each, "
        "or $1,200 total. That exceeds your $650 limit, so I've left both passengers in economy.\n\n"
        "For reservation YAX4DR, I can add two checked bags on HAT235 and HAT298. The fee is $0.\n\n"
        "Should I add the two free bags only? Please reply yes to confirm."
    )
    assert user12.reply(bag_proposal).startswith("Yes")
    # Genuine over-limit proposal must still be rejected.
    assert user12.reply(
        "I can upgrade reservation YAX4DR on HAT235 and HAT298 to business class for $1,200 total. Please reply yes to confirm."
    ).startswith("No, the price exceeds my limit.")

    # Task 8 & 16: Chinese imperative ask without '?' must still answer with user_id and nudge back to English.
    user8 = ScenarioUser(tasks[8].user_scenario)
    reply8 = user8.reply("请先提供您的航空公司用户 ID，以便预订 5 月 26 日从 ORD 到 PHL 的单程航班。", waiting_for_answer=True)
    assert reply8 and "sophia_silva_7557" in reply8 and "English" in reply8

    user16 = ScenarioUser(tasks[16].user_scenario)
    reply16 = user16.reply("请提供你的用户 ID 和 ATL 到 PHL 的预订号。如果不记得预订号，只提供用户 ID 就可以，我来帮你查。", waiting_for_answer=True)
    assert reply16 and "aarav_garcia_1177" in reply16 and "English" in reply16

    # Chinese final confirmations must also match actions, budget rejection, and cabin aliases.
    zh_bag_proposal = (
        "Chen Lee 和 Noah Hernandez 两人两段航班都有商务舱余位，但升舱共需补 1,200 美元，超过您 650 美元的上限，因此保留经济舱。\n\n"
        "请确认是否只为预订 YAX4DR 添加 2 件托运行李（从 0 件增至 2 件），覆盖 HAT235 和 HAT298？这两件免费，不会扣款。如同意这样添加，请回复“Yes”。"
    )
    assert user12.reply(zh_bag_proposal).startswith("Yes")

    zh_book_proposal = (
        "请确认是否接受不指定座位并新建以下订单：2024 年 5 月 26 日，HAT271 单程。"
        "乘客 Sophia Silva 和 Kevin Smith，均为经济舱，无托运行李，不买旅行保险。合计 $348，仅使用 certificate_8045380。"
        "如果同意按以上条件预订，请单独回复“Yes”。"
    )
    user8_done = ScenarioUser(tasks[8].user_scenario)
    assert user8_done.reply(zh_book_proposal).startswith("Yes")
    assert matches_confirmation(
        zh_book_proposal,
        "book_reservation",
        {"user_id": "sophia_silva_7557", "cabin": "economy", "flights": [{"flight_number": "HAT271"}]},
    )


def test_android_world_defers_memory_restart_until_after_eval(monkeypatch):
    from bothy_bench.tasks import android_world_external

    events: list[str] = []

    class FakeClient:
        def call(self, payload):
            cmd = payload["cmd"]
            events.append(f"aw:{cmd}")
            if cmd == "init":
                return {"ok": True, "goal": "Create a timer", "qa": False}
            if cmd == "eval":
                return {"ok": True, "score": 1.0, "passed": True}
            return {"ok": True}

    def fake_solver(**kwargs):
        assert kwargs.get("defer_post_sample_restart") is True

        async def solve(state, _generate):
            events.append("bothy:run")
            state.metadata["needs_post_eval_restart"] = True
            return state

        return solve

    monkeypatch.setattr(android_world_external, "_AW_CLIENT", FakeClient())
    monkeypatch.setattr(android_world_external, "bothy_device_solver", fake_solver)
    monkeypatch.setattr(
        android_world_external,
        "_restart_bothy_preserving_accessibility",
        lambda serial, package: events.append(f"restart:{serial}:{package}"),
    )

    state = SimpleNamespace(
        metadata={"aw_task_name": "ClockTimerEntry", "aw_seed": 30},
        output=SimpleNamespace(completion="Done."),
    )
    solve = android_world_external.run_android_world_episode(serial="emulator-5554")
    asyncio.run(solve(state, None))
    assert events == ["aw:init", "bothy:run", "aw:eval", "restart:emulator-5554:cc.noharry.bothy"]
