package cc.noharry.bothy.client.l10n

import cc.noharry.agent.appserver.protocol.AndroidUseState
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.MemoryCategory

// --- Settings Home ---

val AppStrings.settingsModelsTitle: String get() = t("模型与服务", "Models & Services")
val AppStrings.settingsModelsSubtitle: String
    get() = t("服务商预设、API Key、模型参数与确认策略", "Providers, API keys, context window & approval mode")
val AppStrings.settingsDeviceTitle: String get() = t("设备与屏幕控制", "Device & Screen Control")
val AppStrings.settingsDeviceSubtitle: String
    get() = t("屏幕自动化、日历、通知与媒体控制", "Android Use, calendar, notifications & media tools")
val AppStrings.settingsToolsTitle: String get() = t("工具、MCP 与技能", "Tools, MCP & Skills")
val AppStrings.settingsToolsSubtitle: String
    get() = t("基础工具、HTTP MCP 服务与运行时技能", "Basic tools, HTTP MCP servers & runtime skills")
val AppStrings.settingsMemoryTitle: String get() = t("记忆管理", "Memory")
val AppStrings.settingsMemorySubtitle: String
    get() = t("查看、添加或清除小博记住的信息", "View, add, edit, or clear remembered facts")
val AppStrings.settingsUsageTitle: String get() = t("用量与数据", "Usage & Data")
val AppStrings.settingsUsageSubtitle: String
    get() = t("Token 统计、缓存命中率与清理本地数据", "Token breakdown, cache hit rate & clear local data")
val AppStrings.settingsAppearanceTitle: String get() = t("外观与语言", "Appearance & Language")
val AppStrings.settingsAppearanceSubtitle: String
    get() = t("主题模式、界面语言与调试连接", "Theme mode, display language & debug transport")

// --- Models & Services ---

val AppStrings.activeProfileSection: String get() = t("当前配置", "Active Profile")
val AppStrings.savedProfilesSection: String get() = t("已保存配置", "Saved Profiles")
val AppStrings.serviceCatalogSection: String get() = t("快速添加官方服务", "Quick Setup from Services")
val AppStrings.addCustomProvider: String get() = t("添加自定义服务", "Add Custom Provider")
val AppStrings.editProfile: String get() = t("编辑当前配置", "Edit Current Profile")
val AppStrings.profileName: String get() = t("配置名称", "Profile Name")
val AppStrings.providerType: String get() = t("协议类型", "Provider")
val AppStrings.endpointType: String get() = t("接口协议", "Endpoint")
val AppStrings.baseUrl: String get() = t("接口地址 (Base URL)", "Base URL")
val AppStrings.apiKey: String get() = t("API Key", "API Key")
val AppStrings.apiKeyBlankKeepsSaved: String get() = t("留空则保留已保存密钥", "Leave blank to keep saved key")
val AppStrings.providerOriginKeyRequired: String
    get() = t("接口地址来源或协议类型已变更，请重新输入新的 API Key。", "Base URL origin or provider changed. Enter a new API key.")
val AppStrings.providerProfileChangedError: String
    get() = t("当前激活的配置在编辑期间已切换，请关闭后重新打开目标配置。", "Active profile changed while editing. Close and reopen the target profile.")
val AppStrings.providerRequiredFieldsError: String
    get() = t("请填写有效的接口地址和模型名称。", "Enter a valid Base URL and model name.")
val AppStrings.contextWindowInvalidError: String
    get() = t("上下文窗口必须是正整数（留空则使用默认值）。", "Context window must be a positive whole number (or blank for default).")
val AppStrings.allowAllConfirmTitle: String get() = t("确认开启「全部放行」？", "Enable \"Allow all\"?")
val AppStrings.allowAllConfirmBody: String
    get() = t(
        "开启后，本会话内的常规工具调用将不再逐次弹窗确认（敏感高风险操作仍会强制询问）。请仅在可信环境中使用。",
        "Normal tool calls in this session will run without per-call prompts (sensitive actions still ask). Use only in trusted environments.",
    )
