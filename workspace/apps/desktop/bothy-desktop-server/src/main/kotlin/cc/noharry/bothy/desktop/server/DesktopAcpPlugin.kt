@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.bothy.desktop.protocol.DesktopAcpAgentDeleteParams
import cc.noharry.bothy.desktop.protocol.DesktopAcpAgentDeleteResult
import cc.noharry.bothy.desktop.protocol.DesktopAcpAgentDto
import cc.noharry.bothy.desktop.protocol.DesktopAcpAgentSaveParams
import cc.noharry.bothy.desktop.protocol.DesktopAcpAgentsListResult
import cc.noharry.bothy.desktop.protocol.DesktopAcpMethods
import cc.noharry.bothy.desktop.protocol.DesktopAcpPendingPermissionDto
import cc.noharry.bothy.desktop.protocol.DesktopAcpPermissionRespondParams
import cc.noharry.bothy.desktop.protocol.DesktopAcpPermissionRespondResult
import cc.noharry.bothy.desktop.protocol.DesktopAcpRunCancelParams
import cc.noharry.bothy.desktop.protocol.DesktopAcpRunCancelResult
import cc.noharry.bothy.desktop.protocol.DesktopAcpRunDto
import cc.noharry.bothy.desktop.protocol.DesktopAcpRunStartParams
import cc.noharry.bothy.desktop.protocol.DesktopAcpRunsListResult
import cc.noharry.bothy.desktop.protocol.DesktopAcpToolCallDto
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * Desktop ACP bridge plugin exposing `desktop/acp/...` routes to configure external ACP v1 agents,
 * launch/resume/cancel runs with live streaming state, and interactively answer permission prompts.
 */
