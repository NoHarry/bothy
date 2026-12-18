"""Read, cache, and summarize Inspect AI .eval benchmark logs for the dashboard."""

from __future__ import annotations

from collections import Counter
import hashlib
import json
from pathlib import Path
from typing import Any

from inspect_ai.log import read_eval_log
from inspect_ai.scorer import value_to_float

from ..budget import estimate_cost_cny
from ..metrics import aggregate_observations, quality_breakdown, sample_metrics


def _sample_outcomes(sample, score, metrics, passed):
    meta = sample.metadata or {}
    sm = (score.metadata or {}) if score else {}
    last = (meta.get("turn_outcomes") or [{}])[-1] or {}
    outcome = meta.get("app_server_outcome", sm.get("app_server_outcome", last.get("outcome")))
    timeout = meta.get("timed_out") or last.get("outcome") == "timeout"
    raw = (metrics.get("lifecycle") or {}).get("last_status")
    status = meta.get("runtime_status") or sm.get("runtime_status") or raw or "UNKNOWN"
    scored = "PASSED" if passed else "FAILED"
    if not score:
        scored = "ERROR" if sample.error else "NOT_SCORED"
    tau = sm.get("tau2") or meta.get("tau2") or {}
    mutation = tau.get("expects_db_mutation")
    if mutation is None and tau.get("expected_db_hash") and tau.get("initial_db_hash"):
        mutation = tau["expected_db_hash"] != tau["initial_db_hash"]
    pss = sm.get("device_pss_kb") or meta.get("device_pss_kb")
    answer = score.answer if score else meta.get("final_answer")
    raw_pass = sm.get("raw_scorer_pass")
    strict = sm.get("strict_pass")
    if "beam_probe_pass_rate" in sm and strict is None:
        from ..tasks.beam_external import _extract_json_answers, complete_probe_answers, strict_beam_pass

        raw_pass = passed
        complete = complete_probe_answers(_extract_json_answers(str(answer or "")))
        strict = strict_beam_pass(raw_pass, complete, "TIMEOUT" if timeout else status, outcome)
    return {
        "runtime_status": "TIMEOUT" if timeout else status,
        "logged_runtime_status": raw,
        "app_server_outcome": None if outcome == "timeout" else outcome,
        "scorer_status": sm.get("scorer_status") or meta.get("scorer_status") or scored,
        "no_answer": not str(answer or "").strip(),
        "raw_scorer_pass": raw_pass,
        "strict_pass": strict,
        "beam_judge": sm.get("beam_judge") or ("lexical_fallback" if "beam_probe_pass_rate" in sm else None),
        "expects_db_mutation": mutation,
        "db_match": tau.get("db_match"),
        "transfer_ok": tau.get("transfer_ok"),
        "communicate_ok": tau.get("communicate_ok"),
        "confirmation_ok": tau.get("confirmation_ok"),
        "user_interactions": meta.get("user_interactions", []),
        "aw_clock": meta.get("aw_clock"),
        "device_pss_kb": pss,
        "max_sampled_post_turn_pss_mb": meta.get("max_sampled_post_turn_pss_mb",
                                                sm.get("max_sampled_post_turn_pss_mb", pss / 1024 if pss else None)),
        "experiment": meta.get("experiment") or sm.get("experiment"),
        "cumulative_cost_cny": meta.get("cumulative_cost_cny"),
    }


def _observations(samples):
    summary = aggregate_observations(samples)
    for key in ("runtime_status", "app_server_outcome", "scorer_status"):
        summary[key + "_counts"] = dict(Counter(s[key] or "UNKNOWN" for s in samples))
    summary["beam_judges"] = sorted({s["beam_judge"] for s in samples if s["beam_judge"]})
    summary["no_answer_count"] = sum(s["no_answer"] for s in samples)
    summary["prefix_samples_measured"] = sum(
        "effective_prefix_rewritten" in s["metrics"]["prefix"] for s in samples
    )
    summary.update(quality_breakdown(samples))
    return summary


