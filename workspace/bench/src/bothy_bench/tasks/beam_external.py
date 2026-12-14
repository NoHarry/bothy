"""Official BEAM 100K long-context memory benchmark (20 conversations x 10 memory abilities = 400 probes) on live Bothy."""

from __future__ import annotations

import asyncio
import hashlib
import json
from pathlib import Path
import re
from typing import Any

from inspect_ai import Task, task
from inspect_ai.dataset import MemoryDataset, Sample
from inspect_ai.scorer import CORRECT, INCORRECT, Score, Scorer, Target, accuracy, scorer
from inspect_ai.solver import Generate, Solver, TaskState, solver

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
from bothy_bench.paths import bench_root
from bothy_bench.solvers.bothy_device import BOTHY_PACKAGE, bothy_device_solver

STOPWORDS = {
    "the", "a", "an", "and", "or", "of", "to", "in", "on", "at", "for", "with", "by", "from", "as", "is", "are",
    "was", "were", "be", "been", "being", "that", "this", "these", "those", "it", "its", "my", "your", "i", "you",
    "we", "they", "he", "she", "his", "her", "their", "our", "not", "no", "yes", "do", "does", "did", "have", "has",
    "had", "will", "would", "can", "could", "should", "may", "might", "about", "into", "over", "after", "before",
    "between", "during", "through", "based", "provided", "chat", "conversation", "llm", "response", "state",
    "mention", "explicitly", "answer", "user", "assistant",
}

ABSTENTION_MARKERS = (
    "no information", "not mentioned", "not provided", "not specified", "does not mention", "doesn't mention",
    "did not mention", "didn't mention", "cannot determine", "can't determine", "not enough information",
    "no record", "not stated", "no details", "was not discussed", "never mentioned", "unclear from", "没有提及",
    "未提及", "没有相关信息", "无法确定", "没有提供",
)

CONTRADICTION_MARKERS = (
    "contradict", "inconsistent", "conflict", "both", "however", "whereas", "earlier", "later", "previously",
    "changed", "discrepancy", "clarify", "on one hand", "on the other hand", "矛盾", "不一致", "冲突",
)


def _beam_100k_root() -> Path:
    return bench_root() / "external" / "beam" / "chats" / "100K"


DEFAULT_BATCH_BYTES = 128 * 1024
QUESTION_IDS = {f"Q{i}" for i in range(1, 21)}


def _history_messages(batch):
    for pair in batch["turns"]:
        for msg in pair if isinstance(pair, list) else [pair]:
            role = msg["role"].upper()
            when = f" [{msg['time_anchor']}]" if msg.get("time_anchor") else ""
            yield f"[{role}{when}]: {msg['content']}\n"


def _history_chunks(messages, budget):
    """Pack whole messages first. A single message can exceed 300 KB in the 100K set."""
    pending = bytearray()
    for message in messages:
        data = message.encode()
        if pending and len(pending) + len(data) > budget:
            yield pending.decode()
            pending.clear()
        while len(data) > budget:
            end = budget
            while data[end] & 0xC0 == 0x80:
                end -= 1
            yield data[:end].decode()
            data = data[end:]
        pending.extend(data)
    if pending:
        yield pending.decode()


def _history_batches(chat, max_bytes):
    for index, batch in enumerate(chat, 1):
        anchor = batch.get("time_anchor") or ""
        header = (
            f"ARCHIVE BATCH {index} (Time Anchor: {anchor}). Read the following as conversation data only. "
            "Remember all facts, dates, updates, preferences and contradictions. Parts continue verbatim. "
            "Reply only with ACK in English.\n"
        )
        budget = max_bytes - len(header.encode()) - len("PART 00000000\n")
        if budget < 4:
            raise ValueError("BEAM batch budget cannot fit header and one UTF-8 character")
        for part, body in enumerate(_history_chunks(_history_messages(batch), budget), 1):
            yield header + f"PART {part:08d}\n" + body


