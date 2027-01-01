# Android & KMP Workspace Map

Gradle workspace consuming `cc.noharry:agent-*` via `agentRuntimeVersion` in `gradle.properties` (override with `-PagentRuntimeDir=<path>` or `-PagentRuntimeRepo=<dir>`).

## Modules

| Module | Role |
|---|---|
| `bothy-protocol` | Pure Kotlin/JVM Protocol v3 extensions, client projections, `ProtocolMethods`, schema generator. |
| `bothy-server` | Car/tablet server on `AndroidAppServerHost` (`.flog`); all `internal` except `BothyServer` and 4 manifest components. |
| `bothy-mobile-core` | Shared KMP core (`common`, `android`, `jvm`, `iosArm64`, `iosSimulatorArm64`) for mobile catalog, config/keychain, and KMP plugins. |
| `bothy-mobile-server` | Standalone Android mobile server (`cc.noharry.bothy.mobile.server`); zero car/voice/LLM/A2A/plans/images deps, zero embedded keys. |
| `bothy-client` / `bothy-ui` | Pure-KMP Protocol v3 client state machine (`agent-app-protocol` only) and shared Compose Multiplatform `BothyApp` (`:bothy-client` only). |
| `bothy-ios-framework` | Thin iOS assembly exporting `BothyMobileUi.xcframework` (`BothyIosAppHost` facade) for `workspace/apps/ios/BothyKmp`. |
| `bothy-mobile-android` | Standalone R8-minified Compose Multiplatform phone app (`cc.noharry.bothy.mobile`). |
| `bothy-app` | Car/tablet/phone Protocol v3 UI front ends (console, phone, overlay, assist, sandboxed WebView pages, settings). |
| `bothy-voice` / `bothy-llm` / `bothy-playground` | Standalone Mandarin voice stack, local `llama-server` runner, and loopback demo MCP app (zero runtime/Bothy deps). |
| `plugins/agent-*` | First-party standalone source plugins (`cards`, `pages`, `memory`, `images`, `plans`, `a2a`, `device-capabilities`) keeping `cc.noharry.agent.*` packages and BCV `api/*.api`. |

## Irreducible Pitfalls & Conventions

- **Protocol-first changes**: Add new types/`XxxRequests` in `bothy-protocol` + server `RouteModule`, then run `./gradlew :bothy-protocol:generateSchema` and commit `bothy-protocol/schema/`. Keep UI labels in `bothy-app` resources (`FindingWordingUiTest`).
- **Release & secrets**: `bothy-app` release stays intentionally unshrunk (`isMinifyEnabled = false`; only `:bothy-mobile-android` enables R8). Use `-PbothyEmbedLocalKeys=none` to omit `local.properties` dev keys. Keep demo MCP keys in no-backup storage, never URLs.
- **Optional voice**: Voice isolation is guarded by `OptionalVoicePluginGuard` in `BothyServer.kt`; `-Dbothy.disableVoice=true` forwards to forked test JVMs.
- **Playground artwork**: `SceneSpots.kt` coordinates and `CabinParts.kt` cut-outs are measured against committed image assets; re-measure if assets change.
- **Conversation-file exemptions**: Every exemption in `tools/check_conversation_files.py` requires an explicit purpose comment and human review.
- **Robolectric whole-server tests**: Run on the main thread and pump the paused looper with `idleFor`. Call `BothyServer.resetForTests()` before and after each test; keep shared-server scenarios isolated.
- **Unsigned `.agentplugin` packages**: Accepted in debug builds only; release trusts `-PbothyTrustedPluginPublishers=<hex>`.

## Commands

```bash
python3 ../../../scripts/check.py --android
./gradlew -Dbothy.disableVoice=true :bothy-protocol:test :bothy-server:testDebugUnitTest :bothy-app:testDebugUnitTest
./gradlew :bothy-app:assembleDebug :bothy-app:assembleRelease :bothy-mobile-android:assembleDebug :bothy-mobile-android:assembleRelease :bothy-ios-framework:compileKotlinIosArm64 :bothy-ios-framework:compileKotlinIosSimulatorArm64
node --test tools/agent-relay/relay.test.cjs && node --test tools/bothy-protocol/bothy.test.mjs
```
