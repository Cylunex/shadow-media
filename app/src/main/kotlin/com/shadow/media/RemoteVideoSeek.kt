package com.shadow.media

import androidx.compose.runtime.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalWindowInfo

internal class RemoteVideoSeek {
    var target by mutableStateOf<Long?>(null)
        private set
    private var key: Key? = null
    private var down = 0L
    fun cancel() { target = null; key = null }
    fun handle(event: KeyEvent, position: Long, duration: Long, seek: (Long) -> Unit): Boolean {
        val native = event.nativeKeyEvent
        if (native.isCanceled || duration <= 0L) { cancel(); return true }
        if (event.type == KeyEventType.KeyDown) {
            if (native.repeatCount == 0) {
                key = event.key
                down = native.downTime
                target = position
            }
            if (key == event.key && down == native.downTime) {
                val step = if (key == Key.DirectionLeft) -TV_SEEK_STEP_MS else TV_SEEK_STEP_MS
                target = ((target ?: position) + step).coerceIn(0L, duration)
            }
        } else if (event.type == KeyEventType.KeyUp && key == event.key && down == native.downTime) {
            val value = target
            cancel()
            if (value != null) seek(value.coerceIn(0L, duration))
        }
        return true
    }
}

@Composable internal fun rememberRemoteSeek(owner: Any, controls: VideoControlState): RemoteVideoSeek {
    val seek = remember(owner) { RemoteVideoSeek() }
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(focused, controls.panelOpen, controls.locked) {
        if (!focused || controls.panelOpen || controls.locked) seek.cancel()
    }
    return seek
}
