# pyright: reportUnknownParameterType=false, reportMissingParameterType=false, reportUnknownVariableType=false, reportUnknownArgumentType=false, reportAny=false
"""Check that implementation changes keep harness context in sync."""

import argparse
import subprocess
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]

TRIGGER_PREFIXES = {
    ".agent-harness/",
    ".agents/skills/",
    ".claude/skills/",
    ".opencode/skills/",
    "app/",
    "cmd/",
    "config/",
    "control/",
    "data/",
    "domain/",
    "gradle/",
    "lib/",
    "packages/",
    "protocol/",
    "scripts/",
    "server/",
    "src/",
    "test/",
    "tests/",
    "workspace/",
    "WORKFLOW.md",
}

TRIGGER_FILES = {
    "build.gradle",
    "build.gradle.kts",
    "CLAUDE.md",
    "Cargo.toml",
    "go.mod",
    "gradle.properties",
    "gradlew",
    "gradlew.bat",
    "Makefile",
    "package.json",
    "pnpm-workspace.yaml",
    "pom.xml",
    "pyproject.toml",
    "settings.gradle",
    "settings.gradle.kts",
    "WORKFLOW.md",
}

SYNC_PREFIXES = {
    ".githooks/",
    ".review/rules/",
    "doc/features/",
    "docs/",
    "harness/docs/",
    "harness/evals/",
    "harness/memory/",
    "harness/trace/",
    "templates/",
}

SYNC_FILES = {
    ".gitignore",
    "AGENTS.md",
    "BLACKBOARD.md",
    "CLAUDE.md",
    "CONSTRAINTS.md",
    "README.md",
    "harness/VERSION",
    "harness.example.yaml",
    "harness.yaml",
    "workspace/apps/android/AGENTS.md",
    "workspace/apps/flutter/AGENTS.md",
    "WORKFLOW.md",
}

IGNORED_SYNC_FILES = {"commit_log.csv"}
IGNORED_SYNC_PREFIXES = {"harness/.local/"}


def run_git(args, check=False):
    result = subprocess.run(
        ["git", *args],
        cwd=ROOT,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    if check and result.returncode != 0:
        detail = result.stderr.strip() or result.stdout.strip()
        raise RuntimeError(f"git {' '.join(args)} exited with {result.returncode}: {detail}")
    return result


def normalize(path_text):
    return path_text.replace("\\", "/").strip()


def parse_args(argv=None):
    parser = argparse.ArgumentParser(
        description="Check that implementation changes keep harness context in sync."
    )
    _ = parser.add_argument(
        "--staged",
        action="store_true",
        help="Check only staged files (recommended for git pre-commit hooks).",
    )
    return parser.parse_args(argv)


def changed_files(staged_only=False):
    if run_git(["rev-parse", "--is-inside-work-tree"]).returncode != 0:
        print("[WARN] Not inside a git repository; harness sync check skipped.")
        return set()

    staged = run_git(["diff", "--cached", "--name-only", "-z"], check=True)
    files = {normalize(item) for item in staged.stdout.split("\0") if item}
    if staged_only:
        return files

    commands = [
        ["diff", "--name-only", "-z"],
        ["ls-files", "--others", "--exclude-standard", "-z"],
    ]
    upstream = run_git(["rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}"])
    if upstream.returncode == 0 and upstream.stdout.strip():
        commands.append(["diff", "--name-only", "-z", f"{upstream.stdout.strip()}...HEAD"])

    for command in commands:
        result = run_git(command)
        if result.returncode != 0:
            continue
        files.update(normalize(item) for item in result.stdout.split("\0") if item)
    return files


def is_trigger(path_text):
    path = normalize(path_text)
    if not path or path in IGNORED_SYNC_FILES or any(
        path.startswith(prefix) for prefix in IGNORED_SYNC_PREFIXES
    ):
        return False
    return path in TRIGGER_FILES or Path(path).name in TRIGGER_FILES or any(
        path.startswith(prefix) for prefix in TRIGGER_PREFIXES
    )


def is_sync_artifact(path_text):
    path = normalize(path_text)
    if not path or path in IGNORED_SYNC_FILES or any(
        path.startswith(prefix) for prefix in IGNORED_SYNC_PREFIXES
    ):
        return False
    return path in SYNC_FILES or any(path.startswith(prefix) for prefix in SYNC_PREFIXES)


def main(argv=None):
    args = parse_args(argv)
    try:
        files = changed_files(staged_only=args.staged)
    except (RuntimeError, OSError) as error:
        print(f"[FAIL] {error}")
        return 1
    if not files:
        print("[OK] No changed files to check for harness sync.")
        return 0

    triggers = sorted(path for path in files if is_trigger(path))
    sync_artifacts = sorted(path for path in files if is_sync_artifact(path))

    if not triggers:
        print("[OK] No implementation or workflow changes requiring harness sync.")
        return 0
    if sync_artifacts:
        print("[OK] Harness sync artifacts updated for implementation/workflow changes.")
        print("Triggers:")
        for path in triggers:
            print(f"  - {path}")
        print("Sync artifacts:")
        for path in sync_artifacts:
            print(f"  - {path}")
        return 0

    print("[FAIL] Implementation/workflow changes have no harness context update.")
    print("Changed files that require sync:")
    for path in triggers:
        print(f"  - {path}")
    print("Update at least one applicable harness artifact before commit:")
    print("  - AGENTS.md / CONSTRAINTS.md / README.md / workspace/apps/*/AGENTS.md")
    print("  - WORKFLOW.md")
    print("  - harness.yaml or harness.example.yaml")
    print("  - .review/rules/")
    print("  - doc/features/ or docs/")
    print("  - harness/docs/, harness/memory/, harness/trace/, templates/")
    print("Note: legacy commit_log.csv is not sync evidence and should not be generated by commit-review.")
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
