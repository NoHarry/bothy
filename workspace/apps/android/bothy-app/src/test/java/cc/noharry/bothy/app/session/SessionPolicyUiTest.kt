package cc.noharry.bothy.app.session

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import cc.noharry.agent.appserver.protocol.Preferences
import cc.noharry.agent.appserver.protocol.SessionPolicy
import cc.noharry.agent.appserver.protocol.client.ServerState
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

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "w400dp-h900dp-port")
class SessionPolicyUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun aNewSessionOnEveryWakeIsSaved() {
        val saved = mutableListOf<SessionPolicy>()
        val actions = RecordedActions().actions.copy(setSessionPolicy = { saved += it })
        val policy = SessionPolicy()
        val state = ServerState(connected = true, preferences = Preferences(sessionPolicy = policy))
        compose.setContent {
            ConsoleTheme {
                CompositionLocalProvider(LocalServer provides ServerAccess(state, FakeModelServer(emptyList()))) {
                    SettingsSessionGroup(state, actions)
                }
            }
        }
        compose.onNode(isToggleable()).performClick()
        compose.waitForIdle()
        assertEquals(listOf(policy.copy(everyWake = true)), saved.toList())
    }
}
