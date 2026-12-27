package com.shadow.media

import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.roundToIntRect
import com.shadow.media.model.gestureSeekPosition

/** Activity-scoped. Only the player that most recently attached can change auto-PiP eligibility. */
internal class PictureInPicturePlayback(private val onChanged: () -> Unit = {}) {
    private var owner: Any? = null
    var playing = false
        private set
    var bounds: IntRect? = null
        private set

    fun attach(token: Any, isPlaying: Boolean) {
        val resetBounds = owner !== token && bounds != null
        owner = token
        if (resetBounds) bounds = null
        if (playing == isPlaying && !resetBounds) return
        playing = isPlaying
        onChanged()
    }

    fun update(token: Any, isPlaying: Boolean) {
        if (owner === token && playing != isPlaying) {
            playing = isPlaying
            onChanged()
        }
    }

    fun updateBounds(token: Any, rect: IntRect) {
        if (owner !== token || rect.isEmpty || bounds == rect) return
        bounds = rect
        onChanged()
    }

    fun release(token: Any): Boolean {
        if (owner !== token) return false
        owner = null
        bounds = null
        playing = false
        onChanged()
        return true
    }
}

internal fun Modifier.pipBounds(playback: PictureInPicturePlayback?, token: Any): Modifier =
    if (playback == null) this else onGloballyPositioned {
        playback.updateBounds(token, it.boundsInWindow().roundToIntRect())
    }

/** A drag can preview many positions, but only the original player may commit one on ACTION_UP. */
internal class VideoSeekDrag {
    private var owner: Any? = null
    private var start = 0L
    private var target: Long? = null

    fun begin(token: Any, position: Long, duration: Long) {
        owner = token.takeIf { duration > 0 }
        start = position
        target = null
    }

    fun preview(token: Any, duration: Long, fraction: Float): Long? {
        if (owner !== token || duration <= 0) {
            cancel()
            return null
        }
        return gestureSeekPosition(start, duration, fraction).also { target = it }
    }

    fun finish(token: Any, duration: Long): Long? {
        val result = if (owner === token && duration > 0) target?.coerceIn(0L, duration) else null
        cancel()
        return result
    }

    fun cancel() {
        owner = null
        target = null
    }
}
