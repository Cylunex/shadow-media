package com.shadow.media

import com.shadow.media.model.MediaSegment
import com.shadow.media.model.SegmentSource
import com.shadow.media.model.SegmentType
import org.junit.Assert.*
import org.junit.Test

class SegmentSkipControlsTest {
    private val intro = MediaSegment("intro", "provider", "episode", SegmentType.INTRO, 0, 20_000, 1f, SegmentSource.USER)

    @Test fun zeroStartIsValidButOverlapsShortClipsAndUnknownEndsAreNot() {
        assertEquals(intro, skippableSegment(listOf(intro), 0, 60_000))
        assertEquals(intro, skippableSegment(listOf(intro), 19_999, 60_000))
        assertNull(skippableSegment(listOf(intro), 20_000, 60_000))
        assertNull(skippableSegment(listOf(intro), 0, -1))
        assertNull(skippableSegment(listOf(intro.copy(endMs = 999)), 0, 60_000))
        assertNull(skippableSegment(listOf(intro, intro.copy(id = "other", startMs = 12_000)), 0, 60_000))
    }

    @Test fun manualByDefaultAndTimedSkipCanBeUndoneExactlyOnce() {
        val session = SegmentSkipSession()
        assertNull(session.tick(intro, 1000, 8000))
        session.start(intro, 1000, 60_000, 8000)
        assertNull(session.tick(intro, 5999, 12_999))
        assertEquals(20_000L, session.tick(intro, 6000, 13_000))
        assertEquals(6000L, session.takeUndo())
        assertNull(session.takeUndo())
        assertFalse(session.canStart(intro, 1000, 60_000))
        assertEquals(20_000L, session.skip(intro, 8000))
        assertEquals(8000L, session.takeUndo())
    }

    @Test fun pauseRewindAndCancelNeverSeekAndCreditsRemainManual() {
        for (action in listOf("pause", "back", "cancel")) {
            val session = SegmentSkipSession()
            session.start(intro, 2000, 60_000, 0)
            if (action == "cancel") session.cancel()
            assertNull(session.tick(intro.takeUnless { action == "pause" }, if (action == "back") 500 else 3000, 5000))
            assertNull(session.takeUndo())
            assertNull(session.pending)
            assertFalse(session.canStart(intro, 3000, 60_000))
        }
        val session = SegmentSkipSession()
        assertFalse(session.canStart(intro.copy(type = SegmentType.CREDITS), 1000, 60_000))
        assertFalse(session.canStart(intro, 15_000, 60_000))
        assertFalse(session.canStart(intro, 1000, 20_000))
    }
}
