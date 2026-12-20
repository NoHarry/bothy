@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.core.AppServer
import cc.noharry.agent.appserver.plugin.*
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.agent.kit.subagent.*
import cc.noharry.agent.kit.swarm.SwarmWorkspaceProvisioner
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.spi.*
import cc.noharry.agent.spi.SandboxMode as ToolSandboxMode
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.TreeId
import cc.noharry.bothy.desktop.protocol.*
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import cc.noharry.bothy.desktop.tools.process.DesktopExecutionSandbox
import cc.noharry.bothy.desktop.tools.workspace.*
import cc.noharry.bothy.desktop.tools.worktree.*
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement

/** Lazy Git worktree provisioner, per-workspace [WorkspaceResources] router, and `worktree` RPC plugin. */
internal class DesktopWorktreeManager(
    private val store: SessionStore, private val primary: WorkspaceResources,
    private val bothyHome: Path, private val storageDir: Path,
    private val protectedRoots: Set<Path>, private val agentsFallbackMd: String,
    private val config: DesktopHostConfig, private val sandbox: DesktopExecutionSandbox,
) : SwarmWorkspaceProvisioner, AppServerPlugin, AutoCloseable {
    override val pluginId: String = "desktop-worktrees"

    private val backend by lazy { GitWorktreeBackend(primary.workspaceRoot, bothyHome, storageDir) }
    private val serverRef = AtomicReference<AppServer?>(); private val hasWorktrees = AtomicBoolean(false)
    private val resources = ConcurrentHashMap<String, WorkspaceResources>(); private val sessionWorkspaceCache = ConcurrentHashMap<String, String>()
    private val workspaceLocks = ConcurrentHashMap<String, Mutex>(); private val rawTreeBySanitized = ConcurrentHashMap<String, TreeId>()
    private val memberNameByKey = ConcurrentHashMap<Pair<String, String>, String>()

    fun bindServer(server: AppServer) { serverRef.set(server) }
    internal fun activeResourcesFor(workspaceId: String): WorkspaceResources? = resources[workspaceId]
    internal fun allActiveResources(): List<WorkspaceResources> = resources.values.toList()
    suspend fun isIsolatedWorktreeSession(sessionId: String): Boolean = resolveSessionWorkspaceId(sessionId) != null

    internal suspend fun provisionForSubagent(
        parentSessionId: SessionId,
        childSessionId: SessionId,
        policy: AgentProfilePolicy,
    ): String? {
        if (policy.workspace == WorkspaceIsolationMode.INHERIT) return null
        val parentRec = store.getSummary(parentSessionId, includeDeleted = false)
        val treeId = parentRec?.treeId ?: TreeId(parentSessionId.value.substringBefore(':'))
        val memberSuffix = childSessionId.value.removePrefix("${treeId.value}:").replace(':', '-').ifBlank { childSessionId.value }
        val wsId = resolveWorkspaceId(
            treeId = treeId,
            memberName = memberSuffix,
            preset = policy.basePreset,
            isolation = policy.workspace,
            requestedWorkspaceId = null,
            parallelWriterCount = resources.size,
        ) ?: return null
        sessionWorkspaceCache[childSessionId.value] = wsId
        return wsId
    }

    fun routingToolProviders(): List<ToolProvider> = primary.toolProviders().map { base ->
        WorkspaceRoutingToolProvider(base, base.providerId == ApplyPatchToolProvider.PROVIDER_ID) { sid, pid ->
            val wsId = resolveSessionWorkspaceId(sid) ?: return@WorkspaceRoutingToolProvider primary.workspaceId to base
            wsId to resolveActiveResources(wsId)?.toolProviders()?.firstOrNull { it.providerId == pid }
        }
    }

    suspend fun toolProvidersForWorkspace(workspaceId: String?): List<ToolProvider> =
        if (workspaceId.isNullOrBlank() || workspaceId == primary.workspaceId) primary.toolProviders()
        else resolveActiveResources(workspaceId)?.toolProviders().orEmpty()

    override suspend fun resolveWorkspaceId(
        treeId: TreeId, memberName: String, preset: AgentPreset,
        isolation: WorkspaceIsolationMode, requestedWorkspaceId: String?, parallelWriterCount: Int,
    ): String? {
        val role = if (preset == AgentPreset.VERIFIER) WorktreeRole.VERIFIER else WorktreeRole.WRITER
        val req = requestedWorkspaceId?.trim()?.takeIf(String::isNotEmpty)
        if (req != null) return resolveExplicitRequest(treeId, memberName, role, req)
        return when (isolation) {
            WorkspaceIsolationMode.INHERIT -> null
            WorkspaceIsolationMode.ISOLATED -> provisionNew(treeId, memberName, role)
            WorkspaceIsolationMode.ISOLATED_WHEN_PARALLEL ->
                if (io { backend.isGitRepository() }) provisionNew(treeId, memberName, role) else null
            WorkspaceIsolationMode.ISOLATED_WHEN_NEEDED -> if (parallelWriterCount >= 1 && io { backend.isGitRepository() }) provisionNew(treeId, memberName, role) else null
        }
    }

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addFeatureFlag("worktrees")
        listOf<Pair<String, suspend (JsonElement?) -> JsonElement>>(
            DesktopExtensionMethods.WORKTREE_LIST.name to { handleList(it) },
            DesktopExtensionMethods.WORKTREE_DIFF.name to { handleDiff(it) },
            DesktopExtensionMethods.WORKTREE_INTEGRATE.name to { handleIntegrate(it) },
            DesktopExtensionMethods.WORKTREE_DISCARD.name to { handleDiscard(it) },
        ).forEach { (m, fn) -> registrar.addExtensionRoute(ExtensionRoute(m, pluginId, false, ExtensionRpcHandler { raw, _ -> fn(raw) })) }
    }

    override suspend fun onShutdown() { close() }
    override fun close() {
        resources.values.toList().forEach { runCatching { it.close() } }
        resources.clear(); workspaceLocks.clear(); sessionWorkspaceCache.clear()
    }

    private suspend fun resolveExplicitRequest(treeId: TreeId, memberName: String, role: WorktreeRole, req: String): String? = when (req.lowercase()) {
        "inherit", "primary" -> null
        "worktree", "isolated", "share", "branch" -> provisionNew(treeId, memberName, role)
        else -> {
            val st = io { backend.findByWorkspaceId(req) } ?: throw WorktreeException(WorktreeErrorCodes.WORKTREE_NOT_FOUND, "Unknown worktree workspace '$req'.")
            if (!st.checkoutExists || st.metadata.state == WorktreeState.DISCARDED) throw WorktreeException(WorktreeErrorCodes.ALREADY_DISCARDED, "Worktree '$req' is not active.")
            hasWorktrees.set(true); resources.computeIfAbsent(req) { createResources(req, Path.of(st.metadata.checkoutPath)) }; req
        }
    }

    private suspend fun provisionNew(treeId: TreeId, memberName: String, role: WorktreeRole): String {
        val sId = sanitizeId(treeId.value); val mId = sanitizeId(memberName)
        rawTreeBySanitized[sId] = treeId; memberNameByKey[sId to mId] = memberName
        val prov = io { backend.provision(sId, mId, role) }
        resources[prov.metadata.workspaceId] = createResources(prov.metadata.workspaceId, prov.checkoutDir)
        hasWorktrees.set(true); return prov.metadata.workspaceId
    }

    private suspend fun resolveSessionWorkspaceId(sessionId: String): String? {
        sessionWorkspaceCache[sessionId]?.let { return it.takeUnless { v -> v == PRIMARY_SENTINEL } }
        val summary = store.getSummary(SessionId(sessionId), includeDeleted = false) ?: return null
        val effective = summary.workspaceId?.takeIf { it.isNotBlank() && it != primary.workspaceId }
        sessionWorkspaceCache[sessionId] = effective ?: PRIMARY_SENTINEL; return effective
    }

    private suspend fun resolveActiveResources(workspaceId: String): WorkspaceResources? {
        resources[workspaceId]?.let { cached ->
            if (Files.isDirectory(cached.workspaceRoot)) return cached
            resources.remove(workspaceId, cached); runCatching { cached.close() }
        }
        if (!Files.isDirectory(bothyHome.resolve("worktrees"))) return null
        val st = catching({ null }) { io { backend.findByWorkspaceId(workspaceId) } } ?: return null
        if (!st.checkoutExists || st.metadata.state == WorktreeState.DISCARDED || st.metadata.state == WorktreeState.MERGED) return null
        hasWorktrees.set(true)
        return resources.computeIfAbsent(workspaceId) { createResources(workspaceId, Path.of(st.metadata.checkoutPath)) }
    }

    private fun createResources(wsId: String, dir: Path): WorkspaceResources = WorkspaceResources.create(
        WorkspaceResourcesConfig(
            wsId, dir, protectedRoots, agentsFallbackMd, config.enablePatchTool, config.enableShellTools,
            config.allowedParentEnvKeys, toToolSandboxMode(config.sandboxMode), sandbox, checkpointManager = null,
            bothyHome = bothyHome, trackWorkspaceMutationsWithoutCheckpoints = true,
        ),
    )

    private suspend fun handleList(raw: JsonElement?): JsonElement {
        val p = raw?.let { ProtocolJson.decodeFromJsonElement(WorktreeListParams.serializer(), it) } ?: WorktreeListParams()
        val list = if (!hasWorktrees.get() && !Files.isDirectory(bothyHome.resolve("worktrees"))) emptyList()
        else catching({ emptyList() }) { io { backend.listPersisted(p.swarmId?.let(::sanitizeId)) } }
        return encode(WorktreeListResult.serializer(), WorktreeListResult(list.map { st ->
            WorktreeSummaryDto(st.metadata.workspaceId, st.metadata.swarmId, st.metadata.memberId, st.metadata.role.name.lowercase(),
                st.metadata.baseSha, st.metadata.branch, st.metadata.checkoutPath, st.metadata.state.name.lowercase(), st.dirty, st.changedFiles)
        }))
    }

    private suspend fun handleDiff(raw: JsonElement?): JsonElement {
        val p = decode(WorktreeDiffParams.serializer(), raw)
        val res = try {
            val d = io { backend.diff(p.workspaceId, p.maxBytes) }
            WorktreeDiffResult(true, d.workspaceId, d.branch, d.baseSha, d.changedFiles, d.diff, d.truncated, d.stat)
        } catch (e: WorktreeException) { WorktreeDiffResult(false, p.workspaceId, message = "${e.code}: ${e.message}") }
        return encode(WorktreeDiffResult.serializer(), res)
    }

    private suspend fun handleIntegrate(raw: JsonElement?): JsonElement {
        val p = decode(WorktreeIntegrateParams.serializer(), raw)
        val st = catching({ null }) { io { backend.findByWorkspaceId(p.workspaceId) } }
            ?: return encode(WorktreeIntegrateResult.serializer(), WorktreeIntegrateResult(false, p.workspaceId, message = "${WorktreeErrorCodes.WORKTREE_NOT_FOUND}: Unknown worktree '${p.workspaceId}'."))
        if (!p.confirm && st.metadata.state != WorktreeState.DISCARDED && st.metadata.role != WorktreeRole.VERIFIER) {
            return encode(WorktreeIntegrateResult.serializer(), WorktreeIntegrateResult(false, p.workspaceId, requiresConfirmation = true, preserved = true,
                message = "Confirm worktree integration for '${p.workspaceId}' (${st.changedFiles.size} changed file(s)) with confirm=true."))
        }
        freezeMemberAndCloseResources(st.metadata, "worktree-integrate")
        val out = catching({ WorktreeIntegrateOutcome.Rejected(p.workspaceId, WorktreeErrorCodes.GIT_COMMAND_FAILED, it.message ?: "Integrate failed.") }) { io { backend.integrate(p.workspaceId) } }
        val res = when (out) {
            is WorktreeIntegrateOutcome.Merged -> WorktreeIntegrateResult(true, out.metadata.workspaceId, out.mergedSha, preserved = false, message = out.message)
            is WorktreeIntegrateOutcome.Conflicted -> WorktreeIntegrateResult(false, out.metadata.workspaceId, conflicts = out.conflicts, preserved = true, message = out.message)
            is WorktreeIntegrateOutcome.Rejected -> WorktreeIntegrateResult(false, out.workspaceId, preserved = true, message = "${out.code}: ${out.message}")
        }
        return encode(WorktreeIntegrateResult.serializer(), res)
    }

    private suspend fun handleDiscard(raw: JsonElement?): JsonElement {
        val p = decode(WorktreeDiscardParams.serializer(), raw)
        val st = catching({ null }) { io { backend.findByWorkspaceId(p.workspaceId) } }
            ?: return encode(WorktreeDiscardResult.serializer(), WorktreeDiscardResult(false, p.workspaceId, message = "${WorktreeErrorCodes.WORKTREE_NOT_FOUND}: Unknown worktree '${p.workspaceId}'."))
        if (!p.confirm && (st.dirty || st.changedFiles.isNotEmpty() || st.metadata.state == WorktreeState.CONFLICTED)) {
            return encode(WorktreeDiscardResult.serializer(), WorktreeDiscardResult(false, p.workspaceId, requiresConfirmation = true,
                message = "Worktree '${p.workspaceId}' has uncommitted or unmerged changes; retry with confirm=true to discard."))
        }
        freezeMemberAndCloseResources(st.metadata, "worktree-discard")
        val res = when (val out = io { backend.discard(p.workspaceId, forceDirty = p.confirm) }) {
            is WorktreeDiscardOutcome.Discarded -> WorktreeDiscardResult(true, out.metadata.workspaceId, discarded = true, message = out.message)
            is WorktreeDiscardOutcome.RequiresForce -> WorktreeDiscardResult(false, out.metadata.workspaceId, requiresConfirmation = true, message = out.message)
            is WorktreeDiscardOutcome.NotFound -> WorktreeDiscardResult(false, out.workspaceId, message = out.message)
        }
        return encode(WorktreeDiscardResult.serializer(), res)
    }

    private suspend fun freezeMemberAndCloseResources(meta: WorktreeMetadata, reason: String) {
        catching({ false }) { serverRef.get()?.swarmCoordinator?.closeMember(rawTreeBySanitized[meta.swarmId] ?: TreeId(meta.swarmId), memberNameByKey[meta.swarmId to meta.memberId] ?: meta.memberId, reason) }
        resources.remove(meta.workspaceId)?.let { runCatching { it.close() } }; workspaceLocks.remove(meta.workspaceId)
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
    private suspend fun <T> catching(fallback: (Throwable) -> T, block: suspend () -> T): T = try { block() } catch (c: CancellationException) { throw c } catch (t: Throwable) { fallback(t) }
    private fun <T> decode(s: KSerializer<T>, raw: JsonElement?): T = ProtocolJson.decodeFromJsonElement(s, raw ?: throw IllegalArgumentException("Missing JSON-RPC params."))
    private fun <T> encode(s: KSerializer<T>, v: T): JsonElement = ProtocolJson.encodeToJsonElement(s, v)

    private inner class WorkspaceRoutingToolProvider(
        private val base: ToolProvider, private val serializePerWorkspace: Boolean,
        private val resolver: suspend (String, String) -> Pair<String, ToolProvider?>,
    ) : ToolProvider by base {
        override val providerConcurrency: ProviderConcurrencyDeclaration = if (serializePerWorkspace) ProviderConcurrencyDeclaration.threadSafe(8) else base.providerConcurrency
        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            val (wsKey, target) = resolver(context.sessionId, providerId)
            target ?: return ToolCallResult(false, """{"ok":false,"code":"WORKTREE_UNAVAILABLE","message":"Worktree '$wsKey' is not active."}""", outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED)
            return if (serializePerWorkspace) workspaceLocks.computeIfAbsent(wsKey) { Mutex() }.withLock { target.callTool(toolName, argumentsJson, context) }
            else target.callTool(toolName, argumentsJson, context)
        }
    }

    companion object {
        private const val PRIMARY_SENTINEL = "\u0000primary"
        private val SAFE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
        internal fun sanitizeId(raw: String): String {
            val t = raw.trim(); if (SAFE_ID_REGEX.matches(t) && ".." !in t) return t
            val clean = t.replace(Regex("[^A-Za-z0-9._-]"), "_").replace("..", "_").trimStart('.', '_', '-')
            val hash = MessageDigest.getInstance("SHA-256").digest(t.toByteArray()).take(4).joinToString("") { "%02x".format(it) }
            return ((clean.ifBlank { "id" }).take(54) + "-" + hash).take(64)
        }
        private fun toToolSandboxMode(mode: ProtocolSandboxMode): ToolSandboxMode = when (mode) {
            ProtocolSandboxMode.STRICT -> ToolSandboxMode.STRICT; ProtocolSandboxMode.AUTO -> ToolSandboxMode.AUTO; ProtocolSandboxMode.OFF -> ToolSandboxMode.OFF
        }
    }
}
