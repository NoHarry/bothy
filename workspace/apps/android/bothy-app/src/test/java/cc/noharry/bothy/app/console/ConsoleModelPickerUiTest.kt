package cc.noharry.bothy.app.console

import android.app.Application
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotSelected
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import cc.noharry.agent.appserver.protocol.ModelSelectParams
import cc.noharry.agent.appserver.protocol.SettingsRequests
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.bothy.app.model.FakeModelServer
import cc.noharry.bothy.app.model.RecordedActions
import cc.noharry.bothy.app.phone.PhoneComposer
import cc.noharry.bothy.app.phone.PhoneTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w800dp-h1200dp", application = Application::class)
class ConsoleModelPickerUiTest {
    @get:Rule val compose = createComposeRule()
    private val server = FakeModelServer(emptyList())
    private val actions = RecordedActions().actions.copy(selectModel = server::selectProfileModel)
    private val editor = composerEditor()

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w390dp-h844dp-port")
    @Test fun phoneChoosesTheSameNameFromAnotherProviderAndCloses() {
        compose.setContent {
            PhoneTheme { PhoneComposer("", {}, {}, ServerState(configEditor = editor), actions) }
        }
        chooseOtherProfile()
    }

    @Test fun tabletChoosesTheSameNameFromAnotherProviderAndCloses() {
        compose.setContent { ConsoleTheme { ModelMenu(editor, actions) } }
        chooseOtherProfile()
    }

    private fun chooseOtherProfile() {
        compose.onNodeWithText("shared").performClick()
        otherProfileRow().performClick()
        assertSelection()
        compose.onNodeWithText("Second service").assertDoesNotExist()
    }

    private fun otherProfileRow(): SemanticsNodeInteraction {
        compose.onNodeWithText("extra").assertExists()
        compose.onNodeWithText("Second service").assertExists()
        compose.onNodeWithText("Missing key").assertDoesNotExist()
        compose.onNode(hasText("shared") and isSelected()).assertExists()
        return compose.onNode(hasText("shared") and isNotSelected()).performScrollTo().assertIsDisplayed()
    }

    private fun assertSelection() {
        compose.runOnIdle {
            assertEquals(listOf(ModelSelectParams(profileId = "second", model = "shared")), server.sentFor(SettingsRequests.MODEL_SELECT))
        }
    }
}
