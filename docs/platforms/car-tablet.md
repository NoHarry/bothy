# Bothy Tablet & Car Head Unit (`bothy-app` + `bothy-playground`)

**English** | [中文](car-tablet.zh-CN.md) · [← Back to README](../../README.md)

**Bothy turns an Android tablet into a personal voice assistant, and, paired with Bothy Playground, into a car head unit.** Built on [KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime), every capability goes through the runtime's public API.

<p align="center"><img src="../images/bothy-hero.jpg" alt="Bothy by a mountain bothy at dusk" width="880"></p>

▶ **[Watch the 12-minute full demo on Bilibili](https://www.bilibili.com/video/BV1g1nf6uEE8)** (in Chinese, with chapters)

| Install | The tablet becomes |
|---------|--------------------|
| **Bothy** (`bothy-app`) | A personal assistant. Say "OK Bothy" over any app: web search, plans & reminders, music/video control, operating other apps (Android Use), and delegating any request to your own cloud agent over A2A (such as Grok Bot). |
| **+ Bothy Playground** (`bothy-playground`) | A car head unit with AMap navigation on the device's own location (**Real mode**), or a simulated car cabin and smart home (**Simulated mode**). In a car mount it plans pickups, multi-stop routes, and arrival reminders. |
| **+ your car's controls as MCP** | A real head unit. Playground's virtual car is a standard MCP server (`set_climate`, `set_seat`, `set_window`, `set_trunk`, …); expose your car's interface the same way under **Connect apps** and Bothy controls the real car identically. |

---

## Try It in 5 Minutes

No development setup, just one model key. Both apps display English or Chinese following system language (or set manually in Bothy: **Settings → General → Language**).

1. **Install**: download the latest `bothy-*.apk` and optional `bothy-playground-*.apk` from [GitHub Releases](https://github.com/NoHarry/bothy/releases) onto an Android tablet or phone (Android 8.0 / API 26+, arm64).
2. **Add a DeepSeek key**: open Bothy and follow the first-run wizard. Create a key on the [DeepSeek platform](https://platform.deepseek.com/api_keys), paste it, and tap **Save and check**.
3. **(Recommended) Add a Doubao speech key**: in the [Volcano Engine Doubao speech console](https://console.volcengine.com/speech/new/setting/activate?projectName=default), under **Activation** enable **Speech Synthesis 2.0** and **End-to-end Realtime Speech**, create an API Key, and paste it. Without it, Bothy speaks using the system TTS voice.
4. **Grant permissions**: microphone and overlay are required; notification access (music control) and accessibility (Android Use) are optional.
5. **Turn on the wake word** under **Settings → Voice** (off by default), then say **"OK Bothy"** (or **"你好小博"**), or tap the floating Bothy / console mic. With Bothy Playground in front, ask it to adjust climate, open windows, or plan a route.

### Which Key Does What

| Feature | Needs |
|---------|-------|
| Conversation, tasks, web search, reminders & plans, memory, Android Use, media control, calendar, A2UI cards & panels | DeepSeek key (or any OpenAI/Anthropic-compatible provider) |
| Wake word, speech recognition | Nothing (runs on-device via sherpa-onnx) |
| Bothy's voice | Nothing (system TTS); Doubao speech key for natural voice |
| End-to-end realtime voice conversation | Doubao speech key |
| Playground's virtual car & home, weather | Nothing (weather falls back to Open-Meteo without AMap key) |
| Playground's map, navigation & place search | Your own free AMap Android key (below) |

### AMap Key (Optional, for Map & Navigation)

1. Sign in to the [AMap console](https://console.amap.com/dev/key/app), create an app under **My Apps**, and add a key for the **Android** platform.
2. Enter package `cc.noharry.bothy.playground` and, for both release and debug SHA1, `02:09:D5:0D:3B:C7:52:02:A2:1A:2E:E7:EB:01:5B:21:0D:74:13:5B` (the Releases APK signature). Self-built APKs show their own package and SHA1 under Playground settings → **AMap key**.
3. Paste the key into Playground settings → **AMap key**; it restarts and loads the map. (Self-builds can also set `AMAP_ANDROID_KEY` in `local.properties`.)

---

## Feature Demos

<p align="center"><a href="https://www.bilibili.com/video/BV1g1nf6uEE8"><img src="../images/demo-video-cover.jpg" alt="The full demo on Bilibili: Bothy's head unit on a tablet in a car at night" width="880"></a></p>

### Talk to Bothy in the Car
<p align="center"><img src="../images/demo-car-voice.gif" alt="Saying OK Bothy, I'm a bit cold in the head unit" width="880"></p>
Say "OK Bothy" and ask. It knows which seat is marked **Speaking**, so "it's hot on my side" lands on the right seat. Here "I'm a bit cold" raises climate from 24 to 28 °C. *(Real time.)*

### Plan a Multi-Stop Trip & Simulated Drive
<p align="center"><img src="../images/demo-navigation.gif" alt="Planning a two-stop route and starting simulated navigation" width="880"></p>
"Shenzhen North Station first, then Window of the World": Bothy locates places by name, routes up to 16 stops with AMap's SDK, and supports adding, removing, replacing, or reordering stops mid-drive. *(2× speed.)*

### Real Navigation with Live Flight Lookup
<p align="center"><img src="../images/demo-real-navigation.gif" alt="Real navigation mode looking up flight CZ3956 and planning airport plus late-night diner" width="880"></p>
Flip **Simulated | Real** to turn the tablet into a real head unit on live GPS. Bothy looks up flight CZ3956, warns when a diner closes before landing, and re-routes to add a hotel drop-off on the way. *(2× speed, cut; web search on.)*

### Delegate to Your Own Cloud Agent (A2A)
<p align="center"><img src="../images/demo-grok-bot.gif" alt="Delegating AI news research to paired Grok Bot over A2A" width="880"></p>
Pair your own cloud agent (e.g. Grok Bot) under **Connect apps** via the self-hosted relay in `workspace/apps/android/tools/agent-relay`. Tasks run asynchronously over A2A and Bothy reads the result back when done. *(1.5× speed.)*

### Interactive A2UI Cards & Control Panels
<p align="center"><img src="../images/demo-a2ui-panel.gif" alt="Interactive climate control panel drawn via A2UI" width="880"></p>
When a setting is faster to adjust visually, Bothy emits A2UI cards, pickers, and control panels directly on screen. *(1.6× speed.)*

### Smart Home Control & Reactive Plans
<p align="center"><img src="../images/demo-home.gif" alt="Turning on living room lights and cooling AC to 25 degrees" width="880"></p>
Playground includes a simulated flat with live drifting temperatures, motion sensors, locks, robot vacuum, and scenes so reactive plans (e.g., "turn on AC when living room exceeds 28 °C") trigger within minutes. *(1.5× speed.)*

### Operating Other Apps (Android Use)
<p align="center"><img src="../images/demo-android-use.gif" alt="Using calculator via Android Use accessibility service" width="880"></p>
With Android Use enabled, Bothy reads the screen and taps, swipes, and types in any app while showing its avatar cursor and screen-edge glow. *(1.3× speed.)*

### Developer Console & Durable Trajectory Replay
<p align="center"><img src="../images/demo-console.gif" alt="Bothy developer console and Trajectory replay" width="880"></p>
A Codex-style console tracks every tool call, token usage, cache hit rate, MCP servers, memory, skills, and replays full model/tool timelines from the durable session log. *(1.15× speed.)*

### Additional Capabilities

- **Bring your own model**: any OpenAI- or Anthropic-compatible endpoint with streaming, thinking, server-side web search, prompt caching, and live model fetching.
- **On-device LLM (`bothy-llm`)**: runs llama.cpp on Snapdragon NPU (with CPU fallback) using on-demand downloads — Gemma 4 E4B (Q4_0), Qwen3 4B Instruct 2507 (Q4_0), or MiniCPM5 2B (Q8_0, thinking).
- **Public & custom MCP servers**: one-tap open connectors (Kiwi.com flights, DeepWiki, Hugging Face Hub, Context7), keyed connectors (AMap, DiDi, McDonald's China, Luckin Coffee, Tencent Docs), or any Streamable HTTP MCP endpoint.
- **Skills, subagents & plans**: multi-day itinerary subagent fan-out, scheduled reminders, and MCP state-polling watches.
- **Offline mode**: runs fully offline with a simulated model and `bothy-server/src/main/assets/mcp/tools.json`.

---

## Bothy Playground

<p align="center"><img src="../images/bothy-playground.jpg" alt="Bothy Playground head unit showing cabin, assistant card, and navigation route" width="880"></p>

`bothy-playground` exposes a virtual cabin and virtual home as two loopback-only Streamable HTTP MCP servers (`http://127.0.0.1:8790/cabin/mcp` and `/home/mcp`), publishing live state resources (`playground://cabin/state`, `playground://home/state`).

- Open **Bothy Playground**, then connect **Virtual cabin** and **Virtual home** in Bothy's **Connect apps** (no key needed).
- Desktop MCP clients can also connect via `adb forward tcp:8790 tcp:8790`.
- The head unit takes over the assistant overlay via a signature permission, so self-built `bothy-app` and `bothy-playground` must share the same signing key.

---

## Build from Source

```bash
cd workspace/apps/android
./gradlew :bothy-app:assembleDebug
./gradlew :bothy-playground:assembleDebug   # optional virtual car & home
```

- **Local SDK co-development**: pass `-PagentRuntimeDir=/path/to/kmp-agent-runtime` (by default Gradle resolves `cc.noharry:agent-*` `1.0.0` from Maven Central).
- **Local API keys** (Git-ignored `workspace/apps/android/local.properties`):
  ```properties
  AGENT_RUNTIME_PROVIDER_PROFILE_DEEPSEEK_API_API_KEY=your-key
  ```
  Pass `-PbothyEmbedLocalKeys=none` (or `tts`) when building shareable debug APKs.
- **Consistent signing** (`local.properties`):
  ```properties
  BOTHY_SIGNING_STORE_FILE=/path/outside/repo/bothy-release.jks
  BOTHY_SIGNING_STORE_PASSWORD=...
  BOTHY_SIGNING_KEY_ALIAS=bothy
  BOTHY_SIGNING_KEY_PASSWORD=...
  ```
- **Local A2A access**: open **Settings → Connections → A2A** (or phone **Settings → Connectors and A2A → A2A**), copy the Bearer token, and send `Authorization: Bearer <token>` to `http://127.0.0.1:8766/a2a`.
- **Voice & LLM native libraries**: sherpa-onnx assets (`tools/voice/fetch_voice_assets.py`) and llama.cpp libraries are committed for arm64 devices.
- **Phone portrait & emulators**: adapts cleanly to upright phones (`< 600 dp`) and landscape tablets. On arm64 emulators, start with `-gpu swiftshader_indirect` for AMap rendering.
- **Log migration note**: see [log-as-source-migration.md](../design/log-as-source-migration.md).
