@file:OptIn(
    cc.noharry.agent.appserver.protocol.ExperimentalAppServerApi::class,
    cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class,
)

package cc.noharry.bothy.desktop.server

import cc.noharry.agent.appserver.protocol.ApprovalMode
import cc.noharry.agent.appserver.protocol.SessionCreateParams
import cc.noharry.bothy.desktop.protocol.DesktopConfigOverrides
import cc.noharry.bothy.desktop.protocol.LoopbackBrokerTransport
import cc.noharry.bothy.desktop.protocol.listCheckpoints
import cc.noharry.bothy.desktop.protocol.undoTurn
import cc.noharry.bothy.desktop.protocol.workspaceStatus
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopBrokerTest {
    @get:Rule val temp = TemporaryFolder()

    @Test(timeout = 30000)
    fun concurrentSameWorkspaceClientsShareOneBrokerHistory() = runBlocking {
        val home = temp.newFolder("bothy-broker-home").toPath()
        val ws = temp.newFolder("shared-ws").toPath()
        Files.writeString(home.resolve("config.json"), """{"model":"mock/default","approvalMode":"APPROVE_ALL"}""", StandardCharsets.UTF_8)
        val env = mapOf("BOTHY_HOME" to home.toString())
        val overrides = DesktopConfigOverrides(workspaceDir = ws)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val leases = listOf(
                async { DesktopBrokerLauncher.connectOrStart(overrides, scope, envLookup = env::get, idleTimeoutSeconds = 3L) },
                async { DesktopBrokerLauncher.connectOrStart(overrides, scope, envLookup = env::get, idleTimeoutSeconds = 3L) },
            ).awaitAll()
            try {
                assertEquals("broker", leases[0].label)
                assertEquals("broker", leases[1].label)
                val st1 = leases[0].client.workspaceStatus()
                val st2 = leases[1].client.workspaceStatus()
                assertEquals("Both clients must share ONE storageDir", st1.storageDir, st2.storageDir)
                val s1 = leases[0].client.createSession().sessionId
                val s2 = leases[1].client.createSession().sessionId
                assertTrue(leases[1].client.listSessions().items.any { it.sessionId == s1 })
                assertTrue(leases[0].client.listSessions().items.any { it.sessionId == s2 })
            } finally { leases.forEach { it.close() } }
        } finally { scope.cancel() }
    }

    @Test(timeout = 30000)
    fun authenticatedLoopbackBrokerWorksCrossPlatformAndRejectsWrongToken(): Unit = runBlocking {
        val home = temp.newFolder("bothy-loopback-home").toPath()
        val ws = temp.newFolder("loopback-ws").toPath()
        Files.writeString(home.resolve("config.json"), """{"model":"mock/default"}""", StandardCharsets.UTF_8)
        val env = mapOf("BOTHY_HOME" to home.toString())
        val overrides = DesktopConfigOverrides(workspaceDir = ws)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopBrokerLauncher.connectOrStart(overrides, scope, envLookup = env::get, idleTimeoutSeconds = 3L, forceLoopbackForTest = true).use { l1 ->
                DesktopBrokerLauncher.connectOrStart(overrides, scope, envLookup = env::get, idleTimeoutSeconds = 3L, forceLoopbackForTest = true).use { l2 ->
                    assertEquals("broker", l1.label)
                    assertEquals("broker", l2.label)
                    assertEquals(l1.client.workspaceStatus().storageDir, l2.client.workspaceStatus().storageDir)
                    val sid = l1.client.createSession().sessionId
                    assertTrue(l2.client.listSessions().items.any { it.sessionId == sid })
                    val epFile = Files.list(home.resolve("run")).use { st -> st.filter { it.fileName.toString().endsWith(".endpoint") }.findFirst().orElseThrow() }
                    val (port, _) = checkNotNull(DesktopBrokerLauncher.parseEndpointFile(epFile))
                    assertThrows(IOException::class.java) { LoopbackBrokerTransport.connect(port, "0".repeat(64)) }
                }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 20000)
    fun writeFileEditFileAndTurnUndoWorkEndToEndOverRpc() = runBlocking {
        val ws = temp.newFolder("ws-undo").toPath()
        val storage = temp.newFolder("st-undo").toPath()
        val config = DesktopHostConfig(
            workspaceDir = ws, storageDir = storage, approvalMode = ApprovalMode.APPROVE_ALL,
            model = DesktopModelConfig(
                protocol = "mock", model = "mock-1",
                mockScript = listOf(
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("w1", "write_file", """{"path":"hello.py","content":"print('v1')\n"}"""))),
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("e1", "edit_file", """{"path":"hello.py","old_string":"v1","new_string":"v2"}"""))),
                    DesktopMockRound(toolCalls = listOf(DesktopMockToolCall("x1", "exec_command", """{"command":"python3 hello.py"}"""))),
                    DesktopMockRound(text = "Wrote, edited, and ran hello.py."),
                ),
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopProfileHost.open(config).use { host ->
                val client = host.openTestClient(scope)
                try {
                    client.initTestClient()
                    val sid = client.createSession(SessionCreateParams(approvalMode = ApprovalMode.APPROVE_ALL)).sessionId
                    val res = client.runTurnAndAwait(sid, "Create and verify hello.py")
                    assertTrue("Turn failed: ${res.errorMessage}", res.succeeded)
                    assertEquals("print('v2')\n", Files.readString(ws.resolve("hello.py")))
                    assertEquals(1, client.listCheckpoints(sid).checkpoints.size)
                    val undo = client.undoTurn(sid)
                    assertTrue("Undo failed: ${undo.message}", undo.ok)
                    assertFalse("Undo must remove created file", Files.exists(ws.resolve("hello.py")))
                } finally { client.close() }
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 30000)
    fun brokerTightensRunDirAndRejectsConflictingNoShellRestriction() = runBlocking {
        val home = temp.newFolder("bothy-p03-home").toPath()
        val runDir = Files.createDirectories(home.resolve("run"))
        runCatching { Files.setPosixFilePermissions(runDir, PosixFilePermissions.fromString("rwxr-xr-x")) }
        val ws = temp.newFolder("p03-ws").toPath()
        Files.writeString(home.resolve("config.json"), """{"model":"mock/default"}""", StandardCharsets.UTF_8)
        val env = mapOf("BOTHY_HOME" to home.toString())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            DesktopBrokerLauncher.connectOrStart(DesktopConfigOverrides(workspaceDir = ws), scope, envLookup = env::get, idleTimeoutSeconds = 3L).use { lease ->
                assertEquals("broker", lease.label)
                val perms = runCatching { Files.getPosixFilePermissions(runDir) }.getOrNull()
                if (perms != null) assertEquals(PosixFilePermissions.fromString("rwx------"), perms)
                // Client 2 with --no-shell gets L2 per-connection shellEnabled=false ceiling enforced by AppServer!
                DesktopBrokerLauncher.connectOrStart(
                    DesktopConfigOverrides(workspaceDir = ws, enableShellTools = false),
                    scope, envLookup = env::get, idleTimeoutSeconds = 3L,
                ).use { restricted ->
                    assertEquals("broker", restricted.label)
                    assertEquals(false, restricted.initializeResult?.shellEnabled)
                }
                // Client 3 requesting a conflicting --model is rejected so it uses --storage for isolation.
                val err = runCatching {
                    DesktopBrokerLauncher.connectOrStart(
                        DesktopConfigOverrides(workspaceDir = ws, model = "mock/other-model"),
                        scope, envLookup = env::get, idleTimeoutSeconds = 3L,
                    ).close()
                }.exceptionOrNull()
                assertTrue("Expected IllegalArgumentException for conflicting model, got $err", err is IllegalArgumentException)
                // Client 4 requesting a conflicting --base-url is also rejected by endpoint attestation.
                val urlErr = runCatching {
                    DesktopBrokerLauncher.connectOrStart(
                        DesktopConfigOverrides(workspaceDir = ws, baseUrl = "https://other.example.invalid/v1"),
                        scope, envLookup = env::get, idleTimeoutSeconds = 3L,
                    ).close()
                }.exceptionOrNull()
                assertTrue("Expected IllegalArgumentException for conflicting --base-url, got $urlErr", urlErr is IllegalArgumentException)
            }
        } finally { scope.cancel() }
    }

    @Test(timeout = 30000)
    fun staleBrokerWithDifferentBuildFingerprintIsAutomaticallyReplaced() = runBlocking {
        val home = temp.newFolder("bothy-stale-home").toPath()
        val ws = temp.newFolder("stale-ws").toPath()
        Files.writeString(home.resolve("config.json"), """{"model":"mock/default","approvalMode":"APPROVE_ALL"}""", StandardCharsets.UTF_8)
        val env = mapOf("BOTHY_HOME" to home.toString())
        val overrides = DesktopConfigOverrides(workspaceDir = ws)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val firstPid: Long
            val metaFile = DesktopBrokerLauncher.connectOrStart(overrides, scope, envLookup = env::get, idleTimeoutSeconds = 10L).use { l1 ->
                assertEquals("broker", l1.label)
                val meta = Files.list(home.resolve("run")).use { st -> st.filter { it.fileName.toString().endsWith(".meta") }.findFirst().orElseThrow() }
                val parsed = checkNotNull(DesktopBrokerLauncher.parseBrokerMeta(meta))
                assertEquals(DesktopBrokerLauncher.currentBuildFingerprint(), parsed.second)
                firstPid = parsed.first
                meta
            }
            // Simulate an on-disk rebuild/upgrade where the running broker has an older build fingerprint.
            Files.writeString(metaFile, "pid=$firstPid\nbuild=stale-old-build\n", StandardCharsets.UTF_8)
            DesktopBrokerLauncher.connectOrStart(overrides, scope, envLookup = env::get, idleTimeoutSeconds = 3L).use { l2 ->
                assertEquals("broker", l2.label)
                val replaced = checkNotNull(DesktopBrokerLauncher.parseBrokerMeta(metaFile))
                assertTrue("Stale broker PID $firstPid must be replaced with a fresh broker", replaced.first != firstPid)
                assertEquals(DesktopBrokerLauncher.currentBuildFingerprint(), replaced.second)
                assertFalse("Old stale broker PID $firstPid must have exited", ProcessHandle.of(firstPid).map { it.isAlive }.orElse(false))
            }
        } finally { scope.cancel() }
    }
}
