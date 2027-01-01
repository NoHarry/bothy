#!/usr/bin/env python3
"""Public-repo hygiene gate (fail-closed on Git errors).

Checks commits / CI tracked files / outgoing pushes for:
1. Effective git author & committer identity (local/outgoing): NoHarry <noharry@users.noreply.github.com>.
2. Forbidden paths: local.properties, keystores, local denylists/state, commit_log.*, top-level src/tests/app/lib.
3. Generic secrets: common API keys, private key blocks, JWTs (zero blanket path exemptions).
4. Machine-local denylist: reads ignored .bothy-denylist.local or legacy harness/.local/denylist.txt if present.
   Lockfile URLs/packages are still scanned; only narrow cryptographic digests are stripped before denylist matching.
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DENYLIST_CANDIDATES = (
    ROOT / ".bothy-denylist.local",
    ROOT / "harness" / ".local" / "denylist.txt",
)

ALLOWED_EMAIL = "noharry@users.noreply.github.com"
ALLOWED_NAME = "NoHarry"
ZERO_OID = "0" * 40

BINARY_EXTENSIONS = (
    ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".bmp",
    ".wav", ".mp3", ".ogg", ".flac", ".m4a",
    ".onnx", ".gguf", ".bin", ".tflite",
    ".jar", ".tgz", ".gz", ".zip", ".xz", ".7z", ".apk", ".aab",
    ".so", ".dylib", ".dll", ".a", ".o", ".class", ".dex", ".klib",
    ".ttf", ".otf", ".woff", ".woff2", ".pdf",
)

LOCKFILE_SUFFIXES = (".lock", "package-lock.json", "yarn.lock", "pnpm-lock.yaml")
# Strip only cryptographic hashes inside lockfiles without consuming surrounding URL hosts/paths:
#  - hex digests (`sha256:...`),
#  - quote/whitespace-delimited SRI integrity hashes (`"sha512-..."`),
#  - pure 40+ hex content-addressed path segments (`/packages/aa/bb/<60-hex>/`).
DIGEST_TOKEN_RE = re.compile(
    r"\bsha(?:256|384|512):[0-9a-fA-F]{32,}\b"
    r"|(?<=[\"'\s])sha(?:1|256|384|512)-[A-Za-z0-9+/=]{24,}={0,2}(?=[\"'\s,;)\]}]|$)"
    r"|(?<=/)[0-9a-fA-F]{40,}(?=/)"
)

SECRET_PATTERNS = (
    (re.compile(r"sk-[A-Za-z0-9]{16,}"), "OpenAI-style API key"),
    (re.compile(r"AKIA[0-9A-Z]{16}"), "AWS access key id"),
    (re.compile(r"gh[pousr]_[A-Za-z0-9]{20,}"), "GitHub token"),
    (re.compile(r"github_pat_[A-Za-z0-9_]{20,}"), "GitHub fine-grained token"),
    (re.compile(r"AIza[0-9A-Za-z_\-]{30,}"), "Google API key"),
    (re.compile(r"xox[baprs]-[A-Za-z0-9\-]{10,}"), "Slack token"),
    (re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"), "private key block"),
    (re.compile(r"eyJ[A-Za-z0-9_\-]{20,}\.[A-Za-z0-9_\-]{20,}\.[A-Za-z0-9_\-]{10,}"), "JWT"),
)

FORBIDDEN_PATH_PATTERNS = (
    (re.compile(r"(^|/)local\.properties$"), "local.properties carries machine-local keys"),
    (re.compile(r"\.(jks|keystore|p12|pfx)$"), "keystore/certificate bundle with private material"),
    (re.compile(r"(^|/)\.bothy-denylist\.local$"), "local denylist must stay out of git"),
    (re.compile(r"(^|/)harness/\.local(/|$)"), "harness/.local is machine-local runtime state"),
    (re.compile(r"(^|/)harness/trace(/|$)"), "harness/trace is local runtime state"),
    (re.compile(r"(^|/)commit_log\.(csv|xlsx)$"), "commit_log spreadsheets are local artifacts"),
    (re.compile(r"^(src|tests|app|lib)/"), "business code belongs under workspace/, never top-level src/, tests/, app/, or lib/"),
)

_IDENT_RE = re.compile(r"^(.+?)\s+<([^>]+)>\s+\d+\s+[+-]\d{4}$")


class GitCommandError(RuntimeError):
    """Raised when a required Git inspection command exits non-zero."""


def run_git(*args: str, cwd: Path = ROOT) -> str:
    result = subprocess.run(["git", *args], cwd=cwd, capture_output=True, text=True, check=False)
    if result.returncode != 0:
        stderr = (result.stderr or result.stdout).strip()
        raise GitCommandError(f"git {' '.join(args)} failed (exit {result.returncode}): {stderr}")
    return result.stdout


def parse_diff_added_lines(diff_text: str) -> list[tuple[str, int, str]]:
    entries: list[tuple[str, int, str]] = []
    path = ""
    line_no = 0
    in_hunk = False
    for raw in diff_text.split("\n"):
        if raw.startswith("diff --git "):
            path = ""
            in_hunk = False
        elif match := re.match(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@", raw):
            line_no = int(match[1])
            remaining = int(match[2] or 1)
            in_hunk = remaining > 0
        elif in_hunk and raw.startswith(("+", " ")):
            # Even "+++ b/..." may be content until the hunk's new lines are exhausted.
            if raw.startswith("+"):
                entries.append((path, line_no, raw[1:]))
            line_no += 1
            remaining -= 1
            in_hunk = remaining > 0
        elif not in_hunk and raw.startswith("+++ "):
            path = raw[4:].removeprefix("b/")
        elif not in_hunk and raw.startswith("--- "):
            path = ""
    return entries


def staged_paths(cwd: Path = ROOT) -> list[str]:
    output = run_git("diff", "--cached", "--name-only", "-z", "--diff-filter=ACMR", cwd=cwd)
    return [path for path in output.split("\0") if path]


def staged_added_lines(cwd: Path = ROOT) -> list[tuple[str, int, str]]:
    output = run_git("-c", "core.quotePath=false", "diff", "--cached", "--unified=0", "--diff-filter=ACMR", cwd=cwd)
    return parse_diff_added_lines(output)


def tracked_paths(cwd: Path = ROOT) -> list[str]:
    output = run_git("ls-files", "-z", cwd=cwd)
    return [path for path in output.split("\0") if path and (cwd / path).exists()]


def tracked_text_lines(paths: list[str], cwd: Path = ROOT) -> list[tuple[str, int, str]]:
    entries: list[tuple[str, int, str]] = []
    for rel in paths:
        if rel.lower().endswith(BINARY_EXTENSIONS):
            continue
        p = cwd / rel
        if not p.is_file():
            continue
        raw = p.read_bytes()
        if b"\x00" in raw[:4096]:
            continue
        for idx, line in enumerate(raw.decode("utf-8", errors="ignore").splitlines(), 1):
            entries.append((rel, idx, line))
    return entries


def _parse_ident(ident: str) -> tuple[str, str]:
    match = _IDENT_RE.match(ident.strip())
    if not match:
        return ident.strip(), ""
    return match.group(1), match.group(2)


def check_identity(errors: list[str], cwd: Path = ROOT) -> None:
    for var_name, label in (("GIT_AUTHOR_IDENT", "author"), ("GIT_COMMITTER_IDENT", "committer")):
        ident = run_git("var", var_name, cwd=cwd)
        name, email = _parse_ident(ident)
        if name != ALLOWED_NAME or email != ALLOWED_EMAIL:
            errors.append(
                f"Identity gate: effective git {label} is '{name} <{email}>'.\n"
                f"  Fix: ensure {ALLOWED_NAME} <{ALLOWED_EMAIL}> via `git config --local` and unset overriding GIT_{label.upper()}_* env vars."
            )


def _upstream_ref(cwd: Path = ROOT) -> str | None:
    proc = subprocess.run(
        ["git", "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"],
        cwd=cwd,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode == 0 and proc.stdout.strip():
        return proc.stdout.strip()
    return None


def _is_zero_oid(oid: str) -> bool:
    return bool(oid) and set(oid) == {"0"} and len(oid) >= 40


def parse_pre_push_ref_updates(raw_stdin: str) -> list[tuple[str, str, str, str]]:
    """Parse `<local ref> <local oid> <remote ref> <remote oid>` lines supplied by Git's pre-push hook."""
    updates: list[tuple[str, str, str, str]] = []
    for raw in raw_stdin.splitlines():
        stripped = raw.strip()
        if not stripped:
            continue
        parts = stripped.split()
        if len(parts) != 4:
            raise GitCommandError(f"Malformed pre-push ref update line: {raw!r}")
        updates.append((parts[0], parts[1], parts[2], parts[3]))
    return updates


