package cc.noharry.bothy.client.l10n

import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.bothy.client.protocol.ConfirmationStatus
import cc.noharry.bothy.client.protocol.ToolCallStatus
import cc.noharry.bothy.client.state.AppLanguage

/**
 * Pure-Kotlin bilingual (中文 & English) localized strings for Bothy Mobile & Desktop clients,
 * matching `workspace/apps/flutter/lib/l10n/app_strings.dart` 1:1 with zero codegen overhead.
 */
data class AppStrings(val isZh: Boolean) {
    internal fun t(zh: String, en: String): String = if (isZh) zh else en

    // --- Common ---
    val appTitle: String get() = "Bothy"
    val ok: String get() = t("确定", "OK")
    val cancel: String get() = t("取消", "Cancel")
    val save: String get() = t("保存", "Save")
    val delete: String get() = t("删除", "Delete")
    val add: String get() = t("添加", "Add")
    val edit: String get() = t("编辑", "Edit")
    val retry: String get() = t("重试", "Retry")
    val refresh: String get() = t("刷新", "Refresh")
    val copy: String get() = t("复制", "Copy")
    val copied: String get() = t("已复制", "Copied")
    val close: String get() = t("关闭", "Close")
    val done: String get() = t("完成", "Done")
    val loading: String get() = t("加载中…", "Loading…")
    val confirm: String get() = t("确认", "Confirm")
    val openSettings: String get() = t("前往设置", "Open Settings")
    val enabled: String get() = t("已开启", "Enabled")
    val disabled: String get() = t("未开启", "Disabled")
    val notConfigured: String get() = t("未配置模型", "No model set")

    // --- Connection & Shell ---
    val connectingServer: String get() = t("正在连接 Bothy 服务…", "Connecting to Bothy server…")
    val disconnectedBanner: String get() = t("服务连接已断开", "Disconnected from server")
    val connectionFailed: String get() = t("连接失败", "Connection failed")

    // --- Chat & Composer ---
    val newChat: String get() = t("新对话", "New chat")
    val openThreads: String get() = t("对话列表", "Threads")
    val settings: String get() = t("设置", "Settings")
    val welcomeTitle: String get() = t("你好，我是小博", "Hi, I am Bothy")
    val welcomeSubtitle: String
        get() = t(
            "我可以帮你查资料、整理日程、执行任务与控制手机。",
            "Ask anything, search the web, manage tasks, or automate your phone.",
        )
    val setupModelTitle: String get() = t("先配置一个模型服务", "Set up a model provider first")
    val setupModelBody: String
        get() = t(
            "填入你的 API Key 或选择模型预设后即可开始对话。密钥仅保存在本机。",
            "Add an API key or choose a model service to start chatting. Keys stay on this device.",
        )
    val setupModelAction: String get() = t("配置模型", "Configure Models")
    val composerHint: String get() = t("给小博发消息…", "Message Bothy…")
    val composerSteerHint: String get() = t("补充指令或纠正方向…", "Steer the current run…")
    val send: String get() = t("发送", "Send")
    val steer: String get() = t("插话引导", "Steer")
    val stop: String get() = t("停止", "Stop")
    val loadOlder: String get() = t("加载更早消息", "Load earlier messages")
    val loadingOlder: String get() = t("正在加载更早消息…", "Loading earlier messages…")
    val switchModel: String get() = t("切换模型", "Switch Model")
    val manageModels: String get() = t("管理模型与服务", "Manage Models & Services")
    val userSteeringBadge: String get() = t("中途补充", "Steering")
    val thinkingTitle: String get() = t("思考过程", "Thinking")
    val toolArguments: String get() = t("调用参数", "Arguments")
    val toolResult: String get() = t("返回结果", "Result")
    val previewTab: String get() = t("预览", "Preview")
    val htmlSourceTab: String get() = t("HTML 源码", "HTML Source")
    val openPageViewer: String get() = t("查看完整页面", "Open Full View")
    val pageUnavailable: String get() = t("页面内容已不可用", "Page content unavailable")
    val pictureLoading: String get() = t("正在读取图片…", "Loading image…")
    val pictureDrawing: String get() = t("正在生成图片…", "Generating image…")
    val pictureUnavailable: String get() = t("图片已不可用", "Image unavailable")
    val confirmControls: String get() = t("确认调整", "Apply changes")
    val contextUsageLabel: String get() = t("上下文", "Context")

    fun activityLabel(activity: RunActivity, tool: String = ""): String = when (activity) {
        RunActivity.IDLE -> ""
        RunActivity.STARTING -> t("准备中…", "Starting…")
        RunActivity.WORKING -> t("处理中…", "Working…")
        RunActivity.THINKING -> t("正在思考…", "Thinking…")
        RunActivity.RUNNING_TOOL -> if (tool.isEmpty()) {
            t("正在调用工具…", "Running tool…")
        } else {
            t("调用 $tool…", "Running $tool…")
        }
        RunActivity.WAITING_FOR_APPROVAL -> t("等待你确认操作", "Waiting for approval")
        RunActivity.BLOCKED -> t("已暂停", "Blocked")
        RunActivity.FAILED -> t("运行失败", "Failed")
        RunActivity.STOPPED -> t("已停止", "Stopped")
    }

