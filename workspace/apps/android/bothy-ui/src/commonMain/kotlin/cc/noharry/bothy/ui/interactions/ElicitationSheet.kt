package cc.noharry.bothy.ui.interactions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cc.noharry.agent.appserver.protocol.InteractionDecision
import cc.noharry.agent.appserver.protocol.InteractionMode
import cc.noharry.agent.appserver.protocol.InteractionRequest
import cc.noharry.agent.appserver.protocol.InteractionResponse
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.dismissInteractionModal
import cc.noharry.bothy.ui.design.BothySheetHandle
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.launch

/**
 * Adaptive modal sheet (Compact) or centered dialog (Expanded) handling MCP Elicitation
 * (`FORM` and `URL`) requests with dynamic JSON-schema validation and reactive auto-close.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ElicitationModalSheet(
    request: InteractionRequest,
    onRespond: suspend (InteractionResponse) -> Boolean,
    isExpanded: Boolean = false,
    store: BothyStore? = null,
    connectionGeneration: Int? = null,
    onDismiss: () -> Unit = {},
) {
    if (store != null) {
        val state by store.state.collectAsState()
        val stillPending = state.pendingInteractions.any { it.interactionId == request.interactionId }
        val genMatches = connectionGeneration == null || state.connectionGeneration == connectionGeneration
        val isValid = state.connected && genMatches && stillPending
        LaunchedEffect(isValid) {
            if (!isValid) onDismiss()
        }
        if (!isValid) return
    }

    val handleUserDismiss = {
        store?.dismissInteractionModal(request.interactionId)
        onDismiss()
    }
    val colors = LocalBothyColors.current

    if (isExpanded) {
        Dialog(onDismissRequest = handleUserDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(
                modifier = Modifier.padding(24.dp).widthIn(max = 560.dp).fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
                color = colors.elevated,
                border = BorderStroke(1.dp, colors.border),
            ) {
                ElicitationSheetContent(request, onRespond, store, showHandle = false, onClose = handleUserDismiss, onSubmitted = onDismiss)
            }
        }
    } else {
        val sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
        ModalBottomSheet(
            onDismissRequest = handleUserDismiss,
            sheetState = sheetState,
            containerColor = colors.elevated,
            contentColor = colors.text,
            dragHandle = null,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        ) {
            ElicitationSheetContent(request, onRespond, store, showHandle = true, onClose = handleUserDismiss, onSubmitted = onDismiss)
        }
    }
}

/** Reactive form/URL body for an [InteractionRequest]. */
@Composable
fun ElicitationSheetContent(
    request: InteractionRequest,
    onRespond: suspend (InteractionResponse) -> Boolean,
    store: BothyStore? = null,
    showHandle: Boolean = true,
    onClose: () -> Unit = {},
    onSubmitted: () -> Unit = {},
) {
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val formState = remember(request.interactionId) { ElicitationFormState(request.fields) }
    var submitting by remember(request.interactionId) { mutableStateOf(false) }
    var inlineError by remember(request.interactionId) { mutableStateOf<String?>(null) }

    fun submit(response: InteractionResponse) {
        if (submitting) return
        submitting = true
        inlineError = null
        scope.launch {
            val ok = onRespond(response)
            submitting = false
            if (ok) {
                onSubmitted()
            } else {
                inlineError = store?.consumeLastActionError() ?: "Failed to submit response."
            }
        }
    }

    ElicitationSheetBody(
        request = request,
        formState = formState,
        submitting = submitting,
        inlineError = inlineError,
        showHandle = showHandle,
        onClose = onClose,
        onCancel = { submit(InteractionResponse(decision = InteractionDecision.CANCEL)) },
        onDecline = { submit(InteractionResponse(decision = InteractionDecision.DECLINE)) },
        onAccept = {
            if (request.mode == InteractionMode.URL) {
                submit(InteractionResponse(decision = InteractionDecision.ACCEPT))
            } else if (formState.validateAll(request.fields, strings)) {
                submit(InteractionResponse(decision = InteractionDecision.ACCEPT, values = formState.buildPayload(request.fields)))
            }
        },
    )
}

@Composable
private fun ElicitationSheetBody(
    request: InteractionRequest,
    formState: ElicitationFormState,
    submitting: Boolean,
    inlineError: String?,
    showHandle: Boolean,
    onClose: () -> Unit,
    onCancel: () -> Unit,
    onDecline: () -> Unit,
    onAccept: () -> Unit,
) {
    val colors = LocalBothyColors.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 20.dp, vertical = 14.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        if (showHandle) {
            BothySheetHandle()
            Spacer(modifier = Modifier.height(14.dp))
        }
        ElicitationHeader(request = request, onClose = onClose)
        Spacer(modifier = Modifier.height(10.dp))
        Text(text = request.message, style = MaterialTheme.typography.bodyMedium, color = colors.text)
        Spacer(modifier = Modifier.height(14.dp))
        if (request.mode == InteractionMode.URL) {
            ElicitationUrlBody(request = request)
        } else {
            request.fields.forEach { field ->
                ElicitationFieldRow(field = field, formState = formState, enabled = !submitting)
            }
        }
        inlineError?.let {
            Spacer(modifier = Modifier.height(8.dp))
            Text(text = it, style = MaterialTheme.typography.bodySmall, color = colors.danger)
        }
        Spacer(modifier = Modifier.height(16.dp))
        ElicitationActionRow(submitting = submitting, onCancel = onCancel, onDecline = onDecline, onAccept = onAccept)
    }
}

@Composable
private fun ElicitationHeader(request: InteractionRequest, onClose: () -> Unit) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val title = request.title.trim().ifEmpty { strings.interactionTitle }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleLarge, color = colors.text)
            if (request.source.isNotEmpty()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = request.source, style = MaterialTheme.typography.bodySmall, color = colors.muted)
            }
        }
        IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = strings.close, tint = colors.muted, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun ElicitationActionRow(
    submitting: Boolean,
    onCancel: () -> Unit,
    onDecline: () -> Unit,
    onAccept: () -> Unit,
) {
    val strings = LocalAppStrings.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onCancel, enabled = !submitting) {
            Text(text = strings.cancel)
        }
        Spacer(modifier = Modifier.weight(1f))
        OutlinedButton(onClick = onDecline, enabled = !submitting) {
            Text(text = strings.interactionDecline)
        }
        Spacer(modifier = Modifier.width(10.dp))
        Button(onClick = onAccept, enabled = !submitting) {
            Text(text = strings.interactionAccept)
        }
    }
}
