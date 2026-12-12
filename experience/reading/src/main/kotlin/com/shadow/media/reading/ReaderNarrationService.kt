@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)
package com.shadow.media.reading

import com.shadow.media.library.novelRowOffset
import android.app.*
import android.content.*
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.shadow.media.library.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.readium.r2.shared.publication.Locator
import org.readium.r2.shared.publication.Publication
import org.readium.r2.shared.publication.services.content.Content
import org.readium.r2.shared.publication.services.content.content

internal data class NarrationState(
    val assetId: String? = null, val locator: String? = null, val title: String = "",
    val playing: Boolean = false, val error: String? = null, val speed: Float = 1f,
    val voices: List<Pair<String, String>> = emptyList(), val voice: String? = null,
    val stopAtChapter: Boolean = false, val deadline: Long? = null,
)

/** Owns speech independently of either reader Activity, including the media session and progress. */
class ReaderNarrationService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var library: LibraryRepository
    private lateinit var novel: NovelRepository
    private lateinit var source: NativeTextSource
    private lateinit var speech: ReadAloud
    private lateinit var media: MediaSession
    private var destroying = false
    private var job: Job? = null
    private var timer: Job? = null
    private var idle: Job? = null
    private var publication: Publication? = null
    private var chapter: NativeTextChapter? = null
    private var writer: ProgressSession? = null
    private val wakeLock by lazy {
        getSystemService(android.os.PowerManager::class.java).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "shadow:readerSpeech").apply { setReferenceCounted(false) }
    }
    private var resumeKey: String? = null
    private var offset = 0
    private var pendingRange: JSONObject? = null
    private var epubText: String? = null
    private var epubBase: Locator? = null
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { pause() }
    }
    internal inner class NarrationBinder : android.os.Binder() {
        val token get() = media.sessionToken
    }
    override fun onBind(intent: Intent?): IBinder = NarrationBinder()
    override fun onCreate() {
        super.onCreate()
        library = LibraryRepository(this); novel = NovelRepository(this, library); source = NativeTextSource(library, novel)
        val saved = getSharedPreferences("reader_narration", MODE_PRIVATE)
        if (snapshot.value.assetId == null) saved.getString("last_asset", null)?.let { asset ->
            snapshot.value = NarrationState(assetId = asset, locator = saved.getString(asset, null),
                speed = saved.getFloat("speed", 1f), voice = saved.getString("voice", null))
        }
        speech = ReadAloud(this) { pause() }
        media = MediaSession(this, "ReaderNarration").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (snapshot.value.assetId != null) command(this@ReaderNarrationService, PLAY) }
                override fun onPlayFromMediaId(mediaId: String?, extras: android.os.Bundle?) {
                    if (mediaId == null || mediaId.length > 256) return
                    scope.launch {
                        if (!resumeBook(this@ReaderNarrationService, novel, mediaId)) {
                            media.setPlaybackState(PlaybackState.Builder().setState(PlaybackState.STATE_ERROR, 0, 0f)
                                .setErrorMessage("本机找不到可朗读的章节，请检查下载").build())
                        }
                    }
                }
                override fun onPause() { pause() }
                override fun onStop() { finishPlayback() }
                override fun onSkipToNext() { step(1) }
                override fun onSkipToPrevious() { step(-1) }
            })
            isActive = false
        }
        updateTransport()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "阅读朗读", NotificationManager.IMPORTANCE_LOW))
        val filter = IntentFilter(android.media.AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(noisy, filter, RECEIVER_NOT_EXPORTED)
        else { @Suppress("DEPRECATION") registerReceiver(noisy, filter) }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        media.isActive = true
        // Foreground ownership is established before requesting audio focus.
        startForeground(NOTIFICATION, notification())
        when (intent?.action) {
            PLAY -> {
                val asset = intent.getStringExtra("asset")
                if (asset != null) {
                    pause()
                    publication?.close(); publication = null; chapter = null; writer = null; epubText = null; epubBase = null; resumeKey = null
                    timer?.cancel()
                    snapshot.value = NarrationState(assetId = asset, locator = intent.getStringExtra("locator"), speed = snapshot.value.speed, voice = snapshot.value.voice, stopAtChapter = snapshot.value.stopAtChapter, deadline = snapshot.value.deadline)
                }
                val minutes = intent.getIntExtra("commute_minutes", 0)
                if (minutes > 0) snapshot.value = snapshot.value.copy(stopAtChapter = false,
                    deadline = SystemClock.elapsedRealtime() + minutes * 60000L)
                play()
            }
            PAUSE -> pause()
            STOP -> finishPlayback()
            NEXT -> step(1)
            PREVIOUS -> step(-1)
            OPTIONS -> {
                val value = snapshot.value
                val speed = intent.getFloatExtra("speed", value.speed).coerceIn(.5f, 3f)
                val voice = intent.getStringExtra("voice") ?: value.voice
                snapshot.value = value.copy(speed = speed, voice = voice,
                    stopAtChapter = intent.getBooleanExtra("chapter", value.stopAtChapter))
                speech.speed = speed; speech.voiceName = voice
                getSharedPreferences("reader_narration", MODE_PRIVATE).edit().putFloat("speed", speed).putString("voice", voice).apply()
                if (intent.hasExtra("minutes")) {
                    val minutes = intent.getIntExtra("minutes", 0).coerceIn(0, 480)
                    snapshot.value = snapshot.value.copy(deadline = if (minutes == 0) null else SystemClock.elapsedRealtime() + minutes * 60_000L)
                    armTimer()
                }
                updateNotification()
                if (snapshot.value.assetId == null) stopSelf()
            }
            else -> { pause(); stopSelf() }
        }
        return START_NOT_STICKY
    }
    private fun armTimer() {
        timer?.cancel()
        val remaining = snapshot.value.deadline?.minus(SystemClock.elapsedRealtime()) ?: return
        if (remaining <= 0) { snapshot.value = snapshot.value.copy(deadline = null); return }
        timer = scope.launch { delay(remaining); snapshot.value = snapshot.value.copy(deadline = null); pause() }
    }
    private fun play() {
        if (snapshot.value.playing || snapshot.value.assetId == null) return
        idle?.cancel()
        armTimer()
        val previous = job
        wakeLock.acquire(10 * 60_000L)
        snapshot.value = snapshot.value.copy(playing = true, error = null)
        updateNotification()
        job = scope.launch {
            previous?.join()
            snapshot.value = snapshot.value.copy(playing = true)
            updateNotification()
            var syncNovel = false
            try {
                while (isActive) {
                    val state = snapshot.value
                    val item = requireNotNull(library.dao.asset(requireNotNull(state.assetId))) { "图书已移除" }
                    val pub = novel.dao.publication(item.id)
                    resumeKey = narrationBookKey(item.id, pub)
                    writer = writer ?: ProgressWriter.begin(library, item).also { activeSession = item.id to it }
                    speech.speed = state.speed; speech.voiceName = state.voice
                    if (item.format == "txt" || pub != null) {
                        val locator = state.locator?.let(::JSONObject)
                        val current = chapter ?: source.chapter(item, pub, locator?.optString("href")).also {
                            offset = it.restore(locator); chapter = it
                        }
                        if (pub != null) {
                            novel.beginReading(pub, current.locator(offset))
                            syncNovel = true
                        }
                        val beganBeforeEnd = offset < current.text.length
                        speech.readText(current.text, offset, onRange = { point ->
                            trackRange(point, current.locator(point))
                        }) { point ->
                            offset = point
                            val locator = current.locator(point)
                            publish(item.id, current.ref.title, locator.toString())
                            saveProgress(locator)
                        }
                        offset = current.text.length
                        val finished = current.locator(offset)
                        ProgressWriter.save(library, requireNotNull(writer), "text", finished,
                            (current.ref.rowOffset + 1.0) / current.total.coerceAtLeast(1),
                            pub == null && current.ref.ordinal == current.total - 1)
                        publish(item.id, current.ref.title, finished.toString())
                        if (snapshot.value.stopAtChapter && beganBeforeEnd) break
                        val next = nextChapter(item, pub, current) ?: break
                        ProgressWriter.flush()
                        val prepared = if (pub == null) item else novel.cachedChapter(pub.scope, pub.workId, pub.versionId, next.id)?.asset
                            ?: novel.prepare(novel.connection(pub.scope), pub.workId, pub.versionId, next.id).asset
                        chapter = null; writer = null
                        snapshot.value = snapshot.value.copy(assetId = prepared.id, locator = JSONObject().put("href", next.href).toString())
                    } else {
                        val book = publication ?: ReadiumEngineAdapter(this@ReaderNarrationService).open(library.localFile(item)).also { publication = it }
                        val saved = state.locator?.let(::JSONObject)
                        val initial = saved?.let { Locator.fromJSON(it.optJSONObject("speech_base") ?: it) }
                        val iterator = requireNotNull(book.content(initial)) { "本书无法提取正文" }.iterator()
                        var first = true
                        var reachedEnd = true
                        var spoke = false
                        var initialHref = initial?.href
                        while (iterator.hasNext()) {
                            val element = iterator.next() as? Content.TextElement ?: continue
                            if (element.text.isBlank()) continue
                            if (initialHref == null) initialHref = element.locator.href
                            if (element.locator.href != initialHref) {
                                if (snapshot.value.stopAtChapter && spoke) { reachedEnd = false; break }
                                initialHref = element.locator.href
                            }
                            epubText = element.text; epubBase = element.locator
                            val start = if (first) saved?.optInt("speech_offset", 0) ?: 0 else 0
                            first = false
                            fun speechLocator(point: Int): JSONObject {
                                val end = narrationSentenceStep(element.text, point, 1)
                                val locator = element.locator.toJSON()
                                locator.put("text", JSONObject().put("before", element.text.take(point).takeLast(80))
                                    .put("highlight", element.text.substring(point, end)).put("after", element.text.drop(end).take(80)))
                                return locator.put("speech_offset", point).put("speech_base", element.locator.toJSON())
                            }
                            speech.readText(element.text, start, onRange = { point ->
                                trackRange(point, speechLocator(point))
                            }) { point ->
                                spoke = true
                                offset = point
                                val locator = speechLocator(point)
                                publish(item.id, element.locator.title ?: item.title, locator.toString())
                                saveProgress(locator)
                            }
                            offset = element.text.length
                            snapshot.value.locator?.let { raw ->
                                publish(item.id, snapshot.value.title, JSONObject(raw).put("speech_offset", offset).toString())
                            }
                        }
                        if (reachedEnd) snapshot.value.locator?.let { savedLocation ->
                            val finished = JSONObject(savedLocation)
                            finished.optJSONObject("locations")?.put("totalProgression", 1.0)
                            ProgressWriter.save(library, requireNotNull(writer), "epub", finished, 1.0, true)
                            publish(item.id, snapshot.value.title, finished.toString())
                        }
                        break
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { snapshot.value = snapshot.value.copy(error = e.message ?: "朗读失败，请检查系统语音") }
            finally {
                if (coroutineContext[Job] == job) {
                    savePendingRange()
                    snapshot.value = snapshot.value.copy(playing = false)
                    if (wakeLock.isHeld) wakeLock.release()
                    updateNotification()
                    idle?.cancel()
                    idle = scope.launch { delay(5 * 60_000L); finishPlayback() }
                }
                // Pause cancels this job too. Flush once and only enqueue remote work for Novel sessions.
                withContext(NonCancellable) {
                    ProgressWriter.flush()
                    if (syncNovel) NovelRepository.schedule(this@ReaderNarrationService)
                }
            }
        }
    }
    private suspend fun nextChapter(item: com.shadow.media.database.LibraryAssetEntity, pub: com.shadow.media.database.NovelPublicationEntity?, current: NativeTextChapter): NativeChapterRef? {
        if (pub == null) return source.local(item).getOrNull(current.ref.rowOffset + 1)?.ref
        val row = novel.adjacentChapter(pub, current.ref.rowOffset, 1) ?: return null
        val id = row.getString("id")
        return NativeChapterRef(id, row.optString("title"), row.getInt("ordinal"), "chapters/$id.xhtml", rowOffset = row.novelRowOffset())
    }
    // Keep word callbacks in memory. Only checkpoint them when playback is interrupted mid-sentence.
    private fun trackRange(point: Int, locator: JSONObject) {
        if (point <= offset) return
        offset = point
        pendingRange = locator
        snapshot.value = snapshot.value.copy(locator = locator.toString())
    }
    private fun saveProgress(locator: JSONObject) {
        val session = requireNotNull(writer)
        val current = chapter
        if (current == null) {
            ProgressWriter.save(library, session, "epub", locator, epubBase?.locations?.totalProgression ?: 0.0)
        } else {
            val fraction = (current.ref.rowOffset + offset.toDouble() / current.text.length.coerceAtLeast(1)) / current.total.coerceAtLeast(1)
            ProgressWriter.save(library, session, "text", locator, fraction)
        }
    }
    private fun savePendingRange() {
        val locator = pendingRange ?: return
        saveProgress(locator)
        rememberLocation(requireNotNull(snapshot.value.assetId), locator.toString())
    }
    private fun publish(asset: String, title: String, locator: String) {
        wakeLock.acquire(10 * 60_000L)
        snapshot.value = snapshot.value.copy(assetId = asset, locator = locator, title = title,
            voices = speech.availableVoices.map { it.name to it.locale.displayName })
        rememberLocation(asset, locator)
        updateNotification()
    }
    private fun rememberLocation(asset: String, locator: String) {
        pendingRange = null
        getSharedPreferences("reader_narration", MODE_PRIVATE).edit().apply {
            putString("last_asset", asset); putString(asset, locator)
            resumeKey?.let { putString("resume:" + it, JSONObject().put("asset", asset).put("locator", JSONObject(locator)).toString()) }
        }.apply()
    }
    private fun step(direction: Int) {
        pause()
        fun shift() {
            val text = chapter?.text ?: epubText ?: return
            offset = narrationSentenceStep(text, offset, direction)
            val location = chapter?.locator(offset) ?: epubBase?.toJSON()?.put("speech_base", epubBase?.toJSON())?.put("speech_offset", offset) ?: return
            snapshot.value = snapshot.value.copy(locator = location.toString())
            play()
        }
        if (chapter != null || epubText != null) { shift(); return }
        val previous = job
        job = scope.launch {
            previous?.join()
            try {
                val state = snapshot.value
                val item = state.assetId?.let { library.dao.asset(it) } ?: return@launch
                val pub = novel.dao.publication(item.id)
                val saved = state.locator?.let(::JSONObject)
                if (item.format == "txt" || pub != null) {
                    chapter = source.chapter(item, pub, saved?.optString("href"))
                    offset = requireNotNull(chapter).restore(saved)
                } else {
                    val book = publication ?: ReadiumEngineAdapter(this@ReaderNarrationService).open(library.localFile(item)).also { publication = it }
                    val initial = saved?.let { Locator.fromJSON(it.optJSONObject("speech_base") ?: it) }
                    val content = requireNotNull(book.content(initial)).iterator()
                    while (content.hasNext()) {
                        val element = content.next() as? Content.TextElement ?: continue
                        if (element.text.isBlank()) continue
                        epubText = element.text; epubBase = element.locator; offset = saved?.optInt("speech_offset", 0) ?: 0
                        break
                    }
                }
                shift()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { snapshot.value = snapshot.value.copy(error = e.message ?: "无法恢复朗读位置"); updateNotification() }
        }
    }
    private fun pause() {
        savePendingRange()
        job?.cancel(); speech.stop()
        if (wakeLock.isHeld) wakeLock.release()
        snapshot.value = snapshot.value.copy(playing = false)
        updateNotification()
        idle?.cancel()
        idle = scope.launch { delay(5 * 60_000L); finishPlayback() }
    }
    private fun finishPlayback() {
        snapshot.value = snapshot.value.copy(deadline = null)
        pause(); timer?.cancel(); idle?.cancel()
        media.isActive = false
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    private fun action(name: String): PendingIntent = PendingIntent.getService(this, name.hashCode(),
        Intent(this, ReaderNarrationService::class.java).setAction(name), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun notification(): Notification {
        val state = snapshot.value
        val native = chapter != null || runCatching { state.locator?.let(::JSONObject)?.has("native_text") == true }.getOrDefault(false)
        val target = if (native) NativeTextReaderActivity::class.java else ReaderActivity::class.java
        val open = PendingIntent.getActivity(this, 0, Intent(this, target).putExtra("assetId", state.assetId)
            .putExtra("novelLocator", state.locator), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        media.setSessionActivity(open)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(state.title.ifBlank { "阅读朗读" }).setContentText(state.error ?: if (state.playing) "正在朗读" else "已暂停")
            .setContentIntent(open).setOngoing(state.playing).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous, "上一句", action(PREVIOUS)).build())
            .addAction(Notification.Action.Builder(if (state.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (state.playing) "暂停" else "继续", action(if (state.playing) PAUSE else PLAY)).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next, "下一句", action(NEXT)).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "结束", action(STOP)).build())
            .setStyle(Notification.MediaStyle().setMediaSession(media.sessionToken).setShowActionsInCompactView(0, 1, 2)).build()
    }
    private fun updateTransport() {
        val state = snapshot.value
        media.setPlaybackState(PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)
            .setState(if (state.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, 0, if (state.playing) state.speed else 0f).build())
        media.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, state.title).build())
    }
    private fun updateNotification() {
        if (!::media.isInitialized || destroying) return
        updateTransport()
        // Update the existing foreground media notification with the same ownership.
        startForeground(NOTIFICATION, notification())
    }
    override fun onDestroy() {
        destroying = true
        savePendingRange()
        unregisterReceiver(noisy); job?.cancel(); timer?.cancel(); idle?.cancel()
        if (wakeLock.isHeld) wakeLock.release()
        speech.close(); media.release(); publication?.close(); scope.cancel()
        snapshot.value = snapshot.value.copy(playing = false, deadline = snapshot.value.deadline.takeIf { snapshot.value.assetId == null })
        activeSession = null
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "reader-narration"
        private const val NOTIFICATION = 7319
        const val PLAY = "reader.play"
        const val PAUSE = "reader.pause"
        const val STOP = "reader.stop"
        const val NEXT = "reader.next"
        const val PREVIOUS = "reader.previous"
        const val OPTIONS = "reader.options"
        internal var activeSession: Pair<String, ProgressSession>? = null
            private set
        private val snapshot = MutableStateFlow(NarrationState())
        internal val state = snapshot.asStateFlow()
        suspend fun resumeBook(context: Context, novel: NovelRepository, assetId: String, minutes: Int = 0): Boolean {
            return try {
                val target = novel.localBookTarget(assetId)?.takeIf { it.asset.narratable() } ?: return false
                command(context, PLAY, target.asset.id, target.locator) { putExtra("commute_minutes", minutes.coerceIn(0, 240)) }
                true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
        }
        internal fun command(context: Context, action: String, asset: String? = null, locator: String? = null, options: Intent.() -> Unit = {}) {
            val intent = Intent(context, ReaderNarrationService::class.java).setAction(action).apply {
                if (asset != null) putExtra("asset", asset)
                if (locator != null) putExtra("locator", locator)
                options()
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
internal fun narrationSentenceStep(text: String, offset: Int, direction: Int): Int {
    val point = safeTextOffset(text, offset)
    val boundaries = charArrayOf('。', '！', '？', '\n', '.', '!', '?')
    return if (direction > 0) text.indexOfAny(boundaries, point).let { if (it < 0) text.length else it + 1 }
    else if (point <= 1) 0 else text.lastIndexOfAny(boundaries, point - 2).let { if (it < 0) 0 else it + 1 }
}

internal fun narrationBookKey(assetId: String, publication: com.shadow.media.database.NovelPublicationEntity?): String =
    publication?.let { LibraryRepository.digest(it.scope + ":" + it.workId) } ?: assetId
