package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.agent.appserver.protocol.GeneratedPicture
import cc.noharry.bothy.client.state.AppPreferencesSnapshot
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.answerQuestion
import cc.noharry.bothy.desktop.protocol.DesktopSkillItemDto
import cc.noharry.bothy.ui.chat.ChatConnectionBanner
import cc.noharry.bothy.ui.chat.ChatFeedbackBanners
import cc.noharry.bothy.ui.chat.OfferCardsWidget
import cc.noharry.bothy.ui.chat.QuestionCardsWidget
import cc.noharry.bothy.ui.chat.SavedPictureCard
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyColors
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.design.ShimmerActivityText
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Centered DSH / Codex-style Desktop Conversation Pane hosting compact top banners,
 * desktop welcome view or native-scrollbar sticky-bottom transcript, and the bottom
 * all-in-one [DesktopCardComposer].
 */
@Composable
fun DesktopConversationPane(
    store: BothyStore,
    state: BothyState,
    workspaceName: String,
    gitBranch: String,
    changedFilesCount: Int,
    pendingInsertText: String?,
    onConsumePendingInsert: () -> Unit,
    onSearchFiles: suspend (String) -> List<String>,
    onOpenFileInInspector: (String) -> Unit,
    onOpenChangesTab: () -> Unit,
    onOpenModelSettings: () -> Unit,
    onSlashCommand: (String) -> Unit,
    onReopenApproval: (String, String?) -> Unit,
    onOpenElicitationModal: () -> Unit,
    prefsSnapshot: AppPreferencesSnapshot = AppPreferencesSnapshot(),
    availableSkills: List<DesktopSkillItemDto> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    var starterPromptInsert by remember { mutableStateOf<String?>(null) }
    var userSubmitNonce by remember { mutableIntStateOf(0) }
    val effectiveInsert = pendingInsertText ?: starterPromptInsert
    val consumeInsert = { if (pendingInsertText != null) onConsumePendingInsert() else starterPromptInsert = null }

    Column(modifier = modifier.fillMaxSize().background(colors.bg)) {
        DesktopConversationTopBanners(store = store, state = state, onReopenApproval = onReopenApproval)
        Box(modifier = Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            DesktopConversationMainRegion(
                store, state, workspaceName, gitBranch, changedFilesCount, userSubmitNonce,
                onOpenFileInInspector, onOpenChangesTab, onOpenModelSettings, onReopenApproval,
                { starterPromptInsert = it }, Modifier.fillMaxSize(),
            )
        }
        DesktopCardComposer(
            store = store,
            state = state,
            pendingInsertText = effectiveInsert,
            onConsumePendingInsert = consumeInsert,
            onSearchFiles = onSearchFiles,
            onOpenFileInInspector = onOpenFileInInspector,
            onOpenModelSettings = onOpenModelSettings,
            onSlashCommand = onSlashCommand,
            onOpenElicitationModal = onOpenElicitationModal,
            onMessageSubmitted = { userSubmitNonce += 1 },
            prefsSnapshot = prefsSnapshot,
            availableSkills = availableSkills,
        )
    }
}

@Composable
private fun DesktopConversationMainRegion(
    store: BothyStore,
    state: BothyState,
    workspaceName: String,
    gitBranch: String,
    changedFilesCount: Int,
    userSubmitNonce: Int,
    onOpenFileInInspector: (String) -> Unit,
    onOpenChangesTab: () -> Unit,
    onOpenModelSettings: () -> Unit,
    onReopenApproval: (String, String?) -> Unit,
    onSelectStarterPrompt: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEmptyTranscript = state.items.isEmpty() &&
        state.activeOffer == null &&
        state.questionCards.isEmpty() &&
        state.activeOfferPictures.isEmpty()
    if (isEmptyTranscript) {
        DesktopWelcomeView(
            state = state,
            workspaceName = workspaceName,
            gitBranch = gitBranch,
            changedFilesCount = changedFilesCount,
            onOpenChangesTab = onOpenChangesTab,
            onOpenModelSettings = onOpenModelSettings,
            onSelectStarterPrompt = onSelectStarterPrompt,
            modifier = modifier,
        )
    } else {
        DesktopTranscriptViewport(
            store = store,
            state = state,
            userSubmitNonce = userSubmitNonce,
            onOpenFileInInspector = onOpenFileInInspector,
            onReopenApproval = onReopenApproval,
            modifier = modifier,
        )
    }
}

