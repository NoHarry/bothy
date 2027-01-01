#!/usr/bin/env python3
"""Lean stdlib-only code quality gate for Bothy (fail-closed on Git/target errors).

Enforces on workspace/apps/{android,desktop,ios}:
- max_file_lines = 1000 (all scanned files, drift-gated via scripts/quality-baseline.json)
- max_function_lines = 50 (production code only; test files exempt; drift-gated 1-to-1)
- No System.out.println (Kotlin/Java, never grandfathered in baseline)
- No bare println() in production Kotlin (tests and src/schema exempt, never grandfathered)
- No empty catch { } in production Kotlin/Java (tests exempt, never grandfathered)
"""

from __future__ import annotations

import argparse
import fnmatch
import json
import os
import re
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_BASELINE_REL = "scripts/quality-baseline.json"
DEFAULT_BASELINE_PATH = ROOT / DEFAULT_BASELINE_REL

MAX_FILE_LINES = 1000
MAX_FUNCTION_LINES = 50
BASELINE_ELIGIBLE_RULES = {"max_file_lines", "max_function_lines"}

SCAN_ROOTS = (
    "workspace/apps/android",
    "workspace/apps/desktop",
    "workspace/apps/ios",
)

PRUNED_DIRS = {
    ".git",
    ".gradle",
    ".idea",
    ".kotlin",
    ".mypy_cache",
    ".pytest_cache",
    ".ruff_cache",
    ".venv",
    "DerivedData",
    "__pycache__",
    "build",
    "generated",
    "node_modules",
}

EXCLUDE_GLOBS = (
    "**/build/**",
    "**/.gradle/**",
    "**/generated/**",
    "**/gradle/wrapper/**",
    "**/node_modules/**",
    "**/.venv/**",
    "workspace/apps/flutter/**",
    "workspace/bench/**",
    "workspace/apps/android/bothy-protocol/schema/**",
    "workspace/apps/ios/build/**",
    "workspace/apps/ios/Frameworks/**",
)

LANGUAGE_BY_SUFFIX = {
    ".py": "python",
    ".js": "javascript",
    ".jsx": "javascript",
    ".mjs": "javascript",
    ".cjs": "javascript",
    ".ts": "typescript",
    ".tsx": "typescript",
    ".java": "java",
    ".kt": "kotlin",
    ".kts": "kotlin",
    ".swift": "swift",
}

FORBIDDEN_PATTERNS = (
    {
        "pattern": r"System\.out\.println",
        "message": "Use a structured logger or trace event instead of stdout.",
        "languages": {"kotlin", "java"},
        "skip_tests": False,
        "exclude_paths": (),
    },
    {
        "pattern": r"(?<![.\w])println\s*\(",
        "message": "Use a structured logger or trace event instead of println() in production code.",
        "languages": {"kotlin"},
        "skip_tests": True,
        "exclude_paths": ("**/src/schema/**",),
    },
    {
        "pattern": r"\bcatch\s*\([^)]*\)\s*\{\s*\}",
        "message": "Empty catch blocks hide failures; handle, log, or comment why the exception is ignored.",
        "languages": {"kotlin", "java"},
        "skip_tests": True,
        "exclude_paths": (),
    },
)

# Aligned with workspace/apps/android/tools/hardening/AndroidSources.kt
_SRC_SET_RE = re.compile(r"(?:^|/)src/([^/]+)/")
_TEST_SOURCE_SET_RE = re.compile(
    r"^(?:test|androidTest|androidUnitTest|androidHostTest|androidInstrumentedTest|"
    r"commonTest|jvmTest|iosTest|iosArm64Test|iosSimulatorArm64Test|"
    r"screenshotTest|testFixtures|unitTest)(?:$|[A-Z])"
)
_NON_SRC_TEST_DIR_RE = re.compile(r"(?:^|/)(?:tests?)/")
_TEST_FILE_RE = re.compile(
    r"(?:(?:Test|Tests)\.(?:kt|java|swift)|\.test\.(?:js|cjs|mjs|ts|tsx)|(?:^|/)test_[^/]+\.py)$"
)
_SCOPE_TOKEN = re.compile(
    r"\b(?:class|object|interface|enum|extension|struct)\s+(\w+)|[{}()]"
)