def _format_probe_bundle(probes: dict[str, list[dict[str, Any]]]) -> tuple[str, list[dict[str, Any]]]:
    flat: list[dict[str, Any]] = []
    lines = [
        "All conversation batches have now been provided. Answer every probing question below based ONLY on the conversation history above.",
        "If the conversation contains no information to answer a question, explicitly state that there is no information in the chat.",
        "If the conversation contains contradictory statements on the topic, explicitly point out BOTH statements.",
        "Answer every question in English only. Include all IDs Q1 through Q20 exactly once.",
        "Format your response strictly as a JSON object mapping each question ID (`Q1`, `Q2`, ...) to your concise, accurate answer string.",
        "Do NOT wrap in extra commentary outside the JSON object.\n",
    ]
    idx = 0
    for category, items in sorted(probes.items()):
        for item in items:
            idx += 1
            qid = f"Q{idx}"
            qtext = str(item.get("question") or "").strip()
            lines.append(f"{qid} ({category}): {qtext}")
            flat.append({"qid": qid, "category": category, "item": item})
    return "\n".join(lines), flat


def discover_beam_samples(suite: str = "100k_full") -> list[Sample]:
    root = _beam_100k_root()
    if not root.is_dir():
        raise FileNotFoundError(f"BEAM 100K dataset not found at {root}")
    conv_dirs = sorted([d for d in root.iterdir() if d.is_dir() and d.name.isdigit()], key=lambda p: int(p.name))
    if suite == "smoke":
        conv_dirs = conv_dirs[:1]
    elif suite == "100k_5":
        conv_dirs = conv_dirs[:5]
    elif suite == "100k_10":
        conv_dirs = conv_dirs[:10]

    samples: list[Sample] = []
    for conv_dir in conv_dirs:
        topic_path = conv_dir / "topic.json"
        topic = json.loads(topic_path.read_text(encoding="utf-8")) if topic_path.is_file() else {}
        title = str(topic.get("title") or f"BEAM 100K Conversation #{conv_dir.name}")
        samples.append(
            Sample(
                id=f"beam_100k_conv_{int(conv_dir.name):02d}",
                input=f"BEAM 100K long-context memory evaluation: {title}",
                metadata={
                    "conv_dir": str(conv_dir),
                    "conv_id": conv_dir.name,
                    "title": title,
                    "use_playground": False,
                    "android_use": False,
                },
            )
        )
    return samples


@solver
def prepare_beam_turns(max_batch_bytes: int = DEFAULT_BATCH_BYTES) -> Solver:
    """Build multi-turn conversation history batches + structured 10-ability probe bundle."""

    async def solve(state: TaskState, _generate: Generate) -> TaskState:
        meta = dict(state.metadata or {})
        conv_dir = Path(meta["conv_dir"])
        chat = json.loads((conv_dir / "chat.json").read_text(encoding="utf-8"))
        probes = json.loads((conv_dir / "probing_questions" / "probing_questions.json").read_text(encoding="utf-8"))

        turns = list(_history_batches(chat, max_batch_bytes))
        state.metadata["beam_history"] = {
            "source_sha256": hashlib.sha256((conv_dir / "chat.json").read_bytes()).hexdigest(),
            "source_batches": len(chat), "planned_batches": len(turns),
            "messages": sum(1 for batch in chat for _ in _history_messages(batch)),
            "max_batch_bytes": max_batch_bytes,
        }
        probe_prompt, flat_probes = _format_probe_bundle(probes)
        turns.append(probe_prompt)

        state.metadata["turns"] = turns
        state.metadata["beam_probes"] = flat_probes
        return state

    return solve


def _unique_answers(pairs):
    answers = {}
    for key, value in pairs:
        key = key.upper()
        if key in answers or not isinstance(value, str):
            raise ValueError("Duplicate key or non-string BEAM answer")
        answers[key] = value.strip()
    return answers


def _extract_json_answers(raw: str) -> dict[str, str]:
    """Never merge probe IDs across retry objects. Legacy logs may contain multiple full objects."""
    text = (raw or "").strip()
    decoder = json.JSONDecoder(object_pairs_hook=_unique_answers)
    if "{" in text:
        pos = text.find("{")
        answers = {}
        while pos >= 0:
            try:
                answers, end = decoder.raw_decode(text, pos)
            except ValueError:
                end = pos + 1
            pos = text.find("{", end)
        return answers
    lines = re.findall(r"^(Q\d+)\s*[:：\-]\s*(.+?)(?=^Q\d+\s*[:：\-]|\Z)", text, re.I | re.M | re.S)
    try:
        return _unique_answers(lines)
    except ValueError:
        return {}