val AppStrings.apiKeySavedBadge: String get() = t("已保存密钥", "Key saved")
val AppStrings.apiKeyMissingBadge: String get() = t("未设密钥", "No key")
val AppStrings.modelId: String get() = t("模型名称", "Model")
val AppStrings.fetchModels: String get() = t("拉取模型列表", "Fetch Models")
val AppStrings.modelParameters: String get() = t("模型上下文与视觉设置", "Model Context & Vision")
val AppStrings.contextWindowLabel: String get() = t("上下文窗口（Token）", "Context Window (tokens)")
val AppStrings.contextWindowHint: String get() = t("留空使用默认值", "Blank for default")
val AppStrings.visionInputLabel: String get() = t("支持图像输入", "Image Input (Vision)")
val AppStrings.approvalModeSection: String get() = t("工具调用确认策略", "Tool Approval Policy")
val AppStrings.reasoningEffortSection: String get() = t("思考强度", "Reasoning Effort")

fun AppStrings.reasoningEffortLabel(effort: String?): String = when (effort) {
    null, "" -> t("自动（模型默认）", "Auto (default)")
    "low" -> t("低 (Low)", "Low")
    "medium" -> t("中 (Medium)", "Medium")
    "high" -> t("高 (High)", "High")
    "xhigh" -> t("极高 (XHigh)", "Extra High")
    else -> effort
}

val AppStrings.settingsActionFailed: String get() = t("设置操作失败，请重试。", "Settings update failed. Please try again.")
val AppStrings.deleteProfileConfirm: String get() = t("删除该模型配置？", "Delete this provider profile?")

fun AppStrings.confirmationModeLabel(mode: ConfirmationMode): String = when (mode) {
    ConfirmationMode.ASK_EVERY_TIME -> t("每次询问（推荐）", "Ask every time")
    ConfirmationMode.ALLOW_CONFIRMED_DOMAINS -> t("已确认域放行", "Allow confirmed domains")
    ConfirmationMode.ALLOW_ALL_SESSION -> t("全部放行（慎用）", "Allow all")
    ConfirmationMode.DENY_ALL -> t("全部拒绝", "Deny all")
}

// --- Device & Screen Control ---

val AppStrings.screenControlSection: String get() = t("屏幕控制 (Android Use)", "Screen Control (Android Use)")
val AppStrings.screenControlDesc: String
    get() = t(
        "允许小博通过 Android 无障碍服务读取并操作手机屏幕。",
        "Allow Bothy to inspect and operate your phone screen via Android Accessibility.",
    )
val AppStrings.accessibilityService: String get() = t("无障碍服务", "Accessibility Service")
val AppStrings.openAccessibilitySettings: String get() = t("打开无障碍设置", "Open Accessibility Settings")
val AppStrings.openAccessibilitySettingsFailed: String
    get() = t(
        "无法打开系统无障碍设置，请前往系统设置手动开启。",
        "Unable to open Accessibility settings. Please open system settings manually.",
    )
val AppStrings.deviceToolsSection: String get() = t("本机设备工具", "Device Tools")
val AppStrings.calendarTool: String get() = t("日历", "Calendar")
val AppStrings.notificationTool: String get() = t("通知", "Notifications")
val AppStrings.mediaTool: String get() = t("媒体控制", "Media Control")
val AppStrings.permissionGranted: String get() = t("已授权", "Granted")
val AppStrings.permissionNeeded: String get() = t("需要权限", "Permission needed")
val AppStrings.grantPermission: String get() = t("申请权限", "Grant Permission")
val AppStrings.openNotificationAccess: String get() = t("打开通知使用权", "Open Notification Access")
val AppStrings.openNotificationAccessFailed: String
    get() = t(
        "无法打开通知使用权设置，请前往系统设置手动开启。",
        "Unable to open Notification Access settings. Please open system settings manually.",
    )
