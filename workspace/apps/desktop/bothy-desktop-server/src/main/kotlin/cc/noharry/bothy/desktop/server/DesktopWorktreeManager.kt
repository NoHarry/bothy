@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.appserver.plugin.*
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.agent.kit.board.BoardMemberRecord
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
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
private data class PersistedWorktreeBinding(
    val sessionId: String,
    val treeId: String,
    val workspaceId: String,
    val memberId: String,
    val generation: String = "legacy",
)

@Serializable
private data class PersistedWorktreeOwner(
    val workspaceId: String,
    val treeId: String,
    val memberId: String,
    val sessionId: String? = null,
    val generation: String = "legacy",
)

@Serializable
private data class PersistedWorktreeRegistry(
    val sessions: Map<String, PersistedWorktreeBinding>,
    val workspaces: Map<String, PersistedWorktreeOwner>,
)

private sealed interface RegistrySessionLookup {
    data class Found(val binding: PersistedWorktreeBinding) : RegistrySessionLookup
    data object NotFound : RegistrySessionLookup
    data class Corrupted(val reason: String) : RegistrySessionLookup
}

private sealed interface RegistryOwnerLookup {
    data class Found(val owner: PersistedWorktreeOwner) : RegistryOwnerLookup
    data object NotFound : RegistryOwnerLookup
    data class Corrupted(val reason: String) : RegistryOwnerLookup
}

/** Callback stopping any active Swarm member, one-shot child assignment, or direct child turn bound to a worktree. */
internal fun interface WorktreeExecutionCanceller {
    suspend fun cancelAndConfirmStopped(
        treeId: TreeId,
        memberName: String,
        sessionId: String?,
        workspaceId: String,
        reason: String,
    ): Boolean
}

