@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.appserver.AppServerPluginApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.HostTurnLifecycleHook
import cc.noharry.agent.appserver.plugin.PluginCapability
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.appserver.rpc.ExtensionRoute
import cc.noharry.agent.appserver.rpc.ExtensionRpcHandler
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnLookup
import cc.noharry.agent.session.TurnOutcomeReader
import cc.noharry.agent.store.SessionStore
import cc.noharry.agent.store.StreamId
import cc.noharry.bothy.desktop.protocol.CheckpointListParams
import cc.noharry.bothy.desktop.protocol.CheckpointListResult
import cc.noharry.bothy.desktop.protocol.CheckpointSummaryDto
import cc.noharry.bothy.desktop.protocol.DesktopExtensionMethods
import cc.noharry.bothy.desktop.protocol.TurnUndoParams
import cc.noharry.bothy.desktop.protocol.TurnUndoResult
import cc.noharry.bothy.desktop.tools.fs.CheckpointCommitException
import cc.noharry.bothy.desktop.tools.fs.ManagedFileMutation
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement

/**
 * Wave 1 checkpoint & undo plugin bridging untouched [WorkspaceCheckpointManager] onto canonical
 * `AppServer` via [HostTurnLifecycleHook] and `ExtensionRpcRouter` (`turn/undo`, `checkpoint/list`).
 */
