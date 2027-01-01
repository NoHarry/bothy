# Bothy

[![License: MIT](https://img.shields.io/badge/license-MIT-green)](LICENSE)
[![KMP Agent Runtime](https://img.shields.io/maven-central/v/cc.noharry/agent-runtime?label=runtime)](https://github.com/NoHarry/kmp-agent-runtime)
[![npm @noharry/bothy](https://img.shields.io/npm/v/%40noharry%2Fbothy?label=npm%20%40noharry%2Fbothy)](https://www.npmjs.com/package/@noharry/bothy)
[![Platforms](https://img.shields.io/badge/platforms-macOS%20%C2%B7%20Windows%20%C2%B7%20Linux%20%C2%B7%20Android%20%C2%B7%20iOS-0A7EA4)](#多端形态)

[English](README.md) | **中文**

**Bothy 是基于 [KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime)（Maven Central `cc.noharry:agent-*`）打造的跨平台 AI Agent 应用套件。** 一套纯 Kotlin 跨平台运行时、一套零 SQLite 的 `.flog` 二进制会话引擎、一套解耦 JSON-RPC 协议，原生覆盖 **Desktop TUI**、**Desktop GUI**、**Mobile（Android & iOS）** 以及 **Android 平板与车机** 四大形态。

> Bothy（苏格兰山间小屋）向所有路人开放，小博就住在里面。 · **状态：0.x，持续开发中（MIT 开源）。**

---

## 快速上手

### 桌面端 TUI / CLI（macOS、Windows、Linux）

仅需 **Node.js 18+**——`@noharry/bothy` 已按平台通过 `optionalDependencies` 自动内置精简版 Eclipse Temurin 21 JRE，**无需手动安装 Java**。

```bash
npm install -g @noharry/bothy
bothy
```

打开后输入 `/connect` 即可交互选择供应商（DeepSeek、OpenAI、Anthropic、Google Gemini、Ollama Cloud、OpenRouter、DashScope 或自定义中转站）、填写 API Key 并自动拉取实时可用模型列表；后续执行 `bothy update` 一键升级。

### 手机与平板 / 车机安装包

前往 [GitHub Releases](https://github.com/NoHarry/bothy/releases) 直接下载签名 Android APK（`bothy-mobile-*.apk`、`bothy-*.apk`、`bothy-playground-*.apk`），或在 macOS 上使用 Xcode 构建 iOS 版 `BothyKmp`。

---

## 多端形态

| 形态 | 支持平台 | 核心特性 | 详细分页文档 |
|------|----------|----------|--------------|
| **Desktop TUI / CLI**（`@noharry/bothy`） | macOS · Windows · Linux | 免装 Java 的 npm 一键安装、解耦 JSON-RPC Broker、`/connect` 自动拉取模型、`/swarm` 并行 Git Worktree、MCP、文件 CAS 撤销、无头 `exec`/`run` | **[Desktop TUI 指南 →](docs/platforms/desktop-tui.zh-CN.md)** |
| **Desktop GUI**（`bothy-desktop-gui`） | macOS · Windows · Linux | 原生 Compose Multiplatform 桌面端、多工作区侧栏与系统原生目录选择器、内联思考强度与模式切换、Context Window 弹层、与 TUI 共用本地 Broker | **[Desktop GUI 指南 →](docs/platforms/desktop-gui.zh-CN.md)** |
| **Bothy Mobile**（`bothy-mobile-*` / `BothyKmp`） | Android · iOS | 共享 Compose Multiplatform UI 与纯 KMP 内核（`BothyMobileUi.xcframework`）、Keychain/加密密钥存储、Android Use 与设备工具、零 SQLite | **[Mobile 指南 →](docs/platforms/mobile.zh-CN.md)** |
| **平板与车机演示**（`bothy-app` + `bothy-playground`） | Android 平板 & 手机 | 设备端语音唤醒（「你好小博」/「OK Bothy」）、豆包实时语音、高德多途经点导航、A2UI 调节面板、A2A 云端 Agent 委托、虚拟座舱与小家 MCP | **[平板与车机指南 →](docs/platforms/car-tablet.zh-CN.md)** |

---

## 各端实机截图展示

### 1. Desktop TUI / CLI（`@noharry/bothy`）

全屏终端编码与自动化助手，内置 `/` 交互命令面板、实时模型拉取、`/swarm` 子代理多工作树并行、MCP 服务以及分层 `AGENTS.md` / `.agents/skills/` 自动加载。→ **[查看完整 Desktop TUI 指南](docs/platforms/desktop-tui.zh-CN.md)**

<table>
  <tr>
    <td width="50%"><img src="docs/images/platforms/desktop-tui-home.png" alt="Bothy Desktop TUI 首页与像素小人"></td>
    <td width="50%"><img src="docs/images/platforms/desktop-tui-commands.png" alt="Bothy Desktop TUI 交互式斜杠命令菜单"></td>
  </tr>
  <tr>
    <td align="center"><em>全屏 TUI 首页与工作区状态栏</em></td>
    <td align="center"><em>交互式 <code>/</code> 斜杠命令与 Skill 面板</em></td>
  </tr>
</table>

### 2. Desktop GUI（`bothy-desktop-gui`）

原生 Compose Multiplatform 桌面客户端，与 TUI 共享 `~/.bothy/` 配置、会话与后台 Broker——支持系统原生目录选择、多工作区并行管理以及可点击展开的上下文用量面板。→ **[查看完整 Desktop GUI 指南](docs/platforms/desktop-gui.zh-CN.md)**

<p align="center">
  <img src="docs/images/platforms/desktop-gui.png" alt="Bothy Desktop GUI 多工作区侧栏与对话界面" width="880">
</p>

### 3. Bothy Mobile（Android & iOS）

独立轻量手机版，在 Android 与 iOS（`BothyMobileUi.xcframework`）上原生共享同一套 Compose Multiplatform 界面、纯 KMP 内核与 `.flog` 存储引擎，零车机与本地大模型包袱。→ **[查看完整 Mobile 指南](docs/platforms/mobile.zh-CN.md)**

<table>
  <tr>
    <td width="50%" align="center"><img src="docs/images/platforms/mobile-android.png" alt="Bothy Mobile Android 端界面" width="320"></td>
    <td width="50%" align="center"><img src="docs/images/platforms/mobile-ios.png" alt="Bothy Mobile iOS 端界面" width="320"></td>
  </tr>
  <tr>
    <td align="center"><em>Android 端（<code>bothy-mobile-android</code>）</em></td>
    <td align="center"><em>iOS 端（<code>BothyKmp</code>）</em></td>
  </tr>
</table>

### 4. 平板与车机演示（`bothy-app` + `bothy-playground`）

支持设备端唤醒词、豆包端到端实时语音、高德多途经点导航、A2UI 交互面板、Android Use 跨应用操作、A2A 云端 Agent 委托以及虚拟座舱 / 小家本地 MCP。
▶ **[在 B 站看 12 分钟完整演示](https://www.bilibili.com/video/BV1g1nf6uEE8)** · **[查看完整平板与车机指南（含 8 段实录动图与配置步骤）→](docs/platforms/car-tablet.zh-CN.md)**

<table>
  <tr>
    <td width="50%"><img src="docs/images/bothy-playground.jpg" alt="Bothy Playground 虚拟车机主界面"></td>
    <td width="50%"><img src="docs/images/demo-car-voice.gif" alt="在车机里说你好小博调高空调温度"></td>
  </tr>
  <tr>
    <td align="center"><em>Bothy Playground 虚拟车机与导航</em></td>
    <td align="center"><em>座舱语音唤醒与分音区控车</em></td>
  </tr>
</table>

---

## 统一架构

四端前端全部严格通过 JSON-RPC 2.0 协议（`cc.noharry:agent-app-protocol`）与本地或进程内 `AppServer` 通信，底层共享 **[KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime)**（Maven Central `cc.noharry:agent-*`）：

- **共享内核（`cc.noharry:agent-{runtime,kit,app-protocol,bom}`）**：纯 Kotlin `.flog` 二进制会话日志（全栈零 SQLite）、9 种模型线协议与 40+ 供应商适配、MCP、ACP、A2A、Swarm/Board、Markdown 记忆、分层压缩与轨迹回放。
- **桌面端（`workspace/apps/desktop/`）**：`bothy-tui`、`bothy-desktop-gui`、`bothy-desktop-server`、`bothy-desktop-protocol`、`bothy-desktop-tools`（路径防逃逸、事务 `apply_patch`、纯 Kotlin CAS 文件撤销检查点、Git Worktree、stdio MCP）、`bothy-desktop-process` 及 npm 包装层（`workspace/apps/desktop/npm/`）。
- **独立手机版与共享 UI（`workspace/apps/android/` + `workspace/apps/ios/`）**：`bothy-ui`、`bothy-client`、`bothy-mobile-core`、`bothy-mobile-server`、`bothy-mobile-android`、`bothy-ios-framework` 与 `workspace/apps/ios/BothyKmp`。
- **平板与车机（`workspace/apps/android/`）**：`bothy-app`、`bothy-server`、`bothy-protocol`、`bothy-voice`（sherpa-onnx）、`bothy-llm`（llama.cpp）、`bothy-playground`，以及可独立复用的第一方插件模块 `workspace/apps/android/plugins/`（卡片、画页面、记忆、生图、计划、A2A、设备能力）。

---

## 构建与本地校验

Bothy 按 `workspace/apps/{android,desktop}/gradle.properties` 中的 `agentRuntimeVersion` 解析 `cc.noharry:agent-*`（稳定版走 Maven Central，`-SNAPSHOT` 自动走 `mavenLocal()`）；本地联调内核源码时传入 `-PagentRuntimeDir=/path/to/kmp-agent-runtime`（或 `-PagentRuntimeRepo=<目录>`）即可。

```bash
# 桌面端 CLI / Server / GUI 单测与边界校验
(cd workspace/apps/desktop && ./gradlew test checkDesktopBoundaries installDist)

# Android 平板、独立手机版与插件独立性校验
(cd workspace/apps/android && ./gradlew assembleDebug checkModuleBoundaries checkPluginsStandAlone)

# iOS 框架编译与模拟器测试（需 macOS + Xcode）
(cd workspace/apps/ios && ./scripts/verify_ios.sh --all)

# 全仓完整校验（公开仓卫生、质量门禁、脚本与 Node 单测、Desktop、Bench、Android/KMP 编译/Lint/单测与 macOS 下的 iOS）
python3 scripts/check.py --all
```

### 环境要求

- **桌面端 CLI（`@noharry/bothy`）**：仅需 Node.js 18+（Windows x64、Apple Silicon macOS、Linux x64/arm64 均已内置精简 JRE 21）。
- **源码构建**：JDK 17+、Gradle 9.6.1、Kotlin 2.4.21、Compose Multiplatform 1.13.0、Android Gradle Plugin 9.4.1（`minSdk 26`、`compileSdk 37.1`），构建 iOS 端需 macOS 与 Xcode。

---

## 友情链接

- [LINUX DO](https://linux.do)：新的理想型社区

## 许可证

[MIT](LICENSE)。第三方组件和提交的模型文件保留各自的许可，见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
