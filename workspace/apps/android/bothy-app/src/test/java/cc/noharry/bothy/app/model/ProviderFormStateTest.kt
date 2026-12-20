package cc.noharry.bothy.app.model
import cc.noharry.agent.appserver.protocol.ModelProvider
import cc.noharry.agent.appserver.protocol.ModelSettingsView
import cc.noharry.agent.appserver.protocol.ProviderEndpoint
import cc.noharry.bothy.app.console.SettingsNavigationState
import cc.noharry.bothy.app.console.SettingsPage
import org.junit.Assert.*
import org.junit.Test

class ProviderFormStateTest {
    @Test fun manualModelAddsToCatalogWithoutSelectingIt() {
        val initial = ProviderDraft.new()
        val form = ProviderFormState(initial)
        form.label = "Manual provider"
        form.updateBaseUrl("https://example.test/v1")
        assertTrue(form.canSave(isNew = true))
        form.pendingModel = " private-model "
        assertEquals(listOf("private-model"), form.toDraft(initial).modelOptions)
        assertEquals("", form.toDraft(initial).model)
        form.addPendingModel()
        assertEquals(listOf("private-model"), form.modelOptions)
        assertEquals("", form.pendingModel)
    }

    @Test fun connectionEditsPreserveManualModelsAndComposerSelection() {
        val initial = ProviderDraft.new().copy(model = "current")
        val form = ProviderFormState(initial)
        form.pendingModel = "manual"
        form.addPendingModel()
        form.addModels(listOf("public", "public", " "))
        form.updateApiKey("placeholder")
        form.updateBaseUrl("https://example.test/v1")
        form.syncModelOptions(initial.copy(apiKey = "placeholder", baseUrl = form.baseUrl, modelOptions = listOf("latest")))
        assertEquals(listOf("current", "manual", "public", "latest"), form.modelOptions)
        assertEquals("current", form.toDraft(initial).model)
    }

    @Test fun confirmedModelsReplaceTheListAndTheFirstReplacesARetiredSelection() {
        // DeepSeek's official list on 2026-10-19: deepseek-flash and deepseek-v4-pro; deepseek-v4-flash is gone.
        val initial = ProviderDraft.new().copy(model = "deepseek-v4-flash", modelOptions = listOf("deepseek-v4-flash"))
        val form = ProviderFormState(initial)
        form.pendingModel = "manual"
        form.addPendingModel()

        form.offerFetchedModels(listOf("deepseek-flash", "deepseek-v4-pro", "deepseek-flash", " "))
        assertEquals("deepseek-v4-flash", form.model)
        assertEquals(setOf("deepseek-flash", "deepseek-v4-pro"), form.upstream?.checked)
        form.confirmFetchedModels()
        assertEquals(listOf("deepseek-flash", "deepseek-v4-pro"), form.modelOptions)
        assertEquals("deepseek-flash", form.toDraft(initial).model)
        assertEquals(listOf("deepseek-flash", "deepseek-v4-pro"), form.toDraft(initial).modelOptions)
        assertTrue(form.windowInputs.containsKey("deepseek-flash"))

        val listed = ProviderFormState(ProviderDraft.new().copy(model = "deepseek-v4-pro", modelOptions = listOf("old", "deepseek-v4-pro")))
        listed.offerFetchedModels(listOf("deepseek-flash", "deepseek-v4-pro"))
        assertEquals(setOf("deepseek-v4-pro"), listed.upstream?.checked)
        listed.upstream!!.selectShown()
        listed.confirmFetchedModels()
        assertEquals("deepseek-v4-pro", listed.model)
        // A service that lists nothing keeps the list it had.
        listed.offerFetchedModels(emptyList())
        assertNull(listed.upstream)
        assertEquals(listOf("deepseek-flash", "deepseek-v4-pro"), listed.modelOptions)
    }

