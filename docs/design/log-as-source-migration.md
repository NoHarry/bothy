# 日志来源改造迁移说明

Bothy 使用 Android Agent Runtime **1.0.0-SNAPSHOT**（由 `workspace/apps/android/gradle.properties` 的
`agentRuntimeVersion` 指定，`-SNAPSHOT` 默认走 `mavenLocal()`，`minSdk = 26`，Format 4 CAS 日志 `log.db` + `<root>/blobs/`）。

## 构建 Bothy

```bash
cd workspace/apps/android
./gradlew :bothy-app:assembleDebug
```

开发 SDK 时可传入 `-PagentRuntimeDir=/path/to/android-agent-runtime` 使用本地源码。`bothy-playground` 仍是独立应用，无需 SDK。

## 对话数据与升级

`no_backup/app-server/log.db` 是主运行、子 agent、ACP、宿主流、附件及可重建投影的共同存储。
模型历史、会话列表、标题、条目、用量、运行证据和轨迹均由日志推出。工作区文件仍在
`files/runtime-debug-workspace/`，模型读的 `/sessions` 是投影生成的虚拟视图。

首次打开 0.6 会一次性清理 0.5 及更早版本的旧对话、旧用量、旧计划、旧 A2A 委托和旧诊断文件（不迁移、不保留 `legacy-0.5/` 归档），
同时保留所有用户偏好设置（`shared_prefs`）、模型配置、已安装插件和个人记忆（`files/user-memory/`）。
清空对话数据（clear runtime data）会重置对话历史，但保留已创建的计划及其待触发状态。升级时保留 App 数据；卸载会删除数据。复制运行中的库要一起保存 WAL 并校验快照。

| 数据 | 当前来源 |
|---|---|
| 对话、运行、条目、用量、子 agent、可靠投递 | `log.db` 的线程记录或宿主流 |
| 计划、触发历史、A2A 委托与报告 | 宿主 facts 的投影；待投递内容可在重启后恢复 |
| 卡片与选项 | 日志中的工具调用与 facts；点选先持久化再开始运行 |
| 画出的页面 | 日志中的工具参数，可重新生成页面缓存 |
| 生图与 A2A 图片 | 日志 blob；物化缓存可重建 |
| 个人记忆 | `files/user-memory/memories.json`（不向 `log.db` 写额外 `memory/*` 审计事实，工具调用与结果本身已记在线程日志中） |
| 设置、凭证、模型文件、已安装插件 | 各自的设置或文件，独立于对话日志 |

计划以宿主 facts 为来源，派生的 `plans.json` 缓存仅作只读加速（带 durable `seq`），不能反向成为日志来源。
A2A 状态完全来自宿主 facts 投影，不再写回 `a2a-delegations.json`。
连接状态通知仅在当前实时会话中展示，不向 `log.db` 写入 `app/note` 事实；网络传输诊断仅保留在内存中，不落盘。
实时和保存的条目视图都会隐藏凭证样式的值及已登记密钥，用户的人名、手机号和坐标照常显示。
已知密钥在写日志前登记，存储中也会替换；条目视图的模式过滤不改写模型历史。

## 语音和协议行为

日志层不记录任何 `voice/*` 事实，“保留语音历史”开关已移除；音频、临时识别结果和旁人语音均不进入日志与控制台日志输出。
实时语音（豆包）的纯闲聊停留在界面即时展示与有界内存上下文（最多保留近 3 轮），不写 `log.db`。
只有当语音路由调用 `ask_xiaobo` 交给小博执行时，才会携带必要上下文并在目标对话记录该轮任务。
若发起语音后对话被切换、任务未被接手或工具回传失败，会通过明确通知告知用户，不再静默丢失。
计划播报与延迟外部回复按顺序进入目标对话的模型历史；`Turns.record` 默认保留完整的引用式双方对话，
自定义 `forModel` 替换整个默认块，`Turns.recordIn` 将延迟服务回复写入指定对话且不改变选择。陪聊功能、设置和检查已移除。

协议版本为 2，条目 id 稳定且可稀疏，显示顺序以列表为准。控制台通过 `hasOlder` 和 `thread/readOlder`
分页读取旧条目；翻页不覆盖更新的实时决策、流式文字和工具结果。

## 验收边界

各实现单元有单元测试、崩溃恢复测试和独立评审证据；累计源码门禁、干净构建和设备验收分别记账。
快速设备验证不等于完成一天、一周使用或二十次真实点火断电；这些长场景需要 owner 参与，仍待执行。
本文只描述开发分支行为，不把未完成的设备验收或发布写成已完成。
