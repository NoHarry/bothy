# Bothy Desktop App-Server, TUI & Headless Runner

Pure Kotlin/JVM Codex-style decoupled desktop daemon and terminal UI built directly on the KMP `android-agent-runtime` (`agent-api`, `agent-runtime`, and standalone `agent-models` with 9 wire protocols and 40+ `pi-ai`-aligned providers).

## Architecture (Codex-Style JSON-RPC 2.0 Decoupling)

- `:bothy-desktop-process` (L3) shares process group startup and termination between shell, stdio MCP, and RPC clients.
- `:bothy-desktop-tools` (L2): hardened `WorkspacePathGuard` (NOFOLLOW symlink rejection, pinned root), transactional rollback `apply_patch`, session-isolated shell/process manager (`exec_command`, `write_stdin`, `poll_process`, `kill_process`, `list_processes`), and generation-isolated `StdioMcpClient`.
- `:bothy-desktop-protocol` (L2): pure JSON-RPC 2.0 wire models, codec, transports (in-process channels, stdio NDJSON, JDK 17 native Unix Domain Sockets with `0600` permissions), and typed `DesktopAppClient` — zero dependency on `agent-runtime` or `bothy-desktop-tools`.
- `:bothy-desktop-server` (L1): standalone `bothy-desktop-server` daemon (`--stdio` / `--socket <path>`), `DesktopAppServer`, `DesktopHost` (Format 4 `log.db` + `cc.noharry:agent-models`), and `DesktopSpecRunner` (executes headless benchmarks over the exact same JSON-RPC 2.0 protocol).
- `:bothy-tui` (L0): JLine 3 + Mordant interactive TUI (`chat`), single-shot CLI (`exec`), daemon launcher (`serve`), and headless benchmark runner (`run --spec ... --output ...`) talking strictly through `DesktopAppClient` (in-process, `--connect-socket <path>`, or `--connect-stdio <cmd>`).

## Desktop home

Bothy reads `~/.bothy/config.json` and stores sessions under `~/.bothy/data/`, including `log.db` and `blobs/`.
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
