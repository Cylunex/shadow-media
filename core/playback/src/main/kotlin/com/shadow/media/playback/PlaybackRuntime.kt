package com.shadow.media.playback

import com.shadow.media.network.closeOwnedConnections
import android.content.Context
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import com.shadow.media.model.EmbySession
import com.shadow.media.model.PlayMethod
import com.shadow.media.model.PlaybackCandidate
import com.shadow.media.model.PlaybackEvent
import com.shadow.media.model.PlaybackPlan
import com.shadow.media.model.NetworkPolicy
import com.shadow.media.model.embyTicksToMilliseconds
import com.shadow.media.model.millisecondsToEmbyTicks
import com.shadow.media.network.ClientIdentity
import com.shadow.media.network.PlaybackOutbox
import com.shadow.media.network.PlaybackReport

data class PlaybackDiagnostics(
    val method: PlayMethod,
    val candidateIndex: Int,
    val candidateCount: Int,
    val requestHost: String,
    val container: String?,
    val videoType: String?,
    val videoCodec: String?,
    val audioCodec: String?,
    val sourceCount: Int,
    val supportsDirectPlay: Boolean,
    val supportsDirectStream: Boolean,
    val supportsTranscoding: Boolean,
    val resolvedHost: String? = null,
    val httpStatus: Int? = null,
    val redirectCount: Int = 0,
    val networkAttempt: Int = 1,
    val responseHeadersMs: Long? = null,
    val lastError: String? = null,
)

