@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.model

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.FindingCode
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ProviderProfileOption
import cc.noharry.agent.appserver.protocol.ServiceEndpointView
import cc.noharry.agent.appserver.protocol.ServiceView
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.model.DefaultWireModelClientFactory
import cc.noharry.agent.model.WireModelClientSpec
import cc.noharry.agent.models.ModelProviderCatalog
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.bothy.protocol.ON_DEVICE_PROFILE_ID
import cc.noharry.bothy.server.BuildConfig
import cc.noharry.bothy.server.R
import cc.noharry.bothy.server.voice.tts.savedTtsValues
import java.io.File
import java.net.URI
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal const val ON_DEVICE_FIRST_EVENT_TIMEOUT_MS = 180_000L

@Serializable
internal data class ProviderProfile(
    val id: String,
    val label: String,
    val provider: ModelProvider,
    val apiKey: String = "",
    val model: String = "",
    val baseUrl: String = "",
    val endpoint: ProviderEndpoint = ProviderEndpoint.defaultFor(provider),
    val streamEnabled: Boolean = true,
    val serverSideSearch: Boolean = false,
    val searchCapability: String = "none",
    val userDefined: Boolean = false,
    val models: List<String> = emptyList(),
) {
    val displayLabel: String get() = label.ifBlank { id.ifBlank { provider.label } }
    val wireProtocol: String get() = when (endpoint) {
        ProviderEndpoint.MESSAGES -> "anthropic_messages"
        ProviderEndpoint.RESPONSES -> "openai_responses"
        ProviderEndpoint.CHAT_COMPLETIONS -> "chat_completions"
    }
}

