package cc.noharry.bothy.server.server

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.bothy.protocol.BothyExtensions
import cc.noharry.bothy.protocol.ChecksSection
import cc.noharry.bothy.protocol.OnDeviceSection
import cc.noharry.bothy.protocol.PlaygroundRequests
import cc.noharry.bothy.protocol.SpeechSection
import cc.noharry.bothy.protocol.ToolSearchSection
import cc.noharry.bothy.protocol.VoiceNotifications
import cc.noharry.bothy.protocol.VoiceSection
import cc.noharry.bothy.server.evidence.HealthCheckRuns
import cc.noharry.bothy.server.evidence.view
import cc.noharry.bothy.server.model.OnDeviceModel
import cc.noharry.bothy.server.tools.PlaygroundMode
import cc.noharry.bothy.server.voice.AsrTextServerManager
import cc.noharry.bothy.server.voice.BothyVoice
import cc.noharry.bothy.server.voice.SpeechFocus
import cc.noharry.bothy.server.voice.VoiceController
import cc.noharry.bothy.server.voice.VoiceFeedback
import cc.noharry.bothy.server.voice.VoiceForegroundService
import cc.noharry.bothy.server.voice.VoiceUsageStore
import cc.noharry.bothy.server.voice.WakeAck
import cc.noharry.bothy.server.voice.WakeWord
import cc.noharry.bothy.server.voice.loadJevConfig
import cc.noharry.bothy.server.voice.loadVoiceConfig
import cc.noharry.bothy.server.voice.realtime.RealtimeShown
import cc.noharry.bothy.server.voice.tts.SystemTts
import cc.noharry.bothy.server.voice.tts.TtsActivity
import cc.noharry.bothy.server.voice.tts.TtsLevels
import cc.noharry.bothy.server.voice.view
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Core Bothy lifecycle hooks: clears peripheral voice usage on full data clear. */
internal class BothyCoreFeature(private val app: Context) : AppServerPlugin {
    override val pluginId: String = "bothy-core"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        BothyDomainHub.onClearData {
            VoiceUsageStore.clear(app)
            true
        }
    }
}

/** Optional voice feature: ASR, wake word, TTS, realtime voice, Jev tool search, and 50Hz speaker level meter. */
internal class VoiceFeature(private val app: Context) : AppServerPlugin {
    override val pluginId: String = "voice"

    private val main = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error ->
            Log.w("DebugVoice", "voice feature loop failed: ${error.javaClass.simpleName}")
        },
    )
    private var speechJob: Job? = null
    private var dismissalJob: Job? = null
    private var detachSessionWatch: (() -> Unit)? = null

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        SpeechFocus.attach(app)
        SystemTts.attach(app)
        AsrTextServerManager.start(app)
        WakeWord.resume()
        voiceRoutes(app).flatMap { it.toExtensionRoutes(pluginId) }.forEach(registrar::addExtensionRoute)
        publishVoiceFlows()
        BothyConnectionHub.onAppInFront { inFront -> appInFront(inFront) }
        BothyConnectionHub.onPresenterReady { ready -> if (ready) WakeWord.presenterReady(app) else WakeWord.refresh() }
        BothyDomainHub.onClearData {
            VoiceUsageStore.clear(app)
            true
        }
        var lastSessionId: String? = null
        detachSessionWatch = ServerLink.turns.watch { ui ->
            if (lastSessionId != null && lastSessionId != ui.activeSessionId) {
                RealtimeShown.exchange.value = null
            }
            lastSessionId = ui.activeSessionId
        }
        BothyVoice.start(app)
        ServerLink.attachSpeech(BothyVoice.speechFacade(app))
        BothyDomainHub.onStop { stopVoice() }
    }

    override suspend fun onShutdown() {
        stopVoice()
    }

    private fun stopVoice() {
        detachSessionWatch?.invoke()
        detachSessionWatch = null
        speechJob?.cancel()
        dismissalJob?.cancel()
        RealtimeShown.exchange.value = null
        ServerLink.detachSpeech()
        BothyVoice.stop()
        VoiceController.stop(resumeWake = false)
        WakeWord.pause("voice-plugin-stopped")
    }

    private fun publishVoiceFlows() {
        val refreshVoice: suspend (Any?) -> Unit = {
            BothyDomainHub.updateExtension(BothyExtensions.VOICE, VoiceSection.serializer(), VoiceSection(voiceView(app)))
        }
        listOf(
            VoiceController.state, VoiceController.active, VoiceController.notice, TtsActivity.active,
            WakeWord.enabled, WakeWord.status, VoiceFeedback.notice, wakeNoticeShown, RealtimeShown.exchange,
        ).forEach { flow -> BothyDomainHub.follow(flow, refreshVoice) }
        BothyDomainHub.updateExtension(BothyExtensions.TOOL_SEARCH, ToolSearchSection.serializer(), ToolSearchSection(loadJevConfig(app).view()))
        BothyDomainHub.follow(BothyDomainHub.preferencesChanged) {
            BothyDomainHub.updateExtension(BothyExtensions.TOOL_SEARCH, ToolSearchSection.serializer(), ToolSearchSection(loadJevConfig(app).view()))
        }
        startSpeechSampler()
        dismissalJob = main.launch {
            VoiceController.dismissals.collect { BothyDomainHub.broadcast(VoiceNotifications.DISMISSED, Empty) }
        }
        WakeWord.load(app)
        WakeAck.prepare(app)
    }

    private fun startSpeechSampler() {
        var lastLevel: Float? = null
        speechJob = main.launch {
            TtsActivity.active.collectLatest { speaking ->
                if (!speaking) {
                    if (lastLevel != null) {
                        lastLevel = null
                        BothyDomainHub.updateExtension(BothyExtensions.SPEECH, SpeechSection.serializer(), SpeechSection(null))
                    }
                    return@collectLatest
                }
                while (true) {
                    val level = TtsLevels.current()
                    if (level != lastLevel) {
                        lastLevel = level
                        BothyDomainHub.updateExtension(BothyExtensions.SPEECH, SpeechSection.serializer(), SpeechSection(level))
                    }
                    delay(SPEECH_LEVEL_MILLIS)
                }
            }
        }
    }

    private fun appInFront(inFront: Boolean) {
        if (!inFront) return
        VoiceForegroundService.sync(app)
        if (loadVoiceConfig(app).overlayWake) ServerLink.assistant.ensureRunning()
    }

    private companion object {
        const val SPEECH_LEVEL_MILLIS = 20L
    }
}