def enumerate_outgoing_commits(
    ref_updates: list[tuple[str, str, str, str]] | None, cwd: Path = ROOT, remote: str = "",
) -> list[str]:
    """Enumerate every individual outgoing commit SHA to inspect."""
    commits: list[str] = []
    seen: set[str] = set()

    def add_commits(rev_args: list[str]) -> None:
        out = run_git("rev-list", *rev_args, cwd=cwd)
        for sha in out.splitlines():
            sha = sha.strip()
            if sha and sha not in seen:
                seen.add(sha)
                commits.append(sha)

    if ref_updates is not None:
        # --remotes takes a glob. Only exclude an unambiguous, configured destination.
        exclusions = []
        if remote and not re.search(r"[*?\[\\]", remote):
            names = run_git("remote", cwd=cwd).splitlines()
            overlap = any(name.startswith(remote + "/") or remote.startswith(name + "/") for name in names)
            if remote in names and not overlap:
                exclusions = ["--not", f"--remotes={remote}"]
        for _local_ref, local_oid, _remote_ref, remote_oid in ref_updates:
            if _is_zero_oid(local_oid):
                continue
            if _is_zero_oid(remote_oid):
                add_commits([local_oid, *exclusions])
            else:
                add_commits([f"{remote_oid}..{local_oid}"])
        return commits

    upstream = _upstream_ref(cwd)
    if upstream:
        add_commits([f"{upstream}..HEAD"])
        return commits

    remotes = run_git("for-each-ref", "--format=%(refname)", "refs/remotes", cwd=cwd).strip()
    if remotes:
        add_commits(["HEAD", "--not", "--remotes"])
    else:
        add_commits(["HEAD"])
    return commits


