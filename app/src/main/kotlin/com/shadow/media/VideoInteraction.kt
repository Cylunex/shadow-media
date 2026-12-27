package com.shadow.media

import com.shadow.media.model.gestureSeekPosition

/** Activity-scoped. Only the player that most recently attached can change auto-PiP eligibility. */
internal class PictureInPicturePlayback {
    private var owner: Any? = null
    var playing = false
        private set

    fun attach(token: Any, isPlaying: Boolean) {
        owner = token
        playing = isPlaying
    }

    fun update(token: Any, isPlaying: Boolean) {
        if (owner === token) playing = isPlaying
    }

    fun release(token: Any): Boolean {
        if (owner !== token) return false
        owner = null
        playing = false
        return true
    }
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
