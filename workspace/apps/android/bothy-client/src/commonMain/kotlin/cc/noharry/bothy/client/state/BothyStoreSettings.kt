@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class, kotlin.io.encoding.ExperimentalEncodingApi::class)

package cc.noharry.bothy.client.state

import cc.noharry.agent.appserver.protocol.AndroidUseView
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.ContextUsage
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.McpToolsView
import cc.noharry.agent.appserver.protocol.MemoryCategory
import cc.noharry.agent.appserver.protocol.MemoryView
import cc.noharry.agent.appserver.protocol.MemoryWriteResult
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ModelSettingsView
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.RunActivity
import cc.noharry.agent.appserver.protocol.SandboxMode
import cc.noharry.agent.appserver.protocol.SaveResult
import cc.noharry.agent.appserver.protocol.SessionUpdateMetadataParams
import cc.noharry.agent.appserver.protocol.SwarmBoardResult
import cc.noharry.agent.appserver.protocol.TokenUsageState
import cc.noharry.agent.appserver.protocol.TrajectorySnapshot
import cc.noharry.agent.appserver.protocol.jsonrpc.JsonRpcErrorCodes
import cc.noharry.bothy.client.protocol.BothyRpcException
import cc.noharry.bothy.client.protocol.DeviceToolServerIds
import cc.noharry.bothy.client.protocol.DeviceToolServerStatusDto
import cc.noharry.bothy.client.protocol.TurnUndoParams
import cc.noharry.bothy.client.protocol.TurnUndoResult
import cc.noharry.bothy.client.protocol.UrlOrigin
import cc.noharry.bothy.client.protocol.WorktreeDiffResult
import cc.noharry.bothy.client.protocol.WorktreeIntegrateResult
import cc.noharry.bothy.client.protocol.toApprovalMode
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive

// --- Provider, Model & Policy Settings ---

suspend fun BothyStore.refreshServices() {
    val client = activeClient.load()
    val generation = connectGen.load()
    if (client == null || !currentState.connected) return
    try {
        val list = client.listServices()
        if (isStaleGeneration(generation)) return
        updateStateImmediate { it.copy(services = list) }
    } catch (_: Throwable) {
        // Keep last known service catalog on transient failure.
    }
}

suspend fun BothyStore.createProvider(
    label: String,
    provider: ModelProvider,
    endpoint: ProviderEndpoint,
    apiKey: String,
    model: String,
    baseUrl: String,
    setActive: Boolean? = null,
): String? {
    val existingIds = buildSet {
        currentState.configuredProviders.forEach { add(it.id) }
        currentState.config.providerId.takeIf { it.isNotBlank() }?.let(::add)
    }
    val providerId = deriveUniqueProviderId(label, baseUrl, provider, existingIds)
    val shouldActivate = setActive ?: (!currentState.hasModelReady && existingIds.isEmpty())
    val ok = guardAction {
        val snap = requireClient().connectProvider(
            providerId = providerId,
            baseUrl = baseUrl,
            wire = wireForEndpoint(endpoint),
            model = model,
            apiKey = apiKey.trim().takeIf { it.isNotEmpty() },
            setActive = shouldActivate,
        )
        applyConfigUpdate(snap)
        refreshConfiguredProviders()
    }
    return if (ok) providerId else null
}

suspend fun BothyStore.saveProvider(
    provider: ModelProvider,
    endpoint: ProviderEndpoint,
    model: String,
    baseUrl: String,
    apiKey: String = "",
    expectedProfileId: String? = null,
): Boolean {
    val state = currentState
    val editor = state.configEditor
    val targetProviderId = expectedProfileId?.takeIf { it.isNotEmpty() }
        ?: state.config.providerId.takeIf { it.isNotEmpty() }
        ?: provider.name.lowercase()
    val isActiveTarget = state.config.providerId.isEmpty() ||
        targetProviderId.equals(state.config.providerId, ignoreCase = true)
    val savedTarget = state.configuredProviders.firstOrNull { it.id.equals(targetProviderId, ignoreCase = true) }
    if (!isActiveTarget && savedTarget == null && !expectedProfileId.isNullOrEmpty() && editor.profileId.isNotEmpty()) {
        recordActionError("Active profile changed while editing.")
        return false
    }
    val prevProvider = if (savedTarget != null) providerForWire(savedTarget.wire, savedTarget.id) else editor.provider
    val prevBaseUrl = savedTarget?.baseUrl ?: editor.baseUrl
    val prevHasKey = savedTarget?.hasApiKey ?: editor.hasApiKey
    val boundaryChanged = prevProvider != provider || !UrlOrigin.sameOrigin(prevBaseUrl, baseUrl)
    if (prevHasKey && apiKey.trim().isEmpty() && boundaryChanged) {
        recordActionError("Cannot retain saved API key across base URL origin or provider change.")
        return false
    }
    return guardAction {
        val snap = requireClient().connectProvider(
            providerId = targetProviderId,
            baseUrl = baseUrl,
            wire = wireForEndpoint(endpoint),
            model = model,
            apiKey = apiKey.trim().takeIf { it.isNotEmpty() },
            setActive = isActiveTarget,
        )
        applyConfigUpdate(snap)
        refreshConfiguredProviders()
    }
}