class PlaybackRuntime(
    context: Context,
    private val session: EmbySession,
    private val plan: PlaybackPlan,
    private val playbackOutbox: PlaybackOutbox,
    clientIdentity: ClientIdentity,
    startPositionMs: Long,
    private val mediaTitle: String = "Shadow Media",
    private val startPlayWhenReady: Boolean = true,
    private val telemetrySink: PlaybackTelemetrySink = PlaybackTelemetrySink.NONE,
    private val onTerminalError: (positionMs: Long, message: String) -> Unit = { _, _ -> },
    private val feedPreload: FeedPreloadPool? = null,
    repeatCurrent: Boolean = true,
) : Closeable {
    private val preferences = VideoPreferenceStore.get(context)
    private val preferenceKey = "${session.providerId}:${plan.itemId}"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val reporter = OrderedPlaybackReporter(CoroutineScope(scope.coroutineContext + Dispatchers.IO)) { playbackOutbox.submit(session, it) }
    private var candidateIndex = 0
    private var positionOffsetMs = 0L
    private var started = false
    private var lastReportedPosition: Long? = null
    private var lastReportedCandidate: PlaybackCandidate? = null
    private var remoteReporting = false
    private var progressJob: Job? = null
    private var released = false
    private var foreground = true
    private var allowPreloadedSource = preferences.settings.value.decoder == VideoDecoderMode.AUTO
    private var telemetryId = UUID.randomUUID().toString()
    private var telemetryStartedAtEpochMs = System.currentTimeMillis()
    private var attempt = PlaybackAttemptClock(SystemClock::elapsedRealtime, startPlayWhenReady)
    private val httpTrace = AtomicReference(PlaybackHttpTrace())
    private val diagnosticsState = MutableStateFlow(diagnostics())
    private val tracksState = MutableStateFlow(PlaybackTracksState())
    private val embyOrigin = session.serverUrl.toHttpUrl()
    private val playbackClient = OkHttpClient.Builder().addInterceptor(com.shadow.media.network.OfflineModeInterceptor())
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 6
                maxRequestsPerHost = 2
            }
        )
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .addInterceptor(
            ResilientPlaybackHttpInterceptor(embyOrigin) { trace ->
                httpTrace.set(trace)
                diagnosticsState.value = diagnostics(diagnosticsState.value.lastError)
            }
        )
        .addNetworkInterceptor(
            ScopedPlaybackHeadersInterceptor(
                PlaybackHeaderPolicy(embyOrigin, session, clientIdentity)
            )
        )
        .build()

    val diagnostics: StateFlow<PlaybackDiagnostics> = diagnosticsState.asStateFlow()
    val tracks: StateFlow<PlaybackTracksState> = tracksState.asStateFlow()
    private val exoPlayer = ((if (preferences.settings.value.decoder == VideoDecoderMode.AUTO) feedPreload?.buildPlayer() else null) ?: ExoPlayer.Builder(context, videoRenderers(context, preferences.settings.value.decoder)).build()).apply {
        setAudioAttributes(AudioAttributes.DEFAULT, true)
        setHandleAudioBecomingNoisy(true)
        setWakeMode(C.WAKE_MODE_LOCAL)
        repeatMode = if (repeatCurrent) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }
    val player: Player = exoPlayer
    private val audible = com.shadow.media.model.PlaybackCoordinator.process.participant { exoPlayer.pause() }
    private val mediaSession = MediaSession.Builder(context, exoPlayer).setId("video-$telemetryId").build()
    private val recoveryController = PlaybackRecovery(scope, { !NetworkPolicy.offlineOnly }, { preferences.settings.value.retries }) {
        prepareCandidate(currentCandidate(), currentPositionMs, player.playWhenReady)
    }
    private val networkMonitor = PlaybackNetworkMonitor(context, recoveryController::setNetworkAvailable)
    val recovery: StateFlow<PlaybackRecoveryState> = recoveryController.state
    val presented: Boolean get() = attempt.firstFrameMs != null
    private val progressMonitor = VideoProgressMonitor(scope, player, {
        !released && foreground && !remoteReporting && !attempt.terminal && recovery.value.phase == PlaybackRecoveryPhase.NONE
    }) {
        val timeout = PlaybackException("播放超时", null, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        allowPreloadedSource = false
        if (!recoveryController.recover(classifyPlaybackFailure(timeout, NetworkPolicy.offlineOnly))) tryFallback(timeout)
    }
    val currentPositionMs: Long
        get() = (positionOffsetMs + player.currentPosition).coerceAtLeast(0L)
    val durationMs: Long
        get() = plan.runTimeTicks?.embyTicksToMilliseconds()?.takeIf { it > 0 }
            ?: (positionOffsetMs + player.duration).coerceAtLeast(0L)
    val isSeekSupported: Boolean
        get() = player.isCurrentMediaItemSeekable ||
            currentCandidate().method == PlayMethod.TRANSCODE ||
            transcodingCandidateIndex() >= 0

    private var attemptListener = PlayerListener(attempt)

    init {
        preferences.applyLanguages(exoPlayer)
        preferences.restoreTracks(preferenceKey, exoPlayer)
        exoPlayer.addListener(attemptListener)
        telemetrySink.record(telemetrySnapshot(completed = false))
        recoveryController.setPlayWhenReady(startPlayWhenReady)
        prepareCandidate(plan.primary, startPositionMs.coerceAtLeast(0L), playWhenReady = startPlayWhenReady)
    }

    fun setForeground(active: Boolean) {
        foreground = active
        attempt.active(active && player.playWhenReady)
        recoveryController.setForeground(active)
    }

    fun retry() {
        if (released || !recoveryController.manualRetry()) return
        if (attempt.terminal) beginAttempt()
        allowPreloadedSource = false
        diagnosticsState.value = diagnosticsState.value.copy(lastError = null)
        prepareCandidate(currentCandidate(), currentPositionMs, player.playWhenReady)
    }

    fun transferReportingToRemote() {
        reportCurrent(PlaybackEvent.STOPPED)
        remoteReporting = true
        started = false
        progressJob?.cancel()
    }

    fun nextAudioTrack() = cycleTrack(C.TRACK_TYPE_AUDIO)

    fun nextSubtitleTrack() = cycleTrack(C.TRACK_TYPE_TEXT)

    fun seekTo(positionMs: Long) {
        if (released || durationMs <= 0) return
        val target = positionMs.coerceIn(0L, durationMs.coerceAtLeast(0L))
        if (currentCandidate().method == PlayMethod.TRANSCODE) {
            prepareCandidate(currentCandidate(), target, player.playWhenReady)
        } else if (player.isCurrentMediaItemSeekable) {
            exoPlayer.seekTo(target)
        } else {
            val transcodeIndex = transcodingCandidateIndex()
            if (transcodeIndex < 0) return
            finishAttempt()
            candidateIndex = transcodeIndex
            beginAttempt()
            diagnosticsState.value = diagnostics("直链不支持拖动，已切换 Emby 转码")
            prepareCandidate(currentCandidate(), target, player.playWhenReady)
        }
        reportCurrent(PlaybackEvent.TIME_UPDATE)
    }

    override fun close() {
        if (released) return
        released = true
        recoveryController.close()
        networkMonitor.close()
        progressJob?.cancel()
        val finalPosition = if (positionReady()) currentPositionMs.millisecondsToEmbyTicks() else lastReportedPosition
        val paused = !player.isPlaying
        val canSeek = isSeekSupported
        val candidate = if (positionReady()) currentCandidate() else lastReportedCandidate ?: currentCandidate()
        exoPlayer.removeListener(attemptListener)
        finishAttempt()
        audible.close()
        mediaSession.release()
        exoPlayer.release()
        playbackClient.closeOwnedConnections()
        if (started && finalPosition != null) {
            report(PlaybackEvent.STOPPED, finalPosition, paused, canSeek, candidate.method, candidate.mediaSourceId)
        }
        reporter.close()
        reporter.completion.invokeOnCompletion { scope.cancel() }
    }

    private fun mediaSource(candidate: PlaybackCandidate) = (if (allowPreloadedSource) feedPreload?.source(plan, candidate) else null) ?:
        DefaultMediaSourceFactory(
            OkHttpDataSource.Factory(playbackClient)
                .setUserAgent("Shadow Media")
                .setDefaultRequestProperties(candidate.requiredHeaders)
        ).setLoadErrorHandlingPolicy(VideoLoadErrorPolicy(embyHttp = true)).createMediaSource(
            MediaItem.Builder()
                .setUri(candidate.url)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(mediaTitle).build())
                .build()
        )

    private fun prepareCandidate(
        candidate: PlaybackCandidate,
        absolutePositionMs: Long,
        playWhenReady: Boolean,
    ) {
        if (released) return
        progressMonitor.reset()
        if (candidate.method == PlayMethod.TRANSCODE) {
            positionOffsetMs = absolutePositionMs
            val url = candidate.url.toHttpUrl().newBuilder()
                .setQueryParameter("StartTimeTicks", absolutePositionMs.millisecondsToEmbyTicks().toString())
                .build()
                .toString()
            exoPlayer.setMediaSource(mediaSource(candidate.copy(url = url)))
        } else {
            positionOffsetMs = 0L
            exoPlayer.setMediaSource(mediaSource(candidate))
            exoPlayer.seekTo(absolutePositionMs)
        }
        exoPlayer.prepare()
        exoPlayer.playWhenReady = playWhenReady
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                delay(PROGRESS_INTERVAL_MS)
                reportCurrent(PlaybackEvent.TIME_UPDATE)
            }
        }
    }

    private fun positionReady() = presented || (player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO) &&
        !player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
        (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_ENDED))

    private fun startReportingIfReady() {
        if (started || released || remoteReporting || player.playbackState != Player.STATE_READY || !positionReady()) return
        started = true
        reportCurrent(PlaybackEvent.STARTED)
        startProgressLoop()
    }

    private fun reportCurrent(event: PlaybackEvent) {
        if (!started || released || !positionReady()) return
        val position = currentPositionMs.millisecondsToEmbyTicks()
        lastReportedPosition = position
        val paused = !player.isPlaying
        val canSeek = isSeekSupported
        val candidate = currentCandidate()
        lastReportedCandidate = candidate
        report(event, position, paused, canSeek, candidate.method, candidate.mediaSourceId)
    }

    private fun report(
        event: PlaybackEvent,
        positionTicks: Long,
        paused: Boolean,
        canSeek: Boolean,
        playMethod: PlayMethod,
        mediaSourceId: String?,
    ) {
        reporter.submit(
            PlaybackReport(
                itemId = plan.itemId,
                mediaSourceId = mediaSourceId ?: plan.mediaSourceId,
                playSessionId = plan.playSessionId,
                positionTicks = positionTicks,
                isPaused = paused,
                canSeek = canSeek,
                event = event,
                playMethod = playMethod,
            ),
        )
    }

    private fun tryFallback(error: PlaybackException): Boolean {
        if (released || attempt.terminal) return false
        val next = candidateIndex + 1
        val message = classifyPlaybackFailure(error, NetworkPolicy.offlineOnly).message
        // Snapshot the failed host and method before the player moves to the next candidate.
        if (foreground && player.playWhenReady) finishAttempt(error.errorCodeName, message)
        else finishAttempt()
        if (next >= plan.candidates.size) {
            diagnosticsState.value = diagnostics(message)
            if (!released && foreground && player.playWhenReady) onTerminalError(currentPositionMs, message)
            return false
        }
        val absolutePosition = currentPositionMs
        candidateIndex = next
        beginAttempt()
        diagnosticsState.value = diagnostics("上一播放地址失败，已切换回退链路：${error.errorCodeName}")
        prepareCandidate(currentCandidate(), absolutePosition, playWhenReady = player.playWhenReady)
        return true
    }

    private fun currentCandidate(): PlaybackCandidate = plan.candidates[candidateIndex]

    private fun transcodingCandidateIndex(): Int =
        plan.candidates.indexOfFirst { it.method == PlayMethod.TRANSCODE }

    private fun diagnostics(error: String? = null): PlaybackDiagnostics {
        val candidate = currentCandidate()
        val trace = httpTrace.get()
        return PlaybackDiagnostics(
            method = candidate.method,
            candidateIndex = candidateIndex,
            candidateCount = plan.candidates.size,
            requestHost = candidate.url.toHttpUrl().host,
            container = plan.container,
            videoType = plan.videoType,
            videoCodec = plan.videoCodec,
            audioCodec = plan.audioCodec,
            sourceCount = plan.sourceCount,
            supportsDirectPlay = plan.supportsDirectPlay,
            supportsDirectStream = plan.supportsDirectStream,
            supportsTranscoding = plan.supportsTranscoding,
            resolvedHost = trace.resolvedHost,
            httpStatus = trace.responseCode,
            redirectCount = trace.redirectCount,
            networkAttempt = trace.attempt,
            responseHeadersMs = trace.responseHeadersMs,
            lastError = error ?: trace.lastNetworkError,
        )
    }

    private fun cycleTrack(trackType: Int) {
        if (released) return
        val choices = flattenedTracks(trackType)
        if (trackType == C.TRACK_TYPE_TEXT) {
            val selected = choices.indexOfFirst { it.selected }
            if (selected < 0) {
                choices.firstOrNull()?.let { selectTrack(trackType, it) }
            } else if (selected == choices.lastIndex) {
                preferences.saveTrack(preferenceKey, trackType, null)
                exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(trackType)
                    .setTrackTypeDisabled(trackType, true)
                    .build()
            } else {
                selectTrack(trackType, choices[selected + 1])
            }
        } else {
            if (choices.size < 2) return
            val selected = choices.indexOfFirst { it.selected }.coerceAtLeast(0)
            selectTrack(trackType, choices[(selected + 1) % choices.size])
        }
    }

    private fun selectTrack(trackType: Int, choice: TrackChoice) {
        preferences.saveTrack(preferenceKey, trackType, choice.group.getTrackFormat(choice.trackIndex))
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(trackType, false)
            .clearOverridesOfType(trackType)
            .setOverrideForType(TrackSelectionOverride(choice.group.mediaTrackGroup, listOf(choice.trackIndex)))
            .build()
    }

    private fun flattenedTracks(trackType: Int): List<TrackChoice> = exoPlayer.currentTracks.groups
        .filter { it.type == trackType }
        .flatMap { group ->
            (0 until group.length).map { index ->
                val format = group.getTrackFormat(index)
                TrackChoice(
                    group = group,
                    trackIndex = index,
                    selected = group.isTrackSelected(index),
                    label = format.label
                        ?: format.language?.uppercase()
                        ?: format.codecs
                        ?: if (trackType == C.TRACK_TYPE_AUDIO) "音轨 ${index + 1}" else "字幕 ${index + 1}",
                )
            }
        }

    private fun publishTracks() {
        val audio = flattenedTracks(C.TRACK_TYPE_AUDIO)
        val subtitles = flattenedTracks(C.TRACK_TYPE_TEXT)
        tracksState.value = PlaybackTracksState(
            audioTracks = audio.map(TrackChoice::label),
            selectedAudioIndex = audio.indexOfFirst(TrackChoice::selected),
            subtitleTracks = subtitles.map(TrackChoice::label),
            selectedSubtitleIndex = subtitles.indexOfFirst(TrackChoice::selected),
        )
    }

    private fun beginAttempt() {
        exoPlayer.removeListener(attemptListener)
        telemetryId = UUID.randomUUID().toString()
        telemetryStartedAtEpochMs = System.currentTimeMillis()
        attempt = PlaybackAttemptClock(SystemClock::elapsedRealtime, foreground && player.playWhenReady)
        attemptListener = PlayerListener(attempt)
        exoPlayer.addListener(attemptListener)
        telemetrySink.record(telemetrySnapshot(completed = false))
    }

    private fun finishAttempt(code: String? = null, message: String? = null) {
        if (!attempt.finish()) return
        telemetrySink.record(telemetrySnapshot(completed = code == null && attempt.firstFrameMs != null, terminal = true)
            .copy(errorCode = code, errorMessage = message))
    }

    private fun telemetrySnapshot(completed: Boolean, terminal: Boolean = false): PlaybackTelemetrySnapshot {
        val candidate = currentCandidate()
        return PlaybackTelemetrySnapshot(
            id = telemetryId,
            providerId = session.providerId,
            itemId = plan.itemId,
            playSessionId = plan.playSessionId,
            method = candidate.method.name,
            requestHost = runCatching { candidate.url.toHttpUrl().host }.getOrNull(),
            candidateIndex = candidateIndex,
            startedAtEpochMs = telemetryStartedAtEpochMs,
            firstFrameMs = attempt.firstFrameMs,
            bufferingCount = attempt.bufferingCount,
            bufferingDurationMs = attempt.bufferingDurationMs,
            errorCode = null,
            errorMessage = null,
            completed = completed,
            terminal = terminal,
        )
    }

    private inner class PlayerListener(private val owner: PlaybackAttemptClock) : Player.Listener {
        private val obsolete get() = released || owner !== attempt || owner.terminal
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (obsolete) return
            if (reason == Player.DISCONTINUITY_REASON_SEEK && player.playbackState != Player.STATE_READY) attempt.seek()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (obsolete) return
            if (playbackState == Player.STATE_READY) {
                recoveryController.ready()
                diagnosticsState.value = diagnosticsState.value.copy(lastError = null)
            }
            attempt.buffering(playbackState == Player.STATE_BUFFERING)
            if (playbackState == Player.STATE_ENDED && started) {
                progressJob?.cancel()
                reportCurrent(PlaybackEvent.STOPPED)
                started = false
            }
            if (playbackState == Player.STATE_READY) startReportingIfReady()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (obsolete) return
            attempt.active(foreground && playWhenReady)
            if (playWhenReady) audible.claim() else audible.abandon()
            if (playWhenReady && remoteReporting && !released) {
                remoteReporting = false
                startReportingIfReady()
            }
            recoveryController.setPlayWhenReady(playWhenReady)
            if (!started || released) return
            reportCurrent(if (playWhenReady) PlaybackEvent.UNPAUSE else PlaybackEvent.PAUSE)
        }

        override fun onPlayerError(error: PlaybackException) {
            if (obsolete) return
            // A failed preloaded source may retain its fatal load error; reopen via the scoped client.
            allowPreloadedSource = false
            if (recoveryController.recover(classifyPlaybackFailure(error, NetworkPolicy.offlineOnly))) return
            tryFallback(error)
        }

        override fun onRenderedFirstFrame() {
            if (!obsolete && attempt.frame()) {
                telemetrySink.record(telemetrySnapshot(completed = false))
                startReportingIfReady()
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (obsolete) return
            preferences.restoreTracks(preferenceKey, exoPlayer)
            publishTracks()
        }
    }

    private data class TrackChoice(
        val group: Tracks.Group,
        val trackIndex: Int,
        val selected: Boolean,
        val label: String,
    )

    companion object {
        private const val PROGRESS_INTERVAL_MS = 10_000L
    }
}
