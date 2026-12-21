# Android Workspace Agent Map

Bothy Gradle workspace on [KMP Agent Runtime](https://github.com/NoHarry/kmp-agent-runtime) (`cc.noharry:agent-*` at `agentRuntimeVersion=1.0.0` in `gradle.properties`, Protocol v3, pure-Kotlin `.flog` storage, zero SQLite/`sqlite-jdbc`/v2 shims, resolved from Maven Central, aligned by `agent-bom` across `agent-runtime`, `agent-kit`, and `agent-app-protocol`). Override with `-PagentRuntimeDir=<path>` (composite build), `-PagentRuntimeRepo=<dir>`, or `-PagentRuntimeVersion=1.0.0-SNAPSHOT` (`mavenLocal()`). Edit/test/commit runtime changes only in the SDK repository.

## Modules

| Module | Purpose |
|---|---|
| `bothy-protocol` | Pure Kotlin/JVM Protocol v3 extensions & client state on `agent-app-protocol`: `BothyState`, `BothyTranscript` (`ConversationItem`), voice, checks, on-device model, realtime, onboarding, 连接应用, Playground, `BothyFindingCode`, overlay card projections (`view/OverlayHud`, `view/OverlayParts`), `ProtocolMethods`, and schema generator. |
| `bothy-server` | Car/tablet server wrapping KMP 1.0 `AndroidAppServerHost` (`.flog`) + `BothyConnectionHub` with `bothyFeatures` (小博 wake/voice/realtime, Jev tool search, on-device model, checks, Playground, onboarding, 连接应用), persona, skills, subagents, and presets — all `internal` except `BothyServer` (`install`, `connect`, `wakeUp`, `resetForTests`). |
| `bothy-mobile-core` | Shared KMP library (`commonMain`, Android host target, `jvm`, `iosArm64`, `iosSimulatorArm64`) powering Bothy Mobile on Android, iOS & JVM: `MobileCatalogPlugin`, `MobileCoreConfig`, secret-isolating `MobileConfigPersistence`, `MobileTransactionPolicy`, `MobilePlugins` (unifying KMP `CardsPlugin`/`PagesPlugin`/`MemoryPlugin`), `BothyIosMobileBridge` (`IosAppServerHost` + `.flog` + `IosKeychainStore`), and `BothyJvmMobileHost` (`JvmAppServerHost`). |
| `bothy-mobile-server` | Standalone Android server (`cc.noharry.bothy.mobile.server`) for Compose Multiplatform Bothy Mobile (`:bothy-mobile-android`): wraps `:bothy-mobile-core`, `AndroidAppServerHost` (`.flog`), `CoreModelsPlugin`, `agent-kit` `AndroidUsePlugin`, `DeviceToolsPlugin`, cards, pages, memory, `ApprovalMode.ASK` defaults, and `MobileActionGate`. Zero car/voice/LLM/A2A/plans/images or retired v2/SQLite deps; never embeds `local.properties` keys. |
| `bothy-client` | Pure-KMP (`android`, `jvm`, `iosArm64`, `iosSimulatorArm64`) Protocol v3 client state machine, localization, `AppPreferences`, and transports (`InProcessJsonRpcTransport`, `TcpLineTransport`); depends strictly on `agent-app-protocol`. |
| `bothy-ui` | Shared Compose Multiplatform UI (`android`, `jvm`, `iosArm64`, `iosSimulatorArm64`) implementing adaptive `BothyApp` (chat, streaming Markdown, drawn pages, offers, questions, approvals/elicitations, settings, desktop controls); depends strictly on `:bothy-client`. |
| `bothy-ios-framework` | Thin iOS assembly module (`iosArm64`, `iosSimulatorArm64`) exporting static `BothyMobileUi.xcframework` with narrow `BothyIosAppHost` facade over `:bothy-ui`, `:bothy-client`, and `:bothy-mobile-core` for `workspace/apps/ios/BothyKmp`. |
| `bothy-mobile-android` | Standalone Compose Multiplatform Android app (`cc.noharry.bothy.mobile`, R8-minified release): hosts `BothyApp`, `BothyMobileServer`, and `AndroidDeviceCapabilitiesBridge`. |
| `bothy-app` | Protocol v3 front ends (`AppClient` + `BothyState`): tablet/head-unit console (`console/`), Stitch v2 phone screens (`phone/`), tablet/car floating card (`overlay/`), phone Live-Update assistant (`phoneassist/`), system digital assistant (`assist/`), sandboxed WebView pages (`page/`), and settings (`FrontEnd` Auto follows orientation). |
| `bothy-voice` | Standalone Mandarin voice stack (sherpa-onnx wake/ASR, DashScope ASR, Jev turn judge, echo/near-speech gates); no runtime or Bothy deps. |
| `bothy-llm` | Standalone local LLM runner (`llama-server` loopback process with per-start key, NPU→CPU, resumable SHA-256 GGUF downloads); no runtime or Bothy deps. |
| `bothy-playground` | Standalone second demo app serving virtual car cabin & flat over loopback MCP (`127.0.0.1:8790/cabin/mcp`, `/home/mcp`); no repo deps. |

## First-Party Plugins (`plugins/`)

Source modules in `plugins/<module>` keeping `cc.noharry.agent.*` packages, unit tests, and BCV snapshots (`api/<module>.api`, `apiCheck`/`apiDump`). Standalone from Bothy (`checkPluginsStandAlone`, `scripts/lint_deps.py`).

| Module | Plugin | Role |
|---|---|---|
| `agent-app-cards` | `CardsPlugin` | A2UI cards & offer picks (`show_card`) |
| `agent-app-pages` | `PagesPlugin` | `show_html` pages; rebuildable atomic cache |
| `agent-app-memory` | `MemoryPlugin` | Personal memory book (`user_memory`) |
| `agent-app-images` | `ImagesPlugin` | Generated images (`image_generate`) |
| `agent-app-plans` | `PlansPlugin` | Timed/watched plans, `PlanAlarmReceiver`, `automation-policy.json` |
| `agent-app-a2a` | `A2aPlugin` | External agent delegation over runtime `agent-kit` A2A adapters + A2A Java SDK |
| `agent-device-capabilities` | `DeviceToolsPlugin` | Calendar, notifications, media tools (`testWithoutAppServer`) |

`AndroidUsePlugin`, A2A adapters, `ModelProviderCatalog`, and `CoreModelsPlugin`/`AppServer` all ship inside runtime `agent-kit` (while contracts, `.flog` `SessionStore`, and `DefaultAgentRuntime` ship in `agent-runtime`, and thin-client JSON-RPC protocol v3 ships in `agent-app-protocol`; retired `agent-api`, `agent-store`, `agent-models`, `agent-app-server`, `agent-app-models`, `agent-android-use`, `agent-a2a`, `agent-exec-js`, and `sqlite-jdbc` are removed); Bothy keeps only its own presets (`model-provider-profiles.json`, on-device model).

## Plugin Packages & `tools/`

`.agentplugin` packages (format & `tools/agent-plugin` live in the runtime repo) trust `-PbothyTrustedPluginPublishers=<hex>` and accept unsigned packages in debug builds only. Over `adb forward tcp:8791 localabstract:bothy`:

```bash
node tools/bothy-protocol/bothy.mjs call plugins/install "{\"data\":\"$(base64 < com.example.scripted-1.0.0.agentplugin | tr -d '\n')\"}"
node tools/bothy-protocol/bothy.mjs call plugins/confirm '{"installId":"<from install>","secrets":{"apiKey":"<key>"},"acknowledgeUntrusted":true}'
node tools/bothy-protocol/bothy.mjs call plugins/list '{}'
node tools/bothy-protocol/bothy.mjs say "Call current_weather for latitude 52.52 and longitude 13.41." --approve
```

`tools/` hosts `agent-relay` (Node cloud-agent relay), `bothy-protocol` (Node protocol client), `voice` (voice asset fetch/synthesis), and `check_conversation_files.py`.

## Key Rules & Design Conventions

- **Protocol-first UI & schema**: New settings add types + `XxxRequests` in `bothy-protocol` and a `RouteModule` in the server; after protocol changes run `./gradlew :bothy-protocol:generateSchema` and commit `bothy-protocol/schema/` (`SchemaFilesTest`, `ProtocolRoutesTest`). Server-spoken strings live in server resources; enum-mapped UI labels live in `bothy-app` (`FindingWordingUiTest`).
- **Release & secrets**: `bothy-app` release is intentionally unshrunk (`isMinifyEnabled = false`, verified by `ReleaseHardeningTest`; only `:bothy-mobile-android` enables R8). Packaged `model-provider-profiles.json` carries no API keys; use `-PbothyEmbedLocalKeys=none` to omit `local.properties` dev keys. Demo MCP connector keys stay in no-backup storage, never in URLs.
- **Playground artwork**: `SceneSpots.kt` overlay coordinates and `CabinParts.kt` door/tailgate cut-outs are measured against image assets; re-measure if pictures change.
- **Optional voice**: `VoiceFeature` is optional (`required = false`); `-Dbothy.disableVoice=true` forwards to forked test JVMs with `ignoredPlugins = setOf("voice")`.
- **Enforced gates** (details in root `CONSTRAINTS.md`): `checkPluginsStandAlone` (includes `checkModuleBoundaries`, `checkNoConversationFiles`, `testConversationFileRules`), `:agent-*:apiCheck`, `ReleaseHardeningTest` (`minSdk = 26`, zero desugaring, `providerConcurrency`, no `Internal*Api` in `src/main`, Android-safe regexes, empty asset keys), and `MobileReleaseHardeningTest`. Every file exception in `tools/check_conversation_files.py` must state its purpose and requires explicit human review before modification.

## Verify

```bash
./gradlew :bothy-protocol:test :bothy-server:testDebugUnitTest :bothy-mobile-core:testAndroidHostTest :bothy-mobile-core:jvmTest :bothy-mobile-server:testDebugUnitTest :bothy-client:testAndroidHostTest :bothy-client:jvmTest :bothy-ui:testAndroidHostTest :bothy-ui:jvmTest :bothy-mobile-android:testDebugUnitTest :bothy-app:testDebugUnitTest :bothy-voice:testDebugUnitTest :bothy-llm:testDebugUnitTest :bothy-playground:testDebugUnitTest checkModuleBoundaries checkPluginsStandAlone
# macOS iOS KMP verification & XCFramework assembly:
./gradlew :bothy-client:iosSimulatorArm64Test :bothy-ui:iosSimulatorArm64Test :bothy-mobile-core:iosSimulatorArm64Test :bothy-ios-framework:assembleBothyMobileUiDebugXCFramework
./gradlew :bothy-app:assembleDebug :bothy-app:assembleRelease :bothy-mobile-android:assembleDebug :bothy-mobile-android:assembleRelease :bothy-playground:assembleDebug
node --test tools/agent-relay/relay.test.cjs && node --test tools/bothy-protocol/bothy.test.mjs
```

## Pitfalls

- Robolectric whole-server tests run on the main thread and must pump the main looper with `idleFor`. `BothyServer` / `AndroidAppServerHost` hold process-scoped state; call `BothyServer.resetForTests()` before and after each test and keep shared-server scenarios isolated.
- `AndroidUseAccessibilityService` and Android 11+ `<queries>` (`ACTION_MAIN`/`CATEGORY_LAUNCHER` + `STILL_IMAGE_CAMERA`) are opt-in in `agent-kit` and MUST stay declared in `bothy-server/src/main/AndroidManifest.xml` and `bothy-mobile-server/src/main/AndroidManifest.xml` (where `cc.noharry:agent-kit` is directly depended upon; declaring them in `:bothy-app` or `:bothy-mobile-android` trips Android Lint `MissingClass`). `bothy-bench` device clients connect via Protocol v3 `initialize` (`clientName`/`clientVersion` + `capabilities` list).