def collect_outgoing(
    errors: list[str],
    cwd: Path = ROOT,
    ref_updates: list[tuple[str, str, str, str]] | None = None,
    remote: str = "",
) -> tuple[list[str], list[tuple[str, int, str]]]:
    """Inspect EVERY individual outgoing commit (author/committer, paths, added lines) so reverted secrets are caught."""
    commits = enumerate_outgoing_commits(ref_updates, cwd=cwd, remote=remote)
    paths: list[str] = []
    lines: list[tuple[str, int, str]] = []

    for sha in commits:
        meta = run_git("log", "-1", "--format=%an%x1f%ae%x1f%cn%x1f%ce", sha, cwd=cwd).strip()
        an, ae, cn, ce = meta.split("\x1f")
        if an != ALLOWED_NAME or ae != ALLOWED_EMAIL:
            errors.append(f"Outgoing commit {sha[:12]} author is '{an} <{ae}>', expected '{ALLOWED_NAME} <{ALLOWED_EMAIL}>'.")
        if cn != ALLOWED_NAME or ce != ALLOWED_EMAIL:
            errors.append(f"Outgoing commit {sha[:12]} committer is '{cn} <{ce}>', expected '{ALLOWED_NAME} <{ALLOWED_EMAIL}>'.")

        commit_paths = run_git(
            "diff-tree", "--no-commit-id", "--name-only", "-r", "-z", "--root", "-m", "--first-parent", "--diff-filter=ACMR", sha,
            cwd=cwd,
        )
        paths.extend(p for p in commit_paths.split("\0") if p)

        commit_diff = run_git(
            "-c", "core.quotePath=false",
            "diff-tree", "-p", "--no-commit-id", "--root", "-m", "--first-parent", "--unified=0", "--diff-filter=ACMR", sha,
            cwd=cwd,
        )
        for path, line_no, text in parse_diff_added_lines(commit_diff):
            lines.append((f"{sha[:12]}:{path}", line_no, text))

    if ref_updates is None:
        paths.extend(staged_paths(cwd))
        lines.extend(staged_added_lines(cwd))
    return sorted(set(paths)), lines


