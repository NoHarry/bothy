package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.protocol.FEATURE_SWARM_LAUNCH_V1
import cc.noharry.bothy.client.state.desktopSwarmPrompt
import cc.noharry.bothy.client.state.launchSwarmTask
import cc.noharry.bothy.client.state.setPlanMode
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private class ComposerDraftController(
    val focusRequester: FocusRequester,
) {
    var draft by mutableStateOf(TextFieldValue(""))
    var focused by mutableStateOf(false)
    var submitting by mutableStateOf(false)
    var dismissedPopupDraft by mutableStateOf<String?>(null)
    var selectedPopupIndex by mutableIntStateOf(0)
    var fileMatches by mutableStateOf<List<String>>(emptyList())
    var searchingFiles by mutableStateOf(false)

    fun updateDraft(next: TextFieldValue) {
        draft = next
        if (dismissedPopupDraft != null && dismissedPopupDraft != next.text) dismissedPopupDraft = null
    }

    fun insertSnippet(snippet: String) {
        val updated = appendInsertedSnippet(draft.text, snippet)
        draft = TextFieldValue(updated, selection = TextRange(updated.length))
        dismissedPopupDraft = null
    }

    fun insertTriggerPrefix(prefix: String) {
        val updated = if (prefix == "/") {
            "/"
        } else {
            val cur = draft.text
            when {
                cur.isEmpty() || cur.last().isWhitespace() -> "$cur$prefix"
                else -> "$cur $prefix"
            }
        }
        draft = TextFieldValue(updated, selection = TextRange(updated.length))
        dismissedPopupDraft = null
        runCatching { focusRequester.requestFocus() }
    }

    fun applyFileMention(match: AtMentionMatch, path: String) {
        val updated = applyAtMention(draft.text, match, path)
        draft = TextFieldValue(updated, selection = TextRange(updated.length))
        dismissedPopupDraft = null
    }

    fun setDraftText(text: String) {
        draft = TextFieldValue(text, selection = TextRange(text.length))
        dismissedPopupDraft = null
        runCatching { focusRequester.requestFocus() }
    }

    fun clearDraft() {
        draft = TextFieldValue("")
        dismissedPopupDraft = null
    }
}

/**
 * Centered (`maxWidth = 820.dp`) DSH / Codex-style All-in-One Card Composer hosting:
 * - Floating `/` slash command & `@file` mention autocomplete popup above the card
 * - Inline Approval / Elicitation docks anchored at top of the card
 * - Multiline input with Enter-to-send / Shift+Enter newline / Esc dismiss-or-stop
 * - Unified borderless bottom control bar (`+`, Model + Effort, Approval Policy, Context ring, Send/Stop)
 */
@Composable
fun DesktopCardComposer(
    store: BothyStore,
    state: BothyState,
    pendingInsertText: String?,
    onConsumePendingInsert: () -> Unit,
    onSearchFiles: suspend (String) -> List<String>,
    onOpenFileInInspector: (String) -> Unit,
    onOpenModelSettings: () -> Unit,
    onSlashCommand: (String) -> Unit,
    onOpenElicitationModal: () -> Unit,
    onMessageSubmitted: () -> Unit,
    prefsSnapshot: AppPreferencesSnapshot = AppPreferencesSnapshot(),
    availableSkills: List<DesktopSkillItemDto> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val controller = remember { ComposerDraftController(FocusRequester()) }
    val allSlashCommands = remember(availableSkills) { mergeDesktopSlashCommands(availableSkills) }
    val triggers = rememberComposerTriggerSnapshot(controller, allSlashCommands)
    ComposerTriggerEffects(controller, pendingInsertText, triggers.atMention, triggers.slashMatches.size, onConsumePendingInsert, onSearchFiles)

    val executeSlash: (SlashCommandSpec) -> Unit = { spec ->
        handleSlashSelection(spec, controller, store, state, scope, availableSkills, onSlashCommand, onMessageSubmitted)
    }
    val submitDraft: () -> Unit = {
        dispatchComposerSubmit(controller, store, state, scope, availableSkills, onSlashCommand, onMessageSubmitted)
    }

    DesktopCardComposerFrame(
        store = store,
        state = state,
        prefsSnapshot = prefsSnapshot,
        controller = controller,
        triggers = triggers,
        onSelectSlash = executeSlash,
        onSelectFile = { path -> triggers.atMention?.let { controller.applyFileMention(it, path) } },
        onSubmit = submitDraft,
        onInterrupt = { scope.launch { store.interruptTurn() } },
        onOpenFileInInspector = onOpenFileInInspector,
        onOpenModelSettings = onOpenModelSettings,
        onOpenElicitationModal = onOpenElicitationModal,
        modifier = modifier,
    )
}

