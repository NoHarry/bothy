package cc.noharry.bothy.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.WebAsset
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cc.noharry.agent.appserver.protocol.view.ShownPage
import cc.noharry.bothy.client.state.BothyStore
import cc.noharry.bothy.client.state.loadPageHtml
import cc.noharry.bothy.ui.design.BothyCard
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import cc.noharry.bothy.ui.platform.rememberCopyToClipboard
import kotlinx.coroutines.delay

private data class DrawnPageLoadState(
    val loading: Boolean,
    val html: String?,
)

@Composable
private fun rememberDrawnPageState(
    store: BothyStore,
    reference: String,
): DrawnPageLoadState {
    val state by store.state.collectAsState()
    val dataEpoch = store.dataEpoch
    val generation = state.connectionGeneration
    val connected = state.connected
    var loading by remember(reference, dataEpoch, generation, connected) { mutableStateOf(connected) }
    var html by remember(reference, dataEpoch, generation, connected) { mutableStateOf<String?>(null) }

    LaunchedEffect(store, reference, dataEpoch, generation, connected) {
        if (!connected) {
            html = null
            loading = false
            return@LaunchedEffect
        }
        loading = true
        html = store.loadPageHtml(reference)
        loading = false
    }
    return DrawnPageLoadState(loading = loading, html = html)
}

/**
 * Safe zero-network, zero-script inline card & full-screen viewer for `show_html` pages.
 * Loads HTML on demand via `store.loadPageHtml(reference)` keyed by
 * `(reference, dataEpoch, generation, connected)`.
 */
@Composable
fun DrawnPageCard(
    store: BothyStore,
    page: ShownPage,
    modifier: Modifier = Modifier,
) {
    val loaded = rememberDrawnPageState(store = store, reference = page.reference)
    var showFullViewer by remember { mutableStateOf(false) }
    val title = remember(page.title, page.reference) {
        page.title.ifEmpty { page.reference.substringAfterLast('/') }
    }
    val blocks = remember(loaded.html) {
        val current = loaded.html
        if (current.isNullOrEmpty()) emptyList() else extractSafeHtmlBlocks(current)
    }

    DrawnPageInlineCard(
        title = title,
        loading = loaded.loading,
        html = loaded.html,
        blocks = blocks,
        onOpenFull = { showFullViewer = true },
        modifier = modifier,
    )
    val loadedHtml = loaded.html
    if (showFullViewer && !loadedHtml.isNullOrEmpty()) {
        DrawnPageFullScreenDialog(
            title = title,
            html = loadedHtml,
            blocks = blocks,
            onDismiss = { showFullViewer = false },
        )
    }
}

@Composable
private fun DrawnPageInlineCard(
    title: String,
    loading: Boolean,
    html: String?,
    blocks: List<HtmlSafeBlock>,
    onOpenFull: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current

    BothyCard(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(0.dp),
    ) {
        DrawnPageHeader(
            title = title,
            canOpenFull = !loading && !html.isNullOrEmpty(),
            onOpenFull = onOpenFull,
        )
        BothyDivider()
        when {
            loading -> DrawnPageLoadingRow()
            html.isNullOrEmpty() -> Text(
                text = strings.pageUnavailable,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.muted,
                modifier = Modifier.padding(16.dp),
            )
            else -> DrawnPagePreviewBody(blocks = blocks, onOpenFull = onOpenFull)
        }
    }
}

