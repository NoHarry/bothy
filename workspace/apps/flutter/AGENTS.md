# Flutter Workspace Agent Map (`bothy_mobile`)

Standalone Mobile Phone Edition of Bothy (`cc.noharry.bothy.mobile`), built with Flutter (`android`, `ios`) over the shared `android-agent-runtime` (`1.0.0-SNAPSHOT`) app server. The existing car/head-unit edition (`workspace/apps/android/bothy-app` + `bothy-server`) stays completely separate and untouched.

## Architecture & Gradle Integration

- **Android embedded runtime (`includeBuild`)**: `android/settings.gradle.kts` includes `../../android` as a Gradle composite build and substitutes `cc.noharry.bothy:bothy-mobile-server` with `:bothy-mobile-server`. Both builds align on Gradle `9.6.1`, AGP `9.4.1`, Kotlin `2.4.21`, JDK 17, `minSdk = 26`, and `compileSdk = 37.1`, resolving `cc.noharry:*:1.0.0-SNAPSHOT` from `mavenLocal()`.
- **Strict host boundary**: Kotlin files under `android/app/src/main/kotlin/cc/noharry/bothy/mobile/` may import **only** `cc.noharry.bothy.mobile.server.*` plus Flutter/Android SDK classes — never `cc.noharry.agent.*` directly (`harness.yaml` layer `bothy_mobile` level 0 → `bothy_mobile_server` level 1).
- **Platform channels**:
  - `cc.noharry.bothy.mobile/protocol` (`BasicMessageChannel<String>` with `StringCodec`): JSON-RPC frames bridged to `BothyMobileServer.connect(context)` via `MobileChannelBridge` (single ordered reader with a 64-frame `Semaphore` delivery window + 15s ack timeout; single serialized 256-frame outbound writer channel off the main thread).
  - `cc.noharry.bothy.mobile/device` (`MethodChannel`): Android device status (`getDeviceStatus`), system settings intents (`openAccessibilitySettings`, `openNotificationListenerSettings`), and runtime permissions (`requestCalendarPermissions`, `requestNotificationPermission`).
- **iOS host stub (`ios/Runner/BothyChannelPlugin.swift`)**: Registered in `AppDelegate.swift`. Answers incoming JSON-RPC requests with `-32003` (`IOS_RUNTIME_PENDING`) until the Phase 3 KMP iOS backend lands, and returns `{"platform": "ios", "androidUseSupported": false, "deviceToolsSupported": false}` for `getDeviceStatus`.
- **Release hardening**: Release APKs enable R8 minification and resource shrinking, consuming `bothy-mobile-server/consumer-rules.pro` plus `android/app/proguard-rules.pro`. Zero voice (`sherpa-onnx`), local LLM (`llama.cpp`), Playground, `RECORD_AUDIO`, `RECEIVE_BOOT_COMPLETED`, or `SYSTEM_ALERT_WINDOW` baggage is bundled.

## Rules

- Keep `pubspec.lock` tracked in git; never commit `android/local.properties`, `.dart_tool/`, `build/`, or iOS `Generated.xcconfig` / `Pods/` / `ephemeral/`.
- Keep all Kotlin/Dart/Swift files clean (Kotlin files <= 1000 lines, functions <= 50 lines, no `System.out.println`, no empty catch blocks).
- Never embed API keys; users configure providers through the protocol (`services/list` + `provider/*`).

## Verify

Run the portable verification script (resolves `flutter` from `PATH`, uses the tracked `workspace/apps/android/gradlew` wrapper so it works cleanly on a fresh checkout without untracked `flutter/android/gradlew`; pass `--skip-apk` for fast test-only checks or `--apk-only` for APK builds only):

```bash
cd workspace/apps/flutter
./scripts/verify.sh
```

Or run individual steps (clean-checkout safe):

```bash
cd workspace/apps/flutter
flutter pub get
flutter analyze
flutter test
../../android/gradlew -p android :app:testDebugUnitTest
flutter build apk --debug
flutter build apk --release
```

Mobile verification is also registered under `platforms.flutter` in root `harness.yaml`.
