package cc.noharry.bothy.desktop.gui.inspector

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import java.nio.file.Path
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class FlattenedTreeNode(
    val entry: FileTreeEntry,
    val depth: Int,
    val expanded: Boolean,
)

/** Workspace file browser with instant search, expandable folder tree, and numbered monospace preview. */
@Composable
fun InspectorFilesTab(
    workspaceRoot: Path,
    selectedFilePath: String?,
    onSelectFile: (String?) -> Unit,
    onInsertFileMention: (String) -> Unit,
    refreshSignal: Int = 0,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    var filterQuery by remember(workspaceRoot) { mutableStateOf("") }
    var searchResults by remember(workspaceRoot) { mutableStateOf<List<String>>(emptyList()) }
    var expandedDirs by remember(workspaceRoot) { mutableStateOf<Set<String>>(emptySet()) }
    var treeCollapsed by remember(workspaceRoot) { mutableStateOf(false) }
    val dirCache = remember(workspaceRoot) { mutableStateMapOf<String, List<FileTreeEntry>>() }
    SyncFilesTabEffects(workspaceRoot, refreshSignal, filterQuery, expandedDirs, dirCache) { searchResults = it }
    val toggleDir: (String) -> Unit = { relDir ->
        expandedDirs = if (relDir in expandedDirs) expandedDirs - relDir else expandedDirs + relDir
        if (relDir in expandedDirs && relDir !in dirCache) {
            scope.launch { dirCache[relDir] = runCatching { listDirectory(workspaceRoot, relDir) }.getOrDefault(emptyList()) }
        }
    }
    Column(modifier = modifier.fillMaxSize()) {
        FilesFilterBar(workspaceRoot = workspaceRoot, onQueryChange = { filterQuery = it })
        BothyDivider()
        if (!treeCollapsed || selectedFilePath == null) {
            FilesBrowserBody(
                filterQuery = filterQuery,
                searchResults = searchResults,
                dirCache = dirCache,
                expandedDirs = expandedDirs,
                selectedFilePath = selectedFilePath,
                onToggleDir = toggleDir,
                onSelectFile = onSelectFile,
                modifier = Modifier.fillMaxWidth().weight(if (selectedFilePath != null) 0.38f else 1f),
            )
        }
        if (selectedFilePath != null) {
            BothyDivider()
            FilePreviewPane(
                workspaceRoot = workspaceRoot,
                relativePath = selectedFilePath,
                treeCollapsed = treeCollapsed,
                onToggleTreeCollapsed = { treeCollapsed = !treeCollapsed },
                onInsertFileMention = onInsertFileMention,
                refreshSignal = refreshSignal,
                modifier = Modifier.fillMaxWidth().weight(if (treeCollapsed) 1f else 0.62f),
            )
        }
    }
}

@Composable
private fun SyncFilesTabEffects(
    workspaceRoot: Path,
    refreshSignal: Int,
    filterQuery: String,
    expandedDirs: Set<String>,
    dirCache: MutableMap<String, List<FileTreeEntry>>,
    onSearchResults: (List<String>) -> Unit,
) {
    LaunchedEffect(workspaceRoot, refreshSignal) {
        invalidateWorkspaceFileCache(workspaceRoot)
        dirCache.clear()
        dirCache[""] = runCatching { listDirectory(workspaceRoot, "") }.getOrDefault(emptyList())
        expandedDirs.forEach { dir ->
            dirCache[dir] = runCatching { listDirectory(workspaceRoot, dir) }.getOrDefault(emptyList())
        }
    }
    LaunchedEffect(workspaceRoot, filterQuery, refreshSignal) {
        if (filterQuery.isBlank()) {
            onSearchResults(emptyList())
            return@LaunchedEffect
        }
        delay(80)
        onSearchResults(runCatching { searchWorkspaceFiles(workspaceRoot, filterQuery, limit = 60) }.getOrDefault(emptyList()))
    }
}