@Composable
private fun DrawnPageHeader(
    title: String,
    canOpenFull: Boolean,
    onOpenFull: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Rounded.WebAsset,
            contentDescription = null,
            tint = colors.accent,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (canOpenFull) {
            IconButton(onClick = onOpenFull) {
                Icon(
                    imageVector = Icons.Rounded.OpenInFull,
                    contentDescription = strings.openPageViewer,
                    tint = colors.muted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
private fun DrawnPageLoadingRow() {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier.padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = colors.accent,
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = strings.loading,
            style = MaterialTheme.typography.bodyMedium,
            color = colors.muted,
        )
    }
}

@Composable
private fun DrawnPagePreviewBody(
    blocks: List<HtmlSafeBlock>,
    onOpenFull: () -> Unit,
) {
    val strings = LocalAppStrings.current
    Column(
        modifier = Modifier.padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        blocks.take(6).forEach { block ->
            HtmlBlockTile(block = block)
        }
        if (blocks.size > 6) {
            TextButton(
                onClick = onOpenFull,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(text = strings.openPageViewer)
            }
        }
    }
}

@Composable
private fun DrawnPageFullScreenDialog(
    title: String,
    html: String,
    blocks: List<HtmlSafeBlock>,
    onDismiss: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val copyToClipboard = rememberCopyToClipboard()
    var selectedTab by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1_200L)
            copied = false
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = colors.bg,
            topBar = {
                DrawnPageDialogTopBar(
                    title = title,
                    selectedTab = selectedTab,
                    copied = copied,
                    onSelectTab = { selectedTab = it },
                    onCopy = {
                        copyToClipboard(html)
                        copied = true
                    },
                    onDismiss = onDismiss,
                )
            },
        ) { innerPadding ->
            DrawnPageDialogBody(
                selectedTab = selectedTab,
                blocks = blocks,
                html = html,
                modifier = Modifier.fillMaxSize().padding(innerPadding),
            )
        }
    }
}

@Composable
private fun DrawnPageDialogBody(
    selectedTab: Int,
    blocks: List<HtmlSafeBlock>,
    html: String,
    modifier: Modifier = Modifier,
) {
    if (selectedTab == 0) {
        LazyColumn(
            modifier = modifier,
            contentPadding = PaddingValues(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(blocks) { block -> HtmlBlockTile(block) }
        }
    } else {
        HtmlSourceTabBody(html = html, modifier = modifier)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DrawnPageDialogTopBar(
    title: String,
    selectedTab: Int,
    copied: Boolean,
    onSelectTab: (Int) -> Unit,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    Column(modifier = Modifier.background(colors.bg)) {
        TopAppBar(
            colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.bg, titleContentColor = colors.text),
            title = { Text(text = title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = strings.close)
                }
            },
            actions = {
                IconButton(onClick = onCopy) {
                    Icon(
                        imageVector = if (copied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                        contentDescription = if (copied) strings.copied else strings.copy,
                        tint = if (copied) colors.success else colors.text,
                    )
                }
            },
        )
        DrawnPageTabBar(selectedTab = selectedTab, onSelectTab = onSelectTab)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DrawnPageTabBar(
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
) {
    val colors = LocalBothyColors.current
    val strings = LocalAppStrings.current
    PrimaryTabRow(selectedTabIndex = selectedTab, containerColor = colors.bg) {
        Tab(selected = selectedTab == 0, onClick = { onSelectTab(0) }, text = { Text(strings.previewTab) })
        Tab(selected = selectedTab == 1, onClick = { onSelectTab(1) }, text = { Text(strings.htmlSourceTab) })
    }
}

@Composable
private fun HtmlSourceTabBody(
    html: String,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    Box(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = colors.codeBg,
            border = BorderStroke(1.dp, colors.border),
        ) {
            SelectionContainer {
                Text(
                    text = html,
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = colors.text,
                    ),
                    modifier = Modifier.padding(14.dp),
                )
            }
        }
    }
}

@Composable
private fun HtmlBlockTile(block: HtmlSafeBlock) {
    val colors = LocalBothyColors.current
    when (block.kind) {
        HtmlBlockKind.HEADING -> Text(
            text = block.text,
            style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp),
            color = colors.text,
        )
        HtmlBlockKind.BULLET -> Row(verticalAlignment = Alignment.Top) {
            Text(
                text = "• ",
                style = MaterialTheme.typography.bodyMedium.copy(
                    color = colors.accent,
                    fontWeight = FontWeight.Bold,
                ),
            )
            Text(
                text = block.text,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.text,
                modifier = Modifier.weight(1f),
            )
        }
        HtmlBlockKind.ROW -> Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.panel,
        ) {
            Text(
                text = block.text,
                style = MaterialTheme.typography.bodySmall,
                color = colors.text,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
        HtmlBlockKind.PARAGRAPH -> SelectionContainer {
            Text(
                text = block.text,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.text,
            )
        }
    }
}
