package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto

/** Interactive configuration commands (`/connect`, `/models`, `/reasoning`, `/endpoint`, `/config`, `/status`) over [TuiClientSession]. */
internal class TuiConfigCommands(
    private val session: TuiClientSession,
    private val console: TuiConsole,
    private val renderer: TuiRenderer,
    private val onConfigUpdated: (ConfigSnapshotDto) -> Unit,
) {
    private val theme get() = renderer.theme

    suspend fun handleConnect(rawArg: String) {
        val current = session.getConfig()
        val chosen = rawArg.trim().ifEmpty { promptSelectProvider(current) ?: return }
        val defaultWire = wireForProvider(chosen, current)
        val wire = promptWire(chosen, defaultWire) ?: return
        val defaultUrl = defaultBaseUrl(chosen, current)
        val urlPrompt = if (defaultUrl.isNotBlank()) "  Base URL (Enter for $defaultUrl): " else "  Base URL (required, e.g. https://api.example.com/v1): "
        val baseUrl = (promptLine(theme.dim(urlPrompt)) ?: return).ifBlank { defaultUrl }.trim()
        if (baseUrl.isEmpty() && !chosen.equals("mock", ignoreCase = true)) {
            console.printlnStyled(theme.err("✗ Base URL is required for provider '${sanitizeTerminalText(chosen)}'."))
            return
        }
        val effectiveProvider = deriveConnectProviderId(chosen, baseUrl)
        val rawKey = readSecretKey() ?: return
        val normalizedBase = baseUrl.ifEmpty { "http://127.0.0.1:8080/v1" }
        val model = promptModelId(effectiveProvider, wire, normalizedBase, rawKey, current) ?: return
        connectAndReport(effectiveProvider, wire, normalizedBase, rawKey, model)
    }

    suspend fun handleModels(rawArg: String) {
        val current = session.getConfig()
        val spec = rawArg.trim().ifEmpty { selectModelInteractive(current) ?: return }
        val (providerId, modelId) = splitProviderModel(spec)
        try {
            val updated = if (providerId.equals("mock", ignoreCase = true)) {
                session.connectModel(ConfigConnectParams("mock", "http://127.0.0.1/mock", "mock", modelId, setActive = true))
            } else {
                session.setModel(model = modelId, providerId = providerId)
            }
            onConfigUpdated(updated)
            reportUpdatedModel(updated, savedAuthKey = false)
        } catch (e: Exception) {
            console.printlnStyled(theme.err("✗ Failed to switch model: ${sanitizeTerminalText(e.message ?: e::class.simpleName.orEmpty())}"))
        }
    }

    suspend fun handleReasoning(rawArg: String) {
        val chosen = rawArg.trim().ifEmpty {
            val items = REASONING_OPTIONS.map { (id, desc) -> TuiSelectItem(id, id, desc) }
            console.selectOption("Select Effort", items, placeholder = "Effort [number or value, Enter to cancel]: ") ?: return
        }
        try {
            val updated = session.setConfigOption("reasoningEffort", chosen)
            session.refreshWorkspaceStatus()
            onConfigUpdated(updated)
            console.printlnStyled("${theme.ok("✓")} Effort: ${theme.accentBold(sanitizeTerminalText(updated.reasoningEffort ?: "auto"))}")
        } catch (e: Exception) {
            console.printlnStyled(theme.err("✗ Failed to set effort: ${sanitizeTerminalText(e.message ?: e::class.simpleName.orEmpty())}"))
        }
    }

    suspend fun handleEndpoint(rawArg: String) {
        val current = session.getConfig()
        val (wire, baseUrl) = if (rawArg.isNotBlank()) {
            val parts = rawArg.split(Regex("\\s+"), limit = 2)
            parts[0] to (parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: current.baseUrl)
        } else {
            val w = promptWire(current.providerId, current.wire.ifBlank { "chat_completions" }) ?: return
            val url = (promptLine(theme.dim("  Base URL (Enter for ${current.baseUrl}): ")) ?: return).ifBlank { current.baseUrl }
            w to url
        }
        connectAndReport(current.providerId.ifBlank { "default" }, wire, baseUrl, "", current.model)
    }

    suspend fun handleConfig(rawArg: String) {
        val trimmed = rawArg.trim()
        when {
            trimmed.isEmpty() || trimmed.equals("show", ignoreCase = true) -> {
                renderer.renderConfigView(session.getConfig(), session.refreshWorkspaceStatus())
            }
            trimmed.equals("reload", ignoreCase = true) -> {
                val updated = session.reloadConfig()
                onConfigUpdated(updated)
                console.printlnStyled("${theme.ok("✓")} Reloaded configuration (rev ${updated.revision})")
                reportUpdatedModel(updated, savedAuthKey = false)
            }
            else -> applyConfigSet(trimmed)
        }
    }

    suspend fun handleStatus(sessionId: String) {
        val cfg = session.getConfig()
        val ws = session.refreshWorkspaceStatus()
        val ready = cfg.model.isNotBlank() && (cfg.hasApiKey || isLocalOrMock(cfg))
        val badge = if (ready) theme.ok("● READY") else theme.warn("○ NOT READY")
        val auth = if (cfg.hasApiKey) "configured" else if (isLocalOrMock(cfg)) "local" else "none"
        console.printlnStyled(
            "  $badge  ${theme.accentBold(sanitizeTerminalText(formatModelDisplay(cfg.providerId, cfg.model, cfg.baseUrl)))}  " +
                theme.dim("· auth=$auth · session=${sanitizeTerminalText(sessionId.take(8))}"),
        )
        ws?.storageDir?.takeIf { it.isNotBlank() }?.let {
            console.printlnStyled("  ${theme.dim("storage: ${sanitizeTerminalText(it)}")}")
        }
    }

    private suspend fun applyConfigSet(trimmed: String) {
        val tokens = trimmed.split(Regex("\\s+"), limit = 3)
        if (!tokens[0].equals("set", ignoreCase = true) || tokens.size < 3) {
            console.printlnStyled(theme.dim("Usage: /config | /config reload | /config set <key> <value>"))
            return
        }
        try {
            val (normKey, normValue) = normalizeOptionKeyValue(tokens[1], tokens[2])
            val updated = session.setConfigOption(normKey, normValue)
            onConfigUpdated(updated)
            console.printlnStyled("${theme.ok("✓")} Updated '${theme.bold(sanitizeTerminalText(normKey))}' (rev ${updated.revision})")
            reportUpdatedModel(updated, savedAuthKey = false)
        } catch (e: Exception) {
            console.printlnStyled(theme.err("✗ Config update failed: ${sanitizeTerminalText(e.message ?: e::class.simpleName.orEmpty())}"))
        }
    }

    private suspend fun connectAndReport(providerId: String, wire: String, baseUrl: String, rawKey: String, model: String) {
        try {
            val updated = session.connectModel(
                ConfigConnectParams(
                    providerId = providerId,
                    baseUrl = baseUrl,
                    wire = wire,
                    model = model.takeIf { it.isNotBlank() },
                    apiKey = rawKey.takeIf { it.isNotBlank() },
                    setActive = true,
                ),
            )
            onConfigUpdated(updated)
            reportUpdatedModel(updated, savedAuthKey = rawKey.isNotBlank())
        } catch (e: Exception) {
            console.printlnStyled(theme.err("✗ Failed to connect: ${sanitizeTerminalText(e.message ?: e::class.simpleName.orEmpty())}"))
        }
    }

    private suspend fun selectModelInteractive(current: ConfigSnapshotDto): String? {
        val remote = runCatching { session.fetchModels(current.providerId) }.getOrNull()?.models.orEmpty()
        val providerLabel = displayProviderLabel(current.providerId, current.baseUrl)
        val items = remote.map { m ->
            TuiSelectItem("${current.providerId}/$m", m, providerLabel, active = m == current.model)
        }
        return console.selectOption(
            title = "Select Model",
            items = items,
            placeholder = "Select model [number or model ID, Enter to cancel]: ",
            allowCustomInput = true,
            customMapper = { it },
        )
    }

    private fun promptSelectProvider(current: ConfigSnapshotDto): String? {
        val shadowed = isShadowedGenericProvider(current.providerId, current.baseUrl)
        val items = KNOWN_PROVIDERS.map { (id, desc) ->
            TuiSelectItem(id, id, desc, active = !shadowed && id.equals(current.providerId, ignoreCase = true))
        } + TuiSelectItem("__custom__", "custom", "Custom OpenAI / Anthropic-compatible gateway", badge = "+ new")
        val picked = console.selectOption(
            title = "Connect Provider",
            items = items,
            placeholder = "Provider [number or id, Enter to cancel]: ",
            allowCustomInput = true,
            customMapper = { it },
        ) ?: return null
        if (picked == "__custom__" || picked.equals("custom", ignoreCase = true)) {
            return promptLine(theme.dim("  Custom provider ID (e.g. my-relay): "))?.takeIf { it.isNotBlank() }
        }
        return picked
    }

    private fun promptWire(provider: String, defaultWire: String): String? {
        if (provider.equals("mock", ignoreCase = true)) return defaultWire
        val items = SUPPORTED_WIRES.map { (id, desc) -> TuiSelectItem(id, id, desc, active = id == defaultWire) }
        return if (console.ansiEnabled) {
            console.selectOption("Select Wire API", items, allowCustomInput = true, customMapper = { it })
        } else {
            promptLine("Wire API (Enter for $defaultWire): ")?.ifBlank { defaultWire }
        }
    }

    private suspend fun promptModelId(provider: String, wire: String, baseUrl: String, rawKey: String, current: ConfigSnapshotDto): String? {
        val fetched = if (console.ansiEnabled && !provider.equals("mock", ignoreCase = true)) {
            runCatching {
                session.connectModel(
                    ConfigConnectParams(
                        providerId = provider,
                        baseUrl = baseUrl,
                        wire = wire,
                        model = null,
                        apiKey = rawKey.takeIf { it.isNotBlank() },
                        setActive = false,
                    ),
                )
                session.fetchModels(providerId = provider, baseUrl = null).models
            }.onFailure { err ->
                console.printlnStyled(theme.warn("! Could not auto-fetch models: ${sanitizeTerminalText(err.message ?: err::class.simpleName.orEmpty())}"))
            }.getOrDefault(emptyList())
        } else emptyList()
        val defaultModel = fetched.firstOrNull() ?: current.model.takeIf { current.providerId.equals(provider, ignoreCase = true) }.orEmpty()
        if (console.ansiEnabled && fetched.isNotEmpty()) {
            val items = fetched.map { m -> TuiSelectItem(m, m, "", active = m == defaultModel) }
            return console.selectOption("Select Model", items, allowCustomInput = true, customMapper = { it })
        }
        val hint = if (defaultModel.isNotBlank()) " (Enter for $defaultModel)" else ""
        return promptLine(theme.dim("  Model ID$hint: "))?.ifBlank { defaultModel }
    }

    private fun readSecretKey(): String? = when (val read = console.readSecretLine(theme.dim("  API Key (Enter to keep/skip): "))) {
        ConsoleReadResult.Eof, ConsoleReadResult.Interrupted -> { console.printlnStyled(theme.dim("  cancelled")); null }
        is ConsoleReadResult.Line -> read.text.trim()
    }

    private fun reportUpdatedModel(cfg: ConfigSnapshotDto, savedAuthKey: Boolean) {
        val spec = sanitizeTerminalText(formatModelDisplay(cfg.providerId, cfg.model, cfg.baseUrl))
        val ready = cfg.model.isNotBlank() && (cfg.hasApiKey || isLocalOrMock(cfg))
        val auth = if (cfg.hasApiKey) "configured" else if (isLocalOrMock(cfg)) "local" else "none"
        if (ready) {
            val saved = if (savedAuthKey) theme.dim(" (saved)") else ""
            console.printlnStyled("${theme.ok("✓")} Active model: ${theme.accentBold(spec)} ${theme.dim("[auth=$auth]")}$saved")
        } else {
            console.printlnStyled("${theme.warn("!")} Selected ${theme.bold(spec)}, credentials required. Run ${theme.accent("/connect ${sanitizeTerminalText(cfg.providerId)}")}.")
        }
    }

    private fun promptLine(prompt: String): String? = when (val read = console.readInputLine(prompt)) {
        ConsoleReadResult.Eof, ConsoleReadResult.Interrupted -> { console.printlnStyled(theme.dim("  cancelled")); null }
        is ConsoleReadResult.Line -> read.text.trim()
    }

    companion object {
        val SUPPORTED_WIRES = listOf(
            "chat_completions" to "OpenAI Chat Completions (/v1/chat/completions)",
            "responses" to "OpenAI Responses (/v1/responses)",
            "anthropic_messages" to "Anthropic Messages (/v1/messages)",
            "google_generative_ai" to "Google Gemini API",
        )
        val KNOWN_PROVIDERS = listOf(
            "deepseek" to "DeepSeek API (https://api.deepseek.com/v1)",
            "openai" to "OpenAI API (https://api.openai.com/v1)",
            "anthropic" to "Anthropic API (https://api.anthropic.com/v1)",
            "google" to "Google Gemini API",
            "ollama" to "Local Ollama (http://127.0.0.1:11434/v1)",
            "mock" to "Local deterministic mock model",
        )
        val REASONING_OPTIONS = listOf(
            "default" to "Model default (auto)",
            "none" to "Disable thinking (off)",
            "minimal" to "Minimal effort",
            "low" to "Light effort",
            "medium" to "Balanced effort",
            "high" to "Deep effort",
            "xhigh" to "Extra-high effort",
            "max" to "Maximum effort budget",
        )

        private val GENERIC_VENDOR_IDS = setOf(
            "openai", "anthropic", "deepseek", "google", "gemini", "ollama", "ollama_anthropic", "ollama_responses", "openai-compatible",
        )
        private val OFFICIAL_HOSTS = mapOf(
            "openai" to setOf("api.openai.com"),
            "anthropic" to setOf("api.anthropic.com"),
            "deepseek" to setOf("api.deepseek.com"),
            "google" to setOf("generativelanguage.googleapis.com", "aiplatform.googleapis.com"),
            "gemini" to setOf("generativelanguage.googleapis.com", "aiplatform.googleapis.com"),
            "ollama" to setOf("localhost", "127.0.0.1", "::1", "ollama.com"),
            "ollama_anthropic" to setOf("ollama.com"),
            "ollama_responses" to setOf("ollama.com"),
        )
        private val HOST_SLUG_SKIP = setOf("api", "www", "v1", "v2", "ai", "cloud", "gateway", "proxy", "openai")

        internal fun extractHostLabel(baseUrl: String): String? {
            val trimmed = baseUrl.trim()
            val afterScheme = trimmed.substringAfter("://", "")
            if (afterScheme.isEmpty()) return null
            return afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').trim().lowercase().takeIf { it.isNotEmpty() }
        }

        internal fun isShadowedGenericProvider(providerId: String, baseUrl: String): Boolean {
            val key = providerId.trim().lowercase()
            if (key !in GENERIC_VENDOR_IDS) return false
            val host = extractHostLabel(baseUrl)?.substringBefore(':') ?: return false
            return host !in OFFICIAL_HOSTS[key].orEmpty()
        }

        internal fun displayProviderLabel(providerId: String, baseUrl: String): String =
            if (isShadowedGenericProvider(providerId, baseUrl)) extractHostLabel(baseUrl) ?: providerId else providerId

        internal fun formatModelDisplay(providerId: String, model: String, baseUrl: String): String {
            val label = displayProviderLabel(providerId, baseUrl)
            return when {
                model.isBlank() -> label
                label.isBlank() -> model
                else -> "$label/$model"
            }
        }

        internal fun deriveConnectProviderId(pickedProvider: String, baseUrl: String): String {
            if (!isShadowedGenericProvider(pickedProvider, baseUrl)) return pickedProvider
            val host = extractHostLabel(baseUrl)?.substringBefore(':') ?: return pickedProvider
            if (host == "localhost" || host.all { it.isDigit() || it == '.' }) return pickedProvider
            val parts = host.split('.').filter { it.isNotBlank() }
            val meaningful = if (parts.size >= 2) parts.dropLast(1) else parts
            val chosen = meaningful.firstOrNull { it !in HOST_SLUG_SKIP } ?: meaningful.firstOrNull() ?: return pickedProvider
            return chosen.replace(Regex("[^a-z0-9._-]+"), "-").trim('-', '.').takeIf { it.isNotEmpty() } ?: pickedProvider
        }

        internal fun splitProviderModel(spec: String): Pair<String?, String> {
            val idx = spec.indexOf('/')
            return if (idx in 1 until spec.lastIndex) spec.substring(0, idx).trim() to spec.substring(idx + 1).trim() else null to spec.trim()
        }

        internal fun defaultBaseUrl(provider: String, current: ConfigSnapshotDto): String = when (provider.lowercase()) {
            current.providerId.lowercase() -> current.baseUrl
            "deepseek" -> "https://api.deepseek.com/v1"
            "openai" -> "https://api.openai.com/v1"
            "anthropic" -> "https://api.anthropic.com/v1"
            "ollama" -> "http://127.0.0.1:11434/v1"
            "mock" -> "http://127.0.0.1/mock"
            else -> ""
        }

        internal fun wireForProvider(provider: String, current: ConfigSnapshotDto): String = when {
            provider.equals("mock", ignoreCase = true) -> "mock"
            provider.equals(current.providerId, ignoreCase = true) && current.wire.isNotBlank() -> current.wire
            provider.equals("anthropic", ignoreCase = true) -> "anthropic_messages"
            provider.equals("google", ignoreCase = true) -> "google_generative_ai"
            else -> "chat_completions"
        }

        internal fun normalizeOptionKeyValue(rawKey: String, rawValue: String): Pair<String, String> = when (rawKey.trim().lowercase()) {
            "approval", "approvalpolicy", "approvalmode" -> "approvalMode" to parseApprovalModeStrict(rawValue).name
            "sandbox", "sandboxmode" -> "sandboxMode" to rawValue.trim().uppercase()
            "shell", "shellenabled" -> "shellEnabled" to rawValue.trim().lowercase()
            "edit", "fileedit", "fileeditenabled" -> "fileEditEnabled" to rawValue.trim().lowercase()
            "reasoning", "effort", "thinking", "reasoningeffort" -> "reasoningEffort" to rawValue.trim()
            "plan", "planmode" -> "planMode" to rawValue.trim().lowercase()
            else -> rawKey.trim() to rawValue.trim()
        }
    }
}
