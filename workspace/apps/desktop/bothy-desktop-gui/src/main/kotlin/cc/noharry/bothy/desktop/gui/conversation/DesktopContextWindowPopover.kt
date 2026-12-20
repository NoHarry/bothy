package cc.noharry.bothy.desktop.gui.conversation

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.noharry.bothy.client.state.BothyState
import cc.noharry.bothy.ui.design.BothyDivider
import cc.noharry.bothy.ui.design.LocalAppStrings
import cc.noharry.bothy.ui.design.LocalBothyColors
import kotlin.math.roundToInt

/** Snapshot model powering [ContextUsageRingPopoverButton] and its detail card. */
internal data class ContextWindowBreakdown(
    val usedTokens: Long,
    val windowTokens: Long?,
    val cachedTokens: Long,
    val activeInputTokens: Long,
    val freeTokens: Long?,
    val usedFraction: Float,
    val cachedFraction: Float,
    val percentLabel: String?,
    val cacheHitRate: Float?,
    val requestCount: Int,
    val totalInputTokens: Int,
    val totalOutputTokens: Int,
    val reasoningTokens: Int,
    val modelName: String,
)

/** Computes structured context-window + session-usage breakdown from [BothyState]. */
internal fun computeContextWindowBreakdown(state: BothyState): ContextWindowBreakdown? {
    if (!state.connected) return null
    val window = state.contextUsage.windowTokens?.takeIf { it > 0L }
    val used = (state.contextUsage.inputTokens ?: state.tokenUsage.inputTokens.toLong()).coerceAtLeast(0L)
    val usage = state.tokenUsage
    val rawHitRate = computeCacheHitRate(usage.inputTokens, usage.cachedInputTokens, usage.cacheWriteTokens, usage.cacheHitTokens)
    val cachedEst = if (used > 0L && rawHitRate != null) (used * rawHitRate).toLong().coerceIn(0L, used) else 0L
    val activeInput = (used - cachedEst).coerceAtLeast(0L)
    val free = window?.let { (it - used).coerceAtLeast(0L) }
    val usedFrac = window?.let { (used.toDouble() / it.toDouble()).toFloat().coerceIn(0f, 1f) } ?: 0f
    val cachedFrac = window?.let { (cachedEst.toDouble() / it.toDouble()).toFloat().coerceIn(0f, usedFrac) } ?: 0f
    val pct = window?.let { state.contextUsage.percentText ?: "${(usedFrac * 100f).roundToInt()}%" }
    return ContextWindowBreakdown(
        usedTokens = used,
        windowTokens = window,
        cachedTokens = cachedEst,
        activeInputTokens = activeInput,
        freeTokens = free,
        usedFraction = usedFrac,
        cachedFraction = cachedFrac,
        percentLabel = pct,
        cacheHitRate = rawHitRate,
        requestCount = usage.requestCount,
        totalInputTokens = usage.inputTokens,
        totalOutputTokens = usage.outputTokens,
        reasoningTokens = usage.reasoningTokens,
        modelName = state.config.model.orEmpty(),
    )
}

internal fun formatCompactTokens(tokens: Long): String = when {
    tokens >= 1_000_000L -> "${formatOneDecimal(tokens / 1_000_000.0)}M"
    tokens >= 1_000L -> "${formatOneDecimal(tokens / 1_000.0)}K"
    else -> tokens.toString()
}

private fun formatOneDecimal(value: Double): String {
    val tenths = (value * 10.0).roundToInt()
    val whole = tenths / 10
    val frac = tenths % 10
    return if (frac == 0) "$whole" else "$whole.$frac"
}

private fun computeCacheHitRate(input: Int, cached: Int, cacheWrite: Int, cacheHit: Int): Float? {
    val hits = maxOf(cached, cacheHit).coerceAtLeast(0)
    val denom = maxOf(input, hits + cacheWrite)
    if (denom <= 0 || hits <= 0) return null
    return (hits.toFloat() / denom.toFloat()).coerceIn(0f, 1f)
}

