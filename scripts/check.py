#!/usr/bin/env python3
"""Unified lean verification runner for Bothy.

Profiles:
  --pre-commit     Fast staged public hygiene + staged quality gate (<1s).
  --quick          Public hygiene, full quality gate, Python script tests, and Node tests (requires node).
  --desktop        Desktop Gradle tests, checkDesktopBoundaries, installDist, and GUI/client tests when Android SDK is available.
  --bench          Desktop host benchmark security regression tests (requires uv; run after desktop installDist).
  --android        Android/KMP/plugin unit tests, BCV apiCheck, checkModuleBoundaries, checkPluginsStandAlone.
  --android-build  Android debug/release assembly (incl. mobile R8), lintDebug/Release, androidTest compile, iOS KLIB compile.
  --ios            macOS KMP iOS tests + XCFramework + Xcode BothyKmpTests.
  --pre-push       Outgoing hygiene + quick + desktop + bench + android + android-build (+ ios on macOS).
  --all            Full local verification (quick + desktop + bench + android + android-build + ios on macOS).
"""

from __future__ import annotations

import argparse
import os
import platform
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ANDROID_DIR = ROOT / "workspace" / "apps" / "android"
DESKTOP_DIR = ROOT / "workspace" / "apps" / "desktop"
IOS_DIR = ROOT / "workspace" / "apps" / "ios"
BENCH_DIR = ROOT / "workspace" / "bench"

ANDROID_CHECK_TASKS = [
    ":bothy-protocol:test",
    ":bothy-server:testDebugUnitTest",
    ":bothy-mobile-core:testAndroidHostTest",
    ":bothy-mobile-core:jvmTest",
    ":bothy-mobile-server:testDebugUnitTest",
    ":bothy-client:testAndroidHostTest",
    ":bothy-client:jvmTest",
    ":bothy-ui:testAndroidHostTest",
    ":bothy-ui:jvmTest",
    ":bothy-mobile-android:testDebugUnitTest",
    ":bothy-app:testDebugUnitTest",
    ":bothy-voice:testDebugUnitTest",
    ":bothy-llm:testDebugUnitTest",
    ":bothy-playground:testDebugUnitTest",
    ":agent-app-cards:testDebugUnitTest",
    ":agent-app-cards:jvmTest",
    ":agent-app-pages:testDebugUnitTest",
    ":agent-app-pages:jvmTest",
    ":agent-app-memory:testDebugUnitTest",
    ":agent-app-memory:jvmTest",
    ":agent-app-images:testDebugUnitTest",
    ":agent-app-images:jvmTest",
    ":agent-app-plans:testDebugUnitTest",
    ":agent-app-a2a:testDebugUnitTest",
    ":agent-device-capabilities:testDebugUnitTest",
    ":agent-device-capabilities:testWithoutAppServer",
    ":agent-app-cards:apiCheck",
    ":agent-app-pages:apiCheck",
    ":agent-app-memory:apiCheck",
    ":agent-app-images:apiCheck",
    ":agent-app-plans:apiCheck",
    ":agent-app-a2a:apiCheck",
    ":agent-device-capabilities:apiCheck",
    "checkModuleBoundaries",
    "checkPluginsStandAlone",
]

ANDROID_BUILD_TASKS = [
    "assembleDebug",
    ":bothy-app:assembleRelease",
    ":bothy-mobile-android:assembleDebug",
    ":bothy-mobile-android:assembleRelease",
    ":bothy-app:lintDebug",
    ":bothy-app:lintRelease",
    ":bothy-server:lintDebug",
    ":bothy-mobile-server:lintDebug",
    ":bothy-mobile-android:lintDebug",
    "compileDebugAndroidTestKotlin",
    ":bothy-ios-framework:compileKotlinIosArm64",
    ":bothy-ios-framework:compileKotlinIosSimulatorArm64",
    ":agent-app-images:compileKotlinIosArm64",
    ":agent-app-images:compileKotlinIosSimulatorArm64",
]


