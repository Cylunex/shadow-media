package com.shadow.media.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import com.shadow.media.model.PlaybackEvent
import com.shadow.media.network.PlaybackReport

/** Preserve event order, replacing only adjacent, unsent positions from the same playback. */
internal class OrderedPlaybackReporter(scope: CoroutineScope, send: suspend (PlaybackReport) -> Unit) {
    private class Pending(var report: PlaybackReport)

    private val events = Channel<Pending>(Channel.UNLIMITED)
    private var tail: Pending? = null
    val completion = scope.launch {
        for (event in events) {
            // Detach before sending. A seek during a slow write must queue a new position.
            val report = synchronized(this@OrderedPlaybackReporter) {
                if (tail === event) tail = null
                event.report
            }
            try { send(report) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Transport retries are retained by the persistent outbox. */ }
        }
    }

    @Synchronized
    fun submit(report: PlaybackReport) {
        val last = tail
        if (last != null && report.supersedes(last.report)) {
            last.report = report
            return
        }
        val event = Pending(report)
        tail = event
        check(events.trySend(event).isSuccess)
    }

    @Synchronized
    fun close() {
        tail = null
        events.close()
    }

    private fun PlaybackReport.supersedes(previous: PlaybackReport) =
        event == PlaybackEvent.TIME_UPDATE && previous.event == PlaybackEvent.TIME_UPDATE &&
            playSessionId == previous.playSessionId && itemId == previous.itemId &&
            mediaSourceId == previous.mediaSourceId && playMethod == previous.playMethod &&
            isPaused == previous.isPaused
}
