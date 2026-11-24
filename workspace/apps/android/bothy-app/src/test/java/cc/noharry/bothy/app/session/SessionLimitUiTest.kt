package cc.noharry.bothy.app.session

import cc.noharry.agent.appserver.protocol.SessionPolicy
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.client.ServerState
import org.junit.Assert.assertEquals
import org.junit.Test

/** M1: the settings say how many conversations a limit deletes; none without one. */
class SessionLimitUiTest {
    private val sessions = (1..25).map { SessionSummary("s$it", "t", updatedAtEpochMillis = 1_000L - it, turnCount = 1, compactedSummary = "") } +
        SessionSummary("draft", "new", updatedAtEpochMillis = 2_000L, turnCount = 0, compactedSummary = "")

    @Test fun withoutTheLimitNoneIsDeletedHoweverMany() {
        assertEquals(0, sessionsDeletedBy(SessionPolicy(maxSessions = 1), ServerState(sessions = sessions)))
    }

    @Test fun aLimitDeletesTheOldestPastItButTheSelectedAndRunningOnes() {
        val state = ServerState(sessions = sessions, activeSessionId = "s25", runningThreads = mapOf("s24" to "r1"))
        assertEquals(5, sessionsDeletedBy(SessionPolicy(maxSessions = 20, limitSessions = true), ServerState(sessions = sessions)))
        assertEquals(3, sessionsDeletedBy(SessionPolicy(maxSessions = 20, limitSessions = true), state))
        assertEquals(0, sessionsDeletedBy(SessionPolicy(maxSessions = 30, limitSessions = true), state))
    }
}
