# 约束规则

> 机械执行层。尽量把每条约束落到脚本、Gradle 任务或单测；Agent 改动代码前先查此文件。

## L0 — 不可变规则
- 不抑制类型/静态错误（禁止 `@ts-ignore`、`# type: ignore`、`@SuppressWarnings` 等无依据屏蔽）
- 不提交 secrets、credentials、API keys、`local.properties`、`harness/.local/` 或 `commit_log.(csv|xlsx)`（`scripts/lint_public_hygiene.py`）
- 不为通过测试而删除/削弱现有测试，不放宽验收条件、golden fixture、回放 oracle 或结果分类
- 脚手架/文档整理不得替代已绑定 `goal-contract.md` 的结果计数推进
- 提交前必须通过本地验证与 11 项 pre-commit hooks（不得绕过 hooks）；checkpoint 用 `commit-review` checkpoint mode，push/交付用 publish mode

## L1 — 架构规则
- **单向分层**（`harness.yaml` `architecture.layers` + `scripts/lint_deps.py`）：
  - 车机/平板端：`bothy-app`（L0，`cc.noharry.bothy.app`）→ `bothy-server`（L1，`cc.noharry.bothy.server`）→ `agent-app-server`（Protocol v3 + `.flog`）→ `agent-app-protocol`；`bothy-protocol`（L3，`cc.noharry.bothy.protocol`）纯 Kotlin/JVM，只依赖 `agent-app-protocol`。
  - 多端 KMP/CMP 前端与移动核心：`bothy-mobile-android`（L0，`cc.noharry.bothy.mobile`）、`bothy-ios-framework`（L0，`cc.noharry.bothy.ios`，输出 `BothyMobileUi.xcframework`）与 `bothy-desktop-gui`（L0，`cc.noharry.bothy.desktop.gui`）→ `bothy-ui`（L1，`cc.noharry.bothy.ui`）→ `bothy-client`（L2，`cc.noharry.bothy.client`）→ `agent-app-protocol`；Android 移动服务端 `bothy-mobile-server`（L1）与共享核心 `bothy-mobile-core`（L2，含 `bothy_mobile_core_ios`/`bothy_mobile_core_jvm` L1 宿主桥）→ `agent-app-server` → `agent-app-protocol`。
- **运行时构件与版本**：`agent-runtime`、`agent-kit`、`agent-app-protocol` 与 `agent-bom` 由运行时仓发布到 Maven Central（`workspace/apps/android/gradle.properties` 与 `workspace/apps/desktop/gradle.properties` 的 `agentRuntimeVersion=1.0.0`，`agent-bom` 对齐；仅 `-SNAPSHOT` 默认走 `mavenLocal()`，可传 `-PagentRuntimeDir` / `-PagentRuntimeRepo` 覆盖；已退役 `agent-api`、`agent-models`、`agent-store`、`agent-app-server`、`sqlite-jdbc`、`agent-app-models`、`agent-android-use`、`agent-a2a`、`agent-exec-js`、`agent-store-file`、`agent-runtime-android`）。1.0.0 依赖模块使用 `minSdk = 26`、零 `coreLibraryDesugaring`、零 SQLite（`ReleaseHardeningTest` + `MobileReleaseHardeningTest`）。
- **隔离边界**（`harness.yaml` `architecture.isolation` + Gradle `checkModuleBoundaries` / `checkPluginsStandAlone`）：
  - `bothy-app/src/main` 只使用 `cc.noharry.agent.appserver.protocol.*`、`bothy-protocol` 与 `BothyServer`（`install`/`connect`）。未获分层许可的 `cc.noharry.agent.*` 导入会阻断检查。各生产变体只能直接依赖 `bothy-server` 和 `bothy-protocol` 两个其他工程，含 `runtimeOnly`。服务端传递的运行时依赖不受此限制。
  - `bothy-server` 不导入 `cc.noharry.bothy.app` 与 Compose，除 `BothyServer` 外实现一律 `internal`。
  - `bothy-mobile-core` 与 `bothy-mobile-server` 严禁依赖 `bothy-protocol`、`bothy-server`、`bothy-voice`、`bothy-llm`、`bothy-playground`、`agent-app-plans`、`agent-app-images`、`agent-app-a2a` 或已退役的 `sqlite-jdbc`/`agent-exec-js`/`agent-a2a`/`agent-app-models`/`agent-android-use`，且不在 `BuildConfig` 内嵌任何开发密钥；`bothy-client` 与 `bothy-ui` 仅依赖 `agent-app-protocol`，严禁引用任何服务端/运行时/移动核心模块；`bothy-mobile-android` 宿主源码严禁引用 `cc.noharry.agent.*`、`cc.noharry.bothy.server.*`、`cc.noharry.bothy.protocol.*`、`cc.noharry.bothy.app.*`、`cc.noharry.bothy.mobile.core.*`（`MobileReleaseHardeningTest` + `checkModuleBoundaries`）。
  - `plugins/*` 保留 `cc.noharry.agent.*` 包名与 `api/*.api`（BCV `apiCheck`），只依赖运行时构件与彼此，绝不导入 `cc.noharry.bothy` 或其他插件包。
  - `bothy-voice`、`bothy-llm`、`bothy-playground` 不依赖运行时 SDK 或本仓其他模块。
