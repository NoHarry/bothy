@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.mcp

import android.content.Context
import android.util.Log
import cc.noharry.agent.appserver.plugin.AppServerPlugin
import cc.noharry.agent.appserver.plugin.PluginRegistrar
import cc.noharry.agent.appserver.plugin.PluginRuntimeBridge
import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.appserver.protocol.McpToolPreview
import cc.noharry.agent.appserver.protocol.McpToolsView
import cc.noharry.agent.appserver.protocol.text
import cc.noharry.agent.mcp.McpHttpClient
import cc.noharry.agent.mcp.McpToolProvider
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolProvider
import cc.noharry.agent.spi.ToolProviderStatus
import cc.noharry.bothy.server.BuildConfig
import cc.noharry.bothy.server.model.BothyHttpSupport
import cc.noharry.bothy.server.tools.BothyRuns
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val TAG = "BothyMcpPlugin"
private const val MCP_LIST_TIMEOUT_MS = 10_000L

internal fun qualifyMcpToolName(serverId: String, rawToolName: String): String {
    val prefix = "mcp__${serverId}__"
    return if (rawToolName.startsWith(prefix)) rawToolName else "$prefix$rawToolName"
}

/**
 * Dynamic HTTP MCP [ToolProvider] bridging all enabled servers stored in [loadMcpServers] / [McpSecrets]
 * into KMP 1.0 `AppServer` turns without requiring a server restart when `mcp/save`, `mcp/setEnabled`,
 * or `mcp/delete` is called.
 */
internal class DynamicMcpToolProvider(
    private val serversLoader: () -> List<McpServer>,
    private val headersLoader: (String) -> Map<String, String>,
    private val queryLoader: (String) -> Map<String, String>,
    private val providerFactory: (McpServer, Map<String, String>, Map<String, String>) -> ManagedMcpEntry,
) : ToolProvider, AutoCloseable {
    constructor(context: Context) : this(
        serversLoader = { loadMcpServers(context.applicationContext ?: context) },
        headersLoader = { id -> McpSecrets.requestHeaders(context.applicationContext ?: context, id) },
        queryLoader = { id -> McpSecrets.requestQuery(context.applicationContext ?: context, id) },
        providerFactory = { server, headers, query ->
            val app = context.applicationContext ?: context
            val client = McpHttpClient(
                url = server.url,
                headers = { headers },
                http = BothyHttpSupport.httpTransport(app),
                clientName = app.packageName,
                clientVersion = BuildConfig.VERSION_NAME,
                query = { query },
                messages = ScreenMcpMessages(app),
            )
            val provider = McpToolProvider(
                client = client,
                serverId = server.id,
                displayName = server.label,
            )
            ManagedMcpEntry(provider = provider, closeResource = {
                runCatching { provider.close() }
                runCatching { client.close() }
            })
        },
    )

    internal data class ManagedMcpEntry(
        val provider: ToolProvider,
        val closeResource: () -> Unit = {},
    )

    private data class EndpointKey(
        val url: String,
        val headers: Map<String, String>,
        val query: Map<String, String>,
    )

    private data class ActiveEntry(
        val server: McpServer,
        val key: EndpointKey,
        val managed: ManagedMcpEntry,
    )

    override val providerId: String = PROVIDER_ID
    override val displayName: String = "MCP Servers"
    override val providerConcurrency: ProviderConcurrencyDeclaration = ProviderConcurrencyDeclaration.threadSafe()

    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, ActiveEntry>()
    private val toolRoutes = ConcurrentHashMap<String, Pair<String, String>>()

    override suspend fun initialize(context: ToolInitializeContext): ToolInitializeResult =
        ToolInitializeResult.connected("Dynamic MCP bridge ready.")

    override suspend fun listTools(): List<ToolDescriptor> {
        val active = syncEntries()
        val combined = mutableListOf<ToolDescriptor>()
        val nextRoutes = LinkedHashMap<String, Pair<String, String>>()
        for (entry in active) {
            val initCtx = ToolInitializeContext(
                sessionId = "mcp-sync",
                runId = "mcp-list-${entry.server.id}",
                requestId = "mcp-list",
            )
            val listed = try {
                withTimeoutOrNull(MCP_LIST_TIMEOUT_MS) {
                    val initRes = entry.managed.provider.initialize(initCtx)
                    if (initRes.status == ToolProviderStatus.CONNECTED) {
                        entry.managed.provider.listTools()
                    } else {
                        Log.w(TAG, "MCP server '${entry.server.id}' not connected: ${initRes.message}")
                        emptyList()
                    }
                } ?: run {
                    Log.w(TAG, "MCP server '${entry.server.id}' timed out listing tools")
                    emptyList()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "MCP server '${entry.server.id}' failed listing tools: ${error.javaClass.simpleName}")
                emptyList()
            }
            for (raw in listed) {
                val qualified = qualifyMcpToolName(entry.server.id, raw.name)
                nextRoutes[qualified] = entry.server.id to raw.name
                combined += BothyRuns.describeTool(raw.copy(name = qualified))
            }
        }
        toolRoutes.clear()
        toolRoutes.putAll(nextRoutes)
        return combined
    }

    override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
        val activeById = syncEntries().associateBy { it.server.id }
        val route = toolRoutes[toolName] ?: parseQualifiedRoute(toolName, activeById.keys)
            ?: return mcpError("UNKNOWN_TOOL", "Unknown MCP tool '$toolName'.")
        val (serverId, rawToolName) = route
        val entry = activeById[serverId]
            ?: return mcpError("SERVER_UNAVAILABLE", "MCP server '$serverId' is disabled or removed.")
        val initRes = entry.managed.provider.initialize(
            ToolInitializeContext(context.sessionId, context.runId, context.requestId),
        )
        if (initRes.status != ToolProviderStatus.CONNECTED) {
            return mcpError("SERVER_UNAVAILABLE", initRes.message ?: "MCP server '$serverId' failed to connect.")
        }
        return entry.managed.provider.callTool(rawToolName, argumentsJson, context)
    }

    override fun close() {
        val snapshot = synchronized(entries) {
            val copy = entries.values.toList()
            entries.clear()
            copy
        }
        toolRoutes.clear()
        snapshot.forEach { runCatching { it.managed.closeResource() } }
    }

    private suspend fun syncEntries(): List<ActiveEntry> {
        val enabled = serversLoader().filter { it.enabled && it.kind == McpServerKind.HTTP && it.url.isNotBlank() }
        val toClose = mutableListOf<ActiveEntry>()
        val active = mutex.withLock {
            synchronized(entries) {
                val desiredIds = enabled.mapTo(LinkedHashSet()) { it.id }
                val staleIds = entries.keys.filter { it !in desiredIds }
                for (id in staleIds) {
                    entries.remove(id)?.let(toClose::add)
                }
                for (server in enabled) {
                    val headers = headersLoader(server.id)
                    val query = queryLoader(server.id)
                    val key = EndpointKey(server.url.trim(), headers, query)
                    val current = entries[server.id]
                    if (current == null || current.key != key || current.server.label != server.label) {
                        current?.let(toClose::add)
                        val managed = providerFactory(server, headers, query)
                        entries[server.id] = ActiveEntry(server, key, managed)
                    }
                }
                entries.values.toList()
            }
        }
        toClose.forEach { runCatching { it.managed.closeResource() } }
        return active
    }

    private fun parseQualifiedRoute(toolName: String, activeServerIds: Set<String>): Pair<String, String>? {
        if (!toolName.startsWith("mcp__")) return null
        val rest = toolName.removePrefix("mcp__")
        for (serverId in activeServerIds.sortedByDescending { it.length }) {
            val prefix = "${serverId}__"
            if (rest.startsWith(prefix)) {
                val raw = rest.removePrefix(prefix)
                if (raw.isNotEmpty()) return serverId to raw
            }
        }
        return null
    }

    private fun mcpError(code: String, message: String): ToolCallResult = ToolCallResult(
        success = false,
        resultJson = buildJsonObject {
            put("ok", false)
            put("code", code)
            put("message", message)
        }.toString(),
    )

    companion object {
        const val PROVIDER_ID: String = "bothy_mcp"
    }
}