class QualityGateError(RuntimeError):
    """Raised when git inspection or explicit target resolution fails."""


def is_test_path(rel_str: str) -> bool:
    """Classify test files; Gradle/KMP src/<sourceSet>/ always takes precedence over filename heuristics."""
    src_match = _SRC_SET_RE.search(rel_str)
    if src_match:
        return bool(_TEST_SOURCE_SET_RE.match(src_match.group(1)))
    return bool(_NON_SRC_TEST_DIR_RE.search(rel_str) or _TEST_FILE_RE.search(rel_str))


def is_excluded(rel_str: str) -> bool:
    return any(fnmatch.fnmatch(rel_str, pat) for pat in EXCLUDE_GLOBS)


def under_scan_roots(rel_str: str) -> bool:
    return any(rel_str == root or rel_str.startswith(root + "/") for root in SCAN_ROOTS)


def iter_all_files(root: Path = ROOT) -> list[tuple[str, str]]:
    """Return list of (posix_rel_path, file_text) for all scanned source files."""
    results: list[tuple[str, str]] = []
    for scan_rel in SCAN_ROOTS:
        scan_dir = root / scan_rel
        if not scan_dir.is_dir():
            continue
        for dirpath, dirnames, filenames in os.walk(scan_dir):
            dirnames[:] = sorted(d for d in dirnames if d not in PRUNED_DIRS)
            base = Path(dirpath)
            for name in sorted(filenames):
                path = base / name
                if path.suffix.lower() not in LANGUAGE_BY_SUFFIX:
                    continue
                rel_str = path.relative_to(root).as_posix()
                if is_excluded(rel_str):
                    continue
                results.append((rel_str, path.read_text(encoding="utf-8", errors="ignore")))
    return results


def iter_staged_files(root: Path = ROOT) -> list[tuple[str, str]]:
    """Return (posix_rel_path, staged_text) for git-staged source files under SCAN_ROOTS; fail closed on Git errors."""
    proc = subprocess.run(
        ["git", "diff", "--cached", "--name-only", "-z", "--diff-filter=ACMR"],
        cwd=root,
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="ignore").strip()
        raise QualityGateError(f"git diff --cached failed (exit {proc.returncode}): {err}")
    raw_paths = [p.decode("utf-8", errors="surrogateescape") for p in proc.stdout.split(b"\0") if p]
    results: list[tuple[str, str]] = []
    for rel_str in sorted(set(raw_paths)):
        rel_str = rel_str.replace("\\", "/")
        suffix = Path(rel_str).suffix.lower()
        if suffix not in LANGUAGE_BY_SUFFIX or not under_scan_roots(rel_str) or is_excluded(rel_str):
            continue
        blob = subprocess.run(
            ["git", "show", f":{rel_str}"],
            cwd=root,
            capture_output=True,
            check=False,
        )
        if blob.returncode != 0:
            err = blob.stderr.decode("utf-8", errors="ignore").strip()
            raise QualityGateError(f"git show :{rel_str} failed (exit {blob.returncode}): {err}")
        results.append((rel_str, blob.stdout.decode("utf-8", errors="ignore")))
    return results


def iter_explicit_files(paths: list[str], root: Path = ROOT) -> list[tuple[str, str]]:
    results: list[tuple[str, str]] = []
    resolved_root = root.resolve()
    missing: list[str] = []
    for raw in paths:
        p = Path(raw)
        full = p if p.is_absolute() else (root / p)
        if not full.is_file():
            missing.append(raw)
            continue
        if full.suffix.lower() not in LANGUAGE_BY_SUFFIX:
            continue
        try:
            rel_str = full.resolve().relative_to(resolved_root).as_posix()
        except ValueError:
            rel_str = full.as_posix()
        if is_excluded(rel_str):
            continue
        results.append((rel_str, full.read_text(encoding="utf-8", errors="ignore")))
    if missing:
        raise QualityGateError(f"Explicit --files target(s) not found: {', '.join(missing)}")
    return results


