package cc.noharry.bothy.desktop.gui.shell

import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import cc.noharry.bothy.ui.design.BothyColors
import cc.noharry.bothy.ui.design.LocalBothyColors
import java.awt.Cursor

internal const val LEFT_SIDEBAR_DEFAULT_DP: Float = 236f
internal const val LEFT_SIDEBAR_MIN_DP: Float = 210f
internal const val LEFT_SIDEBAR_MAX_DP: Float = 380f

internal const val RIGHT_INSPECTOR_DEFAULT_DP: Float = 360f
internal const val RIGHT_INSPECTOR_MIN_DP: Float = 280f
internal const val RIGHT_INSPECTOR_MAX_DP: Float = 620f

internal const val CENTER_MIN_DP: Float = 460f
internal const val SPLIT_DIVIDER_HIT_WIDTH_DP: Float = 4f

/** User-controlled visibility and preferred widths for the 3-column desktop workbench shell. */
data class SplitLayoutState(
    val leftWidthDp: Float = LEFT_SIDEBAR_DEFAULT_DP,
    val rightWidthDp: Float = RIGHT_INSPECTOR_DEFAULT_DP,
    val leftOpen: Boolean = true,
    val rightOpen: Boolean = false,
)

/** Viewport-resolved column widths guaranteeing center keeps at least [CENTER_MIN_DP] when possible. */
data class ResolvedSplitWidths(
    val showLeft: Boolean,
    val leftWidthDp: Float,
    val showRight: Boolean,
    val rightWidthDp: Float,
    val centerWidthDp: Float,
)

/** Clamps a requested left sidebar width to `210..380.dp` while preserving [CENTER_MIN_DP]. */
fun clampLeftSidebarWidth(
    requestedDp: Float,
    totalWidthDp: Float,
    rightWidthDp: Float,
    rightOpen: Boolean,
): Float {
    val reservedRight = if (rightOpen) rightWidthDp + SPLIT_DIVIDER_HIT_WIDTH_DP else 0f
    val maxForViewport = (totalWidthDp - CENTER_MIN_DP - SPLIT_DIVIDER_HIT_WIDTH_DP - reservedRight)
        .coerceAtLeast(LEFT_SIDEBAR_MIN_DP)
    val upperBound = minOf(LEFT_SIDEBAR_MAX_DP, maxForViewport)
    return requestedDp.coerceIn(LEFT_SIDEBAR_MIN_DP, upperBound)
}

/** Clamps a requested right inspector width to `280..620.dp` while preserving [CENTER_MIN_DP]. */
fun clampRightInspectorWidth(
    requestedDp: Float,
    totalWidthDp: Float,
    leftWidthDp: Float,
    leftOpen: Boolean,
): Float {
    val reservedLeft = if (leftOpen) leftWidthDp + SPLIT_DIVIDER_HIT_WIDTH_DP else 0f
    val maxForViewport = (totalWidthDp - CENTER_MIN_DP - SPLIT_DIVIDER_HIT_WIDTH_DP - reservedLeft)
        .coerceAtLeast(RIGHT_INSPECTOR_MIN_DP)
    val upperBound = minOf(RIGHT_INSPECTOR_MAX_DP, maxForViewport)
    return requestedDp.coerceIn(RIGHT_INSPECTOR_MIN_DP, upperBound)
}

/** Resolves effective side-panel visibility and widths for a viewport of [totalWidthDp]. */
fun resolveSplitWidths(state: SplitLayoutState, totalWidthDp: Float): ResolvedSplitWidths {
    val preferredLeft = state.leftWidthDp.coerceIn(LEFT_SIDEBAR_MIN_DP, LEFT_SIDEBAR_MAX_DP)
    val preferredRight = state.rightWidthDp.coerceIn(RIGHT_INSPECTOR_MIN_DP, RIGHT_INSPECTOR_MAX_DP)
    if (state.leftOpen && state.rightOpen) {
        return resolveBothOpen(preferredLeft, preferredRight, totalWidthDp)
    }
    if (state.leftOpen) {
        return resolveSingleSideOpen(isLeft = true, preferredDp = preferredLeft, totalWidthDp = totalWidthDp)
    }
    if (state.rightOpen) {
        return resolveSingleSideOpen(isLeft = false, preferredDp = preferredRight, totalWidthDp = totalWidthDp)
    }
    return ResolvedSplitWidths(false, 0f, false, 0f, totalWidthDp.coerceAtLeast(0f))
}

