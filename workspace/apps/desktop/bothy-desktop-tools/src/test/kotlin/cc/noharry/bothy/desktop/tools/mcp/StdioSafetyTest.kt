package cc.noharry.bothy.desktop.tools.mcp

import cc.noharry.agent.mcp.McpCallOptions
import cc.noharry.agent.mcp.McpCallOutcome
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StdioSafetyTest {
    @JvmField @Rule val temp = TemporaryFolder()
    private val cwd get() = temp.root.toPath()

    private fun client(
        script: String,
        version: String = "2025-06-18",
        args: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
    ) = StdioMcpClient(
        StdioMcpServerConfig("test", listOf("python3", "-u", "-c", """
            import sys, os, json, time
            def send(**r):
                print(json.dumps(dict(jsonrpc='2.0', **r)))
            init = json.loads(input())
            send(id=init['id'],result={'protocolVersion':'$version'})
            input()
        """.trimIndent() + "\n" + script.trimIndent()) + args, workingDir = cwd, env = env, maxFrameBytes = 512),
    )

    private suspend fun StdioMcpClient.request(name: String = "test", timeout: Long = 2000, size: Int = 1) =
        call(name, buildJsonObject { put("data", "x".repeat(size)) }, McpCallOptions(idempotent = false, timeoutMillis = timeout))

    @Test fun invalidToolResponsesNeverComplete() = runBlocking {
        for (payload in listOf("""{"content":[],"resultType":"input_required"}""",
                """{"content":[],"isError":1}""", """{"content":[false]}""")) {
            val stub = client("""
                req = json.loads(input())
                send(id=req['id'], result=json.loads('$payload'))
                time.sleep(10)
            """)
            try {
                assertFalse(stub.request("tools/call") is McpCallOutcome.Complete)
            } finally {
                stub.close()
            }
        }
    }

    @Test fun rawToolResultPreservesInvalidLiteralsAndDuplicateKeysForClassification() = runBlocking {
        for (payload in listOf(
            """{"content":[{"type":"text"}]}""",
            """{"content":[],"isError":null}""",
            """{"content":[],"isError":true,"isError":false}""",
            """{"content":[{"type":"text","text":tru}]}""",
        )) {
            val stub = client("""
                req = json.loads(input())
                print('{"jsonrpc":"2.0","id":' + str(req['id']) + ',"result":$payload}')
                time.sleep(10)
            """)
            try {
                assertTrue(payload, stub.request("tools/call") is McpCallOutcome.UnknownOutcome)
            } finally {
                stub.close()
            }
        }
    }

    @Test fun stdioErrorRedactsCredentialsAndPreservesNumericScores() = runBlocking {
        val stub = client("""
            req = json.loads(input())
            send(id=req['id'], error={'code': -32603, 'message': '10 out of 10 q4z long-secret'})
            time.sleep(10)
        """, args = listOf("--port", "1", "--api-key", "q4z"), env = mapOf("DEBUG" to "0", "MY_API_KEY" to "long-secret"))
        try {
            val failure = stub.request() as McpCallOutcome.RpcFailure
            assertEquals("10 out of 10 [REDACTED] [REDACTED]", failure.message)
        } finally {
            stub.close()
        }
    }

    @Test fun configAndStderrRedactShortSecrets() = runBlocking {
        val config = StdioMcpServerConfig("test", listOf("sh", "-c", "echo q4x >&2", "--key=q4x"), env = mapOf("K" to "y7z"))
        assertFalse("q4x" in config.toString() || "y7z" in config.toString())
        val stub = StdioMcpClient(config)
        try {
            assertFalse(stub.connect().ok)
            assertFalse("q4x" in stub.recentStderr())
        } finally {
            stub.close()
        }
    }

    @Test fun rejectsFutureDialectAndClassifiesMalformedReplies() = runBlocking {
        val unsupported = client("", "2026-07-28")
        assertFalse(unsupported.connect().ok)
        unsupported.close()
        val stub = client("""
            for payload in [{}, {'result':None}, {'result':[]}, {'error':{}}, {'error':{'message':1,'code':2}}]:
                req = json.loads(input())
                send(id=req['id'], **payload)
                input()
            req = json.loads(input())
            send(id=str(req['id']), result={'wrong':True})
            send(id=req['id'], result={'right':True})
            req = json.loads(input())
            print(json.dumps({'id':req['id'], 'jsonrpc':2.0,'result':{}}))
            time.sleep(30)
        """)
        try {
            repeat(5) { assertTrue(stub.request() is McpCallOutcome.UnknownOutcome) }
            val reply = stub.request() as McpCallOutcome.Complete
            assertTrue("right" in reply.result.jsonObject)
            assertTrue(stub.request() is McpCallOutcome.UnknownOutcome)
        } finally {
            stub.close()
        }
    }

    @Test(timeout = 6000) fun closeRacingSpawnCannotInstallGeneration() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val env = object : AbstractMap<String, String>() {
            override val entries: Set<Map.Entry<String, String>>
                get() {
                    entered.countDown()
                    release.await()
                    return emptySet()
                }
        }
        val stub = StdioMcpClient(StdioMcpServerConfig("race", listOf("sleep", "30"), env = env))
        val connect = async(Dispatchers.IO) { stub.connect() }
        assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
        stub.closeSync()
        release.countDown()
        assertFalse(connect.await().ok)
        assertNull(stub.negotiatedDialect)
    }

    @Test fun oversizedResponseKillsLiveChild() = runBlocking {
        val stub = client("""
            input()
            with open('pid','w') as f: f.write(str(os.getpid()))
            print('x' * 513)
            time.sleep(30)
        """, "2025-03-26")
        try {
            assertTrue(stub.request() is McpCallOutcome.UnknownOutcome)
            val pid = Files.readString(cwd.resolve("pid")).toLong()
            assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        } finally {
            stub.closeSync()
        }
    }

    @Test fun startupConsumesCallBudgetAndQueuedTimeoutNeverDispatches() = runBlocking {
        val stalled = StdioMcpClient(StdioMcpServerConfig("stall", listOf("python3", "-c", "import time; time.sleep(30)")))
        try {
            withTimeout(3000) { assertTrue(stalled.request(timeout = 150) is McpCallOutcome.TransportFailure) }
        } finally {
            stalled.close()
        }
        val stub = client("""
            while not os.path.exists('release'): time.sleep(.01)
            for line in sys.stdin:
                r = json.loads(line)
                with open("seen", "a") as f: f.write(r["method"]+"\n")
                if "id" in r: send(id=r['id'],result={})
        """)
        try {
            assertTrue(stub.connect().ok)
            val first = async(start = CoroutineStart.UNDISPATCHED) { stub.request("big", 5000, 2_000_000) }
            assertTrue(stub.request("expired", 100) is McpCallOutcome.TransportFailure)
            val cancelled = async(start = CoroutineStart.UNDISPATCHED) { stub.request("cancelled") }
            cancelled.cancelAndJoin()
            Files.createFile(cwd.resolve("release"))
            assertTrue(first.await() is McpCallOutcome.Complete)
            assertTrue(stub.request("last") is McpCallOutcome.Complete)
            assertEquals(listOf("big", "last"), Files.readAllLines(cwd.resolve("seen")))
        } finally {
            stub.close()
        }
    }
}