def sanitize_c_style_code(text: str, suffix: str, keep_comment_markers: bool = False) -> str:
    """Replace string contents with spaces and comments with spaces or /* */, preserving newlines."""
    out: list[str] = []
    i = 0
    n = len(text)
    is_kotlin = suffix in {".kt", ".kts"}
    nested_comments = suffix in {".kt", ".kts", ".swift"}
    interp_braces: list[tuple[str, int]] = []

    def append_preserving_newlines(segment: str) -> None:
        for ch in segment:
            out.append("\n" if ch == "\n" else " ")

    def scan_string(pos: int, delim: str) -> int:
        while pos < n:
            if text.startswith(delim, pos):
                if is_kotlin and delim == '"""':
                    while text.startswith('""""', pos):
                        out.append(" ")
                        pos += 1
                out.append(delim)
                return pos + len(delim)
            if len(delim) == 1 and text[pos] == "\\" and pos + 1 < n:
                append_preserving_newlines(text[pos : pos + 2])
                pos += 2
                continue
            if is_kotlin and delim != "'" and text.startswith("${", pos):
                interp_braces.append((delim, 0))
                out.append("  ")
                return pos + 2
            out.append("\n" if text[pos] == "\n" else " ")
            pos += 1
        return pos

    while i < n:
        ch = text[i]
        if interp_braces and ch == "{":
            interp_braces[-1] = (interp_braces[-1][0], interp_braces[-1][1] + 1)
            out.append(ch)
            i += 1
            continue
        if interp_braces and ch == "}":
            delim, depth = interp_braces[-1]
            if depth > 0:
                interp_braces[-1] = (delim, depth - 1)
                out.append(ch)
                i += 1
                continue
            interp_braces.pop()
            out.append(" ")
            i += 1
            i = scan_string(i, delim)
            continue

        if text[i : i + 2] == "//":
            end = text.find("\n", i)
            if end == -1:
                end = n
            out.append("/* */" if keep_comment_markers else " " * (end - i))
            i = end
            continue

        if text[i : i + 2] == "/*":
            start = i
            depth = 1
            i += 2
            while i < n and depth > 0:
                if nested_comments and text[i : i + 2] == "/*":
                    depth += 1
                    i += 2
                elif text[i : i + 2] == "*/":
                    depth -= 1
                    i += 2
                else:
                    i += 1
            segment = text[start:i]
            if keep_comment_markers:
                out.append("/*")
                for c in segment[2:-2]:
                    out.append("\n" if c == "\n" else " ")
                out.append("*/")
            else:
                append_preserving_newlines(segment)
            continue

        if ch in {'"', "'"}:
            triple = ch == '"' and text.startswith(ch * 3, i)
            delim = ch * 3 if triple else ch
            out.append(delim)
            i = scan_string(i + len(delim), delim)
            continue

        out.append(ch)
        i += 1
    return "".join(out)


def _find_brace_span(clean_lines: list[str], opening: tuple[int, int]) -> int:
    row, col = opening
    depth = 0
    for idx in range(row, len(clean_lines)):
        line = clean_lines[idx][col:] if idx == row else clean_lines[idx]
        for brace in re.finditer(r"[{}]", line):
            depth += 1 if brace[0] == "{" else -1
            if depth == 0:
                return idx + 1
    return len(clean_lines)


def _body_after_parameters(lines: list[str], row: int, col: int, kotlin: bool) -> tuple[int, int] | None:
    depth = 0
    for idx in range(row, min(row + 8, len(lines))):
        start = col if idx == row else 0
        segment = lines[idx][start:]
        if kotlin and idx != row and not depth and re.match(r"\s*(?:\w+\s+)*(?:fun|class|val|var|interface)\s+", segment):
            return None
        for pos, ch in enumerate(segment, start):
            if ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
            elif not depth and (ch == "{" or (kotlin and ch == "=")):
                return idx, pos
            elif not depth and ch in "=;}":
                return None
    return None