private fun handleSlashSelection(
    spec: SlashCommandSpec,
    controller: ComposerDraftController,
    store: BothyStore,
    state: BothyState,
    scope: CoroutineScope,
    availableSkills: List<DesktopSkillItemDto>,
    onSlashCommand: (String) -> Unit,
    onMessageSubmitted: () -> Unit,
) {
    if (spec.insertDraftOnSelect) {
        controller.setDraftText("${spec.command} ")
        return
    }
    val resolved = resolveComposerSubmitAction(spec.command, availableSkills)
    if (resolved is ComposerSubmitAction.SkillInvocation) {
        submitPromptTurn(controller, store, state, scope, controller.draft.text.trim(), resolved.modelPrompt, {}, onMessageSubmitted)
    } else {
        controller.clearDraft()
        onSlashCommand(spec.command)
    }
}

private data class ComposerTriggerSnapshot(
    val slashMatches: List<SlashCommandSpec>,
    val atMention: AtMentionMatch?,
)

@Composable
private fun rememberComposerTriggerSnapshot(
    controller: ComposerDraftController,
    commands: List<SlashCommandSpec>,
): ComposerTriggerSnapshot {
    val text = controller.draft.text
    val popupAllowed = controller.dismissedPopupDraft != text
    val slashQuery = remember(text, popupAllowed) { if (popupAllowed) detectActiveSlashQuery(text) else null }
    val slashMatches = remember(slashQuery, commands) {
        if (slashQuery != null) filterSlashCommands(slashQuery, commands) else emptyList()
    }
    val atMention = remember(text, popupAllowed, slashQuery) {
        if (popupAllowed && slashQuery == null) detectActiveAtMention(text) else null
    }
    return ComposerTriggerSnapshot(slashMatches = slashMatches, atMention = atMention)
}

@Composable
private fun ComposerTriggerEffects(
    controller: ComposerDraftController,
    pendingInsertText: String?,
    atMention: AtMentionMatch?,
    slashMatchCount: Int,
    onConsumePendingInsert: () -> Unit,
    onSearchFiles: suspend (String) -> List<String>,
) {
    LaunchedEffect(pendingInsertText) {
        val snippet = pendingInsertText?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        controller.insertSnippet(snippet)
        onConsumePendingInsert()
        runCatching { controller.focusRequester.requestFocus() }
    }
    LaunchedEffect(atMention?.query) {
        val query = atMention?.query
        if (query == null) {
            controller.fileMatches = emptyList()
            controller.searchingFiles = false
            return@LaunchedEffect
        }
        controller.searchingFiles = true
        delay(60L)
        controller.fileMatches = runCatching { onSearchFiles(query) }.getOrDefault(emptyList())
        controller.searchingFiles = false
        controller.selectedPopupIndex = 0
    }
    LaunchedEffect(slashMatchCount, controller.fileMatches.size) {
        val count = if (slashMatchCount > 0) slashMatchCount else controller.fileMatches.size
        if (count == 0 || controller.selectedPopupIndex >= count) controller.selectedPopupIndex = 0
    }
}

private fun dispatchComposerSubmit(
    controller: ComposerDraftController,
    store: BothyStore,
    state: BothyState,
    scope: CoroutineScope,
    availableSkills: List<DesktopSkillItemDto>,
    onSlashCommand: (String) -> Unit,
    onMessageSubmitted: () -> Unit,
) {
    val rawTrimmed = controller.draft.text.trim()
    when (val action = resolveComposerSubmitAction(rawTrimmed, availableSkills)) {
        null -> return
        is ComposerSubmitAction.SlashCommand -> { controller.clearDraft(); onSlashCommand(action.command) }
        is ComposerSubmitAction.PlanModeCommand -> {
            if (!state.connected) return
            controller.clearDraft()
            scope.launch { store.setPlanMode(action.enabled ?: !state.planMode) }
        }
        is ComposerSubmitAction.SwarmTask -> submitSwarmTurn(
            controller, store, state, scope, rawTrimmed, action, { onSlashCommand("/swarm") }, onMessageSubmitted,
        )
        is ComposerSubmitAction.SkillInvocation -> submitPromptTurn(
            controller, store, state, scope, rawTrimmed, action.modelPrompt, {}, onMessageSubmitted,
        )
        is ComposerSubmitAction.SendMessage -> submitPromptTurn(
            controller, store, state, scope, rawTrimmed, action.text, {}, onMessageSubmitted,
        )
    }
}