    @Test fun largeCatalogStartsUncheckedAndCanBeFilteredWithoutChangingTheDraft() {
        val form = ProviderFormState(ProviderDraft.new().copy(model = "old"))
        form.offerFetchedModels(List(250) { "vendor/model-$it" })
        val picker = requireNotNull(form.upstream)
        assertTrue(picker.checked.isEmpty())
        picker.query = "MoDeL-24"
        assertEquals(11, picker.shown.size)
        picker.selectShown()
        picker.query = "MODEL-179"
        assertEquals(listOf("vendor/model-179"), picker.shown)
        picker.toggle(picker.shown.single())
        assertEquals(12, picker.checked.size)
        form.dismissFetchedModels()
        assertEquals(listOf("old"), form.modelOptions)
    }

    @Test fun curationKeepsEditsForRetainedModelsAndIgnoresLateSettingsAndCatalogUpdates() {
        val initial = ProviderDraft.new().copy(model = "retired", modelOptions = listOf("retired", "kept"))
        val form = ProviderFormState(initial)
        form.applySettings(listOf(ModelSettingsView("kept"), ModelSettingsView("retired")))
        form.windowInputs["kept"] = "64K"
        form.outputInputs["kept"] = "4K"
        form.imageInputs["kept"] = false
        form.offerFetchedModels(listOf("kept", "new", "unchecked"))
        form.upstream!!.toggle("new")
        form.confirmFetchedModels()
        form.applySettings(listOf(ModelSettingsView("retired")))
        form.syncModelOptions(initial)
        assertEquals(listOf("kept", "new"), form.modelOptions)
        assertEquals(listOf("new"), form.modelsToLoad())
        assertEquals("kept", form.model)
        assertEquals(ModelSettingsView("kept", 64_000, imageInput = false, outputOverride = 4_000), form.modelSettings().first())
        assertFalse("retired" in form.imageInputs)
        assertFalse("retired" in form.windowInputs)
        assertFalse("retired" in form.outputInputs)
        form.removeModel("kept")
        assertEquals("new", form.model)
        form.removeModel("new")
        form.prepareSave()
        assertEquals("", form.model)
        assertTrue(form.toDraft(initial).modelOptions.isEmpty())
    }

    @Test fun invalidCapacityInAnyRowPreventsSaveAndValuesStayIndependent() {
        val form = ProviderFormState(ProviderDraft.new().copy(label = "test", baseUrl = "https://example.test"))
        form.addModels(listOf("a", "b"))
        form.windowInputs["a"] = "64K"
        form.windowInputs["b"] = "oops"
        assertFalse(form.canSave(true))
        form.windowInputs["b"] = "1M"
        assertTrue(form.canSave(true))
        assertEquals("64K", form.windowInputs["a"])
    }

    @Test fun createdProfileRouteUsesReturnedIdentityAndCancelReturnsToList() {
        val adding = SettingsNavigationState().openNewProvider()
        assertEquals(SettingsPage.PROVIDERS, adding.back()?.page)
        val saved = adding.openProvider("manual-created")
        assertEquals(SettingsPage.PROVIDER_DETAIL, saved.page)
        assertEquals("manual-created", saved.requestedProfileId)
    }
    @Test fun typeChangesChooseCompatibleEndpointWithoutDiscardingModelDrafts() {
        val initial = ProviderDraft.new().copy(model = "current", endpoint = ProviderEndpoint.RESPONSES)
        val form = ProviderFormState(initial)
        form.pendingModel = "pending"
        form.windowInputs["current"] = "1M"
        form.selectProvider(ModelProvider.OPENAI)
        assertEquals(ProviderEndpoint.RESPONSES, form.endpoint)
        form.selectProvider(ModelProvider.ANTHROPIC)
        assertEquals(ProviderEndpoint.MESSAGES, form.endpoint)
        assertEquals(listOf("current"), form.modelOptions)
        assertEquals("pending", form.pendingModel)
        assertEquals("1M", form.windowInputs["current"])
        assertEquals("current", form.model)
        form.selectProvider(ModelProvider.OPENAI)
        assertEquals(ProviderEndpoint.CHAT_COMPLETIONS, form.endpoint)
    }

}