internal suspend fun previewMcpServerTools(context: Context, serverId: String): McpToolsView {
    val app = context.applicationContext ?: context
    val server = loadMcpServers(app).firstOrNull { it.id == serverId }
        ?: return McpToolsView(tools = emptyList())
    val endpoint = McpEndpoint(
        url = server.url,
        headers = McpSecrets.requestHeaders(app, server.id),
        query = McpSecrets.requestQuery(app, server.id),
    )
    val listing = probeMcpEndpoint(app, endpoint)
    val problem = listing.problem
    return if (problem != null) {
        McpToolsView(unavailable = text(problem))
    } else {
        McpToolsView(
            tools = listing.tools.map { tool ->
                McpToolPreview(
                    name = tool.name,
                    title = tool.title ?: tool.name,
                    description = tool.description,
                )
            },
        )
    }
}

/**
 * First-party KMP 1.0 plugin exposing all user- and harness-configured HTTP MCP servers (`mcp/save`)
 * dynamically as `mcp__<serverId>__<tool>` tools on every turn.
 */
internal class BothyMcpPlugin(private val context: Context) : AppServerPlugin {
    override val pluginId: String = PLUGIN_ID

    private val provider = DynamicMcpToolProvider(context.applicationContext ?: context)

    override suspend fun register(registrar: PluginRegistrar, runtimeBridge: PluginRuntimeBridge) {
        registrar.addToolProvider(provider)
    }

    override suspend fun onShutdown() {
        provider.close()
    }

    companion object {
        const val PLUGIN_ID: String = "bothy-mcp"
    }
}
