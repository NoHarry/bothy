#!/usr/bin/env python3
"""Unit tests for Bothy's lean harness scripts (lint_quality, lint_public_hygiene, check, pack.sh guard)."""

from __future__ import annotations

import io
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

SCRIPTS_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPTS_DIR.parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import check  # noqa: E402
import lint_public_hygiene  # noqa: E402
import lint_quality  # noqa: E402


def _clean_git_env(**extra: str) -> dict[str, str]:
    # Strip every GIT_* variable (incl. GIT_CONFIG_GLOBAL / GIT_CONFIG_COUNT / GIT_DIR / GIT_AUTHOR_*).
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    env.update(extra)
    return env


def _git(repo: Path, *args: str, input_text: str | None = None) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", *args],
        cwd=repo,
        env=_clean_git_env(),
        input=input_text,
        capture_output=True,
        text=True,
        check=True,
    )


def _init_repo(repo: Path) -> None:
    _git(repo, "init", "-q")
    _git(repo, "config", "--local", "user.name", lint_public_hygiene.ALLOWED_NAME)
    _git(repo, "config", "--local", "user.email", lint_public_hygiene.ALLOWED_EMAIL)


def _make_kotlin_func(name: str, body_lines: int) -> str:
    body = "\n".join(f"    val x{i} = {i}" for i in range(body_lines))
    return f"class Sample {{\n  fun {name}() {{\n{body}\n  }}\n}}\n"


class ScriptTestCase(unittest.TestCase):
    def setUp(self) -> None:
        # Hooks may export GIT_DIR and other overrides even for non-repository tests.
        env = mock.patch.dict(os.environ, _clean_git_env(), clear=True)
        env.start()
        self.addCleanup(env.stop)
        os.environ.pop("AGENT_RUNTIME_DIR", None)


