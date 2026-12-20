# Bothy Desktop TUI & CLI (`@noharry/bothy`)

**English** | [中文](desktop-tui.zh-CN.md) · [← Back to README](../../README.md)

A Codex-inspired decoupled terminal agent and headless CLI for **macOS, Windows, and Linux**, built directly on [KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime) (`1.0.0` on Maven Central).

<table>
  <tr>
    <td width="50%"><img src="../images/platforms/desktop-tui-home.png" alt="Bothy Desktop TUI home screen with pixel mascot and model status"></td>
    <td width="50%"><img src="../images/platforms/desktop-tui-commands.png" alt="Bothy Desktop TUI interactive slash command palette"></td>
  </tr>
  <tr>
    <td align="center"><em>Full-screen TUI home screen & workspace banner</em></td>
    <td align="center"><em>Interactive <code>/</code> command & skill palette</em></td>
  </tr>
</table>

---

## Install in 30 Seconds

Only **Node.js 18+** is required. `@noharry/bothy` automatically bundles a minimal Eclipse Temurin 21 JRE via platform `optionalDependencies` on Windows (`x64`), Apple Silicon macOS (`arm64`), and Linux (`x64` / `arm64`) — **no manual Java install needed**.

```bash
npm install -g @noharry/bothy
bothy
```

> Non-root Linux global install: `npm install -g --prefix ~/.local @noharry/bothy`

### Update & Uninstall

```bash
bothy update                  # automatically stops idle background brokers before updating
bothy update --check          # check for a newer version without installing
npm uninstall -g @noharry/bothy
```

---

## Highlights

- **Interactive setup inside TUI**: launch `bothy` directly even before setting an API key, then run `/connect` to pick a provider (DeepSeek, OpenAI, Anthropic, Google Gemini, Ollama Cloud, OpenRouter, DashScope, or custom OpenAI/Anthropic-compatible endpoints), enter your key (stored with `0600` permissions in `~/.bothy/config.json`), and **auto-fetch live available models**.
- **Slash commands & layered rules**: `/models`, `/reasoning`, `/endpoint`, `/config`, `/status`, `/swarm`, `/worktrees`, `/undo`, plus automatic loading of global `~/.bothy/AGENTS.md`, project `AGENTS.md`, and `.agents/skills/`.
- **Parallel Swarm & Git worktrees**: spawn subagents or `/swarm` workers on isolated Git worktrees under `~/.bothy/worktrees/`, inspect diffs, and merge or discard cleanly.
- **Decoupled JSON-RPC broker**: `bothy-desktop-server` runs as a private owner-only Unix Domain Socket (macOS/Linux) or authenticated loopback broker (Windows), supporting concurrent windows across workspaces without lock contention.
- **Zero SQLite, full undo**: sessions persist in pure-Kotlin `.flog` binary logs (`~/.bothy/data/`) and file edits record pure-Kotlin SHA-256 CAS checkpoints (`turn/undo`, `checkpoint/list`).
- **Headless & benchmark modes**: `bothy exec "..." --json` for single-shot automation, `bothy serve` for standalone daemon mode, and `bothy run --spec spec.json --output result.json` for reproducible evaluations.

---

## Configuration (`~/.bothy/`)

First install initializes `~/.bothy/` (or `%USERPROFILE%\.bothy\` on Windows; override via `BOTHY_HOME`):

| File / Directory | Purpose |
|------------------|---------|
| `config.json` | Unified OpenCode-style model, provider, approval, and MCP configuration (`0600`) |
| `config.example.json` | Reference templates for all supported wire protocols and endpoints |
| `AGENTS.md` | Global default instructions (layered beneath project-level `AGENTS.md`) |
| `data/` | Pure-Kotlin `.flog` session logs and CAS checkpoints |
| `run/` | Private broker socket/endpoint and PID metadata |

---

## Build from Source

```bash
cd workspace/apps/desktop
./gradlew test checkDesktopBoundaries :bothy-desktop-server:installDist :bothy-tui:installDist
./bothy-tui/build/install/bothy-tui/bin/bothy-tui chat --workspace /path/to/repo
```

For full architecture and protocol details, see [workspace/apps/desktop/README.md](../../workspace/apps/desktop/README.md).
