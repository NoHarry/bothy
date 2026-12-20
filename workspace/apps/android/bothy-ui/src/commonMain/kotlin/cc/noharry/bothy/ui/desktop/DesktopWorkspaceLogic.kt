package cc.noharry.bothy.ui.desktop

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.ServerFeatures
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.state.BothyState

/** Reasoning effort choices exposed in the Desktop control bar (`null` = model default). */
val DESKTOP_REASONING_EFFORT_OPTIONS: List<String?> = listOf(null, "low", "medium", "high", "xhigh")

/** Visibility and enablement state for Desktop composer controls derived from [BothyState.serverCapabilities]. */
data class DesktopControlVisibility(
    val workspacePath: String?,
    val showReasoningEffort: Boolean,
    val showApprovalMode: Boolean,
    val showSandboxMode: Boolean,
    val enforcedSandboxMode: SandboxMode,
    val showUndoTurn: Boolean,
    val canUndoTurn: Boolean,
) {
    val hasAnyControl: Boolean
        get() = showReasoningEffort || showApprovalMode || showSandboxMode || showUndoTurn || workspacePath != null
}

/** Computes which Desktop controls are supported by the connected server's negotiated capabilities. */
fun computeDesktopControlVisibility(state: BothyState): DesktopControlVisibility {
    val caps = state.serverCapabilities
    val workspace = state.workspacePath?.trim()?.takeIf { it.isNotEmpty() }
        ?: caps.workspaceRoot?.trim()?.takeIf { it.isNotEmpty() }
    val hasExecutionSurface = caps.shellEnabled || caps.fileEditEnabled || workspace != null
    val supportsUndo = workspace != null && (caps.fileEditEnabled || ServerFeatures.FILE_WRITING in caps.features)
    val canUndo = supportsUndo && state.connected && !state.isRunning &&
        state.focusedSessionId.isNotEmpty() && state.items.isNotEmpty()

    return DesktopControlVisibility(
        workspacePath = workspace,
        showReasoningEffort = state.connected,
        showApprovalMode = state.connected,
        showSandboxMode = state.connected && hasExecutionSurface,
        enforcedSandboxMode = caps.sandboxMode,
        showUndoTurn = state.connected && supportsUndo,
        canUndoTurn = canUndo,
    )
}

/** Extracts the trailing directory/file name from a POSIX or Windows path. */
fun workspaceDisplayName(path: String?): String {
    val trimmed = path?.trim()?.trimEnd('/', '\\').orEmpty()
    if (trimmed.isEmpty()) return ""
    val sep = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    return if (sep in 0 until trimmed.lastIndex) trimmed.substring(sep + 1) else trimmed
}

/** Localized short label for [ApprovalMode] in the Desktop control bar. */
fun approvalModeShortLabel(mode: ApprovalMode, strings: AppStrings): String = when (mode) {
    ApprovalMode.ASK -> if (strings.isZh) "每次询问" else "Ask"
    ApprovalMode.APPROVE_ALL -> if (strings.isZh) "自动放行" else "Approve all"
    ApprovalMode.DENY_ALL -> if (strings.isZh) "全部拒绝" else "Deny all"
}

/** Localized short label for [SandboxMode] in the Desktop control bar. */
fun sandboxModeShortLabel(mode: SandboxMode, strings: AppStrings): String = when (mode) {
    SandboxMode.STRICT -> if (strings.isZh) "严格沙箱" else "Strict"
    SandboxMode.AUTO -> if (strings.isZh) "自动沙箱" else "Auto"
    SandboxMode.OFF -> if (strings.isZh) "无沙箱" else "Off"
}

/** Truthful explanation that Desktop sandbox enforcement is fixed at server startup. */
fun sandboxStartupPolicyNotice(mode: SandboxMode, strings: AppStrings): String {
    val label = sandboxModeShortLabel(mode, strings)
    return if (strings.isZh) {
        "当前沙箱策略（$label）在桌面服务启动时锁定，需重启服务才能更改。"
    } else {
        "Sandbox policy ($label) is enforced at desktop server startup; restart the server to change it."
    }
}
