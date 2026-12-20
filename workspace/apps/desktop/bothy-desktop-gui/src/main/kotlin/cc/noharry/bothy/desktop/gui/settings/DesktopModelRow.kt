package cc.noharry.bothy.desktop.gui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.state.ConfiguredModelMeta
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors

/**
 * One DSH-style model catalog row: enable toggle switch, model ID, compact capability badges
 * (`128k`, `Vision`, `Reasoning`), expand chevron, and inline metadata editor.
 */
@Composable
internal fun DesktopModelRow(
    meta: ConfiguredModelMeta,
    expanded: Boolean,
    enabledControls: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleExpand: () -> Unit,
    onSaveMeta: (ConfiguredModelMeta) -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        ModelRowSummaryLine(
            meta = meta,
            expanded = expanded,
            enabledControls = enabledControls,
            onToggleEnabled = onToggleEnabled,
            onToggleExpand = onToggleExpand,
            onRemove = onRemove,
        )
        if (expanded) {
            ModelRowMetadataEditor(
                meta = meta,
                enabledControls = enabledControls,
                onSaveMeta = onSaveMeta,
                onRemove = onRemove,
            )
        }
    }
}

@Composable
private fun ModelRowSummaryLine(
    meta: ConfiguredModelMeta,
    expanded: Boolean,
    enabledControls: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleExpand: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggleExpand)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DesktopToggleSwitch(
            checked = meta.enabled,
            enabled = enabledControls,
            onCheckedChange = onToggleEnabled,
        )
        Text(
            text = meta.id,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (meta.enabled) colors.text else colors.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        ModelCapabilityBadges(meta = meta, isZh = isZh)
        ModelRowIconAction(
            icon = if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
            tint = colors.muted,
            onClick = onToggleExpand,
        )
        ModelRowIconAction(
            icon = Icons.Outlined.DeleteOutline,
            tint = colors.tertiary,
            enabled = enabledControls,
            onClick = onRemove,
        )
    }
}

@Composable
private fun ModelCapabilityBadges(meta: ConfiguredModelMeta, isZh: Boolean) {
    val ctxLabel = formatContextWindowShort(meta.contextWindow)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (ctxLabel.isNotEmpty()) {
            DesktopMetaBadge(text = ctxLabel)
        }
        if (meta.supportsImages == true) {
            DesktopMetaBadge(text = if (isZh) "图片" else "Vision")
        }
        if (meta.supportsReasoning == true) {
            DesktopMetaBadge(text = if (isZh) "思考" else "Reasoning", accent = true)
        }
    }
}

@Composable
private fun ModelRowIconAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: androidx.compose.ui.graphics.Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(15.dp))
    }
}

@Composable
private fun ModelRowMetadataEditor(
    meta: ConfiguredModelMeta,
    enabledControls: Boolean,
    onSaveMeta: (ConfiguredModelMeta) -> Unit,
    onRemove: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    var contextText by remember(meta.id) { mutableStateOf(formatContextWindowShort(meta.contextWindow)) }
    var supportsImages by remember(meta.id) { mutableStateOf(meta.supportsImages == true) }
    var supportsReasoning by remember(meta.id) { mutableStateOf(meta.supportsReasoning == true) }
    var contextError by remember(meta.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(meta.contextWindow, meta.supportsImages, meta.supportsReasoning) {
        contextText = formatContextWindowShort(meta.contextWindow)
        supportsImages = meta.supportsImages == true
        supportsReasoning = meta.supportsReasoning == true
        contextError = null
    }

    Surface(
        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
        shape = RoundedCornerShape(9.dp),
        color = colors.panel,
        border = BorderStroke(1.dp, colors.borderSubtle),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            ModelContextWindowField(contextText, contextError, enabledControls, isZh) { contextText = it; contextError = null }
            ModelCapabilityTogglesBlock(supportsImages, supportsReasoning, enabledControls, isZh, { supportsImages = it }, { supportsReasoning = it })
            ModelMetadataActionsRow(enabledControls, isZh, onRemove) {
                val (updated, err) = buildUpdatedModelMeta(meta, contextText, supportsImages, supportsReasoning, isZh)
                if (err != null) contextError = err else if (updated != null) onSaveMeta(updated)
            }
        }
    }
}

@Composable
private fun ModelContextWindowField(
    value: String,
    error: String?,
    enabled: Boolean,
    isZh: Boolean,
    onValueChange: (String) -> Unit,
) {
    DesktopTextField(
        value = value,
        onValueChange = onValueChange,
        label = if (isZh) "上下文窗口 (Context Window)" else "Context Window",
        placeholder = if (isZh) "如 128k / 200k / 1m（留空使用默认）" else "e.g. 128k / 200k / 1m (blank = default)",
        supportingText = error,
        isError = error != null,
        enabled = enabled,
        monospace = true,
    )
}

@Composable
private fun ModelCapabilityTogglesBlock(
    supportsImages: Boolean,
    supportsReasoning: Boolean,
    enabledControls: Boolean,
    isZh: Boolean,
    onImagesChange: (Boolean) -> Unit,
    onReasoningChange: (Boolean) -> Unit,
) {
    ModelCapabilityToggleRow(
        title = if (isZh) "支持图片输入 (Vision)" else "Image Input (Vision)",
        checked = supportsImages,
        enabled = enabledControls,
        onCheckedChange = onImagesChange,
    )
    HorizontalDivider(thickness = 1.dp, color = LocalBothyColors.current.borderSubtle)
    ModelCapabilityToggleRow(
        title = if (isZh) "支持深度思考 (Reasoning)" else "Reasoning Support",
        checked = supportsReasoning,
        enabled = enabledControls,
        onCheckedChange = onReasoningChange,
    )
}

private fun buildUpdatedModelMeta(
    meta: ConfiguredModelMeta,
    contextText: String,
    supportsImages: Boolean,
    supportsReasoning: Boolean,
    isZh: Boolean,
): Pair<ConfiguredModelMeta?, String?> {
    val trimmed = contextText.trim()
    val parsed = if (trimmed.isEmpty()) null else parseContextWindowInput(trimmed)
    if (trimmed.isNotEmpty() && parsed == null) {
        val msg = if (isZh) "请输入有效值，例如 128k、200k、1m 或 200000。" else "Enter a valid token count like 128k, 200k, 1m, or 200000."
        return null to msg
    }
    return meta.copy(
        contextWindow = parsed,
        supportsImages = supportsImages,
        supportsReasoning = supportsReasoning,
    ) to null
}

@Composable
private fun ModelCapabilityToggleRow(
    title: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            fontSize = 12.5.sp,
            color = LocalBothyColors.current.text,
            modifier = Modifier.weight(1f),
        )
        DesktopToggleSwitch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ModelMetadataActionsRow(
    enabledControls: Boolean,
    isZh: Boolean,
    onRemove: () -> Unit,
    onSave: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        DesktopActionButton(
            label = if (isZh) "移除模型" else "Remove",
            icon = Icons.Outlined.DeleteOutline,
            enabled = enabledControls,
            danger = true,
            onClick = onRemove,
        )
        DesktopActionButton(
            label = if (isZh) "保存参数" else "Save",
            icon = Icons.Rounded.Check,
            enabled = enabledControls,
            primary = true,
            onClick = onSave,
        )
    }
}