suspend fun BothyStore.deleteProvider(profileId: String): Boolean {
    val target = profileId.trim()
    if (target.isEmpty()) return false
    var deleted = false
    val ok = guardAction {
        val client = requireClient()
        val result = client.deleteDesktopProvider(target)
        deleted = result.deleted
        if (deleted) {
            applyConfigUpdate(client.getConfig())
            refreshConfiguredProviders()
        } else {
            recordActionError("Provider '$target' could not be deleted.")
        }
    }
    return ok && deleted
}

suspend fun BothyStore.fetchProviderModels(
    profileId: String,
    provider: ModelProvider,
    baseUrl: String = "",
): List<String> {
    val targetProviderId = profileId.ifEmpty { provider.name.lowercase() }
    val baseUrlOverride = resolveFetchModelsBaseUrlOverride(currentState, targetProviderId, baseUrl)
    val models = requireClient().fetchConfigModels(
        providerId = targetProviderId,
        baseUrl = baseUrlOverride,
    )
    if (baseUrlOverride == null && models.isNotEmpty() && !disposed.load()) {
        cacheFetchedModels(targetProviderId, models)
    }
    return models
}

private fun resolveFetchModelsBaseUrlOverride(
    state: BothyState,
    targetProviderId: String,
    requestedBaseUrl: String,
): String? {
    val trimmed = requestedBaseUrl.trim()
    if (trimmed.isEmpty()) return null
    val savedFromList = state.configuredProviders
        .firstOrNull { it.id.equals(targetProviderId, ignoreCase = true) }
        ?.baseUrl
        ?.trim()
    if (!savedFromList.isNullOrEmpty() && trimmed.trimEnd('/') == savedFromList.trimEnd('/')) {
        return null
    }
    val savedBaseUrl = state.config.baseUrl.ifEmpty { state.configEditor.baseUrl }.trim()
    val matchesSavedProfile = targetProviderId.equals(state.config.providerId, ignoreCase = true) ||
        targetProviderId.equals(state.configEditor.profileId, ignoreCase = true)
    if (matchesSavedProfile && savedBaseUrl.isNotEmpty() && trimmed.trimEnd('/') == savedBaseUrl.trimEnd('/')) {
        return null
    }
    return trimmed
}

private fun BothyStore.cacheFetchedModels(providerId: String, models: List<String>) {
    val normalized = models.map(String::trim).filter(String::isNotEmpty).distinct()
    if (normalized.isEmpty()) return
    updateStateImmediate { s ->
        val next = LinkedHashMap(s.fetchedModelsByProvider)
        next[providerId] = normalized
        s.copy(fetchedModelsByProvider = next)
    }
}

suspend fun BothyStore.saveProviderModels(models: List<String>): Boolean {
    if (!disposed.load()) recordActionError(BothyStore.SAVE_PROVIDER_MODELS_UNSUPPORTED_ERROR)
    return false
}

suspend fun BothyStore.selectModel(
    profileId: String? = null,
    model: String? = null,
    variant: String? = null,
): Boolean = guardAction {
    val client = requireClient()
    var snap: ConfigSnapshotDto? = null
    if (!model.isNullOrBlank()) {
        snap = client.setConfigModel(model = model.trim(), providerId = profileId, setActive = true)
    }
    if (variant != null) {
        snap = client.setConfigOption("reasoningEffort", variant.takeIf { it.isNotBlank() })
    }
    snap?.let {
        applyConfigUpdate(it)
        refreshConfiguredProviders()
        scope.launch { refreshWorkspaceStatusSilently() }
    }
}

/** Returns cached server-fetched per-model settings (or default views before [fetchModelSettings]). */
fun BothyStore.readModelSettings(
    models: List<String>,
    profile: ProviderEditState? = null,
): List<ModelSettingsView> {
    val target = profile ?: currentState.configEditor
    val cache = currentState.modelSettingsCache
    return models.map { model ->
        cache[modelSettingsKey(target.profileId, model)] ?: ModelSettingsView(model = model)
    }
}

