package com.shadow.media.library

import com.shadow.media.database.LibraryAssetEntity
import com.shadow.media.database.ResourceTaskEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class OfflineRepositoryTest {
    private val asset = LibraryAssetEntity("song", "catalog", "song", "歌曲", kind = "MUSIC", format = "mp3", revision = "v2", addedAt = 1)
    private val paused = ResourceTaskEntity(asset.id, "op", asset.revision, "OFFLINE_PAUSED", "MEDIA3",
        bytes = 50, totalBytes = 100, validator = "E:original", updatedAt = 1)
    private val commands = mutableListOf<String>()
    private lateinit var repository: OfflineRepository
    private val original = LibraryResources.mediaOffline

    @Before fun setup() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val library = LibraryRepository(context)
        repository = OfflineRepository(context, library)
        library.dao.putAsset(asset)
        repository.dao.put(paused)
        LibraryResources.mediaOffline = { _, action -> commands += action }
    }

    @After fun restore() { LibraryResources.mediaOffline = original }

    @Test fun repeatedResumeAndEnqueueKeepTheSamePendingDownload() = runBlocking {
        repository.retry(paused)
        repository.retry(paused)
        repository.enqueue(asset)
        assertEquals(listOf("resume"), commands)
        val current = requireNotNull(repository.dao.task(asset.id))
        assertEquals(paused.copy(state = "OFFLINE_PENDING", updatedAt = current.updatedAt), current)
    }

    @Test fun closingScreenAfterRecordingIntentStillDispatchesToTheService() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        LibraryResources.mediaOffline = { _, action ->
            entered.complete(Unit)
            release.await()
            commands += action
        }
        val job = launch { repository.retry(paused) }
        try { withTimeout(5000) { entered.await() }; job.cancel() }
        finally { release.complete(Unit) }
        job.join()
        assertEquals(listOf("resume"), commands)
        assertEquals("OFFLINE_PENDING", repository.dao.task(asset.id)?.state)
    }

    @Test fun staleRetryCannotRestartACompletedDownload() = runBlocking {
        val completed = paused.copy(state = "OFFLINE_AVAILABLE", bytes = 100)
        repository.dao.put(completed)
        repository.retry(paused)
        assertTrue(commands.isEmpty())
        assertEquals(completed, repository.dao.task(asset.id))
    }

    @Test fun changedRevisionDiscardsPartialDataAndIgnoresLateCallbacks() = runBlocking {
        val old = paused.copy(revision = "v1")
        repository.dao.put(old)
        repository.retry(old)
        val fresh = requireNotNull(repository.dao.task(asset.id))
        assertEquals(listOf("remove", "enqueue"), commands)
        assertNotEquals(old.operationId, fresh.operationId)
        assertEquals(asset.revision, fresh.revision)
        assertEquals("", fresh.validator)
        assertEquals(0L, fresh.bytes)
        assertEquals(-1L, fresh.totalBytes)
        repository.dao.progress(asset.id, old.operationId, 90, 100)
        repository.dao.delete(asset.id, old.operationId)
        assertEquals(fresh, repository.dao.task(asset.id))
    }

    @Test fun failedRestartIsRetryableEvenWhenTheServiceCannotStart() = runBlocking {
        val old = paused.copy(state = "OFFLINE_FAILED")
        repository.dao.put(old)
        LibraryResources.mediaOffline = { _, action -> if (action == "enqueue") error("start rejected") }
        try { repository.retry(old); fail("restart should fail") }
        catch (error: IllegalStateException) { assertEquals("start rejected", error.message) }
        val fresh = requireNotNull(repository.dao.task(asset.id))
        assertNotEquals(old.operationId, fresh.operationId)
        assertEquals("OFFLINE_FAILED", fresh.state)
        assertTrue(repository.dao.activeMedia().isEmpty())
    }
}
