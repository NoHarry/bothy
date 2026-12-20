# Bothy Desktop TUI / CLI（`@noharry/bothy`）

[English](desktop-tui.md) | **中文** · [← 返回主页](../../README.zh-CN.md)

面向 **macOS、Windows 与 Linux** 的 Codex 风格解耦终端 Agent 与无头 CLI，直接构建于 [KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime)（Maven Central `1.0.0`）之上。

<table>
  <tr>
    <td width="50%"><img src="../images/platforms/desktop-tui-home.png" alt="Bothy Desktop TUI 首页与像素小人"></td>
    <td width="50%"><img src="../images/platforms/desktop-tui-commands.png" alt="Bothy Desktop TUI 斜杠命令菜单"></td>
  </tr>
  <tr>
    <td align="center"><em>全屏 TUI 首页与工作区状态栏</em></td>
    <td align="center"><em>交互式 <code>/</code> 斜杠命令与 Skill 面板</em></td>
  </tr>
</table>

---

## 30 秒极速安装

仅需 **Node.js 18+**。`@noharry/bothy` 通过各平台 `optionalDependencies` 自动附带精简版 Eclipse Temurin 21 JRE（支持 Windows `x64`、Apple Silicon macOS `arm64`、Linux `x64` / `arm64`），**无需手动安装 Java**。

```bash
npm install -g @noharry/bothy
bothy
```

> Linux 非 root 全局安装：`npm install -g --prefix ~/.local @noharry/bothy`

### 升级与卸载

```bash
bothy update                  # 升级前自动停止后台空闲 broker，避免 Windows 文件占锁
bothy update --check          # 仅检查是否有新版本，不执行安装
npm uninstall -g @noharry/bothy
```

---

## 核心特性

- **TUI 内交互式接入模型**：无需先改配置文件，直接运行 `bothy` 并输入 `/connect` 选择供应商（DeepSeek、OpenAI、Anthropic、Google Gemini、Ollama Cloud、OpenRouter、DashScope 或自定义 OpenAI/Anthropic 兼容端点），脱敏录入 API Key（`0600` 权限保存至 `~/.bothy/config.json`）后**自动拉取该端点实时可用模型列表**。
- **丰富的斜杠命令与分层规则**：内置 `/models`、`/reasoning`、`/endpoint`、`/config`、`/status`、`/swarm`、`/worktrees`、`/undo`，自动叠加加载全局 `~/.bothy/AGENTS.md`、项目根目录 `AGENTS.md` 以及 `.agents/skills/`。
- **并行 Swarm 与独立 Git Worktree**：通过 `/swarm` 在 `~/.bothy/worktrees/` 下为并行子代理分配独立工作树，随时查看 diff 并一键合并或丢弃。
- **解耦 JSON-RPC Broker**：`bothy-desktop-server` 在 macOS/Linux 上使用仅当前用户可访问的 Unix Domain Socket，在 Windows 上使用带令牌鉴权的本地回环服务，支持多目录与同目录多窗口并发。
- **零 SQLite 与完整文件撤销**：会话使用纯 Kotlin `.flog` 二进制日志持久化（`~/.bothy/data/`），文件编辑由纯 Kotlin SHA-256 CAS 检查点记录，随时 `/undo`。
- **无头执行与评测模式**：支持 `bothy exec "..." --json` 单次脚本化执行、`bothy serve` 常驻服务模式以及 `bothy run --spec spec.json --output result.json` 评测驱动。

---

## 配置目录（`~/.bothy/`）

首次安装自动初始化 `~/.bothy/`（Windows 为 `%USERPROFILE%\.bothy\`，可通过 `BOTHY_HOME` 重定向）：

| 文件 / 目录 | 用途 |
|-------------|------|
| `config.json` | 统一 OpenCode 风格配置（模型、Provider、审批策略、MCP，权限 `0600`） |
| `config.example.json` | 全协议与各家模型端点参考模板 |
| `AGENTS.md` | 全局默认规则（项目目录存在 `AGENTS.md` 时自动叠加并优先） |
| `data/` | 纯 Kotlin `.flog` 会话日志与 CAS 文件检查点 |
| `run/` | 私有 broker socket / endpoint 与进程 PID 元数据 |

---

## 从源码构建

```bash
cd workspace/apps/desktop
./gradlew test checkDesktopBoundaries :bothy-desktop-server:installDist :bothy-tui:installDist
./bothy-tui/build/install/bothy-tui/bin/bothy-tui chat --workspace /path/to/repo
```

更多架构与协议细节见 [workspace/apps/desktop/README.md](../../workspace/apps/desktop/README.md)。
