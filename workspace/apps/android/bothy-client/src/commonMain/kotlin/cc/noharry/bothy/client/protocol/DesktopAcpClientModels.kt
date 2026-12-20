package cc.noharry.bothy.client.protocol

import cc.noharry.agent.appserver.protocol.Empty
import cc.noharry.agent.appserver.protocol.jsonrpc.RequestMethod
import kotlinx.serialization.Serializable

/** Optional Desktop ACP (Agent Client Protocol v1) client extension methods. */
object DesktopAcpClientMethods {
    val AGENTS_LIST: RequestMethod<Empty, DesktopAcpAgentsListResult> =
        RequestMethod("desktop/acp/agents/list", Empty.serializer(), DesktopAcpAgentsListResult.serializer())
    val AGENT_SAVE: RequestMethod<DesktopAcpAgentSaveParams, DesktopAcpAgentDto> =
        RequestMethod("desktop/acp/agents/save", DesktopAcpAgentSaveParams.serializer(), DesktopAcpAgentDto.serializer())
    val AGENT_DELETE: RequestMethod<DesktopAcpAgentDeleteParams, DesktopAcpAgentDeleteResult> =
        RequestMethod("desktop/acp/agents/delete", DesktopAcpAgentDeleteParams.serializer(), DesktopAcpAgentDeleteResult.serializer())
    val RUNS_LIST: RequestMethod<Empty, DesktopAcpRunsListResult> =
        RequestMethod("desktop/acp/runs/list", Empty.serializer(), DesktopAcpRunsListResult.serializer())
    val RUN_START: RequestMethod<DesktopAcpRunStartParams, DesktopAcpRunDto> =
        RequestMethod("desktop/acp/runs/start", DesktopAcpRunStartParams.serializer(), DesktopAcpRunDto.serializer())
    val RUN_CANCEL: RequestMethod<DesktopAcpRunCancelParams, DesktopAcpRunCancelResult> =
        RequestMethod("desktop/acp/runs/cancel", DesktopAcpRunCancelParams.serializer(), DesktopAcpRunCancelResult.serializer())
    val PERMISSION_RESPOND: RequestMethod<DesktopAcpPermissionRespondParams, DesktopAcpPermissionRespondResult> =
        RequestMethod("desktop/acp/runs/permission", DesktopAcpPermissionRespondParams.serializer(), DesktopAcpPermissionRespondResult.serializer())
}

@Serializable
data class DesktopAcpAgentDto(
    val id: String,
    val label: String = "",
    val command: List<String> = emptyList(),
    val cwd: String? = null,
    val envKeys: List<String> = emptyList(),
    val mode: String? = null,
    val enabled: Boolean = true,
)

@Serializable
data class DesktopAcpAgentSaveParams(
    val id: String,
    val label: String = "",
    val command: List<String> = emptyList(),
    val cwd: String? = null,
    val env: Map<String, String> = emptyMap(),
    val mode: String? = null,
    val enabled: Boolean = true,
)

@Serializable
data class DesktopAcpAgentDeleteParams(val id: String)

@Serializable
data class DesktopAcpAgentDeleteResult(val deleted: Boolean)

@Serializable
data class DesktopAcpAgentsListResult(
    val agents: List<DesktopAcpAgentDto> = emptyList(),
    val serverCommandHint: String = "",
)

@Serializable
data class DesktopAcpPermissionOptionDto(
    val optionId: String,
    val name: String,
    val kind: String = "",
)

@Serializable
data class DesktopAcpPendingPermissionDto(
    val requestId: String,
    val title: String = "",
    val toolName: String = "",
    val kind: String = "",
    val options: List<DesktopAcpPermissionOptionDto> = emptyList(),
)

@Serializable
data class DesktopAcpToolCallDto(
    val callId: String,
    val title: String = "",
    val kind: String = "",
    val status: String = "",
    val output: String = "",
)

@Serializable
data class DesktopAcpRunDto(
    val runId: String,
    val agentId: String,
    val agentLabel: String = "",
    val acpSessionId: String? = null,
    val prompt: String = "",
    val status: String = "RUNNING",
    val outputText: String = "",
    val thoughtText: String = "",
    val toolCalls: List<DesktopAcpToolCallDto> = emptyList(),
    val planSteps: List<String> = emptyList(),
    val pendingPermission: DesktopAcpPendingPermissionDto? = null,
    val stopReason: String? = null,
    val error: String? = null,
    val startedAtMillis: Long = 0L,
    val finishedAtMillis: Long? = null,
)

@Serializable
data class DesktopAcpRunStartParams(
    val agentId: String,
    val prompt: String,
    val sessionId: String? = null,
    val cwd: String? = null,
    val mode: String? = null,
)

@Serializable
data class DesktopAcpRunCancelParams(val runId: String)

@Serializable
data class DesktopAcpRunCancelResult(val cancelled: Boolean)

@Serializable
data class DesktopAcpPermissionRespondParams(
    val runId: String,
    val requestId: String,
    val optionId: String? = null,
    val cancelled: Boolean = false,
)

@Serializable
data class DesktopAcpPermissionRespondResult(val accepted: Boolean)

@Serializable
data class DesktopAcpRunsListResult(val runs: List<DesktopAcpRunDto> = emptyList())