/** Queries real `modelSettings/read` RPC, updating [BothyState.modelSettingsSupported] truthfully. */
suspend fun BothyStore.fetchModelSettings(
    models: List<String>,
    profile: ProviderEditState? = null,
): List<ModelSettingsView>? {
    val target = profile ?: currentState.configEditor
    return try {
        val fetched = requireClient().readModelSettings(target, models)
        cacheModelSettings(target.profileId, fetched)
        fetched
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: BothyRpcException) {
        handleModelSettingsRpcError(error)
        null
    } catch (error: Throwable) {
        if (!disposed.load()) recordActionError(describeError(error))
        null
    }
}

/** Saves per-model overrides via real `modelSettings/save` RPC; fails truthfully when unsupported. */
suspend fun BothyStore.saveModelSettings(
    models: List<ModelSettingsView>,
    profile: ProviderEditState? = null,
): Boolean {
    val target = profile ?: currentState.configEditor
    return try {
        requireClient().saveModelSettings(target, models)
        cacheModelSettings(target.profileId, models)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: BothyRpcException) {
        handleModelSettingsRpcError(error)
        false
    } catch (error: Throwable) {
        if (!disposed.load()) recordActionError(describeError(error))
        false
    }
}

/**
 * Persists [meta] locally via [AppPreferences.upsertProviderModel] and best-effort syncs it
 * through `modelSettings/save` when connected and supported (never failing local persistence when
 * the server does not support `modelSettings/save`).
 */
suspend fun BothyStore.persistProviderModelMeta(
    providerId: String,
    meta: ConfiguredModelMeta,
): Boolean {
    val pid = providerId.trim()
    val mid = meta.id.trim()
    if (pid.isEmpty() || mid.isEmpty()) return false
    val normalized = meta.copy(id = mid, contextWindow = meta.contextWindow?.takeIf { it > 0 })
    val prefs = preferences
    prefs?.upsertProviderModel(pid, normalized)
    val canSyncRemote = currentState.connected && currentState.modelSettingsSupported != false
    val remoteSaved = if (canSyncRemote) {
        val editor = currentState.configEditor
        val profile = if (editor.profileId == pid) editor else editor.copy(profileId = pid, service = pid)
        val cached = currentState.modelSettingsCache[modelSettingsKey(pid, mid)]
        val view = (cached ?: ModelSettingsView(model = mid)).copy(
            model = mid,
            windowOverride = normalized.contextWindow?.toLong(),
            imageInput = normalized.supportsImages ?: cached?.imageInput ?: true,
        )
        runScopedAction { saveModelSettings(listOf(view), profile) }.value
    } else {
        false
    }
    return prefs != null || remoteSaved
}

suspend fun BothyStore.setConfirmationMode(mode: ConfirmationMode): Boolean =
    setApprovalMode(mode.toApprovalMode())

suspend fun BothyStore.setApprovalMode(mode: ApprovalMode): Boolean = guardAction {
    val snap = requireClient().setConfigOption("approvalMode", mode.name)
    applyConfigUpdate(snap)
}

suspend fun BothyStore.setSandboxMode(mode: SandboxMode): Boolean = guardAction {
    val snap = requireClient().setConfigOption("sandboxMode", mode.name)
    applyConfigUpdate(snap)
}

suspend fun BothyStore.setReasoningEffort(effort: String?): Boolean = guardAction {
    val snap = requireClient().setConfigOption("reasoningEffort", effort?.takeIf { it.isNotBlank() })
    applyConfigUpdate(snap)
}

suspend fun BothyStore.setShellEnabled(enabled: Boolean): Boolean = guardAction {
    val snap = requireClient().setConfigOption("shellEnabled", JsonPrimitive(enabled))
    applyConfigUpdate(snap)
}

suspend fun BothyStore.setFileEditEnabled(enabled: Boolean): Boolean = guardAction {
    val snap = requireClient().setConfigOption("fileEditEnabled", JsonPrimitive(enabled))
    applyConfigUpdate(snap)
}

// --- Device Control, Tools, MCP & Skills ---

suspend fun BothyStore.setBasicTool(name: String, enabled: Boolean): Boolean = guardAction {
    requireClient().setBasicTool(name, enabled)
}

