package com.shadow.media

import com.shadow.media.database.MediaHistoryEntity
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.MediaKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

internal val ExternalMediaEntry.historyKey: MediaKey
    get() = externalHistoryKey(sourceId, id, cached = url.startsWith("shadow-cached:"))

/** A token is scoped to one local player instance, including decoder restarts and repeat opens. */
internal class VideoHistorySession(val key: MediaKey) {
    private var sequence = 0L
    private var accepted = 0L
    var ended = false
        private set
    @Synchronized fun capture() = ++sequence
    @Synchronized fun accept(value: Long, terminal: Boolean): Boolean {
        if (ended || value <= accepted || value > sequence) return false
        accepted = value
        ended = terminal
        return true
    }
    @Synchronized fun latest(value: Long) = value == accepted
}

/** Capture on the player thread, then serialize Room writes independently of the Activity. */
internal class VideoHistoryWriter(scope: CoroutineScope, persist: suspend (MediaHistoryEntity) -> Unit) {
    private data class Write(val owner: VideoHistorySession, val sequence: Long, val row: MediaHistoryEntity)
    private val sessions = linkedMapOf<MediaKey, VideoHistorySession>()
    private val writes = Channel<Write>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (write in writes) {
                if (!write.owner.latest(write.sequence)) continue
                try { persist(write.row) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* A failed disk write must not block the next checkpoint. */ }
            }
        }
    }

    @Synchronized fun begin(key: MediaKey): VideoHistorySession {
        sessions.remove(key)
        val session = VideoHistorySession(key)
        sessions[key] = session
        if (sessions.size > 64) sessions.remove(sessions.keys.first())
        return session
    }

    @Synchronized fun current(key: MediaKey) = sessions[key] ?: begin(key)
    @Synchronized fun owns(owner: VideoHistorySession): Boolean = sessions[owner.key] === owner

    @Synchronized fun save(
        owner: VideoHistorySession, row: MediaHistoryEntity, sequence: Long = owner.capture(), terminal: Boolean = false,
    ): Boolean {
        if (sessions[owner.key] !== owner || owner.key != MediaKey(row.providerId, row.itemId) ||
            row.stableKey != owner.key.stableId || !owner.accept(sequence, terminal)) return false
        return writes.trySend(Write(owner, sequence, row)).isSuccess
    }
}

/** Shared with resume so historical external-provider keys remain usable after an update. */
internal fun externalHistoryKey(sourceId: String, itemId: String, cached: Boolean = false): MediaKey {
    val nativeScope = cached || sourceId == "local-video" || sourceId.startsWith("catalog:") ||
        sourceId.startsWith("emby:") || sourceId.startsWith("storage:") || sourceId.startsWith("live:") ||
        sourceId.startsWith("mdc-tvbox:") || sourceId.startsWith("tvbox:")
    return MediaKey(if (nativeScope) sourceId else "external:$sourceId", itemId)
}

/** An explicit jump (including zero) belongs to the requested cut only. */
internal suspend fun tvBoxStartPosition(
    requested: MediaKey, actual: MediaKey, explicit: Long?, suggested: Long,
    history: suspend (MediaKey) -> Long,
): Long = when {
    actual != requested -> history(actual)
    explicit != null -> explicit
    suggested > 0 -> suggested
    else -> history(actual)
}.coerceAtLeast(0)
