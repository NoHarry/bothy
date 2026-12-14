# Bothy Agent 地图

此文件只做仓库总入口。进入子目录工作时，先读本文件，再读最近的局部 `AGENTS.md`；局部规则只能细化本文件，不能放宽根规则。

## 仓库定位
- 这是 **Bothy** —— [Android Agent Runtime](https://github.com/NoHarry/android-agent-runtime)（独立的 SDK 仓 `android-agent-runtime`）的平板优先演示 App，公开开源仓库（MIT）。
- 业务源码统一放在 `workspace/` 下：车机/平板版 Gradle workspace 位于 `workspace/apps/android/`（`bothy-protocol`、`bothy-server`、`bothy-app`、`bothy-voice`、`bothy-llm`、`bothy-playground`、第一方插件 `plugins/` 及 `tools/`）；独立手机版（Flutter）位于 `workspace/apps/flutter/`（`bothy_mobile`，applicationId `cc.noharry.bothy.mobile`），通过 Gradle 组合构建依赖 `workspace/apps/android/bothy-mobile-server`（共享同一 `android-agent-runtime`，包含 `agent-android-use`、`agent-device-capabilities`、`agent-app-models`、卡片/页面/记忆插件，零车机/语音/本地大模型依赖）。通用协议 `agent-app-protocol`、通用服务端 `agent-app-server`、示例 App 和 `tools/agent-plugin` 在运行时仓。模块地图见 `workspace/apps/android/AGENTS.md` 与 `workspace/apps/flutter/AGENTS.md`。
- 运行时不在本仓：`bothy-server`、`bothy-protocol` 和插件通过 `cc.noharry:agent-*` 坐标使用运行时（`gradle.properties` 的 `agentRuntimeVersion`，当前 `1.0.0-SNAPSHOT` 默认走 `mavenLocal()`；`agent-app-protocol`、`agent-app-server` 也在 `agent-bom` 里，Android 端直接依赖 KMP `cc.noharry:agent-runtime`）。如需使用本地 SDK，传入 `-PagentRuntimeDir=<目录>` 从源码构建，或用 `-PagentRuntimeRepo=<目录>` 读取本地 Maven 仓库里的构件。改运行时的代码去 SDK 仓改、在那里提交。通用服务端的第一方插件是本仓 `workspace/apps/android/plugins/` 下的源码模块（不发布，不依赖 Bothy，见 `CONSTRAINTS.md` L1）。`bothy-playground` 不依赖任何模块。
- 本仓是 harness 目标项目；`harness.yaml` 是真实配置资产，模板来源见 `harness_framework.source`。
- **这是公开仓库**：所有提交必须通过 `scripts/lint_public_hygiene.py` 门禁（身份、密钥模式、本地词表）。

## 必读顺序
1. `python scripts/agent_runtime.py next --json`：先看本地可续接 workpad/handoff。
2. `AGENTS.md`：仓库级地图和不可放宽规则。
3. 当前任务如绑定 feature 目标契约，读 `doc/features/{feature}/outputs/goal-contract.md`。
4. 最近的局部 `AGENTS.md`。
5. `CONSTRAINTS.md`、`WORKFLOW.md`、`harness.yaml`。

## 关键目录
| 路径 | 职责 | 局部规则 |
|------|------|----------|
| `workspace/apps/android/` | Bothy Android Gradle workspace（车机/平板版、`bothy-mobile-server`、插件） | `workspace/apps/android/AGENTS.md` |
| `workspace/apps/flutter/` | Bothy Mobile 独立手机版（Flutter，Android + iOS 宿主） | `workspace/apps/flutter/AGENTS.md` |
| `.agent-harness/` | 多 agent registry、skill 唯一源 | `.agent-harness/AGENTS.md` |
| `.agents/` `.claude/` `.opencode/` | skill 投影，生成目录 | 不手工编辑 |
| `.githooks/` | 本地 Git hooks 入口 | `.githooks/AGENTS.md` |
| `.review/` | commit-review 项目规则 | `.review/AGENTS.md` |
| `doc/features/` | 需求流水线产物 | `doc/AGENTS.md` |
| `docs/design/` | 长期设计文档，按需创建 | 无 |
| `harness/` | 框架组件、memory、trace、eval | `harness/AGENTS.md` |
| `scripts/` | 验证、runtime、hygiene 工具 | `scripts/AGENTS.md` |
| `templates/` | 报告与交接模板 | `templates/AGENTS.md` |

## 默认工作流
| 场景 | 默认路径 |
|------|----------|
| 日常开发/修复 | `harness-executor`，使用 local runtime workpad/handoff |
| 新功能 | `prd-review -> prd-to-design -> design-to-code -> code-to-test -> commit-review` |
| 框架升级 | `harness-upgrade plan -> owner review MANUAL -> apply -> workspace-doctor -> commit-review` |
| 提交/推送 | checkpoint 走 `commit-review` checkpoint mode；push/发布走 publish mode；不得绕过 hooks |

## 不可放宽规则
- **公开仓卫生**：不得提交任何雇主/内部项目相关的名称、域名、代号、录制数据或凭据。机制：`scripts/lint_public_hygiene.py`（提交身份必须是 NoHarry noreply；通用密钥模式扫描；如存在 ignored 的 `harness/.local/denylist.txt` 则按词表扫描暂存 diff）。词表本身永不提交。
- 提交身份必须是 `NoHarry <noharry@users.noreply.github.com>`；仓库级 git config 已固定，不得用其他身份提交。
- 业务代码只进 `workspace/`；不要在仓库根新建业务 `src/`、`tests/`。
- 运行时的通用能力（MCP 客户端、工具、会话等）属于 SDK 仓；sample 里的示例代码、具体 MCP 服务、连接池、密钥、小博人设和中文文案留在本仓，不进 SDK。
- 包名：车机/平板版代码在 `cc.noharry.bothy.protocol` / `cc.noharry.bothy.server` / `cc.noharry.bothy.app`（applicationId `cc.noharry.bothy`） / `cc.noharry.bothy.playground`；独立手机版代码在 `cc.noharry.bothy.mobile.server` / `cc.noharry.bothy.mobile`（applicationId `cc.noharry.bothy.mobile`）；第一方插件在 `plugins/` 保留 `cc.noharry.agent.appserver.*` 和 `cc.noharry.agent.device.*` 包名。依赖严格单向（`bothy-app → bothy-server`、`bothy-mobile → bothy-mobile-server`，两者均经 `agent-app-server → agent-app-protocol`），界面不碰 SDK 和服务端内部（见 `CONSTRAINTS.md` L1）；SDK 的包是 `cc.noharry.agent.*`，SDK 里不出现 bothy。
- 修改 skill 只能改 `.agent-harness/skills/src/` 和 registry，再运行 `python scripts/sync_skills.py --write`；投影目录不手工编辑。
- `CLAUDE.md` 只能是导入 `AGENTS.md` 的薄 adapter。
- durable memory 必须进入 `harness/memory/index.yaml`，含 Type、Scope、Status、Confidence、Evidence；trace/memory 内容一律使用中性表述，禁止内部上下文。
- `commit-review` 不得生成共享 `commit_log.csv` / `commit_log.xlsx`。
- 框架能力变更跟随模板版本走 `harness-upgrade`，不直接改框架文件。

## 常用命令
```bash
cd workspace/apps/android && ./gradlew :bothy-protocol:test :bothy-server:testDebugUnitTest :bothy-app:testDebugUnitTest :bothy-voice:testDebugUnitTest :bothy-llm:testDebugUnitTest :bothy-playground:testDebugUnitTest
cd workspace/apps/android && ./gradlew -Dbothy.disableVoice=true :bothy-protocol:test :bothy-server:testDebugUnitTest :bothy-app:testDebugUnitTest :bothy-llm:testDebugUnitTest :bothy-playground:testDebugUnitTest
cd workspace/apps/android && ./gradlew :bothy-app:assembleDebug :bothy-app:assembleRelease
node --test workspace/apps/android/tools/agent-relay/relay.test.cjs
python scripts/workspace_doctor.py --fix-safe --run-checks --write-trace
python scripts/agent_runtime.py next --json
python scripts/lint_public_hygiene.py
python scripts/validate.py --dry-run
python scripts/validate.py
```

## 文档索引
- 项目 README：`README.md`（英文，面向使用者）、`README.zh-CN.md`
- 第三方许可：`THIRD_PARTY_NOTICES.md`（语音模型、native 库、唤醒应答音频等提交在仓库里的第三方文件）
- 框架说明：`harness/docs/`
- 执行契约：`WORKFLOW.md`；机械约束：`CONSTRAINTS.md`

## 坑点
- 依赖 `cc.noharry:agent-*` 1.0.0 的模块（`bothy-server`、`bothy-app` 及 `plugins/`）使用 `minSdk = 26`，原生支持 `java.nio.file` 与 `java.time`，不再需要 `coreLibraryDesugaring`；运行时 session log 为 Format 4（`user_version = 2`，SQLite + `<root>/blobs/` CAS）。
- 不要把 build 产物、`local.properties` 或 `harness/.local/` 提交进仓库。
- `bothy-server` 的 provider 配置 asset 打进 APK，不得含真实 key；真实 key 走 ignored 的 `workspace/apps/android/local.properties`。
- `bothy-server` 的 `ReleaseHardeningTest` 按模块内相对路径读取服务端和 `../bothy-app` 的构建文件和 Manifest；移动或改名时同步更新。
