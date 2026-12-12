package com.shadow.media.playback

import com.shadow.media.network.closeOwnedConnections
import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.session.MediaSession
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.NetworkPolicy
import com.shadow.media.network.NetworkReadHandle
import com.shadow.media.network.NetworkStorageRepository

internal fun externalVideoMimeType(mime: String?): String? = when (mime?.substringBefore(';')?.trim()?.lowercase()) {
    "application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl", "audio/x-mpegurl" -> MimeTypes.APPLICATION_M3U8
    else -> mime
}

/**
 * An intentionally isolated player for user-imported media URLs.
 *
 * Its client has no Emby interceptor, cookie jar, session store, or playback reporting path.
 */
class ExternalPlaybackRuntime(
    context: Context,
    entry: ExternalMediaEntry,
    networkStorageRepository: NetworkStorageRepository? = null,
    startPlayWhenReady: Boolean = true,
    private val onTerminalError: (Long, Boolean) -> Unit = { _, _ -> },
) : Closeable {
    private val preferences = VideoPreferenceStore.get(context)
    private val preferenceKey = "${entry.sourceId}:${entry.id}"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var released = false
    private var foreground = true
    private val networkMedia = entry.url.substringBefore(':').lowercase() in setOf("http", "https", "shadow-smb")
    private val audible: com.shadow.media.model.PlaybackCoordinator.Participant = com.shadow.media.model.PlaybackCoordinator.process.participant { exoPlayer.pause() }
    private val errorState = MutableStateFlow<String?>(null)
    private val client = OkHttpClient.Builder().addInterceptor(com.shadow.media.network.OfflineModeInterceptor())
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
    private fun httpFactory(headers: Map<String, String>, credentialOrigin: String?): OkHttpDataSource.Factory {
        val origin = credentialOrigin?.toHttpUrlOrNull()
        val scoped = client.newBuilder().addNetworkInterceptor { chain ->
            val request = chain.request()
            chain.proceed(request.newBuilder().headers(externalHeaders(origin, request.url, request.headers)).build())
        }.build()
        return OkHttpDataSource.Factory(scoped).setUserAgent("Shadow Media").setDefaultRequestProperties(headers)
    }

    private val videoHttp = httpFactory(entry.requestHeaders, entry.credentialOrigin ?: entry.url)
    private val subtitleHttp = entry.subtitles.filter { it.uri.toHttpUrlOrNull() != null }.associate { subtitle ->
        subtitle.uri to httpFactory(subtitle.requestHeaders, subtitle.credentialOrigin ?: subtitle.uri)
    }
    private val dataSourceFactory = DataSource.Factory {
        DefaultDataSource(context, RoutingDataSource(videoHttp.createDataSource(), networkStorageRepository, subtitleHttp))
    }
    private val sourceFactory = DefaultMediaSourceFactory(dataSourceFactory).setLoadErrorHandlingPolicy(VideoLoadErrorPolicy())
    private val savedSubtitle = preferences.subtitle(preferenceKey)
    private var mediaItem = MediaItem.Builder().setUri(entry.url).setMediaId(entry.id).setMimeType(externalVideoMimeType(entry.mimeType))
        .setMediaMetadata(MediaMetadata.Builder().setTitle(entry.title).build())
        .setSubtitleConfigurations((listOfNotNull(savedSubtitle) + entry.subtitles).distinctBy { it.uri }.mapIndexed { index, subtitle ->
            subtitle.configuration(index == 0 && (savedSubtitle != null || entry.subtitles.size == 1))
        }).build()
    private var pendingSubtitle: com.shadow.media.model.ExternalSubtitle? = null
    private val exoPlayer = ExoPlayer.Builder(context, videoRenderers(context, preferences.settings.value.decoder)).build().apply {
        setAudioAttributes(AudioAttributes.DEFAULT, true)
        setHandleAudioBecomingNoisy(true)
        setWakeMode(C.WAKE_MODE_LOCAL)
        repeatMode = Player.REPEAT_MODE_OFF
    }
    private val recoveryController = PlaybackRecovery(scope, { !networkMedia || !NetworkPolicy.offlineOnly }, { preferences.settings.value.retries }) {
        prepareCurrent()
    }
    private val networkMonitor = if (networkMedia) PlaybackNetworkMonitor(context, recoveryController::setNetworkAvailable) else null
    val recovery: StateFlow<PlaybackRecoveryState> = recoveryController.state

    init {
        preferences.applyLanguages(exoPlayer)
        recoveryController.setPlayWhenReady(startPlayWhenReady)
        exoPlayer.apply {
            addListener(object : Player.Listener {
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (playWhenReady) audible.claim() else audible.abandon()
                    recoveryController.setPlayWhenReady(playWhenReady)
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        errorState.value = null
                        recoveryController.ready()
                    }
                }
                override fun onTracksChanged(tracks: Tracks) {
                    preferences.restoreTracks(preferenceKey, exoPlayer)
                    val requested = pendingSubtitle ?: return
                    for (group in tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }) {
                        val index = (0 until group.length).firstOrNull {
                            group.isTrackSupported(it) && group.getTrackFormat(it).label == requested.label
                        } ?: continue
                        pendingSubtitle = null
                        trackSelectionParameters = trackSelectionParameters.buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(index))).build()
                        break
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (released) return
                    // A broken optional track must not exhaust the video's reconnect budget.
                    val failedSubtitle = failedExternalSubtitleUri(error, mediaItem)
                    if (failedSubtitle != null && !(networkMedia && NetworkPolicy.offlineOnly)) {
                        if (pendingSubtitle?.uri == failedSubtitle) pendingSubtitle = null
                        val remaining = mediaItem.localConfiguration?.subtitleConfigurations.orEmpty()
                            .filterNot { it.uri.toString() == failedSubtitle }
                        mediaItem = mediaItem.buildUpon().setSubtitleConfigurations(remaining).build()
                        recoveryController.ready()
                        prepareCurrent()
                        return
                    }
                    val failure = classifyPlaybackFailure(error, networkMedia && NetworkPolicy.offlineOnly)
                    if (networkMedia && recoveryController.recover(failure)) return
                    errorState.value = failure.message
                    if (foreground && playWhenReady) onTerminalError(currentPosition.coerceAtLeast(0), playWhenReady)
                }
            })
            setMediaSource(sourceFactory.createMediaSource(mediaItem))
            if (entry.startPositionMs > 0) seekTo(entry.startPositionMs)
            prepare()
            playWhenReady = startPlayWhenReady
        }
    }

    private val mediaSession = MediaSession.Builder(context, exoPlayer).setId("external-video-${java.util.UUID.randomUUID()}").build()

    val player: Player = exoPlayer
    val error: StateFlow<String?> = errorState.asStateFlow()

    fun setForeground(active: Boolean) { foreground = active; recoveryController.setForeground(active) }

    fun retry() {
        if (!released && recoveryController.manualRetry()) prepareCurrent()
    }

    private fun prepareCurrent() {
        if (released) return
        val position = if (exoPlayer.isCurrentMediaItemLive) C.TIME_UNSET else exoPlayer.currentPosition.coerceAtLeast(0L)
        val playing = exoPlayer.playWhenReady
        errorState.value = null
        exoPlayer.setMediaSource(sourceFactory.createMediaSource(mediaItem), position)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = playing
    }

    fun addSubtitle(subtitle: com.shadow.media.model.ExternalSubtitle) {
        if (released) return
        recoveryController.ready()
        preferences.saveSubtitle(preferenceKey, subtitle)
        val position = exoPlayer.currentPosition
        val playing = exoPlayer.playWhenReady
        pendingSubtitle = subtitle
        errorState.value = null
        mediaItem = mediaItem.buildUpon().setSubtitleConfigurations(
            mediaItem.localConfiguration?.subtitleConfigurations.orEmpty().filterNot { it.uri.toString() == subtitle.uri } + subtitle.configuration(true)
        ).build()
        exoPlayer.setMediaSource(sourceFactory.createMediaSource(mediaItem), position)
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).clearOverridesOfType(C.TRACK_TYPE_TEXT).build()
        exoPlayer.prepare()
        exoPlayer.playWhenReady = playing
    }

    private fun com.shadow.media.model.ExternalSubtitle.configuration(default: Boolean) =
        MediaItem.SubtitleConfiguration.Builder(Uri.parse(uri)).setMimeType(mimeType).setLabel(label)
            .setId("shadow-sidecar-${java.util.UUID.randomUUID()}")
            .setSelectionFlags(if (default) C.SELECTION_FLAG_DEFAULT else 0).build()

    override fun close() {
        if (released) return
        released = true
        recoveryController.close()
        networkMonitor?.close()
        scope.cancel()
        audible.close()
        mediaSession.release()
        exoPlayer.release()
        client.closeOwnedConnections()
    }
}