val AppStrings.devicePermissionRequestFailed: String
    get() = t("无法发起系统权限申请，请稍后重试。", "Unable to request system permission. Please try again.")
val AppStrings.accessibilityConnectedLabel: String get() = t("已连接", "Connected")
val AppStrings.accessibilityWaitingLabel: String get() = t("等待系统绑定", "Waiting for service")

fun AppStrings.androidUseStateLabel(state: AndroidUseState): String = when (state) {
    AndroidUseState.OFF -> t("已关闭", "Off")
    AndroidUseState.CONNECTED -> t("运行中", "Connected")
    AndroidUseState.WAITING -> t("等待授权/绑定", "Waiting")
    AndroidUseState.FAILED -> t("连接异常", "Failed")
}

// --- Tools, MCP & Skills ---

val AppStrings.basicToolsSection: String get() = t("基础工具", "Basic Tools")
val AppStrings.mcpServersSection: String get() = t("HTTP MCP 服务", "HTTP MCP Servers")
val AppStrings.skillsSection: String get() = t("运行时技能", "Runtime Skills")
val AppStrings.addMcpServer: String get() = t("添加 MCP 服务", "Add MCP Server")
val AppStrings.mcpName: String get() = t("名称", "Label")
val AppStrings.mcpUrl: String get() = t("服务地址 (URL)", "Server URL")
val AppStrings.mcpToken: String get() = t("Bearer Token（选填）", "Bearer Token (optional)")
val AppStrings.mcpHeaders: String get() = t("请求头（每行 Key: Value）", "Headers (Key: Value per line)")
val AppStrings.mcpClearSecretsLabel: String get() = t("清除已保存凭据", "Clear saved credentials")
val AppStrings.mcpClearSecretsHint: String
    get() = t("勾选后将清除原保存的 Token、请求头和查询凭据", "Check to clear saved token, headers, and query credentials")
val AppStrings.mcpOriginSecretsRequired: String
    get() = t(
        "服务地址域名已变更。请勾选「清除已保存凭据」或填写新的认证凭据。",
        "Server URL origin changed. Check \"Clear saved credentials\" or provide replacement credentials.",
    )
val AppStrings.mcpRequiredFieldsError: String
    get() = t("请填写服务名称和有效的服务地址。", "Enter a server label and valid server URL.")
val AppStrings.mcpSavedTokenHint: String get() = t("已保存 Token（同源编辑留空可保留）", "Saved token kept on same-origin edit")

fun AppStrings.mcpSavedHeadersHint(count: Int): String = t(
    "已保存 $count 个请求头（同源编辑留空可保留）",
    "$count saved headers kept on same-origin edit",
)

val AppStrings.inspectTools: String get() = t("查看工具", "Inspect Tools")
val AppStrings.noMcpServers: String get() = t("尚未添加外部 HTTP MCP 服务", "No custom HTTP MCP servers")
val AppStrings.noSkills: String get() = t("当前无可用技能", "No runtime skills available")
val AppStrings.noToolsExposed: String get() = t("该服务未返回工具", "No tools reported")
val AppStrings.deleteMcpConfirm: String get() = t("删除该 MCP 服务？", "Delete this MCP server?")

// --- Memory ---

val AppStrings.memoryMasterToggle: String get() = t("启用长期记忆", "Enable Long-Term Memory")
val AppStrings.memoryMasterSubtitle: String
    get() = t("在对话中记住你的偏好、常用地点与个人信息。", "Remember preferences, places, and facts across chats.")
val AppStrings.addMemory: String get() = t("添加记忆", "Add Memory")
val AppStrings.editMemory: String get() = t("编辑记忆", "Edit Memory")
val AppStrings.clearAllMemories: String get() = t("清空全部记忆", "Clear All Memories")
val AppStrings.clearMemoryConfirm: String get() = t("确定清空所有已保存的记忆？", "Clear all saved memories?")
val AppStrings.clearMemoryFailed: String get() = t("清空记忆失败，请重试。", "Failed to clear memories. Please try again.")
val AppStrings.noMemories: String get() = t("还没有保存的记忆", "No memories saved yet")
val AppStrings.memoryCategoryLabel: String get() = t("分类", "Category")
val AppStrings.memoryContentLabel: String get() = t("记忆内容（最多 100 字）", "Memory content (max 100 chars)")

