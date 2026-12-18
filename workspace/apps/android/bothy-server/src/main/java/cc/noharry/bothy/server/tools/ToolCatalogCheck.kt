@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.tools

import android.content.Context
import cc.noharry.agent.appserver.protocol.Finding
import cc.noharry.agent.appserver.protocol.McpProviderState
import cc.noharry.agent.appserver.protocol.finding
import cc.noharry.agent.appserver.protocol.listing
import cc.noharry.agent.appserver.protocol.parts
import cc.noharry.agent.device.DeviceCalendarMcpProvider
import cc.noharry.agent.device.DeviceMediaMcpProvider
import cc.noharry.agent.device.DeviceNotificationMcpProvider
import cc.noharry.agent.device.appserver.DEVICE_CALENDAR_TOOL_SERVER
import cc.noharry.agent.device.appserver.DEVICE_MEDIA_TOOL_SERVER
import cc.noharry.agent.device.appserver.DEVICE_NOTIFICATIONS_TOOL_SERVER
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.bothy.protocol.BothyFindingCode
import cc.noharry.bothy.server.evidence.CheckResult
import cc.noharry.bothy.server.evidence.CheckState
import cc.noharry.bothy.server.mcp.DEBUG_MCP_PROVIDER_TOOLS_JSON
import cc.noharry.bothy.server.mcp.loadMcpProviders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * 检查 → 工具目录: lists each enabled MCP/device tool source and its discovered tool count + prompt groups.
 */
internal suspend fun checkToolCatalog(context: Context): CheckResult {
    val enabled = loadMcpProviders(context).filter { it.enabled }
    val counts = enabled.map { p -> p to countProviderTools(context, p) }
    val sourceFindings = counts.map { (p, count) ->
        val desc = if (count < 0) finding(BothyFindingCode.TOOLS_SOURCE_UNREACHABLE)
        else Finding(BothyFindingCode.TOOLS_COUNT, listOf(count.toString()), count = count)
        Finding(BothyFindingCode.TOOLS_SOURCE_LINE, listOf(p.label), listOf(desc))
    }
    val groups = counts.filter { it.second > 0 }.map { (p, count) ->
        Finding(BothyFindingCode.TOOLS_GROUP_LINE, listOf(p.id, count.toString()))
    }
    val found = listOfNotNull(
        if (sourceFindings.isEmpty()) finding(BothyFindingCode.TOOLS_NO_SOURCES) else listing(sourceFindings),
        if (groups.isNotEmpty()) Finding(BothyFindingCode.TOOLS_GROUPS, listOf(groups.size.toString()), listOf(listing(groups)), count = groups.size) else null,
        if (LastPrompt.text.isBlank()) finding(BothyFindingCode.TOOLS_NO_PROMPT_YET) else null,
    )
    val state = when {
        counts.any { it.second < 0 } -> CheckState.WARN
        counts.isEmpty() -> CheckState.OFF
        else -> CheckState.OK
    }
    return CheckResult(state, parts(*found.toTypedArray()))
}

private suspend fun countProviderTools(context: Context, provider: McpProviderState): Int = when (provider.id) {
    DEBUG_MCP_PROVIDER_TOOLS_JSON -> countPackagedToolsJson(context)
    DEVICE_CALENDAR_TOOL_SERVER -> runCatching { DeviceCalendarMcpProvider(context).listTools().size }.getOrDefault(-1)
    DEVICE_NOTIFICATIONS_TOOL_SERVER -> runCatching {
        DeviceNotificationMcpProvider(context, channelName = context.applicationInfo.loadLabel(context.packageManager).toString()).listTools().size
    }.getOrDefault(-1)
    DEVICE_MEDIA_TOOL_SERVER -> runCatching { DeviceMediaMcpProvider(context).listTools().size }.getOrDefault(-1)
    else -> 0
}

private fun countPackagedToolsJson(context: Context): Int = runCatching {
    val raw = context.assets.open("mcp/tools.json").bufferedReader().use { it.readText() }
    val elem = Json.parseToJsonElement(raw)
    (elem as? kotlinx.serialization.json.JsonArray)?.size
        ?: elem.jsonObject["result"]?.jsonObject?.get("tools")?.jsonArray?.size
        ?: elem.jsonObject["tools"]?.jsonArray?.size
        ?: 0
}.getOrDefault(0)