internal data class ProviderConfig(
    private val context: Context?,
    val profiles: List<ProviderProfile>,
    val activeProfile: ProviderProfile,
    val values: Map<String, String>,
    val streamEnabled: Boolean = activeProfile.streamEnabled,
    val manualProfileEnabled: Boolean = false,
) {
    fun effectiveApiKey(profile: ProviderProfile = activeProfile): String = profile.apiKey

    fun modelRef(profile: ProviderProfile = activeProfile): cc.noharry.agent.spi.model.ModelRef =
        cc.noharry.agent.spi.model.ModelRef(
            providerId = matchedServiceId(profile).ifBlank { profile.provider.wireName },
            modelId = profile.model,
        )

    val activeProfileId: String get() = activeProfile.id

    fun isReady(profile: ProviderProfile): Boolean = when {
        profile.isOnDevice() -> BothyModels.isReady(profile)
        profile.model.isBlank() || profile.baseUrl.isBlank() -> false
        isLoopbackUrl(profile.baseUrl) -> true
        else -> profile.apiKey.isNotBlank()
    }

    fun missingFinding(profile: ProviderProfile): Finding = when {
        profile.isOnDevice() -> BothyModels.missing(profile)
        profile.apiKey.isBlank() && !isLoopbackUrl(profile.baseUrl) -> finding(FindingCode.TEXT, "Missing API key")
        else -> finding(FindingCode.TEXT, "Model not configured")
    }

    fun missingMessage(context: Context, profile: ProviderProfile): String = when {
        profile.isOnDevice() -> BothyModels.missingMessage(context, profile)
        else -> missingFinding(profile).args.firstOrNull() ?: "Model not configured"
    }

    fun editState(profile: ProviderProfile = activeProfile): ProviderEditState {
        val options = profiles.map { p ->
            ProviderProfileOption(
                id = p.id,
                label = p.displayLabel,
                provider = p.provider,
                endpoint = p.endpoint,
                model = p.model,
                selected = p.id == profile.id,
                canDelete = p.userDefined,
                models = modelOptionsFor(p),
                ready = isReady(p),
            )
        }
        return ProviderEditState(
            model = profile.model,
            baseUrl = profile.baseUrl,
            profileId = profile.id,
            profileLabel = profile.displayLabel,
            provider = profile.provider,
            endpoint = profile.endpoint,
            manualProfileEnabled = manualProfileEnabled,
            profileOptions = options,
            modelOptions = modelOptionsFor(profile),
            hasApiKey = profile.apiKey.isNotBlank(),
            service = matchedServiceId(profile),
        )
    }

    fun client(
        profile: ProviderProfile = activeProfile,
        stream: Boolean = streamEnabled,
        outputTokens: Long? = null,
    ): ModelClient {
        if (profile.isOnDevice()) return BothyModels.client(profile, stream)
        val factory = DefaultWireModelClientFactory()
        val spec = WireModelClientSpec(
            providerWireName = matchedServiceId(profile).ifBlank { profile.provider.wireName },
            apiKeyProvider = { profile.apiKey },
            model = profile.model,
            baseUrl = profile.baseUrl,
            stream = stream,
            endpointWireName = profile.wireProtocol,
            transport = context?.let { BothyHttpSupport.httpTransport(it) },
            maxOutputTokens = outputTokens?.toInt(),
        )
        return factory.create(spec)
    }

    private fun modelOptionsFor(profile: ProviderProfile): List<String> {
        val base = when {
            profile.isOnDevice() -> BothyModels.models(profile.id)
            profile.models.isNotEmpty() -> profile.models
            else -> listOf(profile.model).filter(String::isNotBlank)
        }
        return (listOf(profile.model) + base).filter(String::isNotBlank).distinct()
    }

    private fun matchedServiceId(profile: ProviderProfile): String {
        val host = runCatching { URI(profile.baseUrl).host?.lowercase() }.getOrNull().orEmpty()
        return when {
            "deepseek" in host -> "deepseek"
            "openai.com" in host -> "openai"
            "anthropic.com" in host -> "anthropic"
            "generativelanguage.googleapis.com" in host -> "google"
            "bigmodel.cn" in host -> "zhipu"
            "dashscope" in host -> "alibaba"
            "moonshot" in host -> "moonshot"
            "xiaomi" in host || "mimo" in host -> "mimo"
            else -> ""
        }
    }

    companion object {
        private const val PREFS = "app_server_provider_config"
        private const val KEY_ACTIVE = "active_profile"
        private const val KEY_LEGACY_ACTIVE = "selected_profile_id"
        private const val KEY_STREAM = "stream_enabled"
        private const val KEY_CUSTOM_PROFILES = "custom_profiles_json"
        private const val KEY_OVERRIDES = "profile_overrides_json"
        private const val SECRETS_FILE = "bothy-provider-secrets.json"
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        @Volatile internal var includeLocalOverridesByDefault: Boolean = true

        fun load(
            context: Context,
            overrideConfigText: String? = null,
            includeLocalOverrides: Boolean = includeLocalOverridesByDefault,
        ): ProviderConfig {
            val app = context.applicationContext ?: context
            val configText = overrideConfigText ?: BuildConfig.ENV_MODEL_PROVIDER_CONFIG
            val baseValues = if (includeLocalOverrides) buildConfigValues() else emptyMap()
            val values = parseSectionValues(configText) + baseValues + savedTtsValues(app)
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val secrets = readLegacyPrefSecrets(prefs) + readSecrets(app)
            val preset = parsePresets(configText, values, secrets)
            val custom = readCustomProfiles(app, secrets)
            val overrides = readOverrides(app)
            val merged = (preset.first + custom).map { applyOverride(it, overrides[it.id], secrets[it.id]) }
            val withOnDevice = BothyModels.withProfiles(app, merged)
            val activeId = prefs.getString(KEY_ACTIVE, null)?.takeIf { it.isNotBlank() }
                ?: prefs.getString(KEY_LEGACY_ACTIVE, null)?.takeIf { it.isNotBlank() }
                ?: values["AGENT_RUNTIME_DEFAULT_PROFILE"]?.takeIf { it.isNotBlank() }
                ?: preset.second
            val active = withOnDevice.firstOrNull { it.id == activeId } ?: withOnDevice.first()
            val stream = if (prefs.contains(KEY_STREAM)) prefs.getBoolean(KEY_STREAM, active.streamEnabled) else active.streamEnabled
            return ProviderConfig(app, withOnDevice, active, values, streamEnabled = stream)
        }

        fun selectProfile(context: Context, profileId: String? = null, model: String? = null) {
            val app = context.applicationContext ?: context
            val current = load(app)
            val targetId = profileId?.takeIf { it.isNotBlank() } ?: current.activeProfile.id
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ACTIVE, targetId).apply()
            if (!model.isNullOrBlank()) {
                val overrides = readOverrides(app).toMutableMap()
                val existing = overrides[targetId] ?: ProfileOverride()
                overrides[targetId] = existing.copy(model = model.trim())
                writeOverrides(app, overrides)
            }
            val updated = load(app)
            BothyModels.selected(updated.activeProfile)
        }

        fun setStream(context: Context, enabled: Boolean) {
            val app = context.applicationContext ?: context
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_STREAM, enabled).apply()
        }

        fun saveActive(
            context: Context,
            provider: ModelProvider,
            endpoint: ProviderEndpoint,
            baseUrl: String,
            model: String,
            apiKey: String,
        ) {
            val app = context.applicationContext ?: context
            val active = load(app).activeProfile
            val overrides = readOverrides(app).toMutableMap()
            overrides[active.id] = ProfileOverride(provider, endpoint, baseUrl.trim(), model.trim())
            writeOverrides(app, overrides)
            if (apiKey.isNotBlank()) writeSecret(app, active.id, apiKey.trim())
        }

        fun createProfile(
            context: Context,
            label: String,
            provider: ModelProvider,
            endpoint: ProviderEndpoint,
            baseUrl: String,
            model: String,
            apiKey: String,
        ): String {
            val app = context.applicationContext ?: context
            val baseId = label.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-').ifBlank { provider.wireName }
            val existingIds = load(app).profiles.mapTo(HashSet()) { it.id }
            var candidate = baseId
            var suffix = 2
            while (candidate in existingIds) {
                candidate = "$baseId-$suffix"
                suffix += 1
            }
            val custom = readCustomProfiles(app, emptyMap()).toMutableList()
            custom += ProviderProfile(
                id = candidate,
                label = label.ifBlank { candidate },
                provider = provider,
                model = model.trim(),
                baseUrl = baseUrl.trim(),
                endpoint = endpoint,
                userDefined = true,
            )
            writeCustomProfiles(app, custom)
            if (apiKey.isNotBlank()) writeSecret(app, candidate, apiKey.trim())
            selectProfile(app, candidate)
            return candidate
        }

        fun deleteProfile(context: Context, profileId: String) {
            val app = context.applicationContext ?: context
            val custom = readCustomProfiles(app, emptyMap()).filterNot { it.id == profileId }
            writeCustomProfiles(app, custom)
            removeSecret(app, profileId)
            val overrides = readOverrides(app).toMutableMap().apply { remove(profileId) }
            writeOverrides(app, overrides)
        }

        fun saveModels(context: Context, profileId: String, models: List<String>) {
            val app = context.applicationContext ?: context
            val overrides = readOverrides(app).toMutableMap()
            val existing = overrides[profileId] ?: ProfileOverride()
            overrides[profileId] = existing.copy(models = models.distinct())
            writeOverrides(app, overrides)
        }

        private fun parsePresets(
            configText: String,
            values: Map<String, String>,
            secrets: Map<String, String>,
        ): Pair<List<ProviderProfile>, String> {
            val raw = configText.trim()
            if (raw.isEmpty()) return defaultBlankTemplates(secrets) to "openai"
            val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                ?: return defaultBlankTemplates(secrets) to "openai"
            val defaultId = root["defaultProfile"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val list = (root["profiles"] as? JsonArray).orEmpty().mapNotNull { elem ->
                parsePresetItem(elem.jsonObject, values, secrets)
            }
            return (list.ifEmpty { defaultBlankTemplates(secrets) }) to defaultId
        }

        private fun parseSectionValues(configText: String): Map<String, String> {
            val raw = configText.trim()
            if (raw.isEmpty()) return emptyMap()
            val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyMap()
            val tts = root["tts"] as? JsonObject ?: return emptyMap()
            val keyMap = mapOf(
                "enabled" to "MIMO_TTS_ENABLED",
                "apiKey" to "MIMO_TTS_API_KEY",
                "api_key" to "MIMO_TTS_API_KEY",
                "baseUrl" to "MIMO_TTS_BASE_URL",
                "base_url" to "MIMO_TTS_BASE_URL",
                "model" to "MIMO_TTS_MODEL",
                "voice" to "MIMO_TTS_VOICE",
                "format" to "MIMO_TTS_FORMAT",
                "style" to "MIMO_TTS_STYLE",
                "optimizeTextPreview" to "MIMO_TTS_OPTIMIZE_TEXT_PREVIEW",
                "optimize_text_preview" to "MIMO_TTS_OPTIMIZE_TEXT_PREVIEW",
                "stream" to "MIMO_TTS_STREAM",
            )
            val out = LinkedHashMap<String, String>()
            tts.forEach { (k, v) ->
                val target = keyMap[k] ?: return@forEach
                val text = v.jsonPrimitive.contentOrNull?.trim().orEmpty()
                if (text.isNotEmpty()) out[target] = text
            }
            return out
        }

        private fun readLegacyPrefSecrets(prefs: android.content.SharedPreferences): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            prefs.all.forEach { (k, v) ->
                val s = (v as? String)?.trim().orEmpty()
                if (s.isNotEmpty() && k.startsWith("profile.") && k.endsWith(".api_key")) {
                    val prefId = k.removePrefix("profile.").removeSuffix(".api_key")
                    out[prefId] = s
                    out[prefId.replace('_', '-')] = s
                }
            }
            return out
        }

        private fun parsePresetItem(obj: JsonObject, values: Map<String, String>, secrets: Map<String, String>): ProviderProfile? {
            val id = obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return null
            val keyPrefix = "AGENT_RUNTIME_PROVIDER_PROFILE_${id.preferenceKey().uppercase()}_"
            val provider = ModelProvider.from(values["${keyPrefix}PROVIDER"] ?: obj["provider"]?.jsonPrimitive?.contentOrNull)
            val endpoint = ProviderEndpoint.from(values["${keyPrefix}ENDPOINT"] ?: obj["endpoint"]?.jsonPrimitive?.contentOrNull, provider)
            val apiKey = secrets[id]
                ?: values["${keyPrefix}API_KEY"]
                ?: obj["apiKey"]?.jsonPrimitive?.contentOrNull.orEmpty()
            return ProviderProfile(
                id = id,
                label = values["${keyPrefix}LABEL"] ?: obj["label"]?.jsonPrimitive?.contentOrNull ?: id,
                provider = provider,
                apiKey = apiKey,
                model = values["${keyPrefix}MODEL"] ?: obj["model"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                baseUrl = values["${keyPrefix}BASE_URL"] ?: obj["baseUrl"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                endpoint = endpoint,
                streamEnabled = values["${keyPrefix}STREAM"].toStreamOverride() ?: (obj["stream"]?.jsonPrimitive?.booleanOrNull ?: true),
                searchCapability = values["${keyPrefix}SEARCH_CAPABILITY"] ?: obj["searchCapability"]?.jsonPrimitive?.contentOrNull ?: "none",
            )
        }

        private fun defaultBlankTemplates(secrets: Map<String, String>): List<ProviderProfile> = listOf(
            ProviderProfile("openai", "OpenAI", ModelProvider.OPENAI, secrets["openai"].orEmpty(), "gpt-4o-mini", "https://api.openai.com/v1"),
            ProviderProfile("anthropic", "Anthropic", ModelProvider.ANTHROPIC, secrets["anthropic"].orEmpty(), "claude-sonnet-4-5", "https://api.anthropic.com", ProviderEndpoint.MESSAGES),
        )

        private fun applyOverride(base: ProviderProfile, over: ProfileOverride?, secret: String?): ProviderProfile = base.copy(
            provider = over?.provider ?: base.provider,
            endpoint = over?.endpoint ?: base.endpoint,
            baseUrl = over?.baseUrl?.takeIf { it.isNotBlank() } ?: base.baseUrl,
            model = over?.model?.takeIf { it.isNotBlank() } ?: base.model,
            apiKey = secret?.takeIf { it.isNotBlank() } ?: base.apiKey,
            models = over?.models?.takeIf { it.isNotEmpty() } ?: base.models,
        )

        private fun readCustomProfiles(app: Context, secrets: Map<String, String>): List<ProviderProfile> {
            val raw = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CUSTOM_PROFILES, null) ?: return emptyList()
            return runCatching { json.decodeFromString(ListSerializer(ProviderProfile.serializer()), raw) }
                .getOrDefault(emptyList())
                .map { it.copy(apiKey = secrets[it.id].orEmpty(), userDefined = true) }
        }

        private fun writeCustomProfiles(app: Context, profiles: List<ProviderProfile>) {
            val sanitized = profiles.map { it.copy(apiKey = "") }
            val encoded = json.encodeToString(ListSerializer(ProviderProfile.serializer()), sanitized)
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_CUSTOM_PROFILES, encoded).apply()
        }

        private fun readOverrides(app: Context): Map<String, ProfileOverride> {
            val raw = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_OVERRIDES, null) ?: return emptyMap()
            return runCatching { json.decodeFromString(MapSerializer(String.serializer(), ProfileOverride.serializer()), raw) }
                .getOrDefault(emptyMap())
        }

        private fun writeOverrides(app: Context, overrides: Map<String, ProfileOverride>) {
            val encoded = json.encodeToString(MapSerializer(String.serializer(), ProfileOverride.serializer()), overrides)
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_OVERRIDES, encoded).apply()
        }

        private fun readSecrets(app: Context): Map<String, String> {
            val file = File(app.noBackupFilesDir, SECRETS_FILE)
            if (!file.isFile) return emptyMap()
            return runCatching { json.decodeFromString(MapSerializer(String.serializer(), String.serializer()), file.readText()) }
                .onFailure { Log.w("ProviderConfig", "failed reading secrets: ${it.javaClass.simpleName}") }
                .getOrDefault(emptyMap())
        }

        private fun writeSecret(app: Context, id: String, secret: String) {
            val next = readSecrets(app).toMutableMap().apply { put(id, secret) }
            writeSecretsFile(app, next)
        }

        private fun removeSecret(app: Context, id: String) {
            val next = readSecrets(app).toMutableMap().apply { remove(id) }
            writeSecretsFile(app, next)
        }

        private fun writeSecretsFile(app: Context, secrets: Map<String, String>) {
            val dir = app.noBackupFilesDir.apply { mkdirs() }
            val target = File(dir, SECRETS_FILE)
            val tmp = File(dir, "$SECRETS_FILE.tmp")
            tmp.writeText(json.encodeToString(MapSerializer(String.serializer(), String.serializer()), secrets))
            if (!tmp.renameTo(target)) {
                target.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }
}

