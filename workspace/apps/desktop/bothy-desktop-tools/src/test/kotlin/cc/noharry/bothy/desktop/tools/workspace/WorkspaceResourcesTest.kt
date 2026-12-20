@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.workspace

import cc.noharry.agent.spi.SandboxMode
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.bothy.desktop.tools.process.DesktopProcessToolProvider
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceResourcesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun reusesExactProviderIdentitiesWithinWorkspaceAndIsolatesSiblingWorkspaces() = runBlocking {
        val rootA = temp.newFolder("ws-a").toPath()
        val rootB = temp.newFolder("ws-b").toPath()
        val home = temp.newFolder("bothy-home").toPath()
        Files.writeString(rootA.resolve("marker.txt"), "from-workspace-A\n")
        Files.writeString(rootB.resolve("marker.txt"), "from-workspace-B\n")

        val resA = createResources("ws-a", rootA, home)
        val resB = createResources("ws-b", rootB, home)
        try {
            assertSame(resA.toolProviders(), resA.toolProviders())
            assertSame(resA.patchToolProvider, resA.toolProviders().first { it === resA.patchToolProvider })
            assertNotSame(resA.patchToolProvider, resB.patchToolProvider)
            assertNotSame(resA.processManager, resB.processManager)

            val readA = resA.workspaceToolProvider.callTool(
                DesktopWorkspaceToolProvider.TOOL_READ_FILE,
                """{"path":"marker.txt"}""",
                ctx("sess-a"),
            )
            val readB = resB.workspaceToolProvider.callTool(
                DesktopWorkspaceToolProvider.TOOL_READ_FILE,
                """{"path":"marker.txt"}""",
                ctx("sess-b"),
            )
            assertTrue(readA.success)
            assertTrue(readB.success)
            assertTrue(readA.resultJson.contains("from-workspace-A"))
            assertTrue(readB.resultJson.contains("from-workspace-B"))
        } finally {
            resA.close()
            resB.close()
        }
    }

    @Test
    fun patchMutationsAreStrictlyIsolatedBetweenSiblingWorkspaces() = runBlocking {
        val rootA = temp.newFolder("patch-a").toPath()
        val rootB = temp.newFolder("patch-b").toPath()
        val home = temp.newFolder("bothy-home-patch").toPath()
        Files.writeString(rootA.resolve("shared.txt"), "initial\n")
        Files.writeString(rootB.resolve("shared.txt"), "initial\n")

        val resA = createResources("patch-a", rootA, home)
        val resB = createResources("patch-b", rootB, home)
        try {
            val patch = "*** Begin Patch\n*** Update File: shared.txt\n@@\n-initial\n+edited-in-A\n*** End Patch"
            val result = requireNotNull(resA.patchToolProvider).callTool(
                "apply_patch",
                """{"patch":${jsonEscape(patch)}}""",
                ctx("sess-a"),
            )
            assertTrue("apply_patch failed: ${result.resultJson}", result.success)
            assertEquals("edited-in-A\n", Files.readString(rootA.resolve("shared.txt")))
            assertEquals("initial\n", Files.readString(rootB.resolve("shared.txt")))
        } finally {
            resA.close()
            resB.close()
        }
    }

    @Test
    fun closingOneWorkspaceTerminatesOnlyItsOwnBackgroundProcesses() = runBlocking {
        val rootA = temp.newFolder("proc-a").toPath()
        val rootB = temp.newFolder("proc-b").toPath()
        val home = temp.newFolder("bothy-home-proc").toPath()
        val resA = createResources(WorkspaceResources.PRIMARY_WORKSPACE_ID, rootA, home)
        val resB = createResources("proc-b", rootB, home)
        try {
            val procA = requireNotNull(resA.processToolProvider)
            val procB = requireNotNull(resB.processToolProvider)
            val startA = procA.callTool(
                DesktopProcessToolProvider.TOOL_EXEC,
                """{"command":"sleep 30","yield_ms":100}""",
                ctx("sess-a"),
            )
            val startB = procB.callTool(
                DesktopProcessToolProvider.TOOL_EXEC,
                """{"command":"sleep 30","yield_ms":100}""",
                ctx("sess-b"),
            )
            assertTrue("exec A failed: ${startA.resultJson}", startA.success)
            assertTrue("exec B failed: ${startB.resultJson}", startB.success)
            assertTrue("Primary workspace must keep proc-1 id: ${startA.resultJson}", startA.resultJson.contains("\"proc-1\""))
            assertTrue("Worktree must scope process id: ${startB.resultJson}", startB.resultJson.contains("\"proc-proc-b-1\""))
            assertTrue(resA.hasRunningProcesses())
            assertTrue(resB.hasRunningProcesses())

            resA.close()
            assertFalse("Closed workspace A must terminate its own processes", resA.hasRunningProcesses())
            assertTrue("Closing workspace A must not disturb workspace B processes", resB.hasRunningProcesses())
        } finally {
            resA.close()
            resB.close()
        }
    }

    @Test
    fun supportsDisablingOptionalPatchAndShellProviders() {
        val root = temp.newFolder("readonly-ws").toPath()
        val home = temp.newFolder("bothy-home-ro").toPath()
        val res = WorkspaceResources.create(
            WorkspaceResourcesConfig(
                workspaceId = "readonly",
                workspaceRoot = root,
                enablePatchTool = false,
                enableShellTools = false,
                bothyHome = home,
            ),
        )
        res.use {
            assertEquals(1, it.toolProviders().size)
            assertNotNull(it.workspaceToolProvider)
            assertEquals(null, it.patchToolProvider)
            assertEquals(null, it.processManager)
            assertEquals(null, it.processToolProvider)
            assertFalse(it.hasRunningProcesses())
        }
    }

    @Test
    fun supportsLongRunningProcessTimeoutAndCrossSessionTasksListKillHelpers() = runBlocking {
        val root = temp.newFolder("ws-tasks").toPath()
        val home = temp.newFolder("bothy-home-tasks").toPath()
        val policy = cc.noharry.bothy.desktop.tools.process.DesktopProcessPolicy(root, sandboxMode = SandboxMode.OFF)
        assertTrue("maxTimeoutMillis should support long-running dev servers (>= 1h)", policy.maxTimeoutMillis >= 3_600_000L)

        createResources(WorkspaceResources.PRIMARY_WORKSPACE_ID, root, home).use { res ->
            val mgr = requireNotNull(res.processManager)
            val quick = mgr.execCommand("sess-1", "echo done", yieldMillis = 2_000L, timeoutMillis = 1_800_000L)
            assertEquals("exited", quick.status)
            val bg = mgr.execCommand("sess-2", "sleep 30", yieldMillis = 80L, timeoutMillis = 3_600_000L)
            assertEquals("running", bg.status)

            val all = res.listProcesses(ownerSessionId = null, includeExited = true)
            assertEquals(2, all.size)
            assertEquals(setOf("sess-1", "sess-2"), all.map { it.ownerSessionId }.toSet())

            val activeOnly = res.listProcesses(ownerSessionId = null, includeExited = false)
            assertEquals(listOf(bg.sessionId), activeOnly.map { it.sessionId })
            assertEquals("sess-2", activeOnly.single().ownerSessionId)

            val killed = requireNotNull(res.killProcess(bg.sessionId, ownerSessionId = null))
            assertEquals("killed", killed.status)
            assertTrue(res.listProcesses(ownerSessionId = null, includeExited = false).isEmpty())
        }
    }

    private fun createResources(id: String, root: Path, home: Path): WorkspaceResources =
        WorkspaceResources.create(
            WorkspaceResourcesConfig(
                workspaceId = id,
                workspaceRoot = root,
                sandboxMode = SandboxMode.OFF,
                bothyHome = home,
            ),
        )

    private fun ctx(sessionId: String): ToolCallContext =
        ToolCallContext(sessionId = sessionId, runId = "run-1", requestId = "req-1")

    private fun jsonEscape(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
}
