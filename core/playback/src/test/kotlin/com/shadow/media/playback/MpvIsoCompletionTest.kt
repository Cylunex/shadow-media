package com.shadow.media.playback

import org.junit.Assert.*
import org.junit.Test

class MpvIsoCompletionTest {
    private val playing = MpvIsoPlaybackState(positionMs = 99_000, durationMs = 100_000, playbackStarted = true, isPlaying = true)

    @Test fun naturalEndStopsAndOnlyAdvancesAnActiveTitle() {
        val ended = playing.atEof(playing = true, foreground = true)
        assertTrue(ended.ended)
        assertFalse(ended.isPlaying)
        assertFalse(ended.isBuffering)
        assertTrue(playing.copy(durationMs = 0).atEof(true, true).ended)
        assertFalse(playing.atEof(false, true).ended)
        assertFalse(playing.atEof(true, false).ended)
    }

    @Test fun loadFailuresAndTruncatedDiscsCannotSkipAnEpisode() {
        assertFalse(playing.copy(playbackStarted = false).atEof(true, true).ended)
        assertFalse(playing.copy(error = "network").atEof(true, true).ended)
        assertFalse(playing.copy(positionMs = 20_000).atEof(true, true).ended)
    }
}