suspend fun BothyStore.setAndroidUse(on: Boolean): Boolean = guardAction {
    requireClient().setAndroidUse(on)
    if (disposed.load()) return@guardAction
    updateStateImmediate { s ->
        val nextView = AndroidUseView(enabled = on, state = deriveAndroidUseState(on, s.deviceStatus))
        s.copy(preferences = s.preferences.copy(androidUse = nextView))
    }
    scope.launch { refreshDeviceStatus() }
}

suspend fun BothyStore.refreshDeviceStatus() {
    val status = try {
        deviceBridge.getDeviceStatus()
    } catch (_: Throwable) {
        // Keep last known status when platform capability probe fails.
        return
    }
    if (disposed.load()) return
    updateStateImmediate { s ->
        val enabled = status.androidUseEnabled ?: s.preferences.androidUse.enabled
        val synced = s.preferences.androidUse.copy(
            enabled = enabled,
            state = deriveAndroidUseState(enabled, status),
        )
        s.copy(deviceStatus = status, preferences = s.preferences.copy(androidUse = synced))
    }
}

suspend fun BothyStore.openAccessibilitySettings(): Boolean = runDeviceSettingsAction(
    action = { deviceBridge.openAccessibilitySettings() },
    failureMessage = BothyStore.OPEN_ACCESSIBILITY_SETTINGS_FAILED_ERROR,
)

suspend fun BothyStore.openNotificationListenerSettings(): Boolean = runDeviceSettingsAction(
    action = { deviceBridge.openNotificationListenerSettings() },
    failureMessage = BothyStore.OPEN_NOTIFICATION_LISTENER_SETTINGS_FAILED_ERROR,
)

suspend fun BothyStore.requestCalendarPermissions(): Boolean = runDevicePermissionAction {
    deviceBridge.requestCalendarPermissions()
}

suspend fun BothyStore.requestNotificationPermission(): Boolean = runDevicePermissionAction {
    deviceBridge.requestNotificationPermission()
}

/** Hydrates Android device tool server states from `deviceTools/list` (`DeviceToolsPlugin`). */
suspend fun BothyStore.refreshDeviceTools() {
    val client = activeClient.load()
    val generation = connectGen.load()
    if (client == null || !currentState.connected) return
    try {
        val servers = client.listDeviceTools()
        if (isStaleGeneration(generation)) return
        applyDeviceToolsList(servers)
    } catch (_: Throwable) {
        // Non-Android / remote hosts without DeviceToolsPlugin do not register deviceTools/list.
    }
}

suspend fun BothyStore.refreshMcpStatus() {
    val client = activeClient.load()
    val generation = connectGen.load()
    if (client == null || !currentState.connected) return
    try {
        val status = client.readMcpStatus()
        if (!isStaleGeneration(generation)) {
            updateStateImmediate { s ->
                s.copy(
                    mcpStatus = status.copy(
                        titles = s.mcpStatus.titles + status.titles,
                    ),
                )
            }
        }
    } catch (_: Throwable) {
        // Device tool servers on mobile may not register mcp/status; keep current status.
    }
    if (supportsDeviceTools(currentState)) {
        refreshDeviceTools()
    }
}

suspend fun BothyStore.listMcpTools(providerId: String): McpToolsView = try {
    requireClient().listMcpTools(providerId)
} catch (_: Throwable) {
    // Gracefully return empty tool preview list when server has no mcp/tools route.
    McpToolsView(tools = emptyList())
}

/** Routes device tool IDs strictly to `deviceTools/setEnabled` and external MCP servers to `mcp/setEnabled`. */
suspend fun BothyStore.setMcpEnabled(id: String, enabled: Boolean): Boolean = guardAction {
    val client = requireClient()
    if (id in DeviceToolServerIds.ALL) {
        client.setDeviceToolEnabled(id, enabled)
        updateMcpProviderEnabled(id, enabled)
        refreshDeviceTools()
    } else {
        client.setMcpEnabled(id, enabled)
        updateMcpProviderEnabled(id, enabled)
        refreshMcpStatus()
    }
}

suspend fun BothyStore.saveMcpServer(draft: McpServerDraft): SaveResult = try {
    requireClient().saveMcpServer(draft)
} catch (error: Throwable) {
    SaveResult(error = Finding(code = "TEXT", args = listOf(describeError(error))))
}

suspend fun BothyStore.deleteMcpServer(id: String): Boolean = guardAction {
    requireClient().deleteMcpServer(id)
}

suspend fun BothyStore.setSkillEnabled(id: String, enabled: Boolean): Boolean = guardAction {
    requireClient().setSkillEnabled(id, enabled)
}

// --- Memory, Usage, Data & Media ---

