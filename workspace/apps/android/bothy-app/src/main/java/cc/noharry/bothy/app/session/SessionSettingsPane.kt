package cc.noharry.bothy.app.session
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.SessionLimitPreview
import cc.noharry.agent.appserver.protocol.SessionPolicy
import cc.noharry.agent.appserver.protocol.client.ServerState
import cc.noharry.bothy.app.R
import cc.noharry.bothy.app.console.BothyAlertDialog
import cc.noharry.bothy.app.console.ConsoleActions
import cc.noharry.bothy.app.console.ConsoleColors
import cc.noharry.bothy.app.console.ConsoleType
import cc.noharry.bothy.app.console.Dimens
import cc.noharry.bothy.app.console.SettingsGroup
import cc.noharry.bothy.app.console.color
import cc.noharry.bothy.app.console.switchColors

/**
 * 设置 → 通用 → 会话: when a wake starts a new conversation, and whether their number is limited ([SessionPolicy]).
 * Nothing is deleted for their number until the person turns the limit on. Turning it on or lowering it deletes those
 * past it at once: the server counts them first, and the person confirms that number, the one deleted (N2).
 */
@Composable
internal fun SettingsSessionGroup(state: ServerState, actions: ConsoleActions) {
    val policy = state.preferences.sessionPolicy
    var pending by remember { mutableStateOf<Pair<SessionPolicy, SessionLimitPreview>?>(null) }
    fun save(next: SessionPolicy) {
        if (!tightens(policy, next)) return actions.setSessionPolicy(next)
        // The dialog counts what the server listed, and the confirmation deletes exactly those (P2). A limit turned on
        // or lowered is only ever confirmed, even with nothing to delete now (a plain save of it is refused, Q2).
        actions.previewSessionLimit(next) { preview -> if (preview.ids.isNotEmpty()) pending = next to preview else actions.confirmSessionLimit(next, preview) }
    }
    SettingsGroup(
        title = stringResource(R.string.session_settings_title),
        subtitle = stringResource(R.string.session_settings_subtitle),
    ) {
        SessionSwitchRow(
            title = stringResource(R.string.session_every_wake),
            note = stringResource(if (policy.everyWake) R.string.session_every_wake_on else R.string.session_every_wake_off),
            checked = policy.everyWake,
        ) { save(policy.copy(everyWake = it)) }
        SessionDivider()
        SessionStepperRow(
            title = stringResource(R.string.session_idle_title),
            note = stringResource(if (policy.everyWake) R.string.session_idle_unused else R.string.session_idle_note),
            value = pluralStringResource(R.plurals.session_minutes, policy.idleMinutes, policy.idleMinutes),
            enabled = !policy.everyWake,
            onStep = { up -> save(policy.copy(idleMinutes = stepped(policy.idleMinutes, IDLE_MINUTE_STEPS, up))) },
        )
        SessionDivider()
        SessionLimitRows(policy, sessionsDeletedBy(policy, state), ::save)
    }
    pending?.let { (next, preview) ->
        LimitConfirmDialog(
            count = preview.ids.size,
            limit = next.bounded().maxSessions,
            onDismiss = { pending = null },
            onConfirm = { pending = null; actions.confirmSessionLimit(next, preview) },
        )
    }
}

/** The limit's switch, then its number, with how many it deletes at the next new session while it is on. */
@Composable
private fun SessionLimitRows(policy: SessionPolicy, deleted: Int, save: (SessionPolicy) -> Unit) {
    SessionSwitchRow(
        title = stringResource(R.string.session_limit_title),
        note = stringResource(if (policy.limitSessions) R.string.session_limit_on else R.string.session_limit_off),
        checked = policy.limitSessions,
    ) { save(policy.copy(limitSessions = it)) }
    SessionDivider()
    SessionStepperRow(
        title = stringResource(R.string.session_max_title),
        note = if (!policy.limitSessions) stringResource(R.string.session_max_unused)
        else if (deleted > 0) pluralStringResource(R.plurals.session_limit_deletes, deleted, deleted)
        else stringResource(R.string.session_max_note),
        value = pluralStringResource(R.plurals.session_count, policy.maxSessions, policy.maxSessions),
        enabled = policy.limitSessions,
        onStep = { up -> save(policy.copy(maxSessions = stepped(policy.maxSessions, SESSION_COUNT_STEPS, up))) },
    )
}

@Composable
private fun SessionSwitchRow(title: String, note: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(Dimens.spaceSm), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = ConsoleType.body, color = ConsoleColors.text)
            Text(note, style = ConsoleType.meta, color = ConsoleColors.muted)
        }
        Switch(checked = checked, onCheckedChange = onChange, colors = switchColors())
    }
}

@Composable
private fun LimitConfirmDialog(count: Int, limit: Int, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    BothyAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pluralStringResource(R.plurals.session_limit_confirm_title, count, count)) },
        // What it deletes now, and what the limit does from now on (P3): the count shown is the count deleted.
        text = { Text(pluralStringResource(R.plurals.session_limit_confirm_text, count, count, limit)) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.session_limit_confirm), color = ConsoleColors.danger) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } },
    )
}

/** Whether [next] can delete conversations [now] keeps: a limit turned on, or lowered. */
internal fun tightens(now: SessionPolicy, next: SessionPolicy): Boolean =
    next.limitSessions && (!now.limitSessions || next.maxSessions < now.maxSessions)

/**
 * How many of [state]'s conversations [policy] deletes the next time one starts: those with turns past the newest
 * [SessionPolicy.maxSessions], but those running, which the server keeps. The one open now is counted: the new
 * conversation is the open one then. None without the limit.
 */
internal fun sessionsDeletedBy(policy: SessionPolicy, state: ServerState): Int {
    if (!policy.limitSessions) return 0
    val kept = state.runningThreads.keys
    return state.sessions.filter { it.turnCount > 0 }.sortedByDescending { it.updatedAtEpochMillis }
        .drop(policy.bounded().maxSessions).count { it.sessionId !in kept }
}

@Composable
private fun SessionStepperRow(title: String, note: String, value: String, enabled: Boolean, onStep: (up: Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(Dimens.spaceSm), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = ConsoleType.body, color = if (enabled) ConsoleColors.text else ConsoleColors.muted)
            Text(note, style = ConsoleType.meta, color = ConsoleColors.muted)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            StepButton("−", enabled) { onStep(false) }
            Text(
                value,
                style = ConsoleType.body,
                color = if (enabled) ConsoleColors.text else ConsoleColors.muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(min = 64.dp),
            )
            StepButton("+", enabled) { onStep(true) }
        }
    }
}

@Composable
private fun StepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    TextButton(enabled = enabled, onClick = onClick) {
        Text(label, style = ConsoleType.body.copy(fontSize = 20.sp), color = if (enabled) ConsoleColors.accent else ConsoleColors.muted)
    }
}

@Composable
private fun SessionDivider() {
    HorizontalDivider(color = ConsoleColors.borderSubtle, modifier = Modifier.padding(horizontal = Dimens.spaceMd))
}

/** The next of [steps] above [value] (or below it), else [value] where it is already at an end. */
internal fun stepped(value: Int, steps: List<Int>, up: Boolean): Int =
    if (up) steps.firstOrNull { it > value } ?: value else steps.lastOrNull { it < value } ?: value

internal val IDLE_MINUTE_STEPS = listOf(1, 2, 3, 5, 10, 15, 20, 30, 45, 60, 90, 120, 180, 240)
internal val SESSION_COUNT_STEPS = listOf(1, 3, 5, 10, 20, 30, 50, 100, 200, 500)
