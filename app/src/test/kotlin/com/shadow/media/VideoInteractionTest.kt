package com.shadow.media

import com.shadow.media.model.PlayMethod
import com.shadow.media.model.PlaybackCandidate
import com.shadow.media.model.PlaybackPlan
import org.junit.Assert.*
import org.junit.Test

class VideoInteractionTest {
    private val first = Any()
    private val second = Any()

    @Test fun replacingThePipPlayerIgnoresOldReleaseAndLatePlayOrPause() {
        val pip = PictureInPicturePlayback()
        pip.attach(first, true)
        pip.attach(second, false)
        pip.update(first, true)
        assertFalse(pip.playing)
        pip.update(second, true)
        assertFalse(pip.release(first))
        pip.update(first, false)
        assertTrue(pip.playing)
        assertTrue(pip.release(second))
        pip.update(second, true)
        assertFalse(pip.playing)
    }

    @Test fun pipPublishesOnlyCurrentPlayerBoundsAndStateChanges() {
        var updates = 0
        val pip = PictureInPicturePlayback { updates++ }
        val rect = androidx.compose.ui.unit.IntRect(3, 5, 203, 105)
        pip.attach(first, true)
        pip.updateBounds(first, rect)
        pip.updateBounds(first, rect)
        pip.update(first, true)
        assertEquals(2, updates)
        pip.attach(second, true)
        pip.updateBounds(first, rect)
        assertNull(pip.bounds)
        pip.update(second, false)
        assertEquals(4, updates)
    }

    @Test fun dragPreviewsOnlyCommitOnceAndNeverTransferToAnotherItem() {
        val drag = VideoSeekDrag()
        drag.begin(first, 5000L, 60000L)
        assertEquals(35000L, drag.preview(first, 60000L, .25f))
        assertNull(drag.finish(second, 60000L))
        assertNull(drag.finish(first, 60000L))
        drag.begin(second, 5000L, 60000L)
        assertEquals(60000L, drag.preview(second, 60000L, 1f))
        assertEquals(40000L, drag.finish(second, 40000L))
        assertNull(drag.finish(second, 40000L))
    }

    @Test fun cancellationAndUnknownDurationsInvalidateTheWholeDragEvenAfterRecovery() {
        val drag = VideoSeekDrag()
        drag.begin(first, 1000L, -1L)
        assertNull(drag.preview(first, 90000L, .5f))
        drag.begin(first, 1000L, 90000L)
        drag.preview(first, 90000L, .5f)
        assertNull(drag.preview(first, 0L, .25f))
        assertNull(drag.finish(first, 90000L))
        drag.begin(first, 1000L, 90000L)
        drag.preview(first, 90000L, .5f)
        assertNull(drag.finish(first, Long.MIN_VALUE))
        drag.begin(first, 1000L, 90000L)
        drag.preview(first, 90000L, .5f)
        drag.cancel()
        assertNull(drag.finish(first, 90000L))
    }

    @Test fun preloadingRequiresActualPlaybackWithoutForegroundLoadingAndIgnoresOldCallbacks() {
        val gate = FeedPlaybackGate()
        val plan = PlaybackPlan("item", "source", "session",
            listOf(PlaybackCandidate("https://example.com/movie", PlayMethod.DIRECT_PLAY, emptyMap())),
            "mp4", null, null, null, 100000000)
        gate.attach(first)
        assertFalse(gate.allows(plan))
        gate.update(first, plan, true, true, false, 50_001L, 6_000L)
        assertFalse(gate.allows(plan))
        gate.update(first, plan, true, true, false, 50_000L, 5_000L)
        assertTrue(gate.allows(plan))
        assertFalse(gate.allowsBytes(plan))
        gate.update(first, plan, true, true, false, 50_000L, 5_001L)
        assertTrue(gate.allowsBytes(plan))
        assertTrue(gate.allows(plan))
        val replacement = plan.copy()
        assertFalse(gate.allows(replacement))
        gate.update(first, plan, true, true, true, 50_000L, 6_000L)
        assertFalse(gate.allows(plan))
        gate.update(first, plan, true, false, false, 50_000L, 6_000L)
        assertFalse(gate.allows(plan))
        gate.attach(second)
        gate.update(second, replacement, false, true, false, 50_000L, 6_000L)
        assertFalse(gate.allows(replacement))
        gate.update(second, replacement, true, true, false, 50_000L, 6_000L)
        gate.release(first)
        gate.update(first, plan, true, true, false, 50_000L, 6_000L)
        assertTrue(gate.allows(replacement))
        gate.release(second)
        assertFalse(gate.allows(replacement))
    }

    @Test fun preloadWindowUsesActualPlaybackSpeedAndRequiresAKnownEnd() {
        assertEquals(50_000L, remainingPlaybackMs(120_000, 20_000, 2f))
        assertEquals(200_000L, remainingPlaybackMs(120_000, 20_000, .5f))
        assertNull(remainingPlaybackMs(-1, 2000, 1f))
        assertNull(remainingPlaybackMs(1000, 1000, 1f))
        assertNull(remainingPlaybackMs(1000, 0, 0f))
    }
}
