package cc.noharry.bothy.app.console

import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.agent.appserver.protocol.ProviderProfileOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrontEndTest {
    @Test
    fun composerListsReadyProfilesInOrderAndSelectsOnlyTheActiveCopyOfASharedModel() {
        val editor = composerEditor()
        val groups = composerModelGroups(editor)
        assertEquals(listOf("first", "second"), groups.map { it.profileId })
        assertEquals(listOf("shared", "extra"), groups.first().models)
        assertEquals(listOf("shared", "other"), groups.last().models)
        assertTrue(groups.first().isSelected(editor, "shared"))
        assertFalse(groups.last().isSelected(editor, "shared"))
        assertFalse(groups.first().isSelected(editor, "extra"))
    }

    @Test
    fun composerFallsBackForAnUnreadyActiveProfileAndForLegacySnapshots() {
        val editor = composerEditor()
        val active = editor.profileOptions.first().copy(ready = false, models = emptyList())
        val second = editor.profileOptions.last().copy(models = emptyList())
        val legacy = editor.copy(profileOptions = emptyList(), modelOptions = listOf("a", "b"))
        val groups = composerModelGroups(legacy.copy(profileOptions = listOf(active, second)))
        assertEquals(listOf(listOf("a", "b"), listOf("shared")), groups.map { it.models })
        assertEquals(listOf(ComposerModelGroup("first", "First service", listOf("a", "b"))), composerModelGroups(legacy))
        assertEquals(listOf("shared"), composerModelGroups(legacy.copy(modelOptions = emptyList())).single().models)
        assertTrue(composerModelGroups(ProviderEditState()).isEmpty())
    }

    @Test
    fun autoFollowsTheScreenAndAChoiceOverridesIt() {
        assertTrue(FrontEnd.resolve(FrontEnd.Choice.AUTO, phoneScreen = true))
        assertFalse(FrontEnd.resolve(FrontEnd.Choice.AUTO, phoneScreen = false))
        assertTrue(FrontEnd.resolve(FrontEnd.Choice.PHONE, phoneScreen = false))
        assertFalse(FrontEnd.resolve(FrontEnd.Choice.CONSOLE, phoneScreen = true))
    }

    @Test
    fun aTabletHeldUprightGetsThePhoneScreensUnlessTheTabletIsChosen() {
        assertTrue(FrontEnd.resolve(FrontEnd.Choice.AUTO, phoneScreen = false, upright = true))
        assertFalse(FrontEnd.resolve(FrontEnd.Choice.AUTO, phoneScreen = false, upright = false))
        assertFalse(FrontEnd.resolve(FrontEnd.Choice.CONSOLE, phoneScreen = false, upright = true))
    }
}

internal fun composerEditor(): ProviderEditState {
    val first = ProviderProfileOption(
        "first", "First service", ModelProvider.OPENAI, ProviderEndpoint.CHAT_COMPLETIONS, "shared",
        selected = true, canDelete = false, models = listOf("shared", "extra"), ready = true,
    )
    return ProviderEditState(
        profileId = first.id, profileLabel = first.label, model = first.model, modelOptions = first.models,
        profileOptions = listOf(
            first,
            first.copy(id = "missing", label = "Missing key", selected = false, ready = false),
            first.copy(id = "empty", label = "Empty", selected = false, model = "", models = emptyList()),
            first.copy(id = "second", label = "Second service", selected = false, models = listOf("shared", "other")),
        ),
    )
}
