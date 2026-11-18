@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.plans

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.server.*
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlanLogRecoveryTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private var context: PluginContext? = null
    private val host = PluginHost(app, listOf(object : AppServerPlugin {
        override val id = "plans"
        override fun apply(ctx: PluginContext) { context = ctx }
    }))
    @After fun reset() { host.setEnabled("plans", false); AppServerTesting.reset() }

    @Test fun anUnreadableLegacyBookIsNotMarkedImportedOrReplacedAndCanBeRetried() = runBlocking {
        val file = File(app.filesDir, "retry-plans/plans.json").apply { parentFile.mkdirs() }
        val damaged = "{\"plans\":[{\"title\":\"valuable old reminder\""
        file.writeText(damaged)
        host.startAll()
        val ledger = PlanLedger(requireNotNull(context).facts, file)
        try { ledger.load(); fail("Corruption must remain an explicit import failure") } catch (_: IllegalArgumentException) { }
        assertEquals(damaged, file.readText())
        assertFalse(ledger.view.host().imported)
        assertFalse(File(file.parentFile, "legacy-0.5").exists())
        val old = PlanBook().add("water", "Drink water", null, PlanTrigger.Once(1), null).getOrThrow()
        file.writeText(encodePlanFile(listOf(old), emptyList()))
        assertEquals(listOf(old), ledger.load().plans)
        assertTrue(ledger.view.host().imported)
    }

    @Test fun invalidLegacyRowsCannotBeSilentlyDroppedAndArchived() = runBlocking {
        val file = File(app.filesDir, "invalid-plans/plans.json").apply { parentFile.mkdirs() }
        val damaged = """{"plans":[{"id":"valuable","title":"Do not drop","trigger":{"type":"future-format"}}],"history":[]}"""
        file.writeText(damaged)
        host.startAll()
        val ledger = PlanLedger(requireNotNull(context).facts, file)
        try { ledger.load(); fail("An undecodable row must keep its source") } catch (_: IllegalArgumentException) { }
        assertEquals(damaged, file.readText())
        assertFalse(ledger.view.host().imported)
    }

    @Test fun invalidNestedActionsAndHistoryPreserveTheWholeOriginalBook() = runBlocking {
        host.startAll()
        val actionBodies = listOf("""{"server":"home"}""", """{"server":"home","tool":"set","arguments":"invalid"}""")
        val plan = """{"id":"kept","title":"Keep the action","trigger":{"type":"once","at":1},"actions":[%s]}"""
        val books = actionBodies.map { """{"plans":[${plan.format(it)}],"history":[]}""" } +
            """{"plans":[],"history":[{"planId":"kept","title":"history","at":1,"note":[] }]}"""
        books.forEachIndexed { index, damaged ->
            val file = File(app.filesDir, "nested-$index/plans.json").apply { parentFile.mkdirs(); writeText(damaged) }
            val ledger = PlanLedger(requireNotNull(context).facts, file)
            try { ledger.load(); fail("Invalid nested values must remain recoverable") } catch (_: IllegalArgumentException) { }
            assertEquals(damaged, file.readText())
            assertFalse(ledger.view.host().imported)
            assertFalse(File(file.parentFile, "legacy-0.5").exists())
        }
    }

    @Test fun aValidLegacyPlanWithLargeActionArgumentsStillImports() = runBlocking {
        val action = PlanAction("home", "set_scene", buildJsonObject { put("scene", "x".repeat(80_000)) }, "Scene")
        val old = PlanBook().add("scene", "Scene due", null, PlanTrigger.Once(1), null, listOf(action)).getOrThrow()
        val file = File(app.filesDir, "large-plans/plans.json").apply { parentFile.mkdirs() }
        file.writeText(encodePlanFile(listOf(old), emptyList()))
        assertTrue(file.length() > 64 * 1024)
        host.startAll()
        val ledger = PlanLedger(requireNotNull(context).facts, file)
        val state = ledger.load()
        assertEquals(listOf(old), state.plans)
        assertTrue(state.imported)
        val body = ledger.planBody(old)
        requireNotNull(context).facts.append(null, "fired", buildJsonObject {
            put("plan", body); put("dueAt", 1); put("at", 2)
        }, "fired:${old.id}:1")
        file.delete()
        val reopened = PlanLedger(requireNotNull(context).facts, file)
        reopened.load()
        var calls = 0
        PlanEffects(reopened, AutomationPolicy(emptyList()), ConfirmationMode.ALLOW_ALL_SESSION,
            call = { actual -> assertEquals(action, actual); calls++; null }, deliver = {}).recover()
        assertEquals(1, calls)
        assertEquals(1, reopened.state().outcomes.size)
    }

    @Test fun aDroppedDeliveryDoesNotClaimTheReminderWasSaid() {
        val plan = PlanBook().add("water", "Drink water", null, PlanTrigger.Once(1), null).getOrThrow()
        val projection = PlanProjection("plans")
        val fired = buildJsonObject { put("plan", encodePlan(plan)); put("dueAt", 1); put("at", 2) }
        val state = projection.apply(projection.initial(), cc.noharry.agent.spi.SessionEvent(
            threadId = "", seq = 1, recordedAtEpochMillis = 2, type = cc.noharry.agent.spi.SessionEventType.FACT,
            payload = cc.noharry.agent.spi.SessionEventPayload.Fact("plans", "fired", "fired:${plan.id}:1", fired.logValue())))
        val after = projection.apply(state, cc.noharry.agent.spi.SessionEvent(threadId = "", seq = 2, recordedAtEpochMillis = 3,
            type = cc.noharry.agent.spi.SessionEventType.DELIVERY_DONE,
            payload = cc.noharry.agent.spi.SessionEventPayload.DeliveryDone("plans:${plan.id}:1", "deleted", "turn", "DROPPED")))
        assertTrue(after.history.none { it.note.code in setOf("PLANS_NOTE_REMINDED", "PLANS_NOTE_HANDED", "PLANS_NOTE_LATE") })
    }

    @Test fun restartingAfterAnActionClaimDoesNotRepeatTheExternalAction() = runBlocking {
        host.startAll()
        val facts = requireNotNull(context).facts
        val file = File(app.filesDir, "claimed-plans/plans.json")
        val ledger = PlanLedger(facts, file)
        val action = PlanAction("home", "set_light", JsonObject(emptyMap()), "Light")
        val plan = ledger.change { it.add("light", "", null, PlanTrigger.Once(1), null, listOf(action)) }.getOrThrow()
        facts.append(null, "fired", buildJsonObject { put("plan", encodePlan(plan)); put("dueAt", 1); put("at", 2) }, "fired:${plan.id}:1")
        var calls = 0
        try {
            PlanEffects(ledger, AutomationPolicy(emptyList()), ConfirmationMode.ALLOW_ALL_SESSION,
                call = { calls++; throw PlanProcessDeath() }, deliver = {}).recover()
        } catch (_: PlanProcessDeath) { /* restart below */ }
        host.setEnabled("plans", false)
        AppServerTesting.reset()
        host.setEnabled("plans", true)
        val reopened = PlanLedger(requireNotNull(context).facts, file)
        reopened.load()
        PlanEffects(reopened, AutomationPolicy(emptyList()), ConfirmationMode.ALLOW_ALL_SESSION,
            call = { calls++; null }, deliver = {}).recover()
        assertEquals(1, calls)
        assertEquals(1, reopened.view.host().outcomes.size)
        assertTrue(reopened.view.host().outcomes.values.single().toString().contains("OUTCOME_UNKNOWN"))
    }
}
private class PlanProcessDeath : Error()

private fun JsonElement.logValue(): cc.noharry.agent.spi.SessionJson = when (this) {
    JsonNull -> cc.noharry.agent.spi.SessionJson.Null
    is JsonObject -> cc.noharry.agent.spi.SessionJson.Object(mapValues { it.value.logValue() })
    is JsonArray -> cc.noharry.agent.spi.SessionJson.Array(map { it.logValue() })
    is JsonPrimitive -> when {
        isString -> cc.noharry.agent.spi.SessionJson.Text(content)
        booleanOrNull != null -> cc.noharry.agent.spi.SessionJson.Bool(booleanOrNull!!)
        else -> cc.noharry.agent.spi.SessionJson.Number(content)
    }
}
