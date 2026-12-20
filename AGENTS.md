# Bothy Agent 地图

仓库总入口；进入子目录先读本文件与最近的局部 `AGENTS.md`（局部规则只能细化，不能放宽根规则）。

## 仓库定位与双端拆分
- **Bothy** 是 [KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime)（独立 SDK 仓）的开源演示 App（MIT）。通用运行时能力（会话、MCP、工具内核、通用插件协议）留在 SDK 仓；演示 MCP 服务、小博人设、唤醒词与中文文案留在本仓。
- **车机/平板与多端 KMP/CMP（`workspace/apps/android/`、`workspace/apps/ios/`）**：车机/平板端（`bothy-protocol`、`bothy-server`、`bothy-app`、`bothy-voice`、`bothy-llm`、`bothy-playground`）；共享纯 KMP 客户端状态机与多端 Compose UI（`bothy-client`、`bothy-ui`）和移动核心（`bothy-mobile-core`、`bothy-mobile-server`）；原生 Compose Multiplatform 独立手机版（`bothy-mobile-android`，applicationId `cc.noharry.bothy.mobile`）、薄 iOS 组装框架（`bothy-ios-framework` → `BothyMobileUi.xcframework` + `workspace/apps/ios/BothyKmp`）以及第一方源码插件 `plugins/*` 与 `tools/`。详见 `workspace/apps/android/AGENTS.md`。
- **跨仓运行时边界**：本仓通过 `cc.noharry:agent-*`（`gradle.properties` 的 `agentRuntimeVersion=1.0.0`，默认从 Maven Central 解析，`agent-bom` 对齐 3 个 KMP 1.0 库：`agent-runtime`、`agent-kit`、`agent-app-protocol`；已退役 `agent-api`、`agent-models`、`agent-store`、`agent-app-server`、`sqlite-jdbc`、`agent-app-models`、`agent-android-use`、`agent-a2a`、`agent-exec-js`）消费 SDK；本地联调传 `-PagentRuntimeDir=<目录>`、`-PagentRuntimeRepo=<目录>` 或 `-PagentRuntimeVersion=1.0.0-SNAPSHOT`（走 `mavenLocal()`）。改 SDK 代码只去 SDK 仓修改并提交。

## 必读顺序与关键目录
顺序：`python scripts/agent_runtime.py next --json` → 本文件 → 绑定 feature 的 `goal-contract.md`（如有）→ 局部 `AGENTS.md` → `CONSTRAINTS.md` / `WORKFLOW.md` / `harness.yaml`。

| 路径 | 职责 | 局部入口 |
|------|------|----------|
| `workspace/apps/android/` | 车机/平板端、KMP/CMP 共享层（`bothy-client`/`bothy-ui`/`bothy-mobile-core`）、`bothy-mobile-android`、`bothy-ios-framework` 与 `plugins/` | `workspace/apps/android/AGENTS.md` |
| `workspace/apps/ios/` | Bothy Mobile 原生 iOS 壳（`BothyKmp.xcodeproj`，链接 `BothyMobileUi.xcframework`） | `workspace/apps/ios/scripts/verify_ios.sh` |
| `workspace/apps/desktop/` | JVM 桌面端（`bothy-desktop-server` + `bothy-tui` + Compose Desktop `bothy-desktop-gui`），`BOTHY_HOME` 默认 `~/.bothy`，前端仅经 `agent-app-protocol` 与 `DesktopLauncher` 访问服务 | `workspace/apps/desktop/README.md` |
| `workspace/bench/` | Inspect AI 离线/真机评测套件 | `workspace/bench/README.md` |
| `.agent-harness/` | skill 唯一源与 registry（`.agents/` `.claude/` `.opencode/` 为投影，勿手改） | `.agent-harness/AGENTS.md` |
| `docs/design/` | 长期架构与迁移设计文档 | — |
| `harness/` / `scripts/` | 记忆索引、trace、eval 与机械门禁脚本 | `harness/AGENTS.md` / `scripts/AGENTS.md` |

## 不可放宽规则（其余机械约束见 `CONSTRAINTS.md`）
- **公开仓卫生**：严禁提交内部/雇主信息、密钥、`local.properties`、`harness/.local/` 或 `commit_log.(csv|xlsx)`；提交身份必须为 `NoHarry <noharry@users.noreply.github.com>`（仓库本地 `git config --local` 配置，`scripts/lint_public_hygiene.py` 强制门禁）。
- **目录与包边界**：业务代码只进 `workspace/`（禁止根 `src/`、`tests/`、`app/`、`lib/`）；UI 不碰 SDK 内部与服务端实现，`plugins/` 不依赖 Bothy（由 `scripts/lint_deps.py` 与 Gradle `checkModuleBoundaries` / `checkPluginsStandAlone` 强制检查）。
- **入口与技能同步**：`CLAUDE.md` 保持 `@AGENTS.md` 薄 adapter；改 skill 只改 `.agent-harness/skills/src/` 并运行 `python scripts/sync_skills.py --write`；框架升级走 `harness-upgrade`。

## 常用命令
```bash
# Android & KMP/CMP 单元测试 + 插件/模块边界 + 日志边界门禁
cd workspace/apps/android && ./gradlew :bothy-protocol:test :bothy-server:testDebugUnitTest :bothy-mobile-core:testAndroidHostTest :bothy-mobile-core:jvmTest :bothy-mobile-server:testDebugUnitTest :bothy-client:testAndroidHostTest :bothy-client:jvmTest :bothy-ui:testAndroidHostTest :bothy-ui:jvmTest :bothy-mobile-android:testDebugUnitTest :bothy-app:testDebugUnitTest :bothy-voice:testDebugUnitTest :bothy-llm:testDebugUnitTest :bothy-playground:testDebugUnitTest checkModuleBoundaries checkPluginsStandAlone
# 无语音模式回归 & 发布包构建（含 KMP iOS KLIB 编译）
cd workspace/apps/android && ./gradlew -Dbothy.disableVoice=true :bothy-protocol:test :bothy-server:testDebugUnitTest :bothy-app:testDebugUnitTest
cd workspace/apps/android && ./gradlew :bothy-app:assembleDebug :bothy-app:assembleRelease :bothy-mobile-android:assembleDebug :bothy-mobile-android:assembleRelease :bothy-ios-framework:compileKotlinIosArm64 :bothy-ios-framework:compileKotlinIosSimulatorArm64
# macOS iOS KMP 单元测试 + Xcode BothyKmpTests；Desktop 打包 + 边界校验
cd workspace/apps/ios && ./scripts/verify_ios.sh --all
cd workspace/apps/desktop && ./gradlew installDist test checkDesktopBoundaries
# Node 协议/中转测试 & Harness 全量验证
node --test workspace/apps/android/tools/agent-relay/relay.test.cjs && node --test workspace/apps/android/tools/bothy-protocol/bothy.test.mjs
python scripts/validate.py --dry-run && python scripts/validate.py
```

## 文档与核心契约
- 使用说明：`README.md` / `README.zh-CN.md`；第三方许可：`THIRD_PARTY_NOTICES.md`
- 机械约束：`CONSTRAINTS.md`；执行契约：`WORKFLOW.md`；框架文档：`harness/docs/`
- 1.0.0 运行时模块固定 `minSdk = 26`、零 `coreLibraryDesugaring`、Protocol v3 与纯 Kotlin `.flog` 会话存储（零 SQLite / `sqlite-jdbc` / 自定义 cinterop）；`ReleaseHardeningTest` 按相对路径检查跨模块约束。
