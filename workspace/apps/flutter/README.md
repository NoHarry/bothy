# Bothy Mobile (Phone Edition)

Standalone Flutter mobile client (`cc.noharry.bothy.mobile`) for Android and iOS, built on top of the shared `android-agent-runtime` (`agent-app-server` / `agent-app-protocol` v2) without bundling car/head-unit voice or local-LLM binaries.

## Architecture

- **Protocol transport (`lib/transport/`)**:
  - Embedded platform bridge over `BasicMessageChannel<String>('cc.noharry.bothy.mobile/protocol', StringCodec())` with companion lifecycle control `MethodChannel('cc.noharry.bothy.mobile/protocol_control')` (`connect` / `disconnect`).
  - Debug newline-delimited JSON TCP transport (`127.0.0.1:8792`) for local/simulator development.
  - Native device capability channel `MethodChannel('cc.noharry.bothy.mobile/device')` for Android Accessibility, Notification Listener, Calendar, and Notification permissions.
- **Protocol & State (`lib/protocol/`, `lib/state/`)**:
  - JSON-RPC 2.0 wire peer (without `"jsonrpc"` member), strict handshake buffering, reverse-RPC `approval/request` handling, single-flight `thread/readOlder` paging with cross-boundary `item/moved` replay, and server-authoritative `BothyState`.
- **UI (`lib/design/`, `lib/l10n/`, `lib/features/`)**:
  - Stitch "Bothy 手机端" v2 light/dark theme and bilingual 中文 / English localization.
  - Streaming chat, Markdown with code copy, collapsible thinking & tool steps, `CardsPlugin` offers/controls/cards, `show_html` safe HTML page viewer, `pictures/read` image previews, `QuestionCards`, thread drawer, approval & MCP elicitation sheets, and full settings (Models, Android Device & Screen Control, Tools/MCP/Skills, Memory, Usage & Data, Appearance & Language).

## Prerequisites

- Flutter `3.50+` (Dart `3.14+`)
- JDK 17 (`JAVA_HOME`) and Android SDK (`ANDROID_HOME`, `minSdk 26`, `compileSdk 37.1`)
- Local `cc.noharry:*:1.0.0-SNAPSHOT` published to `mavenLocal()` (or configured via Gradle `agentRuntimeRepo` / `agentRuntimeVersion`)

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
(cd android && ./gradlew :app:testDebugUnitTest)
flutter build apk --debug
flutter build apk --release
```

## iOS Phase 3 Note

The iOS host stub (`ios/Runner/BothyChannelPlugin.swift`) currently answers embedded JSON-RPC requests with `-32003` (`data.code = "IOS_RUNTIME_PENDING"`, `retryable = false`) until the Phase 3 KMP iOS runtime lands. Use **Settings → Appearance & Language → Debug Transport (TCP)** in debug builds to test the full Flutter UI on iOS Simulator against a local app server.
