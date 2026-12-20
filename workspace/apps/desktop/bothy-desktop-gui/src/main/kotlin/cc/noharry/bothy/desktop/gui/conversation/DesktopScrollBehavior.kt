package cc.noharry.bothy.desktop.gui.conversation

/** Distance threshold (in pixels) within which the transcript is considered anchored at bottom. */
const val STICKY_BOTTOM_THRESHOLD_PX: Int = 24

/**
 * Explicit sticky-bottom state machine for the desktop conversation transcript.
 *
 * Guarantees the viewport never fights upward trackpad/wheel/scrollbar navigation while still
 * staying smoothly anchored to incoming streaming output when pinned.
 */
data class DesktopScrollState(
    val isPinnedToBottom: Boolean = true,
    val hasNewOutputWhileUnpinned: Boolean = false,
    val lastDistanceFromBottomPx: Int = 0,
    val lastWheelMovedUp: Boolean = false,
) {
    /** True when incoming streaming deltas should anchor the list directly to the bottom. */
    val shouldAutoScrollOnStream: Boolean get() = isPinnedToBottom

    /**
     * Handles a desktop mouse-wheel or trackpad scroll event (`PointerEventType.Scroll`).
     * Negative [scrollDeltaY] indicates scrolling upward (toward older messages); positive moves downward.
     */
    fun onWheelScroll(
        scrollDeltaY: Float,
        distanceFromBottomPx: Int,
        canScrollBackward: Boolean,
    ): DesktopScrollState {
        val safeDist = distanceFromBottomPx.coerceAtLeast(0)
        if (scrollDeltaY < 0f && (canScrollBackward || safeDist > STICKY_BOTTOM_THRESHOLD_PX)) {
            return copy(
                isPinnedToBottom = false,
                lastDistanceFromBottomPx = safeDist,
                lastWheelMovedUp = true,
            )
        }
        if (scrollDeltaY > 0f && safeDist <= STICKY_BOTTOM_THRESHOLD_PX) {
            return copy(
                isPinnedToBottom = true,
                hasNewOutputWhileUnpinned = false,
                lastDistanceFromBottomPx = safeDist,
                lastWheelMovedUp = false,
            )
        }
        if (safeDist > STICKY_BOTTOM_THRESHOLD_PX) {
            return copy(
                isPinnedToBottom = false,
                lastDistanceFromBottomPx = safeDist,
                lastWheelMovedUp = scrollDeltaY < 0f,
            )
        }
        return copy(lastDistanceFromBottomPx = safeDist, lastWheelMovedUp = false)
    }

    /**
     * Reconciles layout viewport distance updates (covering trackpad momentum, scrollbar dragging,
     * and keyboard scrolling) without falsely unpinning on streaming height growth.
     */
    fun onLayoutScrollSample(
        distanceFromBottomPx: Int,
        isUserScrolling: Boolean,
        isProgrammaticScroll: Boolean,
    ): DesktopScrollState {
        val safeDist = distanceFromBottomPx.coerceAtLeast(0)
        if (isProgrammaticScroll) {
            return copy(lastDistanceFromBottomPx = safeDist, lastWheelMovedUp = false)
        }
        if (safeDist > STICKY_BOTTOM_THRESHOLD_PX) {
            val movedAwayFromBottom = safeDist > lastDistanceFromBottomPx
            val nextPinned = if (isUserScrolling || (lastWheelMovedUp && movedAwayFromBottom)) {
                false
            } else {
                isPinnedToBottom
            }
            return copy(isPinnedToBottom = nextPinned, lastDistanceFromBottomPx = safeDist)
        }
        val movedTowardBottom = safeDist < lastDistanceFromBottomPx
        val canRepinAtBottom = !isPinnedToBottom && (movedTowardBottom || (!isUserScrolling && !lastWheelMovedUp))
        return if (canRepinAtBottom) {
            copy(
                isPinnedToBottom = true,
                hasNewOutputWhileUnpinned = false,
                lastDistanceFromBottomPx = safeDist,
                lastWheelMovedUp = false,
            )
        } else {
            copy(
                lastDistanceFromBottomPx = safeDist,
                lastWheelMovedUp = if (!isUserScrolling && safeDist == 0) false else lastWheelMovedUp,
            )
        }
    }

    /** Records an incoming streaming/transcript update while keeping unpinned users strictly in place. */
    fun onStreamUpdate(isRunning: Boolean): DesktopScrollState =
        if (isPinnedToBottom) {
            copy(hasNewOutputWhileUnpinned = false)
        } else {
            copy(hasNewOutputWhileUnpinned = hasNewOutputWhileUnpinned || isRunning)
        }

    /** Re-pins cleanly when the user sends a message. */
    fun onUserSentMessage(): DesktopScrollState = DesktopScrollState(isPinnedToBottom = true)

    /** Re-pins cleanly when switching threads or reconnecting. */
    fun onThreadReset(): DesktopScrollState = DesktopScrollState(isPinnedToBottom = true)

    /** Re-pins cleanly when clicking the floating jump-to-bottom pill. */
    fun onJumpToBottom(): DesktopScrollState = DesktopScrollState(isPinnedToBottom = true)
}

/** Computes exact pixel distance from the bottom edge of the last item to the content viewport bottom. */
fun computeDistanceFromBottomPx(
    totalItemsCount: Int,
    lastVisibleIndex: Int?,
    lastVisibleBottomPx: Int,
    viewportEndOffsetPx: Int,
    afterContentPaddingPx: Int = 0,
): Int {
    if (totalItemsCount <= 0 || lastVisibleIndex == null) return 0
    if (lastVisibleIndex < totalItemsCount - 1) return Int.MAX_VALUE
    val effectiveEndPx = (viewportEndOffsetPx - afterContentPaddingPx.coerceAtLeast(0)).coerceAtLeast(0)
    return (lastVisibleBottomPx - effectiveEndPx).coerceAtLeast(0)
}

/**
 * Resolves the updated index of a previously visible transcript item after `loadOlder()` prepends
 * earlier items, preserving exact visual scroll position.
 */
fun findAnchorIndexAfterPrepend(
    anchorKey: Any?,
    updatedKeys: List<Any>,
    fallbackIndex: Int,
): Int {
    if (anchorKey != null) {
        val exact = updatedKeys.indexOf(anchorKey)
        if (exact >= 0) return exact
    }
    return fallbackIndex.coerceIn(0, (updatedKeys.size - 1).coerceAtLeast(0))
}