@Composable
private fun DesktopConversationTopBanners(
    store: BothyStore,
    state: BothyState,
    onReopenApproval: (String, String?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    ChatConnectionBanner(
        state = state,
        onRetry = { scope.launch { store.connect() } },
    )
    if (state.connected && state.nextApprovalModal == null && state.pendingApprovals.isNotEmpty()) {
        val firstPending = state.pendingApprovals.first()
        DismissedApprovalReopenStrip(
            toolLabel = firstPending.toolName.ifBlank { firstPending.domain },
            count = state.pendingApprovals.size,
            onReopen = {
                onReopenApproval(firstPending.pendingId, firstPending.threadId.ifEmpty { null })
            },
        )
    }
    ChatFeedbackBanners(
        state = state,
        onDismissBanner = store::dismissBanner,
        onDismissError = store::clearActionError,
    )
    if (state.todos.isNotEmpty()) {
        DesktopPinnedTodoBar(todos = state.todos)
    }
}

@Composable
private fun DismissedApprovalReopenStrip(
    toolLabel: String,
    count: Int,
    onReopen: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val suffix = if (count > 1) " (+${count - 1})" else ""
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.activitySoft.copy(alpha = 0.72f))
            .clickable(onClick = onReopen)
            .padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Outlined.GppMaybe, contentDescription = null, tint = colors.activity, modifier = Modifier.size(16.dp))
        Text(
            text = "${strings.approvalBannerPrefix}$toolLabel$suffix",
            style = MaterialTheme.typography.labelMedium,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = strings.approvalReview,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = colors.accent,
        )
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun DesktopTranscriptViewport(
    store: BothyStore,
    state: BothyState,
    userSubmitNonce: Int,
    onOpenFileInInspector: (String) -> Unit,
    onReopenApproval: (String, String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var scrollState by remember { mutableStateOf(DesktopScrollState()) }
    var programmaticScroll by remember { mutableStateOf(false) }
    val groupedEntries = remember(state.items) { groupDesktopTranscriptEntries(state.items) }
    val showLiveFooter = state.isRunning && groupedEntries.lastOrNull() !is DesktopTranscriptEntry.ActivityCluster
    val targetLastIndex = remember(state, groupedEntries, showLiveFooter) { desktopTranscriptLastIndex(state, groupedEntries.size, showLiveFooter) }
    val anchorToBottom: suspend () -> Unit = {
        if (targetLastIndex >= 0) {
            programmaticScroll = true; try { listState.scrollToItem(targetLastIndex, Int.MAX_VALUE / 2) } finally { programmaticScroll = false }
        }
    }
    DesktopStickyScrollEffects(
        store, state, listState, userSubmitNonce, { scrollState }, { programmaticScroll }, { scrollState = it }, anchorToBottom,
    )
    val loadOlder: () -> Unit = {
        scope.launch { programmaticScroll = true; try { loadOlderPreservingAnchor(store, state, listState) } finally { programmaticScroll = false } }
    }

    Box(
        modifier = modifier.fillMaxSize().clipToBounds().onPointerEvent(PointerEventType.Scroll) { event ->
            val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
            scrollState = scrollState.onWheelScroll(deltaY, currentDistanceFromBottomPx(listState), listState.canScrollBackward)
        },
    ) {
        DesktopTranscriptLazyColumn(store, state, groupedEntries, showLiveFooter, listState, loadOlder, onOpenFileInInspector, onReopenApproval)
        TranscriptBottomFadeScrim(colors.bg, Modifier.align(Alignment.BottomCenter))
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(listState),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 3.dp, top = 8.dp, bottom = 8.dp),
            style = desktopScrollbarStyle(colors),
        )
        JumpToBottomOverlay(
            visible = !scrollState.isPinnedToBottom && state.items.isNotEmpty(),
            hasNewOutput = state.isRunning || scrollState.hasNewOutputWhileUnpinned,
            onClick = { scrollState = scrollState.onJumpToBottom(); scope.launch { anchorToBottom() } },
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
        )
    }
}

@Composable
private fun TranscriptBottomFadeScrim(bgColor: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(28.dp)
            .background(Brush.verticalGradient(listOf(Color.Transparent, bgColor))),
    )
}

