@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalDecision
import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.ApprovalRequestParams
import cc.noharry.agent.appserver.protocol.ApprovalRespondParams
import cc.noharry.agent.appserver.protocol.ConnectionCeilingDto
import cc.noharry.agent.appserver.protocol.InitializeParams
import cc.noharry.agent.appserver.protocol.ItemNotification
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.agent.appserver.protocol.ServerNotifications
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.agent.appserver.protocol.SessionOpenParams
import cc.noharry.agent.appserver.protocol.TurnCompletedNotification
import cc.noharry.agent.appserver.protocol.TurnFailedNotification
import cc.noharry.agent.appserver.protocol.TurnStartParams
import cc.noharry.agent.appserver.protocol.TurnStatus
import cc.noharry.agent.appserver.protocol.UsageDto
import cc.noharry.agent.appserver.protocol.client.AppClient
import cc.noharry.agent.appserver.protocol.jsonrpc.ProtocolJson
import cc.noharry.agent.models.defaultAgentModelsHttpTransport
import cc.noharry.agent.transport.HttpTransport
import cc.noharry.bothy.desktop.protocol.DesktopMcpHttpConfig
import cc.noharry.bothy.desktop.protocol.DesktopMcpStdioConfig
import cc.noharry.bothy.desktop.tools.process.DesktopExecutionSandbox
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

data class DesktopBenchSpec(val hostConfig: DesktopHostConfig, val turns: List<String>, val resumeSessionId: String? = null)
data class DesktopBenchExecution(val ok: Boolean, val resultJson: JsonObject, val metricsJson: String? = null)

private data class BenchTurnRecord(
    val turnId: String, val ok: Boolean, val status: String, val finalResponse: String, val durationMs: Long,
    val toolCallCount: Int, val errorCode: String? = null, val errorMessage: String? = null,
    val usage: UsageDto = UsageDto(), val trace: List<JsonObject> = emptyList(),
)

/**
 * Headless benchmark runner executing strictly through canonical `DesktopProfileHost` -> `AppServer` -> `AppClient`
 * over `.flog` storage and emitting canonical `metrics-export.v1` JSON (zero legacy SQLite references).
 */
