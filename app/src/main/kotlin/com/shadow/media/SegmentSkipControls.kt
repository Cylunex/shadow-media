package com.shadow.media

import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.shadow.media.model.MediaSegment
import com.shadow.media.model.SegmentType
import kotlinx.coroutines.delay

private const val COUNTDOWN_MS = 5_000L

internal fun skippableSegment(segments: List<MediaSegment>, position: Long, duration: Long): MediaSegment? {
    val active = segments.singleOrNull { position in it.startMs until it.endMs } ?: return null
    if (active.startMs < 0 || active.endMs > duration || active.endMs - active.startMs < 1_000) return null
    return active.takeUnless {
        segments.any { other -> other !== active && other.startMs < active.endMs && active.startMs < other.endMs }
    }
}

/** Timed skipping is explicitly requested per segment. Manual skips stay available after cancellation. */
internal class SegmentSkipSession {
    private val handled = mutableSetOf<String>()
    private var previousPosition = 0L
    private var deadline = 0L
    var pending by mutableStateOf<MediaSegment?>(null)
        private set
    var seconds by mutableIntStateOf(0)
        private set
    var undoPosition by mutableStateOf<Long?>(null)
        private set

    fun canStart(segment: MediaSegment, position: Long, duration: Long) =
        (segment.type == SegmentType.INTRO || segment.type == SegmentType.RECAP) &&
            segment.id !in handled && position in segment.startMs until segment.endMs &&
            segment.endMs - position > COUNTDOWN_MS && segment.endMs < duration

    fun start(segment: MediaSegment, position: Long, duration: Long, now: Long) {
        if (!canStart(segment, position, duration)) return
        handled += segment.id
        previousPosition = position
        pending = segment
        deadline = now + COUNTDOWN_MS
        seconds = 5
    }

    fun cancel() { pending = null }

    fun tick(playingSegment: MediaSegment?, position: Long, now: Long): Long? {
        val segment = pending ?: return null
        if (segment != playingSegment || position < previousPosition || position >= segment.endMs) {
            cancel()
            return null
        }
        previousPosition = position
        if (now >= deadline) return skip(segment, position)
        seconds = ((deadline - now + 999) / 1000).toInt()
        return null
    }

    fun skip(segment: MediaSegment, position: Long): Long {
        cancel()
        handled += segment.id
        undoPosition = position
        return segment.endMs
    }

    fun takeUndo(): Long? = undoPosition.also { undoPosition = null }
}

@Composable
internal fun SegmentSkipControls(
    owner: Any, segments: List<MediaSegment>, positionMs: Long, durationMs: Long,
    playing: Boolean, scrubbing: Boolean, canSeek: Boolean, seek: (Long) -> Unit,
    markers: @Composable () -> Unit,
) {
    val session = remember(owner) { SegmentSkipSession() }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = if (canSeek && !scrubbing) skippableSegment(segments, positionMs, durationMs) else null
    val eligible = active?.takeIf { playing && lifecycle.isAtLeast(Lifecycle.State.RESUMED) && it.endMs < durationMs }
    val position by rememberUpdatedState(positionMs)
    val currentSeek by rememberUpdatedState(seek)
    LaunchedEffect(session, session.pending, eligible) {
        while (session.pending != null) {
            session.tick(eligible, position, SystemClock.elapsedRealtime())?.let(currentSeek)
            delay(100)
        }
    }
    LaunchedEffect(session, session.undoPosition, scrubbing, canSeek) {
        if (session.undoPosition == null) return@LaunchedEffect
        if (canSeek && !scrubbing) delay(5_000)
        session.takeUndo()
    }
    when {
        session.undoPosition != null && canSeek && !scrubbing ->
            TextButton(onClick = { session.takeUndo()?.let(seek) }) { Text("撤销跳过") }
        session.pending != null ->
            TextButton(onClick = session::cancel) { Text("${session.seconds} 秒后跳过 · 取消") }
        active != null -> {
            TextButton(onClick = { seek(session.skip(active, positionMs)) }) { Text(active.type.skipLabel()) }
            if (eligible != null && session.canStart(active, positionMs, durationMs)) {
                TextButton(onClick = { session.start(active, positionMs, durationMs, SystemClock.elapsedRealtime()) }) {
                    Text("5 秒后跳过")
                }
            }
        }
        !scrubbing -> markers()
    }
}