/** Lazy Git worktree provisioner, per-workspace [WorkspaceResources] router, and `worktree` RPC plugin. */
internal class DesktopWorktreeManager(
    private val store: SessionStore, private val primary: WorkspaceResources,
    private val bothyHome: Path, private val storageDir: Path,
    private val protectedRoots: Set<Path>, private val agentsFallbackMd: String,
    private val config: DesktopHostConfig, private val sandbox: DesktopExecutionSandbox,
) : SwarmWorkspaceProvisioner, AppServerPlugin, AutoCloseable {
    override val pluginId: String = "desktop-worktrees"

    private val backend by lazy { GitWorktreeBackend(primary.workspaceRoot, bothyHome, storageDir) }
    private val executionCancellerRef = AtomicReference<WorktreeExecutionCanceller?>(null)
    private val runtimeBridgeRef = AtomicReference<PluginRuntimeBridge?>(null)
    private val hasWorktrees = AtomicBoolean(false)
    private val resources = ConcurrentHashMap<String, WorkspaceResources>()
    private var swarmMemberLookup: (suspend (TreeId, String) -> BoardMemberRecord?)? = null
    private val workspaceLocks = ConcurrentHashMap<String, Mutex>()
    private val disposalLocks = ConcurrentHashMap<String, Mutex>()
    private val fencedWorkspaces = ConcurrentHashMap.newKeySet<String>()
    private val registryLock = Any()
    private val registryPath: Path = storageDir.resolve(PERSISTED_REGISTRY_FILE)
    private val registryLockPath: Path = storageDir.resolve(PERSISTED_REGISTRY_LOCK_FILE)
    private var lastRegistryStamp: Pair<FileTime, Long>? = null
    private var registryCorruptError: String? = null
    private val persistedSessions = LinkedHashMap<String, PersistedWorktreeBinding>()
    private val persistedWorkspaces = LinkedHashMap<String, PersistedWorktreeOwner>()

    fun bindExecutionCanceller(canceller: WorktreeExecutionCanceller) { executionCancellerRef.set(canceller) }
    internal fun scopedRuntime(): AgentRuntime? = runtimeBridgeRef.get()?.scopedRuntime
    internal fun activeResourcesFor(workspaceId: String): WorkspaceResources? = resources[workspaceId]
    internal fun allActiveResources(): List<WorkspaceResources> = resources.values.toList()
    suspend fun isIsolatedWorktreeSession(sessionId: String): Boolean = resolveSessionWorkspaceId(sessionId) != null

    fun bindSwarmMemberLookup(lookup: suspend (TreeId, String) -> BoardMemberRecord?) {
        swarmMemberLookup = lookup
    }

    internal fun boundSessionIdsForWorkspace(workspaceId: String): Set<String> = synchronized(registryLock) {
        withFileLock {
            refreshRegistryLocked()
            check(registryCorruptError == null)
            val owner = checkNotNull(persistedWorkspaces[workspaceId])
            persistedSessions.values.filter { it.workspaceId == workspaceId && it.generation == owner.generation }
                .mapTo(linkedSetOf()) { it.sessionId }
        }
    }

    internal suspend fun provisionForSubagent(
        parentSessionId: SessionId,
        childSessionId: SessionId,
        policy: AgentProfilePolicy,
    ): String? {
        val child = childSessionId.value
        when (val existing = lookupPersistedBinding(child)) {
            is RegistrySessionLookup.Found -> return existing.binding.workspaceId.takeUnless { it == primary.workspaceId }
            is RegistrySessionLookup.Corrupted -> error("WORKTREE_REGISTRY_CORRUPT: ${existing.reason}")
            RegistrySessionLookup.NotFound -> Unit
        }
        val parent = store.getSummary(parentSessionId, includeDeleted = false)
        val tree = parent?.treeId ?: TreeId(parentSessionId.value.substringBefore(':'))
        val member = child.removePrefix("${tree.value}:").replace(':', '-').ifBlank { child }
        val isolated = if (policy.workspace == WorkspaceIsolationMode.INHERIT) null else resolveWorkspaceId(
            tree, member, policy.basePreset, policy.workspace, null, resources.size,
        )
        val workspace = isolated ?: resolveSessionWorkspaceId(parentSessionId.value)
        check(workspace != CORRUPT_REGISTRY_SENTINEL) { "WORKTREE_UNAVAILABLE: Cannot verify parent workspace" }
        // Ring-1 stores the parent's workspace even for isolated children. Record an explicit
        // primary decision too, so losing an isolated binding can never grant primary access.
        val generation = when {
            workspace == null -> PRIMARY_GENERATION
            isolated != null -> checkNotNull(currentOwner(isolated)).generation
            else -> inheritedGeneration(parentSessionId, workspace)
        }
        persistSessionWorkspaceBinding(child, tree, workspace ?: primary.workspaceId, member, generation, isolated != null)
        return workspace
    }

    fun routingToolProviders(): List<ToolProvider> = primary.toolProviders().map(::WorkspaceRoutingToolProvider)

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
        runtimeBridgeRef.set(runtimeBridge)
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
        resources.clear(); workspaceLocks.clear()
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
        val swarm = sanitizeId(treeId.value)
        val member = sanitizeId(memberName)
        val id = GitWorktreeBackend.workspaceIdFor(swarm, member)
        return disposalLocks.computeIfAbsent(id) { Mutex() }.withLock {
            workspaceLocks.computeIfAbsent(id) { Mutex() }.withLock {
                val lookup = lookupPersistedOwner(id)
                check(lookup !is RegistryOwnerLookup.Corrupted)
                val previous = (lookup as? RegistryOwnerLookup.Found)?.owner
                if (previous != null) {
                    val state = io { backend.findByWorkspaceId(id) }?.metadata?.state
                    if (state != WorktreeState.DISCARDED) {
                        throw WorktreeException(WorktreeErrorCodes.WORKTREE_ALREADY_EXISTS, "Worktree '$id' has not been discarded.")
                    }
                    // Revoke old bindings on disk before Git can recreate a checkout at the same path.
                    persistWorkspaceOwner(id, treeId, memberName, previous)
                }
                val provisioned = io { backend.provision(swarm, member, role) }
                if (previous == null) persistWorkspaceOwner(id, treeId, memberName, null)
                resources.put(id, createResources(id, provisioned.checkoutDir))?.close()
                hasWorktrees.set(true)
                fencedWorkspaces -= id
                id
            }
        }
    }

    private suspend fun resolveSessionWorkspaceId(sessionId: String): String? {
        val lookup = lookupPersistedBinding(sessionId)
        if (lookup is RegistrySessionLookup.Found) return lookup.binding.workspaceId.takeUnless { it == primary.workspaceId }
        val summary = store.getSummary(SessionId(sessionId), includeDeleted = false) ?: return CORRUPT_REGISTRY_SENTINEL
        val parent = summary.parentSessionId
        if (parent == null) return summary.workspaceId?.takeUnless { it.isBlank() || it == primary.workspaceId }
        if (lookup is RegistrySessionLookup.Corrupted) return CORRUPT_REGISTRY_SENTINEL

        // Swarm registration bypasses onSubagentChildCreated. Only a live board identity
        // may establish a binding here. A one-shot without its durable decision is denied.
        val expected = summary.workspaceId?.let(::currentOwner)
        val member = swarmMemberLookup?.invoke(summary.treeId, sessionId) ?: return CORRUPT_REGISTRY_SENTINEL
        val workspace = when (member.workspaceId) {
            null, "inherit" -> resolveSessionWorkspaceId(parent.value)
            primary.workspaceId -> null
            else -> member.workspaceId
        }
        if (workspace == CORRUPT_REGISTRY_SENTINEL) return workspace
        return catching({ CORRUPT_REGISTRY_SENTINEL }) {
            val generation = when {
                workspace == null -> PRIMARY_GENERATION
                member.workspaceId == workspace -> checkNotNull(expected).generation
                else -> inheritedGeneration(parent, workspace)
            }
            persistSessionWorkspaceBinding(sessionId, summary.treeId, workspace ?: primary.workspaceId, member.name, generation)
            workspace
        }
    }

    private suspend fun resolveActiveResources(workspaceId: String): WorkspaceResources? {
        if (workspaceId == CORRUPT_REGISTRY_SENTINEL || workspaceId in fencedWorkspaces) return null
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
        val expected = currentOwner(p.workspaceId)
        val st = catching({ null }) { io { backend.findByWorkspaceId(p.workspaceId) } }
            ?: return encode(WorktreeIntegrateResult.serializer(), WorktreeIntegrateResult(false, p.workspaceId, message = "${WorktreeErrorCodes.WORKTREE_NOT_FOUND}: Unknown worktree '${p.workspaceId}'."))
        if (!p.confirm && st.metadata.state != WorktreeState.DISCARDED && st.metadata.role != WorktreeRole.VERIFIER) {
            return encode(WorktreeIntegrateResult.serializer(), WorktreeIntegrateResult(false, p.workspaceId, requiresConfirmation = true, preserved = true,
                message = "Confirm worktree integration for '${p.workspaceId}' (${st.changedFiles.size} changed file(s)) with confirm=true."))
        }
        val disposalLock = disposalLocks.computeIfAbsent(p.workspaceId) { Mutex() }
        return disposalLock.withLock {
            fencedWorkspaces += p.workspaceId
            var keepFenced = false
            try {
                if (!stopWorkspaceExecution(expected, "worktree-integrate")) {
                    return@withLock encode(
                        WorktreeIntegrateResult.serializer(),
                        WorktreeIntegrateResult(
                            false, p.workspaceId, preserved = true,
                            message = "WORKTREE_ACTIVE_EXECUTION: Active execution in worktree '${p.workspaceId}' could not be stopped; checkout preserved.",
                        ),
                    )
                }
                val out = workspaceLocks.computeIfAbsent(p.workspaceId) { Mutex() }.withLock {
                    resources.remove(p.workspaceId)?.close()
                    catching({ WorktreeIntegrateOutcome.Rejected(p.workspaceId, WorktreeErrorCodes.GIT_COMMAND_FAILED, it.message ?: "Integrate failed.") }) { io { backend.integrate(p.workspaceId) } }
                }
                val res = when (out) {
                    is WorktreeIntegrateOutcome.Merged -> {
                        keepFenced = true
                        WorktreeIntegrateResult(true, out.metadata.workspaceId, out.mergedSha, preserved = false, message = out.message)
                    }
                    is WorktreeIntegrateOutcome.Conflicted -> WorktreeIntegrateResult(false, out.metadata.workspaceId, conflicts = out.conflicts, preserved = true, message = out.message)
                    is WorktreeIntegrateOutcome.Rejected -> WorktreeIntegrateResult(false, out.workspaceId, preserved = true, message = "${out.code}: ${out.message}")
                }
                encode(WorktreeIntegrateResult.serializer(), res)
            } finally {
                if (!keepFenced) fencedWorkspaces -= p.workspaceId
            }
        }
    }

    private suspend fun handleDiscard(raw: JsonElement?): JsonElement {
        val p = decode(WorktreeDiscardParams.serializer(), raw)
        val expected = currentOwner(p.workspaceId)
        val st = catching({ null }) { io { backend.findByWorkspaceId(p.workspaceId) } }
            ?: return encode(WorktreeDiscardResult.serializer(), WorktreeDiscardResult(false, p.workspaceId, message = "${WorktreeErrorCodes.WORKTREE_NOT_FOUND}: Unknown worktree '${p.workspaceId}'."))
        if (!p.confirm && (st.dirty || st.changedFiles.isNotEmpty() || st.metadata.state == WorktreeState.CONFLICTED)) {
            return encode(WorktreeDiscardResult.serializer(), WorktreeDiscardResult(false, p.workspaceId, requiresConfirmation = true,
                message = "Worktree '${p.workspaceId}' has uncommitted or unmerged changes; retry with confirm=true to discard."))
        }
        val disposalLock = disposalLocks.computeIfAbsent(p.workspaceId) { Mutex() }
        return disposalLock.withLock {
            fencedWorkspaces += p.workspaceId
            var keepFenced = false
            try {
                if (!stopWorkspaceExecution(expected, "worktree-discard")) {
                    return@withLock encode(
                        WorktreeDiscardResult.serializer(),
                        WorktreeDiscardResult(
                            false, p.workspaceId, discarded = false,
                            message = "WORKTREE_ACTIVE_EXECUTION: Active execution in worktree '${p.workspaceId}' could not be stopped; checkout preserved.",
                        ),
                    )
                }
                val res = workspaceLocks.computeIfAbsent(p.workspaceId) { Mutex() }.withLock {
                    resources.remove(p.workspaceId)?.close()
                    when (val out = io { backend.discard(p.workspaceId, forceDirty = p.confirm) }) {
                        is WorktreeDiscardOutcome.Discarded -> {
                            keepFenced = true
                            WorktreeDiscardResult(true, out.metadata.workspaceId, discarded = true, message = out.message)
                        }
                        is WorktreeDiscardOutcome.RequiresForce -> WorktreeDiscardResult(false, out.metadata.workspaceId, requiresConfirmation = true, message = out.message)
                        is WorktreeDiscardOutcome.NotFound -> WorktreeDiscardResult(false, out.workspaceId, message = out.message)
                    }
                }
                encode(WorktreeDiscardResult.serializer(), res)
            } finally {
                if (!keepFenced) fencedWorkspaces -= p.workspaceId
            }
        }
    }

    private suspend fun stopWorkspaceExecution(expected: PersistedWorktreeOwner?, reason: String): Boolean {
        // A newer checkout may have acquired this ID while this request waited for the disposal lock.
        if (expected == null || currentOwner(expected.workspaceId) != expected) return false
        val canceller = executionCancellerRef.get() ?: return false
        return catching({ false }) {
            canceller.cancelAndConfirmStopped(
                TreeId(expected.treeId), expected.memberId, expected.sessionId, expected.workspaceId, reason,
            )
        }
    }

    private fun <T> withFileLock(block: () -> T): T {
        Files.createDirectories(registryLockPath.parent)
        FileChannel.open(registryLockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
            ch.lock().use { return block() }
        }
    }

    private fun refreshRegistryLocked() {
        if (Files.notExists(registryPath)) {
            lastRegistryStamp = null
            registryCorruptError = null
            persistedSessions.clear()
            persistedWorkspaces.clear()
            return
        }
        val stamp = runCatching { Files.getLastModifiedTime(registryPath) to Files.size(registryPath) }
            .getOrElse { err ->
                registryCorruptError = "Unreadable worktree registry '${registryPath.fileName}': ${err.message ?: err::class.simpleName}"
                return
            }
        if (lastRegistryStamp == stamp && registryCorruptError == null) return
        val parsed = runCatching {
            REGISTRY_JSON.decodeFromString(PersistedWorktreeRegistry.serializer(), Files.readString(registryPath, StandardCharsets.UTF_8)).also(::validateRegistry)
        }.getOrElse { err ->
            lastRegistryStamp = stamp
            registryCorruptError = "Malformed worktree registry '${registryPath.fileName}': ${err.message ?: err::class.simpleName}"
            return
        }
        lastRegistryStamp = stamp
        registryCorruptError = null
        persistedSessions.clear()
        persistedSessions.putAll(parsed.sessions)
        persistedWorkspaces.clear()
        persistedWorkspaces.putAll(parsed.workspaces)
    }

    private fun validateRegistry(registry: PersistedWorktreeRegistry) {
        registry.workspaces.forEach { (id, owner) ->
            require(id == owner.workspaceId && id.isNotBlank() && owner.generation.isNotBlank())
            require(id != primary.workspaceId && owner.treeId.isNotBlank() && owner.memberId.isNotBlank())
            owner.sessionId?.let { sid ->
                val binding = requireNotNull(registry.sessions[sid])
                require(binding.workspaceId == id && binding.generation == owner.generation)
            }
        }
        registry.sessions.forEach { (id, binding) ->
            require(id == binding.sessionId && id.isNotBlank() && binding.treeId.isNotBlank())
            if (binding.workspaceId == primary.workspaceId) {
                require(binding.generation == PRIMARY_GENERATION)
            } else {
                val owner = requireNotNull(registry.workspaces[binding.workspaceId])
                require(owner.treeId == binding.treeId && binding.generation.isNotBlank())
            }
        }
    }

    private fun lookupPersistedBinding(sessionId: String): RegistrySessionLookup = synchronized(registryLock) {
        withFileLock {
            refreshRegistryLocked()
            val err = registryCorruptError
            if (err != null) return@withFileLock RegistrySessionLookup.Corrupted(err)
            val found = persistedSessions[sessionId]
                ?: return@withFileLock RegistrySessionLookup.NotFound
            if (found.workspaceId != primary.workspaceId &&
                persistedWorkspaces[found.workspaceId]?.generation != found.generation
            ) return@withFileLock RegistrySessionLookup.Corrupted("Retired worktree generation")
            RegistrySessionLookup.Found(found)
        }
    }

    private fun lookupPersistedOwner(workspaceId: String): RegistryOwnerLookup = synchronized(registryLock) {
        withFileLock {
            refreshRegistryLocked()
            val err = registryCorruptError
            if (err != null) return@withFileLock RegistryOwnerLookup.Corrupted(err)
            val found = persistedWorkspaces[workspaceId]
            if (found != null) RegistryOwnerLookup.Found(found) else RegistryOwnerLookup.NotFound
        }
    }

    private fun currentOwner(id: String): PersistedWorktreeOwner? =
        (lookupPersistedOwner(id) as? RegistryOwnerLookup.Found)?.owner

    private fun inheritedGeneration(parent: SessionId, workspaceId: String): String {
        val binding = (lookupPersistedBinding(parent.value) as? RegistrySessionLookup.Found)?.binding
        check(binding != null && binding.workspaceId == workspaceId) { "Cannot verify inherited worktree" }
        return binding.generation
    }

    private fun persistSessionWorkspaceBinding(
        sessionId: String,
        treeId: TreeId,
        workspaceId: String,
        memberId: String,
        generation: String,
        overwriteOwner: Boolean = false,
    ) {
        synchronized(registryLock) {
            withFileLock {
                refreshRegistryLocked()
                registryCorruptError?.let { throw IllegalStateException("WORKTREE_REGISTRY_CORRUPT: $it") }
                val owner = persistedWorkspaces[workspaceId]
                if (workspaceId != primary.workspaceId) {
                    check(workspaceId !in fencedWorkspaces && owner != null && owner.treeId == treeId.value)
                    check(owner.generation == generation) { "Worktree generation changed during session binding" }
                }
                val binding = PersistedWorktreeBinding(sessionId, treeId.value, workspaceId, memberId, generation)
                val previous = persistedSessions[sessionId]
                if (previous != null) {
                    check(previous == binding) { "Cannot rebind a session to another checkout" }
                    return@withFileLock
                }
                persistedSessions[sessionId] = binding
                if (overwriteOwner) persistedWorkspaces[workspaceId] = checkNotNull(owner).copy(sessionId = sessionId)
                writeRegistryLocked()
            }
        }
    }

    private fun persistWorkspaceOwner(workspaceId: String, treeId: TreeId, memberId: String, previous: PersistedWorktreeOwner?) {
        synchronized(registryLock) {
            withFileLock {
                refreshRegistryLocked()
                registryCorruptError?.let { error("WORKTREE_REGISTRY_CORRUPT: $it") }
                check(persistedWorkspaces[workspaceId] == previous) { "Worktree ownership changed during provisioning" }
                persistedWorkspaces[workspaceId] = PersistedWorktreeOwner(
                    workspaceId, treeId.value, memberId, generation = UUID.randomUUID().toString(),
                )
                writeRegistryLocked()
            }
        }
    }

    private fun writeRegistryLocked() {
        Files.createDirectories(registryPath.parent)
        val tmp = Files.createTempFile(registryPath.parent, "${registryPath.fileName}.", ".tmp")
        val payload = REGISTRY_JSON.encodeToString(
            PersistedWorktreeRegistry.serializer(),
            PersistedWorktreeRegistry(persistedSessions.toMap(), persistedWorkspaces.toMap()),
        ).toByteArray(StandardCharsets.UTF_8)
        try {
            FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { ch ->
                val buf = ByteBuffer.wrap(payload)
                while (buf.hasRemaining()) ch.write(buf)
                ch.force(true)
            }
            try {
                Files.move(tmp, registryPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Throwable) {
                Files.move(tmp, registryPath, StandardCopyOption.REPLACE_EXISTING)
            }
            lastRegistryStamp = Files.getLastModifiedTime(registryPath) to Files.size(registryPath)
            registryCorruptError = null
        } catch (t: Throwable) {
            lastRegistryStamp = null
            runCatching { Files.deleteIfExists(tmp) }
            throw t
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
    private suspend fun <T> catching(fallback: (Throwable) -> T, block: suspend () -> T): T = try { block() } catch (c: CancellationException) { throw c } catch (t: Throwable) { fallback(t) }
    private fun <T> decode(s: KSerializer<T>, raw: JsonElement?): T = ProtocolJson.decodeFromJsonElement(s, raw ?: throw IllegalArgumentException("Missing JSON-RPC params."))
    private fun <T> encode(s: KSerializer<T>, v: T): JsonElement = ProtocolJson.encodeToJsonElement(s, v)

    private inner class WorkspaceRoutingToolProvider(private val base: ToolProvider) : ToolProvider by base {
        private val patch = base.providerId == ApplyPatchToolProvider.PROVIDER_ID
        override val providerConcurrency: ProviderConcurrencyDeclaration =
            if (patch) ProviderConcurrencyDeclaration.threadSafe(8) else base.providerConcurrency

        override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
            val id = resolveSessionWorkspaceId(context.sessionId)
            if (id == CORRUPT_REGISTRY_SENTINEL) return unavailable(id)
            if (id == null && !patch) return base.callTool(toolName, argumentsJson, context)
            return workspaceLocks.computeIfAbsent(id ?: primary.workspaceId) { Mutex() }.withLock {
                // A call may have queued before disposal and resumed after reprovisioning.
                if (resolveSessionWorkspaceId(context.sessionId) != id) return@withLock unavailable(id ?: primary.workspaceId)
                val target = if (id == null) base else resolveActiveResources(id)?.toolProviders()
                    ?.firstOrNull { it.providerId == providerId } ?: return@withLock unavailable(id)
                target.callTool(toolName, argumentsJson, context)
            }
        }

        private fun unavailable(id: String) = ToolCallResult(
            false,
            buildJsonObject {
                put("ok", false)
                put("code", "WORKTREE_UNAVAILABLE")
                put("message", "Worktree '$id' is not active.")
            }.toString(),
            outcomeKind = ToolOutcomeKind.DOMAIN_REJECTED,
        )
    }

    companion object {
        private const val PRIMARY_GENERATION = "primary"
        private const val CORRUPT_REGISTRY_SENTINEL = "unverified-worktree"
        private const val PERSISTED_REGISTRY_FILE = "worktree-sessions.json"
        private const val PERSISTED_REGISTRY_LOCK_FILE = "worktree-sessions.lock"
        private val REGISTRY_JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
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
