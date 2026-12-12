package com.shadow.media.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import com.shadow.media.model.PlaybackEvent
import com.shadow.media.model.PlayMethod
import com.shadow.media.network.PlaybackReport

@OptIn(ExperimentalCoroutinesApi::class)
class OrderedPlaybackReporterTest {
    private fun report(event: PlaybackEvent) = PlaybackReport("item", "source", "session", 100, false, true, event, PlayMethod.DIRECT_PLAY)
    @Test fun `slow start cannot be overtaken and close drains through stop`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val received = mutableListOf<PlaybackEvent>()
        val reporter = OrderedPlaybackReporter(this) {
            if (it.event == PlaybackEvent.STARTED) gate.await()
            received += it.event
        }
        reporter.submit(report(PlaybackEvent.STARTED))
        reporter.submit(report(PlaybackEvent.PAUSE))
        reporter.submit(report(PlaybackEvent.STOPPED))
        reporter.close()
        runCurrent()
        assertTrue(received.isEmpty())
        assertFalse(reporter.completion.isCompleted)
        gate.complete(Unit); reporter.completion.join()
        assertEquals(listOf(PlaybackEvent.STARTED, PlaybackEvent.PAUSE, PlaybackEvent.STOPPED), received)
    }
    @Test fun `outbox exception does not prevent subsequent stop`() = runTest {
        val received = mutableListOf<PlaybackEvent>()
        val reporter = OrderedPlaybackReporter(this) {
            if (it.event == PlaybackEvent.TIME_UPDATE) throw java.io.IOException("test disk failure")
            received += it.event
        }
        reporter.submit(report(PlaybackEvent.TIME_UPDATE)); reporter.submit(report(PlaybackEvent.STOPPED)); reporter.close()
        reporter.completion.join()
        assertEquals(listOf(PlaybackEvent.STOPPED), received)
    }

    @Test fun `seek burst keeps the in-flight and latest pending positions on each side of pause`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val received = mutableListOf<PlaybackReport>()
        val reporter = OrderedPlaybackReporter(this) {
            gate.await()
            received += it
        }
        val update = report(PlaybackEvent.TIME_UPDATE)
        val pause = report(PlaybackEvent.PAUSE).copy(isPaused = true, positionTicks = 1_100L)
        val stop = report(PlaybackEvent.STOPPED).copy(isPaused = true, positionTicks = 15L)
        reporter.submit(update)
        runCurrent()
        repeat(1_000) { reporter.submit(update.copy(positionTicks = 101L + it)) }
        reporter.submit(pause)
        reporter.submit(update.copy(isPaused = true, positionTicks = 900L))
        reporter.submit(update.copy(isPaused = true, positionTicks = 15L))
        reporter.submit(stop)
        reporter.close()
        gate.complete(Unit)
        reporter.completion.join()
        assertEquals(listOf(update, update.copy(positionTicks = 1_100L), pause,
            update.copy(isPaused = true, positionTicks = 15L), stop), received)
    }

    @Test fun `session and media source changes keep their own pending positions`() = runTest {
        val received = mutableListOf<PlaybackReport>()
        val reporter = OrderedPlaybackReporter(this) { received += it }
        val update = report(PlaybackEvent.TIME_UPDATE)
        val changes = listOf(update, update.copy(playSessionId = "new"), update,
            update.copy(mediaSourceId = "second"), update, update.copy(itemId = "next"),
            update, update.copy(playMethod = PlayMethod.TRANSCODE), update, update.copy(isPaused = true))
        changes.forEach(reporter::submit)
        reporter.close()
        reporter.completion.join()
        assertEquals(changes, received)
    }
}
