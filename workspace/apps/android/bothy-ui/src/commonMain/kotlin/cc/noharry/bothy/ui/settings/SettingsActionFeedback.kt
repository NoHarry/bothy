package cc.noharry.bothy.ui.settings

import androidx.compose.material3.SnackbarHostState
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.l10n.settingsActionFailed
import cc.noharry.bothy.client.state.BothyStore

/**
 * Executes a settings mutation via [BothyStore.runScopedAction] so failures surface on
 * the route-local [snackbarHostState] without leaking onto ChatScreen's global error slot.
 */
internal suspend fun runSettingsAction(
    store: BothyStore,
    snackbarHostState: SnackbarHostState,
    strings: AppStrings,
    fallbackMessage: String? = null,
    sentinelError: String? = null,
    localizedSentinelMessage: String? = null,
    showFallbackWhenNoError: Boolean = true,
    action: suspend () -> Boolean,
): Boolean {
    val result = store.runScopedAction(action)
    if (!result.value) {
        val message = resolveSettingsActionError(
            raw = result.error,
            defaultMessage = fallbackMessage ?: strings.settingsActionFailed,
            sentinelError = sentinelError,
            localizedSentinelMessage = localizedSentinelMessage,
            showFallbackWhenNoError = showFallbackWhenNoError,
        )
        if (message != null) {
            showRouteSnackbar(snackbarHostState, message)
        }
    }
    return result.value
}

internal fun resolveSettingsActionError(
    raw: String?,
    defaultMessage: String,
    sentinelError: String? = null,
    localizedSentinelMessage: String? = null,
    showFallbackWhenNoError: Boolean = true,
): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) {
        return if (showFallbackWhenNoError) defaultMessage else null
    }
    if (sentinelError != null && trimmed == sentinelError) {
        return localizedSentinelMessage ?: defaultMessage
    }
    return trimmed
}

internal suspend fun showRouteSnackbar(snackbarHostState: SnackbarHostState, message: String) {
    snackbarHostState.currentSnackbarData?.dismiss()
    snackbarHostState.showSnackbar(message)
}

// --- Supplementary bilingual copy for KMP cross-platform settings controls ---

internal fun AppStrings.settingsText(zh: String, en: String): String = if (isZh) zh else en

internal val AppStrings.quickModelPickerSection: String
    get() = settingsText("切换模型", "Switch Active Model")

internal val AppStrings.sandboxModeSection: String
    get() = settingsText("沙盒执行模式", "Sandbox Mode")

internal val AppStrings.sandboxEnforcedLabel: String
    get() = settingsText("当前生效策略", "Enforced Policy")

internal val AppStrings.sandboxRestartNote: String
    get() = settingsText(
        "沙盒策略在桌面服务端启动时固定，需重启服务端方可更改。",
        "Sandbox policy is fixed at desktop server startup. Restart the server to change it.",
    )

internal val AppStrings.modelSettingsUnsupportedNote: String
    get() = settingsText(
        "当前服务端暂不支持按模型覆盖上下文窗口或视觉参数。",
        "This server does not support per-model context window or vision overrides.",
    )

internal fun AppStrings.sandboxModeLabel(mode: SandboxMode): String = when (mode) {
    SandboxMode.STRICT -> settingsText("严格沙盒 (Strict)", "Strict sandbox")
    SandboxMode.AUTO -> settingsText("自动平衡 (Auto)", "Auto (balanced)")
    SandboxMode.OFF -> settingsText("关闭沙盒 (Off)", "Off (unrestricted)")
}

internal val AppStrings.platformStatusSection: String
    get() = settingsText("平台能力状态", "Platform Capabilities")

internal val AppStrings.nonAndroidDeviceNote: String
    get() = settingsText(
        "当前运行在非 Android 平台，Android 无障碍屏幕控制与系统权限仅在 Android 设备上可用。",
        "Running on a non-Android host. Android Accessibility screen control and Android device permissions are only available on Android devices.",
    )

internal val AppStrings.transportSectionTitle: String
    get() = settingsText("服务连接通道", "Server Transport")

internal val AppStrings.transportRemoteHint: String
    get() = settingsText(
        "可切换为远程 TCP 连接以接入桌面的 bothy-desktop-server。",
        "Switch to Remote TCP to connect to a desktop bothy-desktop-server.",
    )

internal val AppStrings.invalidPortError: String
    get() = settingsText("请输入有效端口（1-65535）。", "Enter a valid port (1–65535).")

internal val AppStrings.invalidHostError: String
    get() = settingsText("请输入有效的主机地址。", "Enter a valid host address.")

internal val AppStrings.reconnectSubmitted: String
    get() = settingsText("已保存连接配置，正在重连…", "Transport saved. Reconnecting…")