def gradlew(project_dir: Path) -> str:
    return str(project_dir / ("gradlew.bat" if os.name == "nt" else "gradlew"))


def has_android_sdk(android_dir: Path = ANDROID_DIR) -> bool:
    for var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(var, "").strip()
        if val and Path(val).is_dir():
            return True
    local_props = android_dir / "local.properties"
    if local_props.is_file():
        for raw in local_props.read_text(encoding="utf-8", errors="ignore").splitlines():
            if raw.strip().startswith("sdk.dir="):
                sdk_dir = raw.split("=", 1)[1].strip().replace("\\:", ":").replace("\\\\", "\\")
                if sdk_dir and Path(sdk_dir).is_dir():
                    return True
    return False


def resolve_runtime_dir(raw: str | None) -> str | None:
    if not raw or not raw.strip():
        return None
    resolved = Path(raw).expanduser().resolve()
    if not (resolved / "settings.gradle.kts").is_file():
        raise ValueError(f"Invalid --agent-runtime-dir '{raw}': '{resolved / 'settings.gradle.kts'}' not found.")
    return str(resolved)


def run_step(
    label: str,
    cmd: list[str],
    cwd: Path = ROOT,
    env: dict[str, str] | None = None,
    dry_run: bool = False,
    stdin_text: str | None = None,
) -> int:
    # Git may supply a URL containing credentials instead of a remote name.
    displayed = cmd[:cmd.index("--remote")] if "--remote" in cmd else cmd
    print(f"[check] {label}: {' '.join(displayed)}")
    if dry_run:
        return 0
    proc = subprocess.run(cmd, cwd=cwd, env=env, input=stdin_text, text=(stdin_text is not None))
    if proc.returncode != 0:
        print(f"[FAIL] {label} exited with {proc.returncode}", file=sys.stderr)
    return proc.returncode


def run_pre_commit(dry_run: bool) -> int:
    steps = [
        ("public-hygiene", [sys.executable, "scripts/lint_public_hygiene.py"]),
        ("quality-staged", [sys.executable, "scripts/lint_quality.py", "--staged"]),
    ]
    for label, cmd in steps:
        rc = run_step(label, cmd, dry_run=dry_run)
        if rc != 0:
            return rc
    return 0


def run_quick(
    dry_run: bool, hygiene_mode: str = "staged", pre_push_refs: str | None = None, pre_push_remote: str = "",
) -> int:
    hygiene_cmd = [sys.executable, "scripts/lint_public_hygiene.py"]
    hygiene_stdin: str | None = None
    if hygiene_mode == "ci":
        hygiene_cmd.append("--ci")
    elif hygiene_mode == "outgoing":
        hygiene_cmd.append("--outgoing")
        if pre_push_refs is not None:
            hygiene_cmd.extend(["--pre-push-refs", "--remote", pre_push_remote])
            hygiene_stdin = pre_push_refs

    steps: list[tuple[str, list[str], Path, str | None]] = [
        ("public-hygiene", hygiene_cmd, ROOT, hygiene_stdin),
        ("quality", [sys.executable, "scripts/lint_quality.py"], ROOT, None),
        ("script-tests", [sys.executable, "-m", "unittest", "discover", "-s", "scripts", "-p", "test_*.py"], ROOT, None),
    ]
    if not dry_run and not shutil.which("node"):
        print("[FAIL] `node` is required for relay, protocol, and npm script tests.", file=sys.stderr)
        return 1
    steps.extend([
        ("relay-tests", ["node", "--test", "workspace/apps/android/tools/agent-relay/relay.test.cjs"], ROOT, None),
        ("protocol-node-tests", ["node", "--test", "workspace/apps/android/tools/bothy-protocol/bothy.test.mjs"], ROOT, None),
        ("npm-script-tests", ["node", "--test", "workspace/apps/desktop/npm/test/npm-scripts.test.cjs"], ROOT, None),
    ])
    for label, cmd, cwd, step_stdin in steps:
        rc = run_step(label, cmd, cwd=cwd, dry_run=dry_run, stdin_text=step_stdin)
        if rc != 0:
            return rc
    return 0