    fun toolStatusLabel(status: ToolCallStatus): String = when (status) {
        ToolCallStatus.RUNNING -> t("运行中", "Running")
        ToolCallStatus.DONE -> t("已完成", "Done")
        ToolCallStatus.FAILED -> t("失败", "Failed")
        ToolCallStatus.UNKNOWN -> t("未知", "Unknown")
    }

    // --- Threads Drawer ---
    val threadsTitle: String get() = t("对话记录", "Conversations")
    val noThreads: String get() = t("还没有对话记录", "No conversations yet")
    val untitledThread: String get() = t("新对话", "New conversation")
    val groupToday: String get() = t("今天", "Today")
    val groupYesterday: String get() = t("昨天", "Yesterday")
    val groupLast7Days: String get() = t("最近 7 天", "Last 7 days")
    val groupOlder: String get() = t("更早", "Older")
    val deleteThreadTitle: String get() = t("删除对话？", "Delete conversation?")
    val deleteThreadBody: String
        get() = t(
            "删除后该对话将从本机日志移除，无法恢复。",
            "This conversation will be removed from local history and cannot be undone.",
        )

    // --- Approvals, Questions, Elicitations ---
    val approvalTitle: String get() = t("需要你的确认", "Approval Required")
    val approvalBannerPrefix: String get() = t("待确认操作：", "Pending approval: ")
    val approvalReview: String get() = t("查看并决定", "Review")
    val approvalApprove: String get() = t("允许", "Approve")
    val approvalDeny: String get() = t("拒绝", "Deny")
    val approvalAlwaysAskNote: String
        get() = t(
            "此敏感操作每次都会单独询问，本次允许不会记住授权。",
            "This sensitive action always asks before running. Approving applies to this call only.",
        )
    val approvalDomainLabel: String get() = t("作用域", "Domain")
    val approvalToolLabel: String get() = t("工具", "Tool")
    val approvalSubmitting: String get() = t("提交中…", "Submitting…")
    val approvalResolved: String get() = t("已结束", "Resolved")
    val approvalContextUnavailable: String
        get() = t(
            "工具名称或参数尚在加载中，暂不可直接允许。请刷新后查看，或直接拒绝。",
            "Tool details are still loading or unavailable. Refresh to load context or deny instead of approving blindly.",
        )

    fun approvalStatusLabel(status: ConfirmationStatus): String = when (status) {
        ConfirmationStatus.PENDING -> t("待确认", "Pending")
        ConfirmationStatus.APPROVED -> t("已允许", "Approved")
        ConfirmationStatus.DENIED -> t("已拒绝", "Denied")
        ConfirmationStatus.AUTO_APPROVED -> t("自动允许", "Auto-approved")
        ConfirmationStatus.AUTO_DENIED -> t("自动拒绝", "Auto-denied")
        ConfirmationStatus.CONSUMED -> t("已执行", "Consumed")
        ConfirmationStatus.EXPIRED -> t("已过期", "Expired")
        ConfirmationStatus.FAILED -> t("失败", "Failed")
    }

    val questionRunningHint: String get() = t("正在等待你的回答", "Waiting for your answer")
    val questionEndedHint: String get() = t("可作为新消息继续回答", "Answer to continue as a new turn")
    val questionInputLabel: String get() = t("输入你的回答", "Type your answer")
    val questionSubmit: String get() = t("提交回答", "Submit")
    val questionAnswered: String get() = t("已回答", "Answered")
    val questionClosed: String get() = t("已关闭", "Closed")

    val interactionTitle: String get() = t("补充信息请求", "Input Requested")
    val interactionBannerPrefix: String get() = t("等待填写信息：", "Input needed: ")
    val interactionAccept: String get() = t("提交", "Submit")
    val interactionDecline: String get() = t("拒绝", "Decline")
    val interactionUrlNotice: String
        get() = t(
            "该工具要求你在外部链接完成操作。请确认链接来源可信后再继续。",
            "This tool requests an external URL flow. Verify the link before continuing.",
        )
    val fieldRequiredError: String get() = t("此项为必填", "Required")
    val fieldInvalidNumberError: String get() = t("请输入有效数字", "Enter a valid number")
    val fieldInvalidIntError: String get() = t("请输入整数", "Enter a whole number")

    companion object {
        val EN: AppStrings = AppStrings(isZh = false)
        val ZH: AppStrings = AppStrings(isZh = true)

        /** Resolves [AppStrings] for an explicit [AppLanguage] preference and host system locale hint. */
        fun forLanguage(language: AppLanguage, systemIsZh: Boolean = false): AppStrings = when (language) {
            AppLanguage.ZH -> ZH
            AppLanguage.EN -> EN
            AppLanguage.SYSTEM -> if (systemIsZh) ZH else EN
        }

        /** Resolves [AppStrings] from a BCP-47 language tag (e.g. `"zh-CN"`, `"en-US"`). */
        fun forLanguageTag(tag: String?): AppStrings {
            val code = tag?.lowercase()?.substringBefore('-')?.substringBefore('_') ?: "en"
            return if (code == "zh") ZH else EN
        }
    }
}
