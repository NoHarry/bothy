package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cc.noharry.agent.appserver.protocol.GeneratedPicture
import cc.noharry.bothy.client.l10n.AppStrings
import cc.noharry.bothy.client.protocol.ApprovalItem
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.answerQuestion
import cc.noharry.bothy.client.state.setPlanMode
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyPhoneMargin
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Main Stitch chat screen with top model switcher, status/pending/feedback banners,
 * streaming transcript with smart auto-scroll & scroll-preserving paging, offers/questions,
 * and adaptive mobile/desktop composer.
 */
@Composable
fun ChatScreen(
    store: BothyStore,
    isExpanded: Boolean,
    onOpenDrawer: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenModelSettings: () -> Unit,
    onReopenApproval: (approvalId: String, sessionId: String?) -> Unit,
    onReopenInteraction: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenAppearance: () -> Unit = {},
    desktopControlBar: (@Composable () -> Unit)? = null,
) {
    val state by store.state.collectAsState()
    var showModelSwitcher by remember { mutableStateOf(false) }

    ChatScaffold(
        store = store,
        state = state,
        isExpanded = isExpanded,
        onOpenDrawer = onOpenDrawer,
        onOpenSettings = onOpenSettings,
        onOpenModelSettings = onOpenModelSettings,
        onOpenModelSwitcher = { showModelSwitcher = true },
        onReopenApproval = onReopenApproval,
        onReopenInteraction = onReopenInteraction,
        onOpenAppearance = onOpenAppearance,
        desktopControlBar = desktopControlBar,
        modifier = modifier,
    )

    if (showModelSwitcher) {
        QuickModelSwitcherSheet(
            store = store,
            state = state,
            onDismiss = { showModelSwitcher = false },
            onManageModels = onOpenModelSettings,
        )
    }
}

@Composable
private fun ChatScaffold(
    store: BothyStore,
    state: BothyState,
    isExpanded: Boolean,
    onOpenDrawer: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenModelSettings: () -> Unit,
    onOpenModelSwitcher: () -> Unit,
    onReopenApproval: (approvalId: String, sessionId: String?) -> Unit,
    onReopenInteraction: (String) -> Unit,
    onOpenAppearance: () -> Unit,
    desktopControlBar: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = colors.bg,
        topBar = {
            ChatTopBar(
                modelLabel = activeModelLabel(state, strings),
                hasModelReady = state.hasModelReady,
                connected = state.connected,
                showDrawerButton = !isExpanded,
                onOpenDrawer = onOpenDrawer,
                onOpenModelSwitcher = onOpenModelSwitcher,
                onNewChat = { scope.launch { store.startNewThread() } },
                onOpenSettings = onOpenSettings,
            )
        },
    ) { innerPadding ->
        ChatScreenBody(
            store = store,
            state = state,
            isExpanded = isExpanded,
            onOpenModelSettings = onOpenModelSettings,
            onReopenApproval = onReopenApproval,
            onReopenInteraction = onReopenInteraction,
            onOpenAppearance = onOpenAppearance,
            desktopControlBar = desktopControlBar,
            modifier = Modifier.fillMaxSize().padding(innerPadding),
        )
    }
}

@Composable
private fun ChatScreenBody(
    store: BothyStore,
    state: BothyState,
    isExpanded: Boolean,
    onOpenModelSettings: () -> Unit,
    onReopenApproval: (approvalId: String, sessionId: String?) -> Unit,
    onReopenInteraction: (String) -> Unit,
    onOpenAppearance: () -> Unit,
    desktopControlBar: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier) {
        ChatTopBanners(
            store = store,
            state = state,
            onReopenApproval = onReopenApproval,
            onReopenInteraction = onReopenInteraction,
            onOpenAppearance = onOpenAppearance,
        )
        PinnedTodoBar(
            todos = state.todos,
            isExpanded = isExpanded,
        )
        ChatTranscriptArea(
            store = store,
            state = state,
            isExpanded = isExpanded,
            onConfigureModels = onOpenModelSettings,
            onReopenApproval = onReopenApproval,
            modifier = Modifier.weight(1f),
        )
        ChatComposer(
            connected = state.connected,
            isRunning = state.isRunning,
            activity = state.activity,
            activityTool = state.activityTool,
            contextUsage = state.contextUsage,
            isExpanded = isExpanded,
            desktopControlBar = desktopControlBar,
            planMode = state.planMode,
            onTogglePlanMode = store::setPlanMode,
            onSend = store::sendMessage,
            onSteer = store::steerMessage,
            onInterrupt = store::interruptTurn,
        )
    }
}

