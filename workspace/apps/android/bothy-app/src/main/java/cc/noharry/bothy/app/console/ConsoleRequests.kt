package cc.noharry.bothy.app.console

import android.content.res.Resources
import cc.noharry.agent.appserver.protocol.A2aClientAnswerParams
import cc.noharry.agent.appserver.protocol.A2aClientTextParams
import cc.noharry.agent.appserver.protocol.A2aInputSource
import cc.noharry.agent.appserver.protocol.A2aProfileDraft
import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.DataClearParams
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.EnabledParams
import cc.noharry.agent.appserver.protocol.FeatureRequests
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FlagParams
import cc.noharry.agent.appserver.protocol.IdParams
import cc.noharry.agent.appserver.protocol.McpServerDraft
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ModelSelectParams
import cc.noharry.agent.appserver.protocol.PreferenceRequests
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ProviderFetchParams
import cc.noharry.agent.appserver.protocol.ProviderModelsParams
import cc.noharry.agent.appserver.protocol.ProviderSaveParams
import cc.noharry.agent.appserver.protocol.RunSettingsParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.bothy.app.a2a.A2aClientActions
import cc.noharry.bothy.app.finding
import cc.noharry.bothy.app.frontend.FrontEndClient
import cc.noharry.bothy.app.frontend.ServerSender
import cc.noharry.bothy.app.words
import cc.noharry.bothy.protocol.ConversationItem
import cc.noharry.bothy.protocol.VoiceRequests

/**
 * The console's buttons (the console and the phone screens) as requests to the server over [server]. What only a
 * screen can do stays with it: the folder picker, the overlay and the HTML viewer.
 */
internal fun consoleActions(
    server: FrontEndClient,
    resources: Resources,
    isFolded: (ConversationItem) -> Boolean,
    pickSafWorkspace: () -> Unit,
    openOverlay: () -> Unit,
): ConsoleActions = ConsoleActions(
    submit = { server.startTurn(it) },
    steer = { server.steerTurn(it) },
    answerQuestion = { q, text -> server.answerQuestion(q.id, text, q.sessionId) },
    approveConfirmation = { server.respondApproval(it, ApprovalDecision.APPROVE_ONCE) },
    denyConfirmation = { server.respondApproval(it, ApprovalDecision.DENY) },
    selectConfirmationMode = { server.send(SettingsRequests.RUN_SET, RunSettingsParams(confirmationMode = it)) },
    stop = { server.interruptTurn() },
    newSession = { server.createSession() },
    selectSession = { server.selectSession(it) },
    deleteSession = { server.deleteSession(it) },
    clearRuntimeData = { server.send(SettingsRequests.DATA_CLEAR, DataClearParams()) },
    clearMemoriesAndRuntimeData = { done -> clearAllData(server, done) },
    selectProvider = { server.send(SettingsRequests.MODEL_SELECT, ModelSelectParams(provider = it)) },
    selectProfile = { server.send(SettingsRequests.MODEL_SELECT, ModelSelectParams(profileId = it)) },
    setManualProfileEnabled = { server.send(SettingsRequests.MODEL_SELECT, ModelSelectParams(manualProfileEnabled = it)) },
    selectModel = server::selectProfileModel,
    selectVariant = { server.send(SettingsRequests.MODEL_SELECT, ModelSelectParams(variant = it)) },
    toggleStream = { server.send(SettingsRequests.RUN_SET, RunSettingsParams(toggleStream = true)) },
    selectBackend = { server.send(SettingsRequests.RUN_SET, RunSettingsParams(simulatedBackend = it)) },
    reloadConfig = { server.reloadConfig() },
    saveConfig = { p, key, model, url, ep, done -> saveProvider(server, p, key, model, url, ep, done) },
    saveNewProfile = { params, saved -> server.send(SettingsRequests.PROVIDER_CREATE, params) { saved(it.profileId) } },
    saveProviderModels = { editor, models -> server.send(SettingsRequests.PROVIDER_SAVE_MODELS, ProviderModelsParams(editor, models)) },
    deleteProfile = { server.send(SettingsRequests.PROVIDER_DELETE, IdParams(it)) },
    fetchModels = fetchProviderModels(server),
    toggleItem = { item -> server.setFolded(item.id, !isFolded(item)) },
    isFolded = isFolded,
    setMcpProviderEnabled = { id, on -> server.send(SettingsRequests.MCP_SET_ENABLED, EnabledParams(id, on)) },
    saveMcpServer = { draft, done -> saveMcp(server, resources, draft, done) },
    deleteMcpServer = { server.send(SettingsRequests.MCP_DELETE, IdParams(it)) },
    setA2aProfileEnabled = { id, on -> server.send(SettingsRequests.A2A_PROFILE_SET_ENABLED, EnabledParams(id, on)) },
    saveA2aProfile = { draft, done -> saveA2a(server, resources, draft, done) },
    deleteA2aProfile = { server.send(SettingsRequests.A2A_PROFILE_DELETE, IdParams(it)) },
    pickSafWorkspace = pickSafWorkspace,
    clearSafWorkspace = { server.send(SettingsRequests.WORKSPACE_CLEAR, Empty) },
    openOverlay = openOverlay,
    openHtmlViewer = { _, _ -> },
    setPlanEnabled = { id, on -> server.send(FeatureRequests.PLAN_SET_ENABLED, EnabledParams(id, on)) },
    deletePlan = { server.send(FeatureRequests.PLAN_DELETE, IdParams(it)) },
    setWakeWord = { server.send(VoiceRequests.SET_WAKE_WORD, FlagParams(it)) },
    setSessionPolicy = { server.send(PreferenceRequests.SET_SESSION_POLICY, it) },
    loadOlder = server::readOlder,
    trajectory = trajectoryActions(server),
)

