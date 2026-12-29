"""Unified baseline/candidate artifact parser reading only common SWE-bench-Live run files."""

from __future__ import annotations

from dataclasses import dataclass, field
import json
from pathlib import Path
import re
from typing import Any

from .artifacts import _ALPHA_CACHED, _ALPHA_OUTPUT, _ALPHA_UNCACHED, _DEEPSEEK_CNY_PER_M

_TOOL_HEADER_RE = re.compile(r"^\[Step\s+(\d+)\]\s+TOOL\s+(\S+)\s+\(([^)]+)\)\s*$")
_ALIAS_KEYS_BY_TOOL: dict[str, frozenset[str]] = {
    "exec_command": frozenset({"cmd", "workdir", "yield_time_ms"}),
    "write_stdin": frozenset({"yield_time_ms", "chars"}),
    "apply_patch": frozenset({"input"}),
    "write_file": frozenset({"file_path", "text"}),
    "edit_file": frozenset({"file_path", "old_text", "new_text", "old", "new"}),
    "read_file": frozenset({"file_path", "offset"}),
}
_SCHEMA_ERROR_CODES = frozenset({"SCHEMA_VALIDATION_FAILED", "INVALID_ARGUMENT", "PATCH_SYNTAX_ERROR"})
_EDIT_TOOLS = frozenset({"apply_patch", "edit_file", "write_file"})


@dataclass(frozen=True)
class ParsedToolStep:
    step: int
    tool: str
    status: str
    args_parse_status: str  # ok | structured_truncated | raw_truncated | missing | invalid
    output_parse_status: str  # ok | structured_truncated | raw_truncated | missing | invalid
    used_alias: bool
    is_schema_error: bool
    is_grep_hard_budget_failure: bool
    is_grep_scan_truncated: bool
    output_chars: int
    error_code: str | None = None


@dataclass(frozen=True)
class TaskObservation:
    """Normalized outcome + process + efficiency view for one task, usable across legacy and new runs."""

    instance_id: str
    repo: str
    present: bool
    resolved: bool | None
    evaluation_status: str  # OK | EVAL_TIMEOUT | SKIPPED_EMPTY | NOT_EVALUATED | MISSING
    patch_bytes: int
    duration_sec: float
    tool_calls: int
    model_calls: int
    compaction_calls: int
    loop_notices: int
    completion_challenges: int | None
    budget_low_notices: int | None
    alias_remapped_sdk_calls: int | None
    input_tokens: int
    cached_tokens: int
    output_tokens: int
    cache_hit_rate: float
    weighted_tau: float
    cost_cny: float
    peak_input_tokens: int
    round_input_growth_tokens_proxy_p50: float
    round_input_growth_tokens_proxy_p95: float
    f2p_passed: int
    f2p_total: int
    f2p_missing: int
    f2p_ratio: float | None
    p2p_passed: int
    p2p_failed: int
    p2p_missing: int
    p2p_total: int
    p2p_intact: bool | None
    p2p_failed_ids: tuple[str, ...] = field(default_factory=tuple)
    p2p_missing_ids: tuple[str, ...] = field(default_factory=tuple)
    grep_calls: int = 0
    grep_budget_failures: int = 0
    grep_scan_truncated: int = 0
    alias_arg_calls: int = 0
    schema_error_calls: int = 0
    edit_calls: int = 0
    exec_calls: int = 0
    max_observation_chars: int = 0
    unparseable_tool_outputs: int = 0
    raw_truncated_tool_outputs: int = 0
    structured_truncated_tool_outputs: int = 0


def _try_parse_json_object(raw: str) -> tuple[dict[str, Any] | None, str]:
    text = raw.strip()
    if not text:
        return None, "missing"
    try:
        obj = json.loads(text)
    except json.JSONDecodeError:
        if len(text) >= 8_000 and text.startswith("{") and not text.endswith("}"):
            return None, "raw_truncated"
        return None, "invalid"
    if not isinstance(obj, dict):
        return None, "invalid"
    if obj.get("_truncated") is True:
        return obj, "structured_truncated"
    return obj, "ok"


