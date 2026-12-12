package com.shadow.media.playback

import com.shadow.media.model.PlayMethod
import com.shadow.media.model.PlaybackCandidate
import com.shadow.media.model.PlaybackEvent
import com.shadow.media.model.PlaybackPlan
import com.shadow.media.model.millisecondsToEmbyTicks
import com.shadow.media.network.PlaybackReport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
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

    private val plan = PlaybackPlan("item", "default", "session",
        listOf(PlaybackCandidate("https://example.com/disc", PlayMethod.DIRECT_STREAM, emptyMap(),
            isDiscImage = true, mediaSourceId = "disc")), "iso", null, null, null, null)

    @Test fun slowStartDrainsThroughEofAndIgnoresLateCallbacksOnDisposal() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val received = mutableListOf<PlaybackReport>()
        val reports = OrderedPlaybackReporter(this) {
            if (it.event == PlaybackEvent.STARTED) {
                started.complete(Unit)
                gate.await()
            }
            received += it
        }
        val iso = IsoPlaybackReporter(plan, reports)
        iso.report(PlaybackEvent.TIME_UPDATE, playing)
        iso.report(PlaybackEvent.STARTED, playing)
        started.await()
        iso.report(PlaybackEvent.STARTED, playing)
        iso.report(PlaybackEvent.PAUSE, playing.copy(isPlaying = false))
        iso.report(PlaybackEvent.UNPAUSE, playing)
        iso.report(PlaybackEvent.STOPPED, playing.copy(isSeekable = true))
        iso.report(PlaybackEvent.TIME_UPDATE, playing.copy(positionMs = 0))
        iso.report(PlaybackEvent.STOPPED, playing.copy(positionMs = 0))
        assertTrue(received.isEmpty())
        gate.complete(Unit)
        reports.completion.join()
        assertEquals(listOf(PlaybackEvent.STARTED, PlaybackEvent.PAUSE, PlaybackEvent.UNPAUSE,
            PlaybackEvent.STOPPED), received.map { it.event })
        assertEquals(listOf(false, true, false, true), received.map { it.isPaused })
        assertTrue(received.all { it.mediaSourceId == "disc" })
        assertTrue(received.last().canSeek)
        assertEquals(playing.positionMs.millisecondsToEmbyTicks(), received.last().positionTicks)
    }

    @Test fun disposalBeforeStartClosesTheQueueWithoutCreatingRemoteHistory() = runTest {
        val reports = OrderedPlaybackReporter(this) { fail("unexpected report") }
        val iso = IsoPlaybackReporter(plan, reports)
        iso.report(PlaybackEvent.PAUSE, playing)
        iso.report(PlaybackEvent.STOPPED, playing)
        iso.report(PlaybackEvent.STARTED, playing)
        reports.completion.join()
    }
}