@Composable
private fun FilesFilterBar(
    workspaceRoot: Path,
    onQueryChange: (String) -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    val placeholder = if (isZh) "筛选工作区文件…" else "Filter workspace files…"
    val fieldState = rememberTextFieldState()
    LaunchedEffect(workspaceRoot) { fieldState.clearText() }
    LaunchedEffect(fieldState) { snapshotFlow { fieldState.text.toString() }.collect(onQueryChange) }
    Box(modifier = Modifier.fillMaxWidth().background(colors.panel).padding(horizontal = 10.dp, vertical = 7.dp)) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = colors.elevated,
            border = BorderStroke(1.dp, colors.border),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Search, contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(15.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Box(modifier = Modifier.weight(1f)) {
                    if (fieldState.text.isEmpty()) {
                        Text(text = placeholder, style = MaterialTheme.typography.bodySmall, color = colors.tertiary)
                    }
                    BasicTextField(
                        state = fieldState,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        cursorBrush = SolidColor(colors.accent),
                        textStyle = TextStyle(fontSize = 12.sp, color = colors.text),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (fieldState.text.isNotEmpty()) {
                    IconButton(onClick = { fieldState.clearText() }, modifier = Modifier.size(18.dp)) {
                        Icon(Icons.Rounded.Close, contentDescription = null, tint = colors.muted, modifier = Modifier.size(13.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun FilesBrowserBody(
    filterQuery: String,
    searchResults: List<String>,
    dirCache: Map<String, List<FileTreeEntry>>,
    expandedDirs: Set<String>,
    selectedFilePath: String?,
    onToggleDir: (String) -> Unit,
    onSelectFile: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    if (filterQuery.isNotBlank()) {
        if (searchResults.isEmpty()) {
            InspectorEmptyState(
                title = if (isZh) "未找到匹配文件" else "No matching files",
                modifier = modifier,
            )
            return
        }
        InspectorScrollableList(modifier = modifier) {
            items(searchResults, key = { it }) { relPath ->
                SearchResultRow(
                    relativePath = relPath,
                    selected = relPath == selectedFilePath,
                    onClick = { onSelectFile(relPath) },
                )
            }
        }
        return
    }
    val nodes = flattenVisibleTree(dirCache = dirCache, expandedDirs = expandedDirs)
    if (nodes.isEmpty()) {
        InspectorEmptyState(title = if (isZh) "工作区为空" else "Empty workspace", modifier = modifier)
        return
    }
    InspectorScrollableList(modifier = modifier) {
        items(nodes, key = { it.entry.relativePath }) { node ->
            FileTreeNodeRow(
                node = node,
                selected = !node.entry.isDirectory && node.entry.relativePath == selectedFilePath,
                onClick = {
                    if (node.entry.isDirectory) onToggleDir(node.entry.relativePath) else onSelectFile(node.entry.relativePath)
                },
            )
        }
    }
}

private fun flattenVisibleTree(
    dirCache: Map<String, List<FileTreeEntry>>,
    expandedDirs: Set<String>,
): List<FlattenedTreeNode> {
    val out = mutableListOf<FlattenedTreeNode>()
    fun appendChildren(dir: String, depth: Int) {
        val entries = dirCache[dir].orEmpty()
        for (entry in entries) {
            val isExpanded = entry.isDirectory && entry.relativePath in expandedDirs
            out += FlattenedTreeNode(entry = entry, depth = depth, expanded = isExpanded)
            if (isExpanded) appendChildren(entry.relativePath, depth + 1)
        }
    }
    appendChildren("", 0)
    return out
}

@Composable
private fun FileTreeNodeRow(
    node: FlattenedTreeNode,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val indent = (8 + node.depth * 14).dp
    val bg = if (selected) colors.accentSoft.copy(alpha = 0.6f) else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .clickable(onClick = onClick)
            .padding(start = indent, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (node.entry.isDirectory) {
            val chevron = if (node.expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight
            val folderIcon = if (node.expanded) Icons.Outlined.FolderOpen else Icons.Outlined.Folder
            Icon(chevron, contentDescription = null, tint = colors.tertiary, modifier = Modifier.size(14.dp))
            Spacer(modifier = Modifier.width(2.dp))
            Icon(folderIcon, contentDescription = null, tint = colors.accent, modifier = Modifier.size(15.dp))
        } else {
            Spacer(modifier = Modifier.width(16.dp))
            Icon(Icons.Outlined.Description, contentDescription = null, tint = colors.muted, modifier = Modifier.size(14.dp))
        }
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = node.entry.name,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (!node.entry.isDirectory) {
            Text(
                text = formatByteSize(node.entry.sizeBytes),
                style = MaterialTheme.typography.labelSmall,
                color = colors.tertiary,
            )
        }
    }
}

@Composable
private fun SearchResultRow(
    relativePath: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val fileName = relativePath.substringAfterLast('/')
    val parent = relativePath.substringBeforeLast('/', missingDelimiterValue = "")
    val bg = if (selected) colors.accentSoft.copy(alpha = 0.6f) else Color.Transparent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Outlined.Description, contentDescription = null, tint = colors.muted, modifier = Modifier.size(14.dp))
        Text(
            text = fileName,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = colors.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (parent.isNotEmpty()) {
            Text(
                text = parent,
                style = MaterialTheme.typography.labelSmall,
                color = colors.tertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun FilePreviewPane(
    workspaceRoot: Path,
    relativePath: String,
    treeCollapsed: Boolean,
    onToggleTreeCollapsed: () -> Unit,
    onInsertFileMention: (String) -> Unit,
    refreshSignal: Int,
    modifier: Modifier = Modifier,
) {
    val isZh = LocalAppStrings.current.isZh
    var preview by remember(workspaceRoot, relativePath) { mutableStateOf<FilePreviewResult?>(null) }

    LaunchedEffect(workspaceRoot, relativePath, refreshSignal) {
        preview = runCatching { readFilePreview(workspaceRoot, relativePath) }
            .getOrElse { err -> FilePreviewResult(relativePath = relativePath, error = err.message ?: "Read failed") }
    }

    Column(modifier = modifier.fillMaxSize()) {
        PathActionHeader(
            relativePath = relativePath,
            onInsertFileMention = onInsertFileMention,
            leadingContent = {
                val icon = if (treeCollapsed) Icons.Rounded.UnfoldMore else Icons.Rounded.UnfoldLess
                IconButton(onClick = onToggleTreeCollapsed, modifier = Modifier.size(22.dp)) {
                    Icon(icon, contentDescription = null, tint = LocalBothyColors.current.muted, modifier = Modifier.size(15.dp))
                }
            },
        )
        BothyDivider()
        FilePreviewBody(preview = preview, isZh = isZh, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun FilePreviewBody(
    preview: FilePreviewResult?,
    isZh: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = LocalBothyColors.current
    when {
        preview == null -> InspectorEmptyState(title = if (isZh) "正在加载文件…" else "Loading file…", modifier = modifier)
        preview.error != null -> InspectorEmptyState(title = preview.error, modifier = modifier)
        preview.isBinary -> InspectorEmptyState(
            title = if (isZh) "二进制文件无法预览" else "Binary file preview unavailable",
            subtitle = formatByteSize(preview.sizeBytes),
            modifier = modifier,
        )
        preview.lines.isEmpty() -> InspectorEmptyState(title = if (isZh) "空文件" else "Empty file", modifier = modifier)
        else -> {
            SelectionContainer(modifier = modifier.fillMaxSize().background(colors.codeBg)) {
                InspectorScrollableList(contentPadding = PaddingValues(vertical = 6.dp), modifier = Modifier.fillMaxSize()) {
                    itemsIndexed(preview.lines, key = { index, _ -> index }) { index, line ->
                        CodePreviewLine(lineNumber = index + 1, text = line)
                    }
                    if (preview.truncated) {
                        item(key = "truncated") {
                            Text(
                                text = if (isZh) "… 预览已截断（总计 ${formatByteSize(preview.sizeBytes)}）" else "… Preview truncated (${formatByteSize(preview.sizeBytes)} total)",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.warning,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodePreviewLine(lineNumber: Int, text: String) {
    val colors = LocalBothyColors.current
    Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 1.dp), verticalAlignment = Alignment.Top) {
        Text(
            text = lineNumber.toString(),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            lineHeight = 16.sp,
            color = colors.tertiary.copy(alpha = 0.7f),
            modifier = Modifier.width(34.dp),
        )
        Text(
            text = text,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
    }
}
