package com.shadow.media.playback

import org.junit.Assert.*
import org.junit.Test

class PlaybackAttemptClockTest {
    @Test fun seekGrantsAFreshTimeoutEvenWhenBufferingNeverFinishes() {
        val budget = VideoProgressBudget(startupMs = 15_000, stallMs = 20_000)
        assertFalse(budget.sample(0, 0, true, true))
        assertFalse(budget.sample(19_000, 0, true, true))
        budget.reset()
        assertFalse(budget.sample(20_000, 42_000, true, true))
        assertFalse(budget.sample(39_999, 42_000, true, true))
        assertTrue(budget.sample(40_000, 42_000, true, true))
        assertFalse(budget.sample(41_000, 42_000, true, true))
        budget.reset()
        assertFalse(budget.sample(42_000, 0, true, false))
        assertTrue(budget.sample(57_000, 0, true, false))
    }

    @Test fun startupFreezesAcrossTwoMinutesOfPauseAndFiresOnlyOnce() {
        val budget = VideoProgressBudget(15_000, 20_000)
        assertFalse(budget.sample(0, 0, true, false))
        assertFalse(budget.sample(4000, 0, false, false))
        assertFalse(budget.sample(124_000, 0, true, false))
        assertFalse(budget.sample(134_999, 0, true, false))
        assertTrue(budget.sample(135_000, 0, true, false))
        assertFalse(budget.sample(160_000, 0, true, false))
    }

    @Test fun slowPlaybackAndBackwardMotionResetTheStallBudget() {
        val budget = VideoProgressBudget(15_000, 20_000)
        assertFalse(budget.sample(0, 100, true, true))
        assertFalse(budget.sample(19_999, 100, true, true))
        assertFalse(budget.sample(20_000, 101, true, true))
        assertFalse(budget.sample(30_000, 0, true, true))
        assertFalse(budget.sample(49_999, 0, true, true))
        assertTrue(budget.sample(50_000, 0, true, true))
    }
    @Test fun startupSeekAndPauseDoNotCountAsPlaybackStalls() {
        var time = 0L
        val attempt = PlaybackAttemptClock({ time }, true)
        attempt.buffering(true)
        time = 4000
        attempt.active(false)
        time += 120_000
        attempt.active(true)
        attempt.buffering(false)
        assertTrue(attempt.frame())
        assertEquals(4000L, attempt.firstFrameMs)
        attempt.seek()
        attempt.buffering(true)
        time += 2000
        attempt.buffering(false)
        repeat(2) {
            attempt.buffering(true)
            time += 500
            attempt.active(false)
            time += 50_000
            attempt.active(true)
            time += 250
            attempt.buffering(false)
        }
        assertEquals(2, attempt.bufferingCount)
        assertEquals(1500L, attempt.bufferingDurationMs)
        assertTrue(attempt.finish())
        assertFalse(attempt.finish())
        assertFalse(attempt.frame())
    }

    @Test fun fallbackHasItsOwnClockAndCannotReceiveTheFirstPlayersLateFrame() {
        var time = 5L
        val a = PlaybackAttemptClock({ time }, true)
        time = 2100
        assertTrue(a.finish())
        val b = PlaybackAttemptClock({ time }, true)
        time = 2400
        assertFalse(a.frame())
        assertNull(a.firstFrameMs)
        assertTrue(b.frame())
        assertEquals(300L, b.firstFrameMs)
        assertEquals(0, b.bufferingCount)
    }
}
