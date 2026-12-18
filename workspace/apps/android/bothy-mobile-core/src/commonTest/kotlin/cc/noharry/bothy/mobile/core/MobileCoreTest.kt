package cc.noharry.bothy.mobile.core

import cc.noharry.agent.session.ToolPolicyDecision
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeEffectKind
import cc.noharry.agent.spi.ToolExecutionTrustLevel
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class MobileCoreTest {
    @Test
    fun identifiesTransactionToolsAndNormalizesJson() {
        assertTrue(isTransactionTool("mcp__coffee__createOrder"))
        assertTrue(isTransactionTool("submit_order"))
        assertTrue(isTransactionTool("payOrder"))
        assertTrue(isTransactionTool("checkout"))
        assertFalse(isTransactionTool("mcp__coffee__previewOrder"))
        assertFalse(isTransactionTool("get_weather"))

        val a = normalizeTransactionArguments("""{"b":2,"a":1}""")
        val b = normalizeTransactionArguments("""{"a": 1, "b": 2}""")
        assertEquals("""{"a":1,"b":2}""", a)
        assertEquals(a, b)
        assertNull(normalizeTransactionArguments("[1,2]"))
        assertNull(normalizeTransactionArguments("not-json"))
    }

    @Test
    fun transactionPolicyRequiresAlwaysAskOnceAndDeniesSecondOrChild() = runTest {
        val policy = MobileTransactionPolicy()
        val first = policy.evaluate(
            "mcp__coffee__createOrder",
            RuntimeEffectKind.MUTATING,
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
            """{"item":"latte"}""",
            "coffee",
        )
        assertTrue(first is ToolPolicyDecision.Ask && first.alwaysAsk)

        val second = policy.evaluate(
            "mcp__coffee__createOrder",
            RuntimeEffectKind.MUTATING,
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
            """{"item":"mocha"}""",
            "coffee",
        )
        assertTrue(second is ToolPolicyDecision.Deny)

        val child = MobileTransactionPolicy(child = true).evaluate(
            "payOrder",
            RuntimeEffectKind.MUTATING,
            ToolExecutionTrustLevel.TRUSTED_FIRST_PARTY,
            """{"amount":10}""",
            "coffee",
        )
        assertTrue(child is ToolPolicyDecision.Deny)
    }

    @Test
    fun transactionHookEnforcesCanonicalTwoPassConfirmation() = runTest {
        val gate = MobileTransactionPolicy()
        val ctx = HookContext("s1", "r1", "q1")
        val approved = ctx.copy(approvedConfirmation = true)
        val args1 = """{"item":"latte","amount":28}"""
        val argsReordered = """{"amount":28,"item":"latte"}"""

        val pass1 = gate.onPreToolUse(ToolUse("mcp__coffee__createOrder", args1, ToolSource.BACKEND, "c1"), ctx)
        assertTrue(pass1 is HookDecision.RequireConfirmation && pass1.alwaysAsk)

        val mutated = gate.onPreToolUse(
            ToolUse("mcp__coffee__createOrder", """{"item":"latte","amount":999}""", ToolSource.BACKEND, "c1"),
            approved,
        )
        assertTrue(mutated is HookDecision.Deny)

        val pass2 = gate.onPreToolUse(ToolUse("mcp__coffee__createOrder", argsReordered, ToolSource.BACKEND, "c1"), approved)
        assertTrue(pass2 is HookDecision.Allow)

        val second = gate.onPreToolUse(ToolUse("mcp__coffee__payOrder", """{"amount":28}""", ToolSource.BACKEND, "c2"), ctx)
        assertTrue(second is HookDecision.Deny)
    }

    @Test
    fun configPersistenceStripsApiKeysFromDiskAndRehydratesFromSecretStore() = runTest {
        var rawDisk: ByteArray? = null
        val secrets = LinkedHashMap<String, String>()
        val persistence = MobileConfigPersistence(
            fileStore = object : MobileRawFileStore {
                override suspend fun readBytes(): ByteArray? = rawDisk
                override suspend fun writeBytes(bytes: ByteArray) { rawDisk = bytes }
            },
            secretStore = object : MobileSecretStore {
                override fun getString(account: String): String? = secrets[account]
                override fun putString(account: String, value: String) { secrets[account] = value }
                override fun delete(account: String) { secrets.remove(account) }
            },
        )
        val input = """{"activeProviderId":"openai","apiKey":"sk-secret-active","providers":{"openai":{"baseUrl":"https://api.openai.com/v1","apiKey":"sk-secret-provider"}}}"""
        persistence.writeConfigBytes(input.encodeToByteArray())

        val onDisk = assertNotNull(rawDisk).decodeToString()
        assertFalse(onDisk.contains("sk-secret-active"))
        assertFalse(onDisk.contains("sk-secret-provider"))
        assertEquals("sk-secret-active", secrets["bothy.mobile.active.apiKey"])
        assertEquals("sk-secret-provider", secrets["bothy.mobile.provider.openai.apiKey"])

        val hydrated = assertNotNull(persistence.readConfigBytes()).decodeToString()
        assertTrue(hydrated.contains("sk-secret-active"))
        assertTrue(hydrated.contains("sk-secret-provider"))
    }
}
