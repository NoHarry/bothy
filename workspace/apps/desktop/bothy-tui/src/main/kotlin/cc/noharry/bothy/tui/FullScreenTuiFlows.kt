package cc.noharry.bothy.tui

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ConfigConnectParams
import cc.noharry.agent.appserver.protocol.ConfigSnapshotDto
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Interactive modal command flows (`/connect`, `/models`, `/reasoning`, `/endpoint`, `/config`, `/resume`, `/undo`, `/checkpoints`, `/approval`) for [FullScreenTuiApp]. */
internal class FullScreenTuiFlows(
    private val session: TuiClientSession,
    private val model: FullScreenTuiModel,
    private val scope: CoroutineScope,
    private val postUi: (() -> Unit) -> Unit,
) {
    fun openConnectFlow(initialProvider: String) {
        scope.launch {
            val cfg = runCatching { session.getConfig() }.getOrElse { err -> postUi { model.appendNotice("Failed to read config: ${err.message}", NoticeKind.ERROR) }; return@launch }
            postUi { if (initialProvider.isNotBlank()) startConnectSteps(cfg, initialProvider.trim()) else openProviderPicker(cfg) }
        }
    }

    fun openModelsFlow(rawArg: String) {
        if (rawArg.isNotBlank() && !rawArg.equals("refresh", true) && !rawArg.equals("fetch", true)) {
            applyModelSwitch(rawArg.trim())
            return
        }
        scope.launch {
            val cfg = runCatching { session.getConfig() }.getOrElse { err ->
                postUi { model.appendNotice("Failed to load config: ${err.message}", NoticeKind.ERROR) }
                return@launch
            }
            val models = if (cfg.providerId.equals("mock", true)) emptyList()
            else runCatching { session.fetchModels(cfg.providerId) }.getOrNull()?.models.orEmpty()
            postUi {
                model.applyConfig(cfg, updatePolicy = false)
                val providerLabel = TuiConfigCommands.displayProviderLabel(cfg.providerId, cfg.baseUrl)
                val items = models.map { m ->
                    TuiSelectItem("${cfg.providerId}/$m", m, providerLabel, active = m == cfg.model)
                }
                model.modal = FullScreenModal.Picker(
                    title = "Select Model",
                    subtitle = "$providerLabel · Type to filter, or enter a model ID.",
                    items = items,
                    allowCustomInput = true,
                    onConfirm = ::applyModelSwitch,
                )
            }
        }
    }

    fun openReasoningFlow(rawArg: String) {
        if (rawArg.isNotBlank()) { applyReasoningEffort(rawArg.trim()); return }
        val items = TuiConfigCommands.REASONING_OPTIONS.map { (id, desc) ->
            TuiSelectItem(id, if (id == "default") "default (auto)" else id, desc, active = model.reasoningEffort.equals(id, true) || (id == "default" && model.reasoningEffort == null))
        }
        model.modal = FullScreenModal.Picker(
            title = "Effort (${model.activeModel.ifBlank { model.displayProvider }})",
            subtitle = "Applied live on the next turn.",
            items = items,
            onConfirm = ::applyReasoningEffort,
        )
    }

    fun openEndpointFlow(rawArg: String) {
        if (rawArg.isNotBlank()) {
            val parts = rawArg.split(Regex("\\s+"), limit = 2)
            applyEndpointSwitch(model.activeProvider.ifBlank { "default" }, parts[0], parts.getOrNull(1)?.trim())
            return
        }
        scope.launch {
            val cfg = runCatching { session.getConfig() }.getOrElse { err ->
                postUi { model.appendNotice("Failed to load config: ${err.message}", NoticeKind.ERROR) }; return@launch
            }
            postUi {
                val providerLabel = TuiConfigCommands.displayProviderLabel(cfg.providerId, cfg.baseUrl)
                val items = TuiConfigCommands.SUPPORTED_WIRES.map { (id, desc) -> TuiSelectItem(id, id, desc, active = id.equals(cfg.wire, true)) }
                model.modal = FullScreenModal.Picker(
                    title = "Switch Wire Protocol ($providerLabel)",
                    subtitle = "Current: ${cfg.wire} · ${cfg.baseUrl}",
                    items = items,
                    allowCustomInput = true,
                    onConfirm = { wire ->
                        model.modal = FullScreenModal.TextPrompt(
                            title = "Endpoint Base URL ($wire)",
                            subtitle = "Press Enter to keep: ${cfg.baseUrl}",
                            fieldLabel = "Base URL",
                            placeholder = cfg.baseUrl.ifBlank { "https://api.example.com/v1" },
                            allowEmpty = cfg.baseUrl.isNotBlank(),
                            onConfirm = { url -> applyEndpointSwitch(cfg.providerId, wire, url.ifBlank { cfg.baseUrl }) },
                        )
                    },
                )
            }
        }
    }

    fun handleConfigCommand(rawArg: String) {
        val trimmed = rawArg.trim()
        scope.launch {
            try {
                when {
                    trimmed.isEmpty() || trimmed.equals("show", true) -> {
                        val cfg = session.getConfig(); val ws = session.refreshWorkspaceStatus()
                        postUi {
                            model.applyConfig(cfg, updatePolicy = false)
                            model.applyWorkspaceStatus(ws)
                            model.appendInfoCard("Configuration (rev ${cfg.revision})", model.buildConfigCardLines(cfg, ws))
                        }
                    }
                    trimmed.equals("reload", true) -> {
                        val cfg = session.reloadConfig(); val ws = session.refreshWorkspaceStatus()
                        postUi {
                            model.applyConfig(cfg, updatePolicy = true)
                            model.applyWorkspaceStatus(ws)
                            model.appendNotice("Reloaded config → ${TuiConfigCommands.formatModelDisplay(cfg.providerId, cfg.model, cfg.baseUrl)} (rev ${cfg.revision})", NoticeKind.OK)
                        }
                    }
                    else -> applyConfigSet(trimmed)
                }
            } catch (e: Exception) {
                postUi { model.appendNotice("Config error: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) }
            }
        }
    }

    fun handleStatusCommand() {
        scope.launch {
            val cfg = runCatching { session.getConfig() }.getOrNull() ?: return@launch
            val ws = session.refreshWorkspaceStatus()
            postUi {
                model.applyConfig(cfg, updatePolicy = false)
                model.applyWorkspaceStatus(ws)
                val status = if (model.modelReady) "READY" else "NOT READY"
                val sess = model.sessionTitle ?: "new chat"
                model.appendNotice(
                    "$status · ${TuiConfigCommands.formatModelDisplay(cfg.providerId, cfg.model, cfg.baseUrl)} [${cfg.wire} · effort=${cfg.reasoningEffort ?: ws?.reasoningEffort ?: "auto"}] · $sess",
                    if (model.modelReady) NoticeKind.OK else NoticeKind.WARN,
                )
            }
        }
    }

    fun launchNewSession() {
        scope.launch {
            val created = session.createAndFocusSession(approvalMode = null)
            postUi {
                model.resetSessionState(created.sessionId, title = null)
                model.clearTranscript()
                model.appendNotice("Started a new session (${created.sessionId.take(8)}).", NoticeKind.OK)
            }
        }
    }

    fun launchListSessions() {
        scope.launch {
            val page = session.listSessions()
            val suffix = if (page.partial) " · partial" else ""
            postUi { model.appendInfoCard("Saved Sessions (${page.items.size}$suffix)", model.buildSessionsCardLines(page)) }
        }
    }

    fun openResumeFlow(prefix: String) {
        scope.launch {
            val page = session.listSessions()
            val all = page.items
            postUi {
                if (prefix.isNotBlank()) {
                    val matches = all.filter { it.sessionId == prefix || it.sessionId.startsWith(prefix) || (it.title?.contains(prefix, true) == true) }
                    when {
                        matches.isEmpty() -> model.appendNotice("No session matching '$prefix'.", NoticeKind.WARN)
                        matches.size > 1 -> model.appendNotice("Ambiguous query '$prefix' (${matches.size} matches).", NoticeKind.WARN)
                        else -> resumeSessionById(matches.first().sessionId, matches.first().title)
                    }
                    return@postUi
                }
                if (all.isEmpty()) { model.appendNotice(if (page.partial) "Loading sessions (partial)…" else "No saved sessions.", NoticeKind.INFO); return@postUi }
                val titleById = all.associate { it.sessionId to it.title }
                val items = all.take(20).map { s ->
                    TuiSelectItem(s.sessionId, TuiTheme.truncatePlain(s.title?.takeIf { it.isNotBlank() } ?: "new chat", 42), s.sessionId.take(8), badge = s.status.name, active = s.sessionId == model.activeSessionId)
                }
                model.modal = FullScreenModal.Picker(
                    title = if (page.partial) "Resume Session (partial)" else "Resume Session",
                    items = items,
                    onConfirm = { pickedId -> resumeSessionById(pickedId, titleById[pickedId]) },
                )
            }
        }
    }

    fun openApprovalFlow(rawPolicy: String) {
        if (rawPolicy.isNotBlank()) { applyApprovalPolicy(rawPolicy); return }
        val items = listOf(
            TuiSelectItem("ask", "ask", "Prompt before every mutating tool", active = model.approvalMode == ApprovalMode.ASK),
            TuiSelectItem("approve_all", "approve_all", "Auto-approve tool calls", active = model.approvalMode == ApprovalMode.APPROVE_ALL),
            TuiSelectItem("deny_all", "deny_all", "Deny all mutating tools", active = model.approvalMode == ApprovalMode.DENY_ALL),
        )
        model.modal = FullScreenModal.Picker("Approval Mode", items = items, onConfirm = ::applyApprovalPolicy)
    }

    fun launchUndoTurn(rawArg: String?) {
        scope.launch {
            try {
                val tokens = rawArg.orEmpty().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                val res = if (tokens.firstOrNull() in setOf("--confirm", "confirm") && tokens.size >= 3) {
                    session.undoTurn(turnId = tokens[1], confirmationToken = tokens[2], confirmedPaths = tokens.drop(3))
                } else {
                    session.undoTurn(turnId = rawArg?.takeIf { it.isNotBlank() })
                }
                postUi {
                    if (res.ok) model.appendNotice(res.message, NoticeKind.OK)
                    else {
                        val conflicts = if (res.conflicts.isNotEmpty()) " Conflicts: ${res.conflicts.joinToString("; ")}" else ""
                        val hint = if (res.unattributedPaths.isNotEmpty() && !res.turnId.isNullOrBlank() && !res.confirmationToken.isNullOrBlank()) {
                            " Confirm with: /undo --confirm ${res.turnId} ${res.confirmationToken}"
                        } else ""
                        model.appendNotice("${res.message}$conflicts$hint", NoticeKind.WARN)
                    }
                }
            } catch (e: Exception) {
                postUi { model.appendNotice("Undo failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) }
            }
        }
    }

    fun launchListCheckpoints() {
        scope.launch {
            runCatching { session.listCheckpoints().checkpoints }
                .onSuccess { list -> postUi { model.appendInfoCard("Workspace Checkpoints (${list.size})", model.buildCheckpointsCardLines(list)) } }
                .onFailure { e -> postUi { model.appendNotice("Checkpoints error: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) } }
        }
    }

    private fun openProviderPicker(cfg: ConfigSnapshotDto) {
        val shadowed = TuiConfigCommands.isShadowedGenericProvider(cfg.providerId, cfg.baseUrl)
        val items = TuiConfigCommands.KNOWN_PROVIDERS.map { (id, desc) ->
            TuiSelectItem(id, id, desc, active = !shadowed && id.equals(cfg.providerId, true))
        } + TuiSelectItem("__custom__", "custom", "Custom OpenAI / Anthropic-compatible gateway", badge = "+ new")
        model.modal = FullScreenModal.Picker(
            title = "Connect Provider",
            subtitle = "Credentials are stored in ~/.bothy/config.json",
            items = items,
            allowCustomInput = true,
            onConfirm = { picked ->
                if (picked == "__custom__" || picked.equals("custom", true)) {
                    model.modal = FullScreenModal.TextPrompt("Custom Provider", "Enter a short provider ID.", "Provider ID", "e.g. my-relay", allowEmpty = false, onConfirm = { customId ->
                        startConnectSteps(cfg, customId)
                    })
                } else startConnectSteps(cfg, picked)
            },
        )
    }

    private fun startConnectSteps(cfg: ConfigSnapshotDto, providerId: String) {
        val defaultWire = TuiConfigCommands.wireForProvider(providerId, cfg)
        val defaultBase = TuiConfigCommands.defaultBaseUrl(providerId, cfg)
        val items = TuiConfigCommands.SUPPORTED_WIRES.map { (id, desc) -> TuiSelectItem(id, id, desc, active = id == defaultWire) }
        model.modal = FullScreenModal.Picker("Connect $providerId — Wire Protocol", items = items, allowCustomInput = true, onConfirm = { wire ->
            model.modal = FullScreenModal.TextPrompt("Connect $providerId — Base URL", if (defaultBase.isNotBlank()) "Enter for $defaultBase" else "Enter endpoint Base URL", "Base URL", defaultBase.ifBlank { "https://api.example.com/v1" }, allowEmpty = defaultBase.isNotBlank() || providerId.equals("mock", true), onConfirm = { urlInput ->
                val base = urlInput.ifBlank { defaultBase }
                val effectiveProvider = TuiConfigCommands.deriveConnectProviderId(providerId, base)
                model.modal = FullScreenModal.TextPrompt("Connect $effectiveProvider — API Key", "Paste API key or press Enter to keep existing.", "API Key", "sk-...", masked = true, allowEmpty = true, onConfirm = { rawKey ->
                    fetchAndFinishConnect(cfg, effectiveProvider, wire, base, rawKey)
                })
            })
        })
    }

    private fun fetchAndFinishConnect(cfg: ConfigSnapshotDto, providerId: String, wire: String, baseUrl: String, rawKey: String) {
        val effectiveBase = baseUrl.ifBlank { "http://127.0.0.1:8080/v1" }
        val finish: (String) -> Unit = { selectedModel ->
            commitConnectSelection(providerId, wire, effectiveBase, rawKey, selectedModel)
        }
        val cancelled = AtomicBoolean(false)
        model.modal = FullScreenModal.Loading("Fetching Models ($providerId)", "Saving credentials & querying $effectiveBase…") {
            cancelled.set(true)
            openManualModelPrompt(cfg, providerId, "Model fetch cancelled — enter Model ID.", finish)
        }
        scope.launch {
            val fetchOutcome = persistCredentialsAndFetchModels(providerId, wire, effectiveBase, rawKey)
            postUi {
                if (cancelled.get()) return@postUi
                val fetched = fetchOutcome.getOrNull().orEmpty()
                if (fetched.isNotEmpty()) {
                    val activeModel = cfg.model.takeIf { cfg.providerId.equals(providerId, ignoreCase = true) }
                    val items = fetched.map { TuiSelectItem(it, it, active = it == activeModel) }
                    model.modal = FullScreenModal.Picker(
                        title = "Connect $providerId — Select Model",
                        subtitle = "Fetched ${fetched.size} live models (type to filter or enter custom).",
                        items = items,
                        allowCustomInput = true,
                        onConfirm = finish,
                    )
                } else {
                    val reason = fetchOutcome.exceptionOrNull()?.message?.take(90)
                    val subtitle = if (!reason.isNullOrBlank()) "Auto-fetch failed ($reason). Enter Model ID manually." else "No models returned. Enter Model ID manually."
                    openManualModelPrompt(cfg, providerId, subtitle, finish)
                }
            }
        }
    }

    private suspend fun persistCredentialsAndFetchModels(
        providerId: String,
        wire: String,
        effectiveBase: String,
        rawKey: String,
    ): Result<List<String>> {
        if (providerId.equals("mock", ignoreCase = true) || effectiveBase.isBlank()) {
            return Result.success(emptyList())
        }
        return runCatching {
            session.connectModel(
                ConfigConnectParams(
                    providerId = providerId,
                    baseUrl = effectiveBase,
                    wire = wire,
                    model = null,
                    apiKey = rawKey.takeIf { it.isNotBlank() },
                    setActive = false,
                ),
            )
            // Keep baseUrl = null so ModelProfileResolver uses the persisted provider apiKey instead of scrubbing it (BC-6).
            session.fetchModels(providerId = providerId, baseUrl = null).models
        }
    }

    private fun commitConnectSelection(providerId: String, wire: String, effectiveBase: String, rawKey: String, selectedModel: String) {
        scope.launch {
            try {
                val updated = session.connectModel(
                    ConfigConnectParams(providerId, effectiveBase, wire, selectedModel.takeIf { it.isNotBlank() }, rawKey.takeIf { it.isNotBlank() }, setActive = true),
                )
                val ws = session.refreshWorkspaceStatus()
                postUi {
                    model.applyConfig(updated, updatePolicy = true)
                    model.applyWorkspaceStatus(ws)
                    model.appendNotice("Connected ${TuiConfigCommands.formatModelDisplay(updated.providerId, updated.model, updated.baseUrl)} [${updated.wire}]", if (model.modelReady) NoticeKind.OK else NoticeKind.WARN)
                }
            } catch (e: Exception) {
                postUi { model.appendNotice("Connect failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) }
            }
        }
    }

    private fun openManualModelPrompt(cfg: ConfigSnapshotDto, providerId: String, subtitle: String, finish: (String) -> Unit) {
        model.modal = FullScreenModal.TextPrompt(
            title = "Connect $providerId — Model ID",
            subtitle = subtitle,
            fieldLabel = "Model ID",
            placeholder = cfg.model.ifBlank { "deepseek-chat" },
            allowEmpty = cfg.model.isNotBlank(),
            onConfirm = { m -> finish(m.ifBlank { cfg.model }) },
        )
    }

    private fun applyModelSwitch(spec: String) {
        val (providerId, modelId) = TuiConfigCommands.splitProviderModel(spec)
        scope.launch {
            runCatching {
                val updated = if (providerId.equals("mock", true)) session.connectModel(ConfigConnectParams("mock", "http://127.0.0.1/mock", "mock", modelId, setActive = true))
                else session.setModel(model = modelId, providerId = providerId)
                updated to session.refreshWorkspaceStatus()
            }.onSuccess { (updated, ws) ->
                postUi {
                    model.applyConfig(updated, updatePolicy = true)
                    model.applyWorkspaceStatus(ws)
                    model.appendNotice("Switched model → ${TuiConfigCommands.formatModelDisplay(updated.providerId, updated.model, updated.baseUrl)}", if (model.modelReady) NoticeKind.OK else NoticeKind.WARN)
                }
            }.onFailure { e -> postUi { model.appendNotice("Switch failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) } }
        }
    }

    private fun applyReasoningEffort(raw: String) {
        scope.launch {
            try {
                val updated = session.setConfigOption("reasoningEffort", raw)
                val ws = session.refreshWorkspaceStatus()
                postUi {
                    model.applyConfig(updated, updatePolicy = false)
                    model.applyWorkspaceStatus(ws)
                    model.appendNotice("Effort → ${model.reasoningEffort ?: "auto"}", NoticeKind.OK)
                }
            } catch (e: Exception) {
                postUi { model.appendNotice("Effort update failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) }
            }
        }
    }

    private fun applyEndpointSwitch(providerId: String, wire: String, baseUrl: String?) {
        scope.launch {
            try {
                val updated = session.connectModel(
                    ConfigConnectParams(providerId, baseUrl?.takeIf { it.isNotBlank() } ?: session.getConfig().baseUrl, wire, model.activeModel.takeIf { it.isNotBlank() }, setActive = true),
                )
                val ws = session.refreshWorkspaceStatus()
                postUi {
                    model.applyConfig(updated, updatePolicy = false)
                    model.applyWorkspaceStatus(ws)
                    model.appendNotice("Endpoint → ${updated.providerId} [${updated.wire} · ${updated.baseUrl}]", if (model.modelReady) NoticeKind.OK else NoticeKind.WARN)
                }
            } catch (e: Exception) {
                postUi { model.appendNotice("Endpoint switch failed: ${e.message ?: e::class.simpleName}", NoticeKind.ERROR) }
            }
        }
    }

    private suspend fun applyConfigSet(trimmed: String) {
        val tokens = trimmed.split(Regex("\\s+"), limit = 3)
        if (!tokens[0].equals("set", true) || tokens.size < 3) {
            postUi { model.appendNotice("Usage: /config | /config reload | /config set <key> <value>", NoticeKind.INFO) }
            return
        }
        val (normKey, normVal) = TuiConfigCommands.normalizeOptionKeyValue(tokens[1], tokens[2])
        val updated = session.setConfigOption(normKey, normVal)
        val ws = session.refreshWorkspaceStatus()
        postUi {
            model.applyConfig(updated, updatePolicy = true)
            model.applyWorkspaceStatus(ws)
            model.appendNotice("Updated '$normKey' (rev ${updated.revision}).", NoticeKind.OK)
        }
    }

    private fun resumeSessionById(id: String, title: String?) {
        scope.launch {
            val (summary, read) = session.openAndFocusSession(id)
            val hydratedAssignments = session.swarmState.snapshot().assignments
            postUi {
                model.resetSessionState(summary.sessionId, title = title ?: summary.title, preserveSwarmState = true)
                model.clearTranscript()
                read.items.forEach { item ->
                    if (item.kind == "user_message" || item.kind == "user_steer") item.text?.let(model::appendUserMessage)
                    else emitSessionItemCompleted(item, TuiTurnListener(model::onTraceEvent))
                }
                model.syncOneShotAssignments(hydratedAssignments)
                model.appendNotice("Resumed session: ${title?.takeIf { it.isNotBlank() } ?: summary.sessionId.take(8)}", NoticeKind.OK)
            }
        }
    }

    private fun applyApprovalPolicy(raw: String) {
        scope.launch {
            try {
                val parsed = parseApprovalModeStrict(raw)
                val updated = session.setConfigOption("approvalMode", parsed.name)
                postUi {
                    model.applyConfig(updated, updatePolicy = true)
                    model.appendNotice("Approval mode → ${updated.approvalMode.wireLabel()}", NoticeKind.OK)
                }
            } catch (e: Exception) {
                postUi { model.appendNotice("Invalid approval policy: ${e.message}", NoticeKind.ERROR) }
            }
        }
    }
}
