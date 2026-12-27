package com.shadow.media.playback

/** One clock per candidate. A paused or background player is not waiting for playback. */
class PlaybackAttemptClock(private val now: () -> Long, playing: Boolean) {
    private var runningSince: Long? = if (playing) now() else null
    private var elapsed = 0L
    private var stallStart: Long? = null
    private var seeking = false
    private var buffering = false
    var firstFrameMs: Long? = null
        private set
    var bufferingCount = 0
        private set
    var bufferingDurationMs = 0L
        private set
    var terminal = false
        private set

    private fun activeTime() = elapsed + (runningSince?.let { (now() - it).coerceAtLeast(0) } ?: 0)

    fun active(value: Boolean) {
        if (terminal || value == (runningSince != null)) return
        elapsed = activeTime()
        runningSince = if (value) now() else null
        if (value && buffering) buffering(true)
    }

    fun frame(): Boolean {
        if (terminal || firstFrameMs != null) return false
        firstFrameMs = activeTime()
        return true
    }

    fun seek() {
        finishStall()
        seeking = true
    }

    fun buffering(value: Boolean) {
        if (terminal) return
        buffering = value
        if (!value) {
            finishStall()
            seeking = false
        } else if (!seeking && firstFrameMs != null && runningSince != null && stallStart == null) {
            stallStart = activeTime()
            bufferingCount++
        }
    }

    private fun finishStall() {
        stallStart?.let { bufferingDurationMs += activeTime() - it }
        stallStart = null
    }

    fun finish(): Boolean {
        if (terminal) return false
        finishStall()
        terminal = true
        return true
    }
}

/** Count foreground wait, not media time. Either direction of movement resets a stall. */
internal class VideoProgressBudget(
    private val startupMs: Long = 30_000,
    private val stallMs: Long = 30_000,
) {
    private var previous: Long? = null
    private var lastPosition: Long? = null
    private var accumulated = 0L
    private var rendered = false
    private var fired = false

    fun reset() {
        previous = null
        lastPosition = null
        accumulated = 0L
        rendered = false
        fired = false
    }

    fun sample(time: Long, positionMs: Long, active: Boolean, frame: Boolean): Boolean {
        if (fired) return false
        val since = previous
        previous = time.takeIf { active }
        if (frame && (!rendered || positionMs != lastPosition)) {
            rendered = true
            accumulated = 0
        } else if (since != null) {
            accumulated += (time - since).coerceAtLeast(0)
        }
        lastPosition = positionMs
        fired = active && accumulated >= (if (rendered) stallMs else startupMs)
        return fired
    }
}

data class PlaybackTelemetrySnapshot(
    val id: String,
    val providerId: String,
    val itemId: String,
    val playSessionId: String?,
    val method: String,
    val requestHost: String?,
    val candidateIndex: Int,
    val startedAtEpochMs: Long,
    val firstFrameMs: Long?,
    val bufferingCount: Int,
    val bufferingDurationMs: Long,
    val errorCode: String?,
    val errorMessage: String?,
    val completed: Boolean,
    val terminal: Boolean,
)

fun interface PlaybackTelemetrySink {
    fun record(snapshot: PlaybackTelemetrySnapshot)

    companion object {
        val NONE = PlaybackTelemetrySink { }
    }
}

data class PlaybackTracksState(
    val audioTracks: List<String> = emptyList(),
    val selectedAudioIndex: Int = -1,
    val subtitleTracks: List<String> = emptyList(),
    val selectedSubtitleIndex: Int = -1,
)