def run_desktop(dry_run: bool, runtime_dir: str | None, force_no_gui: bool = False) -> int:
    env = dict(os.environ)
    env.pop("DEEPSEEK_API_KEY", None)
    extra = [f"-PagentRuntimeDir={runtime_dir}"] if runtime_dir else []
    gui_enabled = (not force_no_gui) and has_android_sdk()
    if gui_enabled:
        cmd = [
            gradlew(DESKTOP_DIR),
            "test",
            "checkDesktopBoundaries",
            ":bothy-desktop-server:installDist",
            ":bothy-tui:installDist",
            ":bothy-desktop-gui:test",
            ":android:bothy-client:jvmTest",
            "-PbothyDesktopGui=true",
            *extra,
            "--console=plain",
        ]
    else:
        reason = "--no-gui requested" if force_no_gui else "no Android SDK detected"
        print(f"[WARN] Running desktop without Compose GUI boundaries/tests ({reason}).")
        cmd = [
            gradlew(DESKTOP_DIR),
            "test",
            "checkDesktopBoundaries",
            ":bothy-desktop-server:installDist",
            ":bothy-tui:installDist",
            "-PbothyDesktopGui=false",
            *extra,
            "--console=plain",
        ]
    return run_step("desktop", cmd, cwd=DESKTOP_DIR, env=env, dry_run=dry_run)


def run_bench(dry_run: bool) -> int:
    if not dry_run and not shutil.which("uv"):
        print("[FAIL] `uv` is required to run workspace/bench/tests/test_desktop_host_solver.py.", file=sys.stderr)
        return 1
    cmd = ["uv", "run", "--extra", "dev", "python", "-m", "pytest", "-q", "tests/test_desktop_host_solver.py"]
    return run_step("bench-desktop-security", cmd, cwd=BENCH_DIR, dry_run=dry_run)


def run_android(dry_run: bool, runtime_dir: str | None) -> int:
    extra = [f"-PagentRuntimeDir={runtime_dir}"] if runtime_dir else []
    cmd = [gradlew(ANDROID_DIR), *ANDROID_CHECK_TASKS, *extra, "--console=plain"]
    return run_step("android", cmd, cwd=ANDROID_DIR, dry_run=dry_run)


def run_android_build(dry_run: bool, runtime_dir: str | None) -> int:
    extra = [f"-PagentRuntimeDir={runtime_dir}"] if runtime_dir else []
    cmd = [gradlew(ANDROID_DIR), *ANDROID_BUILD_TASKS, *extra, "--console=plain"]
    return run_step("android-build", cmd, cwd=ANDROID_DIR, dry_run=dry_run)


def run_ios(dry_run: bool) -> int:
    if platform.system() != "Darwin":
        print("[check] iOS verification skipped (requires macOS).")
        return 0
    return run_step("ios", ["./scripts/verify_ios.sh", "--all"], cwd=IOS_DIR, dry_run=dry_run)