def parse_trajectory_steps(trajectory_path: Path) -> list[ParsedToolStep]:
    """Parse tool steps from `trajectory.txt` (common artifact across baseline and candidate runs)."""
    if not trajectory_path.is_file():
        return []
    lines = trajectory_path.read_text(encoding="utf-8", errors="replace").splitlines()
    steps: list[ParsedToolStep] = []
    i = 0
    while i < len(lines):
        m = _TOOL_HEADER_RE.match(lines[i])
        if not m:
            i += 1
            continue
        step_no = int(m.group(1))
        tool = m.group(2)
        status = m.group(3)
        i += 1
        args_raw = ""
        if i < len(lines) and lines[i].startswith("ARGS: "):
            args_raw = lines[i][6:]
            i += 1
        out_lines: list[str] = []
        while i < len(lines):
            ln = lines[i]
            if (
                _TOOL_HEADER_RE.match(ln)
                or ln.startswith("--- TURN ")
                or ln.startswith("--- ASSISTANT FINAL RESPONSE ---")
                or ln.startswith("--- EXTRACTED GIT DIFF ---")
                or (ln.startswith("[Step ") and "] FAILED " in ln)
            ):
                break
            out_lines.append(ln)
            i += 1
        out_raw = "\n".join(out_lines).strip()
        args_obj, args_status = _try_parse_json_object(args_raw)
        out_obj, out_status = _try_parse_json_object(out_raw)

        alias_keys = _ALIAS_KEYS_BY_TOOL.get(tool, frozenset())
        used_alias = bool(args_obj and any(k in args_obj for k in alias_keys))
        if not used_alias and args_status != "ok" and alias_keys:
            used_alias = any(f'"{k}":' in args_raw for k in alias_keys)

        err_code = str(out_obj.get("code") or "") if out_obj else ""
        if not err_code and out_raw:
            cm = re.search(r'"code"\s*:\s*"([A-Z0-9_]+)"', out_raw)
            if cm:
                err_code = cm.group(1)

        is_schema_err = err_code in _SCHEMA_ERROR_CODES or status.upper() == "SCHEMA_VALIDATION_FAILED"
        is_grep_hard = tool == "grep" and (
            err_code == "SEARCH_BUDGET_EXCEEDED" or "SEARCH_BUDGET_EXCEEDED" in out_raw
        )
        is_grep_scan_trunc = (
            tool == "grep"
            and out_obj is not None
            and out_obj.get("truncated") is True
            and str(out_obj.get("truncation_reason") or "").upper() == "SCAN_BUDGET"
        )
        orig_chars = int(out_obj.get("originalChars") or len(out_raw)) if out_obj else len(out_raw)
        steps.append(
            ParsedToolStep(
                step=step_no,
                tool=tool,
                status=status,
                args_parse_status=args_status,
                output_parse_status=out_status,
                used_alias=used_alias,
                is_schema_error=is_schema_err,
                is_grep_hard_budget_failure=is_grep_hard,
                is_grep_scan_truncated=is_grep_scan_trunc,
                output_chars=orig_chars,
                error_code=err_code or None,
            )
        )
    return steps


