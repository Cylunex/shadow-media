@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.shadow.media.audio

import androidx.core.content.edit
import androidx.core.net.toUri
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import androidx.media3.datasource.DataSource
import androidx.media3.session.*
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import com.shadow.media.database.*
import com.shadow.media.library.*
import com.shadow.media.playback.*
import com.shadow.media.model.AudioMode

/** One application-looper player owns the queue; the UI only issues controller commands. */
class AudiobookService : MediaLibraryService() {
    private val audible = com.shadow.media.model.PlaybackCoordinator.process.participant { if (::player.isInitialized) player.pause() }
    private lateinit var player: ExoPlayer
    private lateinit var library: LibraryRepository
    private lateinit var queueDao: AudioQueueDao
    private lateinit var musicDao: MusicDao
    private lateinit var queueWriter: AudioQueuePersistence.Writer
    private var queueEntries: List<AudioQueueEntryEntity>? = null
    private lateinit var tree: AudioLibraryTree
    private var session: MediaLibrarySession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var pausedAt = 0L
    private var recoveryEntry: String? = null
    private val recoveryController = PlaybackRecovery(scope, { !LibraryResources.offlineOnly },
        { VideoPreferenceStore.get(this).settings.value.retries }) { retryCurrentAudio() }
    private var networkMonitor: PlaybackNetworkMonitor? = null
    private fun retryCurrentAudio() {
        if (!::player.isInitialized || player.mediaItemCount == 0) return
        val index = player.currentMediaItemIndex
        val current = player.currentMediaItem ?: return
        val position = player.currentPosition.coerceAtLeast(0)
        val playing = player.playWhenReady
        val uri = current.localConfiguration?.uri ?: return
        // Rebuild the source and seek in media time. Retries must not accumulate query parameters.
        val fresh = uri.buildUpon().encodedQuery(uri.encodedQuery?.substringBefore("&retry="))
            .appendQueryParameter("retry", UUID.randomUUID().toString()).build()
        player.replaceMediaItem(index, current.buildUpon().setUri(fresh).build())
        player.prepare(); player.seekTo(position); player.playWhenReady = playing
    }
    private var sleepDeadline = 0L
    private var stopAfterTrack: String? = null
    private var chapterStop: Pair<String, Long>? = null
    private var chapterMessage: PlayerMessage? = null
    private var jumpToLastChapter: String? = null
    private var mode = AudioMode.AUDIOBOOK
    private val candidates = AudioCandidateSessions()
    private lateinit var listening: ListeningTracker
    private var initialized = false
    private var applyingQueue = false
    private var queueRequest = 0L
    private var progressSession: ProgressSession? = null
    private var progressEntry: String? = null
    private var progressJob: Job? = null
    private var restoring: Job? = null
    private var lastPreloadUs = -1L
    private var pendingResumption: RestoredQueue? = null

    private fun updatePreloading() {
        val connectivity = getSystemService(android.net.ConnectivityManager::class.java)
        val duration = if (mode == AudioMode.MUSIC && player.playWhenReady &&
            ResourceDevicePolicy.backgroundAllowed(this) && !connectivity.isActiveNetworkMetered) 3_000_000L else 0L
        if (duration != lastPreloadUs) { lastPreloadUs = duration; player.setPreloadConfiguration(ExoPlayer.PreloadConfiguration(duration)) }
    }