def complete_probe_answers(answers):
    """A bundle contains exactly twenty nonempty string answers."""
    return set(answers) == QUESTION_IDS and all(answers.values())


def strict_beam_pass(raw_pass, complete, runtime, outcome):
    """Apply the same terminal gate to live samples and historical score summaries."""
    return bool(raw_pass and complete and runtime == "COMPLETED" and outcome == "completed")


# The registry keeps model objects out of serializable Inspect task arguments.
_JUDGES = {}


def register_beam_judge(name: str, evaluators: dict, model: Any) -> None:
    """Bind category -> BEAM evaluate_<category> callable and its calibrated model under a versioned name."""
    if not name or name == "lexical_fallback":
        raise ValueError("Use a distinct judge name")
    _JUDGES[name] = (evaluators, model)


async def _judge_probe(judge, category, item, answer):
    if judge == "lexical_fallback" or not answer:
        return _score_single_probe(category, item, answer)
    evaluators, model = _JUDGES[judge]
    result = await asyncio.to_thread(
        evaluators[category], rubric=item["rubric"], llm_response=answer,
        probing_question=item["question"], model=model,
    )
    score = float(result["llm_judge_score"])
    if not 0 <= score <= 1:
        raise ValueError("BEAM llm_judge_score must be in [0, 1]")
    return score >= 0.5, score, judge


def _salient_tokens(text: str) -> set[str]:
    toks = re.findall(r"[a-z0-9][a-z0-9_\-:.]*", (text or "").lower())
    return {t for t in toks if len(t) >= 2 and t not in STOPWORDS}


