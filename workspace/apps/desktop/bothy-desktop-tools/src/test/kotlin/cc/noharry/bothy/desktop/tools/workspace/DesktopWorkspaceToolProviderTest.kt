@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.workspace

import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import cc.noharry.bothy.desktop.tools.patch.PatchErrorCodes
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopWorkspaceToolProviderTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val ctx = ToolCallContext(sessionId = "s-ws", runId = "r-1", requestId = "req-1")

    @Test
    fun readFilePaginatesPast256KiBWithAccurateTotals() = runBlocking {
        val root = temp.newFolder("ws-large-read").toPath()
        val totalLines = 6_000
        val payload = buildString {
            for (i in 1..totalLines) append("line-").append(i).append("-").append("x".repeat(56)).append('\n')
        }
        assertTrue("Test file must exceed 256 KiB", payload.length > 350_000)
        Files.writeString(root.resolve("big.txt"), payload)

        val ws = DesktopWorkspaceToolProvider(WorkspacePathGuard(root), "")
        val midObj = Json.parseToJsonElement(
            ws.callTool(DesktopWorkspaceToolProvider.TOOL_READ_FILE, """{"path":"big.txt","start_line":5500,"limit":10}""", ctx).resultJson,
        ).jsonObject
        assertEquals(5500, midObj["start_line"]!!.jsonPrimitive.int)
        assertEquals(5509, midObj["end_line"]!!.jsonPrimitive.int)
        assertEquals(totalLines, midObj["total_lines"]!!.jsonPrimitive.int)
        assertTrue(midObj["truncated"]!!.jsonPrimitive.boolean)
        assertNotNull("read_file must expose VFS revision", midObj["revision"]?.jsonPrimitive?.content)
        val content = midObj["content"]!!.jsonPrimitive.content
        assertTrue(content.contains("5500: line-5500-") && content.contains("5509: line-5509-"))

        val tailObj = Json.parseToJsonElement(
            ws.callTool(DesktopWorkspaceToolProvider.TOOL_READ_FILE, """{"path":"big.txt","start_line":5995,"limit":20}""", ctx).resultJson,
        ).jsonObject
        assertEquals(totalLines, tailObj["end_line"]!!.jsonPrimitive.int)
        assertEquals(totalLines, tailObj["total_lines"]!!.jsonPrimitive.int)
        assertFalse("Reading through final line must set truncated=false", tailObj["truncated"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun readFileRevisionWorksEndToEndWithEditFileExpectedRevision() = runBlocking {
        val root = temp.newFolder("ws-rev-e2e").toPath()
        Files.writeString(root.resolve("doc.txt"), "alpha\nbeta\ngamma\n")
        val guard = WorkspacePathGuard(root)
        val ws = DesktopWorkspaceToolProvider(guard, "")
        val patch = ApplyPatchToolProvider(guard)

        val readObj = Json.parseToJsonElement(
            ws.callTool(DesktopWorkspaceToolProvider.TOOL_READ_FILE, """{"path":"doc.txt"}""", ctx).resultJson,
        ).jsonObject
        val rev = requireNotNull(readObj["revision"]?.jsonPrimitive?.content)

        val editOk = patch.callTool(
            "edit_file",
            """{"path":"doc.txt","old_string":"beta","new_string":"BETA","expected_revision":"$rev"}""",
            ctx,
        )
        assertTrue("edit_file must accept revision from read_file: ${editOk.resultJson}", editOk.success)

        val editStale = patch.callTool(
            "edit_file",
            """{"path":"doc.txt","old_string":"gamma","new_string":"GAMMA","expected_revision":"$rev"}""",
            ctx,
        )
        assertFalse("Stale read_file revision must be rejected", editStale.success)
        assertEquals(
            PatchErrorCodes.PATCH_CONCURRENT_MODIFICATION,
            Json.parseToJsonElement(editStale.resultJson).jsonObject["code"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun grepIncludesContextBeforeAndAfterWhenContextLinesPositive() = runBlocking {
        val root = temp.newFolder("ws-grep-ctx").toPath()
        Files.writeString(
            root.resolve("sample.kt"),
            "line1\nline2\nMATCH_TARGET\nline4\nline5\n",
        )
        val ws = DesktopWorkspaceToolProvider(WorkspacePathGuard(root), "")

        val withCtx = ws.callTool(
            DesktopWorkspaceToolProvider.TOOL_GREP,
            """{"pattern":"MATCH_TARGET","context_lines":2}""",
            ctx,
        )
        assertTrue(withCtx.success)
        val match = Json.parseToJsonElement(withCtx.resultJson).jsonObject["matches"]!!.jsonArray.single().jsonObject
        assertEquals(3, match["line"]!!.jsonPrimitive.int)
        assertEquals(listOf("line1", "line2"), match["context_before"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("line4", "line5"), match["context_after"]!!.jsonArray.map { it.jsonPrimitive.content })

        val noCtx = ws.callTool(DesktopWorkspaceToolProvider.TOOL_GREP, """{"pattern":"MATCH_TARGET"}""", ctx)
        assertTrue(noCtx.success)
        val bare = Json.parseToJsonElement(noCtx.resultJson).jsonObject["matches"]!!.jsonArray.single().jsonObject
        assertFalse(bare.containsKey("context_before"))
        assertFalse(bare.containsKey("context_after"))
    }

    @Test
    fun externalReadOnlyModeReadsHostFilesWhileBlockingProtectedPathsAndWrites() = runBlocking {
        val root = temp.newFolder("ws-ext").toPath()
        val extDir = temp.newFolder("ext-host").toPath()
        val protectedDir = temp.newFolder("protected-storage").toPath()
        val extFile = extDir.resolve("nginx.conf")
        val secretFile = protectedDir.resolve("provider-keys.env")
        Files.writeString(extFile, "worker_processes auto;\nlisten 8080;\n")
        Files.writeString(secretFile, "SECRET=top-secret\n")

        val guard = WorkspacePathGuard(root, protectedRoots = setOf(protectedDir))
        val ws = DesktopWorkspaceToolProvider(guard, "", allowExternalReadOnly = true)
        val patch = ApplyPatchToolProvider(guard)

        val readExt = ws.callTool(DesktopWorkspaceToolProvider.TOOL_READ_FILE, """{"path":"${extFile.toAbsolutePath()}"}""", ctx)
        assertTrue("External read_file must succeed when allowExternalReadOnly=true: ${readExt.resultJson}", readExt.success)
        assertTrue(readExt.resultJson.contains("listen 8080;"))

        val listExt = ws.callTool(DesktopWorkspaceToolProvider.TOOL_LIST_DIR, """{"path":"${extDir.toAbsolutePath()}"}""", ctx)
        assertTrue("External list_dir must succeed: ${listExt.resultJson}", listExt.success)
        assertTrue(listExt.resultJson.contains("nginx.conf"))

        val grepExt = ws.callTool(DesktopWorkspaceToolProvider.TOOL_GREP, """{"path":"${extDir.toAbsolutePath()}","pattern":"8080"}""", ctx)
        assertTrue("External grep must succeed: ${grepExt.resultJson}", grepExt.success)
        assertTrue(grepExt.resultJson.contains("listen 8080;"))

        val readProtected = ws.callTool(DesktopWorkspaceToolProvider.TOOL_READ_FILE, """{"path":"${secretFile.toAbsolutePath()}"}""", ctx)
        assertFalse("Protected storage paths must remain forbidden", readProtected.success)
        assertTrue(readProtected.resultJson.contains("PATH_PROTECTED"))

        val writeExt = patch.callTool("write_file", """{"path":"${extFile.toAbsolutePath()}","content":"pwned"}""", ctx)
        assertFalse("Writes outside workspace must remain forbidden", writeExt.success)
    }
}
