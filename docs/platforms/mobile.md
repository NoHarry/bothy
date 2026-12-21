# Bothy Mobile (Android & iOS)

**English** | [中文](mobile.zh-CN.md) · [← Back to README](../../README.md)

Standalone **Compose Multiplatform** mobile apps for **Android** (`cc.noharry.bothy.mobile`) and **iOS** (`BothyKmp` via `BothyMobileUi.xcframework`), sharing one pure-KMP runtime, one `.flog` session store (zero SQLite), and one UI codebase — with zero automotive, voice, or local-LLM baggage.

<table>
  <tr>
    <td width="50%" align="center"><img src="../images/platforms/mobile-android.png" alt="Bothy Mobile running on Android" width="320"></td>
    <td width="50%" align="center"><img src="../images/platforms/mobile-ios.png" alt="Bothy Mobile running on iOS" width="320"></td>
  </tr>
  <tr>
    <td align="center"><em>Android (<code>bothy-mobile-android</code>)</em></td>
    <td align="center"><em>iOS (<code>BothyKmp</code> / <code>BothyMobileUi.xcframework</code>)</em></td>
  </tr>
</table>

---

## Architecture & Modules

| Module | Role |
|--------|------|
| `bothy-ui` | Shared Compose Multiplatform UI across Android, iOS, and Desktop GUI (depends strictly on `bothy-client`) |
| `bothy-client` | Pure-KMP state machine, localization (EN / ZH), preferences, and protocol client over `agent-app-protocol` |
| `bothy-mobile-core` | Pure-KMP shared mobile core: provider catalog, persona, secret-isolating config persistence (iOS Keychain / Android EncryptedPrefs), Markdown memory, and `IosAppServerHost` |
| `bothy-mobile-server` | Android in-process `AppServer` wrapping `bothy-mobile-core`, `AndroidAppServerHost`, Android screen use (`agent-kit`), device tools, A2UI cards, drawn pages, and memory |
| `bothy-mobile-android` | Standalone Android app shell (`minSdk 26`, `compileSdk 37.1`) |
| `bothy-ios-framework` + `workspace/apps/ios/` | Thin iOS assembly producing `BothyMobileUi.xcframework` + SwiftUI host (`BothyKmp.xcodeproj`) |

---

## Highlights

- **True KMP/CMP code sharing**: conversation timeline, streaming Markdown, model/provider setup, context ring, A2UI cards, and session history share the same Kotlin code across Android and iOS.
- **Zero SQLite & zero custom cinterops**: both Android and iOS persist sessions via KMP Agent Runtime's pure-Kotlin `.flog` binary engine (`FlogSessionStore`).
- **On-device Android capabilities**: Android Mobile supports optional Android Use (accessibility screen automation), device capabilities, MCP connectors, cards, and persistent personal memory.
- **Native secret storage**: API keys stay isolated in iOS Keychain and Android encrypted preferences, never written in plaintext alongside session logs.

---

## Build & Run

### Android

```bash
cd workspace/apps/android
./gradlew :bothy-mobile-android:assembleDebug
# Install to a connected device or emulator
./gradlew :bothy-mobile-android:installDebug
```

Prebuilt signed APKs (`bothy-mobile-<version>.apk`, built alongside `bothy-<version>.apk` and `bothy-playground-<version>.apk` by `.github/workflows/release.yml`) are published under [GitHub Releases](https://github.com/NoHarry/bothy/releases).

### iOS (macOS + Xcode)

```bash
cd workspace/apps/ios
./scripts/verify_ios.sh --build    # builds BothyMobileUi.xcframework + BothyKmp.app for simulator
./scripts/verify_ios.sh --test     # runs iOS simulator tests
```

Open `workspace/apps/ios/BothyKmp.xcodeproj` in Xcode to run on an iOS simulator or physical iPhone.