SUITE_CATALOG: list[dict[str, Any]] = [
    {
        "key": "mcpmark_filesystem",
        "inspect_task": "bothy_bench/mcpmark_filesystem",
        "title": "MCPMark Filesystem (40 题 · eval-sys/mcpmark)",
        "target_env": "device",
        "description": "eval-sys/mcpmark 官方 filesystem 全部 10 easy + 30 standard 真题，挂载标准 Filesystem HTTP MCP + 官方 verify.py 终态判分。",
        "slices": [
            {"id": "all", "label": "All 完整 40 题 (10 easy + 30 standard)", "count": 40},
            {"id": "easy", "label": "Easy (10 题)", "count": 10},
            {"id": "standard", "label": "Standard (30 题)", "count": 30},
            {"id": "smoke", "label": "Smoke (1 题)", "count": 1},
        ],
        "uses_api": True,
        "extra_params": {"max_cost_cny": 500.0},
    },
    {
        "key": "tau2_bench",
        "inspect_task": "bothy_bench/tau2_bench",
        "title": "τ²-bench (164 题 · sierra-research/tau2-bench)",
        "target_env": "device",
        "description": "sierra-research/tau2-bench 官方真实业务工具库与数据库终态 Hash 校验（Airline 50 + Retail 114），测工具调用精度与政策遵守。",
        "slices": [
            {"id": "airline", "label": "Airline 完整 50 题", "count": 50},
            {"id": "retail", "label": "Retail 完整 114 题", "count": 114},
            {"id": "all", "label": "Airline + Retail 全量 164 题", "count": 164},
            {"id": "smoke", "label": "Smoke (1 题)", "count": 1},
        ],
        "uses_api": True,
        "extra_params": {"max_cost_cny": 500.0},
    },
    {
        "key": "beam_100k",
        "inspect_task": "bothy_bench/beam_100k",
        "title": "BEAM 100K (20 对话 / 400 探针 · BEAM)",
        "target_env": "device",
        "description": "mohammadtavakoli78/BEAM 官方 100K 长对话与 10 类记忆探针，测试超长上下文、前缀缓存与 Compaction 保真度。",
        "slices": [
            {"id": "100k_full", "label": "100K 完整 20 对话 (400 探针)", "count": 20},
            {"id": "100k_10", "label": "100K 前 10 对话 (200 探针)", "count": 10},
            {"id": "100k_5", "label": "100K 前 5 对话 (100 探针)", "count": 5},
            {"id": "smoke", "label": "Smoke (1 对话)", "count": 1},
        ],
        "uses_api": True,
        "extra_params": {"max_cost_cny": 500.0},
    },
    {
        "key": "android_world",
        "inspect_task": "bothy_bench/android_world",
        "title": "AndroidWorld (116 题 · google-research/android_world)",
        "target_env": "device",
        "description": "google-research/android_world 官方 116 道真实 Android GUI 操控任务（24 个开源 App），由 Bothy agent-kit AndroidUsePlugin 执行 + 官方 is_successful(env) 终态判分。",
        "slices": [
            {"id": "all", "label": "All 完整 116 题", "count": 116},
            {"id": "core30", "label": "Core 均匀抽样 (30 题)", "count": 30},
            {"id": "smoke", "label": "Smoke (1 题)", "count": 1},
        ],
        "uses_api": True,
        "extra_params": {"max_cost_cny": 500.0},
    },
]


CANONICAL_SUITES: list[tuple[str, str, str]] = [
    ("mcpmark_filesystem", "MCPMark", "MCPMark Filesystem (40 题)"),
    ("tau2_bench", "τ²-bench", "τ²-bench Airline (50 题)"),
    ("beam_100k", "BEAM 100K", "BEAM 100K 长记忆 (20 场)"),
    ("android_world", "AndroidWorld", "AndroidWorld GUI (116 题)"),
]

_TAG_SUITE_SUFFIXES = (
    "-redactor-fix-android-world",
    "-redactor-fix-beam-100k",
    "-android-world",
    "-mcpmark-fs",
    "-mcpmark",
    "-tau2-airline",
    "-tau2-retail",
    "-tau2",
    "-beam-100k",
    "-beam",
    "-aw",
)


def _suite_key_for_task(task: str) -> str:
    t = (task or "").replace("bothy_bench/", "")
    if "mcpmark" in t:
        return "mcpmark_filesystem"
    if "tau2" in t:
        return "tau2_bench"
    if "beam" in t:
        return "beam_100k"
    if "android_world" in t:
        return "android_world"
    return t or "other"