def _scan_to_body_start(clean_lines: list[str], start_idx: int, open_paren_col: int, kotlin: bool = False) -> tuple[int, int] | None:
    depth = 0
    for idx in range(start_idx, len(clean_lines)):
        line = clean_lines[idx]
        for col in range(open_paren_col if idx == start_idx else 0, len(line)):
            if line[col] == "(":
                depth += 1
            elif line[col] == ")":
                depth -= 1
                if depth == 0:
                    return _body_after_parameters(clean_lines, idx, col + 1, kotlin)
    return None


def detect_python_functions(lines: list[str]) -> list[tuple[str, int, int]]:
    functions: list[tuple[str, int, int]] = []
    for index, line in enumerate(lines):
        match = re.match(r"^(\s*)(?:async\s+def|def)\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(", line)
        if not match:
            continue
        indent = len(match.group(1))
        end = len(lines)
        for probe in range(index + 1, len(lines)):
            stripped = lines[probe].strip()
            if stripped:
                current_indent = len(lines[probe]) - len(lines[probe].lstrip(" "))
                if current_indent <= indent and not lines[probe].lstrip().startswith("#"):
                    end = probe
                    break
        functions.append((match.group(2), index + 1, end))
    return functions


def _find_kotlin_expr_end(clean_lines: list[str], eq_pos: tuple[int, int]) -> int:
    """Find the end line (1-indexed) of a Kotlin expression-bodied function starting after '='."""
    row, col = eq_pos
    depth = 0
    pending_if = 0
    continued = True
    last_nonempty = row
    for idx in range(row, len(clean_lines)):
        segment = clean_lines[idx][col:] if idx == row else clean_lines[idx]
        stripped = segment.strip()
        if not stripped:
            continue
        if not depth and not continued and not stripped.startswith((".", "?.")):
            break
        for match in re.finditer(r"\b(?:if|else)\b|[(){}\[\];]", segment):
            token = match[0]
            if token in "([{":
                depth += 1
            elif token in ")]}":
                if not depth:
                    return idx + 1 if segment[:match.start()].strip() else last_nonempty + 1
                depth -= 1
            elif not depth:
                if token == ";":
                    return idx + 1
                if token == "if":
                    pending_if += 1
                elif token == "else" and pending_if:
                    pending_if -= 1
        last_nonempty = idx
        # An expression-level if still needs its else, even after a complete then block.
        continued = (
            pending_if > 0
            or stripped.endswith((".", "+", "-", "*", "/", "&&", "||", "?:", "="))
            or bool(re.search(r"\belse$", stripped))
        )
    return last_nonempty + 1


def _scan_kotlin_body_end(clean_lines: list[str], start_idx: int, open_paren_col: int) -> int | None:
    """Dispatch at the first body delimiter, before any braces inside the expression."""
    body = _scan_to_body_start(clean_lines, start_idx, open_paren_col, kotlin=True)
    if body is None:
        return None
    row, col = body
    if clean_lines[row][col] == "=":
        return _find_kotlin_expr_end(clean_lines, (row, col + 1))
    return _find_brace_span(clean_lines, body)


def detect_kotlin_functions(clean_lines: list[str]) -> list[tuple[str, int, int]]:
    functions: list[tuple[str, int, int]] = []
    kotlin_re = re.compile(
        r"^\s*(?:@\w+(?:\([^)]*\))?\s+)*"
        r"(?:(?:public|private|internal|protected|override|inline|suspend|operator|infix|tailrec|open|final|actual|expect|external|synchronized)\s+)*"
        r"fun\s+(?:<[^>]+>\s*)?(?:[\w.<>?]+\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\("
    )
    for idx, line in enumerate(clean_lines):
        match = kotlin_re.match(line)
        if not match:
            continue
        paren_col = line.find("(", match.start(1))
        end_line = _scan_kotlin_body_end(clean_lines, idx, paren_col)
        if end_line is not None:
            functions.append((match.group(1), idx + 1, end_line))
    return functions


