package com.shadow.media.playback

import android.os.SystemClock
import androidx.media3.common.Player
import com.shadow.media.model.ExternalMediaEntry
import java.security.MessageDigest
import java.util.UUID

/** Local diagnostics use opaque IDs only. Resolved addresses and headers never enter Room. */
internal class ExternalAttemptMetrics(
    entry: ExternalMediaEntry, private val sink: PlaybackTelemetrySink, private val index: Int,
    private val player: Player, private val queue: Boolean,
) : Player.Listener {
    private val source = when {
        entry.url.startsWith("shadow-cached:") -> "CACHE"
        queue -> "QUEUE"
        entry.sourceId.startsWith("mdc-tvbox:") -> "TVBOX"
        entry.sourceId.startsWith("mdc:") -> "MDC"
        else -> "EXTERNAL"
    }
    private fun opaque(input: String) = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        .take(16).joinToString("") { "%02x".format(it) }
    private val provider = opaque(entry.sourceId)
    private val media = opaque(entry.id)
    private var foreground = true
    private var id = UUID.randomUUID().toString()
    private var start = System.currentTimeMillis()
    private var clock = PlaybackAttemptClock(SystemClock::elapsedRealtime, queue)
    private var ready = false
    private var ended = false
    private var seeking = false

    private fun save(terminal: Boolean = false, code: String? = null) {
        if (clock.terminal) return
        if (terminal) clock.finish()
        sink.record(PlaybackTelemetrySnapshot(id, provider, media, null, source, null, index, start,
            clock.firstFrameMs, clock.bufferingCount, clock.bufferingDurationMs, code, null, ended, terminal))
    }

    fun foreground(value: Boolean) {
        foreground = value
        clock.active(value && !seeking && (player.playWhenReady || queue && clock.firstFrameMs == null))
    }
    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = foreground(foreground)
    override fun onRenderedFirstFrame() {
        if (clock.frame()) { save(); foreground(foreground) }
    }
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK) return
        if (ended) restart()
        if (clock.firstFrameMs == null) return
        clock.seek()
        seeking = player.playbackState != Player.STATE_READY
        if (!seeking) clock.buffering(false)
        foreground(foreground)
    }
    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_ENDED) {
            ended = true
            save(terminal = true)
            return
        }
        if (playbackState == Player.STATE_READY) {
            seeking = false
            if (!ready) { ready = true; save() }
            foreground(foreground)
        }
        clock.buffering(playbackState == Player.STATE_BUFFERING)
    }
    fun failed(code: String) = save(true, code)
    fun restart() {
        if (!clock.terminal) return
        id = UUID.randomUUID().toString()
        start = System.currentTimeMillis()
        ready = false
        ended = false
        seeking = false
        clock = PlaybackAttemptClock(SystemClock::elapsedRealtime, foreground && (player.playWhenReady || queue))
    }
    fun close() {
        player.removeListener(this)
        save(terminal = true)
    }
}
