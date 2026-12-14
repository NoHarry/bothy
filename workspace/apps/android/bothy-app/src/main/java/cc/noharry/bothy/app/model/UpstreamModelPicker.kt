package cc.noharry.bothy.app.model

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.app.R
import cc.noharry.bothy.app.console.BothyAlertDialog
import cc.noharry.bothy.app.console.ConsoleColors
import cc.noharry.bothy.app.console.ConsoleType
import cc.noharry.bothy.app.console.Dimens

/** Checks survive filtering. Confirming follows the upstream order, independent of the order of clicks. */
internal class UpstreamModelSelection(val models: List<String>, existing: List<String>) {
    var query by mutableStateOf("")
    val shown by derivedStateOf {
        val filter = query.trim()
        if (filter.isEmpty()) models else models.filter { it.contains(filter, ignoreCase = true) }
    }
    var checked by mutableStateOf(models.intersect(existing.toSet()).ifEmpty {
        if (models.size <= AUTO_SELECT_LIMIT) models.toSet() else emptySet()
    })
        private set

    fun selectShown() { checked = checked + shown }
    fun clear() { checked = emptySet() }
    fun toggle(model: String) {
        checked = if (model in checked) checked - model else checked + model
    }
}

@Composable
internal fun UpstreamModelPicker(selection: UpstreamModelSelection, onApply: () -> Unit, onDismiss: () -> Unit) {
    BothyAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.spaceSm)) {
                Text(stringResource(R.string.model_pick_title), style = ConsoleType.hero, modifier = Modifier.weight(1f))
                Text(stringResource(R.string.model_pick_count, selection.checked.size), style = ConsoleType.meta, color = ConsoleColors.accent)
            }
        },
        text = {
            Column {
                ConfigField(stringResource(R.string.model_pick_search), selection.query) { selection.query = it }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = selection::selectShown, enabled = selection.shown.isNotEmpty()) {
                        Text(stringResource(R.string.model_pick_all))
                    }
                    TextButton(onClick = selection::clear, enabled = selection.checked.isNotEmpty()) {
                        Text(stringResource(R.string.model_pick_clear))
                    }
                }
                key(selection.query) { UpstreamModelList(selection) }
            }
        },
        confirmButton = { TextButton(onClick = onApply) { Text(stringResource(R.string.model_pick_apply)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun UpstreamModelList(selection: UpstreamModelSelection) {
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = MAX_LIST_HEIGHT)) {
        if (selection.shown.isEmpty()) item {
            Text(stringResource(R.string.model_pick_no_matches), modifier = Modifier.padding(vertical = Dimens.spaceLg))
        }
        items(selection.shown, key = { it }) { model ->
            val checked = model in selection.checked
            Row(
                modifier = Modifier.fillMaxWidth()
                    .toggleable(checked, role = Role.Checkbox) { selection.toggle(model) }
                    .heightIn(min = MIN_ROW_HEIGHT)
                    .padding(vertical = Dimens.spaceXs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
            ) {
                Checkbox(checked, onCheckedChange = null)
                Text(model, style = ConsoleType.body, color = ConsoleColors.text)
            }
        }
    }
}

private const val AUTO_SELECT_LIMIT = 5
private val MAX_LIST_HEIGHT = 360.dp
private val MIN_ROW_HEIGHT = 48.dp
