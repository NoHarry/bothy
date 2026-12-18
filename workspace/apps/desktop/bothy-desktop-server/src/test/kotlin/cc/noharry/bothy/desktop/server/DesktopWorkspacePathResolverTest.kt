@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.kit.workspace.WorkspacePathOperation
import cc.noharry.agent.kit.workspace.WorkspacePathResolution
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathCodes
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.workspace.DesktopWorkspacePathResolver
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopWorkspacePathResolverTest {
    @JvmField
    @Rule
    val temp = TemporaryFolder()

    @Test
    fun resolvesOmittedRuntimeMountsAndWorkspaceAliasesWithTypedRejections() {
        val root = temp.newFolder("resolver-ws").toPath()
        Files.writeString(root.resolve("note.txt"), "hello\n")

        val guard = WorkspacePathGuard(root)
        val resolver = DesktopWorkspacePathResolver(guard)

        assertEquals(WorkspacePathResolution.Resolved("/workspace"), resolver.resolve(null, WorkspacePathOperation.LIST))
        assertEquals(WorkspacePathResolution.Resolved("/workspace"), resolver.resolve("", WorkspacePathOperation.SEARCH))
        assertTrue(resolver.resolve(null, WorkspacePathOperation.READ) is WorkspacePathResolution.Rejected)
        assertEquals(WorkspacePathResolution.Resolved("/"), resolver.resolve("/", WorkspacePathOperation.LIST))
        assertEquals(WorkspacePathResolution.Resolved("/AGENTS.md"), resolver.resolve("/AGENTS.md", WorkspacePathOperation.READ))
        assertEquals(
            WorkspacePathResolution.Resolved("/.agents/skills/index.json"),
            resolver.resolve("/.agents/skills/index.json", WorkspacePathOperation.READ),
        )
        assertEquals(WorkspacePathResolution.Resolved("/mcp/tools"), resolver.resolve("/mcp/tools", WorkspacePathOperation.LIST))
        assertEquals(WorkspacePathResolution.Resolved("/workspace/note.txt"), resolver.resolve("note.txt", WorkspacePathOperation.READ))
        assertEquals(WorkspacePathResolution.Resolved("/workspace/note.txt"), resolver.resolve("./note.txt", WorkspacePathOperation.READ))
        assertEquals(WorkspacePathResolution.Resolved("/workspace/note.txt"), resolver.resolve("/workspace/note.txt", WorkspacePathOperation.READ))
        assertEquals(
            WorkspacePathResolution.Resolved("/workspace/note.txt"),
            resolver.resolve(guard.canonicalRoot.resolve("note.txt").toString(), WorkspacePathOperation.READ),
        )

        val rejectedOutside = resolver.resolve("/etc/hosts", WorkspacePathOperation.READ) as WorkspacePathResolution.Rejected
        assertEquals(WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE, rejectedOutside.code)
        assertNotNull(rejectedOutside.hint)

        val rejectedTraversal = resolver.resolve("/mcp/../etc", WorkspacePathOperation.READ) as WorkspacePathResolution.Rejected
        assertEquals(WorkspacePathCodes.PATH_TRAVERSAL, rejectedTraversal.code)

        val rejectedSyntax = resolver.resolve("/mcp/bad\\path", WorkspacePathOperation.READ) as WorkspacePathResolution.Rejected
        assertEquals(WorkspacePathCodes.PATH_INVALID_SYNTAX, rejectedSyntax.code)
    }
}
