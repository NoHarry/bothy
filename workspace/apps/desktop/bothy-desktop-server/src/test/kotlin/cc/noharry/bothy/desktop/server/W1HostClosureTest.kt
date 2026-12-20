@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.listCheckpoints
import cc.noharry.bothy.desktop.protocol.undoTurn
import cc.noharry.bothy.desktop.tools.fs.WorkspaceCheckpointManager
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Wave 1 host closure suite over canonical `DesktopProfileHost` + `AppServer` + `.flog` +
 * untouched `WorkspaceCheckpointManager`.
 */
class W1HostClosureTest {
    @JvmField @Rule val temp = TemporaryFolder()

    private fun isWindows(): Boolean = System.getProperty("os.name", "").lowercase().contains("win")

    private fun hostConfig(ws: Path, storage: Path, vararg rounds: DesktopMockRound) = DesktopHostConfig(
        workspaceDir = ws, storageDir = storage,
        model = DesktopModelConfig(protocol = "mock", model = "mock-w1", mockScript = rounds.toList()),
        approvalMode = ApprovalMode.APPROVE_ALL, enableShellTools = true, enablePatchTool = true, headless = false,
    )

    private fun patchCall(id: String, patch: String) =
        DesktopMockToolCall(id, "apply_patch", """{"patch":${Json.encodeToString(serializer<String>(), patch)}}""")