@Composable
private fun DesktopStickyScrollEffects(
    store: BothyStore,
    state: BothyState,
    listState: LazyListState,
    userSubmitNonce: Int,
    scrollStateProvider: () -> DesktopScrollState,
    isProgrammaticScroll: () -> Boolean,
    onScrollStateChange: (DesktopScrollState) -> Unit,
    onAnchorToBottom: suspend () -> Unit,
) {
    LaunchedEffect(listState) {
        snapshotFlow { currentDistanceFromBottomPx(listState) to listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { (distancePx, scrolling) ->
                onScrollStateChange(scrollStateProvider().onLayoutScrollSample(distancePx, scrolling, isProgrammaticScroll()))
            }
    }
    LaunchedEffect(Triple(state.connectionGeneration, state.focusedSessionId, store.selectionEpoch)) {
        onScrollStateChange(scrollStateProvider().onThreadReset())
        onAnchorToBottom()
    }
    LaunchedEffect(userSubmitNonce) {
        if (userSubmitNonce > 0) {
            onScrollStateChange(scrollStateProvider().onUserSentMessage())
            onAnchorToBottom()
        }
    }
    val streamKey = listOf(state.transcriptRevision, state.items.size, state.activeOffer != null, state.questionCards.size, state.activeOfferPictures.size)
    LaunchedEffect(streamKey) {
        val next = scrollStateProvider().onStreamUpdate(isRunning = state.isRunning)
        onScrollStateChange(next)
        if (next.shouldAutoScrollOnStream && !state.isLoadingOlderForActive) onAnchorToBottom()
    }
}

@Composable
private fun DesktopTranscriptLazyColumn(
    store: BothyStore,
    state: BothyState,
    groupedEntries: List<DesktopTranscriptEntry>,
    showLiveFooter: Boolean,
    listState: LazyListState,
    onLoadOlder: () -> Unit,
    onOpenFileInInspector: (String) -> Unit,
    onReopenApproval: (String, String?) -> Unit,
) {
    val offer = state.activeOffer
    val questions = state.questionCards
    val pictures = state.activeOfferPictures
    val lastIdx = groupedEntries.lastIndex
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 44.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.hasOlderForActive) item(key = "load_older") { DesktopLoadOlderRow(state = state, onLoadOlder = onLoadOlder) }
        itemsIndexed(items = groupedEntries, key = { _, entry -> entry.key }) { idx, entry ->
            when (entry) {
                is DesktopTranscriptEntry.Single -> DesktopTranscriptItemRow(store, state, entry.item, onOpenFileInInspector, onReopenApproval)
                is DesktopTranscriptEntry.ActivityCluster -> CenteredTranscriptSlot {
                    DesktopActivityClusterRow(store, state, entry, state.isRunning && idx == lastIdx, onOpenFileInInspector)
                }
            }
        }
        if (showLiveFooter) item(key = "live_run_footer") { CenteredTranscriptSlot { DesktopLiveRunFooterRow(state = state) } }
        itemsIndexed(pictures, key = { idx, pic -> "pic:$idx:${pic.reference ?: pic.prompt}" }) { _, pic ->
            CenteredTranscriptSlot { DesktopOfferPictureItem(store = store, picture = pic) }
        }
        if (offer != null) item(key = "offer:${offer.sessionId}:${offer.turnId}:${offer.createdAtMillis}") {
            CenteredTranscriptSlot { OfferCardsWidget(store = store, offer = offer, onSendText = { store.sendMessage(it) }) }
        }
        if (questions.isNotEmpty()) item(key = "questions") {
            CenteredTranscriptSlot { QuestionCardsWidget(entries = questions, onAnswer = store::answerQuestion) }
        }
    }
}

@Composable
private fun DesktopLiveRunFooterRow(state: BothyState) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val label = strings.activityLabel(state.activity, state.activityTool).ifEmpty {
        if (strings.isZh) "思考中…" else "Thinking…"
    }
    Row(
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ShimmerActivityText(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
            baseColor = colors.muted,
            highlightColor = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CenteredTranscriptSlot(content: @Composable () -> Unit) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Box(modifier = Modifier.widthIn(max = 760.dp).fillMaxWidth()) { content() }
    }
}

