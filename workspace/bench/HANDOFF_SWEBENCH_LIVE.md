# SWE-bench-Live Lite Server Handoff Guide (Bothy + DeepSeek-V4.1-Flash-1214)

## 1. Current Campaign Snapshot (Paused Cleanly)

- **Target Leaderboard**: [SWE-bench-Live](https://swe-bench-live.github.io/) — default flagship **`Lite`** split (**300 Python instances**, pure Pass@1, single rollout, zero outer resume loop)
- **Submission Repo**: `SWE-bench-Live/submission` (`submissions/lite/Bothy/DeepSeek-V4.1-Flash/`)
- **Completed Locally (Preserved)**: **112 / 300** (`preds=112`, `uneval=0`)
  - **Resolved**: **39 / 112 = 34.82%**
  - **Prompt Cache Hit**: **98.34%**
  - **Spent Locally**: **¥121.17** (**¥1.082 / task**)
- **Remaining**: **188 / 300** (estimated remaining cost **¥180–¥210**; estimated wall time **1.5–2.5 hours** on a 16-vCPU overseas server)
- **Local Resumable Checkpoint Tarball (gitignored, transfer via `scp`)**:
  - `workspace/bench/external/swebench-live-lite-20261222-checkpoint.tar.gz`
  - Contains `preds.json`, all 112 `trajs/<id>/{rollout_summary.json,trajectory.txt,patch.diff,metrics-export.v1.json}`, and all 112 official `eval_logs/<id>/{report.json,status.json,post_patch_log.txt}`.

---

## 2. Server Requirements (No GPU Needed)

**Zero GPU required.** All LLM calls go over HTTPS API; containers only run CPU Python `pytest` suites.

- **OS**: Ubuntu 22.04 / 24.04 x86_64
- **CPU / RAM**: **16 vCPU / 32–64 GB RAM** recommended (`--workers 12` to `16`; 8 vCPU / 32 GB works well with `--workers 8`)
- **Disk**: **300–500 GB SSD** (some ML images like `deepset-ai/haystack` are 21 GB each; runner auto-prunes unused images if free space drops below 200 GB)
- **Network**: Overseas / direct Docker Hub access (no proxy needed; eliminates 100% of local Clash pull bottlenecks)

---

## 3. One-Time Server Bootstrap

```bash
# 1. System tools (Docker, Git, JDK 17, curl, uv)
sudo apt-get update && sudo apt-get install -y docker.io git curl openjdk-17-jdk-headless
sudo usermod -aG docker "$USER"
# Re-login (or run `newgrp docker`) so `docker ps` works without sudo.
curl -LsSf https://astral.sh/uv/install.sh | sh
export PATH="$HOME/.local/bin:$PATH"

# 2. Clone bothy and build headless Bothy JARs (unbounded rounds + web tools disabled + tool ARGS trace)
git clone git@github.com:NoHarry/bothy.git ~/bothy
cd ~/bothy/workspace/apps/desktop
./gradlew :bothy-tui:installDist

# 3. Prepare host read-only /opt/bothy bundle (Linux x64 JRE + rebuilt JARs) for zero-copy Docker bind mount
mkdir -p ~/.cache/bothy-linux-x64/jre_pkg ~/.cache/bothy-linux-x64/lib ~/.cache/bothy-linux-x64/bin
curl -fsSL https://registry.npmjs.org/@noharry/bothy-jre-linux-x64/-/bothy-jre-linux-x64-21.0.13.tgz -o /tmp/bothy-jre.tgz
tar -xzf /tmp/bothy-jre.tgz -C ~/.cache/bothy-linux-x64/jre_pkg --strip-components=1
mv ~/.cache/bothy-linux-x64/jre_pkg/jre ~/.cache/bothy-linux-x64/jre
rm -rf ~/.cache/bothy-linux-x64/jre_pkg /tmp/bothy-jre.tgz
cp -a ~/bothy/workspace/apps/desktop/bothy-tui/build/install/bothy-tui/lib/. ~/.cache/bothy-linux-x64/lib/
cat > ~/.cache/bothy-linux-x64/bin/bothy-harbor <<'EOF'
#!/bin/sh
set -e
exec /opt/bothy/jre/bin/java -Dfile.encoding=UTF-8 -cp '/opt/bothy/lib/*' cc.noharry.bothy.tui.BothyTuiMainKt "$@"
EOF
chmod -R a+rX ~/.cache/bothy-linux-x64
chmod a+rx ~/.cache/bothy-linux-x64/jre/bin/java ~/.cache/bothy-linux-x64/bin/bothy-harbor
[ ! -f ~/.cache/bothy-linux-x64/jre/lib/jspawnhelper ] || chmod a+rx ~/.cache/bothy-linux-x64/jre/lib/jspawnhelper

# 4. Clone official unmodified microsoft/SWE-bench-Live evaluator & install into Python 3.12 venv
cd ~/bothy/workspace/bench
git clone --depth 1 --recursive https://github.com/microsoft/SWE-bench-Live.git external/SWE-bench-Live
uv venv --python 3.12 ~/.venvs/swebench-live
uv pip install --python ~/.venvs/swebench-live/bin/python -e external/SWE-bench-Live -e external/SWE-bench-Live/launch
```

---

## 4. Restore 112-Task Checkpoint & Resume Remaining 188 Tasks

Upload the packed checkpoint from Windows (`D:\project\bothy\workspace\bench\external\swebench-live-lite-20261222-checkpoint.tar.gz`) to the server, unpack into `jobs/`, and launch inside `tmux`:

```bash
# Unpack 112-task checkpoint (skip this step if starting a fresh 300-task run)
mkdir -p ~/bothy/workspace/bench/jobs
tar -xzf ~/swebench-live-lite-20261222-checkpoint.tar.gz -C ~/bothy/workspace/bench/jobs/

# Launch inside tmux so SSH disconnects never stop the run
tmux new -s swelive
cd ~/bothy/workspace/bench
export PYTHONPATH="$PWD/src"
export ANTHROPIC_API_KEY="<your-noharry-api-key>"

~/.venvs/swebench-live/bin/python -m bothy_bench.swebench_live \
  --dataset SWE-bench-Live/SWE-bench-Live \
  --split lite \
  --output-dir "$PWD/jobs/swebench-live-lite-20261222" \
  --bothy-cache-dir "$HOME/.cache/bothy-linux-x64" \
  --swebench-repo-dir "$PWD/external/SWE-bench-Live" \
  --eval-python "$HOME/.venvs/swebench-live/bin/python" \
  --protocol anthropic \
  --api anthropic-messages \
  --model deepseek-flash \
  --canonical-model DeepSeek-V4.1-Flash-1214 \
  --base-url https://api.noharry.cc/v1 \
  --api-key-env ANTHROPIC_API_KEY \
  --reasoning-effort max \
  --workers 12 \
  --keep-images
```

Notes:
- **Automatic Resume**: All 112 finished instances in `jobs/swebench-live-lite-20261222` are detected and skipped in <1 second.
- **Retry Any Transient Errors**: If any instance ends in `RUNNER_ERROR` after the sweep finishes, delete `jobs/swebench-live-lite-20261222/trajs/*/runner_error.txt` and re-run the exact same command with `--workers 4`.
- **Disk Hygiene**: Runner auto-prunes unused Docker images if free space drops below 200 GB; after all 300 tasks finish, run `docker image prune -af` to reclaim disk space.

---

## 5. Compliance Guarantees Built Into Runner

All `SWE-bench-Live/submission` PR audit rules are enforced mechanically by `bothy_bench.swebench_live`:
1. **Problem Statement Only**: `prompt.py` passes strictly `problem_statement` + generic SWE-bench workflow instructions (`hints_text`, `test_patch`, `FAIL_TO_PASS`, `PASS_TO_PASS`, and `patch` are never exposed).
2. **Git-Isolation Sanitizer**: Before Bothy starts in each rollout container, `_sanitize_git_future_history()` detaches `HEAD`, removes all non-HEAD refs/branches/tags/remotes/reflogs, and runs `git gc --prune=now` so future commits in official Docker images are unreachable.
3. **Web Tools Disabled**: `enableWebTools: false` in `DesktopSpecRunner` (verified `TOOL_NOT_FOUND` on `web_fetch`/`web_search`).
4. **Unbounded Single Rollout (Pass@1)**: `maxModelRounds` / `maxToolCallsPerTurn` / `maxWallClockMillis` are `null` (unbounded), no evaluation feedback loop, no best-of-N/voting.
5. **Full Auditable Trajectories**: `trajs/<instance_id>/trajectory.txt` records the initial prompt, every tool call (`TOOL` + `ARGS: <argumentsJson>` + output), final response, token usage, and extracted `git diff`.
6. **Secret Hygiene**: API key is inherited via `docker exec -e ANTHROPIC_API_KEY` (never written to `spec.json`, `trajectory.txt`, or command-line `ps` output).

---

## 6. Final Verification & Submitting PR to `SWE-bench-Live/submission`

Once all 300 tasks have `eval_logs/<id>/report.json`:

```bash
# 1. Regenerate authoritative official results.json via unmodified evaluation.py --collect-only
cd ~/bothy/workspace/bench/external/SWE-bench-Live
~/.venvs/swebench-live/bin/python -m evaluation.evaluation \
  --dataset SWE-bench-Live/SWE-bench-Live \
  --split lite \
  --platform linux \
  --patch_dir ~/bothy/workspace/bench/jobs/swebench-live-lite-20261222/preds.json \
  --output_dir ~/bothy/workspace/bench/jobs/swebench-live-lite-20261222/eval_logs \
  --workers 1 --overwrite 0 --collect-only

# 2. Fork SWE-bench-Live/submission (branch: submission) and assemble:
# submissions/lite/Bothy/DeepSeek-V4.1-Flash/
#   ├── README.md          (scaffold description, DeepSeek-V4.1-Flash-1214, reasoning_effort=max, Pass@1, MiniMax efficiency table)
#   ├── preds.json         (300 entries, model_name_or_path = "DeepSeek-V4.1-Flash-1214")
#   ├── results.json       (exact output from eval_logs/results.json above)
#   ├── logo.png           (Bothy logo for leaderboard display)
#   └── trajs/             (all 300 <instance_id>/trajectory.txt files; strip container_out/spec.json!)
```

> **Note on OpenAI Responses endpoint (`android-agent-runtime`)**: We also fixed DeepSeek `reasoning_text` replay in `android-agent-runtime` (`OpenAiResponsesProviderJson.kt` + `OpenAiProviderJson.kt` + `OpenAiReasoningReplayTest.kt`), which is kept in the `android-agent-runtime` workspace if you later want to use `openai-responses` with `reasoning_effort=max`. For this run, `anthropic-messages` (`https://api.noharry.cc/v1`) already works cleanly with `agent-kit 1.0.0` out of the box.