@Serializable
private data class ProfileOverride(
    val provider: ModelProvider? = null,
    val endpoint: ProviderEndpoint? = null,
    val baseUrl: String? = null,
    val model: String? = null,
    val models: List<String> = emptyList(),
)

/** Parses `local.properties` overrides embedded in [BuildConfig] for voice/TTS/image/model presets. */
internal fun buildConfigValues(): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    BuildConfig.ENV_MODEL_PROVIDER_LOCAL_OVERRIDES.lineSequence().forEach { raw ->
        val line = raw.trim()
        val eq = line.indexOf('=')
        if (eq > 0) {
            val key = line.substring(0, eq).trim()
            val value = line.substring(eq + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) out[key] = value
        }
    }
    listOf(
        "OPENAI_API_KEY" to BuildConfig.ENV_OPENAI_API_KEY,
        "OPENAI_MODEL" to BuildConfig.ENV_OPENAI_MODEL,
        "OPENAI_BASE_URL" to BuildConfig.ENV_OPENAI_BASE_URL,
        "ANTHROPIC_API_KEY" to BuildConfig.ENV_ANTHROPIC_API_KEY,
        "ANTHROPIC_MODEL" to BuildConfig.ENV_ANTHROPIC_MODEL,
        "ANTHROPIC_BASE_URL" to BuildConfig.ENV_ANTHROPIC_BASE_URL,
    ).forEach { (k, v) -> if (v.isNotBlank() && k !in out) out[k] = v }
    return out
}

