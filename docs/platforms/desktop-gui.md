# Bothy Desktop GUI (`bothy-desktop-gui`)

**English** | [中文](desktop-gui.zh-CN.md) · [← Back to README](../../README.md)

A native **Compose Multiplatform** desktop application for **macOS, Windows, and Linux**, sharing `bothy-ui`, `bothy-client`, and the decoupled local `bothy-desktop-server` broker with the TUI.

<p align="center">
  <img src="../images/platforms/desktop-gui.png" alt="Bothy Desktop GUI showing multi-session sidebar, workspace switcher, and conversation view" width="880">
</p>

---

## Highlights

- **Shared local broker & sessions**: shares `~/.bothy/config.json`, `AGENTS.md`, skills, and `.flog` sessions with the CLI/TUI — start a conversation in the terminal and inspect or continue it in the GUI (and vice versa).
- **Multi-workspace sidebar**: open project folders using the **native OS folder picker** (macOS Finder / Windows Explorer / Linux portal), switch between workspaces, and manage parallel sessions cleanly.
- **Model, effort & approval controls**: switch providers and models inline, tune reasoning effort, choose approval policy, and toggle Execution vs. Plan mode directly in the composer bar.
- **Interactive context window popover**: click the context indicator to inspect token breakdown (instructions & tools, conversation, free capacity) at a glance.
- **Clean architecture**: `bothy-desktop-gui` is a thin JVM Compose host over shared `bothy-ui` and `bothy-client`, speaking strictly over JSON-RPC 2.0 via `DesktopLauncher` with zero direct dependency on runtime internals or SQLite.

---

## Build & Run from Source

Requires **JDK 17+** (Compose Multiplatform `1.13.0`, Kotlin `2.4.21`).

```bash
cd workspace/apps/desktop

# Run directly
./gradlew :bothy-desktop-gui:run

# Or build a standalone distribution
./gradlew :bothy-desktop-gui:installDist
./bothy-desktop-gui/build/install/bothy-desktop-gui/bin/bothy-desktop-gui
```

To develop against a local checkout of `kmp-agent-runtime`, pass `-PagentRuntimeDir=/path/to/kmp-agent-runtime`.
