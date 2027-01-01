# Bothy

[![License: MIT](https://img.shields.io/badge/license-MIT-green)](LICENSE)
[![KMP Agent Runtime](https://img.shields.io/maven-central/v/cc.noharry/agent-runtime?label=runtime)](https://github.com/NoHarry/kmp-agent-runtime)
[![npm @noharry/bothy](https://img.shields.io/npm/v/%40noharry%2Fbothy?label=npm%20%40noharry%2Fbothy)](https://www.npmjs.com/package/@noharry/bothy)
[![Platforms](https://img.shields.io/badge/platforms-macOS%20%C2%B7%20Windows%20%C2%B7%20Linux%20%C2%B7%20Android%20%C2%B7%20iOS-0A7EA4)](#platforms)

**English** | [中文](README.zh-CN.md)

**Bothy is a cross-platform AI agent suite built on [KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime) (`cc.noharry:agent-*` on Maven Central).** One pure-Kotlin multiplatform runtime, one `.flog` binary session engine (zero SQLite), and one JSON-RPC app-server protocol power **four native surfaces** across desktop terminals, desktop GUI, mobile phones, and Android tablets / car head units.

> A *bothy* is a small Scottish mountain shelter open to any traveller; Bothy lives in one. · **Status: 0.x, actively developed (MIT).**

---

## Quick Start

### Desktop TUI / CLI (macOS, Windows, Linux)

Requires only **Node.js 18+** — `@noharry/bothy` bundles a minimal Eclipse Temurin 21 JRE automatically via platform `optionalDependencies` (**no manual Java install required**).

```bash
npm install -g @noharry/bothy
bothy
```

Inside the TUI, run `/connect` to pick a model provider (DeepSeek, OpenAI, Anthropic, Google Gemini, Ollama Cloud, OpenRouter, DashScope, or any custom endpoint), paste your API key, and auto-fetch live models. Upgrade anytime with `bothy update`.

### Mobile & Tablet / Car APKs

Download signed Android APKs (`bothy-mobile-*.apk`, `bothy-*.apk`, `bothy-playground-*.apk`) from [GitHub Releases](https://github.com/NoHarry/bothy/releases), or build iOS (`BothyKmp`) on macOS with Xcode.

---

## Platforms

| Surface | Target Platforms | Highlights | Guide |
|---------|------------------|------------|-------|
| **Desktop TUI & CLI** (`@noharry/bothy`) | macOS · Windows · Linux | Zero-Java npm install, decoupled JSON-RPC broker, `/connect` live model fetch, `/swarm` parallel Git worktrees, MCP, CAS file undo, headless `exec` / `run` | **[Desktop TUI Guide →](docs/platforms/desktop-tui.md)** |
| **Desktop GUI** (`bothy-desktop-gui`) | macOS · Windows · Linux | Native Compose Multiplatform desktop app, multi-workspace sidebar with OS folder picker, inline effort/mode controls, context popover, shared local broker | **[Desktop GUI Guide →](docs/platforms/desktop-gui.md)** |
| **Bothy Mobile** (`bothy-mobile-*` / `BothyKmp`) | Android · iOS | Shared Compose Multiplatform UI & pure-KMP runtime (`BothyMobileUi.xcframework`), Keychain / EncryptedPrefs, Android Use & device tools, zero SQLite | **[Mobile Guide →](docs/platforms/mobile.md)** |
| **Tablet & Car Head Unit** (`bothy-app` + `bothy-playground`) | Android Tablet & Phone | On-device wake word ("OK Bothy" / "你好小博"), Doubao realtime voice, AMap navigation, A2UI control panels, A2A cloud agent relay, virtual car & home MCP | **[Tablet & Car Guide →](docs/platforms/car-tablet.md)** |

---

## Platform Showcase

### 1. Desktop TUI & CLI (`@noharry/bothy`)

Full-screen terminal agent with interactive `/` command palette, live model discovery, `/swarm` subagent worktrees, MCP servers, and layered `AGENTS.md` + `.agents/skills/` support. → **[Full Desktop TUI Guide](docs/platforms/desktop-tui.md)**

<table>
  <tr>
    <td width="50%"><img src="docs/images/platforms/desktop-tui-home.png" alt="Bothy Desktop TUI home screen"></td>
    <td width="50%"><img src="docs/images/platforms/desktop-tui-commands.png" alt="Bothy Desktop TUI slash command palette"></td>
  </tr>
  <tr>
    <td align="center"><em>TUI home screen &amp; workspace banner</em></td>
    <td align="center"><em>Interactive <code>/</code> command &amp; skill palette</em></td>
  </tr>
</table>

### 2. Desktop GUI (`bothy-desktop-gui`)

Compose Multiplatform desktop app sharing `~/.bothy/` config, sessions, and local broker with the TUI — open folders via the native OS picker, manage multiple workspaces, and inspect context usage interactively. → **[Full Desktop GUI Guide](docs/platforms/desktop-gui.md)**

<p align="center">
  <img src="docs/images/platforms/desktop-gui.png" alt="Bothy Desktop GUI with multi-workspace sidebar and conversation view" width="880">
</p>

### 3. Bothy Mobile (Android & iOS)

Standalone Compose Multiplatform client running the same pure-KMP runtime and `.flog` storage engine natively on Android and iOS (`BothyMobileUi.xcframework`), free of automotive or local-LLM dependencies. → **[Full Mobile Guide](docs/platforms/mobile.md)**

<table>
  <tr>
    <td width="50%" align="center"><img src="docs/images/platforms/mobile-android.png" alt="Bothy Mobile on Android" width="320"></td>
    <td width="50%" align="center"><img src="docs/images/platforms/mobile-ios.png" alt="Bothy Mobile on iOS" width="320"></td>
  </tr>
  <tr>
    <td align="center"><em>Android (<code>bothy-mobile-android</code>)</em></td>
    <td align="center"><em>iOS (<code>BothyKmp</code>)</em></td>
  </tr>
</table>

### 4. Tablet & Car Head Unit (`bothy-app` + `bothy-playground`)

Hands-free voice assistant, on-device wake word, Doubao realtime speech, AMap multi-stop navigation, A2UI panels, Android Use, A2A cloud agent delegation, and a loopback MCP virtual car & smart home.
▶ **[Watch the 12-minute demo on Bilibili](https://www.bilibili.com/video/BV1g1nf6uEE8)** · **[Full Tablet & Car Guide (with all 8 feature GIFs & setup) →](docs/platforms/car-tablet.md)**

<table>
  <tr>
    <td width="50%"><img src="docs/images/bothy-playground.jpg" alt="Bothy Playground virtual head unit"></td>
    <td width="50%"><img src="docs/images/demo-car-voice.gif" alt="Voice climate control in Bothy Playground head unit"></td>
  </tr>
  <tr>
    <td align="center"><em>Bothy Playground head unit &amp; navigation</em></td>
    <td align="center"><em>Hands-free voice &amp; seat-aware cabin control</em></td>
  </tr>
</table>

---

## Shared Architecture

Every surface talks to a local or embedded `AppServer` strictly over JSON-RPC 2.0 (`cc.noharry:agent-app-protocol`) powered by **[KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime)** (`cc.noharry:agent-*` on Maven Central):

- **Core runtime (`cc.noharry:agent-{runtime,kit,app-protocol,bom}`)**: pure-Kotlin `.flog` binary session storage (zero SQLite across the entire stack), 9 model wire protocols & 40+ providers, MCP, ACP, A2A, Swarm/Board, Markdown memory, tiered compaction, and trajectory replay.
- **Desktop (`workspace/apps/desktop/`)**: `bothy-tui`, `bothy-desktop-gui`, `bothy-desktop-server`, `bothy-desktop-protocol`, `bothy-desktop-tools` (hardened path guard, transactional `apply_patch`, pure-Kotlin CAS undo checkpoints, Git worktrees, stdio MCP), `bothy-desktop-process`, and npm CLI wrapper (`workspace/apps/desktop/npm/`).
- **Mobile & Shared UI (`workspace/apps/android/` + `workspace/apps/ios/`)**: `bothy-ui`, `bothy-client`, `bothy-mobile-core`, `bothy-mobile-server`, `bothy-mobile-android`, `bothy-ios-framework`, and `workspace/apps/ios/BothyKmp`.
- **Tablet & Car (`workspace/apps/android/`)**: `bothy-app`, `bothy-server`, `bothy-protocol`, `bothy-voice` (sherpa-onnx), `bothy-llm` (llama.cpp), `bothy-playground`, plus standalone first-party plugins in `workspace/apps/android/plugins/` (cards, pages, memory, images, plans, A2A, device capabilities).

---

## Building & Validation

Bothy resolves `cc.noharry:agent-*` at `agentRuntimeVersion` in `workspace/apps/{android,desktop}/gradle.properties` (Maven Central for releases, `mavenLocal()` for `-SNAPSHOT`). Pass `-PagentRuntimeDir=/path/to/kmp-agent-runtime` (or `-PagentRuntimeRepo=<dir>`) to develop against a local runtime checkout.

```bash
# Desktop CLI, server & GUI tests + boundary gates
(cd workspace/apps/desktop && ./gradlew test checkDesktopBoundaries installDist)

# Android apps, Mobile KMP/CMP & standalone plugin checks
(cd workspace/apps/android && ./gradlew assembleDebug checkModuleBoundaries checkPluginsStandAlone)

# iOS framework & simulator build/tests (macOS + Xcode)
(cd workspace/apps/ios && ./scripts/verify_ios.sh --all)

# Full repository verification (hygiene, quality, script & Node tests, Desktop, bench, Android/KMP build+lint+tests, iOS on macOS)
python3 scripts/check.py --all
```

### Requirements

- **Desktop CLI (`@noharry/bothy`)**: Node.js 18+ (JRE 21 bundled automatically on Windows x64, Apple Silicon macOS, Linux x64/arm64).
- **Building from source**: JDK 17+, Gradle 9.6.1, Kotlin 2.4.21, Compose Multiplatform 1.13.0, Android Gradle Plugin 9.4.1 (`minSdk 26`, `compileSdk 37.1`), plus Xcode on macOS for `workspace/apps/ios/`.

---

## Friends

- [LINUX DO](https://linux.do): a Chinese tech community

## License

[MIT](LICENSE). Third-party components and committed model files keep their own licenses; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
