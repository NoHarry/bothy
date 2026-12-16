# pyright: reportUnknownMemberType=false
"""Regression checks for hardened hygiene, sync, entrypoint, and quality gates."""

import io
import os
import subprocess
import sys
from contextlib import redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase, main

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import lint_agent_entrypoints
import lint_public_hygiene
import lint_quality
import validate_harness_sync

GIT_REPO_ENV_VARS = {
    "GIT_DIR",
    "GIT_INDEX_FILE",
    "GIT_WORK_TREE",
    "GIT_COMMON_DIR",
    "GIT_OBJECT_DIRECTORY",
    "GIT_ALTERNATE_OBJECT_DIRECTORIES",
    "GIT_PREFIX",
    "GIT_SUPER_PREFIX",
}


def clean_git_env() -> dict[str, str]:
    return {k: v for k, v in os.environ.items() if k not in GIT_REPO_ENV_VARS}


def run_git(cwd: Path, *args: str) -> None:
    res = subprocess.run(
        ["git", *args],
        cwd=cwd,
        env=clean_git_env(),
        capture_output=True,
        text=True,
        check=False,
    )
    if res.returncode != 0:
        raise AssertionError(f"git {args} failed: {res.stdout}\n{res.stderr}")


def write(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


class HardenedGateTests(TestCase):
    def test_public_hygiene_blocks_commit_log_and_root_code_dirs(self):
        errors: list[str] = []
        lint_public_hygiene.check_paths(
            [
                "commit_log.csv",
                "docs/commit_log.xlsx",
                "src/Main.kt",
                "tests/MainTest.kt",
                "app/Main.kt",
                "lib/main.dart",
                "workspace/apps/flutter/lib/main.dart",
                "workspace/apps/android/bothy-app/src/main/App.kt",
            ],
            errors,
        )
        self.assertEqual(len(errors), 6)
        joined = "\n".join(errors)
        self.assertIn("commit_log.csv", joined)
        self.assertIn("docs/commit_log.xlsx", joined)
        self.assertIn("src/Main.kt", joined)
        self.assertIn("lib/main.dart", joined)
        self.assertNotIn("workspace/apps/flutter/lib/main.dart", joined)

    def test_public_hygiene_staged_paths_catches_non_ascii_paths(self):
        with TemporaryDirectory() as temp_dir:
            repo = Path(temp_dir)
            run_git(repo, "init")
            run_git(repo, "config", "core.quotePath", "true")
            write(repo / "src" / "中.kt", "class A\n")
            write(repo / "docs" / "中" / "commit_log.csv", "a,b\n")
            run_git(repo, "add", "src/中.kt", "docs/中/commit_log.csv")
            old_root = lint_public_hygiene.ROOT
            old_env = {k: os.environ.get(k) for k in GIT_REPO_ENV_VARS}
            lint_public_hygiene.ROOT = repo
            for k in GIT_REPO_ENV_VARS:
                os.environ.pop(k, None)
            try:
                paths = lint_public_hygiene.staged_paths()
                errors: list[str] = []
                lint_public_hygiene.check_paths(paths, errors)
            finally:
                lint_public_hygiene.ROOT = old_root
                for k, v in old_env.items():
                    if v is not None:
                        os.environ[k] = v

        self.assertIn("src/中.kt", paths)
        self.assertIn("docs/中/commit_log.csv", paths)
        self.assertEqual(len(errors), 2)

    def test_harness_sync_triggers_on_workspace_and_recognizes_app_agents(self):
        self.assertTrue(
            validate_harness_sync.is_trigger(
                "workspace/apps/android/bothy-server/src/main/Foo.kt"
            )
        )
        self.assertTrue(
            validate_harness_sync.is_trigger("workspace/apps/flutter/lib/main.dart")
        )
        self.assertTrue(
            validate_harness_sync.is_sync_artifact("workspace/apps/android/AGENTS.md")
        )
        self.assertTrue(
            validate_harness_sync.is_sync_artifact("workspace/apps/flutter/AGENTS.md")
        )

    def test_harness_sync_staged_mode_ignores_unstaged_and_prior_commits(self):
        with TemporaryDirectory() as temp_dir:
            repo = Path(temp_dir)
            run_git(repo, "init")
            run_git(repo, "config", "user.name", "Test")
            run_git(repo, "config", "user.email", "test@example.invalid")
            write(repo / "AGENTS.md", "# Map\n")
            write(repo / "README.md", "# Readme\n")
            run_git(repo, "add", "AGENTS.md", "README.md")
            run_git(repo, "commit", "-m", "init")
            # Unstaged README edit + staged code edit: --staged must FAIL!
            write(repo / "README.md", "# Readme updated unstaged\n")
            write(repo / "workspace/apps/android/Foo.kt", "class Foo\n")
            run_git(repo, "add", "workspace/apps/android/Foo.kt")

            old_root = validate_harness_sync.ROOT
            old_env = {k: os.environ.get(k) for k in GIT_REPO_ENV_VARS}
            validate_harness_sync.ROOT = repo
            for k in GIT_REPO_ENV_VARS:
                os.environ.pop(k, None)
            try:
                buf_fail = io.StringIO()
                with redirect_stdout(buf_fail):
                    code_fail = validate_harness_sync.main(["--staged"])
                write(repo / "workspace/apps/android/AGENTS.md", "# Android\n")
                run_git(repo, "add", "workspace/apps/android/AGENTS.md")
                buf_ok = io.StringIO()
                with redirect_stdout(buf_ok):
                    code_ok = validate_harness_sync.main(["--staged"])
            finally:
                validate_harness_sync.ROOT = old_root
                for k, v in old_env.items():
                    if v is not None:
                        os.environ[k] = v

        self.assertEqual(code_fail, 1)
        self.assertEqual(code_ok, 0)

    def test_root_agents_line_cap_enforced_in_target_mode(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            write(root / "harness.yaml", 'harness_runtime:\n  repo_role: "target"\n')
            write(root / "AGENTS.md", "\n".join(f"line {i}" for i in range(125)) + "\n")
            old_root = lint_agent_entrypoints.ROOT
            lint_agent_entrypoints.ROOT = root
            try:
                buf = io.StringIO()
                with redirect_stdout(buf):
                    code = lint_agent_entrypoints.lint_root_agents_size()
            finally:
                lint_agent_entrypoints.ROOT = old_root
        self.assertEqual(code, 1)
        self.assertIn("<= 120 lines", buf.getvalue())

    def test_lint_quality_detects_dart_swift_kotlin_long_functions_and_sanitizes_patterns(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            old_root = lint_quality.ROOT
            lint_quality.ROOT = root
            try:
                body = "\n".join(f"    val x{i} = {i}" for i in range(55))
                write(
                    root / "workspace/apps/flutter/lib/long_fn.dart",
                    "class Store {\n  Future<void> longDart() async {\n"
                    + "\n".join(f"    final a{i} = {i};" for i in range(55))
                    + "\n  }\n}\n",
                )
                write(
                    root / "workspace/apps/flutter/ios/Runner/LongSwift.swift",
                    "final class Host {\n  public func longSwift() throws {\n"
                    + "\n".join(f"    let b{i} = {i}" for i in range(55))
                    + "\n  }\n}\n",
                )
                write(
                    root / "workspace/apps/android/bothy-server/src/main/Patterns.kt",
                    "\n".join(
                        [
                            "override suspend fun longKt(",
                            "    x: Int,",
                            ") {",
                            body,
                            "}",
                            "fun checks() {",
                            "    // println(1)",
                            '    val s = "println(2) try{}catch(e){}"',
                            '    val interp = "${println(3)}"',
                            "    try { work() } catch (_: Exception) {}",
                            "    try { work() } catch (_: Exception) { /* documented */ }",
                            "}",
                        ]
                    )
                    + "\n",
                )
                write(
                    root / "workspace/apps/android/bothy-protocol/src/schema/Tool.kt",
                    'fun main() {\n    println("ok in schema cli")\n}\n',
                )
                config = {
                    "platforms": {
                        "android": {"path": "workspace/apps/android"},
                        "flutter": {"path": "workspace/apps/flutter"},
                    },
                    "architecture": {"layers": []},
                }
                quality = {
                    "max_file_lines": 1000,
                    "max_function_lines": 50,
                    "forbidden_patterns": [
                        {
                            "pattern": r"(?<![.\w])println\s*\(",
                            "message": "No println in prod",
                            "languages": ["kotlin"],
                            "exclude_paths": ["**/src/schema/**"],
                        },
                        {
                            "pattern": r"\bcatch\s*\([^)]*\)\s*\{\s*\}",
                            "message": "No empty catch",
                            "languages": ["kotlin", "java", "dart"],
                        },
                    ],
                }
                violations = lint_quality.collect_violations(config, quality)
            finally:
                lint_quality.ROOT = old_root

        by_file_rule = [(v["file"], v["rule"], v["message"]) for v in violations]
        self.assertTrue(any(f.endswith("long_fn.dart") and r == "max_function_lines" for f, r, _ in by_file_rule))
        self.assertTrue(any(f.endswith("LongSwift.swift") and r == "max_function_lines" for f, r, _ in by_file_rule))
        self.assertTrue(any(f.endswith("Patterns.kt") and r == "max_function_lines" for f, r, _ in by_file_rule))
        pattern_hits = [m for f, r, m in by_file_rule if f.endswith("Patterns.kt") and r == "forbidden_pattern"]
        self.assertEqual(sorted(pattern_hits), ["No empty catch", "No println in prod"])
        self.assertNotIn("Tool.kt", "\n".join(v["file"] for v in violations))


if __name__ == "__main__":
    main()
