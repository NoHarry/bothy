# Bothy Desktop GUI（`bothy-desktop-gui`）

[English](desktop-gui.md) | **中文** · [← 返回主页](../../README.zh-CN.md)

面向 **macOS、Windows 与 Linux** 的原生 **Compose Multiplatform** 桌面应用，与桌面 TUI 共享同一套 `bothy-ui`、`bothy-client` 以及本地解耦 `bothy-desktop-server` 后台服务。

<p align="center">
  <img src="../images/platforms/desktop-gui.png" alt="Bothy Desktop GUI 多工作区侧栏与对话主界面" width="880">
</p>

---

## 核心特性

- **与 TUI 共享配置与会话**：共用 `~/.bothy/config.json`、`AGENTS.md`、Skills 与 `.flog` 会话记录——在终端里发起的任务可直接在桌面 GUI 查看与继续，反之亦然。
- **多工作区侧栏与系统原生目录选择器**：调用系统原生文件夹选择器（macOS Finder / Windows Explorer / Linux Portal）添加和切换项目工作区，多会话井然有序。
- **内联模型、思考强度与执行模式切换**：输入框下方直接切换 Provider/模型、调整思考深度、配置访问权限策略，并一键切换执行模式与规划模式。
- **可点击的 Context Window 弹层**：点击上下文指示环即可查看指令与工具、历史对话与剩余可用 token 占比。
- **纯粹的前后端解耦架构**：`bothy-desktop-gui` 作为薄 Compose Desktop 壳层复用 `bothy-ui` 与 `bothy-client`，严格通过 `DesktopLauncher` 和 JSON-RPC 2.0 通信，零运行时内部依赖、零 SQLite。

---

## 从源码构建与运行

需要 **JDK 17+**（Compose Multiplatform `1.13.0`、Kotlin `2.4.21`）。

```bash
cd workspace/apps/desktop

# 直接运行
./gradlew :bothy-desktop-gui:run

# 或打包独立分发目录
./gradlew :bothy-desktop-gui:installDist
./bothy-desktop-gui/build/install/bothy-desktop-gui/bin/bothy-desktop-gui
```

如需联调本地 `kmp-agent-runtime` 源码，追加参数 `-PagentRuntimeDir=/path/to/kmp-agent-runtime` 即可。