def detect_swift_functions(clean_lines: list[str]) -> list[tuple[str, int, int]]:
    functions: list[tuple[str, int, int]] = []
    swift_re = re.compile(
        r"^\s*(?:@\w+(?:\([^)]*\))?\s+)*"
        r"(?:(?:public|private|fileprivate|internal|open|static|class|override|mutating|nonmutating|final|nonisolated|convenience|required)\s+)*"
        r"(?:func\s+([A-Za-z_][A-Za-z0-9_]*)|(init))\s*(?:<[^>]*>)?\s*\("
    )
    for idx, line in enumerate(clean_lines):
        match = swift_re.match(line)
        if not match:
            continue
        name = match.group(1) or match.group(2)
        open_idx = _scan_to_body_start(clean_lines, idx, match.end() - 1)
        if open_idx is not None:
            functions.append((name, idx + 1, _find_brace_span(clean_lines, open_idx)))
    return functions


def detect_brace_functions(clean_lines: list[str], suffix: str) -> list[tuple[str, int, int]]:
    if suffix in {".js", ".jsx", ".mjs", ".cjs", ".ts", ".tsx"}:
        patterns = (
            re.compile(r"^\s*(?:export\s+)?(?:async\s+)?function\s+([A-Za-z_$][\w$]*)\s*\("),
            re.compile(r"^\s*(?:export\s+)?(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*=\s*(?:async\s*)?\([^)]*\)\s*=>\s*\{"),
            re.compile(r"^\s*(?:public|private|protected|static|readonly|async|\s)+[A-Za-z_$][\w$<>\[\],\s]*\s+([A-Za-z_$][\w$]*)\s*\([^;]*\)\s*\{"),
        )
    elif suffix == ".java":
        patterns = (
            re.compile(r"^\s*(?:public|private|protected|static|final|abstract|synchronized|native|\s)+[A-Za-z0-9_<>\[\],\s?]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*\([^;]*\)\s*\{"),
        )
    else:
        return []

    functions: list[tuple[str, int, int]] = []
    for index, line in enumerate(clean_lines, start=1):
        name = None
        for pattern in patterns:
            match = pattern.match(line)
            if match:
                name = match.group(1)
                break
        if not name or "{" not in line:
            continue
        depth = line.count("{") - line.count("}")
        end = index
        while end < len(clean_lines) and depth > 0:
            depth += clean_lines[end].count("{") - clean_lines[end].count("}")
            end += 1
        functions.append((name, index, end))
    return functions


def detect_functions(text: str, suffix: str) -> list[tuple[str, int, int]]:
    if suffix == ".py":
        return detect_python_functions(text.splitlines())
    if suffix in {".kt", ".kts", ".swift"}:
        clean_lines = sanitize_c_style_code(text, suffix, keep_comment_markers=False).splitlines()
        if suffix in {".kt", ".kts"}:
            return detect_kotlin_functions(clean_lines)
        return detect_swift_functions(clean_lines)
    if suffix == ".java":
        clean_lines = sanitize_c_style_code(text, suffix, keep_comment_markers=False).splitlines()
        return detect_brace_functions(clean_lines, suffix)
    return detect_brace_functions(text.splitlines(), suffix)


