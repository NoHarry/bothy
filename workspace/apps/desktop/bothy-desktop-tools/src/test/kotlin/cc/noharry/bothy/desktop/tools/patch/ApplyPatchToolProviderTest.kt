@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.desktop.tools.patch

import cc.noharry.agent.spi.CompletionImpact
import cc.noharry.agent.spi.RuntimeCommitStatus
import cc.noharry.agent.spi.ToolCallContext
import cc.noharry.agent.spi.ToolOutcomeKind
import cc.noharry.bothy.desktop.tools.fs.WorkspacePathCodes
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApplyPatchToolProviderTest {
    @JvmField
    @Rule
    val temp = TemporaryFolder()

    private val ctx = ToolCallContext(sessionId = "s1", runId = "r1", requestId = "t1", operationId = "op1")

    @Test fun cleanupFailureDoesNotUndoSuccessfulCommit() = runTest {
        val root = temp.newFolder().toPath()
        val provider = ApplyPatchToolProvider(root, beforeCleanup = { throw java.io.IOException("cleanup failed") })
        val patch = "*** Begin Patch\n*** Add File: installed\n+content\n*** End Patch"
        val result = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(patch)}}""", ctx)
        assertTrue(result.success)
        assertEquals(RuntimeCommitStatus.COMMITTED, result.commitStatus)
        assertEquals(ToolOutcomeKind.COMPLETED, result.outcomeKind)
        assertEquals("content\n", Files.readString(root.resolve("installed")))
        assertTrue(Json.parseToJsonElement(result.resultJson).jsonObject.getValue("warnings").jsonArray.isNotEmpty())
    }

    @Test
    fun declaresAdvisoryCompletionImpactMutatingEffectAndV2CatalogIdentity() = runTest {
        val provider = ApplyPatchToolProvider(temp.newFolder("ws").toPath())
        val tools = provider.listTools()
        assertEquals(setOf("apply_patch", "write_file", "edit_file"), tools.map { it.name }.toSet())
        tools.forEach { desc ->
            assertEquals("MUTATING", desc.effectKind)
            assertEquals(CompletionImpact.ADVISORY.name, desc.completionImpact)
        }
        assertEquals("bothy-desktop-patch-v3", provider.catalogCacheIdentity)
    }

    @Test
    fun addsUpdatesMovesAndDeletesPreservingExecutableBitAndNoTrailingNewline() = runTest {
        val root = temp.newFolder("ws").toPath()
        val script = root.resolve("run.sh")
        Files.writeString(script, "#!/bin/sh\necho old")
        runCatching {
            Files.setPosixFilePermissions(
                script,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        }
        Files.writeString(root.resolve("old.txt"), "bye\n")

        val provider = ApplyPatchToolProvider(root)
        val patch = """
            *** Begin Patch
            *** Add File: sub/new.txt
            +hello
            *** Update File: run.sh
            @@
             #!/bin/sh
            -echo old
            +echo new
            *** Delete File: old.txt
            *** End Patch
        """.trimIndent()

        val result = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(patch)}}""", ctx)
        assertTrue(result.success)
        assertEquals(RuntimeCommitStatus.COMMITTED, result.commitStatus)
        assertEquals(ToolOutcomeKind.COMPLETED, result.outcomeKind)
        assertEquals("#!/bin/sh\necho new", Files.readString(script))
        assertTrue(Files.isExecutable(script))
        assertFalse(Files.exists(root.resolve("old.txt")))
        val parsed = Json.parseToJsonElement(result.resultJson).jsonObject
        assertTrue(parsed["ok"]!!.jsonPrimitive.boolean)
        assertEquals(3, parsed["files"]!!.jsonArray.size)
    }

    @Test
    fun supportsUnifiedDiffHeadersWithShiftedLinesAndRejectsAmbiguousUnifiedHunks() = runTest {
        val root = temp.newFolder("ws-unified").toPath()
        val file = root.resolve("code.py")
        Files.writeString(
            file,
            (1..20).joinToString("\n", postfix = "\n") { idx ->
                when (idx) {
                    12 -> "def compute(x):"
                    13 -> "    return x + 1"
                    else -> "# line $idx"
                }
            },
        )
        val provider = ApplyPatchToolProvider(root)

        // Header line numbers are intentionally shifted (says line 4, actual unique context is at line 12-13)
        val shiftedPatch = """
            *** Begin Patch
            *** Update File: ${file.toRealPath()}
            @@ -4,2 +4,2 @@ def compute(x):
             def compute(x):
            -    return x + 1
            +    return x + 2
            *** End Patch
        """.trimIndent()
        val okRes = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(shiftedPatch)}}""", ctx)
        assertTrue(okRes.resultJson, okRes.success)
        assertEquals(ToolOutcomeKind.COMPLETED, okRes.outcomeKind)
        assertTrue(Files.readString(file).contains("return x + 2"))

        // Ambiguous unified hunk must NEVER guess the closer line; must reject with PATCH_CONTEXT_AMBIGUOUS
        val dup = root.resolve("dup.py")
        Files.writeString(dup, "a = 1\nkeep()\na = 1\nkeep()\n")
        val ambiguousUnified = """
            *** Begin Patch
            *** Update File: /workspace/dup.py
            @@ -1,2 +1,2 @@
            -a = 1
            +a = 2
             keep()
            *** End Patch
        """.trimIndent()
        val ambRes = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(ambiguousUnified)}}""", ctx)
        assertFalse(ambRes.success)
        assertEquals(ToolOutcomeKind.DOMAIN_REJECTED, ambRes.outcomeKind)
        assertEquals(RuntimeCommitStatus.NOT_COMMITTED, ambRes.commitStatus)
        val ambObj = Json.parseToJsonElement(ambRes.resultJson).jsonObject
        assertEquals(PatchErrorCodes.PATCH_CONTEXT_AMBIGUOUS, ambObj["code"]!!.jsonPrimitive.content)
        assertNull("Structured error must not use raw 'error' key", ambObj["error"])
        assertEquals("a = 1\nkeep()\na = 1\nkeep()\n", Files.readString(dup))

        // Unified-range EOF constraint must reject non-EOF match, and out-of-bounds context-free insertion must be rejected.
        val eofTarget = root.resolve("two.txt")
        Files.writeString(eofTarget, "head\ntail\n")
        val badEof = """
            *** Begin Patch
            *** Update File: two.txt
            @@ -1,1 +1,1 @@
            -head
            +oops
            *** End of File
            *** End Patch
        """.trimIndent()
        assertStructuredRejection(
            provider.callTool("apply_patch", """{"patch":${Json.encodeToString(badEof)}}""", ctx),
            PatchErrorCodes.PATCH_CONTEXT_MISMATCH,
        )
        val badOobInsert = """
            *** Begin Patch
            *** Update File: two.txt
            @@ -999,0 +1000,1 @@
            +added
            *** End Patch
        """.trimIndent()
        assertStructuredRejection(
            provider.callTool("apply_patch", """{"patch":${Json.encodeToString(badOobInsert)}}""", ctx),
            PatchErrorCodes.PATCH_CONTEXT_MISMATCH,
        )
        assertEquals("head\ntail\n", Files.readString(eofTarget))
    }

    @Test
    fun returnsStructuredDomainErrorsWithoutRawErrorKey() = runTest {
        val root = temp.newFolder("ws").toPath()
        Files.writeString(root.resolve("dup.txt"), "same\nsame\n")
        val provider = ApplyPatchToolProvider(root)

        val dupPatch = "*** Begin Patch\n*** Add File: a.txt\n+1\n*** Add File: a.txt\n+2\n*** End Patch"
        val dupRes = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(dupPatch)}}""", ctx)
        assertStructuredRejection(dupRes, PatchErrorCodes.PATCH_DUPLICATE_TARGET)

        val parentChild = "*** Begin Patch\n*** Add File: node\n+1\n*** Add File: node/child.txt\n+2\n*** End Patch"
        val pcRes = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(parentChild)}}""", ctx)
        assertStructuredRejection(pcRes, PatchErrorCodes.PATCH_PARENT_CHILD_CONFLICT)
        assertFalse(Files.exists(root.resolve("node")))

        val ambiguous = "*** Begin Patch\n*** Update File: dup.txt\n@@\n-same\n+changed\n*** End Patch"
        val ambRes = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(ambiguous)}}""", ctx)
        assertStructuredRejection(ambRes, PatchErrorCodes.PATCH_CONTEXT_AMBIGUOUS)
        assertEquals("same\nsame\n", Files.readString(root.resolve("dup.txt")))

        val mismatch = "*** Begin Patch\n*** Update File: dup.txt\n@@\n-missing\n+changed\n*** End Patch"
        val misRes = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(mismatch)}}""", ctx)
        assertStructuredRejection(misRes, PatchErrorCodes.PATCH_CONTEXT_MISMATCH)

        val escape = "*** Begin Patch\n*** Add File: ../escape.txt\n+nope\n*** End Patch"
        val escRes = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(escape)}}""", ctx)
        assertStructuredRejection(escRes, WorkspacePathCodes.PATH_TRAVERSAL)

        val outsideAbs = "*** Begin Patch\n*** Add File: /etc/nope.txt\n+nope\n*** End Patch"
        val outRes = provider.callTool("apply_patch", """{"patch":${Json.encodeToString(outsideAbs)}}""", ctx)
        assertStructuredRejection(outRes, WorkspacePathCodes.PATH_OUTSIDE_WORKSPACE)
    }

    private fun assertStructuredRejection(res: cc.noharry.agent.spi.ToolCallResult, expectedCode: String) {
        assertFalse(res.success)
        assertEquals(RuntimeCommitStatus.NOT_COMMITTED, res.commitStatus)
        assertEquals(ToolOutcomeKind.DOMAIN_REJECTED, res.outcomeKind)
        val obj = Json.parseToJsonElement(res.resultJson).jsonObject
        assertFalse(obj["ok"]!!.jsonPrimitive.boolean)
        assertEquals(expectedCode, obj["code"]!!.jsonPrimitive.content)
        assertTrue(obj["message"]!!.jsonPrimitive.content.isNotBlank())
        assertNull("Must not include 'error' key so SDK structuredFailure preserves JSON", obj["error"])
    }

    @Test
    fun compactModelContentOmitsFullDiffEchoWhilePreservingResultJsonDiff() = kotlinx.coroutines.runBlocking {
        val root = temp.newFolder("ws-compact-patch").toPath()
        val provider = ApplyPatchToolProvider(root)
        val bigPayload = (1..40).joinToString("\n") { "line-$it-UNIQUE_PAYLOAD_MARKER_999" } + "\n"
        val res = provider.callTool(
            "write_file",
            """{"path":"big.txt","content":${Json.encodeToString(bigPayload)}}""",
            ctx,
        )
        assertTrue(res.success)
        assertTrue("Host resultJson must preserve diff preview", res.resultJson.contains("UNIQUE_PAYLOAD_MARKER_999"))
        val compact = res.modelContent.orEmpty()
        assertTrue("Compact modelContent must confirm path & revision: $compact", compact.startsWith("OK ") && "big.txt" in compact && "rev=" in compact)
        assertFalse("Compact modelContent must not echo written file body", compact.contains("UNIQUE_PAYLOAD_MARKER_999"))
        assertTrue("Compact modelContent must stay short (was ${compact.length})", compact.length < 200)
    }
}