def _percentile(values: list[float], pct: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    idx = (len(ordered) - 1) * pct
    lo = int(idx)
    hi = min(lo + 1, len(ordered) - 1)
    frac = idx - lo
    return ordered[lo] * (1.0 - frac) + ordered[hi] * frac


def _extract_expected_missing(expected: set[str] | None, ok_list: list[str], fail_list: list[str]) -> list[str]:
    if not expected:
        return []
    seen = set(ok_list) | set(fail_list)
    return sorted(expected - seen)


def load_task_observation(
    run_dir: Path,
    instance_id: str,
    *,
    expected_f2p: set[str] | None = None,
    expected_p2p: set[str] | None = None,
) -> TaskObservation:
    """Load unified outcome + process + efficiency metrics for one task from common run files."""
    traj_dir = run_dir / "trajs" / instance_id
    eval_dir = run_dir / "eval_logs" / instance_id
    summary_path = traj_dir / "rollout_summary.json"
    metrics_path = traj_dir / "metrics-export.v1.json"
    trajectory_path = traj_dir / "trajectory.txt"
    report_path = eval_dir / "report.json"

    if not summary_path.is_file():
        return TaskObservation(
            instance_id=instance_id,
            repo="",
            present=False,
            resolved=None,
            evaluation_status="MISSING",
            patch_bytes=0,
            duration_sec=0.0,
            tool_calls=0,
            model_calls=0,
            compaction_calls=0,
            loop_notices=0,
            completion_challenges=None,
            budget_low_notices=None,
            alias_remapped_sdk_calls=None,
            input_tokens=0,
            cached_tokens=0,
            output_tokens=0,
            cache_hit_rate=0.0,
            weighted_tau=0.0,
            cost_cny=0.0,
            peak_input_tokens=0,
            round_input_growth_tokens_proxy_p50=0.0,
            round_input_growth_tokens_proxy_p95=0.0,
            f2p_passed=0,
            f2p_total=len(expected_f2p) if expected_f2p else 0,
            f2p_missing=len(expected_f2p) if expected_f2p else 0,
            f2p_ratio=None,
            p2p_passed=0,
            p2p_failed=0,
            p2p_missing=len(expected_p2p) if expected_p2p else 0,
            p2p_total=len(expected_p2p) if expected_p2p else 0,
            p2p_intact=None,
        )

    summary = json.loads(summary_path.read_text(encoding="utf-8"))
    metrics = json.loads(metrics_path.read_text(encoding="utf-8")) if metrics_path.is_file() else {}
    report = json.loads(report_path.read_text(encoding="utf-8")) if report_path.is_file() else {}
    steps = parse_trajectory_steps(trajectory_path)

    patch_bytes = int(summary.get("patch_bytes") or 0)
    eval_status = str(summary.get("evaluation_status") or "").strip()
    resolved_raw = report.get("resolved") if "resolved" in report else summary.get("resolved")
    if not eval_status:
        if patch_bytes == 0 and not report:
            eval_status = "SKIPPED_EMPTY"
        elif resolved_raw is None:
            eval_status = "MISSING"
        else:
            eval_status = "OK"
    if eval_status in ("EVAL_TIMEOUT", "MISSING", "NOT_EVALUATED"):
        resolved: bool | None = None
    elif eval_status == "SKIPPED_EMPTY":
        resolved = False
    else:
        resolved = bool(resolved_raw) if resolved_raw is not None else None

    inp = int(summary.get("input_tokens") or 0)
    cache = int(summary.get("cached_tokens") or 0)
    out = int(summary.get("output_tokens") or 0)
    uncached = max(inp - cache, 0)
    cache_hit = (cache / inp) if inp > 0 else 0.0
    weighted_tau = _ALPHA_UNCACHED * uncached + _ALPHA_CACHED * cache + _ALPHA_OUTPUT * out
    cost_cny = (
        uncached * _DEEPSEEK_CNY_PER_M["uncached"]
        + cache * _DEEPSEEK_CNY_PER_M["cached"]
        + out * _DEEPSEEK_CNY_PER_M["output"]
    ) / 1_000_000.0

    tokens_obj = metrics.get("tokens") if isinstance(metrics.get("tokens"), dict) else {}
    peak_in = int(tokens_obj.get("peakInputTokens") or 0)
    rounds = metrics.get("rounds") if isinstance(metrics.get("rounds"), list) else []
    deltas: list[float] = []
    prev_in: int | None = None
    for rnd in rounds:
        if not isinstance(rnd, dict):
            continue
        cur_in = int(rnd.get("inputTokens") or 0)
        if cur_in > peak_in:
            peak_in = cur_in
        if prev_in is not None and not rnd.get("compacted") and cur_in >= prev_in:
            deltas.append(float(cur_in - prev_in))
        prev_in = cur_in

    f2p = report.get("FAIL_TO_PASS") if isinstance(report.get("FAIL_TO_PASS"), dict) else {}
    f2p_ok_list = [str(x) for x in (f2p.get("success") or [])]
    f2p_fail_list = [str(x) for x in (f2p.get("failure") or [])]
    f2p_missing_list = _extract_expected_missing(expected_f2p, f2p_ok_list, f2p_fail_list)
    f2p_ok = len(f2p_ok_list)
    f2p_tot = max(len(expected_f2p) if expected_f2p else 0, f2p_ok + len(f2p_fail_list) + len(f2p_missing_list))

    p2p = report.get("PASS_TO_PASS") if isinstance(report.get("PASS_TO_PASS"), dict) else {}
    p2p_ok_list = [str(x) for x in (p2p.get("success") or [])]
    p2p_fail_list = [str(x) for x in (p2p.get("failure") or [])]
    p2p_missing_list = _extract_expected_missing(expected_p2p, p2p_ok_list, p2p_fail_list)
    if not expected_p2p and report and resolved is False and f2p_ok > 0 and not f2p_fail_list and not p2p_fail_list:
        p2p_missing_list = ["<unresolved_missing_expected_tests>"]
    p2p_ok = len(p2p_ok_list)
    p2p_fail = len(p2p_fail_list)
    p2p_missing = len(p2p_missing_list)
    p2p_tot = max(len(expected_p2p) if expected_p2p else 0, p2p_ok + p2p_fail + p2p_missing)
    p2p_intact = (p2p_fail == 0 and p2p_missing == 0) if (p2p_tot > 0 or p2p_missing > 0) else None

    forensics = metrics.get("forensics") if isinstance(metrics.get("forensics"), dict) else {}
    tools_obj = metrics.get("tools") if isinstance(metrics.get("tools"), dict) else {}
    comp_challenges = metrics.get("completionChallenges", forensics.get("completionChallenges"))
    budget_low = metrics.get("budgetLowNotices", forensics.get("budgetLowNotices"))
    alias_sdk = tools_obj.get("aliasRemapped", forensics.get("aliasRemapped"))

    return TaskObservation(
        instance_id=instance_id,
        repo=str(summary.get("repo") or ""),
        present=True,
        resolved=resolved,
        evaluation_status=eval_status,
        patch_bytes=patch_bytes,
        duration_sec=float(summary.get("duration_sec") or 0.0),
        tool_calls=int(summary.get("tool_calls") or len(steps)),
        model_calls=int(metrics.get("modelCalls") or len(rounds)),
        compaction_calls=int(metrics.get("compactionCalls") or 0),
        loop_notices=int(metrics.get("loopNotices") or 0),
        completion_challenges=int(comp_challenges) if comp_challenges is not None else None,
        budget_low_notices=int(budget_low) if budget_low is not None else None,
        alias_remapped_sdk_calls=int(alias_sdk) if alias_sdk is not None else None,
        input_tokens=inp,
        cached_tokens=cache,
        output_tokens=out,
        cache_hit_rate=cache_hit,
        weighted_tau=weighted_tau,
        cost_cny=cost_cny,
        peak_input_tokens=peak_in,
        round_input_growth_tokens_proxy_p50=_percentile(deltas, 0.50),
        round_input_growth_tokens_proxy_p95=_percentile(deltas, 0.95),
        f2p_passed=f2p_ok,
        f2p_total=f2p_tot,
        f2p_missing=len(f2p_missing_list),
        f2p_ratio=(f2p_ok / f2p_tot) if f2p_tot > 0 else (1.0 if resolved is True else (0.0 if eval_status == "SKIPPED_EMPTY" else None)),
        p2p_passed=p2p_ok,
        p2p_failed=p2p_fail,
        p2p_missing=p2p_missing,
        p2p_total=p2p_tot,
        p2p_intact=p2p_intact,
        p2p_failed_ids=tuple(sorted(p2p_fail_list)),
        p2p_missing_ids=tuple(sorted(p2p_missing_list)),
        grep_calls=sum(1 for s in steps if s.tool == "grep"),
        grep_budget_failures=sum(1 for s in steps if s.is_grep_hard_budget_failure),
        grep_scan_truncated=sum(1 for s in steps if s.is_grep_scan_truncated),
        alias_arg_calls=sum(1 for s in steps if s.used_alias),
        schema_error_calls=sum(1 for s in steps if s.is_schema_error),
        edit_calls=sum(1 for s in steps if s.tool in _EDIT_TOOLS),
        exec_calls=sum(1 for s in steps if s.tool == "exec_command"),
        max_observation_chars=max((s.output_chars for s in steps), default=0),
        unparseable_tool_outputs=sum(1 for s in steps if s.output_parse_status in ("raw_truncated", "invalid")),
        raw_truncated_tool_outputs=sum(1 for s in steps if s.output_parse_status == "raw_truncated"),
        structured_truncated_tool_outputs=sum(1 for s in steps if s.output_parse_status == "structured_truncated"),
    )
