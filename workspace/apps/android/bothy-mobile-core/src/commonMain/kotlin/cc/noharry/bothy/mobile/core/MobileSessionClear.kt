package cc.noharry.bothy.mobile.core

import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.SessionListParams
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.transport.MessageChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Deletes every non-deleted root session (and its cascaded subagent tree) across all catalog pages
 * through an in-process [AppClient], propagating failures and verifying the catalog is empty afterward.
 */
suspend fun clearAllSessionsPaginated(
    openChannel: () -> MessageChannel,
    clientName: String = "bothy-mobile-clear",
    pageSize: Int = DEFAULT_CLEAR_PAGE_SIZE,
) {
    require(pageSize > 0) { "pageSize must be positive." }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val channel = openChannel()
    val client = AppClient(channel, scope)
    try {
        client.initialize(InitializeParams(clientName = clientName, clientVersion = MOBILE_SERVER_VERSION))
        deleteAllSessionPages(client, pageSize)
    } finally {
        runCatching { client.close() }
        runCatching { channel.close() }
        scope.cancel()
    }
}

private suspend fun deleteAllSessionPages(client: AppClient, pageSize: Int) {
    var previousPageIds: Set<String> = emptySet()
    while (true) {
        val page = client.listSessions(
            SessionListParams(
                includeSubagents = false,
                includeDeleted = false,
                cursor = null,
                limit = pageSize,
            ),
        )
        if (page.items.isEmpty()) break
        val pageIds = page.items.map { it.sessionId }.toSet()
        check(pageIds != previousPageIds) {
            "Session clear made no progress deleting sessions: ${pageIds.take(5)}"
        }
        for (summary in page.items) {
            val result = client.deleteSession(summary.sessionId)
            check(result.deleted) { "Failed to delete session ${summary.sessionId}" }
        }
        previousPageIds = pageIds
    }
    val remaining = client.listSessions(
        SessionListParams(includeSubagents = true, includeDeleted = false, limit = 1),
    )
    check(remaining.items.isEmpty()) {
        "Sessions remained after clear: ${remaining.items.map { it.sessionId }}"
    }
}

private const val DEFAULT_CLEAR_PAGE_SIZE = 200