    override fun onCreate() {
        super.onCreate()
        library = LibraryRepository(this)
        val db = ShadowMediaDatabase.create(this)
        queueDao = db.audioQueueDao()
        queueWriter = AudioQueuePersistence.Writer(queueDao)
        musicDao = db.musicDao()
        listening = ListeningTracker(musicDao)
        mode = runCatching { AudioMode.valueOf(getSharedPreferences("audio_preferences", MODE_PRIVATE).getString("mode", "AUDIOBOOK")!!) }.getOrDefault(AudioMode.AUDIOBOOK)
        networkMonitor = PlaybackNetworkMonitor(this, recoveryController::setNetworkAvailable)
        scope.launch { recoveryController.state.collect { AudioDiagnostics.recovery.value = it } }
        val factory = DefaultMediaSourceFactory(DataSource.Factory { LibraryAudioDataSource(this, library, candidates) })
        player = ExoPlayer.Builder(this).setMediaSourceFactory(factory).build().apply {
            setAudioAttributes(AudioAttributes.Builder().setContentType(if (mode == AudioMode.MUSIC) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_SPEECH).setUsage(C.USAGE_MEDIA).build(), true)
            setHandleAudioBecomingNoisy(true)
            setWakeMode(C.WAKE_MODE_LOCAL)
            addListener(object : Player.Listener {
                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    queueEntries = null
                    if (timeline.isEmpty) clearSleep()
                    currentMediaItem?.audioMode()?.let { active ->
                        if (mode != active) {
                            mode = active
                            clearSleep()
                            setAudioAttributes(AudioAttributes.Builder().setContentType(if (mode == AudioMode.MUSIC) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_SPEECH).setUsage(C.USAGE_MEDIA).build(), true)
                            setPlaybackSpeed(1f)
                            // A newly selected queue must not inherit the other mode's controls.
                            // Explicit queue restoration applies its saved parameters below.
                            repeatMode = Player.REPEAT_MODE_OFF
                            shuffleModeEnabled = false
                        }
                        getSharedPreferences("audio_preferences", MODE_PRIVATE).edit { putString("mode", active.name) }
                    }
                    pendingResumption?.let { restored ->
                        if ((0 until mediaItemCount).map { getMediaItemAt(it).entryId() } == restored.items.map { it.entryId() }) {
                            pendingResumption = null
                            restoreParameters(restored)
                        }
                    }
                }
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    if (oldPosition.mediaItem?.entryId() != newPosition.mediaItem?.entryId() || reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                        savePosition(oldPosition.mediaItem, oldPosition.positionMs, null,
                            reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION, stopped = true)
                        clearProgressSession()
                    } else if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                        jumpToLastChapter = null
                        checkChapterStop()
                        saveCurrent(playbackState == Player.STATE_ENDED)
                    }
                }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    val entry = mediaItem?.entryId()
                    if ((stopAfterTrack != null && stopAfterTrack != entry) ||
                        (chapterStop != null && chapterStop?.first != entry)) {
                        // Manual next/remove replaces the target; never arm the next track by accident.
                        // The end-of-item pause normally happens inside ExoPlayer before transition.
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) pause()
                        clearSleep()
                    }
                    if (recoveryEntry != entry) {
                        pausedAt = 0
                        recoveryController.manualRetry()
                        recoveryEntry = entry
                    }
                    candidates.activate(entry)
                    AudioDiagnostics.format.value = ""
                    listening.sample(this@apply, transition = true)
                    if (jumpToLastChapter != null && jumpToLastChapter != mediaItem?.entryId()) jumpToLastChapter = null
                    if (!applyingQueue) {
                        val speed = if (mediaItem?.audioMode() == AudioMode.MUSIC) 1f else mediaItem?.mediaId?.let { getSharedPreferences("audio_preferences", MODE_PRIVATE).getFloat("speed:$it", 1f) } ?: 1f
                        setPlaybackSpeed(speed.takeIf { it.isFinite() && it in .5f..3f } ?: 1f)
                    }
                    updatePreloading()
                    startProgressSession()
                }
                override fun onPlayerError(error: PlaybackException) {
                    val entry = currentMediaItem?.entryId() ?: return
                    val failure = classifyPlaybackFailure(error, LibraryResources.offlineOnly)
                    if (recoveryController.recover(failure)) return
                    if (candidates.advance(entry)) retryCurrentAudio()
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) { recoveryController.ready(); startProgressSession() }
                    if (playbackState == Player.STATE_ENDED) { saveCurrent(true); clearSleep() }
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) { saveCurrent(playbackState == Player.STATE_ENDED) }
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) clearSleep()
                    if (playWhenReady) {
                        audible.claim()
                        if (pausedAt > 0 && SystemClock.elapsedRealtime() - pausedAt >= 60_000) {
                            recoveryController.manualRetry()
                            currentMediaItem?.entryId()?.let(candidates::invalidate)
                            pausedAt = 0
                            retryCurrentAudio()
                        }
                        pausedAt = 0
                    } else { audible.abandon(); pausedAt = SystemClock.elapsedRealtime() }
                    recoveryController.setPlayWhenReady(playWhenReady)
                    saveCurrent(playbackState == Player.STATE_ENDED)
                }
                override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                    if (!applyingQueue && mode != AudioMode.MUSIC) currentMediaItem?.mediaId?.let {
                        getSharedPreferences("audio_preferences", MODE_PRIVATE).edit { putFloat("speed:$it", playbackParameters.speed) }
                    }
                }
                override fun onEvents(player: Player, events: Player.Events) {
                    AudioDiagnostics.format.value = audioFormat?.let { format ->
                        listOfNotNull(format.sampleMimeType, format.codecs, format.sampleRate.takeIf { it > 0 }?.let { "$it Hz" }, format.channelCount.takeIf { it > 0 }?.let { "$it 声道" }).joinToString(" · ")
                    }.orEmpty()
                    val jump = jumpToLastChapter
                    if (jump != null && currentMediaItem?.entryId() == jump && playbackState == Player.STATE_READY) {
                        jumpToLastChapter = null
                        seekTo(audioChapters().lastOrNull()?.startMs ?: 0)
                    }
                    listening.sample(player); persistQueue()
                }
            })
        }
        tree = AudioLibraryTree(db) { ids ->
            withContext(Dispatchers.Default) {
                val metadata = musicDao.queueMetadata(ids)
                ids.mapNotNull { id -> metadata[id]?.let { resolveItem(it) } }
            }
        }
        val builder = MediaLibrarySession.Builder(this, player, Callback())
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            builder.setSessionActivity(PendingIntent.getActivity(this, 91, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        session = builder.build()
        restoring = scope.launch {
            val request = queueRequest
            try {
                val restored = loadQueue()
                // A new user queue always wins over slow startup restoration.
                if (request == queueRequest && player.mediaItemCount == 0) applyQueue(restored)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { AudioQueueStatus.message.value = "上次播放队列暂时无法恢复" }
        }
        scope.launch {
            var tick = 0
            while (isActive) {
                delay(1000)
                listening.sample(player)
                updatePreloading()
                checkChapterStop()
                if (sleepDeadline > 0 && SystemClock.elapsedRealtime() >= sleepDeadline) { player.pause(); clearSleep() }
                publishSleep()
                if (player.isPlaying && ++tick % 5 == 0) { startProgressSession(); saveCurrent(); persistQueue() }
            }
        }
    }

    private fun clearProgressSession() {
        progressJob?.cancel(); progressJob = null; progressEntry = null; progressSession = null
    }
    private fun startProgressSession() {
        val item = player.currentMediaItem ?: return
        if (player.playbackState != Player.STATE_READY || progressEntry == item.entryId()) return
        clearProgressSession()
        progressEntry = item.entryId()
        progressJob = scope.launch {
            try {
                val asset = requireNotNull(library.dao.asset(item.mediaId))
                check(asset.revision == item.resourceRevision()) { "音频版本已变化" }
                val token = ProgressWriter.begin(library, asset)
                if (player.currentMediaItem?.entryId() == item.entryId()) {
                    progressSession = token
                    saveCurrent(player.playbackState == Player.STATE_ENDED)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (progressEntry == item.entryId()) { progressEntry = null; progressSession = null }
                AudioQueueStatus.message.value = "音频进度暂时无法保存，播放期间会重试"
            }
        }
    }
    private fun saveCurrent(completed: Boolean = false) {
        if (player.playbackState != Player.STATE_READY && player.playbackState != Player.STATE_ENDED) return
        savePosition(player.currentMediaItem, player.currentPosition, player.duration.takeIf { it > 0 }, completed, stopped = completed)
    }
    private fun savePosition(item: MediaItem?, position: Long, duration: Long?, completed: Boolean, stopped: Boolean = false) {
        if (item == null || item.entryId() != progressEntry) return
        val token = progressSession ?: return
        val locator = JSONObject().put("trackId", item.mediaId).put("positionMs", position.coerceAtLeast(0)).put("durationMs", duration)
        ProgressWriter.save(library, token, "time", locator, duration?.let { position.toDouble() / it }, completed)
        LibraryResources.audioEvent?.invoke(AudioProgressSnapshot(item.mediaId, position.coerceAtLeast(0), !player.isPlaying,
            player.isCurrentMediaItemSeekable, player.playbackState == Player.STATE_READY || completed, stopped, requireNotNull(item.entryId())))
    }
    private fun checkChapterStop() {
        val (entry, end) = chapterStop ?: return
        if (entry == player.currentMediaItem?.entryId() && player.currentPosition >= end) {
            clearSleep()
            player.pause()
        }
    }

    private fun clearSleep() {
        chapterMessage?.cancel()
        chapterMessage = null
        sleepDeadline = 0; stopAfterTrack = null; chapterStop = null
        if (::player.isInitialized) player.pauseAtEndOfMediaItems = false
        AudioSleep.remaining.value = 0
    }
    private fun publishSleep() {
        AudioSleep.remaining.value = when {
            chapterStop != null -> -2
            stopAfterTrack != null -> -1
            sleepDeadline > 0 -> (sleepDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            else -> 0
        }
    }

    private fun resolveItem(metadata: AudioQueueMetadata?, entryId: String = UUID.randomUUID().toString(), revision: String? = null): MediaItem {
        val asset = metadata?.source ?: throw QueueEntryUnavailable("音频已从书库移除或分类已变化")
        if (revision != null && asset.revision != revision) throw QueueEntryUnavailable("音频版本已变化")
        // Stable URI only; network resolution stays on the Media3 loader thread.
        val uri = "shadow-audio://${asset.id}/audio.${asset.format}?revision=${Uri.encode(asset.revision)}&entry=$entryId".toUri()
        if (uri.scheme !in setOf("content", "file", "shadow-audio")) throw QueueEntryUnavailable("音频资源引用无效")
        val chapters = metadata.chapters
        val extras = Bundle().apply { putString(ENTRY_ID, entryId); putString(REVISION, asset.revision); putString(MODE, asset.kind)
            if (chapters.isNotEmpty()) putParcelableArrayList("shadow.audio.chapters", ArrayList(chapters.map { chapter -> Bundle().apply {
                putString("id", chapter.chapterId); putString("title", chapter.title); putLong("start", chapter.startMs); putLong("end", chapter.endMs ?: -1)
            } }))
        }
        return MediaItem.Builder().setMediaId(asset.id).setUri(uri).setMediaMetadata(MediaMetadata.Builder()
            .setTitle(asset.title).setArtist(asset.artist).setAlbumTitle(asset.album).setAlbumArtist(asset.albumArtist)
            .setTrackNumber(asset.track).setDiscNumber(asset.disc).setIsPlayable(true).setIsBrowsable(false)
            .setMediaType(if (asset.kind == "MUSIC") MediaMetadata.MEDIA_TYPE_MUSIC else MediaMetadata.MEDIA_TYPE_AUDIO_BOOK).setExtras(extras)
            .setArtworkUri(asset.coverPath.takeIf(String::isNotBlank)?.let { Uri.fromFile(java.io.File(it)) }).build()).build()
    }

    private suspend fun assetMap(ids: List<String>): Map<String, LibraryAssetEntity> =
        ids.distinct().chunked(400).flatMap { library.dao.assetsByIds(it) }.associateBy { it.id }

    private suspend fun resolveItems(items: List<MediaItem>): List<MediaItem> = withContext(Dispatchers.Default) {
        val assets = musicDao.queueMetadata(items.map { it.mediaId })
        val resolved = items.map { item ->
            val offlineRevision = item.mediaMetadata.extras?.getString(COMMUTE_REVISION)
            if (offlineRevision == null) resolveItem(assets[item.mediaId])
            else resolveItem(assets[item.mediaId], "offline-" + UUID.randomUUID(), offlineRevision)
        }
        require(resolved.map { it.audioMode() }.distinct().size <= 1) { "音乐与听书分别保存队列，请先切换模式" }
        resolved
    }

    private class QueueEntryUnavailable(message: String) : IllegalArgumentException(message)
    private data class RestoredQueue(val snapshot: AudioQueueSnapshot, val items: List<MediaItem>)
    private suspend fun loadQueue(targetMode: AudioMode = mode): RestoredQueue = withContext(Dispatchers.Default) {
        AudioQueuePersistence.flush()
        val saved = queueDao.load(targetMode.name) ?: if (targetMode == AudioMode.AUDIOBOOK) migrateLegacyQueue()
            else AudioQueueSnapshot(AudioQueueEntity(targetMode.name, null, 0, 1f, Player.REPEAT_MODE_OFF, false), emptyList())
        val assets = musicDao.queueMetadata(saved.entries.map { it.assetId })
        val items = mutableMapOf<String, MediaItem>()
        for (entry in saved.entries.sortedBy { it.ordinal }) {
            try {
                val metadata = assets[entry.assetId]
                if (metadata?.source?.kind != targetMode.name) throw QueueEntryUnavailable("音频分类已变化")
                items[entry.entryId] = resolveItem(metadata, entry.entryId, entry.resourceRevision)
            }
            catch (e: CancellationException) { throw e }
            catch (_: QueueEntryUnavailable) { /* Missing/replaced assets are skipped, unreachable sources are kept. */ }
        }
        val normalized = saved.retaining(items.keys)
        if (items.size != saved.entries.size) AudioQueueStatus.message.value = "已跳过移除或版本变化的音频条目"
        RestoredQueue(normalized, normalized.entries.map { requireNotNull(items[it.entryId]) })
    }
    private suspend fun migrateLegacyQueue(): AudioQueueSnapshot {
        val prefs = getSharedPreferences("audio_queue", MODE_PRIVATE)
        val ids = runCatching { JSONArray(prefs.getString("ids", "[]")) }.getOrElse { JSONArray() }
        val entries = mutableListOf<AudioQueueEntryEntity>()
        val legacyIds = (0 until ids.length().coerceAtMost(MAX_AUDIO_QUEUE_SIZE)).map { ids.optString(it) }
        val assets = assetMap(legacyIds)
        for (id in legacyIds) {
            val asset = assets[id]?.takeIf { it.kind == "AUDIOBOOK" } ?: continue
            entries += AudioQueueEntryEntity(UUID.randomUUID().toString(), AUDIOBOOK_QUEUE, asset.id, asset.revision, entries.size, entries.size)
        }
        val selected = entries.firstOrNull { it.assetId == prefs.getString("selected", null) } ?: entries.firstOrNull()
        val progress = selected?.let { library.dao.progress(it.assetId) }?.takeUnless { it.completed }
        val position = progress?.let { runCatching { JSONObject(it.locatorJson).optLong("positionMs", 0) }.getOrDefault(0) } ?: 0
        val speed = selected?.let { getSharedPreferences("audio_preferences", MODE_PRIVATE).getFloat("speed:${it.assetId}", 1f) } ?: 1f
        val snapshot = AudioQueueSnapshot(AudioQueueEntity(AUDIOBOOK_QUEUE, selected?.entryId, position, speed, Player.REPEAT_MODE_OFF, false), entries)
        queueDao.save(snapshot)
        prefs.edit { remove("ids").remove("selected") }
        return snapshot
    }
    private fun applyQueue(restored: RestoredQueue) {
        clearSleep()
        applyingQueue = true
        try {
            val queue = restored.snapshot.queue
            mode = AudioMode.valueOf(queue.id)
            player.setAudioAttributes(AudioAttributes.Builder().setContentType(if (mode == AudioMode.MUSIC) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_SPEECH).setUsage(C.USAGE_MEDIA).build(), true)
            getSharedPreferences("audio_preferences", MODE_PRIVATE).edit { putString("mode", mode.name) }
            val index = restored.items.indexOfFirst { it.entryId() == queue.currentEntryId }.coerceAtLeast(0)
            player.setMediaItems(restored.items, index, queue.positionMs)
            restoreParameters(restored)
            // Reconnecting restores metadata/position only. Explicit play prepares the player.
            initialized = true
        } finally { applyingQueue = false }
        persistQueue()
    }
    private fun restoreParameters(restored: RestoredQueue) {
        val wasApplying = applyingQueue
        applyingQueue = true
        try {
            // Older versions could save music controls into a listening queue.
            // Listening remains sequential; music resumes its own shuffle/repeat settings.
            val music = restored.snapshot.queue.id == AudioMode.MUSIC.name
            player.repeatMode = if (music) restored.snapshot.queue.repeatMode else Player.REPEAT_MODE_OFF
            val order = restored.snapshot.entries.sortedBy { it.shuffleOrdinal }.map { it.ordinal }.toIntArray()
            player.setShuffleOrder(DefaultShuffleOrder(order, 0L))
            player.shuffleModeEnabled = music && restored.snapshot.queue.shuffleEnabled
            player.setPlaybackSpeed(if (music) 1f else restored.snapshot.queue.speed)
        } finally { applyingQueue = wasApplying }
    }
    private fun snapshotEntries(): List<AudioQueueEntryEntity>? {
        val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }
        // Never persist MediaSession's unresolved placeholder items.
        if (items.any { it.entryId() == null }) return null
        val timeline = player.currentTimeline
        val order = mutableMapOf<Int, Int>()
        var index = timeline.getFirstWindowIndex(true)
        while (index != C.INDEX_UNSET && index !in order && order.size < items.size) {
            order[index] = order.size
            index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, true)
        }
        return items.mapIndexed { i, item -> AudioQueueEntryEntity(requireNotNull(item.entryId()), mode.name,
            item.mediaId, item.resourceRevision(), i, order[i] ?: i) }
    }

    private fun persistQueue() {
        if (!initialized || applyingQueue) return
        // Timeline changes invalidate the immutable list. Position and transport events reuse it.
        val entries = queueEntries ?: snapshotEntries()?.also { queueEntries = it } ?: return
        queueWriter.save(AudioQueueSnapshot(AudioQueueEntity(mode.name,
            player.currentMediaItem?.entryId(), if (player.playbackState == Player.STATE_ENDED) 0 else player.currentPosition.coerceAtLeast(0), player.playbackParameters.speed,
            player.repeatMode, player.shuffleModeEnabled), entries))
    }

    private fun accepts(controller: MediaSession.ControllerInfo): Boolean =
        acceptsAudioController(controller.uid, android.os.Process.myUid(), controller.packageName, packageName, controller.isTrusted)

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        session.takeIf { accepts(controllerInfo) }
    override fun onTaskRemoved(rootIntent: android.content.Intent?) { if (!player.playWhenReady) stopSelf() }
    override fun onDestroy() {
        persistQueue(); saveCurrent(player.playbackState == Player.STATE_ENDED)
        player.currentMediaItem?.let { LibraryResources.audioEvent?.invoke(AudioProgressSnapshot(it.mediaId,
            player.currentPosition.coerceAtLeast(0), true, player.isCurrentMediaItemSeekable, false, true, it.entryId() ?: it.mediaId)) }
        listening.sample(player, transition = true)
        initialized = false
        recoveryController.close(); networkMonitor?.close(); AudioDiagnostics.recovery.value = PlaybackRecoveryState()
        scope.cancel(); audible.close(); candidates.close(); clearSleep(); session?.release(); player.release(); super.onDestroy()
    }
    private fun <T> future(block: suspend () -> T): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        val job = scope.launch {
            try { future.set(block()) }
            catch (e: CancellationException) { future.cancel(false); throw e }
            catch (e: Exception) { future.setException(e) }
        }
        future.addListener({ if (future.isCancelled) job.cancel() }, androidx.core.content.ContextCompat.getMainExecutor(this))
        return future
    }
    private inner class Callback : MediaLibrarySession.Callback {
        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(LibraryResult.ofItem(tree.root, params))
        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> = future {
            tree.item(mediaId)?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
        }
        override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
            LibraryResult.ofItemList(tree.children(parentId, page, pageSize.coerceIn(1, 200)), params)
        }
        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> = future {
            val count = ShadowMediaDatabase.create(this@AudiobookService).musicDao().searchCount("%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
            session.notifySearchResultChanged(browser, query, count, params)
            LibraryResult.ofVoid(params)
        }
        override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
            LibraryResult.ofItemList(tree.children("songs", page, pageSize.coerceIn(1, 200), query), params)
        }
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            if (!accepts(controller)) return MediaSession.ConnectionResult.reject()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon().add(SessionCommand(SLEEP, Bundle.EMPTY)).add(SessionCommand(SWITCH_MODE, Bundle.EMPTY)).add(SessionCommand(CHAPTER, Bundle.EMPTY)).build()).build()
        }
        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            if (customCommand.customAction == CHAPTER) {
                val next = args.getBoolean("next")
                val target = player.audioChapters().chapterTarget(player.currentPosition, next)
                if (next && target == null && !player.hasNextMediaItem()) {
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                }
                if (chapterStop != null) clearSleep()
                jumpToLastChapter = null
                if (target != null) player.seekTo(target.startMs)
                else if (next) player.seekToNextMediaItem()
                else if (player.hasPreviousMediaItem()) {
                    val index = player.previousMediaItemIndex
                    val previous = player.getMediaItemAt(index)
                    // Server chapters are already in the queue. Embedded chapters arrive on READY.
                    val last = previous.storedChapters().maxOfOrNull { it.startMs }?.takeIf { it >= 0 }
                    if (last == null) jumpToLastChapter = previous.entryId()
                    player.seekTo(index, last ?: 0)
                } else player.seekTo(0)
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand.customAction == SWITCH_MODE) {
                val target = runCatching { AudioMode.valueOf(args.getString("mode").orEmpty()) }.getOrNull()
                    ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                val request = ++queueRequest
                pendingResumption = null
                player.pause(); saveCurrent(); persistQueue()
                return future {
                    val restored = loadQueue(target)
                    check(request == queueRequest) { "已切换播放队列" }
                    applyQueue(restored)
                    SessionResult(SessionResult.RESULT_SUCCESS)
                }
            }
            if (customCommand.customAction != SLEEP) return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            val minutes = args.getInt("minutes")
            if (minutes !in 0..240 && minutes != -1 && minutes != -2) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
            }
            val entry = player.currentMediaItem?.entryId()
            if (minutes != 0 && entry == null) return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
            val chapterEnd = if (minutes == -2) player.audioChapters().chapterAt(player.currentPosition)?.endMs else null
            // Validate before replacing an active timer. An unavailable chapter must not cancel it.
            if (minutes == -2 && chapterEnd == null) return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            clearSleep()
            if (minutes == -2) {
                val end = requireNotNull(chapterEnd)
                chapterStop = requireNotNull(entry) to end
                // Schedule in media time so playback speed changes cannot skew the chapter boundary.
                // The track boundary prevents spillover when this is the final chapter.
                player.pauseAtEndOfMediaItems = true
                chapterMessage = player.createMessage { _, _ -> checkChapterStop() }
                    .setLooper(player.applicationLooper).setPosition(end).send()
            } else if (minutes == -1) {
                stopAfterTrack = requireNotNull(entry)
                // Stop at the media boundary, before the next item (or repeat) starts rendering.
                player.pauseAtEndOfMediaItems = true
            }
            else if (minutes in 1..240) sleepDeadline = SystemClock.elapsedRealtime() + minutes * 60_000L
            publishSleep()
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
        override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> {
            val request = ++queueRequest
            pendingResumption = null
            return future {
                require(mediaItems.size <= MAX_AUDIO_QUEUE_SIZE - player.mediaItemCount) { "播放队列最多容纳 $MAX_AUDIO_QUEUE_SIZE 个条目" }
                val resolved = resolveItems(mediaItems)
                require(player.mediaItemCount == 0 || resolved.all { it.audioMode() == mode }) { "请先切换音频模式再加入队列" }
                check(request == queueRequest) { "已切换播放队列" }
                initialized = true
                AudioQueueStatus.message.value = null
                resolved
            }
        }
        override fun onSetMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val request = ++queueRequest
            pendingResumption = null
            saveCurrent(player.playbackState == Player.STATE_ENDED)
            persistQueue()
            return future {
                require(mediaItems.size <= MAX_AUDIO_QUEUE_SIZE) { "单次最多播放 $MAX_AUDIO_QUEUE_SIZE 个已加载条目" }
                ProgressWriter.flush()
                val resolved = resolveItems(mediaItems)
                val index = startIndex.takeIf { it in resolved.indices } ?: 0
                val progress = resolved.getOrNull(index)?.let { library.dao.progress(it.mediaId) }?.takeUnless { it.completed || resolved.getOrNull(index)?.audioMode() == AudioMode.MUSIC }
                val position = if (startPositionMs == C.TIME_UNSET) progress?.let {
                    runCatching { JSONObject(it.locatorJson).optLong("positionMs", 0) }.getOrDefault(0)
                } ?: 0 else startPositionMs.coerceAtLeast(0)
                check(request == queueRequest) { "已切换播放队列" }
                clearSleep()
                initialized = true
                AudioQueueStatus.message.value = null
                MediaSession.MediaItemsWithStartPosition(resolved, index, position)
            }
        }
        override fun onPlaybackResumption(session: MediaSession, controller: MediaSession.ControllerInfo, isForPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val request = queueRequest
            return future {
                restoring?.join()
                val restored = loadQueue()
                check(request == queueRequest) { "已切换播放队列" }
                if (isForPlayback) { pendingResumption = restored; initialized = true }
                val index = restored.items.indexOfFirst { it.entryId() == restored.snapshot.queue.currentEntryId }.coerceAtLeast(0)
                val items = if (isForPlayback) restored.items else listOfNotNull(restored.items.getOrNull(index))
                MediaSession.MediaItemsWithStartPosition(items, if (isForPlayback) index else 0, restored.snapshot.queue.positionMs)
            }
        }
    }
    companion object {
        const val MODE = "shadow.audio.mode"
        const val CHAPTER = "shadow.audio.chapter"
        const val SWITCH_MODE = "shadow.audio.switchMode"
        const val SLEEP = "shadow.audio.sleep"
        internal const val ENTRY_ID = "shadow.audio.entry"
        internal const val REVISION = "shadow.audio.revision"
    }
}