internal class DesktopCheckpointExtension(
    private val store: SessionStore,
    private val pathGuard: WorkspacePathGuard,
    private val canonicalWorkspaceDir: Path,
    private val canonicalStorageDir: Path,
    private val protectedStorageRoots: Set<Path>,
    private val bothyHome: Path,
    private val headless: Boolean,
    private val hasRunningProcesses: () -> Boolean,
    private val onCleanupProcesses: (String) -> Unit,
    private val isIsolatedWorktreeSession: suspend (String) -> Boolean = { false },
) : AppServerPlugin, HostTurnLifecycleHook {
    override val pluginId: String = "desktop-checkpoints"
    override val requestedCapabilities: Set<PluginCapability> = setOf(PluginCapability.SESSION_TREE)

    private val closed = AtomicBoolean(false)
    private var turnOutcomes: TurnOutcomeReader? = null
    private val commitMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeBaselines = ConcurrentHashMap<String, WorkspaceCheckpointManager.TurnBaseline>()
    private val activeHeadlessHolds = ConcurrentHashMap<String, AutoCloseable>()
    private val inFlightTurns = ConcurrentHashMap<Pair<String, String>, CompletableDeferred<Unit>>()

    internal val manager: WorkspaceCheckpointManager? = if (!headless) {
        WorkspaceCheckpointManager(pathGuard, canonicalStorageDir, excludedRoots = protectedStorageRoots, hasExternalActiveProcesses = hasRunningProcesses, bothyHome = bothyHome)
    } else null

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        turnOutcomes = runtimeBridge.scopedRuntime?.turnOutcomes
        registrar.addTurnLifecycleHook(this)
        registrar.addFeatureFlag("checkpoints")
        registrar.addExtensionRoute(ExtensionRoute(DesktopExtensionMethods.TURN_UNDO.name, pluginId, false, ExtensionRpcHandler { raw, _ -> handleUndoRpc(raw) }))
        registrar.addExtensionRoute(ExtensionRoute(DesktopExtensionMethods.CHECKPOINT_LIST.name, pluginId, false, ExtensionRpcHandler { raw, _ -> handleListRpc(raw) }))
    }

    fun recordManagedMutations(sessionId: String, mutations: List<ManagedFileMutation>) {
        mutations.forEach { manager?.recordManagedMutation(sessionId, it) }
    }

    fun recordUnattributedActivity(sessionId: String) {
        manager?.recordUnattributedActivity(sessionId)
    }

    override suspend fun beforeTurn(sessionId: SessionId, turnId: TurnId, interactive: Boolean) {
        if (closed.get()) throw IllegalStateException("Desktop host is closed.")
        if (isIsolatedWorktreeSession(sessionId.value)) return
        val key = turnKey(sessionId, turnId)
        val latch = CompletableDeferred<Unit>()
        inFlightTurns[sessionId.value to turnId.value] = latch
        try {
            val mgr = manager
            if (!headless && interactive && mgr != null) {
                activeBaselines[key] = mgr.beginTurn(sessionId.value, turnId.value)
            } else {
                activeHeadlessHolds[key] = WorkspaceCheckpointManager.acquireWorkspaceTurnHold(canonicalWorkspaceDir, bothyHome)
            }
        } catch (t: Throwable) {
            inFlightTurns.remove(sessionId.value to turnId.value)?.complete(Unit)
            throw t
        }
    }

    override suspend fun afterTurn(sessionId: SessionId, turnId: TurnId, status: TurnStatus) {
        val key = turnKey(sessionId, turnId)
        withContext(NonCancellable) {
            try {
                activeHeadlessHolds.remove(key)?.let { runCatching { it.close() } }
                val baseline = activeBaselines.remove(key) ?: return@withContext
                val mgr = manager ?: return@withContext
                commitMutexFor(sessionId.value).withLock {
                    runCatching { mgr.commitTurn(baseline, turnId.value) }.onFailure { err ->
                        if (err !is CheckpointCommitException) {
                            runCatching { mgr.recordCommitFailureBarrier(sessionId.value, turnId.value, "checkpoint-commit-failed") }
                        }
                    }
                }
            } finally {
                inFlightTurns.remove(sessionId.value to turnId.value)?.complete(Unit)
            }
        }
    }

    override suspend fun beforeSessionDelete(sessionId: SessionId) {
        commitMutexFor(sessionId.value).withLock { /* drain any finishing checkpoint commit */ }
        runCatching { onCleanupProcesses(sessionId.value) }
    }

    /** Called ONLY after `FlogSessionStore.deleteTree` succeeds so failed SDK deletes keep checkpoints intact. */
    fun afterSessionTreeDeleted(sessionId: String) {
        runCatching {
            val mgr = manager
            if (mgr != null) {
                mgr.purgeThreadCheckpoints(sessionId)
            } else {
                val transient = WorkspaceCheckpointManager(
                    pathGuard = pathGuard,
                    checkpointRoot = canonicalStorageDir,
                    excludedRoots = protectedStorageRoots,
                    bothyHome = bothyHome,
                )
                try {
                    transient.purgeThreadCheckpoints(sessionId)
                } finally {
                    transient.close()
                }
            }
        }
    }

    fun undoTurn(
        sessionId: String? = null,
        turnId: String? = null,
        confirmedPaths: Set<String> = emptySet(),
        confirmationToken: String? = null,
    ): TurnUndoResult {
        if (closed.get()) return TurnUndoResult(ok = false, message = "Desktop host is closed.")
        awaitFinishingCommits(sessionId)
        val mgr = manager ?: return TurnUndoResult(ok = false, message = "Checkpoints are disabled in headless mode.")
        val r = mgr.undoTurn(
            threadId = sessionId,
            turnId = turnId,
            confirmedUnattributedPaths = confirmedPaths,
            confirmedCheckpointToken = confirmationToken,
            validateTarget = { target ->
                val sid = SessionId(target.threadId)
                val valid = runCatching {
                    runBlocking {
                        val rec = store.getSummary(sid, includeDeleted = false) ?: return@runBlocking false
                        store.loadEvents(rec.treeId, StreamId.forSession(sid), turnId = TurnId(target.turnId), limit = 1).isNotEmpty()
                    }
                }.getOrDefault(false)
                if (valid) null else "turn '${target.turnId}' no longer exists in session '${target.threadId}'"
            },
        )
        return TurnUndoResult(
            ok = r.ok, turnId = r.turnId, restoredFiles = r.restoredFiles, deletedFiles = r.deletedFiles,
            conflicts = r.conflicts, unattributedPaths = r.unattributedPaths,
            confirmationToken = r.confirmationToken, message = r.message,
        )
    }

    fun listCheckpoints(sessionId: String? = null, limit: Int = 50): List<CheckpointSummaryDto> {
        check(!closed.get()) { "Desktop host is closed." }
        awaitFinishingCommits(sessionId)
        return manager?.listCheckpoints(sessionId, limit).orEmpty().map { cp ->
            CheckpointSummaryDto(
                turnId = cp.turnId,
                sessionId = cp.threadId,
                createdAtEpochMillis = cp.createdAtEpochMillis,
                files = cp.files.map { "${it.action}:${it.path}" },
                undone = cp.undone,
            )
        }
    }

    override suspend fun onShutdown() {
        closeSync()
    }

    fun closeSync() {
        if (!closed.compareAndSet(false, true)) return
        inFlightTurns.values.forEach { it.complete(Unit) }
        inFlightTurns.clear()
        activeHeadlessHolds.values.toList().forEach { runCatching { it.close() } }
        activeHeadlessHolds.clear()
        activeBaselines.clear()
        runCatching { manager?.close() }
    }

    private fun awaitFinishingCommits(sessionId: String?) {
        val matching = inFlightTurns.entries.filter { sessionId == null || it.key.first == sessionId }
        if (matching.isEmpty()) return
        val reader = turnOutcomes ?: return
        runBlocking {
            for ((key, latch) in matching) {
                val sid = SessionId(key.first)
                val finished = runCatching {
                    reader.inspectTurn(sid, TurnId(key.second)) is TurnLookup.Finished
                }.getOrDefault(false)
                if (finished) withTimeoutOrNull(5_000L) { latch.await() }
            }
        }
    }

    private fun handleUndoRpc(raw: JsonElement?): JsonElement {
        val params = ProtocolJson.decodeFromJsonElement(TurnUndoParams.serializer(), requireNotNull(raw) { "Missing turn/undo params." })
        val result = undoTurn(params.sessionId, params.turnId, params.confirmedPaths.toSet(), params.confirmationToken)
        return ProtocolJson.encodeToJsonElement(TurnUndoResult.serializer(), result)
    }

    private fun handleListRpc(raw: JsonElement?): JsonElement {
        val params = if (raw == null) CheckpointListParams() else ProtocolJson.decodeFromJsonElement(CheckpointListParams.serializer(), raw)
        val result = CheckpointListResult(listCheckpoints(params.sessionId, params.limit))
        return ProtocolJson.encodeToJsonElement(CheckpointListResult.serializer(), result)
    }

    private fun commitMutexFor(sessionId: String): Mutex = commitMutexes.computeIfAbsent(sessionId) { Mutex() }
    private fun turnKey(sessionId: SessionId, turnId: TurnId): String = "${sessionId.value}:${turnId.value}"
}
