# Bothy Mobile（Android & iOS 独立手机版）

[English](mobile.md) | **中文** · [← 返回主页](../../README.zh-CN.md)

面向 **Android**（`cc.noharry.bothy.mobile`）与 **iOS**（`BothyKmp` / `BothyMobileUi.xcframework`）的独立 **Compose Multiplatform** 移动客户端，双端共用纯 KMP 运行时、纯 Kotlin `.flog` 存储引擎（零 SQLite）与统一界面代码，完全剥离车机、本地语音唤醒和本地大模型包袱。

<table>
  <tr>
    <td width="50%" align="center"><img src="../images/platforms/mobile-android.png" alt="Bothy Mobile Android 端界面" width="320"></td>
    <td width="50%" align="center"><img src="../images/platforms/mobile-ios.png" alt="Bothy Mobile iOS 端界面" width="320"></td>
  </tr>
  <tr>
    <td align="center"><em>Android 端（<code>bothy-mobile-android</code>）</em></td>
    <td align="center"><em>iOS 端（<code>BothyKmp</code> / <code>BothyMobileUi.xcframework</code>）</em></td>
  </tr>
</table>

---

## 模块架构

| 模块 | 职责 |
|------|------|
| `bothy-ui` | Android、iOS、Desktop GUI 三端共享的 Compose Multiplatform UI 层（严格仅依赖 `bothy-client`） |
| `bothy-client` | 纯 KMP 客户端状态机、中英文多语言、偏好设置与 `agent-app-protocol` 协议层 |
| `bothy-mobile-core` | Android 与 iOS 共享的纯 KMP 移动内核：模型目录、人设、隔离密钥存储（iOS Keychain / Android 加密存储）、Markdown 记忆及 `IosAppServerHost` |
| `bothy-mobile-server` | Android 进程内 `AppServer`：封装 `bothy-mobile-core`、`AndroidAppServerHost`、Android Use 屏幕操作、设备能力工具、A2UI 卡片、生成页面与记忆 |
| `bothy-mobile-android` | 独立 Android App 壳层（`minSdk 26`、`compileSdk 37.1`） |
| `bothy-ios-framework` + `workspace/apps/ios/` | 产出 `BothyMobileUi.xcframework` 的薄 iOS 组装模块与 SwiftUI 宿主工程（`BothyKmp.xcodeproj`） |

---

## 核心特性

- **真正的 KMP / CMP 双端同源**：对话流、流式 Markdown、模型配置、上下文进度环、A2UI 卡片和历史会话在 Android 与 iOS 上完全共享同一套 Kotlin 代码。
- **零 SQLite、零自定义 cinterop**：Android 与 iOS 均通过 KMP Agent Runtime 的纯 Kotlin `.flog` 二进制引擎（`FlogSessionStore`）落盘会话。
- **Android 原生设备扩展**：Android 手机版可选开启 Android Use 无障碍屏幕操作、系统设备工具、远程 MCP 连接器、卡片与个人长期记忆。
- **原生密钥隔离存储**：API Key 分别保存在 iOS Keychain 与 Android 加密偏好存储中，不与会话日志混写。

---

## 构建与运行

### Android

```bash
cd workspace/apps/android
./gradlew :bothy-mobile-android:assembleDebug
# 安装到已连接的真机或模拟器
./gradlew :bothy-mobile-android:installDebug
```

签名预编译 APK（`bothy-mobile-*.apk`）也可直接从 [GitHub Releases](https://github.com/NoHarry/bothy/releases) 下载安装。

### iOS（macOS + Xcode）

```bash
cd workspace/apps/ios
./scripts/verify_ios.sh --build    # 编译 BothyMobileUi.xcframework 与模拟器 BothyKmp.app
./scripts/verify_ios.sh --test     # 运行 iOS 模拟器测试
```

也可直接用 Xcode 打开 `workspace/apps/ios/BothyKmp.xcodeproj` 在模拟器或真机运行。