class LintQualityTests(ScriptTestCase):
    def test_source_set_precedence_and_test_exemptions(self) -> None:
        long_kt = _make_kotlin_func("tooLong", 55)
        prod_named_test = "workspace/apps/desktop/bothy-tui/src/main/kotlin/ConnectivityTest.kt"
        prod_v = lint_quality.collect_violations_for_files([
            (prod_named_test, long_kt + "fun x() { println(1); try { a() } catch (e: Exception) {} }\n"),
        ])
        self.assertEqual(sorted(v["rule"] for v in prod_v), ["forbidden_pattern", "forbidden_pattern", "max_function_lines"])

        for test_path in (
            "workspace/apps/desktop/bothy-tui/src/test/kotlin/SampleTest.kt",
            "workspace/apps/android/bothy-server/src/testDebug/kotlin/Fixture.kt",
            "workspace/apps/android/bothy-client/src/jvmTest/kotlin/ClientTest.kt",
            "workspace/apps/android/bothy-app/src/androidTest/java/UiSmokeTest.kt",
            "workspace/apps/android/bothy-app/src/androidTestDebug/java/Helper.kt",
        ):
            self.assertEqual(lint_quality.collect_violations_for_files([(test_path, long_kt)]), [], f"Expected exemption for {test_path}")

    def test_kotlin_expression_bodied_long_function_detected(self) -> None:
        rel = "workspace/apps/desktop/bothy-tui/src/main/kotlin/Expr.kt"
        items = "\n".join(f'    "item-{i}",' for i in range(52))
        code = f"fun values() = listOf(\n{items}\n)\n"
        violations = lint_quality.collect_violations_for_files([(rel, code)])
        self.assertEqual([(v["rule"], v["function"]) for v in violations], [("max_function_lines", "values")])
        self.assertGreater(int(violations[0]["length"]), 50)

    def test_kotlin_expression_continuations_stop_before_next_function(self) -> None:
        rel = "workspace/apps/desktop/bothy-tui/src/main/kotlin/Expr.kt"
        chain = "\n    .map { it + 1 }" * 52
        body = "\n".join(f"    val x{i} = {i}" for i in range(51))
        for expression in (
            "listOf(1)" + chain,
            "listOf(1)\n    // continue\n" + chain.replace(".map", "?.map"),
            f"if (true) {{\n    1\n}} else {{\n{body}\n    2\n}}",
            f"if (true)\n    1\nelse\n    listOf(1){chain}.size",
        ):
            code = f"fun values() = {expression}"
            violations = lint_quality.collect_violations_for_files([(rel, code + "\n\nfun next() = 1\n")])
            self.assertEqual([(v["function"], v["length"]) for v in violations], [("values", len(code.splitlines()))])

    def test_staged_baseline_uses_only_index(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            _init_repo(repo)
            rel = lint_quality.DEFAULT_BASELINE_REL
            path = repo / rel
            path.parent.mkdir()
            path.write_text('{"violations": []}', encoding="utf-8")
            self.assertEqual(lint_quality.load_baseline(path, staged=True, root=repo), (None, None))
            _git(repo, "add", rel)
            path.write_text('{"violations": [{}]}', encoding="utf-8")
            self.assertEqual(lint_quality.load_baseline(path, staged=True, root=repo), ({"violations": []}, None))
            _git(repo, "update-index", "--force-remove", rel)
            self.assertEqual(lint_quality.load_baseline(path, staged=True, root=repo), (None, None))

    def test_max_file_lines_applies_to_tests_and_blocks_baseline_growth(self) -> None:
        rel = "workspace/apps/desktop/bothy-tui/src/test/kotlin/BigTest.kt"
        lines_1005 = "\n".join(f"// line {i}" for i in range(1005)) + "\n"
        lines_1006 = lines_1005 + "// one extra line\n"

        v_1005 = lint_quality.collect_violations_for_files([(rel, lines_1005)])
        self.assertEqual([(v["rule"], v["length"]) for v in v_1005], [("max_file_lines", 1005)])

        baseline = {"version": "2.0", "violations": v_1005}
        emitted_same, _ = lint_quality.match_against_baseline(v_1005, baseline, strict=False)
        self.assertEqual(emitted_same, [])

        v_1006 = lint_quality.collect_violations_for_files([(rel, lines_1006)])
        emitted_grown, _ = lint_quality.match_against_baseline(v_1006, baseline, strict=False)
        self.assertEqual(len(emitted_grown), 1)
        self.assertEqual(emitted_grown[0][1], 1005)

    def test_overload_matching_is_order_independent_and_one_to_one(self) -> None:
        rel = "workspace/apps/android/bothy-server/src/main/java/Overloads.kt"
        body100 = "\n".join(f"    val a{i} = {i}" for i in range(98))
        body60 = "\n".join(f"    val b{i} = {i}" for i in range(58))
        orig = f"class Demo {{\n  fun work(a: Int) {{\n{body100}\n  }}\n  fun work(a: String) {{\n{body60}\n  }}\n}}\n"
        swapped = f"class Demo {{\n  fun work(a: String) {{\n{body60}\n  }}\n  fun work(a: Int) {{\n{body100}\n  }}\n}}\n"

        orig_v = lint_quality.collect_violations_for_files([(rel, orig)])
        swapped_v = lint_quality.collect_violations_for_files([(rel, swapped)])
        self.assertEqual(len(orig_v), 2)
        baseline = {"version": "2.0", "violations": orig_v}
        # Reordering two unchanged overloads [100, 60] -> [60, 100] must NOT trigger false growth.
        self.assertEqual(lint_quality.match_against_baseline(swapped_v, baseline, strict=False)[0], [])

        # A single baseline entry cannot conceal two overloads.
        single_base = {"version": "2.0", "violations": [orig_v[0]]}
        self.assertEqual(len(lint_quality.match_against_baseline(orig_v, single_base, strict=False)[0]), 1)

        # Forbidden patterns are never suppressed by baseline and refuse --baseline-init.
        forb = lint_quality.collect_violations_for_files([(rel, "fun bad() { println(1) }\n")])
        self.assertEqual(len(lint_quality.match_against_baseline(forb, {"version": "2.0", "violations": forb}, strict=False)[0]), 1)
        with tempfile.TemporaryDirectory() as tmp:
            with redirect_stderr(io.StringIO()), redirect_stdout(io.StringIO()):
                self.assertEqual(lint_quality.write_baseline(forb, Path(tmp) / "base.json"), 1)

    def test_missing_explicit_file_and_staged_git_failures_fail_closed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            with redirect_stderr(io.StringIO()):
                self.assertEqual(lint_quality.main(["--files", "does/not/exist.kt"], root=repo), 1)
                self.assertEqual(lint_quality.main(["--staged"], root=repo), 1)

            # Staged baseline loader MUST fail closed in a non-git directory rather than falling back to disk.
            base_file = repo / "scripts" / "quality-baseline.json"
            base_file.parent.mkdir(parents=True, exist_ok=True)
            base_file.write_text('{"version":"2.0","violations":[]}\n', encoding="utf-8")
            data, err = lint_quality.load_baseline(base_file, staged=True, root=repo)
            self.assertIsNone(data)
            self.assertIsNotNone(err)

            _init_repo(repo)
            target = repo / "workspace/apps/desktop/bothy-tui/src/main/kotlin/Staged.kt"
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("fun bad() { println(1) }\n", encoding="utf-8")
            _git(repo, "add", str(target.relative_to(repo)))
            target.write_text("fun good() {}\n", encoding="utf-8")
            staged = lint_quality.iter_staged_files(repo)
            self.assertEqual(len(staged), 1)
            self.assertEqual(len(lint_quality.collect_violations_for_files(staged)), 1)


@mock.patch.object(lint_public_hygiene, "DENYLIST_CANDIDATES", ())
class LintPublicHygieneTests(ScriptTestCase):
    def test_added_plus_plus_lines_are_content_inside_hunks(self) -> None:
        fake = "sk-" + "a" * 20
        diff = (
            "diff --git a/first b/first\n--- a/first\n+++ b/first\n@@ -2,2 +2,3 @@\n"
            f" context\n--- removed\n+++{fake}\n+++ b/{fake}\n"
            "diff --git a/second b/second\n--- a/second\n+++ b/second\n@@ -0,0 +1 @@\n+safe\n"
        )
        lines = lint_public_hygiene.parse_diff_added_lines(diff)
        self.assertEqual(lines, [("first", 3, "++" + fake), ("first", 4, "++ b/" + fake), ("second", 1, "safe")])
        errors: list[str] = []
        lint_public_hygiene.check_secrets(lines, errors)
        self.assertEqual(len(errors), 2)

    def test_forbidden_paths_and_secrets_detected_with_no_blanket_exemptions(self) -> None:
        path_errors: list[str] = []
        lint_public_hygiene.check_paths(
            [
                "workspace/apps/android/local.properties",
                ".bothy-denylist.local",
                "harness/.local/denylist.txt",
                "harness/trace/foo.md",
                "keys/release.jks",
                "src/Accidental.kt",
                "workspace/apps/desktop/README.md",
            ],
            path_errors,
        )
        self.assertEqual(len(path_errors), 6)

        secret_errors: list[str] = []
        fake_openai = "sk-" + "A1b2C3d4E5f6G7h8I9j0"
        fake_gh = "ghp_" + "1234567890abcdef1234567890"
        lint_public_hygiene.check_secrets(
            [
                ("workspace/apps/desktop/Sample.kt", 10, f'val k = "{fake_openai}"'),
                ("scripts/test_fixture.py", 1, f'val g = "{fake_gh}"'),
            ],
            secret_errors,
        )
        self.assertEqual(len(secret_errors), 2)

    def test_lockfile_digest_stripping_never_swallows_url_segments(self) -> None:
        errors: list[str] = []
        fake_sha = "sha256:" + "a" * 30 + "beef" + "b" * 30
        fake_sri = "sha512-" + "A" * 20 + "beef" + "B" * 20 + "=="
        with mock.patch.object(
            lint_public_hygiene, "load_denylist", return_value=["beef", "SecretCorp"]
        ):
            lint_public_hygiene.check_denylist(
                ["workspace/bench/uv.lock"],
                [
                    ("workspace/bench/uv.lock", 10, f'hash = "{fake_sha}"'),
                    ("workspace/bench/uv.lock", 11, f'integrity = "{fake_sri}"'),
                    ("workspace/bench/uv.lock", 12, 'url = "https://host/sha256-abcdef0123456789abcdef012345/secretcorp/pkg.tgz"'),
                ],
                errors,
            )
        self.assertEqual(len(errors), 1)
        self.assertIn("uv.lock:12", errors[0])

    def test_outgoing_catches_reverted_secret_on_cross_remote_non_head_ref(self) -> None:
        fake_secret = "sk-" + "RevertedSecretKey123456"
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            _init_repo(repo)
            for name in ("public", "private"):
                _git(repo, "remote", "add", name, str(repo / (name + ".git")))

            # Build a synthetic history and tracking refs entirely in this temporary object database.
            def snapshot(content: str, parent: str = "") -> str:
                (repo / "example.txt").write_text(content, encoding="utf-8")
                _git(repo, "add", "example.txt")
                tree = _git(repo, "write-tree").stdout.strip()
                ident = _git(repo, "var", "GIT_AUTHOR_IDENT").stdout.strip()
                parents = f"parent {parent}\n" if parent else ""
                obj = f"tree {tree}\n{parents}author {ident}\ncommitter {ident}\n\nfixture\n"
                return _git(repo, "hash-object", "-w", "-t", "commit", "--stdin", input_text=obj).stdout.strip()

            base = snapshot("base\n")
            leak = snapshot(f"token={fake_secret}\n", base)
            tip = snapshot("clean\n", leak)
            _git(repo, "update-ref", "refs/remotes/public/main", base)
            _git(repo, "update-ref", "refs/heads/feature", tip)
            _git(repo, "symbolic-ref", "HEAD", "refs/heads/feature")

            def assert_leak(args: list[str], refs: str = "") -> None:
                with redirect_stdout(io.StringIO()) as output:
                    rc = lint_public_hygiene.main(["--outgoing", *args], cwd=repo, stdin_text=refs)
                self.assertEqual(rc, 1)
                self.assertIn(f"{leak[:12]}:example.txt:1", output.getvalue())

            assert_leak([])
            _git(repo, "update-ref", "refs/heads/main", base)
            _git(repo, "symbolic-ref", "HEAD", "refs/heads/main")
            _git(repo, "update-ref", "refs/remotes/private/feature", tip)
            new_ref = f"refs/heads/feature {tip} refs/heads/feature {lint_public_hygiene.ZERO_OID}\n"
            update = f"refs/heads/feature {tip} refs/heads/main {base}\n"
            assert_leak(["--pre-push-refs", "--remote", "public"], new_ref)
            assert_leak(["--pre-push-refs", "--remote", "public"], update)
            assert_leak(["--pre-push-refs"], new_ref)

            refs = lint_public_hygiene.parse_pre_push_ref_updates(new_ref)
            outgoing = lint_public_hygiene.enumerate_outgoing_commits
            self.assertEqual(outgoing(refs, cwd=repo, remote="public"), [tip, leak])
            self.assertEqual(outgoing(refs, cwd=repo, remote="private"), [])
            for remote in ("", "unknown", "https://example.invalid/repo", "*"):
                self.assertEqual(outgoing(refs, cwd=repo, remote=remote), [tip, leak, base])
            _git(repo, "remote", "add", "private/team", str(repo / "team.git"))
            self.assertEqual(outgoing(refs, cwd=repo, remote="private"), [tip, leak, base])

    def test_identity_respects_env_override_and_git_errors_fail_closed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = Path(tmp)
            with redirect_stderr(io.StringIO()):
                self.assertEqual(lint_public_hygiene.main(["--ci"], cwd=repo), 1)

            _init_repo(repo)
            ok_errors: list[str] = []
            lint_public_hygiene.check_identity(ok_errors, cwd=repo)
            self.assertEqual(ok_errors, [])

            bad_env = _clean_git_env(GIT_AUTHOR_EMAIL="spoof@example.com")
            with mock.patch.dict(os.environ, bad_env, clear=True):
                bad_errors: list[str] = []
                lint_public_hygiene.check_identity(bad_errors, cwd=repo)
                self.assertTrue(any("spoof@example.com" in e for e in bad_errors))


class CheckRunnerAndPackGuardTests(ScriptTestCase):
    def test_pre_push_forwards_destination_and_stdin(self) -> None:
        refs = f"refs/heads/work {'1' * 40} refs/heads/new {'0' * 40}\n"
        with (
            mock.patch.object(sys, "stdin", io.StringIO(refs)),
            mock.patch.object(check.shutil, "which", return_value="node"),
            mock.patch.object(check, "run_step", return_value=1) as step,
        ):
            self.assertEqual(check.main(["--pre-push", "--pre-push-stdin", "--pre-push-remote", "public"]), 1)
        step.assert_called_once()
        self.assertEqual(step.call_args.args[1][2:], ["--outgoing", "--pre-push-refs", "--remote", "public"])
        self.assertEqual(step.call_args.kwargs["stdin_text"], refs)

    def test_dry_run_profiles_and_install_hooks_safeguards(self) -> None:
        for argv in (
            ["--pre-commit", "--dry-run"],
            ["--quick", "--dry-run"],
            ["--quick", "--ci", "--dry-run"],
            ["--desktop", "--dry-run"],
            ["--bench", "--dry-run"],
            ["--android", "--dry-run"],
            ["--android-build", "--dry-run"],
            ["--pre-push", "--dry-run"],
            ["--all", "--dry-run"],
        ):
            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = check.main(argv)
            self.assertEqual(rc, 0, f"Dry-run failed for {argv}")
            self.assertIn("[check]", buf.getvalue())

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            # Non-git directory MUST fail install_hooks (never treat exit 128 as unset).
            with redirect_stderr(io.StringIO()):
                self.assertEqual(check.install_hooks(dry_run=True, force=False, cwd=tmp_path), 1)

            # Invalid --agent-runtime-dir fails fast.
            with redirect_stderr(io.StringIO()):
                self.assertEqual(check.main(["--desktop", "--dry-run", "--agent-runtime-dir", tmp]), 1)

            repo = tmp_path / "repo"
            repo.mkdir()
            _init_repo(repo)
            with redirect_stdout(io.StringIO()):
                self.assertEqual(check.install_hooks(dry_run=True, force=False, cwd=repo), 0)
            cur = subprocess.run(["git", "config", "--local", "--get", "core.hooksPath"], cwd=repo, capture_output=True, text=True)
            self.assertEqual(cur.returncode, 1)

            _git(repo, "config", "--local", "core.hooksPath", ".custom-hooks")
            with redirect_stderr(io.StringIO()):
                self.assertEqual(check.install_hooks(dry_run=False, force=False, cwd=repo), 1)
            with redirect_stdout(io.StringIO()):
                self.assertEqual(check.install_hooks(dry_run=False, force=True, cwd=repo), 0)
            self.assertEqual(_git(repo, "config", "--local", "--get", "core.hooksPath").stdout.strip(), ".githooks")

    def test_pack_sh_stage_only_refuses_files_symlinks_and_nonempty_dirs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp).resolve()
            # A clean checkout has no installDist. Validation must happen before that check.
            script = Path("workspace/apps/desktop/npm/pack.sh")
            pack_sh = tmp_path / script
            pack_sh.parent.mkdir(parents=True)
            pack_sh.write_bytes((REPO_ROOT / script).read_bytes())
            home = tmp_path / "home"
            home.mkdir()

            def stage(target: Path) -> subprocess.CompletedProcess[str]:
                return subprocess.run(
                    ["bash", str(pack_sh), "--skip-build", "--stage-only", str(target)],
                    cwd=tmp_path, env=_clean_git_env(HOME=str(home)), capture_output=True, text=True, check=False,
                )

            regular = tmp_path / "keep.txt"
            regular.write_text("precious\n", encoding="utf-8")
            nonempty = tmp_path / "nonempty"
            nonempty.mkdir()
            (nonempty / "a.txt").write_text("keep\n", encoding="utf-8")
            sym = tmp_path / "sym"
            sym.symlink_to(nonempty)

            dangling = tmp_path / "dangling"
            dangling.symlink_to(tmp_path / "missing")
            for bad_target in (
                regular, nonempty, sym, dangling, sym / "new", sym / ".." / "new", home,
                tmp_path, pack_sh.parent.parent,
                tmp_path / "missing" / ".." / "nonempty",
                tmp_path / "missing" / ".." / "sym" / "new",
            ):
                proc = stage(bad_target)
                self.assertNotEqual(proc.returncode, 0, f"Expected pack.sh to reject {bad_target}")
                self.assertIn("Error: refusing", proc.stderr, f"{bad_target}: {proc.stderr}")
                self.assertIn("--stage-only", proc.stderr)
            self.assertFalse((nonempty / "new").exists())
            empty = tmp_path / "empty"
            empty.mkdir()
            for valid in (empty, tmp_path / "missing"):
                self.assertIn("lib not found", stage(valid).stderr)
            # Precious file and nonempty directory MUST remain untouched!
            self.assertEqual(regular.read_text(encoding="utf-8"), "precious\n")
            self.assertEqual((nonempty / "a.txt").read_text(encoding="utf-8"), "keep\n")


if __name__ == "__main__":
    unittest.main()