suspend fun BothyStore.refreshMemory() {
    val client = activeClient.load()
    val generation = connectGen.load()
    if (client == null || !currentState.connected) return
    try {
        val view = client.readMemory()
        if (isStaleGeneration(generation)) return
        updateStateImmediate { it.copy(memory = view) }
    } catch (_: Throwable) {
        // Keep last known memory snapshot on transient failure.
    }
}

suspend fun BothyStore.setMemoryEnabled(on: Boolean): Boolean = guardAction {
    requireClient().setMemoryEnabled(on)
    refreshMemory()
}

suspend fun BothyStore.writeMemory(
    category: MemoryCategory,
    content: String,
    id: String? = null,
): MemoryWriteResult = try {
    val res = requireClient().writeMemory(category, content, id)
    if (res.saved) refreshMemory()
    res
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    val message = describeError(error)
    if (!disposed.load()) recordActionError(message)
    MemoryWriteResult(saved = false, refusal = Finding(code = "TEXT", args = listOf(message)))
}

suspend fun BothyStore.deleteMemory(id: String): Boolean = guardAction {
    requireClient().deleteMemory(id)
    refreshMemory()
}

suspend fun BothyStore.clearMemory(): Boolean {
    var done = false
    val ok = guardAction {
        done = requireClient().clearMemory()
        if (done) refreshMemory()
    }
    if (ok && !done && !disposed.load()) recordActionError(BothyStore.CLEAR_MEMORY_FAILED_ERROR)
    return ok && done
}

suspend fun BothyStore.refreshUsage(): Boolean {
    val client = activeClient.load()
    val generation = connectGen.load()
    val epoch = dataEpochCounter.load()
    if (client == null || !currentState.connected) return false
    return guardAction {
        val data = client.readUsage()
        if (isStaleGeneration(generation) || epoch != dataEpochCounter.load()) return@guardAction
        updateStateImmediate { it.copy(usageData = data) }
    }
}

suspend fun BothyStore.clearData(includeMemory: Boolean = false): Boolean {
    val generation = connectGen.load()
    var cleared = false
    val ok = guardAction {
        cleared = requireClient().clearData(if (includeMemory) listOf("memory") else emptyList())
        if (cleared && !isStaleGeneration(generation)) {
            resetStateAfterClearData(includeMemory)
            refreshSessions()
            if (includeMemory) refreshMemory()
            scope.launch { refreshServices() }
        }
    }
    if (ok && !cleared && !isStaleGeneration(generation)) {
        recordActionError(BothyStore.CLEAR_DATA_FAILED_ERROR)
    }
    return ok && cleared
}

suspend fun BothyStore.loadPageHtml(reference: String): String? {
    val generation = connectGen.load()
    val epoch = dataEpochCounter.load()
    val client = activeClient.load()
    if (client == null || !currentState.connected) return null
    cacheMutex.withLock {
        pageCache.remove(reference)?.let { cached ->
            pageCache[reference] = cached
            return cached
        }
    }
    return try {
        val html = client.readPage(reference).html
        if (isStaleGeneration(generation) || epoch != dataEpochCounter.load()) return null
        if (!html.isNullOrEmpty()) cacheMutex.withLock { putLru(pageCache, reference, html) }
        html
    } catch (_: Throwable) {
        // Missing or unreadable page content returns null so UI shows unavailable card.
        null
    }
}

suspend fun BothyStore.loadPictureBytes(reference: String): ByteArray? {
    val generation = connectGen.load()
    val epoch = dataEpochCounter.load()
    val client = activeClient.load()
    if (client == null || !currentState.connected) return null
    cacheMutex.withLock {
        pictureCache.remove(reference)?.let { cached ->
            pictureCache[reference] = cached
            return cached
        }
    }
    return try {
        val raw = client.readPicture(reference).base64
        if (isStaleGeneration(generation) || epoch != dataEpochCounter.load() || raw.isNullOrEmpty()) return null
        val bytes = Base64.decode(raw)
        cacheMutex.withLock { putLru(pictureCache, reference, bytes) }
        bytes
    } catch (_: Throwable) {
        // Invalid base64 or missing picture returns null so UI displays fallback state.
        null
    }
}

// --- Thread Management & Optional Desktop / Swarm Helpers ---

