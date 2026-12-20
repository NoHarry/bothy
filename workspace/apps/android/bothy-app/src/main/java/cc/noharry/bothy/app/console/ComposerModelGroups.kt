package cc.noharry.bothy.app.console

import cc.noharry.agent.appserver.protocol.ProviderEditState
import cc.noharry.agent.appserver.protocol.normalizeProviderModels

internal data class ComposerModelGroup(val profileId: String, val label: String, val models: List<String>) {
    fun isSelected(editor: ProviderEditState, model: String): Boolean =
        profileId == editor.profileId && model == editor.model
}

/** Keep the server's profile order. Older snapshots only describe the active profile's models. */
internal fun composerModelGroups(editor: ProviderEditState): List<ComposerModelGroup> {
    val activeModels = editor.modelOptions.ifEmpty { listOf(editor.model) }
    if (editor.profileOptions.isEmpty()) {
        val models = normalizeProviderModels(activeModels)
        if (models.isEmpty()) return emptyList()
        return listOf(ComposerModelGroup(editor.profileId, editor.profileLabel, models))
    }
    return editor.profileOptions.mapNotNull { profile ->
        val active = profile.id == editor.profileId
        if (!active && !profile.ready) return@mapNotNull null
        val offered = profile.models.ifEmpty {
            if (active) editor.modelOptions.ifEmpty { listOf(profile.model.ifBlank { editor.model }) }
            else listOf(profile.model)
        }
        val models = normalizeProviderModels(offered)
        if (models.isEmpty()) null else ComposerModelGroup(profile.id, profile.label, models)
    }
}