@Composable
private fun ChatTopBanners(
    store: BothyStore,
    state: BothyState,
    onReopenApproval: (approvalId: String, sessionId: String?) -> Unit,
    onReopenInteraction: (String) -> Unit,
    onOpenAppearance: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    ChatConnectionBanner(
        state = state,
        onRetry = { scope.launch { store.connect() } },
        onOpenAppearance = onOpenAppearance,
    )
    ChatPendingBanners(
        state = state,
        onReviewApproval = { approval ->
            onReopenApproval(approval.pendingId, approval.threadId.ifEmpty { null })
        },
        onReviewInteraction = onReopenInteraction,
    )
    ChatFeedbackBanners(
        state = state,
        onDismissBanner = store::dismissBanner,
        onDismissError = store::clearActionError,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatTopBar(
    modelLabel: String,
    hasModelReady: Boolean,
    connected: Boolean,
    showDrawerButton: Boolean,
    onOpenDrawer: () -> Unit,
    onOpenModelSwitcher: () -> Unit,
    onNewChat: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current

    CenterAlignedTopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = colors.bg,
            titleContentColor = colors.text,
            navigationIconContentColor = colors.text,
            actionIconContentColor = colors.text,
        ),
        navigationIcon = {
            if (showDrawerButton) {
                IconButton(onClick = onOpenDrawer) {
                    Icon(Icons.Rounded.Menu, contentDescription = strings.openThreads)
                }
            }
        },
        title = {
            ModelSwitcherPill(
                label = modelLabel,
                hasModelReady = hasModelReady,
                enabled = connected,
                onClick = onOpenModelSwitcher,
            )
        },
        actions = {
            IconButton(onClick = onNewChat, enabled = connected) {
                Icon(Icons.Outlined.EditNote, contentDescription = strings.newChat)
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Outlined.Settings, contentDescription = strings.settings)
            }
        },
    )
}

