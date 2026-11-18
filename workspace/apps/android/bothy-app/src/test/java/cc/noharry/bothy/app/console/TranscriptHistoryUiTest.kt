package cc.noharry.bothy.app.console

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import cc.noharry.agent.appserver.protocol.ConversationItem
import cc.noharry.agent.appserver.protocol.TranscriptRole
import cc.noharry.agent.appserver.protocol.client.ServerState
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
@Config(sdk = [28], qualifiers = "en", application = Application::class)
class TranscriptHistoryUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pagingIsHiddenForOlderServersAndWhenTheWholeThreadIsLoaded() {
        var state by mutableStateOf(pageable().copy(protocolVersion = 1))
        val actions = RecordedActions().actions
        compose.setContent { ConsoleTheme { TranscriptHistory(state, actions) } }
        compose.onNodeWithText(LOAD).assertDoesNotExist()
        compose.runOnIdle { state = state.copy(protocolVersion = 2) }
        compose.onNodeWithText(LOAD).assertExists()
        compose.runOnIdle { state = state.copy(threadHasOlder = emptyMap()) }
        compose.onNodeWithText(LOAD).assertDoesNotExist()
    }

    @Test fun aRequestUsesTheFirstLoggedRowAndCanBeRetriedWithoutDuplicateClicks() {
        val sent = mutableListOf<Pair<String, Long>>()
        var finish: ((Boolean) -> Unit)? = null
        val actions = RecordedActions().actions.copy(loadOlder = { thread, before, done ->
            sent += thread to before
            finish = done
        })
        compose.setContent { ConsoleTheme { TranscriptHistory(pageable(), actions) } }
        compose.onNodeWithText(LOAD).performClick()
        assertEquals(listOf("thread" to 900L), sent)
        compose.onNodeWithText("Loading earlier messages…").assertIsNotEnabled()
        compose.runOnIdle { finish!!(false) }
        compose.onNodeWithText("Try loading earlier messages again").performClick()
        assertEquals(listOf("thread" to 900L, "thread" to 900L), sent)
        compose.runOnIdle { finish!!(true) }
        compose.onNodeWithText(LOAD).assertExists()
    }

    private fun pageable() = ServerState(activeSessionId = "thread", protocolVersion = 2,
        threadHasOlder = mapOf("thread" to true), items = listOf(
            ConversationItem.MessageItem(-12, TranscriptRole.STATUS, "ephemeral"),
            ConversationItem.TurnHeader(900, "You", "earlier", "earlier"),
            ConversationItem.MessageItem(400, TranscriptRole.ASSISTANT, "later"),
        ))

    private companion object { const val LOAD = "Load earlier messages" }
}