suspend fun BothyStore.renameThread(sessionId: String, title: String): Boolean {
    val sid = sessionId.trim()
    val trimmedTitle = title.trim()
    if (sid.isEmpty() || trimmedTitle.isEmpty()) return false
    val generation = connectGen.load()
    return guardAction {
        val updated = requireClient().updateSessionMetadata(
            SessionUpdateMetadataParams(
                sessionId = sid,
                title = trimmedTitle,
                titleIsUserSet = true,
            ),
        )
        if (!isStaleGeneration(generation)) {
            updateStateImmediate { s ->
                val exists = s.sessions.any { it.sessionId == updated.sessionId }
                val next = if (exists) {
                    s.sessions.map { if (it.sessionId == updated.sessionId) updated else it }
                } else {
                    listOf(updated) + s.sessions
                }
                s.copy(sessions = next)
            }
        }
        refreshSessions()
    }
}

suspend fun BothyStore.forkThread(
    sessionId: String,
    atTurnId: String? = null,
    title: String? = null,
): String? {
    val sid = sessionId.trim()
    if (sid.isEmpty()) return null
    val generation = connectGen.load()
    var forkedId: String? = null
    val ok = guardAction {
        val client = requireClient()
        val forked = client.forkSession(
            sessionId = sid,
            atTurnId = atTurnId?.trim()?.takeIf { it.isNotEmpty() },
            title = title?.trim()?.takeIf { it.isNotEmpty() },
        )
        forkedId = forked.sessionId
        if (!isStaleGeneration(generation)) {
            focusSession(client, forked.sessionId)
            refreshSessions()
        }
    }
    return if (ok) forkedId else null
}

suspend fun BothyStore.refreshWorkspaceStatus(): Boolean = guardAction {
    applyWorkspaceStatus(requireClient().workspaceStatus())
}

suspend fun BothyStore.refreshCheckpoints(
    sessionId: String? = currentState.focusedSessionId.takeIf { it.isNotEmpty() },
    limit: Int = 50,
): Boolean {
    val generation = connectGen.load()
    val targetSession = sessionId?.trim()?.takeIf { it.isNotEmpty() }
    return guardAction {
        val result = requireClient().listCheckpoints(sessionId = targetSession, limit = limit)
        if (!isStaleGeneration(generation)) {
            updateStateImmediate { it.copy(checkpoints = result.checkpoints) }
        }
    }
}

suspend fun BothyStore.refreshWorktrees(swarmId: String? = null): Boolean {
    val generation = connectGen.load()
    return guardAction {
        val result = requireClient().listWorktrees(swarmId)
        if (!isStaleGeneration(generation)) {
            updateStateImmediate { it.copy(worktrees = result.worktrees) }
        }
    }
}

suspend fun BothyStore.diffWorktree(
    worktreeId: String,
    maxBytes: Int = 65_536,
): WorktreeDiffResult? {
    val id = worktreeId.trim()
    if (id.isEmpty()) return null
    return try {
        requireClient().diffWorktree(workspaceId = id, maxBytes = maxBytes)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        if (!disposed.load()) recordActionError(describeError(error))
        null
    }
}

suspend fun BothyStore.integrateWorktree(
    worktreeId: String,
    confirm: Boolean = true,
): WorktreeIntegrateResult? {
    val id = worktreeId.trim()
    if (id.isEmpty()) return null
    return try {
        val result = requireClient().integrateWorktree(workspaceId = id, confirm = confirm)
        if (result.ok) refreshWorktrees()
        result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        if (!disposed.load()) recordActionError(describeError(error))
        null
    }
}

suspend fun BothyStore.discardWorktree(
    worktreeId: String,
    confirm: Boolean = true,
): Boolean {
    val id = worktreeId.trim()
    if (id.isEmpty()) return false
    var discarded = false
    var failureMessage: String? = null
    val ok = guardAction {
        val result = requireClient().discardWorktree(workspaceId = id, confirm = confirm)
        if (result.ok) {
            discarded = true
            refreshWorktrees()
        } else {
            failureMessage = result.message.takeIf { it.isNotBlank() } ?: "Failed to discard worktree."
        }
    }
    if (ok && !discarded && !disposed.load()) {
        recordActionError(failureMessage ?: "Failed to discard worktree.")
    }
    return ok && discarded
}

suspend fun BothyStore.undoTurn(params: TurnUndoParams): TurnUndoResult? = try {
    requireClient().undoTurn(params)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    if (!disposed.load()) recordActionError(describeError(error))
    null
}

suspend fun BothyStore.refreshSwarmStatus(sessionId: String = currentState.focusedSessionId): Boolean {
    val sid = sessionId.trim()
    if (sid.isEmpty()) return false
    val generation = connectGen.load()
    return guardAction {
        val status = requireClient().swarmStatus(sid)
        if (!isStaleGeneration(generation)) {
            updateStateImmediate { s ->
                s.copy(
                    swarmStatus = status,
                    todos = resolveLiveTodos(s.items, status, s.focusedSessionId),
                )
            }
        }
    }
}

