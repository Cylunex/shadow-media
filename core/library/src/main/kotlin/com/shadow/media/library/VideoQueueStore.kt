package com.shadow.media.library

import androidx.core.content.edit
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import com.shadow.media.model.*

/** Queue snapshots contain opaque catalog references, never stream addresses or request headers. */
class VideoQueueStore(context: Context) {
    companion object { const val MAX_ENTRIES = 2000 }

    private val preferences = context.getSharedPreferences("video_queue", 0)
    private val mutableQueue = MutableStateFlow(VideoQueue())
    val queue = mutableQueue.asStateFlow()
    var active: Boolean = false
        private set

    private fun reference(key: MediaKey) =
        MessageDigest.getInstance("SHA-256").digest(key.stableId.toByteArray()).toHexString()

    @Synchronized fun restore(available: List<UnifiedMediaItem>) {
        if (active) return
        val restored = try {
            val snapshot = JSONObject(preferences.getString("snapshot", "{}")!!)
            val records = snapshot.optJSONArray("entries") ?: JSONArray()
            val rows = (0 until minOf(records.length(), MAX_ENTRIES)).mapNotNull { records.optJSONObject(it) }
            val wanted = rows.mapTo(hashSetOf()) { it.optString("reference") }
            val items = mutableMapOf<String, UnifiedMediaItem>()
            for (item in available) {
                if (wanted.isEmpty()) break
                val ref = reference(item.key)
                if (wanted.remove(ref)) items[ref] = item
            }
            val entries = rows.mapNotNull { row ->
                val item = items[row.optString("reference")] ?: return@mapNotNull null
                val id = row.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                VideoQueueEntry(id, item.key, item.title)
            }.distinctBy { it.entryId }
            // Old snapshots embedded both values in JSON. Never transfer progress to a replacement occurrence.
            val selected = preferences.getString("positionEntry", null)
            val id = (selected ?: snapshot.optString("current")).takeIf { current -> entries.any { it.entryId == current } }
            val position = when {
                id == null -> 0L
                selected != null -> preferences.getLong("position", 0L)
                else -> snapshot.optLong("position")
            }
            VideoQueue(entries, id ?: entries.firstOrNull()?.entryId, position.coerceAtLeast(0), snapshot.optBoolean("repeat"))
        } catch (_: Exception) { VideoQueue() }
        mutableQueue.value = restored
    }

    @Synchronized fun start(items: List<UnifiedMediaItem>, index: Int = 0): VideoQueue {
        require(index in items.indices)
        // Prefer following videos, then fill the rest of the window with earlier siblings.
        val size = minOf(items.size, MAX_ENTRIES)
        val start = minOf(index, items.size - size)
        val entries = items.subList(start, start + size).map { VideoQueueEntry(UUID.randomUUID().toString(), it.key, it.title) }
        active = true
        return update(VideoQueue(entries, entries[index - start].entryId))
    }

    @Synchronized fun activate(): VideoQueue { active = queue.value.current != null; return queue.value }
    @Synchronized fun deactivate() { active = false }
    @Synchronized fun select(id: String): VideoQueue { active = true; return update(queue.value.select(id)) }
    @Synchronized fun move(id: String, delta: Int) = update(queue.value.move(id, delta))
    @Synchronized fun remove(id: String) = update(queue.value.remove(id))
    @Synchronized fun repeat(value: Boolean) = update(queue.value.copy(repeat = value))

    @Synchronized fun append(item: UnifiedMediaItem): VideoQueue {
        val previous = queue.value
        if (previous.entries.size >= MAX_ENTRIES) return previous
        val entry = VideoQueueEntry(UUID.randomUUID().toString(), item.key, item.title)
        return update(previous.copy(entries = previous.entries + entry, currentEntryId = previous.currentEntryId ?: entry.entryId))
    }

    @Synchronized fun position(id: String, value: Long) {
        val current = queue.value
        val position = value.coerceAtLeast(0)
        if (current.currentEntryId != id || current.positionMs == position) return
        update(current.copy(positionMs = position))
    }

    enum class FailureResult { SUPERSEDED, REMOVED, RESTORED }

    @Synchronized fun restoreAfterFailure(failedId: String, previousId: String, positionMs: Long): FailureResult {
        val current = queue.value
        if (!active || current.currentEntryId != failedId) return FailureResult.SUPERSEDED
        if (current.entries.none { it.entryId == previousId }) {
            active = false
            return FailureResult.REMOVED
        }
        update(current.copy(currentEntryId = previousId, positionMs = positionMs.coerceAtLeast(0)))
        return FailureResult.RESTORED
    }

    @Synchronized fun advance(expectedId: String? = queue.value.currentEntryId): VideoQueue? =
        if (active && expectedId == queue.value.currentEntryId) queue.value.next()?.let(::update) else null

    private fun update(value: VideoQueue): VideoQueue {
        val previous = queue.value
        if (value == previous) return previous
        // Position updates and moving to the next item need no per-entry hashing or JSON rebuilding.
        if (value.entries === previous.entries && value.repeat == previous.repeat) {
            preferences.edit { putString("positionEntry", value.currentEntryId).putLong("position", value.positionMs) }
            mutableQueue.value = value
            return value
        }
        val records = value.entries.map { JSONObject().put("id", it.entryId).put("reference", reference(it.key)) }
        val snapshot = JSONObject().put("entries", JSONArray(records)).put("current", value.currentEntryId)
            .put("position", value.positionMs).put("repeat", value.repeat)
        preferences.edit { putString("snapshot", snapshot.toString()).remove("positionEntry").remove("position") }
        mutableQueue.value = value
        return value
    }
}