- **API 分级与状态词汇**：主源码仅 opt-in `ExperimentalAppServerApi`、`ExperimentalAgentRuntimeApi` 与 `AppServerPluginApi`，`InternalAppServerApi` / `InternalAgentRuntimeApi` 严禁出现在任何 `src/main`（`ReleaseHardeningTest`）。宿主展示词汇留在 `bothy-protocol`；服务端只下发数据与 `Finding`，界面措辞在 `bothy-app` 中英文资源里（`FindingWordingUiTest`）。
- **日志单一来源**：会话状态统一写入纯 Kotlin `SessionStore`（`.flog` 二进制帧，零 SQLite / `log.db` / 旁路会话文件）；`checkNoConversationFiles` 检查 `plugins`、`bothy-server`、`bothy-mobile-core`、`bothy-mobile-server`、`bothy-client`、`bothy-ui`、`bothy-ios-framework`、`bothy-mobile-android`、`bothy-app`、`bothy-voice`、`bothy-llm` 与 `bothy-playground` 生产源码，仅允许经审查的 `ClassName.funcName` 级配置/密钥/缓存/资源读取豁免。

## L2 — 命名与结构规则
- Kotlin / Java：文件名与类型 `PascalCase`（协议文件可按主题聚合多个 data class），函数/属性 `camelCase`，常量 `UPPER_SNAKE_CASE`。
- Swift（`workspace/apps/ios/`）：类型与文件名 `PascalCase.swift`，方法/属性 `camelCase`；仅通过 `BothyMobileUi.xcframework` 的 `BothyIosAppHost` 门面调用 KMP。
- Python / 门禁脚本：文件名与函数 `snake_case`。
- 业务源码只放 `workspace/`；禁止仓库根目录创建 `src/`、`tests/`、`app/`、`lib/`（`scripts/lint_public_hygiene.py`）。

## L3 — 代码质量规则
- 最大文件长度：`1000` 行（覆盖 Kotlin/Java/Python/JS/TS/Swift，`scripts/lint_quality.py`）
- 最大函数长度：`50` 行（`scripts/lint_quality.py`）。`drift_gate` 按文件、所属类型或外层函数、函数名比对已有超限项，起始行可移动，长度不得超过基线。
- 禁止空 `catch` 块（`scripts/lint_quality.py`；确需吞异常须写明原因注释）
- 生产代码禁止 `System.out.println` 与裸 `println(`（`scripts/lint_quality.py`）
- 所有 `ModelClient`/`ToolProvider`/`ExecEngine`/`McpClientProvider` 实现显式声明 `override val providerConcurrency`；Android `src/main` 正则字面量必须转义 `}`（`ReleaseHardeningTest`）
- 打包资产 `model-provider-profiles.json` 不得包含非空 `apiKey`（`ReleaseHardeningTest`）

