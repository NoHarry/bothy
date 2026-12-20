package cc.noharry.bothy.desktop.gui.shell

import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.ui.threads.displayThreadTitle

/** Built-in workbench actions surfaced in the `⌘K` Command Palette. */
enum class CommandPaletteActionId {
    NEW_THREAD,
    SWITCH_WORKSPACE,
    TOGGLE_LEFT_SIDEBAR,
    TOGGLE_RIGHT_INSPECTOR,
    OPEN_CHANGES,
    OPEN_FILES,
    OPEN_WORKTREES,
    OPEN_CHECKPOINTS,
    OPEN_SWARM,
    OPEN_SETTINGS,
    OPEN_MODEL_SETTINGS,
    UNDO_LAST_TURN,
}

/** Single row entry rendered in [DesktopCommandPalette]. */
sealed interface CommandPaletteItem {
    val key: String

    data class Action(
        val id: CommandPaletteActionId,
        val title: String,
        val subtitle: String,
        val shortcut: String? = null,
        val keywords: String = "",
    ) : CommandPaletteItem {
        override val key: String get() = "action:${id.name}"
    }

    data class Thread(
        val sessionId: String,
        val title: String,
        val isPinned: Boolean,
        val isRunning: Boolean,
    ) : CommandPaletteItem {
        override val key: String get() = "thread:$sessionId"
    }
}

/** Builds the localized catalog of desktop Command Palette actions. */
fun defaultCommandPaletteActions(
    strings: AppStrings,
    isMac: Boolean = isMacOsHost(),
): List<CommandPaletteItem.Action> = buildList {
    val zh = strings.isZh
    add(action(CommandPaletteActionId.NEW_THREAD, zh, "新建对话", "New Thread", "开始一条新的开发对话", "Start a fresh conversation", shortcutHint("N", isMac), "new thread chat create"))
    add(action(CommandPaletteActionId.SWITCH_WORKSPACE, zh, "切换工作区…", "Switch Workspace…", "选择并打开另一个项目目录", "Open another project folder", null, "workspace folder project open switch"))
    add(action(CommandPaletteActionId.TOGGLE_LEFT_SIDEBAR, zh, "切换左侧栏", "Toggle Left Sidebar", "展开或收起工作区与对话列表", "Show or hide workspaces and threads", shortcutHint("B", isMac), "sidebar left toggle navigation"))
    add(action(CommandPaletteActionId.TOGGLE_RIGHT_INSPECTOR, zh, "切换右侧检查器", "Toggle Right Inspector", "展开或收起 Git、文件与协作面板", "Show or hide Git, files, and swarm panel", shortcutHint("\\", isMac), "inspector right toggle panel"))
    add(action(CommandPaletteActionId.OPEN_CHANGES, zh, "打开变更 / Git Diff", "Open Changes / Git Diff", "查看工作区未提交修改与差异", "Inspect uncommitted git status and diffs", null, "changes git diff status modified"))
    add(action(CommandPaletteActionId.OPEN_FILES, zh, "打开文件浏览器", "Open Files", "浏览和预览当前工作区文件", "Browse and preview workspace files", null, "files tree browser explorer preview"))
    add(action(CommandPaletteActionId.OPEN_WORKTREES, zh, "打开工作树", "Open Worktrees", "查看、合并或丢弃隔离工作树", "Review, integrate, or discard git worktrees", null, "worktrees branch merge integrate"))
    add(action(CommandPaletteActionId.OPEN_CHECKPOINTS, zh, "打开检查点", "Open Checkpoints", "查看每轮文件快照与撤销记录", "Inspect turn checkpoints and undo points", null, "checkpoints snapshot revert rollback"))
    add(action(CommandPaletteActionId.OPEN_SWARM, zh, "打开协作面板", "Open Swarm", "查看多智能体状态与协作消息板", "Inspect multi-agent roster and swarm board", null, "swarm agents board roster"))
    add(action(CommandPaletteActionId.OPEN_SETTINGS, zh, "打开设置", "Open Settings", "应用外观、语言、工具与连接设置", "Configure appearance, language, and tools", shortcutHint(",", isMac), "settings preferences config"))
    add(action(CommandPaletteActionId.OPEN_MODEL_SETTINGS, zh, "打开模型设置", "Open Model Settings", "配置模型服务商、API Key 与参数", "Configure model providers and API keys", null, "model provider api key llm settings"))
    add(action(CommandPaletteActionId.UNDO_LAST_TURN, zh, "撤销上一轮修改", "Undo Last Turn", "回滚最近一轮对话产生的文件变更", "Revert file edits from the latest turn", null, "undo revert rollback turn"))
}

private fun action(
    id: CommandPaletteActionId,
    isZh: Boolean,
    titleZh: String,
    titleEn: String,
    subZh: String,
    subEn: String,
    shortcut: String?,
    keywords: String,
): CommandPaletteItem.Action = CommandPaletteItem.Action(
    id = id,
    title = if (isZh) titleZh else titleEn,
    subtitle = if (isZh) subZh else subEn,
    shortcut = shortcut,
    keywords = "$titleEn $titleZh $keywords",
)

/**
 * Filters workbench [actions] and recent [sessions] against [query] using case-insensitive
 * multi-token matching. Matching actions appear first, followed by matching threads (pinned first).
 */
fun filterCommandPaletteItems(
    query: String,
    actions: List<CommandPaletteItem.Action>,
    sessions: List<SessionSummaryDto>,
    pinnedSessionIds: Set<String>,
    runningSessionIds: Set<String>,
    strings: AppStrings,
    maxThreads: Int = 8,
): List<CommandPaletteItem> {
    val tokens = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val matchedActions = if (tokens.isEmpty()) {
        actions
    } else {
        actions.filter { item ->
            val haystack = "${item.title} ${item.subtitle} ${item.keywords}".lowercase()
            tokens.all { it in haystack }
        }
    }
    val matchedThreads = sessions
        .asSequence()
        .map { session ->
            CommandPaletteItem.Thread(
                sessionId = session.sessionId,
                title = displayThreadTitle(session.title, strings),
                isPinned = session.sessionId in pinnedSessionIds,
                isRunning = session.sessionId in runningSessionIds,
            )
        }
        .filter { thread ->
            tokens.isEmpty() || tokens.all { token ->
                token in thread.title.lowercase() || token in thread.sessionId.lowercase()
            }
        }
        .sortedByDescending { it.isPinned }
        .take(maxThreads)
        .toList()
    return matchedActions + matchedThreads
}
