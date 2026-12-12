package com.shadow.media.playback

import com.shadow.media.network.closeOwnedConnections
import android.content.Context
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.fongmi.android.tv.player.iso.IsoRandomAccessSource
import com.fongmi.android.tv.player.iso.IsoSessionManager
import com.fongmi.android.tv.player.iso.IsoSourceStats
import `is`.xyz.mpv.MPVLib
import java.io.Closeable
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import com.shadow.media.model.EmbySession
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.PlaybackEvent
import com.shadow.media.model.PlaybackPlan
import com.shadow.media.model.embyTicksToMilliseconds
import com.shadow.media.model.millisecondsToEmbyTicks
import com.shadow.media.network.ClientIdentity
import com.shadow.media.network.NetworkStorageRepository
import com.shadow.media.network.PlaybackOutbox
import com.shadow.media.network.PlaybackReport

data class IsoTrack(val id: Int, val name: String)

data class MpvIsoPlaybackState(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val isPlaying: Boolean = false,
    val playbackStarted: Boolean = false,
    val ended: Boolean = false,
    val isBuffering: Boolean = true,
    val isSeekable: Boolean = false,
    val bufferPercent: Int = 0,
    val chapterIndex: Int = -1,
    val chapterCount: Int = 0,
    val audioTracks: List<IsoTrack> = emptyList(),
    val selectedAudioTrack: Int = -1,
    val subtitleTracks: List<IsoTrack> = emptyList(),
    val selectedSubtitleTrack: Int = -1,
    val error: String? = null,
)

/** End-of-file can also be reported for a truncated disc. Do not advance a partial title. */
internal fun MpvIsoPlaybackState.atEof(playing: Boolean, foreground: Boolean): MpvIsoPlaybackState {
    val complete = playbackStarted && error == null &&
        (durationMs <= 0 || positionMs >= durationMs * 0.92)
    return copy(isPlaying = false, isBuffering = false, ended = complete && playing && foreground)
}

data class MpvIsoDiagnostics(
    val engine: String = "libmpv + libbluray/libdvdnav",
    val nativeAbi: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val hardwareDecoder: String? = null,
    val source: IsoSourceStats = IsoSourceStats(),
    val lastError: String? = null,
)

/** Native callbacks and pager disposal can race. Seal the same ordered stream at EOF or close. */
internal class IsoPlaybackReporter(private val plan: PlaybackPlan, private val reports: OrderedPlaybackReporter) {
    private var started = false
    private var stopped = false

    @Synchronized
    fun report(event: PlaybackEvent, state: MpvIsoPlaybackState) {
        if (stopped) return
        when (event) {
            PlaybackEvent.STARTED -> {
                if (started) return
                started = true
            }
            PlaybackEvent.STOPPED -> stopped = true
            else -> Unit
        }
        if (started) reports.submit(
            PlaybackReport(
                itemId = plan.itemId,
                mediaSourceId = plan.primary.mediaSourceId ?: plan.mediaSourceId,
                playSessionId = plan.playSessionId,
                positionTicks = state.positionMs.coerceAtLeast(0L).millisecondsToEmbyTicks(),
                isPaused = stopped || !state.isPlaying,
                canSeek = state.isSeekable,
                event = event,
                playMethod = plan.primary.method,
            ),
        )
        if (stopped) reports.close()
    }
}

/**
 * WebHTV-derived GPL-3.0 ISO engine. HTTP bytes are exposed to native libbluray/libdvdnav through
 * `webhtv-dvdiso://`; this preserves disc timelines and makes Blu-ray multi-clip seeks reliable.
 */