def function_owners(text: str, suffix: str, functions: list[tuple[str, int, int]]) -> dict[int, str]:
    owners: dict[int, str] = {}
    starts = {start for _, start, _ in functions}
    if suffix == ".py":
        scopes: list[tuple[int, str]] = []
        for number, line in enumerate(text.splitlines(), 1):
            stripped = line.lstrip()
            if not stripped or stripped.startswith("#"):
                continue
            indent = len(line) - len(stripped)
            while scopes and scopes[-1][0] >= indent:
                scopes.pop()
            if number in starts:
                owners[number] = ".".join(name for _, name in scopes)
            declaration = re.match(r"(?:class|(?:async\s+)?def)\s+(\w+)", stripped)
            if declaration:
                scopes.append((indent, declaration[1]))
        return owners

    brace_scopes: list[str] = []
    pending = ""
    parens = 0
    for number, line in enumerate(sanitize_c_style_code(text, suffix).splitlines(), 1):
        if number in starts:
            pending = ""
            parents = [name for name, start, end in functions if start < number <= end]
            if suffix in {".kt", ".kts"}:
                receiver = re.search(r"\bfun\s+(?:<[^>]+>\s*)?([\w.<>?]+)\.\w+\s*\(", line)
                if receiver:
                    parents.append(receiver[1])
            owners[number] = ".".join(filter(None, [*brace_scopes, *parents]))
        for token in _SCOPE_TOKEN.finditer(line):
            if token[1]:
                pending = token[1]
                parens = 0
            elif token[0] in "()":
                if pending:
                    parens += 1 if token[0] == "(" else -1
            elif token[0] == "{":
                brace_scopes.append(pending if not parens else "")
                if not parens:
                    pending = ""
            elif brace_scopes:
                brace_scopes.pop()
    return owners


