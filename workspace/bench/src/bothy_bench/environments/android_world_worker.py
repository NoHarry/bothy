"""Subprocess bridge running inside external/android_world/.venv (Python 3.11) for official AndroidWorld init/eval."""

from __future__ import annotations

from datetime import datetime, timezone
import json
import os
import shutil
import subprocess
import sys
import traceback
from typing import Any

def _protocol_output():
    # Only the worker process should redirect stdout, never the unit test importing this module.
    fd = os.dup(1)
    os.dup2(2, 1)
    sys.stdout = sys.stderr
    return os.fdopen(fd, "w", encoding="utf-8", buffering=1)


def _answer_text(value: Any) -> str:
    """AndroidWorld expects one string, split on commas before numeric/date/time conversion."""
    if isinstance(value, str):
        text = value.strip()
        if text.startswith("[") and text.endswith("]"):
            try:
                value = json.loads(text)
            except ValueError:
                return text
        else:
            return text
    if isinstance(value, list):
        return ", ".join(str(v).strip() for v in value)
    return "" if value is None else str(value).strip()


def _evaluate(task, env, answer, qa: bool):
    if qa:
        env.interaction_cache = _answer_text(answer)
    return float(task.is_successful(env))


def _emit(payload: dict[str, Any]) -> None:
    _PROTO_OUT.write(json.dumps(payload, ensure_ascii=False) + "\n")
    _PROTO_OUT.flush()


def _sync_host_clock(adb: str, serial: str) -> dict[str, Any]:
    # The device opens HTTPS connections itself. Freezing at the official 2023 date breaks TLS validity.
    now_utc = datetime.now(timezone.utc).strftime("%m%d%H%M%Y.%S")
    shell = [adb, "-s", serial, "shell"]
    sync = subprocess.run([*shell, "date", "-u", now_utc], check=False, capture_output=True)
    observed = subprocess.run([*shell, "date", "+%Y-%m-%dT%H:%M:%S%z"], text=True, capture_output=True)
    zone = subprocess.run([*shell, "getprop", "persist.sys.timezone"], text=True, capture_output=True)
    return {"mode": "host_realtime_tls", "freeze_datetime": False, "sync_ok": sync.returncode == 0,
            "device_datetime": observed.stdout.strip(), "timezone": zone.stdout.strip()}


def _ensure_emulator_network(adb: str, serial: str) -> None:
    """Reconnect AndroidWifi if the emulator lost its default network (required for AccessibilityForwarder gRPC)."""
    conn = subprocess.run(
        [adb, "-s", serial, "shell", "dumpsys", "connectivity"],
        capture_output=True,
        text=True,
        check=False,
    ).stdout
    if "Active default network: none" not in conn:
        return
    subprocess.run([adb, "-s", serial, "shell", "svc", "wifi", "enable"], check=False)
    subprocess.run([adb, "-s", serial, "shell", "cmd", "wifi", "connect-network", "AndroidWifi", "open"], check=False)
    import time
    for _ in range(10):
        time.sleep(0.5)
        check = subprocess.run(
            [adb, "-s", serial, "shell", "dumpsys", "connectivity"],
            capture_output=True,
            text=True,
            check=False,
        ).stdout
        if "Active default network: none" not in check:
            break


