@file:OptIn(org.readium.r2.shared.ExperimentalReadiumApi::class)
package com.shadow.media.reading

import android.app.*
import android.content.*
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.shadow.media.library.*
import com.shadow.media.library.novelRowOffset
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
    val session: Long? = null,
    val listeningMs: Long? = null, val chaptersRemaining: Int? = null,
    val book: String = "", val dialogueVoice: String? = null,
)

/** Reserve before asynchronous book lookup. A stop or a newer request invalidates the old result. */
internal class NarrationRequests {
    private val sequence = java.util.concurrent.atomic.AtomicLong()
    fun reserve() = sequence.incrementAndGet()
    fun current(ticket: Long) = sequence.get() == ticket
    fun claim(ticket: Long) = sequence.compareAndSet(ticket, ticket + 1)
}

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
    private var speaking = false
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
    private var epubSentences: SpeechSentences? = null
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
        snapshot.value = snapshot.value.copy(dialogueVoice = saved.getString("dialogue", null))
        speech = ReadAloud(this) { pause() }
        media = MediaSession(this, "ReaderNarration").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (snapshot.value.assetId != null) command(this@ReaderNarrationService, PLAY) }
                override fun onPlayFromMediaId(mediaId: String?, extras: android.os.Bundle?) {
                    if (mediaId == null || mediaId.length > 256) return
                    val ticket = requests.reserve()
                    scope.launch {
                        if (!resumeBook(this@ReaderNarrationService, novel, mediaId, ticket = ticket) && requests.current(ticket)) {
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
        val issued = intent?.hasExtra("speech_request") == true
        if (issued && intent.action == PLAY && !requests.current(intent.getLongExtra("speech_request", -1L))) {
            if (!snapshot.value.playing && job?.isActive != true && idle?.isActive != true) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            PLAY -> {
                val asset = intent.getStringExtra("asset")
                if (asset != null) {
                    pause(cancelRequests = false)
                    val key = intent.getStringExtra("book_key")
                    snapshot.value = snapshot.value.forTarget(asset, intent.getStringExtra("locator"), key != null && key == resumeKey)
                    publication?.close(); publication = null; chapter = null; writer = null; epubSentences = null; epubBase = null; resumeKey = key
                    activeSession = null
                    timer?.cancel()
                }
                val minutes = intent.getIntExtra("commute_minutes", 0)
                if (minutes > 0) snapshot.value = snapshot.value.withoutTimers()
                    .withMinutes(minutes, listening = false, speaking = false, now = SystemClock.elapsedRealtime())
                play()
            }
            PAUSE -> pause(cancelRequests = !issued)
            STOP -> finishPlayback(cancelRequests = !issued)
            NEXT -> step(1, cancelRequests = !issued)
            PREVIOUS -> step(-1, cancelRequests = !issued)
            OPTIONS -> {
                val value = snapshot.value
                val speed = intent.getFloatExtra("speed", value.speed).coerceIn(.5f, 3f)
                val voice = if (intent.hasExtra("voice")) intent.getStringExtra("voice")?.takeIf(String::isNotBlank) else value.voice
                val dialogue = if (intent.hasExtra("dialogue")) intent.getStringExtra("dialogue")?.takeIf(String::isNotBlank) else value.dialogueVoice
                speech.dialogueVoice = dialogue
                var options = value.copy(speed = speed, voice = voice, dialogueVoice = dialogue)
                if (intent.hasExtra("chapter")) options = options.withChapters(if (intent.getBooleanExtra("chapter", false)) 1 else 0)
                if (intent.hasExtra("chapters")) options = options.withChapters(intent.getIntExtra("chapters", 0))
                if (intent.hasExtra("minutes")) options = options.withMinutes(intent.getIntExtra("minutes", 0),
                    intent.getBooleanExtra("listening", false), speaking, SystemClock.elapsedRealtime())
                snapshot.value = options
                speech.speed = speed; speech.voiceName = voice
                getSharedPreferences("reader_narration", MODE_PRIVATE).edit {
                    putFloat("speed", speed)
                    putString("voice", voice)
                    putString("dialogue", dialogue)
                }
                if (intent.hasExtra("minutes")) armTimer()
                updateNotification()
                if (snapshot.value.assetId == null) stopSelf()
            }
            else -> { pause(); stopSelf() }
        }
        return START_NOT_STICKY
    }
    private fun speechChanged(active: Boolean) {
        if (speaking == active) return
        speaking = active
        val old = snapshot.value
        val updated = old.withSpeech(active, SystemClock.elapsedRealtime())
        if (updated != old) {
            snapshot.value = updated
            armTimer()
        }
    }
    private fun continueAfterChapter(natural: Boolean): Boolean {
        val (updated, proceed) = snapshot.value.afterChapter(natural, SystemClock.elapsedRealtime())
        snapshot.value = updated
        return proceed
    }
    private fun armTimer(): Boolean {
        timer?.cancel()
        timer = null
        speech.stopAt = snapshot.value.deadline
        val remaining = snapshot.value.deadline?.minus(SystemClock.elapsedRealtime()) ?: return true
        if (remaining <= 0) {
            snapshot.value = snapshot.value.copy(deadline = null, listeningMs = null)
            speech.stopAt = null
            pause()
            return false
        }
        timer = scope.launch {
            delay(remaining)
            if (timer === coroutineContext[Job]) armTimer()
        }
        return true
    }
    private fun play() {
        if (snapshot.value.playing || snapshot.value.assetId == null) return
        idle?.cancel()
        if (!armTimer()) return
        val previous = job
        wakeLock.acquire(10 * 60_000L)
        snapshot.value = snapshot.value.copy(playing = true, error = null, session = nextSession.incrementAndGet())
        updateNotification()
        job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            snapshot.value = snapshot.value.copy(playing = true)
            updateNotification()
            var syncNovel = false
            try {
                while (isActive) {
                    val state = snapshot.value
                    val ownerJob = coroutineContext[Job]
                    fun ownsSpeech(): Boolean = ownerJob?.isActive == true && job === ownerJob &&
                        snapshot.value.session == state.session && snapshot.value.assetId == state.assetId &&
                        snapshot.value.playing
                    val onSpeaking: (Boolean) -> Unit = { active ->
                        if (ownsSpeech()) speechChanged(active)
                    }
                    val item = requireNotNull(library.dao.asset(requireNotNull(state.assetId))) { "图书已移除" }
                    val pub = novel.dao.publication(item.id)
                    ensureActive()
                    if (snapshot.value.session != state.session || !armTimer()) break
                    snapshot.value = snapshot.value.copy(book = item.title)
                    resumeKey = narrationBookKey(item.id, pub)
                    if (writer == null) {
                        val session = ProgressWriter.begin(library, item)
                        if (!ownsSpeech()) break
                        writer = session
                        activeSession = item.id to session
                    }
                    speech.speed = state.speed; speech.voiceName = state.voice; speech.dialogueVoice = state.dialogueVoice
                    if (item.format == "txt" || pub != null) {
                        val locator = state.locator?.let(::JSONObject)
                        val current = chapter ?: source.chapter(item, pub, locator?.optString("href")).also {
                            ensureActive()
                            offset = it.restore(locator); chapter = it
                        }
                        if (pub != null) {
                            novel.beginReading(pub, current.locator(offset))
                            syncNovel = true
                        }
                        var spoke = false
                        val marks = ReaderAnnotations(this@ReaderNarrationService, readerBookSettingsKey(item.id, pub))
                        speech.readText(current.sentences, offset, voiceAt = marks.voices(current),
                            onCompleted = { span ->
                                if (ownsSpeech() && current.rulesWarning.isBlank()) {
                                    val start = current.canonicalOffset(span.first, end = true)
                                    val end = current.canonicalOffset(span.last + 1)
                                    if (end > start) marks.recordListening(current, start until end)
                                }
                            },
                            onSpeaking = onSpeaking, onRange = { point ->
                            if (ownsSpeech()) trackRange(point, current.locator(point))
                        }) { point ->
                            if (!ownsSpeech()) return@readText
                            spoke = true
                            offset = point
                            val locator = current.locator(point)
                            publish(item.id, current.ref.title, locator.toString())
                            saveProgress(locator)
                        }
                        if (!ownsSpeech()) break
                        offset = current.text.length
                        val finished = current.locator(offset)
                        if (spoke) ProgressWriter.save(library, requireNotNull(writer), "text", finished,
                            (current.ref.rowOffset + 1.0) / current.total.coerceAtLeast(1),
                            pub == null && current.ref.ordinal == current.total - 1)
                        publish(item.id, current.ref.title, finished.toString())
                        if (spoke && !continueAfterChapter(true)) break
                        val next = nextChapter(item, pub, current) ?: break
                        ProgressWriter.flush()
                        val prepared = if (pub == null) item else novel.cachedChapter(pub.scope, pub.workId, pub.versionId, next.id)?.asset
                            ?: novel.prepare(novel.connection(pub.scope), pub.workId, pub.versionId, next.id).asset
                        ensureActive()
                        if (!mayContinueNarration(snapshot.value, spoke, SystemClock.elapsedRealtime())) break
                        chapter = null; writer = null; activeSession = null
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
                                if (!continueAfterChapter(spoke)) { reachedEnd = false; break }
                                spoke = false
                                initialHref = element.locator.href
                            }
                            val sentences = SpeechSentences(element.text)
                            epubSentences = sentences; epubBase = element.locator
                            val start = if (first) saved?.optInt("speech_offset", 0) ?: 0 else 0
                            first = false
                            fun speechLocator(point: Int): JSONObject {
                                val end = sentences.step(point, 1)
                                val locator = element.locator.toJSON()
                                locator.put("text", JSONObject().put("before", element.text.take(point).takeLast(80))
                                    .put("highlight", element.text.substring(point, end)).put("after", element.text.drop(end).take(80)))
                                return locator.put("speech_offset", point).put("speech_base", element.locator.toJSON())
                            }
                            speech.readText(sentences, start, onSpeaking = onSpeaking, onRange = { point ->
                                if (ownsSpeech()) trackRange(point, speechLocator(point))
                            }) { point ->
                                if (!ownsSpeech()) return@readText
                                spoke = true
                                offset = point
                                val locator = speechLocator(point)
                                publish(item.id, element.locator.title ?: item.title, locator.toString())
                                saveProgress(locator)
                            }
                            if (!ownsSpeech()) break
                            offset = element.text.length
                            snapshot.value.locator?.let { raw ->
                                publish(item.id, snapshot.value.title, JSONObject(raw).put("speech_offset", offset).toString())
                            }
                        }
                        if (reachedEnd && ownsSpeech()) snapshot.value.locator?.let { savedLocation ->
                            continueAfterChapter(spoke)
                            val finished = JSONObject(savedLocation)
                            finished.optJSONObject("locations")?.put("totalProgression", 1.0)
                            ProgressWriter.save(library, requireNotNull(writer), "epub", finished, 1.0, true)
                            publish(item.id, snapshot.value.title, finished.toString())
                        }
                        break
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (isActive && coroutineContext[Job] === job)
                    snapshot.value = snapshot.value.copy(error = e.message ?: "朗读失败，请检查系统语音")
            }
            finally {
                if (coroutineContext[Job] == job) {
                    speechChanged(false)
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
        job?.start()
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
        getSharedPreferences("reader_narration", MODE_PRIVATE).edit {
            putString("last_asset", asset); putString(asset, locator)
            resumeKey?.let { putString("resume:" + it, JSONObject().put("asset", asset).put("locator", JSONObject(locator)).toString()) }
        }
    }
    private fun step(direction: Int, cancelRequests: Boolean = true) {
        val resume = snapshot.value.playing
        pause(cancelRequests)
        fun shift() {
            val sentences = chapter?.sentences ?: epubSentences ?: return
            offset = sentences.step(offset, direction)
            val location = chapter?.locator(offset) ?: epubBase?.toJSON()?.put("speech_base", epubBase?.toJSON())?.put("speech_offset", offset) ?: return
            snapshot.value = snapshot.value.copy(locator = location.toString(),
                session = snapshot.value.session ?: nextSession.incrementAndGet())
            snapshot.value.assetId?.let { rememberLocation(it, location.toString()) }
            updateNotification()
            if (resume) play()
        }
        if (chapter != null || epubSentences != null) { shift(); return }
        val previous = job
        job = scope.launch {
            previous?.join()
            try {
                val state = snapshot.value
                val item = state.assetId?.let { library.dao.asset(it) } ?: return@launch
                val pub = novel.dao.publication(item.id)
                resumeKey = narrationBookKey(item.id, pub)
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
                        epubSentences = SpeechSentences(element.text); epubBase = element.locator; offset = saved?.optInt("speech_offset", 0) ?: 0
                        break
                    }
                }
                ensureActive()
                shift()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { snapshot.value = snapshot.value.copy(error = e.message ?: "无法恢复朗读位置"); updateNotification() }
        }
    }
    private fun pause(cancelRequests: Boolean = true) {
        if (cancelRequests) requests.reserve()
        speechChanged(false)
        savePendingRange()
        job?.cancel(); speech.stop()
        if (wakeLock.isHeld) wakeLock.release()
        snapshot.value = snapshot.value.copy(playing = false)
        updateNotification()
        idle?.cancel()
        idle = scope.launch { delay(5 * 60_000L); finishPlayback() }
    }
    private fun finishPlayback(cancelRequests: Boolean = true) {
        snapshot.value = snapshot.value.withoutTimers().copy(session = null)
        pause(cancelRequests); timer?.cancel(); idle?.cancel()
        activeSession = null
        writer = null
        media.isActive = false
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
    }
    private fun action(name: String): PendingIntent = PendingIntent.getService(this, name.hashCode(),
        Intent(this, ReaderNarrationService::class.java).setAction(name), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    private fun notificationAction(icon: Int, label: String, command: String): Notification.Action =
        Notification.Action.Builder(Icon.createWithResource(this, icon), label, action(command)).build()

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
            .addAction(notificationAction(android.R.drawable.ic_media_previous, "上一句", PREVIOUS))
            .addAction(
                if (state.playing) notificationAction(android.R.drawable.ic_media_pause, "暂停", PAUSE)
                else notificationAction(android.R.drawable.ic_media_play, "继续", PLAY)
            )
            .addAction(notificationAction(android.R.drawable.ic_media_next, "下一句", NEXT))
            .addAction(notificationAction(android.R.drawable.ic_menu_close_clear_cancel, "结束", STOP))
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
        val state = snapshot.value
        snapshot.value = (if (state.assetId == null) state else state.withoutTimers()).copy(playing = false, session = null)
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
        private val nextSession = java.util.concurrent.atomic.AtomicLong()
        internal val requests = NarrationRequests()
        internal val state = snapshot.asStateFlow()
        internal suspend fun refreshOfflineVoices(context: Context) {
            val before = snapshot.value
            if (before.playing) return
            val voices = ReadAloud(context.applicationContext).use { it.offlineVoices() }
            currentCoroutineContext().ensureActive()
            val latest = snapshot.value
            if (latest.playing || latest.session != before.session) return
            val saved = context.getSharedPreferences("reader_narration", Context.MODE_PRIVATE)
            snapshot.value = latest.copy(voices = voices,
                speed = saved.getFloat("speed", latest.speed),
                voice = saved.getString("voice", latest.voice),
                dialogueVoice = saved.getString("dialogue", latest.dialogueVoice))
            check(voices.isNotEmpty()) { "没有找到已安装的离线音色" }
        }
        suspend fun resumeBook(context: Context, novel: NovelRepository, assetId: String, minutes: Int = 0,
            ticket: Long = requests.reserve()): Boolean {
            return try {
                val target = withTimeoutOrNull(15_000) { novel.localBookTarget(assetId) }
                    ?.takeIf { it.asset.narratable() } ?: return false
                currentCoroutineContext().ensureActive()
                command(context, PLAY, target.asset.id, target.locator, ticket) {
                    putExtra("commute_minutes", minutes.coerceIn(0, 240))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
        }
        internal fun command(context: Context, action: String, asset: String? = null, locator: String? = null,
            ticket: Long? = null, options: Intent.() -> Unit = {}): Boolean {
            val issued = if (ticket != null) {
                if (!requests.claim(ticket)) return false
                ticket + 1
            } else if (action != OPTIONS) requests.reserve() else null
            val intent = Intent(context, ReaderNarrationService::class.java).setAction(action).apply {
                if (issued != null) putExtra("speech_request", issued)
                if (asset != null) putExtra("asset", asset)
                if (locator != null) putExtra("locator", locator)
                options()
            }
            ContextCompat.startForegroundService(context, intent)
            return true
        }
    }
}
internal fun mayContinueNarration(state: NarrationState, finishedNaturally: Boolean, now: Long): Boolean =
    state.playing && !(finishedNaturally && state.stopAtChapter) && (state.deadline == null || now < state.deadline)

internal fun NarrationState.locationFor(expected: Long, asset: String, chapter: String): JSONObject? {
    if (session != expected || assetId != asset) return null
    return locator?.let(::JSONObject)?.takeIf { it.optJSONObject("native_text")?.optString("chapter_id") == chapter }
}

internal fun narrationBookKey(assetId: String, publication: com.shadow.media.database.NovelPublicationEntity?): String =
    publication?.let { LibraryRepository.digest(it.scope + ":" + it.workId + ":" + it.versionId) } ?: assetId
