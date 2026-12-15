# pyright: reportUnknownMemberType=false
"""Regression checks for hardened hygiene, sync, entrypoint, and quality gates."""

import io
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

    def test_lint_quality_checks_dart_length_println_and_empty_catch(self):
        with TemporaryDirectory() as temp_dir:
            root = Path(temp_dir)
            old_root = lint_quality.ROOT
            lint_quality.ROOT = root
            try:
                write(
                    root / "workspace/apps/flutter/lib/big.dart",
                    "\n".join(f"// line {i}" for i in range(1005)) + "\n",
                )
                write(
                    root / "workspace/apps/android/bothy-server/src/main/Bad.kt",
                    'fun f() {\n    println("oops")\n    try {\n        run()\n    } catch (_: Exception) {}\n}\n',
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
                            "pattern": r"^\s*\}?\s*catch\s*\([^)]*\)\s*\{\s*\}",
                            "message": "No empty catch",
                            "languages": ["kotlin", "java", "dart"],
                        },
                    ],
                }
                violations = lint_quality.collect_violations(config, quality)
            finally:
                lint_quality.ROOT = old_root

        rules = {(v["file"], v["rule"]) for v in violations}
        self.assertIn(("workspace/apps/flutter/lib/big.dart", "max_file_lines"), rules)
        self.assertIn(("workspace/apps/android/bothy-server/src/main/Bad.kt", "forbidden_pattern"), rules)
        self.assertEqual(len(violations), 3)
        self.assertNotIn("Tool.kt", "\n".join(v["file"] for v in violations))


if __name__ == "__main__":
    main()
