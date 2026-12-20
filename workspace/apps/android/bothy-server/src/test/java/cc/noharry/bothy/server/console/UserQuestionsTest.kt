@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.console

import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnId
import cc.noharry.bothy.server.voice.tts.RuntimeRunScope
import cc.noharry.bothy.server.voice.tts.TtsAnnouncer
import cc.noharry.bothy.server.voice.tts.TtsConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * An asynchronous question is said once per question.
 */
class UserQuestionsTest {
    @Test fun asyncQuestionsSpeakOncePerIdWithoutFinalizingTheOriginalTask() = runBlocking {
        val spoken = mutableListOf<Pair<String, Boolean>>()
        val speaker = TtsAnnouncer(this, textOutput = { text, final -> spoken += text to final })
        val scope = RuntimeRunScope("session", "run")
        val question = SessionItem.Question(ItemId("run/q/0"), TurnId("run"), "去哪？", async = true)
        val event = TurnEvent.ItemStarted(question)
        repeat(2) { speaker.observe(scope, event, TtsConfig()) { true } }
        speaker.observe(scope, TurnEvent.ItemStarted(question.copy(id = ItemId("run/q/1"))), TtsConfig()) { true }
        assertEquals(listOf("去哪？" to false, "去哪？" to false), spoken)
        speaker.stop()
    }
}
