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
from unittest.mock import patch

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import lint_agent_entrypoints
import lint_public_hygiene
import lint_quality
import validate_harness_sync


def clean_git_env() -> dict[str, str]:
    return {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}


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
    def test_fixture_config_writes_stay_in_temporary_repo(self):
        with TemporaryDirectory() as temp_dir:
            repo = Path(temp_dir)
            config = repo / "caller.config"
            write(config, "# caller config\n")
            with patch.dict(os.environ, GIT_CONFIG=str(config), GIT_CONFIG_GLOBAL=str(config),
                            GIT_CONFIG_SYSTEM=str(config), GIT_CONFIG_COUNT="1"):
                self.assertFalse(any(key.startswith("GIT_") for key in clean_git_env()))
                run_git(repo, "init")
                run_git(repo, "config", "user.name", "Fixture")
            self.assertEqual(config.read_text(), "# caller config\n")
            self.assertIn("Fixture", (repo / ".git/config").read_text())

    def test_harness_sync_blocks_failed_cached_diff(self):
        with TemporaryDirectory() as temp_dir:
            repo = Path(temp_dir)
            run_git(repo, "init")
            write(repo / ".git/index", "invalid index")
            with patch.object(validate_harness_sync, "ROOT", repo), patch.dict(os.environ, clean_git_env(), clear=True):
                for args in (["--staged"], []):
                    buf = io.StringIO()
                    with redirect_stdout(buf):
                        self.assertNotEqual(0, validate_harness_sync.main(args))
                    self.assertIn("[FAIL] git diff --cached", buf.getvalue())
                    self.assertNotIn("[OK]", buf.getvalue())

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
                "workspace/apps/android/bothy-mobile-android/src/main/MainActivity.kt",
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
        self.assertNotIn("workspace/apps/android/bothy-mobile-android/src/main/MainActivity.kt", joined)

    def test_public_hygiene_staged_paths_catches_non_ascii_paths(self):
        with TemporaryDirectory() as temp_dir:
            repo = Path(temp_dir)
            run_git(repo, "init")
            run_git(repo, "config", "core.quotePath", "true")
            write(repo / "src" / "中.kt", "class A\n")
            write(repo / "docs" / "中" / "commit_log.csv", "a,b\n")
            run_git(repo, "add", "src/中.kt", "docs/中/commit_log.csv")
            with patch.object(lint_public_hygiene, "ROOT", repo), patch.dict(os.environ, clean_git_env(), clear=True):
                paths = lint_public_hygiene.staged_paths()
                errors: list[str] = []
                lint_public_hygiene.check_paths(paths, errors)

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
            validate_harness_sync.is_trigger("workspace/apps/ios/BothyKmp/BothyKmpApp.swift")
        )
        self.assertTrue(
            validate_harness_sync.is_sync_artifact("workspace/apps/android/AGENTS.md")
        )
        self.assertTrue(
            validate_harness_sync.is_sync_artifact("workspace/apps/desktop/README.md")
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

            with patch.object(validate_harness_sync, "ROOT", repo), patch.dict(os.environ, clean_git_env(), clear=True):
                buf_fail = io.StringIO()
                with redirect_stdout(buf_fail):
                    code_fail = validate_harness_sync.main(["--staged"])
                write(repo / "workspace/apps/android/AGENTS.md", "# Android\n")
                run_git(repo, "add", "workspace/apps/android/AGENTS.md")
                buf_ok = io.StringIO()
                with redirect_stdout(buf_ok):
                    code_ok = validate_harness_sync.main(["--staged"])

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

    def test_dart_body_starts_after_named_parameters(self):
        source = "void work({\n  required int n,\n}) {\n  if (n > 0) {}\n}\n"
        self.assertEqual(lint_quality.detect_functions(source, ".dart"), [("work", 1, 5)])

    def test_kotlin_expression_body_has_its_own_brace_span(self):
        source = (
            "fun tiny() = 1\n"
            "fun work() = runBlocking {\n" + "    pause()\n" * 51 + "}\n"
            "fun next(): Unit =\n    withContext(Dispatchers.IO) {\n    }\n"
        )
        self.assertEqual(lint_quality.detect_functions(source, ".kt"), [("work", 2, 54), ("next", 55, 57)])

    def test_kotlin_raw_quote_runs_do_not_hide_following_code(self):
        for content in ('"session.create', '${call("}")}'):
            for count in (4, 5):
                source = 'fun f() {\n    val s = """' + content + '"' * count + '\n}\nprintln(1)\n'
                self.assertEqual(lint_quality.detect_functions(source, ".kt"), [("f", 1, 3)])
                self.assertIn("println(1)", lint_quality.sanitize_c_style_code(source, ".kt", True))

    def test_drift_tracks_function_owner_and_length_across_line_moves(self):
        with TemporaryDirectory() as temp_dir, patch.object(lint_quality, "ROOT", Path(temp_dir)):
            path = Path(temp_dir) / "Test.kt"
            source = (
                "class First(val callback: () -> Unit = {}) {\n"
                "    fun work() = runBlocking {\n        pause()\n        pause()\n    }\n}\n"
            )

            def measure(text):
                write(path, text)
                return lint_quality.collect_violations({}, {"max_function_lines": 2})

            baseline = {"violations": measure(source)}
            self.assertEqual(baseline["violations"][0]["owner"], "First")
            moved = measure("// unrelated\n" * 4 + source)
            shorter = measure(source.replace("        pause()\n", "", 1))
            longer = measure(source.replace("        pause()", "        pause()\n        pause()", 1))
            renamed = measure(source.replace("work", "other"))
            other_owner = measure(source.replace("First", "Second"))
            for current in (moved, shorter):
                self.assertFalse(lint_quality.should_emit_violation(current[0], "drift_gate", baseline))
            for current in (longer, renamed, other_owner):
                self.assertTrue(lint_quality.should_emit_violation(current[0], "drift_gate", baseline))
            for current in (moved, shorter, longer):
                self.assertEqual(lint_quality.fixed_baseline_items(baseline, current), [])
            self.assertEqual(lint_quality.fixed_baseline_items(baseline, renamed), baseline["violations"])

    def test_lint_quality_detects_dart_swift_kotlin_long_functions_and_sanitizes_patterns(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            old_root = lint_quality.ROOT
            lint_quality.ROOT = root
            try:
                body = "\n".join(f"    val x{i} = {i}" for i in range(55))
                write(
                    root / "workspace/apps/sample/lib/long_fn.dart",
                    "class Store {\n  Future<void> longDart() async {\n"
                    + "\n".join(f"    final a{i} = {i};" for i in range(55))
                    + "\n  }\n}\n",
                )
                write(
                    root / "workspace/apps/ios/BothyKmp/LongSwift.swift",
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
                        "ios": {"path": "workspace/apps/ios"},
                        "sample": {"path": "workspace/apps/sample"},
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
