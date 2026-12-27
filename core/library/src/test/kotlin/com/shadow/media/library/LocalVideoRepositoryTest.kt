package com.shadow.media.library

import android.content.Context
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.shadow.media.model.UnifiedPlaybackRequest
import com.shadow.media.provider.ProviderBrowseRequest
import com.shadow.media.provider.ProviderSearchRequest

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class LocalVideoRepositoryTest {
    private lateinit var context: Context
    @Before fun prepare() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("local_videos", 0).edit().clear().commit()
    }
    @Test fun `saved live links survive recreation and refresh without storage permission`() = runBlocking {
        val first = LocalVideoRepository(context)
        val video = first.addLink("https://example.com/live/index.m3u8?session=example")
        first.addLink("https://example.com/live/index.m3u8?session=example")
        val restored = LocalVideoRepository(context)
        restored.refresh()
        assertEquals(1, restored.videos().size)
        assertEquals(video.key, restored.detail(video.key).item.key)
        val candidate = restored.resolve(UnifiedPlaybackRequest(video.key, 12_000)).single()
        assertEquals(video.key.itemId, candidate.url)
        assertTrue(candidate.requiredHeaders.isEmpty())
    }
    @Test fun `concurrent additions retain every entry and browse search paginate`() = runBlocking {
        val repository = LocalVideoRepository(context)
        coroutineScope { (1..20).map { async { repository.addLink("https://example.com/film$it.mp4") } }.awaitAll() }
        assertEquals(20, repository.videos().size)
        val page = repository.browse(ProviderBrowseRequest(pageSize = 7))
        val next = repository.browse(ProviderBrowseRequest(pageToken = page.nextPageToken, pageSize = 7))
        assertEquals(7, page.items.size)
        assertEquals(20, page.totalCount)
        assertTrue(page.items.map { it.key }.intersect(next.items.map { it.key }.toSet()).isEmpty())
        assertEquals(1, repository.search(ProviderSearchRequest("film20")).items.size)
    }
    @Test fun `rejects non network schemes and embedded credentials before persisting`() = runBlocking {
        val repository = LocalVideoRepository(context)
        for (url in listOf("file:///private/movie.mp4", "javascript:alert(1)", "https://user:secret@example.com/a", "http://")) {
            try { repository.addLink(url); fail("Accepted $url") } catch (_: IllegalArgumentException) { }
        }
        assertTrue(repository.videos().isEmpty())
    }

    @Test fun unchangedPagesShareTheCatalogAndExternalUpdatesInvalidateIt() = runBlocking {
        val repository = LocalVideoRepository(context)
        val other = LocalVideoRepository(context)
        val original = repository.addLink("https://example.com/A.mp4")
        val initial = repository.videos()
        assertSame(initial.single(), repository.browse(ProviderBrowseRequest()).items.single())
        assertSame(initial.single(), repository.search(ProviderSearchRequest(" A ")).items.single())
        other.addLink("https://example.com/b.mp4")
        assertEquals(2, repository.videos().size)
        assertEquals(original.key, repository.detail(original.key).item.key)
        assertEquals(1, initial.size)
        repository.refresh()
        assertEquals(2, repository.videos().size)
    }

    @Test fun invalidOffsetsCannotOverflowAndOtherProviderKeysAreRejected() = runBlocking {
        val repository = LocalVideoRepository(context)
        val item = repository.addLink("https://example.com/video.mp4")
        for (token in listOf(Int.MAX_VALUE.toString(), Long.MAX_VALUE.toString())) {
            val page = repository.browse(ProviderBrowseRequest(pageToken = token))
            assertTrue(page.items.isEmpty())
            assertEquals(1, page.totalCount)
            assertNull(page.nextPageToken)
        }
        val key = item.key.copy(providerId = "other")
        assertTrue(runCatching { repository.detail(key) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { repository.resolve(UnifiedPlaybackRequest(key)) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { repository.siblings(key) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { repository.browse(ProviderBrowseRequest(parentKey = key)) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun legacyFolderSubtitlesAndSiblingScopesSurviveUntilFolderRemoval() = runBlocking {
        val folder = "content://videos/tree"
        val legacy = """[
            {"uri":"content://videos/1","name":"Film.mkv","group":"$folder","parent":"A","subtitles":[
                {"uri":"content://videos/1.srt","name":"Film.zh.srt"},
                {"uri":"content://videos/2.srt","name":"Film.S02E01.en.srt"},
                {"uri":"content://videos/3.srt","name":"Film.cut.en.srt"},
                {"uri":"content://videos/invalid","name":"bad.txt"},
                {"uri":"content://videos/1.ass","name":"Film.ass"}]},
            {"uri":"content://videos/2","name":"other.mkv","group":"$folder","parent":"A"},
            {"uri":"content://videos/3","name":"third.mkv","group":"$folder","parent":"B"}
        ]"""
        context.getSharedPreferences("local_videos", 0).edit().putString("items", legacy).commit()
        val repository = LocalVideoRepository(context)
        val key = repository.videos().first().key
        assertEquals(listOf("Film.mkv", "other.mkv"), repository.siblings(key).map { it.title })
        val candidate = repository.resolve(UnifiedPlaybackRequest(key)).single()
        assertEquals(listOf("Film.zh.srt", "Film.ass"), candidate.subtitles.map { it.label })
        assertEquals("zh", candidate.subtitles.first().language)
        repository.removeFolder(folder)
        assertTrue(repository.videos().isEmpty())
        assertTrue(runCatching { repository.detail(key) }.isFailure)
        assertTrue(runCatching { repository.resolve(UnifiedPlaybackRequest(key)) }.isFailure)
    }
}
