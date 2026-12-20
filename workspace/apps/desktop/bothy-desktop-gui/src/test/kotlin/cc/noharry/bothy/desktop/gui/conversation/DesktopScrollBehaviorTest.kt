package cc.noharry.bothy.desktop.gui.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopScrollBehaviorTest {
    @Test
    fun upwardWheelScrollImmediatelyUnpinsAndNeverSnapsDuringStreaming() {
        val initial = DesktopScrollState(isPinnedToBottom = true)
        val afterUpWheel = initial.onWheelScroll(
            scrollDeltaY = -1.5f,
            distanceFromBottomPx = 0,
            canScrollBackward = true,
        )
        assertFalse(afterUpWheel.isPinnedToBottom)
        assertFalse(afterUpWheel.shouldAutoScrollOnStream)

        // Small upward movement still within 24px must NOT immediately re-pin.
        val movingUpNearBottom = afterUpWheel.onLayoutScrollSample(
            distanceFromBottomPx = 12,
            isUserScrolling = true,
            isProgrammaticScroll = false,
        )
        assertFalse(movingUpNearBottom.isPinnedToBottom)

        // Streaming delta arrives while user is scrolled up: stays unpinned, flags unread output.
        val duringStream = movingUpNearBottom.onStreamUpdate(isRunning = true)
        assertFalse(duringStream.isPinnedToBottom)
        assertFalse(duringStream.shouldAutoScrollOnStream)
        assertTrue(duringStream.hasNewOutputWhileUnpinned)
    }

    @Test
    fun streamingHeightGrowthWhilePinnedDoesNotFalselyUnpin() {
        val pinned = DesktopScrollState(isPinnedToBottom = true)
        // New tokens increased bottom offset by 80px before programmatic anchor runs; user is NOT scrolling.
        val grew = pinned.onLayoutScrollSample(
            distanceFromBottomPx = 80,
            isUserScrolling = false,
            isProgrammaticScroll = false,
        )
        assertTrue(grew.isPinnedToBottom)
        assertTrue(grew.shouldAutoScrollOnStream)
    }

    @Test
    fun scrollbarDragAwayFromBottomUnpinsAndScrollingBackWithinThresholdRepins() {
        val pinned = DesktopScrollState(isPinnedToBottom = true)
        val draggedUp = pinned.onLayoutScrollSample(
            distanceFromBottomPx = 180,
            isUserScrolling = true,
            isProgrammaticScroll = false,
        )
        assertFalse(draggedUp.isPinnedToBottom)

        val stillFar = draggedUp.onLayoutScrollSample(
            distanceFromBottomPx = 40,
            isUserScrolling = true,
            isProgrammaticScroll = false,
        )
        assertFalse(stillFar.isPinnedToBottom)

        val reachedBottom = stillFar.onLayoutScrollSample(
            distanceFromBottomPx = STICKY_BOTTOM_THRESHOLD_PX,
            isUserScrolling = true,
            isProgrammaticScroll = false,
        )
        assertTrue(reachedBottom.isPinnedToBottom)
        assertFalse(reachedBottom.hasNewOutputWhileUnpinned)
    }

    @Test
    fun userSendThreadResetAndJumpToBottomAlwaysRepin() {
        val unpinned = DesktopScrollState(isPinnedToBottom = false, hasNewOutputWhileUnpinned = true)
        assertTrue(unpinned.onUserSentMessage().isPinnedToBottom)
        assertFalse(unpinned.onUserSentMessage().hasNewOutputWhileUnpinned)
        assertTrue(unpinned.onThreadReset().isPinnedToBottom)
        assertTrue(unpinned.onJumpToBottom().isPinnedToBottom)
    }

    @Test
    fun computeDistanceFromBottomPxAndPrependAnchorResolution() {
        assertEquals(0, computeDistanceFromBottomPx(0, null, 0, 600))
        assertEquals(Int.MAX_VALUE, computeDistanceFromBottomPx(10, 7, 500, 600))
        assertEquals(0, computeDistanceFromBottomPx(10, 9, 580, 600))
        assertEquals(45, computeDistanceFromBottomPx(10, 9, 645, 600))

        val keys = listOf<Any>("load_older", "item:1", "item:2", "item:10", "item:11")
        assertEquals(3, findAnchorIndexAfterPrepend("item:10", keys, fallbackIndex = 1))
        assertEquals(2, findAnchorIndexAfterPrepend("missing", keys, fallbackIndex = 2))
    }

    @Test
    fun computeDistanceFromBottomPxRespectsAfterContentPadding() {
        // viewportEndOffset = 600, afterContentPadding = 112 -> content bottom rests at 488.
        assertEquals(0, computeDistanceFromBottomPx(10, 9, 488, 600, afterContentPaddingPx = 112))
        assertEquals(0, computeDistanceFromBottomPx(2, 1, 200, 600, afterContentPaddingPx = 112))
        assertEquals(35, computeDistanceFromBottomPx(10, 9, 523, 600, afterContentPaddingPx = 112))
    }
}
