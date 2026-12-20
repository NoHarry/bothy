@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.SessionSummaryDto
import cc.noharry.bothy.client.protocol.ConversationItem
import cc.noharry.bothy.client.protocol.ToolCallItem
import cc.noharry.bothy.client.protocol.ToolCallStatus
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive

/** Toggles server Plan Mode (read-only exploration & planning) via `config/setOption("planMode", ...)`. */
suspend fun BothyStore.setPlanMode(enabled: Boolean): Boolean = guardAction {
    val snap = requireClient().setConfigOption("planMode", JsonPrimitive(enabled))
    applyConfigUpdate(snap)
    if (!disposed.load()) {
        updateStateImmediate { it.copy(planMode = enabled) }
        refreshWorkspaceStatusSilently()
    }
}

/** Loads the next page of sessions using [BothyState.sessionsNextCursor] if more exist. */
suspend fun BothyStore.loadMoreSessions(limit: Int = 50): Boolean {
    val cursor = currentState.sessionsNextCursor?.takeIf { it.isNotBlank() } ?: return false
    val client = activeClient.load() ?: return false
    val generation = connectGen.load()
    if (!currentState.connected || disposed.load()) return false
    updateStateImmediate { it.copy(sessionsLoading = true) }
    return try {
        val page = client.listSessions(limit = limit, cursor = cursor)
        if (isStaleGeneration(generation)) return false
        val added = appendSessionPage(page.items, page.nextCursor)
        added > 0
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        // Keep currently loaded sessions on transient pagination error.
        false
    } finally {
        if (!isStaleGeneration(generation)) {
            updateStateImmediate { it.copy(sessionsLoading = false) }
        }
    }
}

/**
 * Paginates beyond the initial 50 sessions while [BothyState.sessionsNextCursor] is present so
 * sidebar search can discover older sessions across pages.
 */
suspend fun BothyStore.loadSessionsForSearch(
    maxPages: Int = 20,
    pageSize: Int = 50,
): Int {
    val client = activeClient.load() ?: return 0
    val generation = connectGen.load()
    var cursor = currentState.sessionsNextCursor?.takeIf { it.isNotBlank() } ?: return 0
    if (!currentState.connected || disposed.load()) return 0
    val seenCursors = hashSetOf(cursor)
    var totalAdded = 0
    var pagesLoaded = 0
    updateStateImmediate { it.copy(sessionsLoading = true) }
    try {
        while (pagesLoaded < maxPages && !isStaleGeneration(generation)) {
            val page = client.listSessions(limit = pageSize, cursor = cursor)
            if (isStaleGeneration(generation)) break
            val next = page.nextCursor?.takeIf { it.isNotBlank() && it !in seenCursors }
            totalAdded += appendSessionPage(page.items, next)
            pagesLoaded++
            if (next == null) break
            seenCursors += next
            cursor = next
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        // Preserve already-fetched pages on transient pagination failure.
    } finally {
        if (!isStaleGeneration(generation)) {
            updateStateImmediate { it.copy(sessionsLoading = false) }
        }
    }
    return totalAdded
}

private fun BothyStore.appendSessionPage(
    incoming: List<SessionSummaryDto>,
    nextCursor: String?,
): Int {
    var added = 0
    updateStateImmediate { s ->
        val merged = mergeUniqueSessions(existing = s.sessions, incoming = incoming)
        added = merged.size - s.sessions.size
        s.copy(sessions = merged, sessionsNextCursor = nextCursor)
    }
    return added
}

internal fun mergeUniqueSessions(
    existing: List<SessionSummaryDto>,
    incoming: List<SessionSummaryDto>,
): List<SessionSummaryDto> {
    if (incoming.isEmpty()) return existing
    val seen = existing.mapTo(hashSetOf()) { it.sessionId }
    val appended = incoming.filter { it.sessionId !in seen }
    return if (appended.isEmpty()) existing else existing + appended
}

internal suspend fun BothyStore.refreshWorkspaceStatusSilently() {
    if (currentState.workspacePath.isNullOrBlank() || disposed.load()) return
    val client = activeClient.load() ?: return
    try {
        applyWorkspaceStatus(client.workspaceStatus())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        // Optional desktop-only RPC; ignore cleanly on mobile/non-desktop hosts.
    }
}

internal fun BothyStore.applyWorkspaceStatus(status: cc.noharry.bothy.client.protocol.WorkspaceStatusDto) {
    updateStateImmediate { s ->
        val nextWindow = status.contextWindowTokens?.takeIf { it > 0L } ?: s.contextUsage.windowTokens
        s.copy(
            workspacePath = status.workspaceRoot.takeIf { root -> root.isNotBlank() },
            planMode = status.planMode,
            contextUsage = s.contextUsage.copy(windowTokens = nextWindow),
        )
    }
}

/**
 * Settles orphaned [ToolCallStatus.RUNNING] items loaded from historical/completed turns so
 * closed sessions never render perpetual "running" spinners or labels.
 */
internal fun settleStaleRunningToolItems(
    items: List<ConversationItem>,
    activeTurnId: String?,
): List<ConversationItem> {
    if (items.none { it is ToolCallItem && it.status == ToolCallStatus.RUNNING }) return items
    return items.map { item ->
        if (item !is ToolCallItem || item.status != ToolCallStatus.RUNNING) return@map item
        val belongsToLiveTurn = !activeTurnId.isNullOrBlank() && (item.turnId.isNullOrBlank() || item.turnId == activeTurnId)
        if (belongsToLiveTurn) return@map item
        val settled = if (!item.resultJson.isNullOrBlank() || item.finishedAt != null) ToolCallStatus.DONE else ToolCallStatus.UNKNOWN
        item.copy(status = settled)
    }
}