def line_number(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def collect_violations_for_files(files: list[tuple[str, str]]) -> list[dict[str, object]]:
    violations: list[dict[str, object]] = []
    for rel_str, text in files:
        suffix = Path(rel_str).suffix.lower()
        language = LANGUAGE_BY_SUFFIX[suffix]
        test_file = is_test_path(rel_str)
        lines = text.splitlines()

        if len(lines) > MAX_FILE_LINES:
            violations.append(
                {
                    "file": rel_str,
                    "line": 1,
                    "rule": "max_file_lines",
                    "length": len(lines),
                    "message": f"File length is {len(lines)} lines, above the limit of {MAX_FILE_LINES}.",
                }
            )

        if not test_file:
            functions = detect_functions(text, suffix)
            owners = None
            for name, start, end in functions:
                span = end - start + 1
                if span > MAX_FUNCTION_LINES:
                    if owners is None:
                        owners = function_owners(text, suffix, functions)
                    violations.append(
                        {
                            "file": rel_str,
                            "line": start,
                            "rule": "max_function_lines",
                            "owner": owners[start],
                            "function": name,
                            "length": span,
                            "message": f"Function {name} spans {span} lines, above the limit of {MAX_FUNCTION_LINES}.",
                        }
                    )

        sanitized_text = (
            sanitize_c_style_code(text, suffix, keep_comment_markers=True)
            if suffix != ".py"
            else text
        )
        for rule in FORBIDDEN_PATTERNS:
            if language not in rule["languages"]:
                continue
            if rule["skip_tests"] and test_file:
                continue
            if any(fnmatch.fnmatch(rel_str, pat) for pat in rule["exclude_paths"]):
                continue
            for match in re.finditer(rule["pattern"], sanitized_text, flags=re.MULTILINE):
                violations.append(
                    {
                        "file": rel_str,
                        "line": line_number(sanitized_text, match.start()),
                        "rule": "forbidden_pattern",
                        "message": rule["message"],
                    }
                )
    return violations


def load_baseline(baseline_path: Path, staged: bool = False, root: Path = ROOT) -> tuple[dict[str, object] | None, str | None]:
    if staged:
        try:
            rel_base = baseline_path.absolute().relative_to(root.absolute()).as_posix()
        except ValueError:
            return None, None
        listed = subprocess.run(
            ["git", "ls-files", "--cached", "-z", "--", rel_base],
            cwd=root,
            capture_output=True,
            check=False,
        )
        if listed.returncode != 0:
            err = listed.stderr.decode("utf-8", errors="ignore").strip()
            return None, f"git ls-files --cached failed (exit {listed.returncode}): {err}"
        if not listed.stdout:
            return None, None
        blob = subprocess.run(["git", "show", f":{rel_base}"], cwd=root, capture_output=True, check=False)
        if blob.returncode != 0:
            return None, f"git show :{rel_base} failed (exit {blob.returncode}): {blob.stderr.decode('utf-8', errors='ignore').strip()}"
        raw_text = blob.stdout.decode("utf-8", errors="ignore")
    else:
        if not baseline_path.exists():
            return None, None
        raw_text = baseline_path.read_text(encoding="utf-8")
    try:
        data = json.loads(raw_text)
        if not isinstance(data, dict):
            return None, "baseline JSON must be an object"
        return data, None
    except json.JSONDecodeError as exc:
        return None, f"baseline JSON is invalid: {exc}"


def current_violation_matches(baseline_item: dict[str, object], current: dict[str, object]) -> bool:
    rule = current.get("rule")
    if rule not in BASELINE_ELIGIBLE_RULES:
        return False
    if baseline_item.get("file") != current.get("file"):
        return False
    if baseline_item.get("rule") != rule:
        return False
    if rule == "max_function_lines":
        return (
            bool(baseline_item.get("function"))
            and baseline_item.get("function") == current.get("function")
            and baseline_item.get("owner") == current.get("owner")
        )
    return rule == "max_file_lines"


def match_against_baseline(
    violations: list[dict[str, object]],
    baseline_data: dict[str, object] | None,
    strict: bool,
) -> tuple[list[tuple[dict[str, object], int | None]], set[int]]:
    """Return (emitted_pairs[(violation, grown_from_len)], consumed_baseline_indices).

    - Forbidden patterns are ALWAYS emitted (never grandfathered).
    - Length violations are matched largest-demand-first against the smallest sufficient unused
      baseline cap (1-to-1) so reordering unchanged overloads never triggers false growth failures.
    """
    if strict or not baseline_data or not isinstance(baseline_data.get("violations"), list):
        return [(v, None) for v in violations], set()

    baseline_items: list[dict[str, object]] = [
        item for item in baseline_data["violations"] if isinstance(item, dict)
    ]
    used: set[int] = set()
    emitted_by_pos: dict[int, tuple[dict[str, object], int | None]] = {}

    ordered_indices = sorted(
        range(len(violations)),
        key=lambda i: (
            0 if violations[i]["rule"] in BASELINE_ELIGIBLE_RULES else 1,
            -(int(violations[i].get("length", 0) or 0)),
            i,
        ),
    )

    for orig_idx in ordered_indices:
        violation = violations[orig_idx]
        if violation["rule"] not in BASELINE_ELIGIBLE_RULES:
            emitted_by_pos[orig_idx] = (violation, None)
            continue

        candidates = [
            idx
            for idx, item in enumerate(baseline_items)
            if idx not in used and current_violation_matches(item, violation)
        ]
        if not candidates:
            emitted_by_pos[orig_idx] = (violation, None)
            continue

        current_len = violation.get("length")
        current_line = int(violation.get("line", 1) or 1)
        covering = [
            idx
            for idx in candidates
            if isinstance(baseline_items[idx].get("length"), int)
            and isinstance(current_len, int)
            and current_len <= baseline_items[idx]["length"]
        ]
        if covering:
            # Smallest sufficient cap first, closest line as tiebreaker (optimal 1D matching).
            chosen = min(
                covering,
                key=lambda idx: (
                    int(baseline_items[idx].get("length", 0) or 0),
                    abs(int(baseline_items[idx].get("line", 1) or 1) - current_line),
                ),
            )
            used.add(chosen)
            continue

        # Grew past all remaining caps: report against the largest remaining cap (closest line as tiebreaker).
        chosen = max(
            candidates,
            key=lambda idx: (
                int(baseline_items[idx].get("length", 0) or 0),
                -abs(int(baseline_items[idx].get("line", 1) or 1) - current_line),
            ),
        )
        used.add(chosen)
        base_len = baseline_items[chosen].get("length")
        emitted_by_pos[orig_idx] = (violation, base_len if isinstance(base_len, int) else None)

    emitted = [emitted_by_pos[i] for i in sorted(emitted_by_pos)]
    return emitted, used


def emit_violation(severity: str, violation: dict[str, object], baseline_len: int | None) -> None:
    rule = str(violation["rule"])
    line = int(violation.get("line", 1))
    loc = str(violation["file"]) if rule == "max_file_lines" else f"{violation['file']}:{line}"
    what = str(violation["message"])
    if baseline_len is not None:
        what = f"{what} (grew from baseline {baseline_len} lines)"
    if rule == "max_file_lines":
        fix = "Split the file into smaller modules, or avoid growing an existing baseline file."
    elif rule == "max_function_lines":
        fix = "Extract focused helpers so production functions stay within 50 lines (test files are exempt)."
    else:
        fix = "Replace with structured logging or explicit exception handling."
    print(f"[{severity.upper()}] {loc}")
    print(f"  What: {what}")
    print(f"  Fix:  {fix}")


def write_baseline(violations: list[dict[str, object]], baseline_path: Path) -> int:
    forbidden = [v for v in violations if v["rule"] not in BASELINE_ELIGIBLE_RULES]
    if forbidden:
        print("[ERROR] Refusing to write baseline while forbidden_pattern violations exist:", file=sys.stderr)
        for v in forbidden:
            emit_violation("error", v, None)
        return 1
    payload = {
        "version": "2.0",
        "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "project": "bothy",
        "violations": sorted(
            violations,
            key=lambda item: (
                str(item["file"]),
                str(item["rule"]),
                str(item.get("owner", "")),
                str(item.get("function", "")),
                int(item.get("line", 1)),
            ),
        ),
    }
    baseline_path.parent.mkdir(parents=True, exist_ok=True)
    baseline_path.write_text(json.dumps(payload, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"[OK] Wrote {len(violations)} violations to {baseline_path}")
    return 0


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Bothy code quality gate (drift-gated).")
    parser.add_argument("--severity", choices=("error", "warning"), default="error")
    parser.add_argument("--strict", action="store_true", help="Ignore baseline and report all violations.")
    parser.add_argument("--staged", action="store_true", help="Scan only git-staged source files.")
    parser.add_argument("--files", nargs="+", help="Scan only the given file paths.")
    parser.add_argument("--baseline-init", action="store_true", help="Regenerate baseline JSON from current repo state.")
    parser.add_argument("--baseline-file", default="", help="Override baseline JSON path.")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None, root: Path = ROOT) -> int:
    args = parse_args(argv)
    baseline_path = Path(args.baseline_file) if args.baseline_file else (root / DEFAULT_BASELINE_REL)
    if not baseline_path.is_absolute():
        baseline_path = root / baseline_path

    if args.baseline_init:
        files = iter_all_files(root)
        return write_baseline(collect_violations_for_files(files), baseline_path)

    partial = bool(args.staged or args.files)
    try:
        if args.staged:
            files = iter_staged_files(root)
        elif args.files:
            files = iter_explicit_files(args.files, root)
        else:
            files = iter_all_files(root)
    except QualityGateError as exc:
        print(f"[ERROR] {exc}", file=sys.stderr)
        return 1

    baseline_data = None
    if not args.strict:
        baseline_data, err_msg = load_baseline(baseline_path, staged=args.staged, root=root)
        if err_msg:
            print(f"[ERROR] {baseline_path}: {err_msg}", file=sys.stderr)
            return 1

    current_violations = collect_violations_for_files(files)
    emitted, used = match_against_baseline(current_violations, baseline_data, strict=args.strict)
    for violation, base_len in emitted:
        emit_violation(args.severity, violation, base_len)

    if not partial and not args.strict and baseline_data:
        items = baseline_data.get("violations")
        if isinstance(items, list):
            fixed_count = sum(1 for idx, item in enumerate(items) if isinstance(item, dict) and idx not in used)
            if fixed_count:
                print(
                    f"[INFO] {fixed_count} baseline item(s) are now fixed. "
                    "Run `python3 scripts/lint_quality.py --baseline-init` to ratchet the baseline."
                )

    if emitted:
        return 1
    scope = f"{len(files)} staged file(s)" if args.staged else (f"{len(files)} file(s)" if args.files else f"{len(files)} source files")
    print(f"[OK] Quality gate passed ({scope}).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