def install_hooks(dry_run: bool, force: bool, cwd: Path = ROOT) -> int:
    existing = subprocess.run(
        ["git", "config", "--local", "--get", "core.hooksPath"],
        cwd=cwd,
        capture_output=True,
        text=True,
        check=False,
    )
    if existing.returncode not in (0, 1):
        err = (existing.stderr or existing.stdout).strip()
        print(f"[FAIL] Failed to inspect git core.hooksPath (exit {existing.returncode}): {err}", file=sys.stderr)
        return 1
    current = existing.stdout.strip() if existing.returncode == 0 else ""
    if current and current != ".githooks" and not force:
        print(
            f"[FAIL] core.hooksPath is already set to '{current}'. "
            "Pass --force to overwrite it with .githooks.",
            file=sys.stderr,
        )
        return 1
    rc = run_step("git-hooks-path", ["git", "config", "--local", "core.hooksPath", ".githooks"], cwd=cwd, dry_run=dry_run)
    if rc == 0 and not dry_run:
        print("[OK] Git hooks enabled via .githooks/ (pre-commit + pre-push).")
    return rc


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Bothy lean verification entry point.")
    parser.add_argument("--pre-commit", action="store_true", help="Fast staged hygiene + quality gate (<1s).")
    parser.add_argument("--pre-push", action="store_true", help="Outgoing hygiene + full verification suite.")
    parser.add_argument("--pre-push-stdin", action="store_true", help="Read Git pre-push ref-update lines from stdin.")
    parser.add_argument("--pre-push-remote", default="", help="Destination supplied by Git's pre-push hook.")
    parser.add_argument("--quick", action="store_true", help="Hygiene, full quality scan, Python script tests, and Node tests.")
    parser.add_argument("--desktop", action="store_true", help="Desktop tests, checkDesktopBoundaries (incl. GUI when SDK present), installDist.")
    parser.add_argument("--bench", action="store_true", help="Desktop host benchmark security regression tests (requires desktop installDist).")
    parser.add_argument("--android", action="store_true", help="Android/KMP/plugin tests, boundaries, and apiCheck.")
    parser.add_argument("--android-build", action="store_true", help="Android assembleDebug/Release, lintDebug/Release, androidTest & iOS KLIB compile.")
    parser.add_argument("--ios", action="store_true", help="Run iOS verification on macOS.")
    parser.add_argument("--all", action="store_true", help="Run quick + desktop + bench + android + android-build (+ ios on macOS).")
    parser.add_argument("--ci", action="store_true", help="Use CI tracked-file mode for public hygiene.")
    parser.add_argument("--no-gui", action="store_true", help="Explicitly disable Compose Desktop GUI in --desktop.")
    parser.add_argument("--dry-run", action="store_true", help="Print commands without executing.")
    parser.add_argument("--install-hooks", action="store_true", help="Point git core.hooksPath at .githooks.")
    parser.add_argument("--force", action="store_true", help="Allow --install-hooks to overwrite a different core.hooksPath.")
    parser.add_argument("--agent-runtime-dir", default=os.environ.get("AGENT_RUNTIME_DIR") or None, help="Local kmp-agent-runtime checkout for composite builds.")
    args = parser.parse_args(argv)

    if args.install_hooks:
        return install_hooks(dry_run=args.dry_run, force=args.force)
    if args.pre_commit:
        return run_pre_commit(args.dry_run)

    try:
        runtime_dir = resolve_runtime_dir(args.agent_runtime_dir)
    except ValueError as exc:
        print(f"[FAIL] {exc}", file=sys.stderr)
        return 1

    pre_push_refs = sys.stdin.read() if (args.pre_push_stdin and not args.dry_run) else None
    explicit = any([args.quick, args.desktop, args.bench, args.android, args.android_build, args.ios, args.all, args.pre_push])
    if not explicit or args.all or args.pre_push:
        hygiene_mode = "ci" if args.ci else ("outgoing" if args.pre_push else "staged")
        for fn in (
            lambda: run_quick(args.dry_run, hygiene_mode, pre_push_refs, args.pre_push_remote),
            lambda: run_desktop(args.dry_run, runtime_dir, force_no_gui=args.no_gui),
            lambda: run_bench(args.dry_run),
            lambda: run_android(args.dry_run, runtime_dir),
            lambda: run_android_build(args.dry_run, runtime_dir),
            lambda: run_ios(args.dry_run),
        ):
            rc = fn()
            if rc != 0:
                return rc
        return 0

    hygiene_mode = "ci" if args.ci else "staged"
    for flag, fn in (
        (args.quick, lambda: run_quick(args.dry_run, hygiene_mode=hygiene_mode)),
        (args.desktop, lambda: run_desktop(args.dry_run, runtime_dir, force_no_gui=args.no_gui)),
        (args.bench, lambda: run_bench(args.dry_run)),
        (args.android, lambda: run_android(args.dry_run, runtime_dir)),
        (args.android_build, lambda: run_android_build(args.dry_run, runtime_dir)),
        (args.ios, lambda: run_ios(args.dry_run)),
    ):
        if flag:
            rc = fn()
            if rc != 0:
                return rc
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