private fun resolveBothOpen(
    preferredLeft: Float,
    preferredRight: Float,
    totalWidthDp: Float,
): ResolvedSplitWidths {
    val bothDividers = SPLIT_DIVIDER_HIT_WIDTH_DP * 2f
    val budget = totalWidthDp - CENTER_MIN_DP - bothDividers
    if (budget < LEFT_SIDEBAR_MIN_DP + RIGHT_INSPECTOR_MIN_DP) {
        return resolveSingleSideOpen(isLeft = false, preferredDp = preferredRight, totalWidthDp = totalWidthDp)
    }
    val overflow = (preferredLeft + preferredRight) - budget
    if (overflow <= 0f) {
        val center = totalWidthDp - preferredLeft - preferredRight - bothDividers
        return ResolvedSplitWidths(true, preferredLeft, true, preferredRight, center)
    }
    val rightShrink = minOf(overflow, preferredRight - RIGHT_INSPECTOR_MIN_DP)
    val leftShrink = minOf(overflow - rightShrink, preferredLeft - LEFT_SIDEBAR_MIN_DP)
    val finalLeft = preferredLeft - leftShrink
    val finalRight = preferredRight - rightShrink
    val center = (totalWidthDp - finalLeft - finalRight - bothDividers).coerceAtLeast(CENTER_MIN_DP)
    return ResolvedSplitWidths(true, finalLeft, true, finalRight, center)
}

private fun resolveSingleSideOpen(
    isLeft: Boolean,
    preferredDp: Float,
    totalWidthDp: Float,
): ResolvedSplitWidths {
    val minSide = if (isLeft) LEFT_SIDEBAR_MIN_DP else RIGHT_INSPECTOR_MIN_DP
    val budget = totalWidthDp - CENTER_MIN_DP - SPLIT_DIVIDER_HIT_WIDTH_DP
    if (budget < minSide) {
        return ResolvedSplitWidths(false, 0f, false, 0f, totalWidthDp.coerceAtLeast(0f))
    }
    val resolvedSide = minOf(preferredDp, budget).coerceAtLeast(minSide)
    val center = (totalWidthDp - resolvedSide - SPLIT_DIVIDER_HIT_WIDTH_DP).coerceAtLeast(CENTER_MIN_DP)
    return if (isLeft) {
        ResolvedSplitWidths(true, resolvedSide, false, 0f, center)
    } else {
        ResolvedSplitWidths(false, 0f, true, resolvedSide, center)
    }
}

/**
 * DSH / Codex-style 3-column resizable desktop shell frame:
 * collapsible left sidebar, fluid center pane (keyed so draft state survives side-panel toggles),
 * and collapsible right inspector with smooth 4.dp horizontal drag handles.
 */