suspend fun BothyStore.refreshSwarmBoard(
    sessionId: String = currentState.focusedSessionId,
    afterSeq: Long? = null,
    limit: Int = 100,
): Boolean {
    val sid = sessionId.trim()
    if (sid.isEmpty()) return false
    val generation = connectGen.load()
    return guardAction {
        val result = requireClient().swarmBoard(sessionId = sid, afterSeq = afterSeq, limit = limit)
        if (!isStaleGeneration(generation)) {
            applySwarmBoardResult(sid, afterSeq, result)
        }
    }
}

suspend fun BothyStore.postSwarmMessage(
    text: String,
    sessionId: String = currentState.focusedSessionId,
    directedTo: String? = null,
): Boolean {
    val sid = sessionId.trim()
    val body = text.trim()
    if (sid.isEmpty() || body.isEmpty()) return false
    return guardAction {
        requireClient().swarmPost(
            sessionId = sid,
            body = body,
            directedTo = directedTo?.trim()?.takeIf { it.isNotEmpty() },
        )
        refreshSwarmBoard(sessionId = sid)
    }
}

suspend fun BothyStore.closeSwarm(
    sessionId: String = currentState.focusedSessionId,
    memberId: String? = null,
    reason: String? = null,
): Boolean {
    val sid = sessionId.trim()
    if (sid.isEmpty()) return false
    return guardAction {
        requireClient().swarmClose(
            sessionId = sid,
            memberId = memberId?.trim()?.takeIf { it.isNotEmpty() },
            reason = reason?.trim()?.takeIf { it.isNotEmpty() },
        )
        refreshSwarmStatus(sessionId = sid)
    }
}

private fun BothyStore.applySwarmBoardResult(
    sessionId: String,
    afterSeq: Long?,
    result: SwarmBoardResult,
) {
    updateStateImmediate { s ->
        val nextMessages = if (afterSeq == null) {
            result.messages.sortedBy { it.seq }
        } else {
            val incomingSeqs = result.messages.mapTo(hashSetOf()) { it.seq }
            (s.swarmBoardMessages.filterNot { it.seq in incomingSeqs } + result.messages).sortedBy { it.seq }
        }
        val nextStatus = s.swarmStatus?.let { st ->
            if (st.sessionId == sessionId) {
                st.copy(
                    boardHeadSeq = maxOf(st.boardHeadSeq, result.headSeq),
                    tasks = if (result.tasks.isNotEmpty()) result.tasks else st.tasks,
                )
            } else {
                st
            }
        }
        s.copy(
            swarmStatus = nextStatus,
            swarmBoardMessages = nextMessages,
            todos = resolveLiveTodos(s.items, nextStatus, s.focusedSessionId),
        )
    }
}

// --- Internal Helpers ---

internal suspend fun BothyStore.applyConfigUpdate(snap: ConfigSnapshotDto) {
    if (disposed.load()) return
    updateStateImmediate { it.copy(config = snap, planMode = snap.planMode) }
    preferences?.setLastModel(snap.model)
    val nextEndpoint = snap.canonicalEndpoint?.takeIf { it.isNotBlank() } ?: return
    val bound = boundCanonicalEndpoint.load()
    if (nextEndpoint != bound) {
        reconnectForEndpointChange(nextEndpoint)
    }
}

private fun buildClearedStateSnapshot(
    s: BothyState,
    rev: Long,
    includeMemory: Boolean,
): BothyState = BothyState(
    connectionPhase = s.connectionPhase,
    connectionGeneration = s.connectionGeneration,
    protocolVersion = s.protocolVersion,
    serverInfo = s.serverInfo,
    features = s.features,
    profileId = s.profileId,
    enforcedSandboxMode = s.enforcedSandboxMode,
    config = s.config,
    workspacePath = s.workspacePath,
    deviceStatus = s.deviceStatus,
    services = s.services,
    mcpStatus = s.mcpStatus,
    mcpProviders = s.mcpProviders,
    preferences = s.preferences,
    transcriptRevision = rev,
    modelSettingsCache = s.modelSettingsCache,
    modelSettingsSupported = s.modelSettingsSupported,
    fetchedModelsByProvider = s.fetchedModelsByProvider,
    configuredProviders = s.configuredProviders,
    plugins = s.plugins,
    acpAgents = s.acpAgents,
    acpServerCommandHint = s.acpServerCommandHint,
    acpRuns = s.acpRuns,
    planMode = s.planMode,
    contextUsage = ContextUsage(windowTokens = s.contextUsage.windowTokens),
    memory = if (includeMemory) MemoryView(enabled = s.memory.enabled, memories = emptyList()) else s.memory,
)