/**
 * Antigravity-style silent circular Context Window ring button (no inline numbers):
 * clicking opens a clean popover showing % used, segmented bar, token breakdown, and session usage.
 */
@Composable
internal fun ContextUsageRingButton(state: BothyState) {
    val breakdown = remember(state.connected, state.contextUsage, state.tokenUsage, state.config.model) {
        computeContextWindowBreakdown(state)
    } ?: return
    val colors = LocalBothyColors.current
    val isZh = LocalAppStrings.current.isZh
    var expanded by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val ringColor = contextRingColor(breakdown.usedFraction)
    val a11yLabel = if (isZh) "上下文窗口" else "Context Window"

    Box {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .hoverable(interaction)
                .background(if (hovered || expanded) colors.panel else Color.Transparent)
                .semantics { contentDescription = a11yLabel }
                .clickable(interactionSource = interaction, indication = null, role = Role.Button) { expanded = !expanded },
            contentAlignment = Alignment.Center,
        ) {
            MiniCircularProgressRing(
                fraction = breakdown.usedFraction,
                arcColor = ringColor,
                trackColor = colors.border,
                size = 16.dp,
                strokeWidth = 2.1.dp,
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            shape = RoundedCornerShape(14.dp),
            containerColor = colors.elevated,
            border = BorderStroke(1.dp, colors.border),
            shadowElevation = 8.dp,
        ) {
            ContextWindowPopoverCard(breakdown = breakdown, isZh = isZh)
        }
    }
}

@Composable
private fun ContextWindowPopoverCard(breakdown: ContextWindowBreakdown, isZh: Boolean) {
    val colors = LocalBothyColors.current
    Column(
        modifier = Modifier.width(296.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ContextWindowHeaderAndBar(breakdown = breakdown, isZh = isZh)
        ContextWindowBreakdownRows(breakdown = breakdown, isZh = isZh)
        BothyDivider()
        SessionUsagePopoverSection(breakdown = breakdown, isZh = isZh)
    }
}

@Composable
private fun ContextWindowHeaderAndBar(breakdown: ContextWindowBreakdown, isZh: Boolean) {
    val colors = LocalBothyColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = if (isZh) "上下文窗口" else "Context Window",
            style = MaterialTheme.typography.labelMedium,
            color = colors.muted,
        )
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val headline = breakdown.percentLabel?.let { pct -> if (isZh) "已用 $pct" else "$pct used" }
                ?: if (isZh) "已用 ${formatCompactTokens(breakdown.usedTokens)}" else "${formatCompactTokens(breakdown.usedTokens)} used"
            val rightMeta = breakdown.windowTokens?.let { win ->
                "${formatCompactTokens(breakdown.usedTokens)} / ${formatCompactTokens(win)} tokens"
            } ?: "${formatCompactTokens(breakdown.usedTokens)} tokens"
            Text(
                text = headline,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = colors.text,
            )
            Spacer(modifier = Modifier.weight(1f))
            Text(
                text = rightMeta,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp),
                color = colors.muted,
            )
        }
        SegmentedContextBar(
            usedFraction = breakdown.usedFraction,
            cachedFraction = breakdown.cachedFraction,
            accentColor = contextRingColor(breakdown.usedFraction),
        )
    }
}

@Composable
private fun SegmentedContextBar(
    usedFraction: Float,
    cachedFraction: Float,
    accentColor: Color,
) {
    val colors = LocalBothyColors.current
    val activeFrac = (usedFraction - cachedFraction).coerceAtLeast(0f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(99.dp))
            .background(colors.panel),
    ) {
        Row(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
            if (cachedFraction > 0.002f) {
                Box(modifier = Modifier.fillMaxHeight().weight(cachedFraction).background(colors.accent.copy(alpha = 0.85f)))
            }
            if (activeFrac > 0.002f) {
                Box(modifier = Modifier.fillMaxHeight().weight(activeFrac).background(accentColor.copy(alpha = 0.72f)))
            }
            val freeFrac = (1f - usedFraction).coerceAtLeast(0f)
            if (freeFrac > 0.002f) {
                Spacer(modifier = Modifier.weight(freeFrac))
            }
        }
    }
}