internal fun String?.orDefault(fallback: String): String =
    this?.trim()?.takeIf { it.isNotEmpty() } ?: fallback

internal fun String?.toStreamOverride(): Boolean? = when (this?.trim()?.lowercase()) {
    "1", "true", "on", "yes" -> true
    "0", "false", "off", "no" -> false
    else -> null
}

internal fun String.preferenceKey(): String =
    lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')

internal fun isLoopbackUrl(url: String): Boolean {
    val host = runCatching { URI(url.trim()).host?.lowercase() }.getOrNull() ?: return false
    return host == "127.0.0.1" || host == "localhost" || host == "::1"
}

internal fun saveContextWindow(context: Context, editor: ProviderEditState, tokens: Long?) {
    val key = "${editor.profileId}:${editor.model}".preferenceKey()
    val prefs = (context.applicationContext ?: context).getSharedPreferences("bothy_context_windows", Context.MODE_PRIVATE)
    if (tokens == null || tokens <= 0L) prefs.edit().remove(key).apply()
    else prefs.edit().putLong(key, tokens).apply()
}

internal object SearchBackend {
    private const val PREFS = "app_server_search_backend"
    fun set(context: Context, profileId: String, useApi: Boolean) {
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(profileId, useApi).apply()
    }
    fun usesApi(context: Context, profileId: String): Boolean {
        val prefs = (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getBoolean(profileId, prefs.getBoolean(profileId.preferenceKey(), false))
    }
}

internal object FetchFallback {
    private const val PREFS = "app_server_fetch_fallback"
    fun set(context: Context, enabled: Boolean) {
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", enabled).apply()
    }
    fun enabled(context: Context): Boolean =
        (context.applicationContext ?: context).getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("enabled", true)
}

/** Projects `:agent-models`' built-in [ModelProviderCatalog] into protocol [ServiceView] entries. */
internal fun bothyServiceCatalog(): List<ServiceView> =
    ModelProviderCatalog.builtIn.map { spec ->
        val endpoints = spec.endpoints.map { ep ->
            val kind = when {
                ep.api.contains("anthropic", ignoreCase = true) -> ProviderEndpoint.MESSAGES
                ep.api.contains("responses", ignoreCase = true) -> ProviderEndpoint.RESPONSES
                else -> ProviderEndpoint.CHAT_COMPLETIONS
            }
            ServiceEndpointView(endpoint = kind, baseUrl = ep.baseUrl)
        }
        ServiceView(
            id = spec.id,
            label = spec.displayName,
            endpoints = endpoints,
            models = emptyList(),
            listsModels = true,
        )
    }

/** Parses inline `toolName(key="val")` text emitted by small on-device models into structured [ModelEvent.ToolCall]s. */
internal fun Flow<ModelEvent>.withTextToolCalls(knownToolNames: Set<String>): Flow<ModelEvent> = flow {
    val buffer = StringBuilder()
    var hadToolCall = false
    collect { event ->
        when (event) {
            is ModelEvent.TextDelta -> buffer.append(event.text)
            is ModelEvent.ToolCall -> {
                flushBufferedText(buffer, knownToolNames)?.let { emit(it) }
                hadToolCall = true
                emit(event)
            }
            is ModelEvent.Completed -> {
                val parsed = if (!hadToolCall) parseTextToolCall(buffer.toString().trim(), knownToolNames) else null
                if (parsed != null) {
                    emit(parsed)
                } else if (buffer.isNotEmpty()) {
                    emit(ModelEvent.TextDelta(buffer.toString()))
                }
                buffer.clear()
                emit(event)
            }
            else -> emit(event)
        }
    }
}

private fun flushBufferedText(buffer: StringBuilder, knownToolNames: Set<String>): ModelEvent? {
    if (buffer.isEmpty()) return null
    val raw = buffer.toString()
    buffer.clear()
    return parseTextToolCall(raw.trim(), knownToolNames) ?: ModelEvent.TextDelta(raw)
}

private fun parseTextToolCall(raw: String, knownToolNames: Set<String>): ModelEvent.ToolCall? {
    val match = TEXT_TOOL_CALL_RE.matchEntire(raw) ?: return null
    val name = match.groupValues[1]
    if (knownToolNames.isNotEmpty() && name !in knownToolNames) return null
    val argsBody = match.groupValues[2].trim()
    val fields = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>()
    TEXT_TOOL_ARG_RE.findAll(argsBody).forEach { arg ->
        fields[arg.groupValues[1]] = kotlinx.serialization.json.JsonPrimitive(arg.groupValues[2])
    }
    val jsonArgs = JsonObject(fields).toString()
    return ModelEvent.ToolCall("text-call-1", name, jsonArgs)
}

/** Converts hallucinated unknown `domain__tool` calls into `search_tools` queries when `search_tools` is mounted. */
internal fun Flow<ModelEvent>.withMadeUpCallsSearched(request: ModelRequest): Flow<ModelEvent> = flow {
    val known = request.tools.mapTo(HashSet()) { it.name }
    val canSearch = "search_tools" in known
    val lastUser = request.messages.lastOrNull { it.role == "user" }?.content.orEmpty().trim()
    collect { event ->
        if (canSearch && event is ModelEvent.ToolCall && event.name !in known && "__" in event.name) {
            val tokens = event.name.split(Regex("[^a-zA-Z0-9]+")).filter(String::isNotBlank).joinToString(" ")
            val query = listOf(lastUser, tokens).filter(String::isNotBlank).joinToString(" ")
            val args = JsonObject(mapOf("query" to kotlinx.serialization.json.JsonPrimitive(query))).toString()
            emit(ModelEvent.ToolCall(event.id, "search_tools", args))
        } else {
            emit(event)
        }
    }
}

private val TEXT_TOOL_CALL_RE = Regex("^([a-zA-Z_][a-zA-Z0-9_]*)\\(([\\s\\S]*)\\)$")
private val TEXT_TOOL_ARG_RE = Regex("([a-zA-Z_][a-zA-Z0-9_]*)\\s*=\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
