@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.plans

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.*
import cc.noharry.agent.appserver.server.*
import cc.noharry.agent.runtime.LogProjectionHarness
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

    @Test fun preUpgradeOrCorruptPlansJsonDoesNotBlockLoadingOrCreateArchive() = runBlocking {
        val cases = listOf(
            "{\"plans\":[{\"title\":\"truncated\"",
            """{"plans":[{"id":"old","title":"Legacy","trigger":{"type":"once","at":1}}],"history":[]}""",
            """{"plans":[{"id":"bad","title":"Future","trigger":{"type":"future-format"}}],"history":[]}""",
        )
        host.startAll()
        cases.forEachIndexed { index, raw ->
            val file = File(app.filesDir, "discard-$index/plans.json").apply { parentFile.mkdirs(); writeText(raw) }
            val ledger = PlanLedger(requireNotNull(context).facts, file)
            val state = ledger.load()
            assertTrue(state.plans.isEmpty())
            assertFalse(File(file.parentFile, "legacy-0.5").exists())
            assertTrue(file.readText().contains("\"seq\""))
        }
    }

    @Test fun planWithLargeActionArgumentsRoundTripsThroughBlobsAcrossReopen() = runBlocking {
        val action = PlanAction("home", "set_scene", buildJsonObject { put("scene", "x".repeat(80_000)) }, "Scene")
        val file = File(app.filesDir, "large-plans/plans.json").apply { parentFile.mkdirs() }
        host.startAll()
        val ledger = PlanLedger(requireNotNull(context).facts, file)
        val created = ledger.change { it.add("scene", "Scene due", null, PlanTrigger.Once(1), null, listOf(action)) }.getOrThrow()
        assertTrue(file.length() > 64 * 1024)
        val body = ledger.planBody(created)
        requireNotNull(context).facts.append(null, "fired", buildJsonObject {
            put("plan", body); put("dueAt", 1); put("at", 2)
        }, "fired:${created.id}:1")
        file.delete()
        host.setEnabled("plans", false)
        AppServerTesting.reset()
        host.setEnabled("plans", true)
        val reopened = PlanLedger(requireNotNull(context).facts, file)
        val state = reopened.load()
        assertEquals(listOf(created.copy(lastDueAtMillis = 1, lastFiredAtMillis = 2, firedCount = 1, end = PlanEnd.DONE)), state.plans)
        var calls = 0
        PlanEffects(reopened, AutomationPolicy(emptyList()), ConfirmationMode.ALLOW_ALL_SESSION,
            call = { actual -> assertEquals(action, actual); calls++; null }, deliver = {}).recover()
        assertEquals(1, calls)
        assertEquals(1, reopened.state().outcomes.size)
    }

    @Test fun planProjectionPassesHardenedProjectionHarness() {
        val plan = PlanBook().add("water", "Drink water", null, PlanTrigger.Once(1), null).getOrThrow()
        val events = listOf(
            cc.noharry.agent.spi.SessionEvent(
                threadId = "", seq = 1, recordedAtEpochMillis = 1, type = cc.noharry.agent.spi.SessionEventType.FACT,
                payload = cc.noharry.agent.spi.SessionEventPayload.Fact(
                    "plans", "book", null,
                    buildJsonObject { put("op", "CREATE"); put("plan", encodePlan(plan)) }.logValue(),
                ),
            ),
            cc.noharry.agent.spi.SessionEvent(
                threadId = "", seq = 2, recordedAtEpochMillis = 2, type = cc.noharry.agent.spi.SessionEventType.FACT,
                payload = cc.noharry.agent.spi.SessionEventPayload.Fact(
                    "plans", "fired", "fired:${plan.id}:1",
                    buildJsonObject { put("plan", encodePlan(plan)); put("dueAt", 1); put("at", 2) }.logValue(),
                ),
            ),
            cc.noharry.agent.spi.SessionEvent(
                threadId = "", seq = 3, recordedAtEpochMillis = 3, type = cc.noharry.agent.spi.SessionEventType.DELIVERY_QUEUED,
                payload = cc.noharry.agent.spi.SessionEventPayload.DeliveryQueued(
                    key = "plans:${plan.id}:1",
                    plugin = "plans",
                    shown = "due",
                    title = "plan",
                    forModel = "due",
                ),
            ),
            cc.noharry.agent.spi.SessionEvent(
                threadId = "", seq = 4, recordedAtEpochMillis = 4, type = cc.noharry.agent.spi.SessionEventType.DELIVERY_DONE,
                payload = cc.noharry.agent.spi.SessionEventPayload.DeliveryDone("plans:${plan.id}:1", "t1", "turn1", "RECORDED"),
            ),
        )
        LogProjectionHarness.check(PlanProjection("plans"), events)
    }

    @Test fun sqliteReopenRecoversQueuedDeliveryAndActionAcrossStoreRestart() = runBlocking {
        host.startAll()
        val file = File(app.filesDir, "sqlite-firing/plans.json")
        val action = PlanAction("home", "set_light", JsonObject(emptyMap()), "Light")
        val firstLedger = PlanLedger(requireNotNull(context).facts, file)
        val plan = firstLedger.change { it.add("灯", "灯已到点", null, PlanTrigger.Once(1), null, listOf(action)) }.getOrThrow()
        requireNotNull(context).facts.append(null, "fired", buildJsonObject {
            put("planId", plan.id); put("plan", encodePlan(plan)); put("dueAt", 1); put("at", 2); put("late", false)
        }, "fired:${plan.id}:1")
        var calls = 0
        var queued = 0
        try {
            PlanEffects(firstLedger, AutomationPolicy(emptyList()), ConfirmationMode.ALLOW_ALL_SESSION,
                call = { calls++; null },
                deliver = { firing ->
                    queued++
                    requireNotNull(context).deliver(Delivery(shown = "due", title = "计划", forModel = "due", said = "灯已到点", key = firing.key))
                    throw PlanProcessDeath()
                },
            ).recover()
        } catch (_: PlanProcessDeath) { /* crash right after durable SQLite enqueue */ }
        assertEquals(1, calls)
        assertEquals(1, queued)
        host.setEnabled("plans", false)
        AppServerTesting.reset()
        host.setEnabled("plans", true)
        val reopened = PlanLedger(requireNotNull(context).facts, file)
        reopened.load()
        PlanEffects(reopened, AutomationPolicy(emptyList()), ConfirmationMode.ALLOW_ALL_SESSION,
            call = { calls++; null },
            deliver = { queued++ },
        ).recover()
        assertEquals("reopen must not repeat committed action", 1, calls)
        assertEquals("reopen must not re-enqueue durable delivery", 1, queued)
        assertEquals(setOf("plans:${plan.id}:1"), reopened.state().queued)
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
