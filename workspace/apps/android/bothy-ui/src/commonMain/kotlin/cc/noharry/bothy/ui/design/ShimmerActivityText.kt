package cc.noharry.bothy.ui.design

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private const val SHIMMER_DURATION_MS = 1_450
private const val SHIMMER_SPAN_PX = 240f
private const val SHIMMER_TRAVEL_PX = 560f
private const val BREATHE_DURATION_MS = 850

/**
 * Frontier-agent (Codex / Antigravity / Claude Code) luminous sweeping text shimmer for live
 * thinking and tool execution labels — replaces distracting circular progress spinners.
 */
@Composable
fun ShimmerActivityText(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    baseColor: Color = LocalBothyColors.current.muted,
    highlightColor: Color = LocalBothyColors.current.text,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    val transition = rememberInfiniteTransition(label = "activity-shimmer")
    val offsetX by transition.animateFloat(
        initialValue = -SHIMMER_SPAN_PX,
        targetValue = SHIMMER_TRAVEL_PX,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = SHIMMER_DURATION_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "shimmer-x",
    )
    val brush = Brush.linearGradient(
        colors = listOf(
            baseColor.copy(alpha = 0.68f),
            highlightColor,
            baseColor.copy(alpha = 0.68f),
        ),
        start = Offset(offsetX, 0f),
        end = Offset(offsetX + SHIMMER_SPAN_PX, 0f),
    )
    Text(
        text = text,
        style = style.copy(brush = brush),
        maxLines = maxLines,
        overflow = overflow,
        modifier = modifier,
    )
}

/** Subtle breathing pulse dot for compact live-status indicators without spinning rings. */
@Composable
fun BreathingStatusDot(
    color: Color = LocalBothyColors.current.accent,
    size: Dp = 7.dp,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "status-breathe")
    val alpha by transition.animateFloat(
        initialValue = 0.30f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = BREATHE_DURATION_MS, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "dot-alpha",
    )
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha)),
    )
}
