# Bothy Desktop CLI / TUI（`@noharry/bothy`）

跨平台命令行与交互式 TUI（Windows / macOS / Linux 通用，零 `.exe` 安装器，**内置精简 Temurin 21 JRE，无需手动安装 Java**）。
前置要求：仅需 **Node.js 18+**。

---

## 1. 首次安装

直接通过 npm 全局安装：

```bash
npm install -g @noharry/bothy
```

> Linux 非 root 环境如全局目录无写权限：`npm install -g --prefix ~/.local @noharry/bothy`
>
> 离线 / 内测 `.tgz` 安装：`npm install -g ./bothy-latest.tgz`

安装完成后自动建好 `~/.bothy/`（Windows 为 `%USERPROFILE%\.bothy\`），包含：
- `config.json` — 统一配置文件（OpenCode 风格，含各 Provider 端点与 API Key，不再生成额外 `auth.env` / `auth.json`）
- `AGENTS.md` — 全局默认系统指令（类 Codex `~/.codex/AGENTS.md`；当前工作目录若也有 `AGENTS.md`，会自动叠加并优先生效）
- `config.example.json` — 多端点参考模板（DeepSeek / Ollama Cloud / OpenAI / Anthropic / Gemini / DashScope / OpenRouter / 自定义中转站）
- `data/`、`run/` — 本地会话数据库与运行时目录

并全局注册 `bothy` 命令。

---

## 2. 配置方式（统一在 `config.json`，支持 TUI 内交互配置）

### 方式 A：先直接输入 `bothy` 打开，在命令行内交互配置（推荐，类 OpenCode）

即使还没填 API Key，也可以直接输入 `bothy` 进入全屏 TUI，直接按 `/` 弹出命令菜单：
- **`/connect`** — 选择内置或自定义 Provider（DeepSeek / Ollama Cloud / OpenAI / Anthropic / Google / OpenRouter / DashScope / 自定义中转站等），选择协议端点、输入 `baseURL`、脱敏输入 API Key（直接写入 `~/.bothy/config.json` 对应 `provider.<id>.options.apiKey`，权限 `0600`），并**自动拉取该端点可用模型列表**供挑选，保存后立即热生效；
- **`/models`**（别名 `/model`）— 查看/刷新实时模型列表并切换（如 `/model ollama/deepseek-v4.1-flash`）；
- **`/reasoning`**（别名 `/effort`、`/thinking`）— 调整思考强度（`default` / `none` / `low` / `medium` / `high` / `xhigh` / `max`），实时生效并显示在顶部与底部状态栏；
- **`/endpoint`**（别名 `/api`、`/protocol`）— 随时切换当前 Provider 走的协议端点（`openai-completions` / `openai-responses` / `anthropic-messages` / `google-generative-ai`）与对应 `baseURL`；
- **`/config`** — 查看当前配置与加载中的 `AGENTS.md`；支持 `/config set <key> <value>` 修改参数，或手动改完 `config.json` / `AGENTS.md` 后 `/config reload` 热重载；
- **`/status`** — 查看模型就绪状态、思考强度、配置路径与当前会话摘要。
- **多窗口并发** — 不同工作目录自动按目录分仓存储，同目录多开也会自动分配独立并发槽位，不会再出现 `LOG_LOCKED` 冲突。

### 方式 B：直接编辑 `~/.bothy/config.json`

支持 `model: "provider/model"`、`provider.<id>.options.{baseURL,apiKey,headers}`、`{env:VAR}` 环境变量插值以及 `mcp` 块：

```json
{
  "model": "ollama/deepseek-v4.1-flash",
  "approvalPolicy": "ask",
  "backendTools": "direct",
  "stream": true,
  "provider": {
    "ollama": {
      "name": "Ollama Cloud (OpenAI Chat)",
      "api": "openai-completions",
      "options": {
        "baseURL": "https://ollama.com/v1",
        "apiKey": "你的 Ollama Cloud API Key"
      },
      "models": {
        "deepseek-v4.1-flash": {
          "name": "DeepSeek v4.1 Flash (Ollama Cloud)",
          "limit": { "context": 1048576 }
        }
      }
    }
  }
}
```

完整多端点写法见同目录的 `~/.bothy/config.example.json`。

---

## 3. 分层 `AGENTS.md` 规则（类 Codex）

1. **全局默认**：`~/.bothy/AGENTS.md`（安装时自动预置，升级时保留你的修改），在所有工作目录生效；当工作目录本身没有 `AGENTS.md` 时，模型读取 `/AGENTS.md` 也会回退到这份文件。
2. **项目级规则**：在任意项目根目录放置 `AGENTS.md`，Bothy 会自动叠加加载并让项目规则在该工作目录优先生效。

---

## 4. 升级与卸载

直接从 npm 升级到最新版本（`bothy update` 会自动先停止后台空闲 broker 以避免 Windows JAR 文件占锁；完整保留 `config.json`、`AGENTS.md` 与 `data/` 下的 `.flog` 会话数据，并自动刷新 `config.example.json`）：

```bash
bothy update
# 或
npm install -g @noharry/bothy@latest
```

也可以指向本地下载的 `.tgz` 离线包升级：

```bash
# macOS / Linux 示例
bothy update ~/Downloads/bothy-latest.tgz

# Windows 示例
bothy update "C:\Users\你的用户名\Downloads\bothy-latest.tgz"
```

卸载：`npm uninstall -g @noharry/bothy`
