"""Unified CLI for environment diagnostics, Inspect log export, and paired bootstrap A/B comparison."""

from __future__ import annotations

import argparse
import asyncio
import json
from pathlib import Path
import subprocess

from .environments.playground import PlaygroundClient
from .metrics import compare_eval_logs, export_eval_log_to_arm
from .paths import bench_jvm_bin, runtime_repo_root
from .solvers.bothy_device import BothyProtocolClient, ensure_bothy_socket


def _cmd_doctor(serial: str | None, port: int, playground_port: int) -> int:
    report: dict[str, object] = {}
    report["runtime_repo"] = str(runtime_repo_root())
    jvm_bin = bench_jvm_bin()
    report["bench_jvm_bin"] = str(jvm_bin)
    report["bench_jvm_ready"] = jvm_bin.is_file()

    adb_out = subprocess.run(["adb", "devices", "-l"], capture_output=True, text=True, check=False).stdout.strip()
    report["adb_devices"] = adb_out.splitlines()

    if serial:
        try:
            pg = PlaygroundClient(serial, local_port=playground_port)
            pg.ensure_running(wait_seconds=10.0)
            pg_state = pg.read_state()
            report["playground_reachable"] = True
            report["playground_user_at"] = pg_state.get("user_at")
        except Exception as err:
            report["playground_reachable"] = False
            report["playground_error"] = str(err)

        async def check_bothy() -> dict[str, object]:
            await ensure_bothy_socket(serial, local_port=port, wait_seconds=10.0)
            client = BothyProtocolClient(port=port)
            try:
                res = await client.connect(approvals=False)
                sections = {s["type"]: s for s in (res.get("snapshot") or {}).get("sections", []) if "type" in s}
                model = sections.get("model", {})
                return {
                    "bothy_socket_reachable": True,
                    "server_info": res.get("serverInfo"),
                    "protocol_version": res.get("protocolVersion"),
                    "active_model": {
                        "provider": model.get("providerLabel"),
                        "model": (model.get("configEditor") or {}).get("model"),
                    },
                }
            finally:
                await client.close()

        try:
            report.update(asyncio.run(check_bothy()))
        except Exception as err:
            report["bothy_socket_reachable"] = False
            report["bothy_socket_error"] = str(err)

    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="bothy-bench", description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    doc = sub.add_parser("doctor", help="Check runtime binary, adb device, Playground, and Bothy socket")
    doc.add_argument("--serial", help="Android device serial")
    doc.add_argument("--port", type=int, default=8791)
    doc.add_argument("--playground-port", type=int, default=8790)

    exp = sub.add_parser("export", help="Export an Inspect AI .eval log to arm JSON")
    exp.add_argument("eval_log", type=Path)
    exp.add_argument("--output", type=Path)

    cmp_p = sub.add_parser("compare", help="Compare baseline and candidate .eval logs or arm JSON files")
    cmp_p.add_argument("baseline", type=Path)
    cmp_p.add_argument("candidate", type=Path)
    cmp_p.add_argument("--epsilon", type=float, default=0.05)
    cmp_p.add_argument("--resamples", type=int, default=2000)
    cmp_p.add_argument("--seed", type=int, default=42)
    cmp_p.add_argument("--json-output", type=Path)
    cmp_p.add_argument("--markdown-output", type=Path)

    ui_p = sub.add_parser("ui", help="Start the Bothy Harness Benchmark Web Dashboard")
    ui_p.add_argument("--host", default="127.0.0.1")
    ui_p.add_argument("--port", type=int, default=8795)
    ui_p.add_argument("--serial", help="Default Android device serial")
    ui_p.add_argument("--device-reverse", action="store_true", help="Expose dashboard on device via adb reverse")
    ui_p.add_argument("--logs-dir", type=Path, help="Override logs directory")

    res_p = sub.add_parser("resume", help="Resume an interrupted or failed .eval log without re-running completed samples")
    res_p.add_argument("eval_log", type=Path)

    args = parser.parse_args(argv)
    if args.command == "doctor":
        return _cmd_doctor(args.serial, args.port, args.playground_port)
    if args.command == "resume":
        import sys

        inspect_bin = str(Path(sys.executable).parent / "inspect")
        return subprocess.run(
            [inspect_bin, "eval-retry", str(args.eval_log), "--log-dir", str(args.eval_log.parent), "--display", "plain"]
        ).returncode
    if args.command == "ui":
        import uvicorn
        from .dashboard.server import create_app

        if args.device_reverse and args.serial:
            subprocess.run(["adb", "-s", args.serial, "reverse", f"tcp:{args.port}", f"tcp:{args.port}"], check=False)
        app = create_app(logs_dir=args.logs_dir, default_serial=args.serial)
        uvicorn.run(app, host=args.host, port=args.port, log_level="info")
        return 0
    if args.command == "export":
        data = export_eval_log_to_arm(args.eval_log)
        encoded = json.dumps(data, ensure_ascii=False, indent=2) + "\n"
        if args.output:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(encoded, encoding="utf-8")
        else:
            print(encoded, end="")
        return 0

    result, md = compare_eval_logs(
        args.baseline,
        args.candidate,
        epsilon=args.epsilon,
        resamples=args.resamples,
        seed=args.seed,
    )
    if args.json_output:
        args.json_output.parent.mkdir(parents=True, exist_ok=True)
        args.json_output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if args.markdown_output:
        args.markdown_output.parent.mkdir(parents=True, exist_ok=True)
        args.markdown_output.write_text(md, encoding="utf-8")
    else:
        print(md, end="")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
