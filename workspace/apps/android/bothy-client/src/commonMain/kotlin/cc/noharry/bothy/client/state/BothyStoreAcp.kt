@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package cc.noharry.bothy.client.state

import cc.noharry.bothy.client.protocol.DesktopAcpAgentSaveParams
import cc.noharry.bothy.client.protocol.DesktopAcpPermissionRespondParams
import cc.noharry.bothy.client.protocol.DesktopAcpRunDto
import cc.noharry.bothy.client.protocol.DesktopAcpRunStartParams

/** Refreshes configured external ACP agents and server command hint from desktop server. */
suspend fun BothyStore.refreshAcpAgents() {
    val client = activeClient.load()
    val generation = connectGen.load()
    if (client == null || !currentState.connected) return
    try {
        val result = client.listDesktopAcpAgents()
        if (isStaleGeneration(generation)) return
        updateStateImmediate { it.copy(acpAgents = result.agents, acpServerCommandHint = result.serverCommandHint) }
    } catch (_: Throwable) {
        // Ignore on hosts without desktop ACP bridge (e.g., mobile servers).
    }
}

/** Saves or updates an external ACP agent entry and refreshes the list. */
suspend fun BothyStore.saveAcpAgent(params: DesktopAcpAgentSaveParams): Boolean = guardAction {
    requireClient().saveDesktopAcpAgent(params)
    refreshAcpAgents()
}

/** Deletes an external ACP agent entry and refreshes the list. */
suspend fun BothyStore.deleteAcpAgent(id: String): Boolean {
    var deleted = false
    val ok = guardAction {
        deleted = requireClient().deleteDesktopAcpAgent(id).deleted
        if (deleted) refreshAcpAgents()
    }
    return ok && deleted
}

/** Refreshes active and recent ACP runs from the desktop server. */
suspend fun BothyStore.refreshAcpRuns() {
    val client = activeClient.load()
    val generation = connectGen.load()
    if (client == null || !currentState.connected) return
    try {
        val result = client.listDesktopAcpRuns()
        if (isStaleGeneration(generation)) return
        updateStateImmediate { it.copy(acpRuns = result.runs) }
    } catch (_: Throwable) {
        // Ignore on hosts without desktop ACP bridge.
    }
}

/** Starts a new ACP prompt turn (optionally resuming [sessionId]) and updates state immediately. */
suspend fun BothyStore.startAcpRun(
    agentId: String,
    prompt: String,
    sessionId: String? = null,
    cwd: String? = null,
    mode: String? = null,
): DesktopAcpRunDto? {
    var started: DesktopAcpRunDto? = null
    val ok = guardAction {
        started = requireClient().startDesktopAcpRun(
            DesktopAcpRunStartParams(agentId = agentId, prompt = prompt, sessionId = sessionId, cwd = cwd, mode = mode),
        )
        refreshAcpRuns()
    }
    return if (ok) started else null
}

/** Sends ACP `session/cancel` to an active run and refreshes runs. */
suspend fun BothyStore.cancelAcpRun(runId: String): Boolean {
    var cancelled = false
    val ok = guardAction {
        cancelled = requireClient().cancelDesktopAcpRun(runId).cancelled
        refreshAcpRuns()
    }
    return ok && cancelled
}

/** Answers an interactive ACP `session/request_permission` prompt from an external ACP agent. */
suspend fun BothyStore.respondAcpPermission(
    runId: String,
    requestId: String,
    optionId: String? = null,
    cancelled: Boolean = false,
): Boolean {
    var accepted = false
    val ok = guardAction {
        accepted = requireClient().respondDesktopAcpPermission(
            DesktopAcpPermissionRespondParams(runId = runId, requestId = requestId, optionId = optionId, cancelled = cancelled),
        ).accepted
        refreshAcpRuns()
    }
    return ok && accepted
}
