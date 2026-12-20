package cc.noharry.bothy.desktop.gui.shell

import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.state.ConnectionPhase
import cc.noharry.bothy.client.state.TransportKind
import cc.noharry.bothy.ui.platform.localDayStartEpochMillis
import cc.noharry.bothy.ui.threads.ThreadDateGroup
import cc.noharry.bothy.ui.threads.displayThreadTitle
import cc.noharry.bothy.ui.threads.groupThreadsByDate

/** Default number of threads visible under the active project before showing "Show more". */
internal const val DEFAULT_SIDEBAR_VISIBLE_THREADS: Int = 6

private const val MINUTE_MILLIS: Long = 60_000L
private const val HOUR_MILLIS: Long = 60L * MINUTE_MILLIS
private const val DAY_MILLIS: Long = 24L * HOUR_MILLIS
private const val MONTH_MILLIS: Long = 30L * DAY_MILLIS
private const val YEAR_MILLIS: Long = 365L * DAY_MILLIS
private const val BADGE_COUNT_CAP: Int = 99

/** Partitioned left-sidebar thread sections: pinned sessions first, then date-grouped sessions. */
data class SidebarThreadSections(
    val pinned: List<SessionSummaryDto>,
    val dateGroups: List<ThreadDateGroup>,
) {
    val isEmpty: Boolean get() = pinned.isEmpty() && dateGroups.isEmpty()
}

/** Sidebar workspace ordering separating the active project from inactive saved projects. */
data class SidebarWorkspacePartition(
    val activeWorkspace: String,
    val otherWorkspaces: List<String>,
)

/** Flat project-nested thread slice with remaining collapsed thread count. */
data class SidebarVisibleThreads(
    val threads: List<SessionSummaryDto>,
    val hiddenCount: Int,
) {
    val isEmpty: Boolean get() = threads.isEmpty() && hiddenCount == 0
}

/** Normalizes a filesystem path by trimming whitespace and redundant trailing separators. */
fun normalizeWorkspacePath(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed == "/" || trimmed == "\\") return trimmed
    return trimmed.trimEnd('/', '\\')
}

/**
 * Builds the deduplicated sidebar workspace list from [savedWorkspaces], always ensuring
 * [activeWorkspace] (when non-blank) is included.
 */
fun buildSidebarWorkspaceList(
    savedWorkspaces: List<String>,
    activeWorkspace: String,
): List<String> {
    val normalizedActive = normalizeWorkspacePath(activeWorkspace)
    val ordered = LinkedHashSet<String>()
    for (entry in savedWorkspaces) {
        val normalized = normalizeWorkspacePath(entry)
        if (normalized.isNotEmpty()) ordered.add(normalized)
    }
    if (normalizedActive.isNotEmpty()) {
        ordered.add(normalizedActive)
    }
    return ordered.toList()
}

/** Separates the active workspace from all other saved workspaces for the Projects tree. */
fun partitionSidebarWorkspaces(
    savedWorkspaces: List<String>,
    activeWorkspace: String,
): SidebarWorkspacePartition {
    val all = buildSidebarWorkspaceList(savedWorkspaces, activeWorkspace)
    val normalizedActive = normalizeWorkspacePath(activeWorkspace)
    val resolvedActive = if (normalizedActive.isNotEmpty()) normalizedActive else all.firstOrNull().orEmpty()
    val others = all.filterNot { it == resolvedActive }
    return SidebarWorkspacePartition(activeWorkspace = resolvedActive, otherWorkspaces = others)
}

/**
 * Filters [sessions] by [searchQuery], separates pinned threads (`pinnedSessionIds`) into a top
 * group, and groups remaining threads by date (`Today`, `Yesterday`, `Last 7 days`, `Older`).
 */
fun buildSidebarThreadSections(
    sessions: List<SessionSummaryDto>,
    pinnedSessionIds: Set<String>,
    searchQuery: String,
    strings: AppStrings,
    todayStartMillis: Long = localDayStartEpochMillis(),
): SidebarThreadSections {
    val matching = filterSessionsByQuery(sessions, searchQuery, strings)
    val pinned = matching.filter { it.sessionId in pinnedSessionIds }
    val unpinned = matching.filterNot { it.sessionId in pinnedSessionIds }
    val groups = groupThreadsByDate(unpinned, strings, todayStartMillis = todayStartMillis)
    return SidebarThreadSections(pinned = pinned, dateGroups = groups)
}

/**
 * Builds a flat pinned-first thread list nested directly under the active project, capping
 * visible rows at [defaultVisibleCount] unless [expanded] or [searchQuery] is non-blank.
 */
