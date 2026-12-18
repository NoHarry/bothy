package cc.noharry.bothy.server.model

import android.content.Context
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.model.ServerSideSearchCapability
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.transport.OkHttpHttpTransport
import cc.noharry.bothy.llm.localModel
import cc.noharry.bothy.protocol.BothyFindingCode
import cc.noharry.bothy.protocol.ON_DEVICE_PROFILE_ID
import cc.noharry.bothy.server.R
import cc.noharry.bothy.server.voice.tts.savedTtsValues
import kotlin.math.roundToLong

/**
 * Bothy's built-in on-device model provider backed by [OnDeviceModel]'s llama-server.
 */
internal object BothyModels {
    fun withProfiles(context: Context, profiles: List<ProviderProfile>): List<ProviderProfile> =
        profiles.withOnDeviceProfile(context.getString(R.string.model_on_device))

    fun owns(profileId: String): Boolean = profileId == ON_DEVICE_PROFILE_ID

    fun isReady(profile: ProviderProfile): Boolean = OnDeviceModel.isDownloaded(OnDeviceModel.spec(profile.model))

    fun client(profile: ProviderProfile, stream: Boolean): ModelClient =
        OnDeviceModelClient(
            ready = { OnDeviceModel.ensureRunning(OnDeviceModel.spec(profile.model)) },
            preparationClient = localClient(profile, stream, "http://127.0.0.1/v1") { "" },
        ) { server -> localClient(profile, stream, server.baseUrl) { server.apiKey } }

    private fun localClient(
        profile: ProviderProfile,
        stream: Boolean,
        baseUrl: String,
        key: () -> String,
    ): ModelClient = OpenAiModelClient(
        apiKeyProvider = key,
        model = profile.model,
        baseUrl = baseUrl,
        stream = stream,
        endpoint = ProviderEndpoint.CHAT_COMPLETIONS.wireName,
        serverSideSearch = false,
        searchCapability = ServerSideSearchCapability.NONE,
        transport = OkHttpHttpTransport(),
    )

    fun missing(profile: ProviderProfile): Finding {
        val spec = OnDeviceModel.spec(profile.model)
        return finding(BothyFindingCode.MODEL_ON_DEVICE_MISSING, spec.label, (spec.sizeBytes / 1e8).roundToLong() / 10.0)
    }

    fun missingMessage(context: Context, profile: ProviderProfile): String {
        val spec = OnDeviceModel.spec(profile.model)
        return context.getString(R.string.model_on_device_missing, spec.label, "%.1f".format(spec.sizeBytes / 1e9))
    }

    fun models(profileId: String): List<String> = OnDeviceModel.models.map { it.id }

    fun contextTokens(model: String): Long? = localModel(model)?.contextTokens?.toLong()

    fun firstEventTimeoutMs(profile: ProviderProfile): Long = ON_DEVICE_FIRST_EVENT_TIMEOUT_MS

    fun selected(profile: ProviderProfile) = OnDeviceModel.onProfileSelected(profile)

    fun savedValues(context: Context): Map<String, String> = savedTtsValues(context)
}
