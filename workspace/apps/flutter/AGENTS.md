# Flutter Workspace Agent Map (`bothy_mobile`)

Standalone Mobile Phone Edition of Bothy (`cc.noharry.bothy.mobile`), built with Flutter (`android`, `ios`) over KMP Runtime 1.0 (`android-agent-runtime` `1.0.0-SNAPSHOT`, Protocol v3, pure-Kotlin `.flog` storage, zero SQLite/v2 shims) and the shared KMP `:bothy-mobile-core` module. The car/head-unit edition (`workspace/apps/android/bothy-app` + `bothy-server`) stays completely separate.

## Architecture & Native Integration

- **Android embedded runtime (`includeBuild`)**: `android/settings.gradle.kts` includes `../../android` as a Gradle composite build and substitutes `cc.noharry.bothy:bothy-mobile-server` with `:bothy-mobile-server` (which wraps shared KMP `:bothy-mobile-core`, `AndroidAppServerHost` + `.flog`, `CoreModelsPlugin`, `agent-kit` `AndroidUsePlugin`, `DeviceToolsPlugin`, cards, pages, and memory — zero retired `agent-app-models`/`agent-android-use`/`sqlite-jdbc`). Both builds align on Gradle `9.6.1`, AGP `9.4.1`, Kotlin `2.4.21`, JDK 17, `minSdk = 26`, and `compileSdk = 37.1`, resolving `cc.noharry:*:1.0.0-SNAPSHOT` from `mavenLocal()`.
- **Strict host boundary**: Kotlin files under `android/app/src/main/kotlin/cc/noharry/bothy/mobile/` may import **only** `cc.noharry.bothy.mobile.server.*` plus Flutter/Android SDK classes — never `cc.noharry.agent.*` directly (`harness.yaml` layer `bothy_mobile` level 0 → `bothy_mobile_server` level 1 → `bothy_mobile_core` level 2).
- **Platform channels**:
  - `cc.noharry.bothy.mobile/protocol` (`BasicMessageChannel<String>` with `StringCodec`): Protocol v3 JSON-RPC frames bridged to `BothyMobileServer.connect(context)` on Android (`MobileChannelBridge`) and `BothyIosMobileBridge` on iOS.
  - `cc.noharry.bothy.mobile/protocol_control` (`MethodChannel`): generation-scoped `connect` / `disconnect` lifecycle and `onDisconnected` notifications.
  - `cc.noharry.bothy.mobile/device` (`MethodChannel`): platform capability & device status (`getDeviceStatus`), Android system settings intents (`openAccessibilitySettings`, `openNotificationListenerSettings`), and runtime permissions (`requestCalendarPermissions`, `requestNotificationPermission`).
- **iOS embedded KMP runtime (`ios/Runner/BothyChannelPlugin.swift` + `BothyMobileCore.xcframework`)**: Registered in `AppDelegate.swift` with `prepareForBackground` / `resumeFromBackground` lifecycle hooks in `AppDelegate.swift` and `SceneDelegate.swift` (drains active turns and closes `.flog`/`.lock` FDs for Apple `0xdead10cc` discipline). Built from `workspace/apps/android/:bothy-mobile-core` via `ios/scripts/build_kmp_core.sh` into ignored `ios/Frameworks/BothyMobileCore.xcframework` (`arm64` device + Apple Silicon `arm64` simulator; `ios/Flutter/{Debug,Release}.xcconfig` and `project.pbxproj` exclude retired `x86_64` simulator slices). Runs real `BothyIosMobileBridge` (`IosAppServerHost` + `.flog` + `IosKeychainStore` + `CoreModelsPlugin` + `MobileCatalogPlugin` + `MobileKmpMemoryPlugin`) over Protocol v3, returning `{"platform": "ios", "androidUseSupported": false, "deviceToolsSupported": false, "embeddedRuntime": true, "runtimeVersion": "1.0.0"}` for `getDeviceStatus`.
- **Release hardening**: Release APKs enable R8 minification and resource shrinking, consuming `bothy-mobile-server/consumer-rules.pro` plus `android/app/proguard-rules.pro`. Zero voice (`sherpa-onnx`), local LLM (`llama.cpp`), Playground, `RECORD_AUDIO`, `RECEIVE_BOOT_COMPLETED`, or `SYSTEM_ALERT_WINDOW` baggage is bundled.

## Rules

- Keep `pubspec.lock` tracked in git; never commit `android/local.properties`, `.dart_tool/`, `build/`, or iOS `Generated.xcconfig` / `Pods/` / `ephemeral/` / `Frameworks/BothyMobileCore.xcframework/`.
- Keep all Kotlin/Dart/Swift files clean (files <= 1000 lines, functions <= 50 lines, no `System.out.println` / `println` / Dart `print`, no empty catch blocks).
- Never embed API keys; users configure providers through Protocol v3 (`services/list` + `config/connect` / `config/get` / `config/set`), with secrets isolated into Android `noBackupFilesDir` or Apple Keychain (`MobileConfigPersistence`).

## Verify

Run the portable verification script (resolves `flutter` from `PATH`, clears inherited git-hook `GIT_*` env vars so Flutter's SDK version check stays clean during `pre-push`, and uses the tracked `workspace/apps/android/gradlew` wrapper so it works cleanly on a fresh checkout without untracked `flutter/android/gradlew`; pass `--skip-apk` for fast test-only checks or `--apk-only` for APK builds only):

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
# macOS iOS KMP bridge tests, XCFramework build, simulator app build & E2E RunnerTests:
../../android/gradlew -p ../../android :bothy-mobile-core:iosSimulatorArm64Test
./ios/scripts/build_kmp_core.sh
flutter build ios --simulator --debug
(cd ios && xcodebuild test -workspace Runner.xcworkspace -scheme Runner -configuration Debug -destination 'platform=iOS Simulator,name=iPhone 18 Pro')
```

Mobile verification is also registered under `platforms.flutter` in root `harness.yaml`.
