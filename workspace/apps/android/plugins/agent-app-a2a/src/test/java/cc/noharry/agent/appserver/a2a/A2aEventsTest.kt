package cc.noharry.agent.appserver.a2a

import cc.noharry.agent.ItemStatus
import cc.noharry.agent.NoticeKind
import cc.noharry.agent.TurnError
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.a2a.server.A2aOutput
import cc.noharry.agent.session.ItemId
import cc.noharry.agent.session.SessionId
import cc.noharry.agent.session.SessionItem
import cc.noharry.agent.session.TurnEvent
import cc.noharry.agent.session.TurnId
import cc.noharry.agent.session.TurnResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class A2aEventsTest {
    @Test
    fun canonicalTurnEventsMapToPublicA2aOutputs() {
        val sid = SessionId("s1")
        val tid = TurnId("t1")
        val started = a2aRuntimeOutput(TurnEvent.TurnStarted(sid, tid)) as A2aOutput.Status
        assertEquals("running", started.phase)

        val q = SessionItem.Question(ItemId("q1"), tid, "Which day?", listOf("Mon", "Tue"), async = false, status = ItemStatus.IN_PROGRESS)
        val qOut = a2aRuntimeOutput(TurnEvent.ItemStarted(q)) as A2aOutput.Question
        assertEquals("q1", qOut.questionId)
        assertEquals("pending", qOut.state)

        val retry = SessionItem.Notice(ItemId("n1"), tid, NoticeKind.RETRY, "retry")
        assertEquals("retry", (a2aRuntimeOutput(TurnEvent.ItemCompleted(retry)) as A2aOutput.Status).phase)
        val ws = SessionItem.Notice(ItemId("n2"), tid, NoticeKind.WORKSPACE_CHANGED, "ws")
        assertNull(a2aRuntimeOutput(TurnEvent.ItemCompleted(ws)))

        assertEquals(A2aOutput.State.COMPLETED, a2aTerminalState(TurnResult(tid, TurnStatus.COMPLETED, "ok", emptyList())))
        assertEquals(
            A2aOutput.State.REJECTED,
            a2aTerminalState(TurnResult(tid, TurnStatus.COMPLETED, "no", emptyList(), error = TurnError(BLOCKED_ANSWER_CODE, "blocked"))),
        )
        assertEquals(A2aOutput.State.INPUT_REQUIRED, a2aTerminalState(TurnResult(tid, TurnStatus.WAITING_FOR_ANSWER, "", emptyList())))
        assertEquals(A2aOutput.State.CANCELED, a2aTerminalState(TurnResult(tid, TurnStatus.INTERRUPTED, "", emptyList())))
        assertEquals(A2aOutput.State.FAILED, a2aTerminalState(TurnResult(tid, TurnStatus.FAILED, "", emptyList())))
    }
}
