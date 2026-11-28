package cc.noharry.bothy.server.voice

import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.USER_STEERING_LABEL
import cc.noharry.agent.appserver.protocol.USER_TURN_LABEL
import cc.noharry.agent.appserver.session.UiState
import cc.noharry.bothy.server.voice.realtime.latestLocalReply
import org.junit.Assert.assertEquals
import org.junit.Test

class SteeringVoiceContextTest {
    @Test fun additionalUserWordsStayWithTheOriginalRequestAndItsReply() {
        val state = UiState(items = listOf(
            ConversationItem.TurnHeader(1, USER_TURN_LABEL, "Find a route", "Find a route"),
            ConversationItem.MessageItem(2, TranscriptRole.ASSISTANT, "Looking up routes"),
            ConversationItem.TurnHeader(3, USER_STEERING_LABEL, "Avoid highways", "Avoid highways"),
        ))
        assertEquals(listOf(true to "Find a route\nAvoid highways", false to "Looking up routes"), state.lastLocalExchange())
        assertEquals("Looking up routes", state.latestLocalReply())
        val next = state.copy(items = state.items + listOf(
            ConversationItem.TurnHeader(4, USER_TURN_LABEL, "Next task", "Next task"),
            ConversationItem.MessageItem(5, TranscriptRole.ASSISTANT, "Starting the next task"),
        ))
        assertEquals(listOf(true to "Next task", false to "Starting the next task"), next.lastLocalExchange())
        assertEquals("Starting the next task", next.latestLocalReply())

        // A brand-new turn without an assistant reply yet must NEVER fall back to an earlier turn's stale answer.
        val unansweredNewTurn = next.copy(
            runtimeStatus = "Working",
            items = next.items + ConversationItem.TurnHeader(6, USER_TURN_LABEL, "Brand new task", "Brand new task"),
        )
        assertEquals("Working", unansweredNewTurn.latestLocalReply())
        assertEquals("Working", unansweredNewTurn.latestLocalReply(turnStartId = 6L))
        // Conversely, a finalized turn bound to its own TurnHeader (4L) still finds its reply even if a newer TurnHeader (6L) was appended.
        assertEquals("Starting the next task", unansweredNewTurn.latestLocalReply(turnStartId = 4L))
    }
}
