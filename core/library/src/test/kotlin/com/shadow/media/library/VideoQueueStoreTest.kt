package com.shadow.media.library

import android.content.Context
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.shadow.media.model.*

@RunWith(RobolectricTestRunner::class) @Config(manifest = Config.NONE, sdk = [28])
class VideoQueueStoreTest {
    private val context get() = RuntimeEnvironment.getApplication() as Context
    private val movie = UnifiedMediaItem(MediaKey("local-video", "https://example.com/movie.mp4?signature=secret"), "movie", "Video")
    @Before fun clear() { context.getSharedPreferences("video_queue", 0).edit().clear().commit() }
    @Test fun `queue persists duplicates order position and repeat without stream addresses`() {
        val store = VideoQueueStore(context)
        val queue = store.start(listOf(movie, movie))
        store.select(queue.entries.last().entryId)
        store.position(queue.entries.last().entryId, 42_000)
        store.repeat(true)
        val snapshot = context.getSharedPreferences("video_queue", 0).getString("snapshot", "")!!
        assertFalse(snapshot.contains("example.com")); assertFalse(snapshot.contains("secret"))
        val restored = VideoQueueStore(context)
        restored.restore(listOf(movie))
        assertEquals(queue.entries.map { it.entryId }, restored.queue.value.entries.map { it.entryId })
        assertEquals(42_000L, restored.queue.value.positionMs)
        assertTrue(restored.queue.value.repeat)
        assertFalse(restored.active)
    }
    @Test fun `late snapshot from previous entry cannot overwrite the new current entry`() {
        val store = VideoQueueStore(context)
        val queue = store.start(listOf(movie, movie))
        store.advance()
        store.position(queue.entries.first().entryId, 90_000)
        assertEquals(0L, store.queue.value.positionMs)
        assertEquals(queue.entries.last().entryId, store.queue.value.currentEntryId)
    }
    @Test fun `removed current file relocates paused restoration and clears stale position`() {
        val store = VideoQueueStore(context)
        store.start(listOf(movie, movie.copy(key = MediaKey("local-video", "content://videos/2"))))
        store.position(store.queue.value.currentEntryId!!, 30_000)
        val restored = VideoQueueStore(context)
        restored.restore(listOf(movie.copy(key = MediaKey("local-video", "content://videos/2"))))
        assertEquals(1, restored.queue.value.entries.size)
        assertEquals(0L, restored.queue.value.positionMs)
    }

    @Test fun failedAdvanceRestoresThePreviousOccurrenceWithoutUndoingANewerSelectionOrRemoval() {
        val store = VideoQueueStore(context)
        val (previous, failed, next) = store.start(listOf(movie, movie, movie)).entries.map { it.entryId }
        store.advance(previous)
        assertEquals(VideoQueueStore.FailureResult.RESTORED, store.restoreAfterFailure(failed, previous, 20_000))
        assertEquals(previous, store.queue.value.currentEntryId)
        assertEquals(20_000L, store.queue.value.positionMs)
        store.select(next)
        assertEquals(VideoQueueStore.FailureResult.SUPERSEDED, store.restoreAfterFailure(failed, previous, 31_000))
        assertEquals(next, store.queue.value.currentEntryId)
        store.remove(previous)
        store.select(failed)
        assertEquals(VideoQueueStore.FailureResult.REMOVED, store.restoreAfterFailure(failed, previous, 31_000))
        assertFalse(store.active)
        assertEquals(failed, store.queue.value.currentEntryId)
        assertEquals(0L, store.queue.value.positionMs)
    }

    @Test fun firstAppendCanBeActivatedAndSingleOccurrenceRepeatStartsAtZero() {
        val store = VideoQueueStore(context)
        val first = store.append(movie)
        assertFalse(store.active)
        assertEquals(first.entries.single(), store.activate().current)
        store.position(first.currentEntryId!!, 42_000)
        assertNull(store.advance())
        store.repeat(true)
        val replay = requireNotNull(store.advance())
        assertEquals(first.currentEntryId, replay.currentEntryId)
        assertEquals(0L, replay.positionMs)
        val reopened = VideoQueueStore(context)
        reopened.restore(listOf(movie))
        assertEquals(replay, reopened.queue.value)
    }

    @Test fun oversizedDirectoriesKeepTheChosenItemAndNeverPersistUnrestorableEntries() {
        val items = List(VideoQueueStore.MAX_ENTRIES + 10) { movie.copy(key = MediaKey("local-video", "content://videos/$it")) }
        val store = VideoQueueStore(context)
        val target = items.lastIndex - 2
        val queue = store.start(items, target)
        assertEquals(VideoQueueStore.MAX_ENTRIES, queue.entries.size)
        assertEquals(items[target].key, queue.current!!.key)
        assertEquals(queue, store.append(movie))
        val restored = VideoQueueStore(context)
        restored.restore(items)
        assertEquals(queue, restored.queue.value)
        assertEquals(items[target + 1].key, store.advance(queue.currentEntryId)!!.current!!.key)
        assertNull(store.advance(queue.currentEntryId))
    }

    @Test fun progressAndSelectionDoNotRebuildEntriesAndFollowTheSelectedDuplicate() {
        val prefs = context.getSharedPreferences("video_queue", 0)
        val store = VideoQueueStore(context)
        val queue = store.start(listOf(movie, movie))
        val original = prefs.getString("snapshot", null)
        store.position(queue.currentEntryId!!, 25_000)
        val next = requireNotNull(store.advance())
        store.position(next.currentEntryId!!, 32_000)
        assertEquals(original, prefs.getString("snapshot", null))
        val restored = VideoQueueStore(context)
        restored.restore(listOf(movie))
        assertEquals(next.copy(positionMs = 32_000), restored.queue.value)
        store.remove(next.currentEntryId!!)
        restored.restore(listOf(movie))
        assertEquals(queue.currentEntryId, restored.queue.value.currentEntryId)
        assertEquals(0L, restored.queue.value.positionMs)
    }

    @Test fun legacySnapshotAndReplacementProgressSurviveRestart() {
        val other = movie.copy(key = MediaKey("local-video", "content://videos/2"))
        val entries = org.json.JSONArray()
        listOf(movie, other).forEachIndexed { index, item ->
            val legacy = java.security.MessageDigest.getInstance("SHA-256").digest(item.key.stableId.toByteArray())
                .joinToString("") { "%02x".format(it) }
            entries.put(org.json.JSONObject().put("id", "old-$index").put("reference", legacy))
        }
        val snapshot = org.json.JSONObject().put("entries", entries).put("current", "old-0").put("position", 42_000)
        context.getSharedPreferences("video_queue", 0).edit().putString("snapshot", snapshot.toString()).commit()
        val store = VideoQueueStore(context)
        store.restore(listOf(movie, other))
        assertEquals(42_000L, store.queue.value.positionMs)
        store.restore(listOf(other))
        assertEquals("old-1", store.queue.value.currentEntryId)
        assertEquals(0L, store.queue.value.positionMs)
        store.position("old-1", 1_000)
        val restarted = VideoQueueStore(context)
        restarted.restore(listOf(movie, other))
        assertEquals("old-1", restarted.queue.value.currentEntryId)
        assertEquals(1_000L, restarted.queue.value.positionMs)
    }
}