@Composable
private fun DesktopLoadOlderRow(
    state: BothyState,
    onLoadOlder: () -> Unit,
) {
    val strings = LocalAppStrings.current
    Box(modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp), contentAlignment = Alignment.Center) {
        OutlinedButton(onClick = onLoadOlder, enabled = state.canLoadOlder) {
            Text(if (state.isLoadingOlderForActive) strings.loadingOlder else strings.loadOlder)
        }
    }
}

@Composable
private fun DesktopOfferPictureItem(
    store: BothyStore,
    picture: GeneratedPicture,
) {
    val strings = LocalAppStrings.current
    val ref = picture.reference
    if (!ref.isNullOrEmpty()) {
        SavedPictureCard(store = store, reference = ref, caption = picture.prompt)
        return
    }
    BothyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(modifier = Modifier.width(10.dp))
            Text(text = strings.pictureDrawing, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun JumpToBottomOverlay(
    visible: Boolean,
    hasNewOutput: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val label = when {
        hasNewOutput && isZh -> "有新输出"
        hasNewOutput -> "New output"
        isZh -> "回到底部"
        else -> "Jump to bottom"
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        val shape = RoundedCornerShape(999.dp)
        Surface(
            modifier = Modifier.clip(shape).clickable(onClick = onClick),
            shape = shape,
            color = colors.elevated,
            border = BorderStroke(1.dp, if (hasNewOutput) colors.accent else colors.border),
            shadowElevation = 4.dp,
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ArrowDownward,
                    contentDescription = label,
                    tint = if (hasNewOutput) colors.accent else colors.text,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = if (hasNewOutput) colors.accent else colors.text,
                )
            }
        }
    }
}

internal fun desktopScrollbarStyle(colors: BothyColors): ScrollbarStyle = ScrollbarStyle(
    minimalHeight = 28.dp,
    thickness = 6.dp,
    shape = RoundedCornerShape(3.dp),
    hoverDurationMillis = 180,
    unhoverColor = colors.muted.copy(alpha = 0.24f),
    hoverColor = colors.muted.copy(alpha = 0.56f),
)

private fun currentDistanceFromBottomPx(listState: LazyListState): Int {
    val info = listState.layoutInfo
    val lastVisible = info.visibleItemsInfo.lastOrNull()
    return computeDistanceFromBottomPx(
        totalItemsCount = info.totalItemsCount,
        lastVisibleIndex = lastVisible?.index,
        lastVisibleBottomPx = lastVisible?.let { it.offset + it.size } ?: 0,
        viewportEndOffsetPx = info.viewportEndOffset,
        afterContentPaddingPx = info.afterContentPadding,
    )
}

private fun desktopTranscriptLastIndex(state: BothyState, groupedCount: Int, showLiveFooter: Boolean): Int {
    val total = (if (state.hasOlderForActive) 1 else 0) +
        groupedCount +
        (if (showLiveFooter) 1 else 0) +
        state.activeOfferPictures.size +
        (if (state.activeOffer != null) 1 else 0) +
        (if (state.questionCards.isNotEmpty()) 1 else 0)
    return total - 1
}

private suspend fun loadOlderPreservingAnchor(
    store: BothyStore,
    state: BothyState,
    listState: LazyListState,
) {
    val startThreadId = state.focusedSessionId
    val startGeneration = state.connectionGeneration
    val startSelectionEpoch = store.selectionEpoch
    val beforeGroupedCount = groupDesktopTranscriptEntries(state.items).size
    val firstVisible = listState.layoutInfo.visibleItemsInfo.firstOrNull()
    val anchorKey = firstVisible?.key
    val beforeIndex = listState.firstVisibleItemIndex
    val beforeOffset = listState.firstVisibleItemScrollOffset

    if (!store.loadOlder()) return
    val current = store.currentState
    if (current.focusedSessionId != startThreadId ||
        current.connectionGeneration != startGeneration ||
        store.selectionEpoch != startSelectionEpoch
    ) {
        return
    }
    val updatedEntries = groupDesktopTranscriptEntries(current.items)
    val delta = updatedEntries.size - beforeGroupedCount
    if (delta <= 0) return
    val updatedKeys = buildList<Any> {
        if (current.hasOlderForActive) add("load_older")
        updatedEntries.forEach { add(it.key) }
    }
    val targetIndex = findAnchorIndexAfterPrepend(anchorKey, updatedKeys, beforeIndex + delta)
    listState.scrollToItem(targetIndex, beforeOffset)
}
