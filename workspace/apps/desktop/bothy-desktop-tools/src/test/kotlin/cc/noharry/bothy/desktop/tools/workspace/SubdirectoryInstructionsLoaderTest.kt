@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.workspace

import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathGuard
import cc.noharry.bothy.desktop.tools.patch.ApplyPatchToolProvider
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SubdirectoryInstructionsLoaderTest {
    @JvmField @Rule val temp = TemporaryFolder()

    @Test
    fun readEditWriteAndApplyPatchAttachUnseenSubdirInstructionsOncePerSession() = runBlocking {
        val ws = temp.newFolder("ws-subdir").toPath()
        Files.writeString(ws.resolve("AGENTS.md"), "root instructions", StandardCharsets.UTF_8)
        Files.writeString(ws.resolve("README.md"), "root readme\n", StandardCharsets.UTF_8)
        val pkgDir = Files.createDirectories(ws.resolve("packages/web/src"))
        Files.writeString(ws.resolve("packages/AGENTS.md"), "packages rule", StandardCharsets.UTF_8)
        Files.writeString(ws.resolve("packages/web/AGENT.md"), "web agent rule", StandardCharsets.UTF_8)
        Files.writeString(pkgDir.resolve("CLAUDE.md"), "src claude rule", StandardCharsets.UTF_8)
        Files.writeString(pkgDir.resolve("App.kt"), "fun main() {}\n", StandardCharsets.UTF_8)

        val resources = WorkspaceResources.create(WorkspaceResourcesConfig("primary", ws, enableShellTools = false))
        val wsTool = resources.workspaceToolProvider
        val patchTool = resources.patchToolProvider!!
        val ctx1 = ToolCallContext("sess-1", "r1", "t1")

        val rootRead = Json.parseToJsonElement(wsTool.callTool("read_file", """{"path":"README.md"}""", ctx1).resultJson).jsonObject
        assertNull("Root files must not re-inject root AGENTS.md", rootRead["directory_instructions"])

        val subRead = Json.parseToJsonElement(wsTool.callTool("read_file", """{"path":"packages/web/src/App.kt"}""", ctx1).resultJson).jsonObject
        val injected = subRead["directory_instructions"]!!.jsonArray
        assertEquals(
            listOf("packages/AGENTS.md", "packages/web/AGENT.md", "packages/web/src/CLAUDE.md"),
            injected.map { it.jsonObject["path"]!!.jsonPrimitive.content },
        )

        val secondRead = Json.parseToJsonElement(wsTool.callTool("read_file", """{"path":"packages/web/src/App.kt"}""", ctx1).resultJson).jsonObject
        assertNull("Already-seen instructions must not repeat in same session", secondRead["directory_instructions"])

        val editRes = Json.parseToJsonElement(
            patchTool.callTool("edit_file", """{"path":"packages/web/src/App.kt","old_string":"fun main() {}","new_string":"fun main() { println(1) }"}""", ctx1).resultJson,
        ).jsonObject
        assertNull("edit_file must reuse seen state from read_file", editRes["directory_instructions"])

        val ctx2 = ToolCallContext("sess-2", "r1", "t1")
        val writeRes = Json.parseToJsonElement(
            patchTool.callTool("write_file", """{"path":"packages/web/src/New.kt","content":"val x = 1\n"}""", ctx2).resultJson,
        ).jsonObject
        assertEquals(3, writeRes["directory_instructions"]!!.jsonArray.size)
        resources.close()
    }

    @Test
    fun applyPatchInjectsSubdirInstructionsAndClearSessionResetsSeenState() = runBlocking {
        val ws = temp.newFolder("ws-patch-subdir").toPath()
        val apiDir = Files.createDirectories(ws.resolve("services/api"))
        Files.writeString(apiDir.resolve("AGENTS.md"), "api service rules", StandardCharsets.UTF_8)
        val guard = WorkspacePathGuard(ws)
        val loader = SubdirectoryInstructionsLoader(guard)
        val patchTool = ApplyPatchToolProvider(guard, subdirectoryInstructions = loader)
        val patch = "*** Begin Patch\n*** Add File: services/api/Server.kt\n+val port = 8080\n*** End Patch"
        val args = buildJsonObject { put("patch", patch) }.toString()

        val first = Json.parseToJsonElement(patchTool.callTool("apply_patch", args, ToolCallContext("s-a", "r1", "t1")).resultJson).jsonObject
        val arr = first["directory_instructions"]!!.jsonArray
        assertEquals(listOf("services/api/AGENTS.md"), arr.map { it.jsonObject["path"]!!.jsonPrimitive.content })
        assertEquals("api service rules", arr[0].jsonObject["content"]!!.jsonPrimitive.content)

        loader.clearSession("s-a")
        val afterClear = loader.collectForPath("s-a", "services/api/Server.kt")
        assertEquals(listOf("services/api/AGENTS.md"), afterClear.map { it.path })
    }

    @Test
    fun deduplicatesSymlinkedClaudeMdRejectsEscapesAndEnforcesByteCaps() {
        val ws = temp.newFolder("ws-caps").toPath()
        val outside = temp.newFile("secret-outside.md").toPath()
        Files.writeString(outside, "top-secret-outside", StandardCharsets.UTF_8)

        val modA = Files.createDirectories(ws.resolve("a"))
        val modB = Files.createDirectories(ws.resolve("a/b"))
        val modC = Files.createDirectories(ws.resolve("a/b/c"))
        Files.writeString(modA.resolve("AGENTS.md"), "A".repeat(6000), StandardCharsets.UTF_8)
        Files.createSymbolicLink(modA.resolve("CLAUDE.md"), modA.resolve("AGENTS.md"))
        Files.writeString(modB.resolve("AGENTS.md"), "B".repeat(6000), StandardCharsets.UTF_8)
        Files.createSymbolicLink(modB.resolve("CLAUDE.md"), outside)
        Files.writeString(modC.resolve("AGENT.md"), "C-nested-rule", StandardCharsets.UTF_8)

        val loader = SubdirectoryInstructionsLoader(WorkspacePathGuard(ws))
        val firstBatch = loader.collectForPath("s1", "a/b/c/File.kt")
        assertEquals(listOf("a/AGENTS.md", "a/b/AGENTS.md"), firstBatch.map { it.path })
        firstBatch.forEach { item ->
            assertTrue("Per-file cap 4 KiB exceeded: ${item.content.toByteArray().size}", item.content.toByteArray().size <= 4096)
            assertTrue(item.content.endsWith("[... truncated]"))
        }
        assertTrue(firstBatch.sumOf { it.content.toByteArray().size } <= 8192)
        assertFalse(firstBatch.any { "top-secret-outside" in it.content })

        val secondBatch = loader.collectForPath("s1", "a/b/c/File.kt")
        assertEquals(listOf("a/b/c/AGENT.md"), secondBatch.map { it.path })
        assertEquals("C-nested-rule", secondBatch.single().content)
    }
}
