package cc.noharry.bothy.app.phone

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.SessionSummary
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.bothy.app.R
import cc.noharry.bothy.app.console.ConsoleTheme
import cc.noharry.bothy.app.frontend.LocalServer
import cc.noharry.bothy.app.frontend.ServerAccess
import cc.noharry.bothy.app.model.FakeModelServer
import cc.noharry.bothy.app.model.RecordedActions
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** After a start the server reads the conversations newest first; the drawer says the rest are on their way. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], application = Application::class, qualifiers = "w360dp-h800dp-port")
class SessionsLoadingUiTest {
    @get:Rule
    val compose = createComposeRule()
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val loading = app.getString(R.string.sessions_loading)

    private fun show(initial: ServerState): (ServerState) -> Unit {
        var state by mutableStateOf(initial)
        compose.setContent {
            ConsoleTheme {
                CompositionLocalProvider(LocalServer provides ServerAccess(state, FakeModelServer(emptyList()))) {
                    PhoneDrawer(state, open = true, showA2a = false, actions = RecordedActions().actions, onGo = {})
                }
            }
        }
        return { state = it }
    }

    @Test
    fun aListStillFillingSaysSoUntilItIsRead() {
        val newest = SessionSummary("s1", "the newest", System.currentTimeMillis(), 1, "")
        val update = show(ServerState(connected = true, sessions = listOf(newest), sessionsLoading = true))
        compose.onNodeWithText("the newest").assertExists()
        compose.onNodeWithText(loading).assertExists()
        update(ServerState(connected = true, sessions = listOf(newest), sessionsLoading = false))
        compose.waitForIdle()
        compose.onNodeWithText(loading).assertDoesNotExist()
    }

    @Test
    fun anEmptyListStillFillingIsNotShownAsEmpty() {
        show(ServerState(connected = true, sessionsLoading = true))
        compose.onNodeWithText(loading).assertExists()
        compose.onNodeWithText(app.getString(R.string.phone_drawer_empty)).assertDoesNotExist()
    }
}
