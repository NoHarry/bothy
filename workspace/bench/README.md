# `bothy-bench` — Unified Inspect AI Harness Benchmark Suite

Unified evaluation harness for **Android Agent Runtime** (JVM) and **Bothy** (Android device / emulator), built on [Inspect AI](https://inspect.aisi.org.uk/) and backed by `android-agent-runtime/tools/harness_metrics.py`.

## Architecture

- **One Runner (`Inspect AI`)**: unified CLI (`inspect eval`), log format (`.eval`), and trajectory viewer (`inspect view`).
- **Two Solvers**:
  - `jvm_runtime_solver`: drives `android-agent-runtime/samples/bench-jvm` on plain JVM (zero APK/device overhead, fast A/B iteration on Loop / Compaction / Prompt Caching / MCP / Holding Cost).
  - `bothy_device_solver`: drives a debug Bothy APK on a real Android device or emulator over `adb forward tcp:8791 localabstract:bothy` JSON-RPC v3, fetches `metrics-export.v1.json` via `session/exportMetrics`, captures `dumpsys meminfo` PSS, and snapshots `bothy-playground` state.
- **One Telemetry Layer (`.flog` + `session/exportMetrics` → `metrics.py`)**: extracts weighted cost $\tau$, efficiency $\eta = W / M\tau$, prompt-cache hit rate, RFC 6901 JSON Pointer prefix divergence, TTFT P50/P95, tool counts, and paired bootstrap 95% CI A/B verdicts.

## Setup

```bash
# 1. Build the plain-JVM runner in android-agent-runtime
cd ../../../../android-agent-runtime
./gradlew :samples:bench-jvm:installDist

# 2. Sync Inspect AI Python environment
cd -
uv sync --extra dev

# 3. Check environment and connected device
uv run bothy-bench doctor --serial <device-serial>
```

## Running Suites

All external-harness runs pass `--model mockllm/model` to Inspect AI (the actual model is controlled by `-T protocol=... -T model=...` or the device's active Bothy profile).

```bash
# Offline zero-cost smoke verification (JVM + local MCP + .flog metrics)
uv run inspect eval bothy_bench/mcpmark --model mockllm/model -T protocol=mock -T suite=quick
uv run inspect eval bothy_bench/compact_bench --model mockllm/model -T protocol=mock -T suite=quick

# Live JVM MCPMark + 80-tool holding-cost benchmark (A/B direct vs search)
AGENT_API_KEY=... uv run inspect eval bothy_bench/mcpmark \
  --model mockllm/model -T protocol=openai -T model=deepseek-chat -T base_url=https://api.deepseek.com/v1 \
  -T backend_tools=direct -T noise_tools=80

# External public datasets (MCPMark / CompactBench / BEAM / MobileWorld JSONL)
uv run inspect eval bothy_bench/mcpmark --model mockllm/model -T dataset_path=/path/to/mcpmark.jsonl
uv run inspect eval bothy_bench/compact_bench --model mockllm/model -T dataset_path=/path/to/compactbench.jsonl

# Real Android device Bothy-World benchmark (deterministic Playground world-state oracle)
uv run inspect eval bothy_bench/bothy_world \
  --model mockllm/model -T serial=<device-serial> -T suite=quick

# Android GUI screen-use benchmark (agent-kit AndroidUsePlugin / MobileWorld)
uv run inspect eval bothy_bench/mobile_world \
  --model mockllm/model -T serial=<device-serial> -T suite=smoke
```

## Web Benchmark Dashboard (Recommended)

Launch the dedicated Harness Benchmark Web UI (supports one-click on-device execution over `adb forward/reverse`, live SSE logs, RFC 6901 Prefix Cache waterfall, version trends, and Paired Bootstrap A/B compare):

```bash
uv run bothy-bench ui --serial <device-serial> --port 8795 --device-reverse
# Open http://127.0.0.1:8795 on your Mac OR directly in the Android tablet browser!
```

## Comparing Two Arms (Paired Bootstrap 95% CI)

```bash
uv run bothy-bench compare logs/<baseline>.eval logs/<candidate>.eval --markdown-output report.md
uv run inspect view   # interactive trajectory explorer
```