fun AppStrings.memoryCategoryName(category: MemoryCategory): String = when (category) {
    MemoryCategory.IDENTITY -> t("个人身份", "Identity")
    MemoryCategory.PLACES -> t("常用地点", "Places")
    MemoryCategory.HOME -> t("家庭与设备", "Home")
    MemoryCategory.MEDIA -> t("影音偏好", "Media")
    MemoryCategory.TRAVEL -> t("出行习惯", "Travel")
    MemoryCategory.PEOPLE -> t("联系人", "People")
    MemoryCategory.OTHER -> t("其他", "Other")
}

// --- Usage & Data ---

val AppStrings.totalTokensLabel: String get() = t("总 Token", "Total Tokens")
val AppStrings.totalRequestsLabel: String get() = t("请求次数", "Requests")
val AppStrings.cacheHitLabel: String get() = t("缓存命中率", "Cache Hit")
val AppStrings.estimatedCostLabel: String get() = t("估算费用", "Est. Cost")
val AppStrings.estimatedCostPartialLabel: String get() = t("估算费用（部分）", "Est. Cost (partial)")
val AppStrings.estimatedCostPartialNote: String
    get() = t("部分已使用模型缺少价格信息，估算费用仅覆盖已定价模型。", "Some models lack pricing data; estimate covers priced models only.")
val AppStrings.usageByModelSection: String get() = t("按模型统计", "By Model")
val AppStrings.usageByDaySection: String get() = t("按日期统计", "By Day")
val AppStrings.noUsageYet: String get() = t("暂无用量记录", "No usage recorded yet")
val AppStrings.localDataSection: String get() = t("本地数据管理", "Local Data")
val AppStrings.clearConversations: String get() = t("清空所有对话", "Clear All Conversations")
val AppStrings.clearAllData: String get() = t("清空对话与记忆", "Clear Conversations & Memory")
val AppStrings.clearDataSuccess: String get() = t("已清空所选数据", "Selected data cleared")
val AppStrings.clearDataFailed: String get() = t("清空数据失败，请重试。", "Failed to clear data. Please try again.")
val AppStrings.clearConversationsConfirm: String
    get() = t(
        "将删除本机所有对话历史（保留记忆与模型配置）。",
        "Deletes all local conversation history while keeping memories and provider settings.",
    )
val AppStrings.clearAllDataConfirm: String
    get() = t(
        "将删除本机所有对话历史与长期记忆（保留模型配置）。",
        "Deletes all local conversations and long-term memories while keeping provider settings.",
    )

// --- Appearance & Language ---

val AppStrings.themeSection: String get() = t("主题外观", "Theme")
val AppStrings.themeSystem: String get() = t("跟随系统", "System")
val AppStrings.themeLight: String get() = t("浅色纸感", "Light")
val AppStrings.themeDark: String get() = t("深色炭黑", "Dark")
val AppStrings.languageSection: String get() = t("显示语言", "Language")
val AppStrings.languageSystem: String get() = t("跟随系统", "System")
val AppStrings.languageZh: String get() = "中文"
val AppStrings.languageEn: String get() = "English"
val AppStrings.debugTransportSection: String get() = t("调试传输通道 (Debug)", "Debug Transport")
val AppStrings.transportEmbedded: String get() = t("内置引擎 (In-Process)", "Embedded (In-Process)")
val AppStrings.transportTcp: String get() = t("调试 TCP (Socket)", "Debug TCP (Socket)")
val AppStrings.tcpHostLabel: String get() = t("主机地址", "Host")
val AppStrings.tcpPortLabel: String get() = t("端口", "Port")
val AppStrings.reconnectNow: String get() = t("保存并重连", "Save & Reconnect")