private fun submitSwarmTurn(
    controller: ComposerDraftController,
    store: BothyStore,
    state: BothyState,
    scope: CoroutineScope,
    expectedDraft: String,
    action: ComposerSubmitAction.SwarmTask,
    onBeforeSend: () -> Unit,
    onMessageSubmitted: () -> Unit,
) {
    if (!state.connected || controller.submitting) return
    controller.submitting = true
    onBeforeSend()
    scope.launch {
        try {
            val ok = if (state.isRunning) {
                val prompt = if (FEATURE_SWARM_LAUNCH_V1 in state.features) {
                    desktopSwarmPrompt(action.task, structured = true)
                } else action.modelPrompt
                store.steerMessage(prompt)
            } else {
                store.launchSwarmTask(task = action.task)
            }
            if (ok) {
                onMessageSubmitted()
                if (controller.draft.text.trim() == expectedDraft) controller.clearDraft()
            }
        } finally {
            controller.submitting = false
        }
    }
}

private fun submitPromptTurn(
    controller: ComposerDraftController,
    store: BothyStore,
    state: BothyState,
    scope: CoroutineScope,
    expectedDraft: String,
    promptText: String,
    onBeforeSend: () -> Unit,
    onMessageSubmitted: () -> Unit,
) {
    if (!state.connected || controller.submitting) return
    controller.submitting = true
    onBeforeSend()
    scope.launch {
        try {
            val ok = if (state.isRunning) store.steerMessage(promptText) else store.sendMessage(promptText)
            if (ok) {
                onMessageSubmitted()
                if (controller.draft.text.trim() == expectedDraft) controller.clearDraft()
            }
        } finally {
            controller.submitting = false
        }
    }
}

@Composable
private fun DesktopCardComposerFrame(
    store: BothyStore,
    state: BothyState,
    prefsSnapshot: AppPreferencesSnapshot,
    controller: ComposerDraftController,
    triggers: ComposerTriggerSnapshot,
    onSelectSlash: (SlashCommandSpec) -> Unit,
    onSelectFile: (String) -> Unit,
    onSubmit: () -> Unit,
    onInterrupt: () -> Unit,
    onOpenFileInInspector: (String) -> Unit,
    onOpenModelSettings: () -> Unit,
    onOpenElicitationModal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val slashMatches = triggers.slashMatches
    val popupCount = if (slashMatches.isNotEmpty()) slashMatches.size.coerceAtMost(9) else controller.fileMatches.size.coerceAtMost(8)
    val confirmPopup: () -> Unit = {
        if (slashMatches.isNotEmpty()) slashMatches.getOrNull(controller.selectedPopupIndex)?.let(onSelectSlash)
        else controller.fileMatches.getOrNull(controller.selectedPopupIndex)?.let(onSelectFile)
    }

    Box(
        modifier = modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 12.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth()) {
            DesktopComposerAutocompletePopup(
                slashMatches, triggers.atMention, controller.fileMatches, controller.searchingFiles,
                controller.selectedPopupIndex, onSelectSlash, onSelectFile,
            )
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = colors.elevated,
                border = BorderStroke(1.dp, composerBorderColor(controller.focused, state.planMode, colors)),
                shadowElevation = 1.dp,
            ) {
                DesktopCardComposerSurfaceBody(
                    store, state, prefsSnapshot, controller, popupCount, confirmPopup,
                    onSubmit, onInterrupt, onOpenFileInInspector, onOpenModelSettings, onOpenElicitationModal,
                )
            }
        }
    }
}

private fun composerBorderColor(
    focused: Boolean,
    planMode: Boolean,
    colors: cc.noharry.bothy.ui.design.BothyColors,
) = when {
    focused -> colors.accent.copy(alpha = 0.55f)
    planMode -> colors.accent.copy(alpha = 0.35f)
    else -> colors.border
}

