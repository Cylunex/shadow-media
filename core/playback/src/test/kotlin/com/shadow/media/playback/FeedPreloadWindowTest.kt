package com.shadow.media.playback

import com.shadow.media.model.FeedPreloadTarget
import org.junit.Assert.*
import org.junit.Test

class FeedPreloadWindowTest {
    private val ready = FeedPreloadWindow(current = 10, settled = true, enabled = true, nextItemId = "next")

    @Test fun dragAndHandoffPreserveThePreparedEntryWithoutStartingANewPreload() {
        assertTrue(ready.accepts(11, "next"))
        assertEquals(FeedPreloadTarget.NEXT_THREE_SECONDS, ready.target(11))
        val drag = ready.copy(settled = false)
        assertTrue(drag.keeps(11, "next"))
        assertTrue(drag.keeps(9, "previous"))
        assertFalse(drag.accepts(11, "next"))
        assertEquals(FeedPreloadTarget.TRACKS, drag.target(11))

        val handoff = drag.copy(current = 11, nextItemId = "later")
        assertTrue(handoff.keeps(11, "next"))
        assertFalse(handoff.keeps(9, "previous"))
        assertFalse(handoff.accepts(12, "later"))
        assertEquals(FeedPreloadTarget.TRACKS, handoff.target(11))
        assertEquals(FeedPreloadTarget.TRACKS, handoff.copy(settled = true).target(11))
    }

    @Test fun replacementResumeAndRapidScrollDropOldResults() {
        for (window in listOf(ready.copy(nextItemId = "changed"), ready.copy(nextItemId = null), ready.copy(current = 14))) {
            assertFalse(window.keeps(11, "next"))
            assertFalse(window.accepts(11, "next"))
        }
        assertFalse(ready.accepts(10, "next"))
        assertFalse(ready.accepts(12, "next"))
    }

    @Test fun meteredOrBackgroundKeepsOnlyThePlayingItem() {
        val disabled = ready.copy(enabled = false)
        assertTrue(disabled.keeps(10, "playing"))
        assertFalse(disabled.keeps(9, "previous"))
        assertFalse(disabled.keeps(11, "next"))
        assertFalse(disabled.accepts(11, "next"))
        for (index in 9..11) assertEquals(FeedPreloadTarget.NONE, disabled.target(index))
    }
}
