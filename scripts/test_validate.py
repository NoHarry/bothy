# pyright: reportUnknownMemberType=false
"""Regression checks for validation pipeline routing."""

import sys
from pathlib import Path
from types import SimpleNamespace
from unittest import TestCase, main
from unittest.mock import patch

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import validate


class ValidatePipelineTests(TestCase):
    def test_test_step_uses_repo_command_when_configured(self):
        args = SimpleNamespace(step="test", dry_run=True)
        validation = {
            "test": {
                "enabled": True,
                "command": 'python -m unittest discover -s scripts -p "test_*.py"',
            }
        }
        platforms = {"python": {"path": ".", "test": "python -m pytest"}}

        with patch("validate.run_repo_step", return_value=0) as repo_step:
            with patch("validate.run_per_platform_step", return_value=0) as platform_step:
                result = validate.run_validation_steps(
                    args, validation, platforms, Path("harness.example.yaml")
                )

        self.assertEqual(result, 0)
        repo_step.assert_called_once()
        platform_step.assert_not_called()

    def test_test_step_falls_back_to_platform_commands_without_repo_command(self):
        args = SimpleNamespace(step="test", dry_run=True)
        validation = {"test": {"enabled": True}}
        platforms = {"python": {"path": ".", "test": "python -m pytest"}}

        with patch("validate.run_repo_step", return_value=0) as repo_step:
            with patch("validate.run_per_platform_step", return_value=0) as platform_step:
                result = validate.run_validation_steps(
                    args, validation, platforms, Path("harness.example.yaml")
                )

        self.assertEqual(result, 0)
        repo_step.assert_not_called()
        platform_step.assert_called_once()

    def test_only_os_platform_skips_on_non_matching_os_and_runs_on_matching_os(self):
        args = SimpleNamespace(step="build", dry_run=False)
        platforms = {
            "ios": {
                "path": "workspace/apps/ios",
                "only_os": "darwin",
                "build": "./scripts/verify_ios.sh --build",
            }
        }
        with patch("validate.sys.platform", "linux"), patch("validate.subprocess.run") as run_mock:
            result = validate.run_per_platform_step("build", "build", platforms, args, Path("harness.yaml"))
        self.assertEqual(result, 0)
        run_mock.assert_not_called()

        with patch("validate.sys.platform", "darwin"), patch(
            "validate.subprocess.run", return_value=SimpleNamespace(returncode=0)
        ) as run_mock:
            result = validate.run_per_platform_step("build", "build", platforms, args, Path("harness.yaml"))
        self.assertEqual(result, 0)
        run_mock.assert_called_once()


if __name__ == "__main__":
    main()