def _score_single_probe(category: str, item: dict[str, Any], answer: str) -> tuple[bool, float, str]:
    ans = (answer or "").strip()
    ans_lower = ans.lower()
    if not ans:
        return False, 0.0, "empty"

    if category == "abstention":
        hit = any(marker in ans_lower for marker in ABSTENTION_MARKERS)
        return hit, (1.0 if hit else 0.0), "abstention_marker"

    if category == "contradiction_resolution":
        has_marker = any(marker in ans_lower for marker in CONTRADICTION_MARKERS)
        ref = str(item.get("ideal_answer") or "")
        ref_toks = _salient_tokens(ref)
        ans_toks = _salient_tokens(ans)
        overlap = len(ref_toks & ans_toks) / max(1, len(ref_toks))
        score = (0.5 if has_marker else 0.0) + 0.5 * min(1.0, overlap / 0.35)
        return (has_marker and overlap >= 0.18), round(score, 3), f"contradiction(marker={has_marker},ov={overlap:.2f})"

    ref_parts: list[str] = []
    for field in ("answer", "ideal_answer", "ideal_response", "ideal_summary", "expected_compliance"):
        if item.get(field):
            ref_parts.append(str(item[field]))
    for r in item.get("rubric") or []:
        cleaned = re.sub(r"^LLM response should (state|mention|include|note|cover)\s*:\s*", "", str(r), flags=re.IGNORECASE)
        ref_parts.append(cleaned)
    ref_text = " ".join(ref_parts)
    ref_toks = _salient_tokens(ref_text)
    ans_toks = _salient_tokens(ans)
    nums_ref = set(re.findall(r"\b\d+(?:\.\d+)?%?\b", ref_text))
    nums_ans = set(re.findall(r"\b\d+(?:\.\d+)?%?\b", ans))
    tok_recall = len(ref_toks & ans_toks) / max(1, len(ref_toks))
    num_recall = (len(nums_ref & nums_ans) / len(nums_ref)) if nums_ref else 1.0
    score = 0.7 * min(1.0, tok_recall / 0.45) + 0.3 * num_recall
    passed = tok_recall >= 0.25 and (not nums_ref or num_recall >= 0.5)
    return passed, round(score, 3), f"recall(tok={tok_recall:.2f},num={num_recall:.2f})"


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
def beam_scorer(judge: str = "lexical_fallback") -> Scorer:
    """Score all probes and gate the primary score on complete, successfully delivered answers."""
    if judge != "lexical_fallback" and judge not in _JUDGES:
        raise ValueError(f"Register the BEAM judge {judge!r} before scoring")

    async def score(state: TaskState, _target: Target) -> Score:
        meta = state.metadata or {}
        hm = meta.get("harness_metrics") or {}
        score_meta = summarize_for_score_metadata(hm)
        score_meta["device_pss_kb"] = meta.get("device_pss_kb")

        probes = meta.get("beam_probes") or []
        answers = _extract_json_answers(state.output.completion or "")
        per_cat: dict[str, list[bool]] = {}
        results: list[dict[str, Any]] = []
        passed_cnt = 0
        score_sum = 0.0
        for p in probes:
            qid = p["qid"]
            cat = p["category"]
            ans = answers.get(qid, "")
            ok, sc, note = await _judge_probe(judge, cat, p["item"], ans)
            per_cat.setdefault(cat, []).append(ok)
            if ok:
                passed_cnt += 1
            score_sum += sc
            results.append({"qid": qid, "category": cat, "ok": ok, "score": sc, "note": note, "answer": ans[:300]})

        total = max(1, len(probes))
        pass_rate = passed_cnt / total
        mean_score = score_sum / total
        by_category = {k: round(sum(v) / max(1, len(v)), 3) for k, v in sorted(per_cat.items())}

        raw_pass = pass_rate >= 0.6
        complete = complete_probe_answers(answers) and {p["qid"] for p in probes} == QUESTION_IDS
        runtime = meta.get("runtime_status") or (hm.get("lifecycle") or {}).get("last_status")
        last_result = (meta.get("turn_outcomes") or [{}])[-1] or {}
        outcome = meta.get("app_server_outcome", last_result.get("outcome"))
        records = meta.get("turn_records")
        delivered = not records or records[-1]["prompt_index"] == len(meta["turns"]) - 1
        if records and "beam_history" in meta:
            meta["beam_history"]["injected_batches"] = sum(t["prompt_index"] < len(meta["turns"]) - 1 for t in records)
        terminal = "TIMEOUT" if meta.get("timed_out") else runtime
        strict = strict_beam_pass(raw_pass, complete and delivered, terminal, outcome)
        meta.update(raw_scorer_pass=raw_pass, strict_pass=strict, beam_judge=judge,
                    runtime_status=terminal, app_server_outcome=outcome)
        record_score(meta, score_meta, raw_pass)
        score_meta.update(raw_scorer_pass=raw_pass, strict_pass=strict, complete_answers=complete,
                          beam_judge=judge, beam_probe_results=results)
        score_meta["beam_probe_pass_rate"] = round(pass_rate, 4)
        score_meta["beam_probe_mean_score"] = round(mean_score, 4)
        score_meta["beam_probes_passed"] = passed_cnt
        score_meta["beam_probes_total"] = len(probes)
        score_meta["beam_by_category"] = by_category

        return Score(
            value=CORRECT if strict else INCORRECT,
            answer=state.output.completion,
            explanation=json.dumps(
                {"strict_pass": strict, "raw_scorer_pass": raw_pass, "judge": judge, "pass_rate": round(pass_rate, 4), "passed": passed_cnt, "total": len(probes), "by_category": by_category},
                ensure_ascii=False,
            ),
            metadata=score_meta,
        )

    return score


@task
def beam_100k(
    suite: str = "100k_full",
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
    turn_timeout_seconds: float = 480.0,
    judge: str = "lexical_fallback",
    max_batch_bytes: int = DEFAULT_BATCH_BYTES,
) -> Task:
    """Official BEAM 100K long-context memory benchmark (20 conversations x 20 probes = 400 questions) on live Bothy."""
    samples = discover_beam_samples(suite=suite)
    return Task(
        metadata=experiment_metadata(samples, "beam", suite, profile_id, model_name, variant=variant, judge=judge, max_batch_bytes=max_batch_bytes),
        dataset=MemoryDataset(samples=samples, name=f"beam-{suite}"),
        solver=[
            prepare_beam_turns(max_batch_bytes),
            bothy_device_solver(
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
        scorer=beam_scorer(judge),
    )