def check_paths(paths: list[str], errors: list[str]) -> None:
    for path in paths:
        for pattern, reason in FORBIDDEN_PATH_PATTERNS:
            if pattern.search(path):
                errors.append(
                    f"Forbidden path: {path}\n"
                    f"  Why: {reason}.\n"
                    f"  Fix: remove '{path}' from staged/outgoing history and keep it ignored."
                )


def check_secrets(lines: list[tuple[str, int, str]], errors: list[str]) -> None:
    for path, line_no, text in lines:
        for pattern, label in SECRET_PATTERNS:
            if pattern.search(text):
                errors.append(
                    f"Possible {label} at {path}:{line_no}\n"
                    "  Fix: remove the credential, load from an ignored local file, and rotate if real."
                )


def load_denylist() -> list[str]:
    terms: list[str] = []
    seen: set[str] = set()
    for candidate in DENYLIST_CANDIDATES:
        if not candidate.is_file():
            continue
        for raw in candidate.read_text(encoding="utf-8").splitlines():
            term = raw.strip()
            if term and not term.startswith("#") and term.lower() not in seen:
                seen.add(term.lower())
                terms.append(term)
    return terms


def _denylist_scannable_text(path: str, text: str) -> str:
    bare_path = path.split(":", 1)[1] if ":" in path and len(path.split(":", 1)[0]) == 12 else path
    if bare_path.endswith(LOCKFILE_SUFFIXES):
        # Retain URLs, registry hosts, and package names; strip only narrow cryptographic digests.
        return DIGEST_TOKEN_RE.sub("", text)
    return text


def check_denylist(paths: list[str], lines: list[tuple[str, int, str]], errors: list[str]) -> None:
    terms = load_denylist()
    if not terms:
        return
    lowered = [(term, term.lower()) for term in terms]
    for path in paths:
        low_path = path.lower()
        for term, needle in lowered:
            if needle in low_path:
                errors.append(f"Denylisted term '{term}' in path: {path}")
    for path, line_no, text in lines:
        haystack = _denylist_scannable_text(path, text).lower()
        for term, needle in lowered:
            if needle in haystack:
                errors.append(f"Denylisted term '{term}' at {path}:{line_no}")


def main(argv: list[str] | None = None, cwd: Path = ROOT, stdin_text: str | None = None) -> int:
    parser = argparse.ArgumentParser(description="Public-repo hygiene gate.")
    mode_group = parser.add_mutually_exclusive_group()
    mode_group.add_argument("--ci", action="store_true", help="Scan all git-tracked files and skip local author check.")
    mode_group.add_argument("--outgoing", action="store_true", help="Scan every individual outgoing commit and commit identities.")
    parser.add_argument("--pre-push-refs", action="store_true", help="Read Git pre-push ref-update lines from stdin (with --outgoing).")
    parser.add_argument("--remote", default="", help="Destination remote for new pre-push refs.")
    args = parser.parse_args(argv)

    errors: list[str] = []
    try:
        if args.ci:
            paths = tracked_paths(cwd)
            lines = tracked_text_lines(paths, cwd)
            mode = "CI tracked scan"
        elif args.outgoing:
            check_identity(errors, cwd)
            ref_updates = None
            if args.pre_push_refs:
                raw_refs = stdin_text if stdin_text is not None else sys.stdin.read()
                ref_updates = parse_pre_push_ref_updates(raw_refs)
            paths, lines = collect_outgoing(errors, cwd, ref_updates=ref_updates, remote=args.remote)
            mode = "outgoing commits + identity"
        else:
            check_identity(errors, cwd)
            paths = staged_paths(cwd)
            lines = staged_added_lines(cwd)
            mode = "staged + identity"
    except GitCommandError as exc:
        print(f"[FAIL] Public hygiene gate aborted due to Git error:\n  {exc}", file=sys.stderr)
        return 1

    check_paths(paths, errors)
    check_secrets(lines, errors)
    check_denylist(paths, lines, errors)
    if errors:
        print("[FAIL] Public hygiene gate found issues:\n")
        for error in errors:
            print(f"- {error}\n")
        return 1
    print(f"[OK] Public hygiene gate passed ({mode}).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
