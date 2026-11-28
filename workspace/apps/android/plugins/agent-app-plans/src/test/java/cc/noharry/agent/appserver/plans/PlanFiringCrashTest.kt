@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.agent.appserver.plans

import cc.noharry.agent.appserver.protocol.ConfirmationMode
import cc.noharry.agent.appserver.protocol.Plan
import cc.noharry.agent.appserver.protocol.PlanAction
import cc.noharry.agent.appserver.protocol.PlanTrigger
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.server.Fact
import cc.noharry.agent.appserver.server.FactView
import cc.noharry.agent.appserver.server.PluginFacts
import cc.noharry.agent.appserver.server.TranscriptRow
import cc.noharry.agent.spi.LogProjection
import cc.noharry.agent.spi.SessionEvent
import cc.noharry.agent.spi.SessionEventPayload
import cc.noharry.agent.spi.SessionEventType
import cc.noharry.agent.spi.SessionJson
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Simulated death happens after durable acceptance, including the window before the caller sees its return. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlanFiringCrashTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun everyDurableBoundaryRecoversOneDeliveryAndAtMostOneAction() = runBlocking {
        for (boundary in 1..5) {
            val facts = MemoryPlanFacts()
            val cache = File(temporary.newFolder(), "plans.json")
            var ledger = PlanLedger(facts, cache)
            val plan = ledger.change { it.add("灯", "灯已到点", null, PlanTrigger.Once(1), null, listOf(action)) }.getOrThrow()
            var calls = 0
            fun effects() = PlanEffects(ledger, AutomationPolicy(emptyList()), ConfirmationMode.ALLOW_ALL_SESSION,
                call = { calls++; null }, deliver = { firing ->
                    facts.event(SessionEventPayload.DeliveryQueued(firing.key, "plans", shown = "due", title = "plan", forModel = "due"))
                    facts.event(SessionEventPayload.DeliveryDone(firing.key, "thread", "turn", "RECORDED"))
                })
            facts.writes = 0
            facts.cutAfter = boundary
            try { fired(facts, plan); effects().recover() } catch (_: SimulatedDeath) { /* new process below */ }
            facts.cutAfter = Int.MAX_VALUE
            facts.writes = 0
            ledger = PlanLedger(facts, cache)
            ledger.load()
            effects().recover()
            // The delivery journal owns an already queued delivery after restart; the plan must not enqueue it again.
            val state = ledger.view.host()
            (state.queued - state.delivered).forEach { key -> facts.event(SessionEventPayload.DeliveryDone(key, "thread", "turn", "RECORDED")) }
            effects().recover()
            assertEquals("boundary $boundary", if (boundary == 2) 0 else 1, calls)
            assertEquals(1, facts.events.count { it.payload is SessionEventPayload.DeliveryQueued })
            assertEquals(1, facts.events.count { it.payload is SessionEventPayload.DeliveryDone })
            assertEquals(1, ledger.view.host().history.count { it.note.code == "PLANS_NOTE_REMINDED" })
            assertEquals(1, ledger.view.host().plans.single().firedCount)
            if (boundary == 2) {
                val done = facts.events.mapNotNull { it.payload as? SessionEventPayload.Fact }.single { it.kind == "action.done" }
                assertEquals(SessionJson.Text("OUTCOME_UNKNOWN"), (done.body as SessionJson.Object).values["code"])
                assertEquals(0, calls)
            }
        }
    }

    @Test fun aProcessLostAfterTheMcpEffectNeverRunsItAgain() = runBlocking {
        val facts = MemoryPlanFacts()
        val ledger = PlanLedger(facts, File(temporary.newFolder(), "plans.json"))
        val plan = ledger.change { it.add("灯", "已到点", null, PlanTrigger.Once(1), null, listOf(action)) }.getOrThrow()
        fired(facts, plan)
        var calls = 0
        try {
            PlanEffects(ledger, AutomationPolicy(emptyList()), ConfirmationMode.ALLOW_ALL_SESSION,
                call = { calls++; throw SimulatedDeath() }, deliver = {}).recover()
        } catch (_: SimulatedDeath) { /* MCP may have succeeded: no result is trustworthy. */ }
        PlanEffects(ledger, AutomationPolicy(emptyList()), ConfirmationMode.ALLOW_ALL_SESSION,
            call = { calls++; null }, deliver = {}).recover()
        assertEquals(1, calls)
        assertTrue(ledger.view.host().outcomes.values.single().more.isNotEmpty())
    }

    @Test fun enqueueDoesNotClaimTheReminderWasDelivered() = runBlocking {
        val facts = MemoryPlanFacts()
        val ledger = PlanLedger(facts, File(temporary.newFolder(), "plans.json"))
        val plan = ledger.change { it.add("水", "喝水", null, PlanTrigger.Once(1), null) }.getOrThrow()
        fired(facts, plan)
        val key = ledger.view.host().firings.keys.single()
        facts.event(SessionEventPayload.DeliveryQueued(key, "plans", shown = "due", title = "plan", forModel = "due"))
        assertTrue(ledger.view.host().history.isEmpty())
        facts.event(SessionEventPayload.DeliveryDone(key, "thread", "turn", "RECORDED"))
        assertEquals("PLANS_NOTE_REMINDED", ledger.view.host().history.single().note.code)
    }

    @Test fun cacheDeletionOrCorruptionCannotEraseTheBookAndOverwritesLegacyFile() = runBlocking {
        val facts = MemoryPlanFacts()
        val cache = File(temporary.newFolder(), "plans.json")
        val legacy = PlanBook().add("旧计划", "喝水", null, PlanTrigger.Once(1), null).getOrThrow()
        cache.writeText(encodePlanFile(listOf(legacy), emptyList()))
        // D2: pre-0.6 plans.json is discarded, not imported, and overwritten with the seq-stamped cache.
        val initial = PlanLedger(facts, cache).load()
        assertTrue(initial.plans.isEmpty())
        assertFalse(File(cache.parentFile, "legacy-0.5").exists())
        assertTrue(cache.readText().contains("\"seq\""))

        val created = PlanLedger(facts, cache).change {
            it.add("新计划", "喝水", null, PlanTrigger.Once(2), null)
        }.getOrThrow()
        cache.writeText("broken cache")
        assertEquals(listOf(created), PlanLedger(facts, cache).load().plans)
        cache.delete()
        assertEquals(listOf(created), PlanLedger(facts, cache).load().plans)
        assertTrue(facts.events.mapNotNull { it.payload as? SessionEventPayload.Fact }.none { it.kind == "imported" })
        assertTrue(cache.readText().contains("\"seq\""))
    }

    @Test fun failedDurableMutationPublishesNoNewPlan() = runBlocking {
        val facts = MemoryPlanFacts()
        val cache = File(temporary.newFolder(), "plans.json")
        val ledger = PlanLedger(facts, cache)
        ledger.load()
        facts.failBefore = true
        val result = runCatching { ledger.change { it.add("水", "喝水", null, PlanTrigger.Once(1), null) } }
        assertTrue(result.isFailure)
        assertTrue(ledger.view.host().plans.isEmpty())
        assertTrue(decodePlanFile(cache.readText()).first.isEmpty())
    }

    private suspend fun fired(facts: MemoryPlanFacts, plan: Plan) {
        facts.append(null, "fired", buildJsonObject {
            put("planId", plan.id); put("plan", encodePlan(plan)); put("dueAt", 1); put("at", 2); put("late", false)
        }, "fired:${plan.id}:1")
    }

    private val action = PlanAction("home", "set_light", JsonObject(emptyMap()), "灯")
}