fun buildSidebarFlatThreads(
    sessions: List<SessionSummaryDto>,
    pinnedSessionIds: Set<String>,
    searchQuery: String,
    strings: AppStrings,
    expanded: Boolean = false,
    defaultVisibleCount: Int = DEFAULT_SIDEBAR_VISIBLE_THREADS,
): SidebarVisibleThreads {
    val matching = filterSessionsByQuery(sessions, searchQuery, strings)
    val ordered = matching.filter { it.sessionId in pinnedSessionIds } +
        matching.filterNot { it.sessionId in pinnedSessionIds }
    val limit = defaultVisibleCount.coerceAtLeast(1)
    if (expanded || searchQuery.isNotBlank() || ordered.size <= limit) {
        return SidebarVisibleThreads(threads = ordered, hiddenCount = 0)
    }
    return SidebarVisibleThreads(
        threads = ordered.take(limit),
        hiddenCount = ordered.size - limit,
    )
}

private fun filterSessionsByQuery(
    sessions: List<SessionSummaryDto>,
    searchQuery: String,
    strings: AppStrings,
): List<SessionSummaryDto> {
    val needle = searchQuery.trim().lowercase()
    if (needle.isEmpty()) return sessions
    return sessions.filter { thread ->
        val display = displayThreadTitle(thread.title, strings).lowercase()
        val raw = thread.title?.lowercase().orEmpty()
        needle in display || needle in raw || needle in thread.sessionId.lowercase()
    }
}

/** Formats a quiet compact relative age label such as `1m`, `2h`, `6d`, `1mo`, or `1y`. */
fun formatCompactRelativeTime(
    timestampMillis: Long,
    nowMillis: Long = System.currentTimeMillis(),
): String {
    if (timestampMillis <= 0L) return ""
    val elapsed = (nowMillis - timestampMillis).coerceAtLeast(0L)
    return when {
        elapsed < HOUR_MILLIS -> "${(elapsed / MINUTE_MILLIS).coerceAtLeast(1L)}m"
        elapsed < DAY_MILLIS -> "${elapsed / HOUR_MILLIS}h"
        elapsed < MONTH_MILLIS -> "${elapsed / DAY_MILLIS}d"
        elapsed < YEAR_MILLIS -> "${elapsed / MONTH_MILLIS}mo"
        else -> "${elapsed / YEAR_MILLIS}y"
    }
}

/** Formats a quiet neutral badge count capped at `99+`, or empty string when `<= 0`. */
fun formatCompactBadgeCount(count: Int): String = when {
    count <= 0 -> ""
    count > BADGE_COUNT_CAP -> "$BADGE_COUNT_CAP+"
    else -> count.toString()
}

/** Formats the compact sidebar footer connection status string. */
fun formatSidebarConnectionLabel(
    connectionPhase: ConnectionPhase,
    transportKind: TransportKind,
    tcpHost: String,
    tcpPort: Int,
    strings: AppStrings,
): String = when (connectionPhase) {
    ConnectionPhase.CONNECTED -> when (transportKind) {
        TransportKind.TCP -> if (strings.isZh) "远程 $tcpHost:$tcpPort" else "Remote $tcpHost:$tcpPort"
        TransportKind.EMBEDDED -> if (strings.isZh) "已连接 · 本地" else "Connected · Local"
    }
    ConnectionPhase.CONNECTING -> strings.connectingServer
    ConnectionPhase.DISCONNECTED -> strings.disconnectedBanner
    ConnectionPhase.ERROR -> strings.connectionFailed
}

/** Formats the ultra-short muted status tag beside the bottom-left Settings row. */
fun formatSidebarFooterStatus(
    connectionPhase: ConnectionPhase,
    transportKind: TransportKind,
    strings: AppStrings,
): String = when (connectionPhase) {
    ConnectionPhase.CONNECTED -> when (transportKind) {
        TransportKind.EMBEDDED -> if (strings.isZh) "本地" else "Local"
        TransportKind.TCP -> if (strings.isZh) "远程" else "Remote"
    }
    ConnectionPhase.CONNECTING -> if (strings.isZh) "连接中" else "Connecting"
    ConnectionPhase.DISCONNECTED -> if (strings.isZh) "已断开" else "Offline"
    ConnectionPhase.ERROR -> if (strings.isZh) "异常" else "Error"
}

/** Returns `true` when sidebar search should paginate beyond the initial 50 sessions. */
fun shouldFetchMoreSessionsForSearch(
    searchQuery: String,
    connected: Boolean,
    hasMoreSessions: Boolean,
    isLoading: Boolean,
): Boolean = connected && searchQuery.isNotBlank() && hasMoreSessions && !isLoading

/** Returns `true` when an active agent run just transitioned from running to idle. */
fun shouldRefreshGitAfterRun(wasRunning: Boolean, isRunning: Boolean): Boolean =
    wasRunning && !isRunning
