package com.shadow.media.playback

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** A transport can keep delivering bytes while the video timeline never starts or stops moving. */
internal class VideoProgressMonitor(
    scope: CoroutineScope,
    private val player: Player,
    private val enabled: () -> Boolean,
    private val onTimeout: () -> Unit,
) : Player.Listener {
    private var budget = VideoProgressBudget()
    private var frame = false
    private var seeking = false

    init {
        player.addListener(this)
        scope.launch {
            while (isActive) {
                delay(1000)
                val active = enabled() && player.playWhenReady && !seeking &&
                    player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                    (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY) &&
                    (player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) ||
                        !frame && player.currentTracks.groups.isEmpty() && player.playbackState == Player.STATE_BUFFERING)
                if (budget.sample(SystemClock.elapsedRealtime(), player.currentPosition, active, frame)) onTimeout()
            }
        }
    }

    fun reset() {
        budget = VideoProgressBudget()
        frame = false
        seeking = false
    }

    override fun onRenderedFirstFrame() { frame = true }
    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_READY) seeking = false
    }
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK && frame) {
            seeking = player.playbackState != Player.STATE_READY
            budget = VideoProgressBudget()
        }
    }
}