/** On-device llama.cpp model management and download/server status section. */
internal class OnDeviceFeature(private val app: Context) : AppServerPlugin {
    override val pluginId: String = "on-device-model"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        OnDeviceModel.init(app)
        OnDeviceRoutes().toExtensionRoutes(pluginId).forEach(registrar::addExtensionRoute)
        val publish: suspend (Any?) -> Unit = {
            BothyDomainHub.updateExtension(BothyExtensions.ON_DEVICE, OnDeviceSection.serializer(), OnDeviceSection(onDeviceView(app)))
        }
        BothyDomainHub.follow(OnDeviceModel.downloads, publish)
        BothyDomainHub.follow(OnDeviceModel.fileChanges, publish)
        BothyDomainHub.follow(OnDeviceModel.server.state, publish)
    }
}

/** Settings → 检查: runs health checks and publishes results into the `checks` extension section. */
internal class ChecksFeature(private val app: Context) : AppServerPlugin {
    override val pluginId: String = "checks"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        ChecksRoutes(app).toExtensionRoutes(pluginId).forEach(registrar::addExtensionRoute)
        BothyDomainHub.follow(HealthCheckRuns.state) {
            BothyDomainHub.updateExtension(BothyExtensions.CHECKS, ChecksSection.serializer(), ChecksSection(it.view()))
        }
    }
}

/** Playground mode switch (`playground/setReal`). */
internal class PlaygroundFeature(private val app: Context) : AppServerPlugin {
    override val pluginId: String = "playground"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        PlaygroundMode.init(app)
        PlaygroundRoutes(app).toExtensionRoutes(pluginId).forEach(registrar::addExtensionRoute)
    }
}

/** Onboarding & Connectors routes (`onboarding/...`, `connectors/...`). */
internal class BothySettingsFeature(private val app: Context) : AppServerPlugin {
    override val pluginId: String = "bothy-settings"

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        settingsRoutes(app).flatMap { it.toExtensionRoutes(pluginId) }.forEach(registrar::addExtensionRoute)
    }
}

internal class PlaygroundRoutes(private val app: Context) : BothyRouteModule {
    override fun BothyRouteTable.install() {
        on(PlaygroundRequests.SET_REAL) {
            PlaygroundMode.report(app, it.on)
            Empty
        }
    }
}

private fun voiceRoutes(app: Context): List<BothyRouteModule> =
    listOf(VoiceSettingsRoutes(app), VoiceControlRoutes(app), RealtimeRoutes(app), ToolSearchRoutes(app))

private fun settingsRoutes(app: Context): List<BothyRouteModule> =
    listOf(OnboardingRoutes(app), ConnectorRoutes(app))

internal fun bothyRoutes(app: Context): List<BothyRouteModule> =
    voiceRoutes(app) + OnDeviceRoutes() + ChecksRoutes(app) + PlaygroundRoutes(app) + settingsRoutes(app)
