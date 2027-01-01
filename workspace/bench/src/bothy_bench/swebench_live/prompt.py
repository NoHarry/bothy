"""SWE-bench-Live protocol-compliant generic prompt builder (problem_statement only)."""

from __future__ import annotations

_PROMPT_TEMPLATE = """\
You are solving a real-world software engineering issue in the repository located at `{workspace_dir}`.

<issue_description>
{problem_statement}
</issue_description>

Follow these general workflow instructions:
1. Explore the repository in `{workspace_dir}` to locate the relevant source files and existing tests.
2. Reproduce the reported issue with a small test or command before editing code.
3. Implement a clean, minimal, well-scoped fix directly in the repository.
4. Run the relevant existing tests and your reproduction check to verify the fix and ensure no regressions.
5. Before finishing:
   - Remove any temporary reproduction or debug files you created.
   - Keep your final `git diff` strictly limited to the core production source fix: revert or delete any unit test files or test-file edits (`*_test.*`, `test_*.*`, `*.test.*`, etc.) you added solely for local verification, unless the issue description explicitly asks you to modify tests or test infrastructure. External test suites will be applied cleanly on top of your diff.
   - If your non-test fix legitimately requires a brand-new tracked file, stage it with `git add <file>`.
   - Run `git status` and `git diff` to verify your final changes are clean, minimal, and free of unintended test-file edits.
6. Do not inspect remote/future git history or external websites; solve strictly from the local repository and issue description above.
"""


def build_compliant_prompt(problem_statement: str, workspace_dir: str = "/testbed") -> str:
    """Build a generic SWE-bench prompt containing strictly `problem_statement` and general instructions."""
    clean_issue = (problem_statement or "").strip()
    if not clean_issue:
        raise ValueError("SWE-bench-Live instance has empty problem_statement.")
    return _PROMPT_TEMPLATE.format(workspace_dir=workspace_dir, problem_statement=clean_issue)