class MpvIsoPlaybackRuntime private constructor(
    context: Context,
    private val sourceUrl: String,
    private val sourceHeaders: Map<String, String>,
    private val networkStorageRepository: NetworkStorageRepository?,
    private val sourceDurationMs: Long,
    private val startPositionMs: Long,
    private val playbackClient: OkHttpClient,
    private val reporter: IsoPlaybackReporter?,
    private val redactedValues: List<String>,
    private val onTerminalError: (positionMs: Long, message: String) -> Unit = { _, _ -> },
) : Closeable, MPVLib.EventObserver {
    constructor(
        context: Context,
        session: EmbySession,
        plan: PlaybackPlan,
        playbackOutbox: PlaybackOutbox,
        clientIdentity: ClientIdentity,
        startPositionMs: Long,
        onTerminalError: (positionMs: Long, message: String) -> Unit = { _, _ -> },
    ) : this(
        context = context,
        sourceUrl = plan.primary.url,
        sourceHeaders = plan.primary.requiredHeaders,
        networkStorageRepository = null,
        sourceDurationMs = plan.runTimeTicks?.embyTicksToMilliseconds()?.coerceAtLeast(0L) ?: 0L,
        startPositionMs = startPositionMs,
        playbackClient = embyIsoClient(session, clientIdentity),
        // Keep pending reports alive while the player and its own scope are released.
        reporter = IsoPlaybackReporter(plan, OrderedPlaybackReporter(CoroutineScope(Dispatchers.IO)) {
            playbackOutbox.submit(session, it)
        }),
        redactedValues = listOf(session.accessToken, plan.primary.url),
        onTerminalError = onTerminalError,
    )

    constructor(
        context: Context,
        entry: ExternalMediaEntry,
        networkStorageRepository: NetworkStorageRepository,
        onTerminalError: (positionMs: Long, message: String) -> Unit = { _, _ -> },
    ) : this(
        context = context,
        sourceUrl = entry.url,
        sourceHeaders = entry.requestHeaders,
        networkStorageRepository = networkStorageRepository,
        sourceDurationMs = 0L,
        startPositionMs = entry.startPositionMs,
        playbackClient = externalIsoClient(entry.credentialOrigin),
        reporter = null,
        redactedValues = listOf(entry.url) + entry.requestHeaders.values,
        onTerminalError = onTerminalError,
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateFlow = MutableStateFlow(
        MpvIsoPlaybackState(
            positionMs = startPositionMs.coerceAtLeast(0L),
            durationMs = sourceDurationMs,
        )
    )
    private val diagnosticsFlow = MutableStateFlow(MpvIsoDiagnostics())
    private val closed = AtomicBoolean(false)
    private var surfaceView: SurfaceView? = null
    private var initialized = false
    private var loaded = false
    private var progressJob: Job? = null
    private var isoUri: String? = null
    private var nativeSurface: Surface? = null
    @Volatile private var desiredPlaying = true
    @Volatile private var foreground = true
    private var pausedAt = 0L
    private val recoveryController = PlaybackRecovery(scope, { !com.shadow.media.model.NetworkPolicy.offlineOnly },
        { VideoPreferenceStore.get(appContext).settings.value.retries }) { retryIso() }
    private val networkMonitor = PlaybackNetworkMonitor(appContext, recoveryController::setNetworkAvailable)
    val recovery = recoveryController.state
    fun setForeground(active: Boolean) { foreground = active; recoveryController.setForeground(active) }
    fun retry() { if (recoveryController.manualRetry()) retryIso() }
    private fun retryIso() {
        if (!initialized || closed.get()) return
        val position = stateFlow.value.positionMs
        runCatching {
            MPVLib.command(arrayOf("stop"))
            IsoSessionManager.closeUri(isoUri); isoUri = null
            loaded = false
            stateFlow.update { it.copy(error = null, isBuffering = true, ended = false) }
            diagnosticsFlow.update { it.copy(lastError = null) }
            loadIso(position)
        }.onFailure { fail("重新加载 ISO 失败，请重新解析来源") }
    }


    val state: StateFlow<MpvIsoPlaybackState> = stateFlow.asStateFlow()
    val diagnostics: StateFlow<MpvIsoDiagnostics> = diagnosticsFlow.asStateFlow()

    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = attachNativeSurface(holder.surface)
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            if (initialized && holder.surface.isValid && nativeSurface !== holder.surface) {
                runCatching { MPVLib.replaceSurface(holder.surface) }
                nativeSurface = holder.surface
            }
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) {
            if (initialized) runCatching { MPVLib.detachSurface() }
            nativeSurface = null
        }
    }

    fun attach(view: SurfaceView) {
        if (closed.get()) return
        surfaceView?.holder?.removeCallback(surfaceCallback)
        surfaceView = view
        view.holder.addCallback(surfaceCallback)
        if (view.holder.surface?.isValid == true) attachNativeSurface(view.holder.surface)
    }

    private val audible = com.shadow.media.model.PlaybackCoordinator.process.participant { pause() }

    fun play() {
        desiredPlaying = true
        recoveryController.setPlayWhenReady(true)
        audible.claim()
        val stale = pausedAt > 0 && android.os.SystemClock.elapsedRealtime() - pausedAt >= 60_000L
        pausedAt = 0
        if (stale && recoveryController.refreshIfIdle()) return
        if (initialized && !closed.get()) MPVLib.setPropertyBoolean("pause", false)
    }

    fun pause() {
        desiredPlaying = false
        pausedAt = android.os.SystemClock.elapsedRealtime()
        recoveryController.setPlayWhenReady(false)
        audible.abandon()
        if (initialized && !closed.get()) MPVLib.setPropertyBoolean("pause", true)
    }

    fun seekTo(positionMs: Long) {
        if (!initialized || !stateFlow.value.isSeekable || closed.get()) return
        val target = positionMs.coerceIn(0L, stateFlow.value.durationMs.coerceAtLeast(0L))
        MPVLib.command(arrayOf("seek", String.format(Locale.US, "%.3f", target / 1000.0), "absolute+exact"))
        stateFlow.update { it.copy(positionMs = target) }
        reportCurrent(PlaybackEvent.TIME_UPDATE)
    }

    fun nextAudioTrack() {
        if (initialized) MPVLib.command(arrayOf("cycle", "aid"))
    }

    fun nextSubtitleTrack() {
        if (initialized) MPVLib.command(arrayOf("cycle", "sid"))
    }

    fun previousChapter() {
        if (initialized) MPVLib.command(arrayOf("add", "chapter", "-1"))
    }

    fun nextChapter() {
        if (initialized) MPVLib.command(arrayOf("add", "chapter", "1"))
    }

    override fun close() {
        audible.close()
        if (!closed.compareAndSet(false, true)) return
        recoveryController.close(); networkMonitor.close()
        progressJob?.cancel()
        reportCurrent(PlaybackEvent.STOPPED)
        surfaceView?.holder?.removeCallback(surfaceCallback)
        surfaceView = null
        // A native stop may wait for a pending read. Cancel the source before entering mpv.
        IsoSessionManager.closeUri(isoUri)
        isoUri = null
        if (initialized) {
            runCatching { MPVLib.command(arrayOf("stop")) }
            MPVLib.removeObserver(this)
            runCatching { MPVLib.detachSurface() }
            runCatching { MPVLib.destroyCreatedContext() }
        }
        nativeSurface = null
        initialized = false
        playbackClient.closeOwnedConnections()
        scope.cancel()
    }

    override fun eventProperty(property: String) = Unit

    override fun eventProperty(property: String, value: Long) {
        when (property) {
            "chapter" -> stateFlow.update { it.copy(chapterIndex = value.toInt()) }
            "chapters" -> stateFlow.update { it.copy(chapterCount = value.toInt()) }
            "cache-buffering-state" -> stateFlow.update { it.copy(bufferPercent = value.toInt().coerceIn(0, 100)) }
            "track-list/count" -> refreshTracks()
        }
    }

    override fun eventProperty(property: String, value: Boolean) {
        when (property) {
            "pause" -> {
                val wasPlaying = stateFlow.value.isPlaying
                stateFlow.update { it.copy(isPlaying = !value) }
                if (wasPlaying && value) reportCurrent(PlaybackEvent.PAUSE)
                if (!wasPlaying && !value) reportCurrent(PlaybackEvent.UNPAUSE)
            }
            "paused-for-cache" -> stateFlow.update { it.copy(isBuffering = value) }
            "seekable" -> stateFlow.update { it.copy(isSeekable = value) }
        }
    }

    override fun eventProperty(property: String, value: String?) {
        if (property == "aid" || property == "sid") refreshTracks()
    }

    override fun eventProperty(property: String, value: Double) {
        when (property) {
            "time-pos", "time-pos/full" -> stateFlow.update {
                it.copy(positionMs = (value * 1000).toLong().coerceAtLeast(0L))
            }
            "duration", "duration/full" -> stateFlow.update {
                it.copy(durationMs = maxOf(it.durationMs, (value * 1000).toLong()))
            }
        }
    }

    override fun event(eventId: Int) {
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                loaded = true
                refreshNativeState()
            }
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                scope.launch { recoveryController.ready() }
                stateFlow.update { it.copy(playbackStarted = true, isBuffering = false, isPlaying = !nativeBoolean("pause", false)) }
                refreshNativeState()
                reportCurrent(PlaybackEvent.STARTED)
            }
        }
    }

    override fun endFile(reason: Int, error: Int, errorText: String?) {
        if (closed.get()) return
        if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_EOF && error >= 0 &&
            IsoSessionManager.stats(isoUri).lastError == null) {
            progressJob?.cancel()
            reportCurrent(PlaybackEvent.STOPPED)
            stateFlow.update { it.atEof(desiredPlaying, foreground) }
            return
        }
        if (reason == MPVLib.MpvEndFileReason.MPV_END_FILE_REASON_STOP) return
        val sourceError = IsoSessionManager.stats(isoUri).lastError
        val message = sanitizeError(sourceError ?: errorText ?: "ISO 原生引擎加载失败 ($error)")
        stateFlow.update { it.copy(isPlaying = false, isBuffering = false, error = message) }
        diagnosticsFlow.update { it.copy(lastError = message) }
        val recoverable = IsoSessionManager.stats(isoUri).recoverableNetworkFailure
        scope.launch {
            if (closed.get()) return@launch
            val failure = PlaybackFailure(PlaybackFailureKind.NETWORK, message, recoverable)
            if (recoveryController.recover(failure)) return@launch
            if (foreground && desiredPlaying) onTerminalError(stateFlow.value.positionMs, message)
        }
    }

    private fun attachNativeSurface(surface: Surface) {
        if (closed.get() || !surface.isValid) return
        try {
            if (!initialized) initialize()
            if (nativeSurface !== surface) {
                if (nativeSurface == null) MPVLib.attachSurface(surface) else MPVLib.replaceSurface(surface)
                nativeSurface = surface
            }
            if (!loaded) loadIso()
        } catch (error: Throwable) {
            fail("ISO 原生引擎初始化失败：${sanitizeError(error.message ?: error.javaClass.simpleName)}")
        }
    }

    private fun initialize() {
        if (!MPVLib.ensureLoaded(appContext)) {
            throw IllegalStateException(MPVLib.getLoadError()?.message ?: "设备 ABI 不受支持")
        }
        if (!MPVLib.tryCreate(appContext)) throw IllegalStateException("原生播放上下文正在被占用")
        setOption("config", "no")
        setOption("vo", "gpu")
        setOption("gpu-context", "android")
        setOption("opengl-es", "yes")
        setOption("hwdec", "mediacodec-copy")
        setOption("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
        setOption("ao", "audiotrack")
        setOption("audio-set-media-role", "yes")
        setOption("cache", "yes")
        setOption("cache-on-disk", "no")
        setOption("cache-pause", "yes")
        setOption("cache-pause-initial", "yes")
        setOption("cache-pause-wait", "1.0")
        setOption("demuxer-thread", "yes")
        setOption("demuxer-seekable-cache", "auto")
        setOption("demuxer-max-bytes", (128L * 1024 * 1024).toString())
        setOption("demuxer-max-back-bytes", (32L * 1024 * 1024).toString())
        setOption("sub-ass", "yes")
        setOption("embeddedfonts", "yes")
        setOption("sub-fix-timing", "yes")
        setOption("input-default-bindings", "yes")
        setOption("tls-verify", "yes")
        setOption("msg-level", "all=warn")
        MPVLib.init()
        initialized = true
        MPVLib.addObserver(this)
        MPVLib.setPropertyString("idle", "yes")
        audible.claim()
        MPVLib.setPropertyBoolean("pause", false)
        observe("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        observe("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
        observe("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        observe("paused-for-cache", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        observe("seekable", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
        observe("chapter", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        observe("chapters", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        observe("cache-buffering-state", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        observe("track-list/count", MPVLib.MpvFormat.MPV_FORMAT_INT64)
        observe("aid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
        observe("sid", MPVLib.MpvFormat.MPV_FORMAT_STRING)
        diagnosticsFlow.update { it.copy(nativeAbi = MPVLib.getLoadedAbi()) }
    }

    private fun loadIso(positionMs: Long = startPositionMs) {
        MPVLib.setPropertyBoolean("pause", !desiredPlaying)
        isoUri = if (sourceUrl.startsWith("shadow-smb://")) {
            val repository = networkStorageRepository ?: throw IllegalStateException("SMB ISO 数据源未初始化")
            IsoSessionManager.create(SmbIsoRandomAccessSource(sourceUrl, repository))
        } else {
            IsoSessionManager.configure(playbackClient)
            IsoSessionManager.create(sourceUrl, sourceHeaders)
        }
        val start = positionMs.takeIf { it > 0 }?.let {
            "start=${String.format(Locale.US, "%.3f", it / 1000.0)}"
        }
        val command = if (start == null) {
            arrayOf("loadfile", requireNotNull(isoUri), "replace")
        } else {
            arrayOf("loadfile", requireNotNull(isoUri), "replace", "-1", start)
        }
        try {
            val result = MPVLib.command(command)
            if (result < 0) throw IllegalStateException("mpv loadfile 返回 $result")
        } catch (error: Throwable) {
            IsoSessionManager.closeUri(isoUri)
            throw error
        }
        loaded = true
        startProgressLoop()
    }

    private fun refreshNativeState(includeTracks: Boolean = true) {
        if (!initialized || closed.get()) return
        val position = nativeDouble("time-pos", stateFlow.value.positionMs / 1000.0)
        val duration = nativeDouble("duration", stateFlow.value.durationMs / 1000.0)
        stateFlow.update {
            it.copy(
                positionMs = (position * 1000).toLong().coerceAtLeast(0L),
                durationMs = maxOf(it.durationMs, (duration * 1000).toLong()),
                isPlaying = !nativeBoolean("pause", !it.isPlaying),
                isBuffering = nativeBoolean("paused-for-cache", it.isBuffering),
                isSeekable = nativeBoolean("seekable", it.isSeekable),
                chapterIndex = nativeInt("chapter", it.chapterIndex),
                chapterCount = nativeInt("chapters", it.chapterCount),
            )
        }
        if (includeTracks) refreshTracks()
        diagnosticsFlow.update {
            it.copy(
                videoCodec = nativeString("video-codec", it.videoCodec),
                audioCodec = nativeString("audio-codec", it.audioCodec),
                hardwareDecoder = nativeString("hwdec-current", it.hardwareDecoder),
                source = IsoSessionManager.stats(isoUri),
            )
        }
    }

    private fun refreshTracks() {
        if (!initialized || closed.get()) return
        val audio = mutableListOf<IsoTrack>()
        val subtitles = mutableListOf<IsoTrack>()
        var selectedAudio = -1
        var selectedSubtitle = -1
        val count = nativeInt("track-list/count", 0).coerceIn(0, 128)
        repeat(count) { index ->
            val prefix = "track-list/$index/"
            val type = nativeString(prefix + "type", null)
            if (type != "audio" && type != "sub") return@repeat
            val id = nativeInt(prefix + "id", -1)
            val language = nativeString(prefix + "lang", null)
            val title = nativeString(prefix + "title", null)
            val name = listOfNotNull(title, language).distinct().joinToString(" · ").ifBlank { "$type $id" }
            val selected = nativeBoolean(prefix + "selected", false)
            when (type) {
                "audio" -> {
                    audio += IsoTrack(id, name)
                    if (selected) selectedAudio = id
                }
                "sub" -> {
                    subtitles += IsoTrack(id, name)
                    if (selected) selectedSubtitle = id
                }
            }
        }
        stateFlow.update {
            it.copy(
                audioTracks = audio,
                selectedAudioTrack = selectedAudio,
                subtitleTracks = subtitles,
                selectedSubtitleTrack = selectedSubtitle,
            )
        }
    }

    private fun startProgressLoop() {
        if (progressJob?.isActive == true) return
        progressJob = scope.launch {
            var reportCountdown = 0
            while (isActive && !closed.get()) {
                delay(1_000L)
                if (stateFlow.value.playbackStarted) reportCountdown++
                // Load, restart and track-change callbacks refresh the list immediately. Keep a
                // periodic fallback without querying every track over JNI on every UI tick.
                val reportDue = reportCountdown >= 10
                refreshNativeState(includeTracks = reportDue)
                if (reportDue) {
                    reportCountdown = 0
                    reportCurrent(PlaybackEvent.TIME_UPDATE)
                }
            }
        }
    }

    private fun reportCurrent(event: PlaybackEvent) {
        reporter?.report(event, stateFlow.value)
    }

    private fun setOption(name: String, value: String) {
        // The bundled MPV is feature-rich, but keep optional tuning forward-compatible with
        // future native bundles. Failure to create/init/load the context remains fatal.
        runCatching { MPVLib.setOptionString(name, value) }
    }

    private fun observe(name: String, format: Int) {
        MPVLib.observeProperty(name, format)
    }

    private fun nativeString(name: String, fallback: String?): String? =
        runCatching { MPVLib.getPropertyString(name) }.getOrNull() ?: fallback

    private fun nativeInt(name: String, fallback: Int): Int =
        runCatching { MPVLib.getPropertyInt(name) }.getOrNull() ?: fallback

    private fun nativeDouble(name: String, fallback: Double): Double =
        runCatching { MPVLib.getPropertyDouble(name) }.getOrNull() ?: fallback

    private fun nativeBoolean(name: String, fallback: Boolean): Boolean =
        runCatching { MPVLib.getPropertyBoolean(name) }.getOrNull() ?: fallback

    private fun fail(message: String) {
        stateFlow.update { it.copy(isPlaying = false, isBuffering = false, error = message) }
        diagnosticsFlow.update { it.copy(lastError = message, source = IsoSessionManager.stats(isoUri)) }
        onTerminalError(stateFlow.value.positionMs, message)
    }

    private fun sanitizeError(message: String): String = redactedValues
        .filter(String::isNotBlank)
        .fold(message) { current, value -> current.replace(value, "<敏感信息>") }
        .replace(Regex("(?:https?|shadow-smb|webhtv-dvdiso)://\\S+", RegexOption.IGNORE_CASE), "<地址>")
}

private class SmbIsoRandomAccessSource(
    private val url: String,
    private val repository: NetworkStorageRepository,
) : IsoRandomAccessSource {
    @Volatile private var closed = false
    @Volatile private var sourceLength = -1L
    @Volatile private var mutableStats = IsoSourceStats(upstreamHost = "SMB")

    @Synchronized
    override fun length(): Long {
        ensureOpen()
        if (sourceLength >= 0) return sourceLength
        try {
        repository.openSmbResource(url, 0).use { handle ->
            sourceLength = handle.remainingLength ?: throw IOException("SMB ISO 缺少文件大小")
        }
        } catch (error: IOException) {
            mutableStats = mutableStats.copy(lastError = "SMB ISO 连接失败", recoverableNetworkFailure =
                (error as? com.shadow.media.network.NetworkStorageFailureException)?.kind == com.shadow.media.network.NetworkStorageFailure.TRANSPORT)
            throw error
        }
        mutableStats = mutableStats.copy(totalBytes = sourceLength)
        return sourceLength
    }

    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        ensureOpen()
        require(offset >= 0 && bufferOffset >= 0 && length >= 0 && bufferOffset + length <= buffer.size)
        val requested = minOf(length.toLong(), (length() - offset).coerceAtLeast(0L)).toInt()
        if (requested == 0) return 0
        return try {
            var read = 0
            repository.openSmbResource(url, offset).use { handle ->
                while (read < requested) {
                    val count = handle.read(buffer, bufferOffset + read, requested - read)
                    if (count < 0) break
                    if (count == 0) throw IOException("SMB ISO 返回空读取")
                    read += count
                }
            }
            if (read != requested) throw IOException("SMB ISO 数据不完整：期望 $requested，实际 $read")
            synchronized(this) {
                mutableStats = mutableStats.copy(
                    requestCount = mutableStats.requestCount + 1,
                    totalBytes = sourceLength,
                    lastOffset = offset,
                    lastLength = read,
                    lastError = null,
                    recoverableNetworkFailure = false,
                )
            }
            read
        } catch (error: IOException) {
            synchronized(this) { mutableStats = mutableStats.copy(lastError = "SMB ISO 读取失败", recoverableNetworkFailure =
                (error as? com.shadow.media.network.NetworkStorageFailureException)?.kind == com.shadow.media.network.NetworkStorageFailure.TRANSPORT) }
            throw error
        }
    }

    override fun stats(): IsoSourceStats = mutableStats

    override fun close() {
        closed = true
    }

    private fun ensureOpen() {
        if (closed) throw IOException("SMB ISO 数据源已关闭")
    }
}

private fun embyIsoClient(session: EmbySession, clientIdentity: ClientIdentity): OkHttpClient =
    OkHttpClient.Builder().addInterceptor(com.shadow.media.network.OfflineModeInterceptor())
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .addNetworkInterceptor(
            ScopedPlaybackHeadersInterceptor(
                PlaybackHeaderPolicy(session.serverUrl.toHttpUrl(), session, clientIdentity)
            )
        )
        .build()

private fun externalIsoClient(credentialOrigin: String?): OkHttpClient {
    val origin = credentialOrigin?.toHttpUrlOrNull()
    return OkHttpClient.Builder().addInterceptor(com.shadow.media.network.OfflineModeInterceptor())
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val scoped = if (origin != null && !request.url.sameOriginAsIso(origin)) {
                request.newBuilder().removeHeader("Authorization").removeHeader("Cookie").build()
            } else request
            chain.proceed(scoped)
        }
        .build()
}

private fun okhttp3.HttpUrl.sameOriginAsIso(other: okhttp3.HttpUrl): Boolean =
    scheme == other.scheme && host == other.host && port == other.port