private suspend fun BothyStore.resetStateAfterClearData(includeMemory: Boolean) {
    cancelPendingApprovalsWithoutApproving()
    clearGenerationCaches()
    selectionEpochCounter.fetchAndAdd(1)
    val rev = transcriptRevCounter.fetchAndAdd(1L) + 1L
    preferences?.setLastThreadId(null)
    updateStateImmediate { s -> buildClearedStateSnapshot(s, rev, includeMemory) }
}

private fun BothyStore.applyDeviceToolsList(servers: List<DeviceToolServerStatusDto>) {
    updateStateImmediate { s ->
        val incomingIds = servers.mapTo(hashSetOf()) { it.id }
        val preserved = s.mcpProviders.filterNot { it.id in incomingIds }
        val deviceProviders = servers.map { srv ->
            McpProviderState(id = srv.id, label = srv.title.ifEmpty { srv.id }, enabled = srv.enabled)
        }
        val nextTitles = LinkedHashMap(s.mcpStatus.titles)
        var mediaAccess = s.mcpStatus.mediaAccess
        var mediaProviderId = s.mcpStatus.mediaProviderId
        servers.forEach { srv ->
            if (srv.title.isNotEmpty()) nextTitles[srv.id] = srv.title
            if (srv.id == DeviceToolServerIds.MEDIA && srv.notificationAccessGranted != null) {
                mediaProviderId = DeviceToolServerIds.MEDIA
                mediaAccess = srv.notificationAccessGranted
            }
        }
        s.copy(
            mcpProviders = preserved + deviceProviders,
            mcpStatus = s.mcpStatus.copy(
                titles = nextTitles,
                mediaProviderId = mediaProviderId,
                mediaAccess = mediaAccess,
            ),
        )
    }
}

private fun BothyStore.updateMcpProviderEnabled(id: String, enabled: Boolean) {
    if (disposed.load()) return
    updateStateImmediate { s ->
        val updated = s.mcpProviders.map { p -> if (p.id == id) p.copy(enabled = enabled) else p }
        s.copy(mcpProviders = updated)
    }
}

private fun BothyStore.cacheModelSettings(profileId: String, items: List<ModelSettingsView>) {
    if (disposed.load()) return
    updateStateImmediate { s ->
        val nextCache = LinkedHashMap(s.modelSettingsCache)
        items.forEach { item -> nextCache[modelSettingsKey(profileId, item.model)] = item }
        s.copy(modelSettingsCache = nextCache, modelSettingsSupported = true)
    }
}

private suspend fun BothyStore.handleModelSettingsRpcError(error: BothyRpcException) {
    if (disposed.load()) return
    if (error.code == JsonRpcErrorCodes.METHOD_NOT_FOUND) {
        updateStateImmediate { it.copy(modelSettingsSupported = false) }
        recordActionError(BothyStore.MODEL_SETTINGS_UNSUPPORTED_ERROR)
    } else {
        recordActionError(describeError(error))
    }
}

private fun modelSettingsKey(profileId: String, model: String): String = "$profileId:$model"

private suspend fun BothyStore.runDeviceSettingsAction(
    action: suspend () -> Boolean,
    failureMessage: String,
): Boolean = try {
    val opened = action()
    scope.launch { refreshDeviceStatus() }
    if (!opened && !disposed.load()) recordActionError(failureMessage)
    opened
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Throwable) {
    scope.launch { refreshDeviceStatus() }
    if (!disposed.load()) recordActionError(failureMessage)
    false
}

private suspend fun BothyStore.runDevicePermissionAction(action: suspend () -> Boolean): Boolean = try {
    val granted = action()
    refreshDeviceStatus()
    granted
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Throwable) {
    refreshDeviceStatus()
    if (!disposed.load()) recordActionError(BothyStore.REQUEST_PERMISSION_FAILED_ERROR)
    false
}

private fun wireForEndpoint(endpoint: ProviderEndpoint): String = when (endpoint) {
    ProviderEndpoint.MESSAGES -> "anthropic_messages"
    ProviderEndpoint.RESPONSES -> "openai_responses"
    ProviderEndpoint.CHAT_COMPLETIONS -> "chat_completions"
}