internal class DesktopAcpPlugin(
    private val configFile: Path,
    private val workspaceRoot: Path,
    private val clientFactory: (ConfiguredAcpAgentSpec, Path, CoroutineScope) -> DesktopAcpClient = { spec, cwd, sc ->
        DesktopAcpClient.spawnProcess(spec.command, cwd, spec.env, sc)
    },
) : AppServerPlugin, AutoCloseable {
    override val pluginId: String = "desktop-acp"

    private val pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runSeq = AtomicLong(1L)
    private val runsLock = Any()
    private val runs = LinkedHashMap<String, DesktopAcpRunDto>()
    private val activeClients = ConcurrentHashMap<String, DesktopAcpClient>()
    private val pendingPermissions = ConcurrentHashMap<Pair<String, String>, CompletableDeferred<Pair<String?, Boolean>>>()

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        buildRoutes().forEach(registrar::addExtensionRoute)
        registrar.addFeatureFlag("acp")
    }

    override fun close() {
        activeClients.values.forEach { runCatching { it.close() } }
        activeClients.clear()
        pendingPermissions.values.forEach { it.complete(null to true) }
        pendingPermissions.clear()
        pluginScope.cancel()
    }

    private fun buildRoutes(): List<ExtensionRoute> = listOf(
        route(DesktopAcpMethods.AGENTS_LIST.name) { _ ->
            val agents = DesktopAcpConfigStore.listAgents(configFile).map { it.toPublicDto() }
            val hint = DesktopAcpConfigStore.serverCommandHint(workspaceRoot)
            ProtocolJson.encodeToJsonElement(DesktopAcpAgentsListResult.serializer(), DesktopAcpAgentsListResult(agents, hint))
        },
        route(DesktopAcpMethods.AGENT_SAVE.name) { raw ->
            val p = ProtocolJson.decodeFromJsonElement(DesktopAcpAgentSaveParams.serializer(), raw ?: JsonObject(emptyMap()))
            val saved = DesktopAcpConfigStore.saveAgent(configFile, p)
            ProtocolJson.encodeToJsonElement(DesktopAcpAgentDto.serializer(), saved.toPublicDto())
        },
        route(DesktopAcpMethods.AGENT_DELETE.name) { raw ->
            val p = ProtocolJson.decodeFromJsonElement(DesktopAcpAgentDeleteParams.serializer(), raw ?: JsonObject(emptyMap()))
            val deleted = DesktopAcpConfigStore.deleteAgent(configFile, p.id)
            ProtocolJson.encodeToJsonElement(DesktopAcpAgentDeleteResult.serializer(), DesktopAcpAgentDeleteResult(deleted))
        },
        route(DesktopAcpMethods.RUNS_LIST.name) { _ ->
            val list = synchronized(runsLock) { runs.values.toList().reversed() }
            ProtocolJson.encodeToJsonElement(DesktopAcpRunsListResult.serializer(), DesktopAcpRunsListResult(list))
        },
        route(DesktopAcpMethods.RUN_START.name) { raw ->
            val p = ProtocolJson.decodeFromJsonElement(DesktopAcpRunStartParams.serializer(), raw ?: JsonObject(emptyMap()))
            val dto = startRun(p)
            ProtocolJson.encodeToJsonElement(DesktopAcpRunDto.serializer(), dto)
        },
        route(DesktopAcpMethods.RUN_CANCEL.name) { raw ->
            val p = ProtocolJson.decodeFromJsonElement(DesktopAcpRunCancelParams.serializer(), raw ?: JsonObject(emptyMap()))
            val cancelled = cancelRun(p.runId)
            ProtocolJson.encodeToJsonElement(DesktopAcpRunCancelResult.serializer(), DesktopAcpRunCancelResult(cancelled))
        },
        route(DesktopAcpMethods.PERMISSION_RESPOND.name) { raw ->
            val p = ProtocolJson.decodeFromJsonElement(DesktopAcpPermissionRespondParams.serializer(), raw ?: JsonObject(emptyMap()))
            val accepted = respondPermission(p)
            ProtocolJson.encodeToJsonElement(DesktopAcpPermissionRespondResult.serializer(), DesktopAcpPermissionRespondResult(accepted))
        },
    )

    private fun startRun(params: DesktopAcpRunStartParams): DesktopAcpRunDto {
        val spec = DesktopAcpConfigStore.findAgent(configFile, params.agentId)
            ?: throw IllegalArgumentException("Unknown ACP agent '${params.agentId}'.")
        require(spec.enabled) { "ACP agent '${spec.id}' is disabled." }
        val prompt = params.prompt.trim()
        require(prompt.isNotEmpty()) { "ACP prompt must not be blank." }
        val runId = "acp-${runSeq.getAndIncrement()}-${System.currentTimeMillis()}"
        val effectiveCwd = params.cwd?.trim()?.takeIf { it.isNotEmpty() }?.let(Path::of)
            ?: spec.cwd?.let(Path::of)
            ?: workspaceRoot
        val initial = DesktopAcpRunDto(
            runId = runId,
            agentId = spec.id,
            agentLabel = spec.label,
            acpSessionId = params.sessionId?.trim()?.takeIf { it.isNotEmpty() },
            prompt = prompt,
            status = "RUNNING",
            startedAtMillis = System.currentTimeMillis(),
        )
        putRun(initial)
        pluginScope.launch { executeRun(runId, spec, prompt, params.sessionId, params.mode ?: spec.mode, effectiveCwd) }
        return initial
    }

    private suspend fun executeRun(
        runId: String,
        spec: ConfiguredAcpAgentSpec,
        prompt: String,
        resumeSessionId: String?,
        mode: String?,
        cwd: Path,
    ) {
        val client = try {
            clientFactory(spec, cwd, pluginScope)
        } catch (t: Throwable) {
            updateRun(runId) { it.copy(status = "FAILED", error = t.message ?: t::class.simpleName, finishedAtMillis = System.currentTimeMillis()) }
            return
        }
        activeClients[runId] = client
        try {
            client.initialize()
            val result = client.runPrompt(prompt, cwd.toAbsolutePath().toString(), resumeSessionId, mode, buildObserver(runId))
            val finalStatus = if (result.stopReason == "cancelled") "CANCELLED" else "COMPLETED"
            updateRun(runId) {
                it.copy(
                    acpSessionId = result.acpSessionId,
                    status = finalStatus,
                    stopReason = result.stopReason,
                    pendingPermission = null,
                    finishedAtMillis = System.currentTimeMillis(),
                )
            }
        } catch (c: CancellationException) {
            updateRun(runId) { it.copy(status = "CANCELLED", stopReason = "cancelled", pendingPermission = null, finishedAtMillis = System.currentTimeMillis()) }
            throw c
        } catch (t: Throwable) {
            updateRun(runId) {
                it.copy(status = "FAILED", error = t.message ?: t::class.simpleName, pendingPermission = null, finishedAtMillis = System.currentTimeMillis())
            }
        } finally {
            activeClients.remove(runId)
            clearRunPermissions(runId)
            runCatching { client.close() }
        }
    }

    private fun buildObserver(runId: String): DesktopAcpRunObserver = object : DesktopAcpRunObserver {
        override fun onSessionReady(acpSessionId: String) = updateRun(runId) { it.copy(acpSessionId = acpSessionId) }
        override fun onMessageChunk(text: String) = updateRun(runId) { it.copy(outputText = it.outputText + text) }
        override fun onThoughtChunk(text: String) = updateRun(runId) { it.copy(thoughtText = it.thoughtText + text) }
        override fun onToolCall(call: DesktopAcpToolCallDto) = updateRun(runId) { it.copy(toolCalls = mergeAcpToolCall(it.toolCalls, call)) }
        override fun onPlan(steps: List<String>) = updateRun(runId) { it.copy(planSteps = steps) }
        override suspend fun onPermissionRequest(req: DesktopAcpPendingPermissionDto): Pair<String?, Boolean> {
            val deferred = CompletableDeferred<Pair<String?, Boolean>>()
            pendingPermissions[runId to req.requestId] = deferred
            updateRun(runId) { it.copy(pendingPermission = req) }
            return try {
                deferred.await()
            } finally {
                pendingPermissions.remove(runId to req.requestId)
                updateRun(runId) { if (it.pendingPermission?.requestId == req.requestId) it.copy(pendingPermission = null) else it }
            }
        }
    }

    private suspend fun cancelRun(runId: String): Boolean {
        val client = activeClients[runId] ?: return false
        clearRunPermissions(runId)
        runCatching { client.cancelActiveSession() }
        return true
    }

    private fun respondPermission(params: DesktopAcpPermissionRespondParams): Boolean {
        val deferred = pendingPermissions.remove(params.runId to params.requestId) ?: return false
        return deferred.complete(params.optionId to params.cancelled)
    }

    private fun clearRunPermissions(runId: String) {
        pendingPermissions.keys.filter { it.first == runId }.forEach { key ->
            pendingPermissions.remove(key)?.complete(null to true)
        }
    }

    private fun putRun(run: DesktopAcpRunDto) = synchronized(runsLock) {
        runs[run.runId] = run
        while (runs.size > MAX_RETAINED_RUNS) {
            val oldest = runs.keys.firstOrNull() ?: break
            if (activeClients.containsKey(oldest)) break
            runs.remove(oldest)
        }
    }

    private fun updateRun(runId: String, transform: (DesktopAcpRunDto) -> DesktopAcpRunDto) {
        synchronized(runsLock) {
            runs[runId]?.let { runs[runId] = transform(it) }
        }
    }

    private fun route(method: String, block: suspend (JsonElement?) -> JsonElement): ExtensionRoute =
        ExtensionRoute(method = method, ownerId = pluginId, requiresInteractive = false, handler = ExtensionRpcHandler { raw, _ -> block(raw) })

    private companion object {
        const val MAX_RETAINED_RUNS = 30
    }
}

private fun mergeAcpToolCall(existing: List<DesktopAcpToolCallDto>, incoming: DesktopAcpToolCallDto): List<DesktopAcpToolCallDto> {
    if (incoming.callId.isBlank()) return existing + incoming
    val idx = existing.indexOfFirst { it.callId == incoming.callId }
    if (idx < 0) return existing + incoming
    val prev = existing[idx]
    val merged = DesktopAcpToolCallDto(
        callId = prev.callId,
        title = incoming.title.ifBlank { prev.title },
        kind = incoming.kind.ifBlank { prev.kind },
        status = incoming.status.ifBlank { prev.status },
        output = incoming.output.ifBlank { prev.output },
    )
    return existing.toMutableList().also { it[idx] = merged }
}
