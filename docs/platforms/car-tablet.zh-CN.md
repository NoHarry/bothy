# Bothy 平板与车机演示（`bothy-app` + `bothy-playground`）

[English](car-tablet.md) | **中文** · [← 返回主页](../../README.zh-CN.md)

**Bothy 把一台 Android 平板变成能对话的个人助手；装上 Bothy Playground，它就是一台车机。** 它是 [KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime) 的全能力演示，助手小博做的每件事都走运行时的公开 API。

<p align="center"><img src="../images/bothy-hero.jpg" alt="小博在黄昏的山间小屋旁" width="880"></p>

▶ **[在 B 站看 12 分钟完整演示](https://www.bilibili.com/video/BV1g1nf6uEE8)**（带章节）

| 安装 | 平板变成 |
|------|----------|
| **Bothy**（`bothy-app`） | 个人助手。在任何 App 上说「你好小博」或「OK Bothy」：联网查资料、做计划和提醒、播放暂停音乐和视频、替你操作别的 App（Android Use），还能把你的任何要求转交给你自己的云端 agent（如 Grok Bot）。 |
| **+ Bothy Playground**（`bothy-playground`） | 带高德导航的车机：真实模式用设备自己定位导航；模拟模式提供一辆模拟的车和一个模拟的家。架到车上，接人、途经点、到达提醒它都能安排。 |
| **+ 你自己的控车接口（封装成 MCP）** | 真正的车机。Playground 的虚拟车本身就是一个标准 MCP 服务（`set_climate`、`set_seat`、`set_window`、`set_trunk`……）；把真车控车接口同样暴露出来，在「连接应用」里添加即可像控虚拟车一样控真车。 |

---

## 5 分钟上手

不用装开发环境，只要一个模型 key。界面跟随系统语言显示中文或英文，也可在 Bothy 的「设置 → 通用 → 语言」里手动切换。

1. **下载安装**：到 [GitHub Releases](https://github.com/NoHarry/bothy/releases) 下载最新的 `bothy-*.apk`（小博）和可选的 `bothy-playground-*.apk`（虚拟车机），装到 Android 平板或手机（Android 8.0 / API 26 以上，arm64）。
2. **填 DeepSeek key**：打开 Bothy 跟随引导向导，到 [DeepSeek 开放平台](https://platform.deepseek.com/api_keys) 创建 API key 粘贴并点「保存并检查」。
3. **（推荐）填豆包语音 key**：在[火山引擎豆包语音控制台](https://console.volcengine.com/speech/new/setting/activate?projectName=default)「开通管理」里开通「语音合成2.0」和「端到端实时语音」，在左侧「API Key」创建 key 粘贴进去即可获得自然人声和端到端语音对话；不填则使用系统自带语音。
4. **开权限**：麦克风、悬浮窗必需；通知使用权（控制音乐）、无障碍（Android Use 操作其他 App）可选。
5. **在「设置 → 语音」打开唤醒词**（默认关闭），说**「你好小博」**或**「OK Bothy」**即可唤醒；也可点击悬浮小博或控制台麦克风。把 Bothy Playground 放在前台即可在虚拟车机里控空调、开车窗、规划路线。

### 哪个功能需要哪个 key

| 功能 | 需要 |
|------|------|
| 对话、办事、联网搜索、提醒和计划、记忆、操作别的 App、媒体控制、日历、A2UI 卡片和面板 | DeepSeek key（或任意 OpenAI/Anthropic 兼容服务） |
| 唤醒词、语音识别 | 不需要（通过 sherpa-onnx 在设备端运行） |
| 小博说话 | 不需要（系统语音）；填了豆包语音 key 声音更自然 |
| 端到端语音对话 | 豆包语音 key |
| Playground 的虚拟车、虚拟家、天气 | 不需要（无高德 key 时天气回退 Open-Meteo） |
| Playground 的地图、导航、搜地点 | 你自己的免费高德 Android key（见下） |

### 高德 key（可选，地图和导航用）

1. 登录[高德开放平台控制台](https://console.amap.com/dev/key/app)，「我的应用」→ 创建新应用 →「添加 Key」，选择 **Android 平台**。
2. PackageName 填 `cc.noharry.bothy.playground`，发布版与调试版 SHA1 均填 `02:09:D5:0D:3B:C7:52:02:A2:1A:2E:E7:EB:01:5B:21:0D:74:13:5B`（Releases 官方签名）。自己编译的包可在 Playground 设置 →「高德 key」一键复制自己的包名与 SHA1。
3. 粘贴到 Playground 设置 →「高德 key」保存，自动重启后地图即出现（自编译也可写进 `local.properties` 的 `AMAP_ANDROID_KEY`）。

---

## 演示亮点

<p align="center"><a href="https://www.bilibili.com/video/BV1g1nf6uEE8"><img src="../images/demo-video-cover.jpg" alt="B 站 12 分钟完整演示封面" width="880"></a></p>

### 在车里和小博说话
<p align="center"><img src="../images/demo-car-voice.gif" alt="在车机里说「你好小博，我有点冷」调高空调温度" width="880"></p>
识别声源座位（标着「说话中」的座位），「我这边好热」会精准落到对应座椅；这里一句「我有点冷」直接把空调从 24 度调到 28 度。*（原速）*

### 规划多途经点行程并模拟行驶
<p align="center"><img src="../images/demo-navigation.gif" alt="规划深圳北站与世界之窗路线并开始模拟行驶" width="880"></p>
「先去深圳北站，再去世界之窗」：支持最多 16 个途经点、行驶中动态加删改序，以及沿途模糊搜索。*（2 倍速）*

### 真实导航与航班联动规划
<p align="center"><img src="../images/demo-real-navigation.gif" alt="真实模式查询航班 CZ3956 并规划接机、酒店与深夜食堂" width="880"></p>
右上角切到「真实」即变身真实高德导航车机：联网查到航班凌晨 01:10 落地、识别食堂营业时间并在路上插入酒店放行李。*（2 倍速，有剪辑）*

### 经 A2A 转交给你自己的云端 Agent
<p align="center"><img src="../images/demo-grok-bot.gif" alt="经 A2A 委托配对的 Grok Bot 查询最新 AI 资讯" width="880"></p>
通过 `workspace/apps/android/tools/agent-relay` 自部署中转配对个人云端 Agent（如 Grok Bot），异步委托复杂任务并在完成后语音播报与卡片汇总。*（1.5 倍速）*

### A2UI 交互卡片与调节面板
<p align="center"><img src="../images/demo-a2ui-panel.gif" alt="小博绘制空调调节面板并拖动调温" width="880"></p>
文字说不清时直接画交互面板（A2UI），拖一拖、点确定即刻回传执行。*（1.6 倍速）*

### 虚拟小家与动态条件计划
<p align="center"><img src="../images/demo-home.gif" alt="控制客厅开灯与空调降温" width="880"></p>
房间温度与传感器读数实时变化，「客厅超过 28 度就开空调」等状态监听计划几分钟内自动触发。*（1.5 倍速）*

### 操作其他 App（Android Use）
<p align="center"><img src="../images/demo-android-use.gif" alt="通过 Android Use 无障碍操作计算器计算 23 乘以 47" width="880"></p>
开启无障碍后读取任意 App 屏幕并点击、滑动、输入，头像实时提示落点。*（1.3 倍速）*

### 开发者控制台与持久化轨迹回放
<p align="center"><img src="../images/demo-console.gif" alt="Bothy 控制台与 Trajectory 轨迹回放" width="880"></p>
Codex 风格控制台完整呈现每次工具调用耗时、token 与缓存命中，Trajectory 页可从持久化事件日志按时间轴逐条回放。*（1.15 倍速）*

### 更多能力

- **自带模型**：支持任意 OpenAI / Anthropic 兼容服务、流式输出、思考模式、服务端联网搜索、提示缓存及实时拉取模型列表。
- **设备端大模型（`bothy-llm`）**：内置 llama.cpp，优先调用骁龙 NPU（自动回退 CPU），按需下载 Gemma 4 E4B（Q4_0）、Qwen3 4B Instruct 2507（Q4_0）或 MiniCPM5 2B（Q8_0）。
- **公网与自定义 MCP**：一键接入 Kiwi.com 机票、DeepWiki、Hugging Face Hub、Context7，填 key 接入高德、滴滴、麦当劳、瑞幸、腾讯文档，或按地址添加任意 Streamable HTTP MCP。
- **Skill、子 Agent 与计划**：多日旅行规划自动派发交通/住宿/行程子 Agent，计划支持定时提醒与 MCP 状态轮询。
- **离线运行**：内置模拟模型与 `bothy-server/src/main/assets/mcp/tools.json` 示例工具，断网也可体验。

---

## Bothy Playground

<p align="center"><img src="../images/bothy-playground.jpg" alt="Bothy Playground 虚拟车机主界面" width="880"></p>

`bothy-playground` 在本机回环地址提供两个标准 Streamable HTTP MCP 服务（`http://127.0.0.1:8790/cabin/mcp` 与 `/home/mcp`），并发布实时状态资源（`playground://cabin/state`、`playground://home/state`）。

- 同时安装两个 App 后，在 Bothy「连接应用」中连接「虚拟座舱」与「虚拟小家」（无需 key）即可开始体验；电脑 MCP 客户端可通过 `adb forward tcp:8790 tcp:8790` 接入。
- 车机接管悬浮助手使用签名级权限，自编译时 `bothy-app` 与 `bothy-playground` 须使用同一签名。

---

## 从源码构建

```bash
cd workspace/apps/android
./gradlew :bothy-app:assembleDebug
./gradlew :bothy-playground:assembleDebug   # 可选：虚拟车机与小家
```

- **联调本地 SDK**：默认从 Maven Central 解析 `cc.noharry:agent-*` `1.0.0`，本地联调可传 `-PagentRuntimeDir=/path/to/kmp-agent-runtime`。
- **本地模型 Key**（写入 Git 忽略的 `workspace/apps/android/local.properties`）：
  ```properties
  AGENT_RUNTIME_PROVIDER_PROFILE_DEEPSEEK_API_API_KEY=your-key
  ```
  对外分享 debug 包时请加 `-PbothyEmbedLocalKeys=none`（或 `tts`）。
- **统一签名**（`local.properties`）：
  ```properties
  BOTHY_SIGNING_STORE_FILE=/仓库外的路径/bothy-release.jks
  BOTHY_SIGNING_STORE_PASSWORD=...
  BOTHY_SIGNING_KEY_ALIAS=bothy
  BOTHY_SIGNING_KEY_PASSWORD=...
  ```
- **本地 A2A 鉴权**：在控制台「设置 → 连接 → A2A」（或手机「设置 → 连接器与 A2A → A2A」）复制令牌，以 `Authorization: Bearer <token>` 请求 `http://127.0.0.1:8766/a2a`。
- **设备端语音与 LLM 原生库**：arm64 架构下的 sherpa-onnx 语音模型（可通过 `tools/voice/fetch_voice_assets.py` 重下校验）与 llama.cpp 库已内置在仓库中。
- **手机竖屏与模拟器**：竖屏（`< 600 dp`）与横屏平板自适应；在 arm64 模拟器上运行高德地图需附加 `-gpu swiftshader_indirect`。
- **会话日志迁移说明**：见 [log-as-source-migration.md](../design/log-as-source-migration.md)。