object DesktopSpecRunner {
    fun parseSpec(rawJson: String): DesktopBenchSpec {
        val obj = runCatching { Json.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
            ?: throw IllegalArgumentException("Invalid desktop benchmark JSON.")
        val rawStorage = Path.of(obj.reqStr("storageDir")).toAbsolutePath()
        val explicitWs = obj.optStr("workspaceDir")?.let { Path.of(it).toAbsolutePath() }
        val (storageDir, workspaceDir) = if (explicitWs != null) rawStorage to explicitWs else rawStorage.resolve("storage") to rawStorage.resolve("workspace")
        val turns = (obj["turns"] as? JsonArray)?.map { it.jsonPrimitive.content }?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Spec requires non-empty 'turns' array.")
        val protocol = obj.optStr("protocol") ?: "openai"
        val modelId = obj.optStr("model") ?: DesktopConfigLoader.defaultModelFor(protocol)
        val model = DesktopModelConfig(
            protocol = protocol, model = modelId, api = obj.optStr("api"), baseUrl = obj.optStr("baseUrl"),
            apiKeyEnv = obj.optStr("apiKeyEnv"), stream = obj.optStrictBool("stream") ?: true,
            maxOutputTokens = obj.optInt("maxOutputTokens"),
            reasoningEffort = DesktopPolicyParsers.normalizeReasoningEffort(obj.optStr("reasoningEffort")),
            mockScript = parseMockScript(obj["mockScript"]),
        )
        val budget = DesktopBudgetConfig(
            maxModelRounds = obj.optInt("maxModelRounds"),
            maxToolCallsPerTurn = obj.optInt("maxToolCallsPerTurn"),
            maxWallClockMillis = obj.optLong("maxWallClockMillis"),
            contextWindowTokens = DesktopPolicyParsers.inferContextWindowTokens(protocol, modelId, obj.optLong("contextWindowTokens")),
            compactionThresholdRatio = obj["compactionThresholdRatio"]?.jsonPrimitive?.doubleOrNull ?: 0.8,
            codingSoftBudgetTokens = obj.optLong("codingSoftBudgetTokens"),
        )
        val cfg = DesktopHostConfig(
            workspaceDir = workspaceDir, storageDir = storageDir, model = model, budget = budget,
            approvalMode = DesktopPolicyParsers.parseApprovalMode(obj.optStr("approvalMode") ?: obj.optStr("approvalPolicy")),
            sandboxMode = DesktopPolicyParsers.parseSandboxMode(obj.optStr("sandboxMode") ?: obj.optStr("sandbox")),
            systemPrompt = obj.optStr("systemPrompt"), runContext = obj.optStr("runContext"),
            enableShellTools = obj.optStrictBool("enableShellTools") ?: false,
            enablePatchTool = obj.optStrictBool("enablePatchTool") ?: false,
            enableWebTools = obj.optStrictBool("enableWebTools") ?: false,
            enableAskUserTool = obj.optStrictBool("enableAskUserTool") ?: false,
            enableSwarmTools = obj.optStrictBool("enableSwarmTools") ?: false,
            enableSubagentTools = obj.optStrictBool("enableSubagentTools") ?: false,
            mcpHttpServers = parseHttpMcp(obj["mcpServers"]), mcpStdioServers = parseStdioMcp(obj["mcpStdioServers"]),
            allowedParentEnvKeys = parseStringSet(obj["allowedParentEnvKeys"]), headless = true,
            strictVerification = obj.optStrictBool("strictVerification"),
        )
        return DesktopBenchSpec(cfg, turns, obj.optStr("sessionId"))
    }

    suspend fun execute(
        spec: DesktopBenchSpec,
        envLookup: (String) -> String? = { System.getenv(it) },
        modelHttpTransport: HttpTransport = defaultAgentModelsHttpTransport(),
        mcpHttpTransport: HttpTransport = defaultAgentModelsHttpTransport(),
        exportMetricsPath: Path? = null,
    ): DesktopBenchExecution {
        val startedAt = System.currentTimeMillis()
        val cfg = resolveBenchKey(spec.hostConfig, envLookup)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val records = mutableListOf<BenchTurnRecord>()
        var sessionId = ""
        var metricsJson: String? = null
        try {
            DesktopProfileHost.open(cfg, envLookup = envLookup, modelHttpTransport = modelHttpTransport, mcpHttpTransport = mcpHttpTransport, allowUnconfiguredModel = false).use { host ->
                val approvalCb: suspend (ApprovalRequestParams) -> ApprovalRespondParams = { req ->
                    val dec = if (cfg.approvalMode == ApprovalMode.APPROVE_ALL) ApprovalDecision.APPROVE_ONCE else ApprovalDecision.DENY
                    ApprovalRespondParams(req.sessionId, req.approvalId, dec)
                }
                val client = host.openInProcessClient(scope, onApprovalRequest = approvalCb)
                try {
                    val effectiveMinSandbox = if (cfg.sandboxMode == ProtocolSandboxMode.AUTO && !DesktopExecutionSandbox().capabilities().available) {
                        ProtocolSandboxMode.OFF
                    } else cfg.sandboxMode
                    client.initialize(
                        InitializeParams(
                            "bothy-bench", "1.0.0",
                            ConnectionCeilingDto(false, cfg.approvalMode, cfg.enableShellTools, cfg.enablePatchTool, effectiveMinSandbox),
                        ),
                    )
                    val summary = spec.resumeSessionId?.let { client.openSession(SessionOpenParams(sessionId = it)) }
                        ?: client.createSession(SessionCreateParams(approvalMode = cfg.approvalMode))
                    sessionId = summary.sessionId
                    client.subscribe(sessionId, focus = true)
                    for (prompt in spec.turns) {
                        val rec = runSingleTurn(client, sessionId, prompt, cfg)
                        records += rec
                        if (!rec.ok) break
                    }
                    metricsJson = runCatching { client.exportMetrics(sessionId).metricsJson }.getOrNull()
                } finally { client.close() }
            }
        } finally { scope.cancel() }
        if (exportMetricsPath != null && metricsJson != null) {
            exportMetricsPath.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            Files.writeString(exportMetricsPath, metricsJson, StandardCharsets.UTF_8)
        }
        val ok = records.isNotEmpty() && records.all { it.ok }
        return DesktopBenchExecution(ok, encodeResult(spec, sessionId, records, ok, System.currentTimeMillis() - startedAt, metricsJson), metricsJson)
    }

    private suspend fun runSingleTurn(client: AppClient, sessionId: String, prompt: String, cfg: DesktopHostConfig): BenchTurnRecord {
        val t0 = System.currentTimeMillis(); val durable = client.openDurableChannel()
        var toolCount = 0; val trace = mutableListOf<JsonObject>()
        try {
            val started = client.startTurn(
                TurnStartParams(
                    sessionId, prompt, cfg.approvalMode, cfg.budget.maxModelRounds, cfg.budget.maxWallClockMillis,
                    interactive = false, maxToolCallsPerTurn = cfg.budget.maxToolCallsPerTurn, reasoningEffort = cfg.model.reasoningEffort,
                ),
            )
            for (notif in durable) {
                when (notif.method) {
                    ServerNotifications.ITEM_COMPLETED.name -> {
                        val item = ProtocolJson.decodeFromJsonElement(ItemNotification.serializer(), notif.params ?: continue)
                        if (item.sessionId == sessionId && item.turnId == started.turnId && item.item.kind == "tool_call") {
                            toolCount++
                            trace += buildJsonObject {
                                put("kind", "tool_completed"); put("tool", item.item.tool.orEmpty()); put("status", item.item.status)
                                item.item.argumentsJson?.let { put("argumentsJson", encodeBoundedTraceJson(it)) }
                                item.item.output?.let { put("output", encodeBoundedTraceJson(it)) }
                            }
                        }
                    }
                    ServerNotifications.TURN_COMPLETED.name -> {
                        val done = ProtocolJson.decodeFromJsonElement(TurnCompletedNotification.serializer(), notif.params ?: continue)
                        if (done.sessionId == sessionId && done.turnId == started.turnId) {
                            val ok = done.status == TurnStatus.COMPLETED; val outcome = if (ok) "SUCCEEDED" else "FAILED"
                            trace += buildJsonObject { put("kind", "turn_finished"); put("status", done.status.name); put("completionOutcome", outcome) }
                            return BenchTurnRecord(started.turnId, ok, done.status.name, done.finalResponse, (System.currentTimeMillis() - t0).coerceAtLeast(1L), toolCount, usage = done.usage ?: UsageDto(), trace = trace)
                        }
                    }
                    ServerNotifications.TURN_FAILED.name -> {
                        val fail = ProtocolJson.decodeFromJsonElement(TurnFailedNotification.serializer(), notif.params ?: continue)
                        if (fail.sessionId == sessionId && fail.turnId == started.turnId) {
                            trace += buildJsonObject { put("kind", "turn_failed"); put("code", fail.errorCode); put("message", fail.errorMessage) }
                            return BenchTurnRecord(started.turnId, false, "FAILED", "", (System.currentTimeMillis() - t0).coerceAtLeast(1L), toolCount, fail.errorCode, fail.errorMessage, trace = trace)
                        }
                    }
                }
            }
            return BenchTurnRecord(started.turnId, false, "FAILED", "", System.currentTimeMillis() - t0, toolCount, "CHANNEL_CLOSED", "Server closed before turn completed.", trace = trace)
        } finally { durable.cancel() }
    }

    private fun resolveBenchKey(cfg: DesktopHostConfig, envLookup: (String) -> String?): DesktopHostConfig {
        if (!cfg.model.explicitApiKey.isNullOrBlank()) return cfg
        val key = cfg.model.apiKeyEnv?.let { envLookup(it) }?.takeIf { it.isNotBlank() }
        return if (key != null) cfg.copy(model = cfg.model.copy(explicitApiKey = key)) else cfg
    }

    private fun encodeResult(
        spec: DesktopBenchSpec, sessionId: String, turns: List<BenchTurnRecord>, ok: Boolean, durationMs: Long, metricsJson: String?,
    ): JsonObject = buildJsonObject {
        put("ok", ok); put("sessionId", sessionId)
        put("storageDir", spec.hostConfig.storageDir.toAbsolutePath().toString())
        put("workspaceDir", spec.hostConfig.workspaceDir.toAbsolutePath().toString())
        put("flogPath", spec.hostConfig.storageDir.toAbsolutePath().toString())
        put("runtimeVersion", DesktopProfileHost.resolvedRuntimeVersion())
        putJsonObject("provenance") { DesktopProfileHost.provenance().forEach { (k, v) -> put(k, v) } }
        put("protocol", spec.hostConfig.model.protocol); put("model", spec.hostConfig.model.model)
        put("durationMs", durationMs); put("finalResponse", turns.lastOrNull()?.finalResponse.orEmpty())
        put("status", turns.firstOrNull { !it.ok }?.status ?: turns.lastOrNull()?.status ?: "EMPTY")
        put("completionOutcome", if (ok) "SUCCEEDED" else "FAILED")
        metricsJson?.let { raw -> runCatching { Json.parseToJsonElement(raw) }.getOrNull()?.let { put("metrics", it) } }
        put("turns", buildJsonArray {
            turns.forEach { t ->
                add(buildJsonObject {
                    put("turnId", t.turnId); put("ok", t.ok); put("status", t.status); put("completionOutcome", if (t.ok) "SUCCEEDED" else "FAILED")
                    put("finalResponse", t.finalResponse); put("durationMs", t.durationMs); put("toolCallCount", t.toolCallCount)
                    if (t.errorCode != null || t.errorMessage != null) putJsonObject("error") { put("code", t.errorCode.orEmpty()); put("message", t.errorMessage.orEmpty()) }
                    putJsonObject("usage") {
                        put("inputTokens", t.usage.inputTokens); put("outputTokens", t.usage.outputTokens)
                        put("reasoningTokens", t.usage.reasoningTokens); put("cacheReadTokens", t.usage.cacheReadTokens)
                    }
                    put("trace", buildJsonArray { t.trace.forEach(::add) })
                })
            }
        })
    }

    private fun parseHttpMcp(el: JsonElement?): List<DesktopMcpHttpConfig> = (el as? JsonArray)?.map { item ->
        val o = item.jsonObject
        val hdrs = (o["headers"] as? JsonObject)?.mapValues { (_, v) -> v.jsonPrimitive.content }.orEmpty()
        DesktopMcpHttpConfig(o.reqStr("id"), o.reqStr("url"), hdrs, o.optStr("transport")?.lowercase(), o.optStrictBool("required") ?: false, o.optStrictBool("trustedAutoApprove") ?: false)
    }.orEmpty()

    private fun parseStdioMcp(el: JsonElement?): List<DesktopMcpStdioConfig> = (el as? JsonArray)?.map { item ->
        val o = item.jsonObject
        val cmd = o["command"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty().also { require(it.isNotEmpty()) { "mcpStdioServers requires command." } }
        val env = (o["env"] as? JsonObject)?.mapValues { (_, v) -> v.jsonPrimitive.content }.orEmpty()
        DesktopMcpStdioConfig(o.reqStr("id"), cmd, o.optStr("workingDir")?.let { Path.of(it) }, env, parseStringSet(o["allowedParentEnvKeys"]), o.optStrictBool("required") ?: false, o.optStrictBool("trustedAutoApprove") ?: false)
    }.orEmpty()

    private fun parseMockScript(el: JsonElement?): List<DesktopMockRound> = (el as? JsonArray)?.map { item ->
        val o = item.jsonObject
        val calls = (o["toolCalls"] as? JsonArray)?.map { tc ->
            val c = tc.jsonObject
            DesktopMockToolCall(c.reqStr("id"), c.reqStr("name"), c.optStr("argumentsJson") ?: c["arguments"]?.toString() ?: "{}")
        }.orEmpty()
        DesktopMockRound(
            o.optStr("text").orEmpty(), o.optStr("thinking"), (o["textDeltas"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
            calls, o.optInt("inputTokens") ?: 120, o.optInt("outputTokens") ?: 40, o.optInt("cacheReadTokens") ?: 0,
        )
    }.orEmpty()

    private const val MAX_TRACE_PAYLOAD_CHARS = 16_384
    private const val TRACE_PREVIEW_CHARS = 4_096
    private val PRESERVED_TRACE_SCALAR_KEYS = listOf(
        "ok", "code", "status", "exit_code", "command_succeeded", "running", "exited",
        "workspace_mutated", "source_mutated", "exit_status_reliable",
        "truncated", "truncation_reason", "scanned_bytes", "session_id", "path", "command",
    )

    internal fun encodeBoundedTraceJson(raw: String, maxChars: Int = MAX_TRACE_PAYLOAD_CHARS): String {
        if (raw.length <= maxChars) return raw
        val parsed = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        return buildJsonObject {
            put("_truncated", true)
            put("originalChars", raw.length)
            if (parsed != null) {
                for (key in PRESERVED_TRACE_SCALAR_KEYS) {
                    val v = parsed[key]
                    if (v is JsonPrimitive) {
                        val content = if (v.isString && v.content.length > 512) JsonPrimitive(v.content.take(512) + "...") else v
                        put(key, content)
                    }
                }
            }
            put("preview", raw.take(minOf(TRACE_PREVIEW_CHARS, (maxChars - 512).coerceAtLeast(256))))
        }.toString()
    }

    private fun parseStringSet(el: JsonElement?): Set<String> = (el as? JsonArray)?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
    private fun JsonObject.reqStr(k: String): String = optStr(k) ?: throw IllegalArgumentException("Missing required field '$k'.")
    private fun JsonObject.optStr(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
    private fun JsonObject.optInt(k: String): Int? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    private fun JsonObject.optLong(k: String): Long? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    private fun JsonObject.optStrictBool(k: String): Boolean? {
        val p = this[k] as? JsonPrimitive ?: return if (this[k] == null) null else throw IllegalArgumentException("Field '$k' must be boolean.")
        if (p.isString) throw IllegalArgumentException("Field '$k' must be boolean, got string.")
        return p.booleanOrNull ?: throw IllegalArgumentException("Field '$k' must be boolean.")
    }
}