def _ensure_bothy_accessibility(adb: str, serial: str) -> None:
    svc = "cc.noharry.bothy/cc.noharry.agent.androiduse.AndroidUseAccessibilityService"
    cur = subprocess.run(
        [adb, "-s", serial, "shell", "settings", "get", "secure", "enabled_accessibility_services"],
        capture_output=True,
        text=True,
        check=False,
    ).stdout.strip()
    parts = [p for p in cur.split(":") if p and p != "null"]
    if svc not in parts:
        parts.append(svc)
        joined = ":".join(parts)
        subprocess.run(
            [adb, "-s", serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", joined],
            check=False,
        )
    subprocess.run([adb, "-s", serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1"], check=False)


def main() -> None:
    from absl import logging
    from android_world import registry, suite_utils
    from android_world.env import env_launcher
    from android_world.task_evals.information_retrieval.information_retrieval import InformationRetrieval

    logging.set_verbosity(logging.WARNING)
    adb = shutil.which("adb") or os.path.expanduser("~/Library/Android/sdk/platform-tools/adb")

    tr = registry.TaskRegistry()
    aw_registry = tr.get_registry(tr.ANDROID_WORLD_FAMILY)
    env = None
    active_task = None
    active_serial = "emulator-5554"
    endpoint = None

    def teardown():
        nonlocal active_task, env
        task, active_task = active_task, None
        if env is not None and task is not None:
            try:
                task.tear_down(env)
                env.interaction_cache = ""
            except Exception:
                previous, env = env, None
                previous.close()
                raise

    def get_env(console_port: int, grpc_port: int):
        nonlocal env, active_serial, endpoint
        if env is not None and endpoint != (console_port, grpc_port):
            env.close()
            env = None
        endpoint = (console_port, grpc_port)
        active_serial = f"emulator-{console_port}"
        if env is None:
            env = env_launcher.load_and_setup_env(
                console_port=console_port,
                emulator_setup=False,
                freeze_datetime=False,
                adb_path=adb,
                grpc_port=grpc_port,
            )
        return env

    for raw in sys.stdin:
        line = raw.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
            cmd = req.get("cmd")
            if cmd == "list":
                seed = int(req.get("seed", 30))
                suite = suite_utils.create_suite(aw_registry, n_task_combinations=1, seed=seed)
                out = []
                for name in sorted(suite.keys()):
                    t = suite[name][0]
                    out.append({"name": name, "goal": t.goal, "complexity": float(getattr(t, "complexity", 1.0))})
                _emit({"ok": True, "tasks": out})
            elif cmd == "init":
                task_name = str(req["task_name"])
                seed = int(req.get("seed", 30))
                console_port = int(req.get("console_port", 5554))
                grpc_port = int(req.get("grpc_port", 8554))
                teardown()
                _ensure_emulator_network(adb, f"emulator-{console_port}")
                e = get_env(console_port, grpc_port)
                suite = suite_utils.create_suite(
                    aw_registry,
                    n_task_combinations=1,
                    seed=seed,
                    tasks=[task_name],
                )
                active_task = suite[task_name][0]
                e.reset(go_home=True)
                e.interaction_cache = ""
                active_task.initialize_task(e)
                _ensure_bothy_accessibility(adb, active_serial)
                _emit(
                    {
                        "ok": True,
                        "task_name": task_name,
                        "goal": active_task.goal,
                        "qa": isinstance(active_task, InformationRetrieval),
                        "clock": _sync_host_clock(adb, active_serial),
                        "complexity": float(getattr(active_task, "complexity", 1.0)),
                    }
                )
            elif cmd == "eval":
                if env is None or active_task is None:
                    _emit({"ok": False, "error": "no active task to evaluate"})
                    continue
                eval_error: str | None = None
                try:
                    score = _evaluate(active_task, env, req.get("answer"), isinstance(active_task, InformationRetrieval))
                except Exception as eval_err:
                    score = 0.0
                    eval_error = f"{type(eval_err).__name__}: {eval_err}"
                finally:
                    teardown()
                payload_out: dict[str, Any] = {"ok": True, "score": score, "passed": score >= 1.0}
                if eval_error:
                    payload_out["eval_error"] = eval_error
                _emit(payload_out)
            elif cmd == "abort":
                teardown()
                _emit({"ok": True})
            elif cmd == "close":
                teardown()
                if env is not None:
                    try:
                        env.close()
                    except Exception:
                        pass
                    env = None
                _emit({"ok": True})
                break
            else:
                _emit({"ok": False, "error": f"unknown cmd: {cmd}"})
        except Exception as err:
            _emit({"ok": False, "error": str(err), "traceback": traceback.format_exc()[-1200:]})


if __name__ == "__main__":
    _PROTO_OUT = _protocol_output()
    main()
