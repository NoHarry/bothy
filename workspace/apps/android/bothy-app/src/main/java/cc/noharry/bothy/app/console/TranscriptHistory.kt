package cc.noharry.bothy.app.console

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.bothy.app.R

/** Shown at the oldest edge of either timeline; ephemeral negative ids are never sent as paging cursors. */
@Composable
internal fun TranscriptHistory(state: ServerState, actions: ConsoleActions) {
    if (state.protocolVersion < 2 || state.threadHasOlder[state.activeSessionId] != true) return
    val first = state.items.firstOrNull { it.id >= 0 } ?: return
    var loading by remember(state.activeSessionId) { mutableStateOf(false) }
    var failed by remember(state.activeSessionId) { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton(enabled = !loading, onClick = {
            loading = true
            failed = false
            actions.loadOlder(state.activeSessionId, first.id) { success ->
                loading = false
                failed = !success
            }
        }) {
            Text(stringResource(when {
                loading -> R.string.conversation_loading_older
                failed -> R.string.conversation_retry_older
                else -> R.string.conversation_load_older
            }))
        }
    }
}