def _infer_round_id(tag: str) -> str:
    base = tag or "default"
    for suf in _TAG_SUITE_SUFFIXES:
        if base.endswith(suf) and len(base) > len(suf):
            return base[: -len(suf)]
    return base


def _run_id_for(path: Path, logs_root: Path) -> str:
    rel = path.relative_to(logs_root).as_posix()
    digest = hashlib.sha1(rel.encode("utf-8")).hexdigest()[:10]
    return f"{path.parent.name if path.parent != logs_root else 'run'}-{digest}"


class RunStore:
    """In-memory mtime-keyed cache over Inspect AI .eval logs under logs_dir."""

    def __init__(self, logs_dir: Path) -> None:
        self.logs_dir = logs_dir
        self._cache: dict[Path, tuple[int, dict[str, Any]]] = {}

    def _discover_files(self) -> list[Path]:
        if not self.logs_dir.is_dir():
            return []
        files = [p for p in self.logs_dir.rglob("*.eval") if p.is_file()]
        return sorted(files, key=lambda p: p.stat().st_mtime_ns, reverse=True)

    def _parse_file(self, path: Path) -> dict[str, Any]:
        mtime_ns = path.stat().st_mtime_ns
        cached = self._cache.get(path)
        if cached is not None and cached[0] == mtime_ns:
            return cached[1]

        log = read_eval_log(str(path))
        to_float = value_to_float()
        eval_meta = log.eval
        task_args = dict((eval_meta.task_args if eval_meta and eval_meta.task_args else {}) or {})
        rel = path.relative_to(self.logs_dir).as_posix()
        tag = path.parent.name if path.parent != self.logs_dir else "default"

        samples_out: list[dict[str, Any]] = []
        total_score = 0.0
        passed_count = 0
        total_tau = 0.0
        total_in = 0
        total_cache_read = 0
        total_output = 0
        total_diverged = 0
        total_calls = 0
        total_cny = 0.0
        ttfts: list[int] = []
        pss_values: list[float] = []
        wall_total = 0.0
        total_decode_ms = 0
        total_out_for_tps = 0
        run_model_id: str | None = None
        run_provider: str | None = None
        run_effort: str | None = None

        for sample in log.samples or []:
            score_obj = next(iter((sample.scores or {}).values()), None)
            score_val = float(to_float(score_obj.value)) if score_obj is not None else 0.0
            passed = score_val >= 1.0
            s_meta = (score_obj.metadata if score_obj and score_obj.metadata else {}) or {}
            sample_meta = (sample.metadata or {}) if hasattr(sample, "metadata") else {}
            hm = sample_metrics(sample, s_meta, self.logs_dir.parent)
            outcomes = _sample_outcomes(sample, score_obj, hm, passed)

            tokens = hm.get("tokens") or {}
            prefix = hm.get("prefix") or {}
            latency = hm.get("latency") or {}
            model_info = hm.get("model") or {}
            if model_info.get("model"):
                run_model_id = str(model_info["model"])
            if model_info.get("provider"):
                run_provider = str(model_info["provider"])
            if model_info.get("reasoning_effort"):
                run_effort = str(model_info["reasoning_effort"])

            total_score += score_val
            if passed:
                passed_count += 1
            tau = float(hm.get("weighted_cost_tau") or s_meta.get("weighted_cost_tau") or 0.0)
            inp = int(tokens.get("input") or s_meta.get("input_tokens") or 0)
            cread = int(tokens.get("cache_read") or s_meta.get("cache_read_tokens") or 0)
            out_tok = int(tokens.get("output") or s_meta.get("output_tokens") or 0)
            div = int(prefix.get("effective_prefix_rewritten") or 0)
            mcalls = int(hm.get("model_calls") or s_meta.get("model_calls") or 0)

            total_tau += tau
            total_in += inp
            total_cache_read += cread
            total_output += out_tok
            total_diverged += div
            total_calls += mcalls
            dec_ms = int(latency.get("decode_ms_total") or 0)
            if dec_ms > 0 and out_tok > 0:
                total_decode_ms += dec_ms
                total_out_for_tps += out_tok
            cny = float(
                s_meta.get("estimated_cost_cny")
                if s_meta.get("estimated_cost_cny") is not None
                else hm.get("estimated_cost_cny", estimate_cost_cny(hm))
            )
            total_cny += cny
            if latency.get("ttft_ms_p50") is not None:
                ttfts.append(int(latency["ttft_ms_p50"]))
            if outcomes["max_sampled_post_turn_pss_mb"] is not None:
                pss_values.append(outcomes["max_sampled_post_turn_pss_mb"])
            if latency.get("wall_seconds") is not None:
                wall_total += float(latency["wall_seconds"])

            samples_out.append(
                {
                    "id": str(sample.id),
                    "input": sample.input if isinstance(sample.input, str) else str(sample.input),
                    "answer": (score_obj.answer if score_obj else "") or "",
                    "explanation": (score_obj.explanation if score_obj else "") or "",
                    "passed": passed,
                    "score": score_val,
                    "estimated_cost_cny": round(cny, 4),
                    "model": model_info.get("model"),
                    "reasoning_effort": model_info.get("reasoning_effort"),
                    "decode_tps": latency.get("decode_tps"),
                    "e2e_tps": latency.get("model_e2e_tps"),
                    "checks": s_meta.get("world_checks") or s_meta.get("checks") or [],
                    **outcomes,
                    "model_e2e_tps": latency.get("model_e2e_tps"),
                    "agent_wall_tps": latency.get("agent_wall_tps"),
                    "span_wall_seconds": latency.get("span_wall_seconds"),
                    "task_wall_seconds": latency.get("task_wall_seconds"),
                    "session_id": s_meta.get("session_id") or hm.get("session_id") or s_meta.get("thread_id") or hm.get("thread_id"),
                    "thread_id": s_meta.get("session_id") or hm.get("session_id") or s_meta.get("thread_id") or hm.get("thread_id"),
                    "android_observe_calls": s_meta.get("android_observe_calls"),
                    "android_action_calls": s_meta.get("android_action_calls"),
                    "metrics": hm,
                }
            )

        n = len(samples_out)
        pass_rate = round(total_score / n, 4) if n else 0.0
        cache_hit = round(total_cache_read / total_in, 4) if total_in > 0 else 0.0
        eta = round(total_score / (total_tau / 1_000_000.0), 4) if total_tau > 0 else 0.0
        ttfts_sorted = sorted(ttfts)
        ttft_p50 = ttfts_sorted[len(ttfts_sorted) // 2] if ttfts_sorted else None
        pss_peak_mb = round(max(pss_values), 1) if pss_values else None
        run_decode_tps = round(total_out_for_tps / (total_decode_ms / 1000.0), 1) if total_decode_ms > 0 else None

        created = eval_meta.created if eval_meta and eval_meta.created else ""
        task_name = eval_meta.task if eval_meta and eval_meta.task else path.stem
        planned_tasks = int(eval_meta.dataset.samples) if (eval_meta and eval_meta.dataset and eval_meta.dataset.samples) else n
        is_device = bool(
            task_args.get("serial")
            or task_args.get("target_env") == "device"
            or any(k in task_name for k in ("bothy_full", "bothy_world", "mobile_world", "mcpmark_filesystem", "tau2_bench", "beam_100k", "android_world"))
        )
        record = {
            "id": _run_id_for(path, self.logs_dir),
            "path": str(path),
            "relative_path": rel,
            "tag": tag,
            "task": task_name,
            "suite": str(task_args.get("suite") or ""),
            "target_env": "device" if is_device else "jvm",
            "serial": task_args.get("serial"),
            "status": str(log.status),
            "can_resume": str(log.status) != "success",
            "created": created,
            "mtime": int(path.stat().st_mtime),
            "experiment": next((s["experiment"] for s in samples_out if s["experiment"]),
                               (eval_meta.metadata or {}).get("experiment")),
            "summary": {
                "tasks": n,
                "total_spend_cny": round(max([total_cny] + [s["cumulative_cost_cny"] or 0 for s in samples_out]), 6),
                "planned_tasks": planned_tasks,
                "passed": passed_count,
                "pass_rate": pass_rate,
                "total_weighted_cost_tau": round(total_tau, 2),
                "estimated_cost_cny": round(total_cny, 4),
                "efficiency_eta_per_m_tau": eta,
                "total_input_tokens": total_in,
                "total_cache_read_tokens": total_cache_read,
                "total_output_tokens": total_output,
                "cache_hit_rate": cache_hit,
                "total_prefix_diverged": total_diverged,
                "avg_model_calls": round(total_calls / n, 2) if n else 0.0,
                "ttft_ms_p50": ttft_p50,
                "decode_tps": run_decode_tps,
                "model": run_model_id or task_args.get("model_name") or task_args.get("model"),
                "provider": run_provider or task_args.get("profile_id"),
                "reasoning_effort": run_effort or "unknown",
                "wall_seconds": round(wall_total, 2),
                "pss_peak_mb": pss_peak_mb,
                "max_sampled_post_turn_pss_mb": pss_peak_mb,
                **_observations(samples_out),
            },
            "samples": samples_out,
        }
        self._cache[path] = (mtime_ns, record)
        return record

    def list_runs(self) -> list[dict[str, Any]]:
        out: list[dict[str, Any]] = []
        for path in self._discover_files():
            try:
                rec = self._parse_file(path)
                out.append({k: v for k, v in rec.items() if k != "samples"})
            except Exception:
                continue
        return out

    def _load_round_defs(self) -> list[dict[str, Any]]:
        cfg = self.logs_dir / "rounds.json"
        if cfg.is_file():
            try:
                data = json.loads(cfg.read_text(encoding="utf-8"))
                if isinstance(data.get("rounds"), list):
                    return data["rounds"]
            except Exception:
                pass
        return []

    def list_rounds(self, runs: list[dict[str, Any]] | None = None) -> list[dict[str, Any]]:
        all_runs = runs if runs is not None else self.list_runs()
        defs = self._load_round_defs()

        def match_round(tag: str) -> tuple[str, str, str]:
            best: tuple[int, dict[str, Any]] | None = None
            for d in defs:
                for pref in d.get("match_prefixes") or []:
                    if tag == pref or tag.startswith(pref + "-") or tag.startswith(pref):
                        if best is None or len(pref) > best[0]:
                            best = (len(pref), d)
            if best is not None:
                d = best[1]
                return str(d["id"]), str(d.get("title") or d["id"]), str(d.get("subtitle") or "")
            rid = _infer_round_id(tag)
            return rid, rid, ""

        grouped: dict[str, dict[str, Any]] = {}
        for r in all_runs:
            rid, title, subtitle = match_round(str(r.get("tag") or "default"))
            bucket = grouped.setdefault(
                rid,
                {"id": rid, "title": title, "subtitle": subtitle, "by_suite": {}, "latest_mtime": 0},
            )
            bucket["latest_mtime"] = max(bucket["latest_mtime"], int(r.get("mtime") or 0))
            skey = _suite_key_for_task(str(r.get("task") or ""))
            bucket["by_suite"].setdefault(skey, []).append(r)

        def primary_rank(r: dict[str, Any]) -> tuple[int, int, int, int]:
            s = r.get("summary") or {}
            tasks = int(s.get("tasks") or 0)
            is_ok = 1 if r.get("status") == "success" else 0
            is_active = 1 if r.get("status") == "started" else 0
            return (tasks, is_ok, is_active, int(r.get("mtime") or 0))

        rounds_out: list[dict[str, Any]] = []
        for bucket in sorted(grouped.values(), key=lambda b: b["latest_mtime"], reverse=True):
            by_suite: dict[str, list[dict[str, Any]]] = bucket["by_suite"]
            canonical_keys = [k for k, _, _ in CANONICAL_SUITES]
            extra_keys = [k for k in by_suite.keys() if k not in canonical_keys]
            suite_defs = list(CANONICAL_SUITES) + [(k, k, k) for k in extra_keys]

            suites_out: list[dict[str, Any]] = []
            primary_runs: list[dict[str, Any]] = []
            total_spend_all = 0.0
            for skey, short_name, full_title in suite_defs:
                cand = by_suite.get(skey, [])
                if not cand and skey not in canonical_keys:
                    continue
                ordered = sorted(cand, key=primary_rank, reverse=True)
                primary = ordered[0] if ordered else None
                if primary is not None:
                    primary_runs.append(primary)
                # Within one tag, inspect eval-retry copies completed samples forward, so take max per tag.
                by_tag_spend: dict[str, float] = {}
                for x in ordered:
                    t_name = str(x.get("tag") or "")
                    c_val = float(x["summary"].get("total_spend_cny") or x["summary"].get("estimated_cost_cny") or 0.0)
                    by_tag_spend[t_name] = max(by_tag_spend.get(t_name, 0.0), c_val)
                total_spend_all += sum(by_tag_spend.values())
                suites_out.append(
                    {
                        "suite_key": skey,
                        "short_name": short_name,
                        "title": full_title,
                        "primary_run": primary,
                        "history_runs": ordered,
                    }
                )

            tasks_done = sum(int((r["summary"]).get("tasks") or 0) for r in primary_runs)
            tasks_planned = sum(int((r["summary"]).get("planned_tasks") or (r["summary"]).get("tasks") or 0) for r in primary_runs)
            passed_total = sum(int((r["summary"]).get("passed") or 0) for r in primary_runs)
            total_in = sum(int((r["summary"]).get("total_input_tokens") or 0) for r in primary_runs)
            total_cache = sum(int((r["summary"]).get("total_cache_read_tokens") or 0) for r in primary_runs)
            total_out = sum(int((r["summary"]).get("total_output_tokens") or 0) for r in primary_runs)
            total_div = sum(int((r["summary"]).get("total_prefix_diverged") or 0) for r in primary_runs)
            total_cny = sum(float((r["summary"]).get("estimated_cost_cny") or 0.0) for r in primary_runs)
            wall_s = sum(float((r["summary"]).get("wall_seconds") or 0.0) for r in primary_runs)
            pss_vals = [float(r["summary"]["pss_peak_mb"]) for r in primary_runs if r["summary"].get("pss_peak_mb") is not None]

            dec_w_num = dec_w_den = 0.0
            for r in primary_runs:
                sm = r["summary"]
                ot = float(sm.get("total_output_tokens") or 0)
                if ot > 0 and sm.get("decode_tps"):
                    dec_w_num += ot
                    dec_w_den += ot / float(sm["decode_tps"])

            any_running = any(r.get("status") == "started" for r in primary_runs)
            suites_done = sum(1 for r in primary_runs if r.get("status") == "success")
            suites_present = len(primary_runs)
            round_status = "running" if any_running else ("completed" if suites_present > 0 and suites_done == suites_present else "partial")
            first_model = next((r["summary"].get("model") for r in primary_runs if r["summary"].get("model")), None)
            first_provider = next((r["summary"].get("provider") for r in primary_runs if r["summary"].get("provider")), None)
            first_effort = next((r["summary"].get("reasoning_effort") for r in primary_runs if r["summary"].get("reasoning_effort")), "none")

            primary_samples = [
                sample for run in primary_runs
                for sample in self._cache.get(Path(run["path"]), (0, run))[1].get("samples", [])
            ]

            rounds_out.append(
                {
                    "id": bucket["id"],
                    "title": bucket["title"],
                    "subtitle": bucket["subtitle"],
                    "status": round_status,
                    "latest_mtime": bucket["latest_mtime"],
                    "suites": suites_out,
                    "summary": {
                        "suites_present": suites_present,
                        "suites_done": suites_done,
                        "suites_total": len(CANONICAL_SUITES),
                        "tasks": tasks_done,
                        "planned_tasks": tasks_planned,
                        "passed": passed_total,
                        "pass_rate": round(passed_total / tasks_done, 4) if tasks_done else 0.0,
                        "cache_hit_rate": round(total_cache / total_in, 4) if total_in else 0.0,
                        "total_input_tokens": total_in,
                        "total_cache_read_tokens": total_cache,
                        "total_output_tokens": total_out,
                        "total_prefix_diverged": total_div,
                        "decode_tps": round(dec_w_num / dec_w_den, 1) if dec_w_den > 0 else None,
                        "model": first_model,
                        "provider": first_provider,
                        "reasoning_effort": first_effort,
                        "pss_peak_mb": round(max(pss_vals), 1) if pss_vals else None,
                        "max_sampled_post_turn_pss_mb": round(max(pss_vals), 1) if pss_vals else None,
                        **_observations(primary_samples),
                        "wall_seconds": round(wall_s, 1),
                        "estimated_cost_cny": round(total_cny, 4),
                        "total_spend_cny": round(total_spend_all, 4),
                    },
                }
            )
        return rounds_out

    def get_run(self, run_id: str) -> dict[str, Any] | None:
        for path in self._discover_files():
            try:
                rec = self._parse_file(path)
                if rec["id"] == run_id:
                    return rec
            except Exception:
                continue
        return None
