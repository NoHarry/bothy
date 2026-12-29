@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.mcp

import cc.noharry.agent.appserver.protocol.McpServer
import cc.noharry.agent.appserver.protocol.McpServerKind
import cc.noharry.agent.spi.ProviderConcurrencyDeclaration
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolCallResult
import cc.noharry.agent.spi.ToolDescriptor
import cc.noharry.agent.spi.ToolInitializeContext
import cc.noharry.agent.spi.ToolInitializeResult
import cc.noharry.agent.spi.ToolProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BothyMcpPluginTest {
    private fun fakeMcpEntry(
        server: McpServer,
        calls: MutableList<Pair<String, String>>,
        closedIds: MutableList<String>,
    ): DynamicMcpToolProvider.ManagedMcpEntry {
        val fake = object : ToolProvider {
            override val providerId: String = server.id
            override val displayName: String = server.label
            override val providerConcurrency = ProviderConcurrencyDeclaration.threadSafe()
            override suspend fun initialize(context: ToolInitializeContext) = ToolInitializeResult.connected()
            override suspend fun listTools() = listOf(
                ToolDescriptor(
                    name = "set_temp",
                    description = "Set temperature",
                    inputSchemaJson = """{"type":"object","properties":{"c":{"type":"number"}}}""",
                ),
            )
            override suspend fun callTool(toolName: String, argumentsJson: String, context: ToolCallContext): ToolCallResult {
                calls += "${server.id}:$toolName" to argumentsJson
                return ToolCallResult(success = true, resultJson = """{"ok":true,"server":"${server.id}"}""")
            }
        }
        return DynamicMcpToolProvider.ManagedMcpEntry(
            provider = fake,
            closeResource = { closedIds += server.id },
        )
    }

    @Test
    fun dynamicallyListsRoutesAndClosesHttpMcpServers() = runBlocking {
        var configured = listOf(
            McpServer(id = "cabin", label = "Cabin", kind = McpServerKind.HTTP, enabled = true, url = "http://127.0.0.1:8790/cabin/mcp"),
            McpServer(id = "disabled_srv", label = "Disabled", kind = McpServerKind.HTTP, enabled = false, url = "http://127.0.0.1:8790/off"),
        )
        val closedIds = mutableListOf<String>()
        val calls = mutableListOf<Pair<String, String>>()
        val provider = DynamicMcpToolProvider(
            serversLoader = { configured },
            headersLoader = { emptyMap() },
            queryLoader = { emptyMap() },
            providerFactory = { server, _, _ -> fakeMcpEntry(server, calls, closedIds) },
        )

        assertEquals(listOf("mcp__cabin__set_temp"), provider.listTools().map { it.name })
        val callRes = provider.callTool("mcp__cabin__set_temp", """{"c":22}""", ToolCallContext("s1", "sp1", "r1"))
        assertTrue(callRes.success)
        assertEquals(listOf("cabin:set_temp" to """{"c":22}"""), calls)

        // Adding a second server and disabling cabin immediately updates tools and closes stale client.
        configured = listOf(
            McpServer(id = "tau2_airline", label = "Tau2", kind = McpServerKind.HTTP, enabled = true, url = "http://127.0.0.1:9999/mcp"),
        )
        assertEquals(listOf("mcp__tau2_airline__set_temp"), provider.listTools().map { it.name })
        assertEquals(listOf("cabin"), closedIds)

        val removedCall = provider.callTool("mcp__cabin__set_temp", "{}", ToolCallContext("s1", "sp2", "r2"))
        assertFalse(removedCall.success)

        provider.close()
        assertEquals(listOf("cabin", "tau2_airline"), closedIds)
    }
}