fun MediaItem.audioMode(): AudioMode = runCatching { AudioMode.valueOf(mediaMetadata.extras?.getString(AudiobookService.MODE).orEmpty()) }.getOrDefault(AudioMode.AUDIOBOOK)
internal fun acceptsAudioController(
    uid: Int,
    ownUid: Int,
    callerPackage: String,
    ownPackage: String,
    trusted: Boolean,
): Boolean = trusted || (uid == ownUid && callerPackage == ownPackage)

internal fun MediaItem.entryId(): String? = mediaMetadata.extras?.getString(AudiobookService.ENTRY_ID)
internal fun MediaItem.resourceRevision(): String = mediaMetadata.extras?.getString(AudiobookService.REVISION).orEmpty()
object AudioQueueStatus {
    internal val message = MutableStateFlow<String?>(null)
    val recoveryMessage = message.asStateFlow()
    val persistenceError = AudioQueuePersistence.error
}
object AudioSleep {
    internal val remaining = MutableStateFlow(0L)
    val remainingMs = remaining.asStateFlow()
}

private const val COMMUTE_REVISION = "shadow.audio.commuteRevision"
const val MAX_AUDIO_QUEUE_SIZE = 2000

object AudiobookController {
    fun playOffline(controller: MediaController, asset: LibraryAssetEntity) {
        val extras = Bundle().apply { putString(COMMUTE_REVISION, asset.revision) }
        val item = MediaItem.Builder().setMediaId(asset.id)
            .setMediaMetadata(MediaMetadata.Builder().setExtras(extras).build()).build()
        controller.setMediaItems(listOf(item), 0, C.TIME_UNSET)
        controller.prepare()
        controller.play()
    }

