# Bothy Desktop App-Server, TUI & Headless Runner

Pure Kotlin/JVM Codex-style decoupled desktop daemon and terminal UI built directly on `kmp-agent-runtime` 1.0 (`agent-runtime`, `agent-kit`, `agent-app-protocol`, aligned by `agent-bom` on Maven Central).

Install globally via npm (only Node.js 18+ required; bundles a minimal Temurin 21 JRE automatically on Windows x64, Apple Silicon macOS, and Linux x64/arm64 — no separate Java install needed; `/connect` automatically fetches live models using your saved API key, and `bothy update` stops idle background broker processes before installing to avoid Windows JAR locks):

```bash
npm install -g @noharry/bothy
bothy
```

## Architecture (Codex-Style JSON-RPC 2.0 Decoupling)

- `:bothy-desktop-process` (L3) shares process group startup and termination between shell, stdio MCP, and RPC clients.
- `:bothy-desktop-tools` (L2): hardened `WorkspacePathGuard` (NOFOLLOW symlink rejection, pinned root, external protected-root guards), guarded read-only `/host` VFS overlay when sandbox is `OFF`, transactional rollback `apply_patch` with lossless compact `modelContent` receipts, pure-Kotlin `WorkspaceCheckpointManager`/`Store` (`checkpoints.json` + SHA-256 CAS `blobs/`, zero SQLite; time-budgeted quick index with cooldown degradation and case-insensitive build-directory exclusions), per-workspace `WorkspaceResources`, `GitWorktreeBackend` (isolated Swarm writer/verifier checkouts under `$BOTHY_HOME/worktrees/`), session-isolated `/bin/bash`-preferred shell/process manager (preserving detached daemons in headless non-strict sandbox mode, Codex/Gemini-style `ALL_MINUS_SECRETS` shell env inheritance with Windows case-insensitive key deduplication, and 0ms hot-path `exec_command` in ACP/headless modes without per-command workspace scans), and generation-isolated `StdioMcpClient` (`CORE_ALLOWLIST` with Windows base keys).
- `:bothy-desktop-protocol` (L2): thin desktop extension DTOs (`turn/undo`, `checkpoint/list`, `workspace/status`, `worktree/{list,diff,integrate,discard}`) and transports (in-process channels, stdio NDJSON, JDK 17 native Unix Domain Sockets with `0600` permissions, loopback broker) over shared `cc.noharry:agent-app-protocol` (`AppClient`) — zero dependency on `agent-runtime` or `bothy-desktop-tools`.
- `:bothy-desktop-server` (L1): standalone `bothy-desktop-server` daemon (`--stdio` / `--socket <path>` / `--broker`), `DesktopProfileHost` (wrapping canonical `AppServer` + `.flog` `FlogSessionStore` + `:agent-kit` Swarm/Board/Coding/Memory/Compaction/Trajectory), `DesktopAgentsLoader` (with evidence-driven convergence guidance), `DesktopWorktreeManager`, `DesktopCheckpointExtension`, and `DesktopSpecRunner` (emitting canonical `metrics-export.v1.json`).
- `:bothy-tui` (L0): JLine 3 + Mordant interactive TUI (`chat`, featuring unified-rail layout, inclusive `inputTokens` cache-hit telemetry, `/effort`, two-gear age-bounded `TuiStreamPacer`, exact-prefix secret redaction, isolated short-screen-safe approval modals, compact bottom working dock that auto-shrinks during prose streaming, `Ctrl+B` live Channel A Swarm Board, `Ctrl+T` expandable tasks, auto-folded completed tool runs, `/swarm`, `/worktrees`, `/worktree diff|merge|discard`), single-shot CLI (`exec --export-metrics`), daemon launcher (`serve`), and headless benchmark runner (`run --spec ... --output ...`) talking strictly through `AppClient` and `DesktopLauncher`.

## Desktop home

Bothy reads `~/.bothy/config.json` (plus optional `~/.bothy/agents/*.md` and `<workspace>/.bothy/agents/*.md` profiles over built-in `explorer`/`worker`/`verifier` presets), stores `.flog` sessions under `~/.bothy/data/`, and isolates parallel Swarm Git worktrees under `~/.bothy/worktrees/<repo-id>/<swarm-id>/<member-id>/` (strictly outside both session storage and the primary checkout).
Set `BOTHY_HOME` to relocate the entire directory. A blank value uses the default. Explicit `--config`, `--storage`
and `BOTHY_STORAGE_DIR` still take precedence for their respective paths. Existing files are not moved automatically.
To reuse older sessions, point `--storage` at the previous directory.

Use `bothy-desktop-server --socket` and `bothy-tui chat --connect-socket` for the private
`run/server.sock` under this home. Both flags accept an explicit path.

## Build & Run

```bash
./gradlew test checkDesktopBoundaries :bothy-desktop-server:installDist :bothy-tui:installDist

# 1. Decoupled daemon over owner-only Unix Domain Socket (Codex-style)
: "${XDG_RUNTIME_DIR:?Set XDG_RUNTIME_DIR to a private runtime directory}"
install -d -m 0700 "$XDG_RUNTIME_DIR/bothy"
OLLAMA_API_KEY=... ./bothy-desktop-server/build/install/bothy-desktop-server/bin/bothy-desktop-server \
  --socket "$XDG_RUNTIME_DIR/bothy/server.sock" --protocol ollama_anthropic --model deepseek-v4.1-flash:1214 --workspace /path/to/repo

# 2. Connect TUI or single-shot CLI to the running daemon
./bothy-tui/build/install/bothy-tui/bin/bothy-tui chat --connect-socket "$XDG_RUNTIME_DIR/bothy/server.sock"
./bothy-tui/build/install/bothy-tui/bin/bothy-tui exec "Inspect tests" --connect-socket "$XDG_RUNTIME_DIR/bothy/server.sock" --json

# 3. Embedded one-process interactive TUI (supports any agent-models provider: openai, anthropic, google, deepseek, mistral, azure, amazon-bedrock, google-vertex, ollama_anthropic, ...)
OLLAMA_API_KEY=... ./bothy-tui/build/install/bothy-tui/bin/bothy-tui chat \
  --protocol ollama_anthropic --model deepseek-v4.1-flash:1214 --workspace /path/to/repo

# 4. Headless benchmark spec (compatible with workspace/bench `desktop_host_solver`)
./bothy-tui/build/install/bothy-tui/bin/bothy-tui run --spec spec.json --output result.json
```

## Connection and approval rules

Keep the socket in an owner-only directory for the daemon's lifetime. Clients can lower the daemon's approval policy with
`--approval` on `chat` and `exec`. Set workspace, storage, model, and tool options on the daemon. Remote clients reject
local configuration flags. Headless approval always denies actions requiring explicit human confirmation.

The chat prompt waits for each turn to finish. Enter follow-ups as ordinary messages. Live steering is available to RPC clients during a turn. Use Ctrl+C to interrupt
a running turn. Piped chat exits with a failure status if any turn failed.

Linux uses JNA and `/proc/self/fd` for pinned filesystem operations and `setsid` for process groups. POSIX hosts without
`setsid` need `/usr/bin/python3` for subprocess launch. Use the `DesktopLauncher` facade for embedded TUI startup.
Headless Harbor and SWE-bench-Live benchmark runs (`workspace/bench/src/bothy_bench/{harbor,swebench_live}/`) consume the installed TUI lib jars and expose
`coding_soft_budget_tokens`, compaction summarizer token accounting, and size-aware dynamic Docker disk-budget scheduling for cross-harness comparisons.
