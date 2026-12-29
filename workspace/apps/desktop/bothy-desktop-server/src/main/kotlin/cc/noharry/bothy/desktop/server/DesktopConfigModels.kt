@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.SandboxMode as ProtocolSandboxMode
import cc.noharry.bothy.desktop.protocol.DesktopMcpHttpConfig
import cc.noharry.bothy.desktop.protocol.DesktopMcpStdioConfig
import java.nio.file.Path

data class DesktopMockToolCall(val id: String, val name: String, val argumentsJson: String = "{}")

data class DesktopMockRound(
    val text: String = "", val thinking: String? = null, val textDeltas: List<String> = emptyList(),
    val toolCalls: List<DesktopMockToolCall> = emptyList(), val inputTokens: Int = 120,
    val outputTokens: Int = 40, val cacheReadTokens: Int = 0,
)

data class ConfiguredModelSpec(val id: String, val name: String, val contextLimit: Long? = null, val outputLimit: Int? = null)

data class ConfiguredProviderSpec(
    val id: String, val name: String? = null, val api: String? = null, val baseUrl: String? = null,
    val apiKeyRaw: String? = null, val headers: Map<String, String> = emptyMap(), val models: Map<String, ConfiguredModelSpec> = emptyMap(),
)

data class DesktopModelConfig(
    val protocol: String = "openai", val model: String = "gpt-5", val api: String? = null, val baseUrl: String? = null,
    val apiKeyEnv: String? = null, val explicitApiKey: String? = null, val headers: Map<String, String> = emptyMap(),
    val stream: Boolean = true, val maxOutputTokens: Int? = null, val reasoningEffort: String? = null,
    val mockScript: List<DesktopMockRound> = emptyList(),
) {
    override fun toString(): String =
        "DesktopModelConfig(protocol=$protocol, model=$model, api=$api, baseUrl=$baseUrl, stream=$stream, keySet=${!explicitApiKey.isNullOrBlank()})"
}

data class DesktopBudgetConfig(
    val maxModelRounds: Int? = null, val maxToolCallsPerTurn: Int? = null, val maxWallClockMillis: Long? = null,
    val contextWindowTokens: Long? = null, val compactionThresholdRatio: Double = 0.8,
    val explicitContextWindowTokens: Long? = null,
    val codingSoftBudgetTokens: Long? = null,
)

data class DesktopHostConfig(
    val workspaceDir: Path, val storageDir: Path, val model: DesktopModelConfig = DesktopModelConfig(),
    val budget: DesktopBudgetConfig = DesktopBudgetConfig(), val approvalMode: ApprovalMode = ApprovalMode.ASK,
    val sandboxMode: ProtocolSandboxMode = ProtocolSandboxMode.AUTO, val systemPrompt: String? = null,
    val runContext: String? = null, val enableShellTools: Boolean = true, val enablePatchTool: Boolean = true,
    val enableWebTools: Boolean = true,
    val enableAskUserTool: Boolean = true,
    val enableSwarmTools: Boolean = true,
    val enableSubagentTools: Boolean = true,
    val mcpHttpServers: List<DesktopMcpHttpConfig> = emptyList(), val mcpStdioServers: List<DesktopMcpStdioConfig> = emptyList(),
    val allowedParentEnvKeys: Set<String> = emptySet(), val headless: Boolean = false,
    val configFile: Path? = null, val providers: Map<String, ConfiguredProviderSpec> = emptyMap(),
    val strictVerification: Boolean? = null, val planMode: Boolean = false,
) {
    val effectiveStrictVerification: Boolean get() = strictVerification ?: headless
}

internal object DesktopPolicyParsers {
    fun parseApprovalMode(raw: String?): ApprovalMode = when (raw?.trim()?.lowercase()) {
        null, "", "ask", "remember", "prompt" -> ApprovalMode.ASK
        "approve_all", "approve-all", "auto", "full-auto", "yolo" -> ApprovalMode.APPROVE_ALL
        "deny_all", "deny-all", "never", "read-only" -> ApprovalMode.DENY_ALL
        else -> throw IllegalArgumentException(
            "Unsupported approval policy '$raw'. Expected one of: ask, remember, approve_all, deny_all.",
        )
    }

    fun parseSandboxMode(raw: String?): ProtocolSandboxMode = when (raw?.trim()?.lowercase()) {
        null, "", "auto", "best_effort", "best-effort" -> ProtocolSandboxMode.AUTO
        "strict", "workspace_write", "workspace-write" -> ProtocolSandboxMode.STRICT
        "off", "none", "disabled" -> ProtocolSandboxMode.OFF
        else -> throw IllegalArgumentException(
            "Unsupported sandbox mode '$raw'. Expected one of: strict, auto, off.",
        )
    }

    fun normalizeReasoningEffort(raw: String?): String? {
        val norm = raw?.trim()?.lowercase().orEmpty()
        if (norm.isEmpty() || norm == "default" || norm == "auto") return null
        return when (norm) {
            "none", "off", "disabled", "false", "0" -> "none"
            "minimal", "low", "medium", "high", "xhigh", "max" -> norm
            else -> throw IllegalArgumentException(
                "Unsupported reasoning effort '$raw'. Expected: default, none, minimal, low, medium, high, xhigh, max.",
            )
        }
    }

    fun parseOptionalBooleanFlag(raw: String?, name: String): Boolean? = when (raw?.trim()?.lowercase()) {
        null, "" -> null
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> throw IllegalArgumentException("Unsupported boolean value '$raw' for $name. Expected true or false.")
    }

    fun inferContextWindowTokens(providerId: String, modelId: String, explicit: Long?): Long? =
        DesktopContextWindowCatalog.resolve(providerId, modelId, explicitOverride = explicit)

    internal fun inferHeuristicContextWindow(providerId: String, modelId: String): Long? {
        val lower = modelId.lowercase()
        return when {
            "deepseek-flash" in lower || "deepseek-v4" in lower || "gemini" in lower -> 1_048_576L
            "gpt-4.1" in lower -> 1_047_576L
            "gpt-6" in lower || "gpt-5" in lower -> 400_000L
            "grok" in lower -> 256_000L
            "claude" in lower || "gpt-4o" in lower || "o1" in lower || "o3" in lower || "o4" in lower -> 200_000L
            "deepseek" in lower || "qwen" in lower || "kimi" in lower || "glm" in lower || "llama-3.3" in lower -> 131_072L
            providerId.equals("deepseek", ignoreCase = true) -> 131_072L
            else -> null
        }
    }
}