class RoutingDataSource(
    private val http: DataSource,
    private val networkStorageRepository: NetworkStorageRepository?,
    private val subtitleHttp: Map<String, DataSource.Factory> = emptyMap(),
) : DataSource {
    private var active: DataSource? = null
    private val listeners = mutableListOf<TransferListener>()

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        http.addTransferListener(transferListener)
    }
    companion object { var offlineFactory: DataSource.Factory? = null }

    override fun open(dataSpec: DataSpec): Long {
        val delegate = if (dataSpec.uri.scheme == "shadow-cached") {
            requireNotNull(offlineFactory) { "离线播放服务尚未初始化" }.createDataSource().also { value -> listeners.forEach(value::addTransferListener) }
        } else if (dataSpec.uri.scheme == "shadow-smb") {
            val repository = networkStorageRepository ?: throw java.io.IOException("SMB 播放服务未初始化")
            SmbDataSource(repository).also { source -> listeners.forEach(source::addTransferListener) }
        } else subtitleHttp[dataSpec.uri.toString()]?.createDataSource()?.also { sub -> listeners.forEach(sub::addTransferListener) } ?: http
        active = delegate
        return delegate.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int =
        active?.read(buffer, offset, readLength) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()

    override fun close() {
        active?.close()
        active = null
    }
}

private class SmbDataSource(
    private val repository: NetworkStorageRepository,
) : BaseDataSource(false) {
    private var handle: NetworkReadHandle? = null
    private var opened = false
    private var currentUri: Uri? = null
    private var remaining: Long = C.LENGTH_UNSET.toLong()

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        currentUri = dataSpec.uri
        handle = repository.openSmbResource(dataSpec.uri.toString(), dataSpec.position)
        val available = handle?.remainingLength
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() && available != null -> minOf(dataSpec.length, available)
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            available != null -> available
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val allowed = if (remaining == C.LENGTH_UNSET.toLong()) readLength else minOf(readLength.toLong(), remaining).toInt()
        val read = handle?.read(buffer, offset, allowed) ?: C.RESULT_END_OF_INPUT
        if (read < 0) return C.RESULT_END_OF_INPUT
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = currentUri

    override fun close() {
        currentUri = null
        runCatching { handle?.close() }
        handle = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }
}
