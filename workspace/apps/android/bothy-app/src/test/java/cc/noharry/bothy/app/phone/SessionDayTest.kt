package cc.noharry.bothy.app.phone

import cc.noharry.agent.appserver.protocol.NEW_SESSION_TITLE
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.bothy.app.R
import cc.noharry.bothy.app.session.visibleSidebarSessions
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionDayTest {
    @Test
    fun groupsSessionsByLocalDay() {
        val now = 1_700_000_000_000L
        assertEquals(SessionDay.TODAY, sessionDay(now, now))
        assertEquals(SessionDay.YESTERDAY, sessionDay(now - 24L * 60L * 60L * 1000L, now))
        assertEquals(SessionDay.THIS_WEEK, sessionDay(now - 3L * DAY, now))
        assertEquals(SessionDay.EARLIER, sessionDay(now - 8L * DAY, now))
    }

    @Test
    fun drawerGroupingFollowsTheQueryAndTheDay() {
        val now = 1_700_000_000_000L
        val sessions = listOf(
            summary("a", "买菜", now),
            summary("b", "修灯", now - 24L * 60L * 60L * 1000L),
        )
        assertEquals(listOf("a"), groupDrawerSessions(sessions, "菜", now).single().second.map { it.sessionId })
        assertEquals(SessionDay.YESTERDAY, groupDrawerSessions(sessions, "", now)[1].first)
    }

    @Test
    fun activeNewDraftAppearsImmediatelyOnTabletAndPhoneWhileStaleEmptyChatsStayHidden() {
        val now = 1_700_000_000_000L
        val sessions = listOf(
            summary("draft", NEW_SESSION_TITLE, now, turns = 0),
            summary("a", "买菜", now - 1_000L, turns = 2),
            summary("stale-empty", NEW_SESSION_TITLE, now - 5_000L, turns = 0),
        )
        // Server state immediately after clicking New Conversation: 0 turns, 0 items, activeSessionId = "draft".
        val draftState = ServerState(activeSessionId = "draft", sessions = sessions, items = emptyList())

        // Tablet sidebar (SessionPane): shows the newly created 0-turn draft + non-empty chats, hides stale empty.
        assertEquals(listOf("draft", "a"), visibleSidebarSessions(draftState.sessions, draftState.activeSessionId).map { it.sessionId })

        // Phone drawer (PhoneDrawer): shows the newly created 0-turn draft immediately even with empty items!
        assertEquals(listOf("draft", "a"), drawerSessionsForState(draftState, nowMillis = now).flatMap { it.second }.map { it.sessionId })

        // Leaving the empty draft hides it on both tablet and phone.
        val leftState = draftState.copy(activeSessionId = "a")
        assertEquals(listOf("a"), visibleSidebarSessions(leftState.sessions, leftState.activeSessionId).map { it.sessionId })
        assertEquals(listOf("a"), drawerSessionsForState(leftState, nowMillis = now).flatMap { it.second }.map { it.sessionId })

        // Unselected 0-turn conversations stay hidden when started is null.
        assertEquals(listOf("a"), groupDrawerSessions(sessions, "", now).flatMap { it.second }.map { it.sessionId })
    }

    @Test
    fun theGreetingFollowsTheHour() {
        assertEquals(R.string.phone_greeting_morning, greetingFor(8))
        assertEquals(R.string.phone_greeting_afternoon, greetingFor(15))
        assertEquals(R.string.phone_greeting_evening, greetingFor(21))
        assertEquals(R.string.phone_greeting_evening, greetingFor(2))
    }

    private companion object {
        const val DAY = 24L * 60L * 60L * 1000L
    }

    private fun summary(id: String, title: String, updated: Long, turns: Int = 1) = SessionSummary(
        sessionId = id,
        title = title,
        updatedAtEpochMillis = updated,
        turnCount = turns,
        compactedSummary = "",
    )
}