    fun connect(context: Context): ListenableFuture<MediaController> = MediaController.Builder(context,
        SessionToken(context, ComponentName(context, AudiobookService::class.java))).buildAsync()

    fun play(controller: MediaController, ids: List<String>, selected: String, mode: AudioMode = AudioMode.AUDIOBOOK) {
        require(selected in ids && ids.size <= MAX_AUDIO_QUEUE_SIZE)
        val sameQueue = ids.size == 1 || (0 until controller.mediaItemCount).map { controller.getMediaItemAt(it).mediaId } == ids
        if (mode != AudioMode.MUSIC && sameQueue && controller.currentMediaItem?.mediaId == selected && controller.playbackState in setOf(Player.STATE_READY, Player.STATE_BUFFERING) && controller.playerError == null) {
            controller.play()
            return
        }
        playAt(controller, ids, ids.indexOf(selected))
    }
    /** An asset may appear repeatedly in a playlist. Preserve the caller's selected occurrence. */
    fun playAt(controller: MediaController, ids: List<String>, startIndex: Int) {
        require(startIndex in ids.indices && ids.size <= MAX_AUDIO_QUEUE_SIZE)
        // No suspension between the user's request and play: a later pause stays later in the
        // MediaSession command order, even while its onSetMediaItems reads local progress.
        controller.setMediaItems(ids.map { MediaItem.Builder().setMediaId(it).build() }, startIndex, C.TIME_UNSET)
        controller.prepare(); controller.play()
    }
    fun restoreMode(controller: MediaController, mode: AudioMode) {
        controller.sendCustomCommand(SessionCommand(AudiobookService.SWITCH_MODE, Bundle.EMPTY), Bundle().apply { putString("mode", mode.name) })
    }
    fun enqueue(controller: MediaController, ids: List<String>, next: Boolean): Boolean {
        if (ids.size > MAX_AUDIO_QUEUE_SIZE - controller.mediaItemCount) return false
        val items = ids.map { MediaItem.Builder().setMediaId(it).build() }
        if (next) controller.addMediaItems((controller.currentMediaItemIndex + 1).coerceIn(0, controller.mediaItemCount), items)
        else controller.addMediaItems(items)
        return true
    }
    fun chapter(controller: MediaController, next: Boolean) {
        controller.sendCustomCommand(SessionCommand(AudiobookService.CHAPTER, Bundle.EMPTY), Bundle().apply { putBoolean("next", next) })
    }
    fun sleep(controller: MediaController, minutes: Int) {
        controller.sendCustomCommand(SessionCommand(AudiobookService.SLEEP, Bundle.EMPTY), Bundle().apply { putInt("minutes", minutes) })
    }
}

object AudioDiagnostics {
    internal val recovery = MutableStateFlow(PlaybackRecoveryState())
    val playbackRecovery = recovery.asStateFlow()
    internal val method = MutableStateFlow("")
    internal val format = MutableStateFlow("")
    val playbackMethod = method.asStateFlow()
    val decoderInput = format.asStateFlow()
}