## L4 — 技能与执行流程规则
- `ref-to-design` → `design-to-code` → `code-to-test` → `commit-review` 顺序推进；长期设计写 `docs/design/{area}/`，feature 产物放 `doc/features/{feature}/outputs/`。
- 日常开发用 `scripts/agent_runtime.py` 记录本地 workpad/reflection/handoff（仅写 ignored 的 `harness/.local/agent-runtime/`）。
- 绑定 `goal-contract.md` 时，每轮只以结果计数变化汇报主进度；不因降低难度改契约；连续 2 轮无进展则停止扩展并写阻塞说明。
- `workspace-doctor` 仅诊断与指引；`harness-dream` 仅生成只读报告；`hook_bus` 当前保持 dry-run。

## L5 — Harness 维护与同步规则
- 长期经验追加到 `harness/memory/*.md` 并同步 `harness/memory/index.yaml`（含 Type/Scope/Status/Confidence/Evidence；`local` 仅放 `harness/.local/`；`scripts/lint_memory.py` 强制校验）。Memory 条目仅追加、注明来源、可操作。
- skill 唯一源为 `.agent-harness/skills/src/` + registry（项目自有 skill 用 `registry.project.yaml`，不得覆盖模板同名 skill），修改后跑 `python scripts/sync_skills.py --write`；投影目录 `.agents/`/`.claude/`/`.opencode/` 勿手改。
- `CLAUDE.md` 保持 `@AGENTS.md` 薄 adapter；根 `AGENTS.md` 不超过 120 行（`scripts/lint_agent_entrypoints.py`）。框架能力升级走 `harness-upgrade`。
- `workspace/`、`scripts/`、构建配置或工作流变更时，必须同步更新至少一项 harness 上下文文档（`AGENTS.md`、`CONSTRAINTS.md`、`workspace/apps/*/AGENTS.md`、`harness.yaml`、`docs/`、`harness/memory/` 等），由 `scripts/validate_harness_sync.py` 与 `.review/rules/harness-sync.md` 检查。

## 机械门禁清单
- **Pre-commit（11 项，`.githooks/pre-commit`）**：`lint_public_hygiene.py`、`sync_skills.py --check`、`lint_agent_entrypoints.py`、`lint_harness_config.py`、`lint_goal_contract.py`、`lint_prd_review_signoff.py`、`validate_workflow.py`、`validate_harness_sync.py`、`lint_memory.py`、`lint_deps.py --warn-on-unresolved`、`lint_quality.py`
- **Android Gradle 门禁**：`checkPluginsStandAlone`（串联 `checkNoConversationFiles` + `testConversationFileRules` + `checkModuleBoundaries`）、`:agent-*:apiCheck`、`:agent-device-capabilities:testWithoutAppServer`、`SchemaFilesTest`、`ProtocolRoutesTest`、`FindingWordingUiTest`、`ReleaseHardeningTest`、`MobileReleaseHardeningTest`
- **iOS / Desktop / Node / Python 门禁**：`workspace/apps/ios/scripts/verify_ios.sh`（macOS 上运行 KMP `iosSimulatorArm64Test` + `BothyMobileUi.xcframework` + Xcode `BothyKmpTests`；全平台 Android 任务同时校验 iOS KLIB 编译）、`workspace/apps/desktop`（`installDist` + `test` + `checkDesktopBoundaries`）、`scripts/test_*.py`、`tools/agent-relay/relay.test.cjs`、`tools/bothy-protocol/bothy.test.mjs`
- **统一入口**：`python scripts/validate.py`（`build` → `lint-arch` → `test` → `verify`）
