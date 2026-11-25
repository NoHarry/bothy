package cc.noharry.bothy.app.session

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.Preferences
import cc.noharry.agent.appserver.protocol.SessionLimitPreview
import cc.noharry.agent.appserver.protocol.SessionPolicy
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.bothy.app.R
import cc.noharry.bothy.app.console.ConsoleTheme
import cc.noharry.bothy.app.frontend.LocalServer
import cc.noharry.bothy.app.frontend.ServerAccess
import cc.noharry.bothy.app.model.FakeModelServer
import cc.noharry.bothy.app.model.RecordedActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** P2: the dialog counts what the server listed, and confirming deletes exactly those, through the confirmation. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "w400dp-h900dp-port")
class SessionLimitConfirmUiTest {
    @get:Rule
    val compose = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val saved = mutableListOf<SessionPolicy>()
    private val confirmed = mutableListOf<Pair<SessionPolicy, SessionLimitPreview>>()
    private val listed = listOf("limit-1", "limit-2")
    private var preview = SessionLimitPreview(listed.size, listed, token = "preview-token")

    private fun show(policy: SessionPolicy) {
        val actions = RecordedActions().actions.copy(
            setSessionPolicy = { saved += it },
            previewSessionLimit = { _, answer -> answer(preview) },
            confirmSessionLimit = { next, previewed -> confirmed += next to previewed },
        )
        val state = ServerState(connected = true, preferences = Preferences(sessionPolicy = policy))
        compose.setContent {
            ConsoleTheme {
                CompositionLocalProvider(LocalServer provides ServerAccess(state, FakeModelServer(emptyList()))) {
                    SettingsSessionGroup(state, actions)
                }
            }
        }
    }

    @Test
    fun turningTheLimitOnConfirmsTheListedConversationsAndNothingElse() {
        show(SessionPolicy(maxSessions = 20))
        // The second switch is the limit's (the first is "every wake").
        compose.onAllNodes(isToggleable())[1].performClick()
        compose.onNodeWithText(app.resources.getQuantityString(R.plurals.session_limit_confirm_title, 2, 2)).assertExists()
        compose.onNodeWithText(app.getString(R.string.session_limit_confirm)).performClick()
        compose.waitForIdle()
        assertEquals(listOf(SessionPolicy(maxSessions = 20, limitSessions = true) to preview), confirmed.toList())
        assertEquals("confirmed through the confirmation, not a plain save", emptyList<SessionPolicy>(), saved.toList())
    }

    @Test
    fun theDialogSaysWhatTheLimitDoesFromNowOnAndOtherChangesNeverAsk() {
        show(SessionPolicy(maxSessions = 20))
        compose.onAllNodes(isToggleable())[1].performClick()
        compose.onNodeWithText(app.resources.getQuantityString(R.plurals.session_limit_confirm_text, 2, 2, 20)).assertExists()
        compose.onNodeWithText("From now on, each new session deletes the least recently used beyond 20", substring = true).assertExists()
    }

    @Test
    fun aChangeThatDoesNotTightenTheLimitIsSavedWithoutAsking() {
        show(SessionPolicy(maxSessions = 20, limitSessions = true))
        // "Every wake" on: it changes no limit, so it is saved as it is, with no preview and no deletion.
        compose.onAllNodes(isToggleable())[0].performClick()
        compose.waitForIdle()
        assertEquals(listOf(SessionPolicy(everyWake = true, maxSessions = 20, limitSessions = true)), saved.toList())
        assertEquals(emptyList<Pair<SessionPolicy, SessionLimitPreview>>(), confirmed.toList())
    }

    @Test
    fun aLimitWithNothingToDeleteNowIsStillConfirmedNotSaved() {
        // Q2: a plain save of a limit turned on is refused by the server, so even an empty preview is confirmed.
        preview = SessionLimitPreview(token = "empty-preview")
        show(SessionPolicy(maxSessions = 20))
        compose.onAllNodes(isToggleable())[1].performClick()
        compose.waitForIdle()
        assertEquals(listOf(SessionPolicy(maxSessions = 20, limitSessions = true) to preview), confirmed.toList())
        assertEquals(emptyList<SessionPolicy>(), saved.toList())
    }
}