private class SimulatedDeath : Error()

/** A transport with durable unique keys. Each new projection folds only the accepted event bytes. */
private class MemoryPlanFacts : PluginFacts {
    override val namespace = "plans"
    val events = mutableListOf<SessionEvent>()
    var writes = 0
    var cutAfter = Int.MAX_VALUE
    var failBefore = false
    override suspend fun append(threadId: String?, kind: String, body: JsonObject, key: String?): Long {
        if (key != null) events.firstOrNull { (it.payload as? SessionEventPayload.Fact)?.let { it.kind == kind && it.key == key } == true }?.let { return it.seq }
        return event(SessionEventPayload.Fact(namespace, kind, key, body.sessionJson()))
    }
    fun event(payload: SessionEventPayload): Long {
        if (failBefore) throw java.io.IOException("storage full")
        val type = when (payload) {
            is SessionEventPayload.Fact -> SessionEventType.FACT
            is SessionEventPayload.DeliveryQueued -> SessionEventType.DELIVERY_QUEUED
            else -> SessionEventType.DELIVERY_DONE
        }
        val seq = events.size.toLong()
        events += SessionEvent(threadId = "", seq = seq, recordedAtEpochMillis = 3, type = type, payload = payload)
        if (++writes == cutAfter) throw SimulatedDeath()
        return seq
    }
    override fun <S : Any> projection(projection: LogProjection<S>): FactView<S> = object : FactView<S> {
        override suspend fun host(): S = events.fold(projection.initial(), projection::apply)
        override suspend fun thread(threadId: String): S = host()
        override fun follow(listener: (String?, S) -> Unit): AutoCloseable = AutoCloseable {}
    }
    override fun post(threadId: String?, kind: String, body: JsonObject) = error("not used")
    override suspend fun putBlob(threadId: String?, bytes: ByteArray, mediaType: String): String = error("not used")
    override suspend fun readBlob(threadId: String?, sha256: String): ByteArray? = error("not used")
    override fun renders(kind: String, row: (Fact) -> TranscriptRow?) = Unit
}

private fun JsonElement.sessionJson(): SessionJson = when (this) {
    JsonNull -> SessionJson.Null
    is JsonObject -> SessionJson.Object(mapValues { it.value.sessionJson() })
    is JsonArray -> SessionJson.Array(map { it.sessionJson() })
    is JsonPrimitive -> when {
        isString -> SessionJson.Text(content)
        booleanOrNull != null -> SessionJson.Bool(booleanOrNull!!)
        else -> SessionJson.Number(content)
    }
}
