"""CLI entrypoint: `python -m bothy_bench.swebench_live`."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from .runner import SweBenchLiveConfig, run_swebench_live


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Run Bothy on SWE-bench-Live or official SWE-bench (Lite / Full).")
    parser.add_argument("--harness", choices=("swebench-live", "swebench"), default="swebench-live")
    parser.add_argument("--dataset", default="SWE-bench-Live/SWE-bench-Live")
    parser.add_argument("--split", default="lite")
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--bothy-cache-dir", type=Path, default=Path.home() / ".cache" / "bothy-linux-x64")
    parser.add_argument("--swebench-repo-dir", type=Path, default=None)
    parser.add_argument("--eval-python", type=Path, default=Path.home() / ".venvs" / "swebench-live" / "bin" / "python")
    parser.add_argument("--protocol", default="anthropic")
    parser.add_argument("--api", default="anthropic-messages")
    parser.add_argument("--model", default="deepseek-flash")
    parser.add_argument("--canonical-model", default="DeepSeek-V4.1-Flash-1214")
    parser.add_argument("--base-url", default="https://api.noharry.cc/v1")
    parser.add_argument("--api-key-env", default="ANTHROPIC_API_KEY")
    parser.add_argument("--reasoning-effort", default="max")
    parser.add_argument("--workers", type=int, default=8)
    parser.add_argument("--timeout-sec", type=int, default=1500)
    parser.add_argument("--eval-timeout-sec", type=int, default=1200)
    parser.add_argument("--manifest", type=Path, default=None)
    parser.add_argument("--limit", type=int, default=None)
    parser.add_argument("--instance-ids", nargs="+", default=None)
    parser.add_argument("--resume", action="store_true")
    parser.add_argument("--force-resume", action="store_true")
    parser.add_argument("--coding-soft-budget-tokens", type=int, default=None)
    parser.add_argument("--no-cooperative-wall-clock", action="store_true")
    parser.add_argument("--no-eval", action="store_true")
    parser.add_argument("--keep-images", action="store_true")
    args = parser.parse_args(argv)
    if args.manifest is not None and (args.limit is not None or args.instance_ids is not None):
        parser.error("--manifest cannot be combined with --limit or --instance-ids.")
    if args.harness == "swebench-live" and args.swebench_repo_dir is None:
        parser.error("--swebench-repo-dir is required when --harness=swebench-live.")

    cfg = SweBenchLiveConfig(
        harness=args.harness,
        dataset=args.dataset,
        split=args.split,
        output_dir=args.output_dir,
        bothy_cache_dir=args.bothy_cache_dir,
        swebench_repo_dir=args.swebench_repo_dir,
        eval_python=args.eval_python,
        protocol=args.protocol,
        api=args.api,
        model=args.model,
        canonical_model=args.canonical_model,
        base_url=args.base_url,
        api_key_env=args.api_key_env,
        reasoning_effort=args.reasoning_effort or None,
        workers=args.workers,
        timeout_sec=args.timeout_sec,
        eval_timeout_sec=args.eval_timeout_sec,
        eval_after_each=not args.no_eval,
        remove_image_after_eval=not args.keep_images,
        limit=args.limit,
        instance_ids=tuple(args.instance_ids) if args.instance_ids else None,
        manifest_path=args.manifest,
        resume=args.resume,
        force_resume=args.force_resume,
        cooperative_wall_clock_margin_sec=None if args.no_cooperative_wall_clock else 120,
        coding_soft_budget_tokens=args.coding_soft_budget_tokens,
    )
    metrics = run_swebench_live(cfg)
    print(json.dumps(metrics, indent=2, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
