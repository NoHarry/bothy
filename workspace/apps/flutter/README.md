# Bothy Mobile (Phone Edition)

Standalone Flutter mobile client (`cc.noharry.bothy.mobile`) for Android and iOS, built on KMP Runtime 1.0 (`android-agent-runtime` `1.0.0-SNAPSHOT`, `agent-app-server` / `agent-app-protocol` v3, pure-Kotlin `.flog` storage) and the shared KMP `:bothy-mobile-core` module, without bundling car/head-unit voice or local-LLM binaries.

## Architecture

- **Protocol transport (`lib/transport/`)**:
  - Embedded platform bridge over `BasicMessageChannel<String>('cc.noharry.bothy.mobile/protocol', StringCodec())` with companion lifecycle control `MethodChannel('cc.noharry.bothy.mobile/protocol_control')` (`connect` / `disconnect`).
  - Debug newline-delimited JSON TCP transport (`127.0.0.1:8792`) for local/simulator development.
  - Native device capability channel `MethodChannel('cc.noharry.bothy.mobile/device')` for Android Accessibility, Notification Listener, Calendar, and Notification permissions.
- **Protocol & State (`lib/protocol/`, `lib/state/`)**:
  - Protocol v3 JSON-RPC 2.0 wire peer (without `"jsonrpc"` member), strict handshake buffering (`initialize` / `initialized`), reverse-RPC `approval/request` handling, single-flight cursor-based `session/read` paging (`session/subscribe`, `item/started`, `item/delta`, `item/updated`), and server-authoritative `BothyState`.
- **UI (`lib/design/`, `lib/l10n/`, `lib/features/`)**:
  - Stitch "Bothy 手机端" v2 light/dark theme and bilingual 中文 / English localization.
  - Streaming chat, Markdown with code copy, collapsible thinking & tool steps, `CardsPlugin` offers/controls/cards, `show_html` safe HTML page viewer, `pictures/read` image previews, `QuestionCards`, thread drawer, approval & MCP elicitation sheets, and full settings (Models, Android Device & Screen Control, Tools/MCP/Skills, Memory, Usage & Data, Appearance & Language).

## Prerequisites

- Flutter `3.50+` (Dart `3.14+`)
- JDK 17 (`JAVA_HOME`) and Android SDK (`ANDROID_HOME`, `minSdk 26`, `compileSdk 37.1`)
- Local `cc.noharry:*:1.0.0-SNAPSHOT` published to `mavenLocal()` (or configured via Gradle `agentRuntimeRepo` / `agentRuntimeVersion`)
- Xcode (macOS only) to build and run the embedded iOS `BothyMobileCore.xcframework`

## Commands

Run the portable verification script (uses `flutter` from `PATH`; pass `--skip-apk` to skip APK assembly):

```bash
cd workspace/apps/flutter
./scripts/verify.sh
```

Or run individual steps:

```bash
cd workspace/apps/flutter
flutter pub get
flutter analyze
flutter test
../../android/gradlew -p android :app:testDebugUnitTest
flutter build apk --debug
flutter build apk --release
# macOS iOS KMP tests & XCFramework assembly:
../../android/gradlew -p ../../android :bothy-mobile-core:iosSimulatorArm64Test
./ios/scripts/build_kmp_core.sh
```

## iOS Embedded KMP Runtime

The iOS host (`ios/Runner/BothyChannelPlugin.swift`) embeds the real KMP 1.0 runtime compiled from `workspace/apps/android/:bothy-mobile-core` into `BothyMobileCore.xcframework` (`IosAppServerHost` + `.flog` storage + `IosKeychainStore` + `CoreModelsPlugin` + `MobileCatalogPlugin` + `MobileKmpMemoryPlugin`). Run `./ios/scripts/build_kmp_core.sh` (or let Xcode's build phase run it) to assemble and copy `ios/Frameworks/BothyMobileCore.xcframework`. `AppDelegate.swift` and `SceneDelegate.swift` hook `prepareForBackground` / `resumeFromBackground` to drain turns and close `.flog`/`.lock` descriptors before iOS suspends (`0xdead10cc`). Debug builds still support **Settings → Appearance & Language → Debug Transport (TCP)** when testing against a remote/local TCP server.