@Composable
fun DesktopSplitLayout(
    layoutState: SplitLayoutState,
    onLeftWidthChange: (Float) -> Unit,
    onRightWidthChange: (Float) -> Unit,
    leftPane: @Composable () -> Unit,
    centerPane: @Composable () -> Unit,
    rightPane: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val totalWidthDp = maxWidth.value
        val resolved = remember(layoutState, totalWidthDp) { resolveSplitWidths(layoutState, totalWidthDp) }
        Row(modifier = Modifier.fillMaxSize()) {
            if (resolved.showLeft) {
                key("desktop-left-sidebar") {
                    Box(modifier = Modifier.width(resolved.leftWidthDp.dp).fillMaxHeight()) { leftPane() }
                    SplitDragHandle(
                        currentWidthDp = resolved.leftWidthDp,
                        invertDelta = false,
                        onWidthChange = { requested ->
                            onLeftWidthChange(
                                clampLeftSidebarWidth(requested, totalWidthDp, resolved.rightWidthDp, resolved.showRight),
                            )
                        },
                        onResetWidth = { onLeftWidthChange(LEFT_SIDEBAR_DEFAULT_DP) },
                    )
                }
            }
            key("desktop-center-conversation") {
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) { centerPane() }
            }
            if (resolved.showRight) {
                key("desktop-right-inspector") {
                    SplitDragHandle(
                        currentWidthDp = resolved.rightWidthDp,
                        invertDelta = true,
                        onWidthChange = { requested ->
                            onRightWidthChange(
                                clampRightInspectorWidth(requested, totalWidthDp, resolved.leftWidthDp, resolved.showLeft),
                            )
                        },
                        onResetWidth = { onRightWidthChange(RIGHT_INSPECTOR_DEFAULT_DP) },
                    )
                    Box(modifier = Modifier.width(resolved.rightWidthDp.dp).fillMaxHeight()) { rightPane() }
                }
            }
        }
    }
}

/** Thin macOS-style scrollbar styling shared across desktop workbench scrollable panels. */
internal fun desktopScrollbarStyle(colors: BothyColors): ScrollbarStyle = ScrollbarStyle(
    minimalHeight = 28.dp,
    thickness = 6.dp,
    shape = RoundedCornerShape(3.dp),
    hoverDurationMillis = 180,
    unhoverColor = colors.muted.copy(alpha = 0.24f),
    hoverColor = colors.muted.copy(alpha = 0.54f),
)

@Composable
private fun SplitDragHandle(
    currentWidthDp: Float,
    invertDelta: Boolean,
    onWidthChange: (Float) -> Unit,
    onResetWidth: () -> Unit,
) {
    val colors = LocalBothyColors.current
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    val resizeIcon = remember { PointerIcon(Cursor.getPredefinedCursor(Cursor.E_RESIZE_CURSOR)) }

    Box(
        modifier = Modifier
            .width(SPLIT_DIVIDER_HIT_WIDTH_DP.dp)
            .fillMaxHeight()
            .hoverable(interactionSource)
            .pointerHoverIcon(resizeIcon)
            .splitDragModifier(
                currentWidthDp = currentWidthDp,
                invertDelta = invertDelta,
                onDraggingChange = { dragging = it },
                onWidthChange = onWidthChange,
                onResetWidth = onResetWidth,
            ),
        contentAlignment = Alignment.Center,
    ) {
        val active = dragging || hovered
        Box(
            modifier = Modifier
                .width(if (active) 2.dp else 1.dp)
                .fillMaxHeight()
                .background(if (active) colors.accent.copy(alpha = 0.7f) else colors.borderSubtle),
        )
    }
}

@Composable
private fun Modifier.splitDragModifier(
    currentWidthDp: Float,
    invertDelta: Boolean,
    onDraggingChange: (Boolean) -> Unit,
    onWidthChange: (Float) -> Unit,
    onResetWidth: () -> Unit,
): Modifier {
    val density = LocalDensity.current.density
    val latestWidth by rememberUpdatedState(currentWidthDp)
    val latestOnWidthChange by rememberUpdatedState(onWidthChange)
    val latestOnReset by rememberUpdatedState(onResetWidth)
    return this
        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { latestOnReset() }) }
        .pointerInput(density, invertDelta) {
            var originWidthDp = 0f
            var cumulativePx = 0f
            detectHorizontalDragGestures(
                onDragStart = {
                    onDraggingChange(true)
                    originWidthDp = latestWidth
                    cumulativePx = 0f
                },
                onDragEnd = { onDraggingChange(false) },
                onDragCancel = { onDraggingChange(false) },
                onHorizontalDrag = { change, dragAmount ->
                    change.consume()
                    cumulativePx += dragAmount
                    val deltaDp = (cumulativePx / density) * if (invertDelta) -1f else 1f
                    latestOnWidthChange(originWidthDp + deltaDp)
                },
            )
        }
}