@Composable
private fun DesktopCardComposerSurfaceBody(
    store: BothyStore,
    state: BothyState,
    prefsSnapshot: AppPreferencesSnapshot,
    controller: ComposerDraftController,
    popupCount: Int,
    onConfirmPopup: () -> Unit,
    onSubmit: () -> Unit,
    onInterrupt: () -> Unit,
    onOpenFileInInspector: (String) -> Unit,
    onOpenModelSettings: () -> Unit,
    onOpenElicitationModal: () -> Unit,
) {
    val approval = state.nextApprovalModal
    val interaction = if (approval == null) state.nextInteractionModal else null

    Column(modifier = Modifier.fillMaxWidth()) {
        if (approval != null) {
            DesktopInlineApprovalDock(store, state, approval, onOpenFileInInspector)
            BothyDivider()
        } else if (interaction != null) {
            DesktopInlineElicitationDock(store, interaction, onOpenElicitationModal)
            BothyDivider()
        }
        ComposerMultilineEditor(
            controller = controller,
            enabled = state.connected,
            isRunning = state.isRunning,
            planMode = state.planMode,
            popupCount = popupCount,
            onConfirmPopup = onConfirmPopup,
            onSubmit = onSubmit,
            onInterrupt = onInterrupt,
        )
        DesktopComposerControlBar(
            store = store,
            state = state,
            prefsSnapshot = prefsSnapshot,
            hasText = controller.draft.text.trim().isNotEmpty(),
            submitting = controller.submitting,
            onInsertTrigger = controller::insertTriggerPrefix,
            onOpenModelSettings = onOpenModelSettings,
            onSubmit = onSubmit,
            onInterrupt = onInterrupt,
        )
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ComposerMultilineEditor(
    controller: ComposerDraftController,
    enabled: Boolean,
    isRunning: Boolean,
    planMode: Boolean,
    popupCount: Int,
    onConfirmPopup: () -> Unit,
    onSubmit: () -> Unit,
    onInterrupt: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val placeholder = resolveComposerPlaceholder(isRunning, planMode, LocalAppStrings.current)
    val keyModifier = Modifier.onPreviewKeyEvent { event ->
        handleComposerKeyEvent(
            event, popupCount, controller.selectedPopupIndex, isRunning,
            { controller.selectedPopupIndex = it }, { controller.dismissedPopupDraft = controller.draft.text },
            onConfirmPopup, onSubmit, onInterrupt,
        )
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp, max = 180.dp)
            .verticalScroll(rememberScrollState())
            .padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 4.dp),
    ) {
        if (controller.draft.text.isEmpty()) {
            Text(text = placeholder, style = MaterialTheme.typography.bodyMedium, color = colors.tertiary)
        }
        BasicTextField(
            value = controller.draft,
            onValueChange = controller::updateDraft,
            enabled = enabled,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.text),
            cursorBrush = SolidColor(colors.accent),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(controller.focusRequester)
                .onFocusChanged { controller.focused = it.isFocused }
                .then(keyModifier),
        )
    }
}

private fun resolveComposerPlaceholder(
    isRunning: Boolean,
    planMode: Boolean,
    strings: cc.noharry.bothy.client.l10n.AppStrings,
): String = when {
    isRunning -> strings.composerSteerHint
    planMode && strings.isZh -> "规划模式（只读）— 描述任务，生成执行方案…"
    planMode -> "Plan mode (read-only) — describe what to plan…"
    strings.isZh -> "向 Bothy 提问，@ 引用文件，/ 命令…"
    else -> "Ask anything, @ to mention, / for actions"
}

private fun handleComposerKeyEvent(
    event: KeyEvent,
    popupCount: Int,
    selectedPopupIndex: Int,
    isRunning: Boolean,
    onSelectPopupIndex: (Int) -> Unit,
    onDismissPopup: () -> Unit,
    onConfirmPopup: () -> Unit,
    onSubmit: () -> Unit,
    onInterrupt: () -> Unit,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val noModifiers = !event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed
    if (popupCount > 0) {
        when (event.key) {
            Key.DirectionDown -> {
                onSelectPopupIndex((selectedPopupIndex + 1) % popupCount)
                return true
            }
            Key.DirectionUp -> {
                onSelectPopupIndex((selectedPopupIndex - 1 + popupCount) % popupCount)
                return true
            }
            Key.Tab -> {
                onConfirmPopup()
                return true
            }
            Key.Enter, Key.NumPadEnter -> if (noModifiers) {
                onConfirmPopup()
                return true
            }
            Key.Escape -> {
                onDismissPopup()
                return true
            }
        }
    }
    if (event.key == Key.Escape && isRunning) {
        onInterrupt()
        return true
    }
    if ((event.key == Key.Enter || event.key == Key.NumPadEnter) && noModifiers) {
        onSubmit()
        return true
    }
    return false
}