private fun clearAllData(server: FrontEndClient, done: (Boolean) -> Unit) {
    server.send(SettingsRequests.DATA_CLEAR, DataClearParams(also = listOf(MEMORY_PLUGIN)), onRefused = { done(false) }) { done(it.cleared) }
}

private fun saveProvider(
    server: FrontEndClient,
    provider: ModelProvider,
    apiKey: String,
    model: String,
    baseUrl: String,
    endpoint: ProviderEndpoint,
    done: (Finding?) -> Unit,
) {
    server.send(
        SettingsRequests.PROVIDER_SAVE,
        ProviderSaveParams(provider, apiKey, model, baseUrl, endpoint),
        onRefused = { done(it.finding() ?: text(it.message.orEmpty())) },
    ) { done(null) }
}

private fun fetchProviderModels(server: FrontEndClient): ProviderFetchAction =
    { profileId, provider, endpoint, apiKey, model, baseUrl, onModels ->
        server.send(
            SettingsRequests.PROVIDER_FETCH_MODELS,
            ProviderFetchParams(profileId, provider, endpoint, apiKey, model, baseUrl),
            onRefused = { onModels(Result.failure(it)) },
        ) { onModels(Result.success(it.models)) }
    }

private fun saveMcp(server: FrontEndClient, resources: Resources, draft: McpServerDraft, done: (String?) -> Unit) {
    server.send(SettingsRequests.MCP_SAVE, draft, onRefused = { done(it.message) }) { done(it.error?.let(resources::words)) }
}

private fun saveA2a(server: FrontEndClient, resources: Resources, draft: A2aProfileDraft, done: (String?) -> Unit) {
    server.send(SettingsRequests.A2A_PROFILE_SAVE, draft, onRefused = { done(it.message) }) { done(it.error?.let(resources::words)) }
}

private fun trajectoryActions(server: FrontEndClient) = TrajectoryActions(
    refresh = { server.send(SettingsRequests.TRAJECTORY_REFRESH, Empty) },
    loadOlderRuns = { server.send(SettingsRequests.TRAJECTORY_LOAD_OLDER, Empty) },
    loadRun = { runId -> server.send(SettingsRequests.TRAJECTORY_LOAD_RUN, IdParams(runId)) },
)

internal fun ServerSender.selectProfileModel(profileId: String, model: String) {
    send(SettingsRequests.MODEL_SELECT, ModelSelectParams(profileId = profileId.ifBlank { null }, model = model))
}

/** Client mode's buttons as requests: what is typed here is sent as typed on the console. */
internal fun consoleA2aActions(server: FrontEndClient, openOverlay: () -> Unit): A2aClientActions = A2aClientActions(
    setEnabled = { on -> server.send(FeatureRequests.A2A_CLIENT_SET_ENABLED, FlagParams(on)) },
    send = { text -> server.send(FeatureRequests.A2A_CLIENT_SEND, A2aClientTextParams(text, A2aInputSource.CONSOLE)) },
    steer = { text -> server.send(FeatureRequests.A2A_CLIENT_STEER, A2aClientTextParams(text, A2aInputSource.CONSOLE)) },
    answer = { id, text -> server.send(FeatureRequests.A2A_CLIENT_ANSWER, A2aClientAnswerParams(id, text, A2aInputSource.CONSOLE)) },
    cancel = { server.send(FeatureRequests.A2A_CLIENT_CANCEL, Empty) },
    newConversation = { server.send(FeatureRequests.A2A_CLIENT_NEW_CONVERSATION, Empty) },
    openOverlay = openOverlay,
    setSpeakExternal = { on -> server.send(FeatureRequests.A2A_CLIENT_SET_SPEAK_EXTERNAL, FlagParams(on)) },
)

/** The server's memory plugin, whose book goes when the memories are cleared with the runtime data. */
private const val MEMORY_PLUGIN = "memory"