@Composable
private fun ModelSwitcherPill(
    label: String,
    hasModelReady: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val shape = RoundedCornerShape(20.dp)
    Surface(
        modifier = Modifier
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
        shape = shape,
        color = colors.panel,
        border = BorderStroke(1.dp, colors.border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = if (hasModelReady) colors.accent else colors.activity,
                modifier = Modifier.size(14.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 200.dp),
            )
            Spacer(modifier = Modifier.width(2.dp))
            Icon(
                imageVector = Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = colors.muted,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun ChatTranscriptArea(
    store: BothyStore,
    state: BothyState,
    isExpanded: Boolean,
    onConfigureModels: () -> Unit,
    onReopenApproval: (approvalId: String, sessionId: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isEmpty = state.items.isEmpty() &&
        state.activeOffer == null &&
        state.questionCards.isEmpty() &&
        state.activeOfferPictures.isEmpty()
    if (isEmpty) {
        ChatWelcomeView(state = state, onConfigureModels = onConfigureModels, modifier = modifier)
        return
    }
    ChatTranscriptViewport(
        store = store,
        state = state,
        isExpanded = isExpanded,
        onReopenApproval = onReopenApproval,
        modifier = modifier,
    )
}

@Composable
private fun ChatTranscriptViewport(
    store: BothyStore,
    state: BothyState,
    isExpanded: Boolean,
    onReopenApproval: (approvalId: String, sessionId: String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var userScrolledAway by remember { mutableStateOf(false) }
    var programmaticScroll by remember { mutableStateOf(false) }
    val targetLastIndex = remember(state) { transcriptLastIndex(state) }
    val scrollToBottom: suspend () -> Unit = {
        programmaticScroll = true
        try { scrollToTranscriptBottom(listState, targetLastIndex) } finally { programmaticScroll = false }
    }

    TranscriptAutoScrollEffect(
        store = store,
        state = state,
        listState = listState,
        userScrolledAway = userScrolledAway,
        isProgrammaticScroll = { programmaticScroll },
        onUserScrolledAwayChange = { userScrolledAway = it },
        onScrollToBottom = scrollToBottom,
    )

    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        ChatTranscriptLazyColumn(
            store = store,
            state = state,
            listState = listState,
            isExpanded = isExpanded,
            onLoadOlder = { scope.launch { loadOlderPreservingScroll(store, state, listState) } },
            onReopenApproval = onReopenApproval,
        )
        if (userScrolledAway && state.items.isNotEmpty()) {
            ScrollToBottomButton(
                onClick = {
                    userScrolledAway = false
                    scope.launch { scrollToBottom() }
                },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            )
        }
    }
}

@Composable
private fun TranscriptAutoScrollEffect(
    store: BothyStore,
    state: BothyState,
    listState: LazyListState,
    userScrolledAway: Boolean,
    isProgrammaticScroll: () -> Boolean,
    onUserScrolledAwayChange: (Boolean) -> Unit,
    onScrollToBottom: suspend () -> Unit,
) {
    val isNearBottom by remember(listState) { derivedStateOf { isTranscriptNearBottom(listState) } }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to isNearBottom }
            .distinctUntilChanged()
            .collect { (scrolling, nearBottom) ->
                if (isProgrammaticScroll()) return@collect
                if (scrolling && !nearBottom) {
                    onUserScrolledAwayChange(true)
                } else if (nearBottom) {
                    onUserScrolledAwayChange(false)
                }
            }
    }

    val contextKey = Triple(state.connectionGeneration, state.focusedSessionId, store.selectionEpoch)
    LaunchedEffect(contextKey) {
        onUserScrolledAwayChange(false)
        onScrollToBottom()
    }

    val streamKey = listOf(
        state.transcriptRevision,
        state.items.size,
        state.activeOffer != null,
        state.questionCards.size,
        state.activeOfferPictures.size,
    )
    LaunchedEffect(streamKey) {
        if (!userScrolledAway && !state.isLoadingOlderForActive) {
            onScrollToBottom()
        }
    }
}

@Composable
private fun ChatTranscriptLazyColumn(
    store: BothyStore,
    state: BothyState,
    listState: LazyListState,
    isExpanded: Boolean,
    onLoadOlder: () -> Unit,
    onReopenApproval: (approvalId: String, sessionId: String?) -> Unit,
) {
    val offer = state.activeOffer
    val questions = state.questionCards
    val pictures = state.activeOfferPictures

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .widthIn(max = if (isExpanded) 860.dp else 640.dp),
        contentPadding = PaddingValues(horizontal = BothyPhoneMargin, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (state.hasOlderForActive) {
            item(key = "load_older") { LoadOlderButtonRow(state = state, onLoadOlder = onLoadOlder) }
        }
        items(items = state.items, key = { item -> "item:${item.id}" }) { item ->
            TranscriptRowEntry(store = store, state = state, item = item, onReopenApproval = onReopenApproval)
        }
        itemsIndexed(
            items = pictures,
            key = { index, pic -> "pic:$index:${pic.reference ?: pic.prompt}" },
        ) { _, pic ->
            OfferPictureItem(store = store, picture = pic)
        }
        if (offer != null) {
            item(key = "offer:${offer.sessionId}:${offer.turnId}:${offer.createdAtMillis}") {
                OfferCardsWidget(store = store, offer = offer, onSendText = { store.sendMessage(it) })
            }
        }
        if (questions.isNotEmpty()) {
            item(key = "questions") {
                QuestionCardsWidget(entries = questions, onAnswer = store::answerQuestion)
            }
        }
    }
}

@Composable
private fun LoadOlderButtonRow(
    state: BothyState,
    onLoadOlder: () -> Unit,
) {
    val strings = LocalAppStrings.current
    Box(modifier = Modifier.fillMaxWidth().padding(bottom = 2.dp), contentAlignment = Alignment.Center) {
        OutlinedButton(onClick = onLoadOlder, enabled = state.canLoadOlder) {
            Text(if (state.isLoadingOlderForActive) strings.loadingOlder else strings.loadOlder)
        }
    }
}

@Composable
private fun TranscriptRowEntry(
    store: BothyStore,
    state: BothyState,
    item: cc.noharry.bothy.client.protocol.ConversationItem,
    onReopenApproval: (approvalId: String, sessionId: String?) -> Unit,
) {
    TranscriptItemTile(
        store = store,
        state = state,
        item = item,
        folded = state.isFolded(item),
        onToggleFold = { store.toggleItemFold(item) },
        canReviewApproval = if (item is ApprovalItem) state.isApprovalRowActionable(item) else null,
        onReviewApproval = { pendingId, sessionId ->
            if (item is ApprovalItem && !state.isApprovalRowActionable(item)) return@TranscriptItemTile
            resolveTranscriptApprovalReopen(state, pendingId, sessionId)?.let { (id, sid) ->
                onReopenApproval(id, sid)
            }
        },
    )
}

internal fun resolveTranscriptApprovalReopen(
    state: BothyState,
    pendingId: String,
    sessionId: String?,
): Pair<String, String?>? {
    val effectiveSession = sessionId?.takeIf { it.isNotEmpty() } ?: state.focusedSessionId.ifEmpty { null }
    val match = state.pendingApprovalById(pendingId, effectiveSession) ?: return null
    return match.pendingId to match.threadId.ifEmpty { effectiveSession }
}

@Composable
private fun OfferPictureItem(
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
private fun ScrollToBottomButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    SmallFloatingActionButton(
        onClick = onClick,
        shape = CircleShape,
        containerColor = colors.elevated,
        contentColor = colors.text,
        modifier = modifier,
    ) {
        Icon(imageVector = Icons.Rounded.KeyboardArrowDown, contentDescription = null)
    }
}

private fun isTranscriptNearBottom(listState: LazyListState): Boolean {
    val info = listState.layoutInfo
    val total = info.totalItemsCount
    if (total == 0) return true
    val lastVisible = info.visibleItemsInfo.lastOrNull() ?: return true
    if (lastVisible.index < total - 1) return false
    val lastBottom = lastVisible.offset + lastVisible.size
    return (lastBottom - info.viewportEndOffset) <= 120
}

private fun transcriptLastIndex(state: BothyState): Int {
    val total = (if (state.hasOlderForActive) 1 else 0) +
        state.items.size +
        state.activeOfferPictures.size +
        (if (state.activeOffer != null) 1 else 0) +
        (if (state.questionCards.isNotEmpty()) 1 else 0)
    return total - 1
}

private suspend fun scrollToTranscriptBottom(listState: LazyListState, targetLastIndex: Int) {
    if (targetLastIndex < 0) return
    listState.scrollToItem(index = targetLastIndex, scrollOffset = Int.MAX_VALUE / 2)
}

private suspend fun loadOlderPreservingScroll(
    store: BothyStore,
    state: BothyState,
    listState: LazyListState,
) {
    val startThreadId = state.focusedSessionId
    val startGeneration = state.connectionGeneration
    val startSelectionEpoch = store.selectionEpoch
    val beforeCount = state.items.size
    val beforeIndex = listState.firstVisibleItemIndex
    val beforeOffset = listState.firstVisibleItemScrollOffset

    val loaded = store.loadOlder()
    if (!loaded) return
    val current = store.currentState
    if (current.focusedSessionId != startThreadId ||
        current.connectionGeneration != startGeneration ||
        store.selectionEpoch != startSelectionEpoch
    ) {
        return
    }
    val delta = current.items.size - beforeCount
    if (delta > 0) {
        listState.scrollToItem((beforeIndex + delta).coerceAtLeast(0), beforeOffset)
    }
}

private fun activeModelLabel(state: BothyState, strings: AppStrings): String {
    val model = state.configEditor.model.trim()
    if (model.isNotEmpty()) return model
    val provider = state.providerLabel.trim()
    if (provider.isNotEmpty()) return provider
    return strings.notConfigured
}
