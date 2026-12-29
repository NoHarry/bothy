@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.models.ModelApi
import cc.noharry.agent.models.ModelProviderCatalog
import cc.noharry.agent.models.ModelProviderSpec
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.DesktopProviderItemDto
import cc.noharry.bothy.desktop.protocol.DesktopProvidersListResult
import cc.noharry.bothy.desktop.protocol.DesktopMcpHttpConfig
import cc.noharry.bothy.desktop.protocol.DesktopMcpStdioConfig
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Loads and bridges `~/.bothy/config.json` (OpenCode `provider.<id>.options`, `mcp`, `{env:VAR}`,
 * DeepSeek, Ollama local/cloud, and legacy flat keys) into [DesktopHostConfig] and `AppServer`'s config store.
 */
object DesktopConfigLoader {
    private val prettyJson = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val envPlaceholder = Regex("""\{env:([A-Za-z_][A-Za-z0-9_]*)\}""")
    private val exactEnvPlaceholder = Regex("""^\{env:([A-Za-z_][A-Za-z0-9_]*)\}$""")

    fun userHome(
        envLookup: (String) -> String? = { System.getenv(it) },
        defaultHomeDir: Path = Path.of(System.getProperty("user.home", ".")),
    ): Path = envLookup("HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: defaultHomeDir

    fun bothyHome(
        envLookup: (String) -> String? = { System.getenv(it) },
        defaultHomeDir: Path = Path.of(System.getProperty("user.home", ".")),
    ): Path = envLookup("BOTHY_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        ?: userHome(envLookup, defaultHomeDir).resolve(".bothy")

    fun defaultConfigPath(
        envLookup: (String) -> String? = { System.getenv(it) },
        defaultHomeDir: Path = Path.of(System.getProperty("user.home", ".")),
    ): Path = envLookup("BOTHY_CONFIG")?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: bothyHome(envLookup, defaultHomeDir).resolve("config.json")

    fun defaultStorageDir(
        workspaceDir: Path,
        envLookup: (String) -> String? = { System.getenv(it) },
        defaultHomeDir: Path = Path.of(System.getProperty("user.home", ".")),
    ): Path {
        val base = bothyHome(envLookup, defaultHomeDir).resolve("data").resolve("workspaces")
        val canonical = runCatching { workspaceDir.toRealPath() }.getOrElse { workspaceDir.toAbsolutePath().normalize() }
        val rawName = canonical.fileName?.toString().orEmpty().replace(Regex("[^A-Za-z0-9._-]"), "_").take(24).ifBlank { "ws" }
        return base.resolve("$rawName-${sha256Hex(canonical.toString()).take(12)}")
    }

    fun load(
        overrides: DesktopConfigOverrides = DesktopConfigOverrides(),
        envLookup: (String) -> String? = { System.getenv(it) },
        defaultHomeDir: Path = Path.of(System.getProperty("user.home", ".")),
    ): DesktopHostConfig {
        val configFile = overrides.configFile ?: defaultConfigPath(envLookup, defaultHomeDir)
        val fileObj = readOptionalObject(configFile)
        val workspaceDir = overrides.workspaceDir ?: fileObj.optStr("workspaceDir")?.let { Path.of(it) } ?: Path.of(".").toAbsolutePath().normalize()
        val storageDir = overrides.storageDir ?: fileObj.optStr("storageDir")?.let { Path.of(it) } ?: defaultStorageDir(workspaceDir, envLookup, defaultHomeDir)
        val providers = parseProviders(fileObj)
        val model = resolveModelConfig(fileObj, providers, overrides, envLookup)
        val (mcpHttp, mcpStdio) = parseMcpServers(fileObj, envLookup)
        val approval = DesktopPolicyParsers.parseApprovalMode(overrides.approvalPolicy ?: fileObj.optStr("approvalMode") ?: fileObj.optStr("approvalPolicy"))
        val sandbox = DesktopPolicyParsers.parseSandboxMode(overrides.sandboxMode ?: envLookup("BOTHY_SANDBOX") ?: fileObj.optStr("sandboxMode") ?: fileObj.optStr("sandbox"))
        val mSpec = providers[canonicalProviderKey(model.protocol)]?.models?.get(model.model)
        val explicitContextWindow = overrides.contextWindowTokens ?: fileObj.optLong("contextWindowTokens")
        val budget = DesktopBudgetConfig(
            maxModelRounds = overrides.maxModelRounds ?: fileObj.optInt("maxModelRounds"),
            maxToolCallsPerTurn = overrides.maxToolCallsPerTurn ?: fileObj.optInt("maxToolCallsPerTurn"),
            maxWallClockMillis = overrides.maxWallClockMillis ?: fileObj.optLong("maxWallClockMillis"),
            contextWindowTokens = DesktopContextWindowCatalog.resolve(
                model.protocol, model.model, explicitContextWindow, mSpec?.contextLimit,
            ),
            compactionThresholdRatio = fileObj["compactionThresholdRatio"]?.jsonPrimitive?.doubleOrNull ?: 0.8,
            explicitContextWindowTokens = explicitContextWindow,
            codingSoftBudgetTokens = fileObj.optLong("codingSoftBudgetTokens"),
        )
        val strictVerification = DesktopPolicyParsers.parseOptionalBooleanFlag(
            envLookup("BOTHY_STRICT_VERIFICATION"), "BOTHY_STRICT_VERIFICATION",
        ) ?: fileObj.optStrictBool("strictVerification")
        val planMode = overrides.planMode ?: DesktopPolicyParsers.parseOptionalBooleanFlag(
            envLookup("BOTHY_PLAN_MODE"), "BOTHY_PLAN_MODE",
        ) ?: fileObj.optStrictBool("planMode") ?: false
        return DesktopHostConfig(
            workspaceDir = workspaceDir, storageDir = storageDir,
            model = model.copy(maxOutputTokens = model.maxOutputTokens ?: mSpec?.outputLimit),
            budget = budget, approvalMode = approval, sandboxMode = sandbox,
            systemPrompt = fileObj.optStr("systemPrompt"), runContext = fileObj.optStr("runContext"),
            enableShellTools = overrides.enableShellTools ?: fileObj.optStrictBool("shellEnabled") ?: fileObj.optStrictBool("enableShellTools") ?: true,
            enablePatchTool = overrides.enablePatchTool ?: fileObj.optStrictBool("fileEditEnabled") ?: fileObj.optStrictBool("enablePatchTool") ?: true,
            enableAskUserTool = fileObj.optStrictBool("enableAskUserTool") ?: !overrides.headless,
            enableSwarmTools = fileObj.optStrictBool("enableSwarmTools") ?: !overrides.headless,
            enableSubagentTools = fileObj.optStrictBool("enableSubagentTools") ?: true,
            mcpHttpServers = mcpHttp, mcpStdioServers = mcpStdio,
            allowedParentEnvKeys = parseStringSet(fileObj["allowedParentEnvKeys"]),
            headless = false, configFile = configFile, providers = providers,
            strictVerification = strictVerification, planMode = planMode,
        )
    }

    internal fun encodeForProfileConfigStore(
        configFile: Path,
        baseConfig: DesktopHostConfig,
        overrides: DesktopConfigOverrides,
        envLookup: (String) -> String?,
    ): ByteArray? {
        if (!Files.isRegularFile(configFile)) return null
        val reloaded = load(overrides.copy(configFile = configFile, workspaceDir = baseConfig.workspaceDir, storageDir = baseConfig.storageDir), envLookup)
        val wire = resolveEffectiveWire(reloaded.model.protocol, reloaded.model.api)
        val baseUrl = resolveEffectiveBaseUrl(reloaded.model.protocol, wire, reloaded.model.baseUrl)
        val rawObj = readOptionalObject(configFile)
        val obj = buildJsonObject {
            rawObj.forEach { (k, v) -> if (k !in PROFILE_OWNED_KEYS) put(k, v) }
            put("activeProviderId", canonicalProviderKey(reloaded.model.protocol))
            put("baseUrl", baseUrl); put("wire", wire); put("model", reloaded.model.model)
            reloaded.model.explicitApiKey?.takeIf { it.isNotBlank() }?.let { put("apiKey", it) }
            putJsonObject("headers") { reloaded.model.headers.forEach { (k, v) -> put(k, v) } }
            put("approvalMode", reloaded.approvalMode.name); put("sandboxMode", reloaded.sandboxMode.name)
            put("shellEnabled", reloaded.enableShellTools); put("fileEditEnabled", reloaded.enablePatchTool)
            put("reasoningEffort", reloaded.model.reasoningEffort?.let(::JsonPrimitive) ?: JsonNull)
            put("planMode", reloaded.planMode)
            putJsonObject("providers") {
                reloaded.providers.forEach { (pid, spec) ->
                    val pWire = resolveEffectiveWire(spec.id, spec.api)
                    val pUrl = resolveEffectiveBaseUrl(spec.id, pWire, spec.baseUrl)
                    val pKey = resolveApiKey(spec.id, spec, pUrl, null, envLookup).first
                    putJsonObject(pid) {
                        put("baseUrl", pUrl); put("wire", pWire)
                        put("model", spec.models.keys.firstOrNull() ?: defaultModelFor(spec.id))
                        pKey?.takeIf { it.isNotBlank() }?.let { put("apiKey", it) }
                        putJsonObject("headers") { spec.headers.forEach { (hk, hv) -> put(hk, hv) } }
                    }
                }
            }
        }
        return obj.toString().toByteArray(StandardCharsets.UTF_8)
    }

    internal fun listConfiguredProviders(
        configFile: Path,
        activeConfig: ConfigSnapshotDto?,
        envLookup: (String) -> String?,
    ): DesktopProvidersListResult {
        val fileObj = runCatching { readOptionalObject(configFile) }.getOrDefault(JsonObject(emptyMap()))
        val parsed = runCatching { parseProviders(fileObj) }.getOrDefault(emptyMap())
        val activeKey = activeConfig?.providerId?.takeIf { it.isNotBlank() }?.let(::canonicalProviderKey)
            ?: fileObj.optStr("model")?.let(::splitModelSpec)?.first?.let(::canonicalProviderKey)
            ?: parsed.keys.firstOrNull().orEmpty()
        val items = LinkedHashMap<String, DesktopProviderItemDto>()
        parsed.values.forEach { spec ->
            val key = canonicalProviderKey(spec.id)
            items[key] = toDesktopProviderDto(spec, key == activeKey, activeConfig, envLookup)
        }
        if (activeConfig != null && activeConfig.providerId.isNotBlank()) {
            val k = canonicalProviderKey(activeConfig.providerId)
            items.putIfAbsent(k, activeConfigToProviderDto(activeConfig))
        }
        return DesktopProvidersListResult(activeProviderId = activeKey, providers = items.values.toList())
    }

    private fun toDesktopProviderDto(
        spec: ConfiguredProviderSpec,
        isActive: Boolean,
        activeConfig: ConfigSnapshotDto?,
        envLookup: (String) -> String?,
    ): DesktopProviderItemDto {
        val wire = resolveEffectiveWire(spec.id, spec.api)
        val baseUrl = resolveEffectiveBaseUrl(spec.id, wire, spec.baseUrl)
        val hasKey = resolveApiKey(spec.id, spec, baseUrl, null, envLookup).first?.isNotBlank() == true
        val defaultModel = spec.models.keys.firstOrNull() ?: defaultModelFor(spec.id)
        val effectiveBaseUrl = if (isActive && !activeConfig?.baseUrl.isNullOrBlank()) activeConfig.baseUrl else baseUrl
        return DesktopProviderItemDto(
            id = spec.id,
            label = displayProviderLabel(spec.id, spec.name, effectiveBaseUrl),
            wire = if (isActive && !activeConfig?.wire.isNullOrBlank()) activeConfig.wire else wire,
            baseUrl = effectiveBaseUrl,
            model = if (isActive && !activeConfig?.model.isNullOrBlank()) activeConfig.model else defaultModel,
            models = spec.models.keys.toList(),
            hasApiKey = if (isActive && activeConfig != null) activeConfig.hasApiKey else hasKey,
            active = isActive,
        )
    }

    private fun activeConfigToProviderDto(activeConfig: ConfigSnapshotDto): DesktopProviderItemDto = DesktopProviderItemDto(
        id = activeConfig.providerId,
        label = displayProviderLabel(activeConfig.providerId, null, activeConfig.baseUrl),
        wire = activeConfig.wire,
        baseUrl = activeConfig.baseUrl,
        model = activeConfig.model,
        models = listOfNotNull(activeConfig.model.takeIf { it.isNotBlank() }),
        hasApiKey = activeConfig.hasApiKey,
        active = true,
    )

    internal fun deleteProviderFromConfig(configFile: Path, providerId: String): Pair<Boolean, String?> {
        val targetKey = canonicalProviderKey(providerId)
        if (targetKey.isEmpty() || !Files.isRegularFile(configFile)) return false to null
        val existing = readOptionalObject(configFile)
        val existingProviders = (existing["provider"] as? JsonObject).orEmpty()
        val matchedKeys = existingProviders.keys.filter { canonicalProviderKey(it) == targetKey }
        if (matchedKeys.isEmpty()) return false to existing.optStr("model")?.let(::splitModelSpec)?.first
        val remaining = buildJsonObject {
            existingProviders.forEach { (k, v) -> if (canonicalProviderKey(k) != targetKey) put(k, v) }
        }
        val currentModelSplit = existing.optStr("model")?.let(::splitModelSpec)
        val wasActive = currentModelSplit != null && canonicalProviderKey(currentModelSplit.first) == targetKey
        val nextActiveId = if (wasActive) remaining.keys.firstOrNull() else currentModelSplit?.first
        val merged = buildJsonObject {
            existing.forEach { (k, v) ->
                if (k == "provider" || (wasActive && k == "model")) return@forEach
                put(k, v)
            }
            if (wasActive && nextActiveId != null) {
                val nextSpec = parseProviders(buildJsonObject { put("provider", remaining) })[canonicalProviderKey(nextActiveId)]
                val nextModel = nextSpec?.models?.keys?.firstOrNull() ?: defaultModelFor(nextActiveId)
                put("model", "$nextActiveId/$nextModel")
            }
            if (remaining.isNotEmpty()) put("provider", remaining)
        }
        writeAtomicConfig(configFile, prettyJson.encodeToString(JsonObject.serializer(), merged) + "\n")
        return true to nextActiveId
    }

    internal fun writeMergedFromProfileConfigStore(
        configFile: Path,
        encodedBytes: ByteArray,
        policy: DesktopConfigMergePolicy = DesktopConfigMergePolicy(),
    ) {
        val snap = Json.parseToJsonElement(encodedBytes.decodeToString()).jsonObject
        val existing = if (Files.isRegularFile(configFile)) readOptionalObject(configFile) else JsonObject(emptyMap())
        val activeId = snap.optStr("activeProviderId") ?: "openai"
        val activeModel = snap.optStr("model") ?: defaultModelFor(activeId)
        val existingProviders = (existing["provider"] as? JsonObject).orEmpty()
        val snapProviders = (snap["providers"] as? JsonObject).orEmpty()
        val diskHasMock = existingProviders.keys.any { canonicalProviderKey(it) == "mock" } ||
            existing.optStr("model")?.let(::splitModelSpec)?.first?.let(::canonicalProviderKey) == "mock"
        val suppressMock = policy.skipSyntheticMockProvider && canonicalProviderKey(activeId) == "mock" && !diskHasMock
        val preserveEndpoint = policy.preserveDiskEndpoint || suppressMock
        val mergedProviders = buildMergedProviders(existingProviders, snapProviders, snap, activeId, preserveEndpoint, policy, diskHasMock)
        val merged = buildMergedTopConfig(existing, snap, activeId, activeModel, preserveEndpoint, policy, mergedProviders)
        writeAtomicConfig(configFile, prettyJson.encodeToString(JsonObject.serializer(), merged) + "\n")
    }

    private fun buildMergedProviders(
        existingProviders: Map<String, JsonElement>,
        snapProviders: Map<String, JsonElement>,
        snap: JsonObject,
        activeId: String,
        preserveEndpoint: Boolean,
        policy: DesktopConfigMergePolicy,
        diskHasMock: Boolean,
    ): JsonObject = buildJsonObject {
        existingProviders.forEach { (k, v) -> put(k, v) }
        snapProviders.forEach { (pid, el) ->
            val isSyntheticMock = policy.skipSyntheticMockProvider && canonicalProviderKey(pid) == "mock" && !diskHasMock
            val unchangedUnderPreserve = preserveEndpoint && policy.changedProviderIds != null && pid !in policy.changedProviderIds
            if (!isSyntheticMock && !unchangedUnderPreserve) {
                (el as? JsonObject)?.let { put(pid, mergeOpenCodeProvider(existingProviders[pid] as? JsonObject, it)) }
            }
        }
        if (!preserveEndpoint && snap.optStr("baseUrl") != null) {
            put(activeId, mergeOpenCodeProvider(existingProviders[activeId] as? JsonObject, snap))
        }
    }

    private fun buildMergedTopConfig(
        existing: JsonObject,
        snap: JsonObject,
        activeId: String,
        activeModel: String,
        preserveEndpoint: Boolean,
        policy: DesktopConfigMergePolicy,
        mergedProviders: JsonObject,
    ): JsonObject = buildJsonObject {
        existing.forEach { (k, v) -> if (k !in MERGED_TOP_KEYS) put(k, v) }
        if (preserveEndpoint) existing["model"]?.let { put("model", it) } else put("model", "$activeId/$activeModel")
        putOrPreserve(this, "approvalMode", existing, policy.preserveDiskApproval) { snap.optStr("approvalMode")?.let(::JsonPrimitive) }
        putOrPreserve(this, "sandboxMode", existing, policy.preserveDiskSandbox) { snap.optStr("sandboxMode")?.let(::JsonPrimitive) }
        putOrPreserve(this, "shellEnabled", existing, policy.preserveDiskShell) { snap["shellEnabled"]?.jsonPrimitive?.booleanOrNull?.let(::JsonPrimitive) }
        putOrPreserve(this, "fileEditEnabled", existing, policy.preserveDiskPatch) { snap["fileEditEnabled"]?.jsonPrimitive?.booleanOrNull?.let(::JsonPrimitive) }
        putOrPreserve(this, "reasoningEffort", existing, policy.preserveDiskReasoning) { snap.optStr("reasoningEffort")?.let(::JsonPrimitive) }
        putOrPreserve(this, "planMode", existing, policy.preserveDiskPlanMode) {
            if (snap["planMode"]?.jsonPrimitive?.booleanOrNull == true) JsonPrimitive(true) else null
        }
        if (mergedProviders.isNotEmpty()) put("provider", mergedProviders)
    }

    private fun putOrPreserve(
        builder: kotlinx.serialization.json.JsonObjectBuilder,
        key: String,
        existing: JsonObject,
        preserveDisk: Boolean,
        nextValue: () -> JsonElement?,
    ) {
        val chosen = if (preserveDisk) existing[key] else nextValue()
        if (chosen != null) builder.put(key, chosen)
    }

    internal fun readOptionalObject(path: Path): JsonObject {
        if (!Files.isRegularFile(path)) return JsonObject(emptyMap())
        val raw = readTextStripBom(path)
        if (raw.isBlank()) return JsonObject(emptyMap())
        return Json.parseToJsonElement(raw) as? JsonObject ?: throw IllegalArgumentException("Config '$path' must be a JSON object.")
    }

    internal fun readTextStripBom(path: Path): String {
        val b = Files.readAllBytes(path)
        val text = when {
            b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte() -> String(b, 3, b.size - 3, StandardCharsets.UTF_8)
            b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte() -> String(b, 2, b.size - 2, StandardCharsets.UTF_16LE)
            b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte() -> String(b, 2, b.size - 2, StandardCharsets.UTF_16BE)
            else -> String(b, StandardCharsets.UTF_8)
        }
        return text.removePrefix("\uFEFF")
    }

    internal fun canonicalProviderKey(id: String): String = id.trim().lowercase(Locale.ROOT)
    internal fun findBuiltInProvider(key: String): ModelProviderSpec? = ModelProviderCatalog.builtIn.firstOrNull { it.id == key }

    internal fun resolveEffectiveWire(providerId: String, explicitApi: String?): String {
        explicitApi?.takeIf { it.isNotBlank() }?.let { return normalizeApiAlias(it) }
        return when (val key = canonicalProviderKey(providerId)) {
            "mock" -> "mock"; "ollama_anthropic", "anthropic" -> ModelApi.ANTHROPIC_MESSAGES
            "ollama_responses" -> ModelApi.OPENAI_RESPONSES; "google", "gemini" -> ModelApi.GOOGLE_GENERATIVE_AI
            else -> findBuiltInProvider(key)?.defaultApi ?: ModelApi.OPENAI_COMPLETIONS
        }
    }

    internal fun resolveEffectiveBaseUrl(providerId: String, wire: String, explicitBaseUrl: String?): String {
        explicitBaseUrl?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return when (val key = canonicalProviderKey(providerId)) {
            "mock" -> "http://127.0.0.1/mock"; "ollama_anthropic", "ollama_responses" -> "https://ollama.com/v1"
            "deepseek" -> "https://api.deepseek.com/v1"; "anthropic" -> "https://api.anthropic.com/v1"
            "openai" -> "https://api.openai.com/v1"; "ollama" -> "http://127.0.0.1:11434/v1"
            else -> findBuiltInProvider(key)?.let { s -> s.endpoints.firstOrNull { it.api == wire }?.baseUrl ?: s.endpoints.firstOrNull()?.baseUrl } ?: "http://127.0.0.1:8080/v1"
        }
    }

    internal fun defaultModelFor(providerId: String): String = when (canonicalProviderKey(providerId)) {
        "mock" -> "default"; "deepseek" -> "deepseek-chat"; "anthropic" -> "claude-sonnet-5-5"
        "google", "gemini" -> "gemini-2.5-pro"; "ollama", "ollama_anthropic", "ollama_responses" -> "deepseek-v4.1-flash"
        else -> "gpt-5"
    }

    private fun resolveModelConfig(
        fileObj: JsonObject,
        providers: Map<String, ConfiguredProviderSpec>,
        overrides: DesktopConfigOverrides,
        envLookup: (String) -> String?,
    ): DesktopModelConfig {
        val rawModel = overrides.model ?: fileObj.optStr("model")
        val split = rawModel?.let(::splitModelSpec)
        val explicitProto = overrides.protocol ?: fileObj.optStr("activeProviderId") ?: fileObj.optStr("protocol")
        val protocol = when {
            overrides.protocol != null -> overrides.protocol!!
            split != null -> split.first
            explicitProto != null -> explicitProto
            providers.isNotEmpty() -> providers.values.first().id
            else -> "openai"
        }
        val pSpec = providers[canonicalProviderKey(protocol)]
        val modelId = when {
            split != null && (overrides.protocol == null || canonicalProviderKey(overrides.protocol!!) == canonicalProviderKey(split.first)) -> split.second
            rawModel != null -> rawModel
            pSpec?.models?.isNotEmpty() == true -> pSpec.models.keys.first()
            else -> defaultModelFor(protocol)
        }
        val wire = resolveEffectiveWire(protocol, pSpec?.api)
        val storedOrDefaultUrl = pSpec?.baseUrl ?: fileObj.optStr("baseUrl") ?: resolveEffectiveBaseUrl(protocol, wire, null)
        val baseUrl = overrides.baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: storedOrDefaultUrl
        val endpointOverridden = !overrides.baseUrl.isNullOrBlank() && normalizeUrl(baseUrl) != normalizeUrl(storedOrDefaultUrl)
        val specForCreds = if (endpointOverridden) null else pSpec
        val explicitEnv = if (endpointOverridden) overrides.apiKeyEnv else (overrides.apiKeyEnv ?: fileObj.optStr("apiKeyEnv"))
        val (resolvedKey, resolvedEnv) = resolveApiKey(protocol, specForCreds, baseUrl, explicitEnv, envLookup, cliEnvOverride = !overrides.apiKeyEnv.isNullOrBlank())
        return DesktopModelConfig(
            protocol = protocol, model = modelId, api = wire, baseUrl = baseUrl,
            apiKeyEnv = resolvedEnv, explicitApiKey = resolvedKey,
            headers = if (endpointOverridden) emptyMap() else pSpec?.headers.orEmpty(),
            stream = fileObj.optStrictBool("stream") ?: true,
            maxOutputTokens = fileObj.optInt("maxOutputTokens"),
            reasoningEffort = DesktopPolicyParsers.normalizeReasoningEffort(overrides.reasoningEffort ?: fileObj.optStr("reasoningEffort")),
        )
    }

    private fun resolveApiKey(
        providerId: String, spec: ConfiguredProviderSpec?, baseUrl: String, explicitEnv: String?, envLookup: (String) -> String?, cliEnvOverride: Boolean = false,
    ): Pair<String?, String?> {
        if (!explicitEnv.isNullOrBlank()) {
            return if (cliEnvOverride) envLookup(explicitEnv)?.takeIf { it.isNotBlank() } to explicitEnv
            else "{env:$explicitEnv}" to explicitEnv
        }
        spec?.apiKeyRaw?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val envName = exactEnvPlaceholder.matchEntire(raw)?.groupValues?.get(1)
            return raw to envName
        }
        val key = canonicalProviderKey(providerId)
        if (key == "mock" || (key == "ollama" && isLoopbackUrl(baseUrl)) || !isOfficialUrlFor(key, baseUrl)) return null to null
        val envCandidates = if (key in setOf("ollama", "ollama_anthropic", "ollama_responses")) listOf("OLLAMA_API_KEY") else findBuiltInProvider(key)?.envVars.orEmpty()
        for (envName in envCandidates) envLookup(envName)?.takeIf { it.isNotBlank() }?.let { return "{env:$envName}" to envName }
        return null to envCandidates.firstOrNull()
    }

    internal fun isOfficialUrlFor(providerKey: String, baseUrl: String): Boolean {
        val norm = normalizeUrl(baseUrl)
        if (providerKey == "deepseek" && (norm == "https://api.deepseek.com" || norm == "https://api.deepseek.com/v1")) return true
        if (providerKey in setOf("ollama", "ollama_anthropic", "ollama_responses") && (norm == "https://ollama.com/v1" || norm == "https://ollama.com")) return true
        return findBuiltInProvider(providerKey)?.endpoints?.any { normalizeUrl(it.baseUrl) == norm } == true
    }

    private fun parseProviders(fileObj: JsonObject): Map<String, ConfiguredProviderSpec> {
        val pObj = (fileObj["provider"] as? JsonObject) ?: (fileObj["providers"] as? JsonObject) ?: return emptyMap()
        val out = LinkedHashMap<String, ConfiguredProviderSpec>()
        for ((rawId, el) in pObj) {
            val id = rawId.trim().takeIf { it.isNotEmpty() } ?: continue
            val o = el as? JsonObject ?: throw IllegalArgumentException("provider.$id must be a JSON object.")
            val opts = (o["options"] as? JsonObject) ?: JsonObject(emptyMap())
            val api = (o.optStr("api") ?: opts.optStr("api") ?: o.optStr("wire") ?: o.optStr("npm")?.let(::mapNpmToApi))?.let(::normalizeApiAlias)
            val baseUrl = opts.optStr("baseURL") ?: opts.optStr("baseUrl") ?: o.optStr("baseURL") ?: o.optStr("baseUrl")
            val models = (o["models"] as? JsonObject)?.mapNotNull { (mid, v) ->
                val mo = v as? JsonObject ?: return@mapNotNull null
                val limit = mo["limit"] as? JsonObject
                mid to ConfiguredModelSpec(mid, mo.optStr("name") ?: mid, limit?.optLong("context"), limit?.optInt("output"))
            }?.toMap(LinkedHashMap()).orEmpty()
            out[canonicalProviderKey(id)] = ConfiguredProviderSpec(
                id, o.optStr("name"), api, baseUrl, opts.optStr("apiKey") ?: o.optStr("apiKey"), parseStringMap(opts["headers"] ?: o["headers"]), models,
            )
        }
        return out
    }

    private fun parseMcpServers(fileObj: JsonObject, envLookup: (String) -> String?): Pair<List<DesktopMcpHttpConfig>, List<DesktopMcpStdioConfig>> {
        val mcpObj = (fileObj["mcp"] as? JsonObject) ?: (fileObj["mcpServers"] as? JsonObject) ?: return emptyList<DesktopMcpHttpConfig>() to emptyList()
        val http = mutableListOf<DesktopMcpHttpConfig>(); val stdio = mutableListOf<DesktopMcpStdioConfig>()
        for ((id, el) in mcpObj) {
            val m = el as? JsonObject ?: throw IllegalArgumentException("mcp.$id must be a JSON object.")
            if (m.optStrictBool("enabled") == false) continue
            val type = m.optStr("type")?.lowercase(); val url = m.optStr("url"); val cmdEl = m["command"]
            val required = m.optStrictBool("required") ?: false; val autoApprove = m.optStrictBool("trustedAutoApprove") ?: false
            val transport = m.optStr("transport")?.lowercase() ?: if (type == "sse") "sse" else null
            when {
                type == "remote" || type == "http" || type == "sse" || (type == null && url != null) -> {
                    val u = interpolateEnv(requireNotNull(url) { "mcp.$id requires 'url'." }, envLookup)
                    val hdrs = parseStringMap(m["headers"]).mapValues { (_, v) -> interpolateEnv(v, envLookup) }
                    http += DesktopMcpHttpConfig(id, u, hdrs, transport = transport, required = required, trustedAutoApprove = autoApprove)
                }
                type == "local" || type == "stdio" || (type == null && cmdEl != null) -> {
                    val cmd = parseMcpCommand(id, cmdEl, m["args"] as? JsonArray)
                    val envMap = parseStringMap(m["environment"] ?: m["env"]).mapValues { (_, v) -> interpolateEnv(v, envLookup) }
                    stdio += DesktopMcpStdioConfig(id, cmd, m.optStr("workingDir")?.let { Path.of(it) }, envMap, required = required, trustedAutoApprove = autoApprove)
                }
                else -> throw IllegalArgumentException("mcp.$id must specify 'remote' or 'local'.")
            }
        }
        return http to stdio
    }

    private fun parseMcpCommand(id: String, cmdEl: JsonElement?, argsArr: JsonArray?): List<String> {
        val base = when (cmdEl) {
            is JsonArray -> cmdEl.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: throw IllegalArgumentException("mcp.$id command must be strings.") }
            is JsonPrimitive -> if (cmdEl.isString && cmdEl.content.isNotBlank()) listOf(cmdEl.content) else throw IllegalArgumentException("mcp.$id command must be non-empty string.")
            else -> throw IllegalArgumentException("mcp.$id requires 'command'.")
        }
        val extra = argsArr?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: throw IllegalArgumentException("mcp.$id args must be strings.") }.orEmpty()
        return (base + extra).also { require(it.isNotEmpty()) { "mcp.$id command must not be empty." } }
    }

    private fun mergeOpenCodeProvider(prev: JsonObject?, next: JsonObject): JsonObject {
        val prevOptsObj = prev?.get("options") as? JsonObject
        val prevOpts = prevOptsObj.orEmpty()
        val prevKey = (prevOpts["apiKey"] as? JsonPrimitive)?.contentOrNull
        val prevUrl = prevOptsObj?.optStr("baseURL") ?: prevOptsObj?.optStr("baseUrl") ?: prev?.optStr("baseURL") ?: prev?.optStr("baseUrl")
        val nextUrl = next.optStr("baseUrl")
        val sameEndpoint = prevUrl != null && nextUrl != null && normalizeUrl(prevUrl) == normalizeUrl(nextUrl)
        val keepPrevEnv = prevKey != null && exactEnvPlaceholder.matches(prevKey) && next.optStr("apiKey") != null
        val effectiveKey = when {
            keepPrevEnv -> prevKey
            next.optStr("apiKey") != null -> next.optStr("apiKey")
            sameEndpoint && !prevKey.isNullOrBlank() -> prevKey
            else -> null
        }
        return buildJsonObject {
            prev?.forEach { (k, v) -> if (k !in setOf("api", "options")) put(k, v) }
            next.optStr("wire")?.let { put("api", it) }
            putJsonObject("options") {
                prevOpts.forEach { (k, v) -> if (k !in setOf("baseURL", "baseUrl", "apiKey", "headers")) put(k, v) }
                nextUrl?.let { put("baseURL", it) }
                effectiveKey?.let { put("apiKey", it) }
                (next["headers"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { put("headers", it) }
            }
        }
    }

    private fun writeAtomicConfig(path: Path, content: String) {
        path.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        val tmp = path.resolveSibling(".tmp-${path.fileName}-${ProcessHandle.current().pid()}")
        Files.writeString(tmp, content, StandardCharsets.UTF_8)
        runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")) }
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun splitModelSpec(raw: String): Pair<String, String>? {
        val t = raw.trim(); val slash = t.indexOf('/')
        if (slash <= 0 || slash == t.lastIndex) return null
        val p = t.substring(0, slash).trim(); val m = t.substring(slash + 1).trim()
        return if (p.isNotEmpty() && m.isNotEmpty()) p to m else null
    }

    private fun mapNpmToApi(npm: String): String = when {
        "anthropic" in npm.lowercase() -> ModelApi.ANTHROPIC_MESSAGES
        "google" in npm.lowercase() -> ModelApi.GOOGLE_GENERATIVE_AI
        "responses" in npm.lowercase() -> ModelApi.OPENAI_RESPONSES
        else -> ModelApi.OPENAI_COMPLETIONS
    }

    private fun normalizeApiAlias(raw: String): String = when (raw.trim().lowercase()) {
        "mock" -> "mock"
        "chat_completions", "openai-completions", "openai_completions" -> ModelApi.OPENAI_COMPLETIONS
        "responses", "openai-responses", "openai_responses" -> ModelApi.OPENAI_RESPONSES
        "messages", "anthropic-messages", "anthropic_messages" -> ModelApi.ANTHROPIC_MESSAGES
        else -> ModelApi.normalize(raw)
    }

    private fun interpolateEnv(raw: String, envLookup: (String) -> String?): String = envPlaceholder.replace(raw) { envLookup(it.groupValues[1]).orEmpty() }
    private fun isLoopbackUrl(url: String): Boolean = runCatching { URI(url).host?.lowercase() }.getOrNull() in setOf("localhost", "127.0.0.1", "::1", "[::1]")
    private fun normalizeUrl(url: String): String = url.trim().trimEnd('/').lowercase(Locale.ROOT)
    private fun sha256Hex(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun parseStringMap(el: JsonElement?): Map<String, String> = (el as? JsonObject)?.mapValues { (_, v) -> v.jsonPrimitive.content }.orEmpty()
    private fun parseStringSet(el: JsonElement?): Set<String> = (el as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
    private fun JsonObject.optStr(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    private fun JsonObject.optInt(k: String): Int? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    private fun JsonObject.optLong(k: String): Long? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    private fun JsonObject.optStrictBool(k: String): Boolean? {
        val prim = this[k] as? JsonPrimitive ?: return if (this[k] == null) null else throw IllegalArgumentException("Field '$k' must be boolean.")
        if (prim.isString) throw IllegalArgumentException("Field '$k' must be boolean, got string '${prim.content}'.")
        return prim.booleanOrNull ?: throw IllegalArgumentException("Field '$k' must be boolean.")
    }

    internal fun displayProviderLabel(providerId: String, explicitName: String?, baseUrl: String): String {
        explicitName?.takeIf { it.isNotBlank() }?.let { return it.trim() }
        val key = canonicalProviderKey(providerId)
        val isGeneric = key in setOf("openai", "anthropic", "deepseek", "google", "gemini", "ollama", "ollama_anthropic", "ollama_responses", "openai-compatible")
        if (isGeneric && baseUrl.isNotBlank() && !isOfficialUrlFor(key, baseUrl) && !(key == "ollama" && isLoopbackUrl(baseUrl))) {
            val uri = runCatching { URI(baseUrl.trim()) }.getOrNull()
            val host = uri?.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
            if (host != null) return if (uri.port > 0) "$host:${uri.port}" else host
        }
        return providerId
    }

    private val PROFILE_OWNED_KEYS = setOf("activeProviderId", "baseUrl", "wire", "model", "apiKey", "headers", "approvalMode", "sandboxMode", "shellEnabled", "fileEditEnabled", "reasoningEffort", "planMode", "providers")
    private val MERGED_TOP_KEYS = setOf("model", "approvalMode", "sandboxMode", "shellEnabled", "fileEditEnabled", "reasoningEffort", "planMode", "provider")
}