    @Test(timeout = 20000)
    fun readOnlyTurnNeverCapturesOrDeletesIndependentEditorFile() = runBlocking {
        val home = temp.newFolder("host-ro-home").toPath()
        val ws = temp.newFolder("host-ro-ws").toPath()
        val storage = temp.newFolder("host-ro-store").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())
        val userFile = ws.resolve("editor_new_file.kt")
        val cfg = hostConfig(
            ws, storage,
            DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("r1", "list_dir", """{"path":"/workspace"}"""))),
            DesktopMockRound(text = "Inspected workspace cleanly."),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = env::get).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val session = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL))
                    val out = client.runTurnAndAwait(
                        session.sessionId, "Summarize workspace",
                        onTurnStarted = { Files.writeString(userFile, "fun userWork() = 123\n") },
                    )
                    assertEquals("COMPLETED", out.status)
                    assertTrue(client.listCheckpoints(session.sessionId).checkpoints.isEmpty())
                    assertFalse(client.undoTurn(session.sessionId).ok)
                    assertEquals("fun userWork() = 123\n", Files.readString(userFile))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 25000)
    fun hostConfigLoaderAndSpecRunnerRejectSymlinkTraversalIntoStorageBeforeDirectoryCreation() = runBlocking {
        if (isWindows()) return@runBlocking
        val home = temp.newFolder("host-sym-home").toPath()
        val store = temp.newFolder("host-sym-store").toPath()
        val storeSub = Files.createDirectories(store.resolve("sub"))
        val alias = temp.root.toPath().resolve("host-sym-alias")
        Files.createSymbolicLink(alias, storeSub)
        val env = mapOf("BOTHY_HOME" to home.toString())

        assertTrue(runCatching { DesktopProfileHost.open(hostConfig(store, store, DesktopMockRound(text = "ok")), envLookup = env::get).close() }.isFailure)
        val nestedDirect = alias.resolve("brand-new-ws")
        assertTrue(runCatching { DesktopProfileHost.open(hostConfig(nestedDirect, store, DesktopMockRound(text = "ok")), envLookup = env::get).close() }.isFailure)
        assertFalse("Must not create directory inside storage before rejecting", Files.exists(storeSub.resolve("brand-new-ws")))

        val trickyWs = alias.resolve("..").resolve("escaped-ws")
        assertTrue(runCatching { DesktopProfileHost.open(hostConfig(trickyWs, store, DesktopMockRound(text = "ok")), envLookup = env::get).close() }.isFailure)
        assertFalse(Files.exists(store.resolve("escaped-ws")))

        val loaded = DesktopConfigLoader.load(
            DesktopConfigOverrides(workspaceDir = trickyWs, storageDir = store, protocol = "mock", model = "mock-w1"),
            envLookup = env::get,
        )
        assertTrue(runCatching { DesktopProfileHost.open(loaded, envLookup = env::get).close() }.isFailure)
        assertFalse(Files.exists(store.resolve("escaped-ws")))

        val specJson = """
            {"workspaceDir":${Json.encodeToString(serializer<String>(), trickyWs.toString())},
             "storageDir":${Json.encodeToString(serializer<String>(), store.toString())},
             "protocol":"mock","model":"mock-spec","turns":["hi"],"mockScript":[{"text":"ok"}]}
        """.trimIndent()
        val parsed = DesktopSpecRunner.parseSpec(specJson)
        assertTrue(runCatching { DesktopProfileHost.open(parsed.hostConfig, envLookup = env::get).close() }.isFailure)
        assertFalse(Files.exists(store.resolve("escaped-ws")))
    }

    @Test(timeout = 25000)
    fun nestedStorageInsideWorkspaceIsExcludedAndSpecRunnerDefaultLayoutSeparatesRoots() = runBlocking {
        val home = temp.newFolder("host-nested-home").toPath()
        val ws = temp.newFolder("host-nested-ws").toPath()
        val nestedStorage = Files.createDirectories(ws.resolve(".bothy-data"))
        val env = mapOf("BOTHY_HOME" to home.toString())
        val cfg = hostConfig(
            ws, nestedStorage,
            DesktopMockRound(
                toolCalls = listOf(
                    DesktopMockToolCall("w1", "write_file", """{"path":"app.txt","content":"hello"}"""),
                    DesktopMockToolCall("w2", "write_file", """{"path":".bothy-data/evil.txt","content":"nope"}"""),
                ),
            ),
            DesktopMockRound(text = "done"),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(cfg, envLookup = env::get).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val s = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL))
                    assertEquals("COMPLETED", client.runTurnAndAwait(s.sessionId, "write app and try storage").status)
                    assertTrue(Files.exists(ws.resolve("app.txt")))
                    assertFalse(Files.exists(nestedStorage.resolve("evil.txt")))
                    val cps = host.listCheckpoints(s.sessionId)
                    assertEquals(1, cps.size)
                    assertTrue(cps.single().files.none { it.contains(".bothy-data") })
                } finally { client.close() }
            }
        } finally { scope.cancel() }

        val runRoot = temp.newFolder("spec-default-root").toPath()
        val specJson = """
            {"storageDir":${Json.encodeToString(serializer<String>(), runRoot.toString())},
             "protocol":"mock","model":"mock-spec-layout","approvalPolicy":"APPROVE_ALL","enablePatchTool":true,
             "turns":["Write and inspect"],
             "mockScript":[
               {"toolCalls":[
                 {"id":"w1","name":"write_file","arguments":{"path":"hello.txt","content":"spec-ok\n"}},
                 {"id":"r1","name":"read_file","arguments":{"path":"/workspace/hello.txt"}}
               ]},
               {"text":"Verified cleanly."}
             ]}
        """.trimIndent()
        val spec = DesktopSpecRunner.parseSpec(specJson)
        assertFalse(spec.hostConfig.workspaceDir.toAbsolutePath().normalize().startsWith(spec.hostConfig.storageDir.toAbsolutePath().normalize()))
        val metricsOut = temp.root.toPath().resolve("metrics-export.v1.json")
        val exec = DesktopSpecRunner.execute(spec, exportMetricsPath = metricsOut)
        assertTrue("DesktopSpecRunner failed: ${exec.resultJson}", exec.ok)
        assertEquals("spec-ok\n", Files.readString(spec.hostConfig.workspaceDir.resolve("hello.txt")))
        assertFalse("Zero log.db key in spec output", "dbPath" in exec.resultJson)
        assertTrue("Canonical flogPath emitted", "flogPath" in exec.resultJson)
        assertTrue("metrics-export.v1.json written", Files.isRegularFile(metricsOut))
        val parsedMetrics = Json.parseToJsonElement(Files.readString(metricsOut)).jsonObject
        assertEquals("metrics-export.v1", parsedMetrics["schemaVersion"]?.jsonPrimitive?.content)
    }

    @Test(timeout = 25000)
    fun deleteSessionSdkFirstPreservesCheckpointsOnFailureAndHeadlessDeletePurgesCheckpoints() = runBlocking {
        val ws = temp.newFolder("host-del-ws").toPath()
        val store = temp.newFolder("host-del-store").toPath()
        val home = temp.newFolder("host-del-home").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())
        val patch = "*** Begin Patch\n*** Add File: created.txt\n+from-turn\n*** End Patch"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var sid = ""
        try {
            DesktopProfileHost.open(
                hostConfig(ws, store, DesktopMockRound(toolCalls = listOf(patchCall("p1", patch))), DesktopMockRound(text = "ok")),
                envLookup = env::get,
            ).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    assertEquals("COMPLETED", client.runTurnAndAwait(sid, "add file").status)
                    assertEquals(1, host.listCheckpoints(sid).size)
                    if (!isWindows()) {
                        val treeFiles = Files.walk(store).use { st -> st.toList() }.sortedByDescending { it.nameCount }
                        treeFiles.forEach { p ->
                            val ro = if (Files.isDirectory(p)) "r-xr-xr-x" else "r--r--r--"
                            runCatching { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(ro)) }
                        }
                        try {
                            assertTrue("deleteSession must fail when .flog delete fails", runCatching { client.deleteSession(sid) }.isFailure)
                            assertEquals("Checkpoints must survive failed SDK delete", 1, host.listCheckpoints(sid).size)
                        } finally {
                            treeFiles.reversed().forEach { p ->
                                val rw = if (Files.isDirectory(p)) "rwx------" else "rw-------"
                                runCatching { Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(rw)) }
                            }
                        }
                    }
                } finally { client.close() }
            }

            // Headless deleteSession must delete SDK session AND purge pre-existing interactive checkpoints.
            DesktopProfileHost.open(hostConfig(ws, store, DesktopMockRound(text = "ok")).copy(headless = true), envLookup = env::get).use { headless ->
                val client = headless.openTestClient(scope)
                try {
                    client.initTestClient(interactive = false)
                    assertTrue(client.deleteSession(sid).deleted)
                } finally { client.close() }
            }
            DesktopProfileHost.open(hostConfig(ws, store, DesktopMockRound(text = "ok")), envLookup = env::get).use { interactive ->
                assertTrue("Headless deleteSession must purge existing checkpoints", interactive.listCheckpoints(sid).isEmpty())
                assertTrue(Files.exists(WorkspaceCheckpointManager.checkpointDbPath(ws.toRealPath(), home)))
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 25000)
    fun reusedSessionIdRefusesStaleOrphanedCheckpointUndoViaFlogStoreLookup() = runBlocking {
        val ws = temp.newFolder("host-reuse-ws").toPath()
        val store = temp.newFolder("host-reuse-store").toPath()
        val home = temp.newFolder("host-reuse-home").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())
        val patch1 = "*** Begin Patch\n*** Add File: old.txt\n+stale-v1\n*** End Patch"
        val patch2 = "*** Begin Patch\n*** Add File: newer.txt\n+fresh-v2\n*** End Patch"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var staleTurnId = ""
        try {
            DesktopProfileHost.open(
                hostConfig(ws, store, DesktopMockRound(toolCalls = listOf(patchCall("p1", patch1))), DesktopMockRound(text = "v1")),
                envLookup = env::get,
            ).use { host1 ->
                val c1 = host1.openTestClient(scope)
                try {
                    c1.initTestClient()
                    c1.createSession(SessionCreateParams(sessionId = "s-reused", approvalMode = ApprovalMode.APPROVE_ALL))
                    assertEquals("COMPLETED", c1.runTurnAndAwait("s-reused", "write old.txt").status)
                    staleTurnId = host1.listCheckpoints("s-reused").single().turnId
                } finally { c1.close() }
            }

            // Simulate external .flog wipe & recreate of `s-reused` leaving old checkpoint orphaned in checkpoints.db.
            store.toFile().deleteRecursively()
            Files.createDirectories(store)
            DesktopProfileHost.open(
                hostConfig(
                    ws, store,
                    DesktopMockRound(text = "noop"),
                    DesktopMockRound(toolCalls = listOf(patchCall("p2", patch2))),
                    DesktopMockRound(text = "v2"),
                ),
                envLookup = env::get,
            ).use { host3 ->
                val c3 = host3.openTestClient(scope)
                try {
                    c3.initTestClient()
                    c3.createSession(SessionCreateParams(sessionId = "s-reused", approvalMode = ApprovalMode.APPROVE_ALL))
                    val r1 = c3.runTurnAndAwait("s-reused", "noop")
                    val r2 = c3.runTurnAndAwait("s-reused", "write newer.txt")
                    assertEquals("COMPLETED", r1.status)
                    assertEquals("COMPLETED", r2.status)
                    val undo2 = host3.undoTurn("s-reused", r2.turnId)
                    assertTrue("Valid turn 2 must undo cleanly: ${undo2.message}", undo2.ok)
                    assertFalse(Files.exists(ws.resolve("newer.txt")))
                } finally { c3.close() }
            }

            // Now wipe store completely and recreate `s-reused` with ZERO turns -> staleTurnId MUST be refused!
            store.toFile().deleteRecursively()
            Files.createDirectories(store)
            DesktopProfileHost.open(hostConfig(ws, store, DesktopMockRound(text = "empty")), envLookup = env::get).use { host4 ->
                val c4 = host4.openTestClient(scope)
                try {
                    c4.initTestClient()
                    c4.createSession(SessionCreateParams(sessionId = "s-reused", approvalMode = ApprovalMode.APPROVE_ALL))
                    assertFalse("Implicit undo must refuse orphaned stale checkpoint", host4.undoTurn("s-reused").ok)
                    assertFalse("Explicit undo must refuse orphaned stale checkpoint", host4.undoTurn("s-reused", staleTurnId).ok)
                    assertTrue("old.txt must NOT be deleted by stale orphaned checkpoint", Files.exists(ws.resolve("old.txt")))
                } finally { c4.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 25000)
    fun closedHostRejectsUndoAndConcurrentReloadAndCloseSerializeCleanly() = runBlocking {
        val ws = temp.newFolder("host-life-ws").toPath()
        val store = temp.newFolder("host-life-store").toPath()
        val home = temp.newFolder("host-life-home").toPath()
        val env = mapOf("BOTHY_HOME" to home.toString())
        val patch = "*** Begin Patch\n*** Add File: keep.txt\n+stay\n*** End Patch"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val host = DesktopProfileHost.open(
            hostConfig(ws, store, DesktopMockRound(toolCalls = listOf(patchCall("p1", patch))), DesktopMockRound(text = "done")),
            envLookup = env::get,
        )
        val sid: String
        try {
            val client = host.openTestClient(scope)
            try {
                client.initTestClient()
                sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                assertEquals("COMPLETED", client.runTurnAndAwait(sid, "write keep.txt").status)
            } finally { client.close() }
            val reloadJob = async(Dispatchers.IO) { runCatching { host.reloadConfig() } }
            val closeJob = async(Dispatchers.IO) { host.shutdown() }
            reloadJob.await()
            closeJob.await()
        } finally {
            host.close()
            scope.cancel()
        }
        assertFalse("Closed host must refuse undoTurn", host.undoTurn(sid).ok)
        assertTrue("Closed host must reject listCheckpoints", runCatching { host.listCheckpoints(sid) }.isFailure)
        assertTrue("keep.txt must remain intact", Files.exists(ws.resolve("keep.txt")))
    }
}