@Composable
private fun ContextWindowBreakdownRows(breakdown: ContextWindowBreakdown, isZh: Boolean) {
    val colors = LocalBothyColors.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (breakdown.cachedTokens > 0L) {
            BreakdownMetricRow(
                dotColor = colors.accent,
                hollowDot = false,
                label = if (isZh) "缓存前缀" else "Cached prefix",
                value = formatCompactTokens(breakdown.cachedTokens),
            )
        }
        BreakdownMetricRow(
            dotColor = colors.muted,
            hollowDot = false,
            label = if (isZh) "当前对话与工具" else "Conversation & tools",
            value = formatCompactTokens(breakdown.activeInputTokens),
        )
        BreakdownMetricRow(
            dotColor = colors.tertiary,
            hollowDot = true,
            label = if (isZh) "可用空间" else "Free",
            value = breakdown.freeTokens?.let(::formatCompactTokens) ?: "—",
        )
    }
}

@Composable
private fun BreakdownMetricRow(dotColor: Color, hollowDot: Boolean, label: String, value: String) {
    val colors = LocalBothyColors.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (hollowDot) {
            Surface(
                modifier = Modifier.size(8.dp),
                shape = CircleShape,
                color = Color.Transparent,
                border = BorderStroke(1.3.dp, dotColor),
            ) {}
        } else {
            Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
            color = colors.text,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp),
            color = colors.text,
        )
    }
}

@Composable
private fun SessionUsagePopoverSection(breakdown: ContextWindowBreakdown, isZh: Boolean) {
    val colors = LocalBothyColors.current
    val modelTitle = breakdown.modelName.ifBlank { if (isZh) "当前模型" else "Active model" }
    val reqSummary = if (isZh) {
        "${breakdown.requestCount} 次请求 · 输入 ${formatCompactTokens(breakdown.totalInputTokens.toLong())} · 输出 ${formatCompactTokens(breakdown.totalOutputTokens.toLong())}"
    } else {
        "${breakdown.requestCount} reqs · in ${formatCompactTokens(breakdown.totalInputTokens.toLong())} · out ${formatCompactTokens(breakdown.totalOutputTokens.toLong())}"
    }
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Text(text = if (isZh) "本会话用量" else "Usage", style = MaterialTheme.typography.labelMedium, color = colors.muted)
        Column {
            Text(text = modelTitle, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium), color = colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(text = reqSummary, style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp), color = colors.muted)
        }
        breakdown.cacheHitRate?.let { hit -> SessionCacheHitRow(hit = hit, isZh = isZh) }
    }
}

@Composable
private fun SessionCacheHitRow(hit: Float, isZh: Boolean) {
    val colors = LocalBothyColors.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(text = if (isZh) "缓存命中率" else "Cache hit rate", style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp), color = colors.muted, modifier = Modifier.weight(1f))
        Text(text = "${(hit * 100f).roundToInt()}%", style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp), color = colors.text)
        Spacer(modifier = Modifier.width(8.dp))
        MiniCircularProgressRing(fraction = hit, arcColor = colors.success, trackColor = colors.border, size = 15.dp, strokeWidth = 2.dp)
    }
}

@Composable
private fun MiniCircularProgressRing(
    fraction: Float,
    arcColor: Color,
    trackColor: Color,
    size: Dp,
    strokeWidth: Dp,
) {
    val clamped = fraction.coerceIn(0f, 1f)
    Canvas(modifier = Modifier.size(size)) {
        val stroke = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
        drawArc(color = trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, style = stroke)
        if (clamped > 0f) {
            drawArc(
                color = arcColor,
                startAngle = -90f,
                sweepAngle = (clamped * 360f).coerceAtLeast(12f),
                useCenter = false,
                style = stroke,
            )
        }
    }
}

@Composable
private fun contextRingColor(fraction: Float): Color {
    val colors = LocalBothyColors.current
    return when {
        fraction >= 0.88f -> colors.danger
        fraction >= 0.70f -> colors.warning
        else -> colors.text
    }
}
