package com.shadow.media.network

import com.shadow.media.model.MediaKey
import com.shadow.media.model.NetworkStorageConnection
import com.shadow.media.model.NetworkStorageKind
import com.shadow.media.model.UnifiedPlaybackRequest
import com.shadow.media.provider.ProviderBrowseRequest
import com.shadow.media.provider.ProviderSearchRequest
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NetworkStorageRepositoryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `OpenList counts invalid rows and stops on repeated pages`() = runBlocking {
        val responses = ArrayDeque(
            listOf(
                """{"total":4,"content":[null,{"name":"A.mkv"}]}""",
                """{"total":4,"content":[{"name":"A.mkv"},{"name":"B.mkv"}]}""",
                """{"total":5000,"content":[{"name":"C.mkv"}]}""",
                """{"total":5000,"content":[{"name":"C.mkv"}]}""",
            )
        )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = """{"code":200,"data":${responses.removeFirst()}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val backend = OpenListBackend(connection, client, Json)

        assertEquals(listOf("/A.mkv", "/B.mkv"), backend.list("/").map { it.path })
        assertEquals(listOf("/C.mkv"), backend.list("/").map { it.path })
        assertTrue(responses.isEmpty())
    }

    @Test
    fun `metadata and posters match the whole directory even on a one item page`() = runBlocking {
        val rows = listOf(
            file("B.mkv"), file("A.mkv"), file("movie.nfo"), file("b.NFO"),
            file("poster.jpg"), file("A-thumb.png"), file("B.jpeg"), file("B_POSTER.WebP"),
        )
        val backend = FakeBackend({ rows }) { path ->
            "<movie><title>$path</title></movie>".encodeToByteArray()
        }
        val provider = backend.provider()
        val first = provider.browse(ProviderBrowseRequest(pageSize = 1))
        val second = provider.browse(ProviderBrowseRequest(pageToken = first.nextPageToken, pageSize = 1))

        assertEquals("A", first.items.single().title)
        assertEquals("/poster.jpg", first.items.single().posterUrl)
        assertEquals("/b.NFO", second.items.single().title)
        assertEquals("/B_POSTER.WebP", second.items.single().posterUrl)
        assertNull(second.nextPageToken)
    }

    @Test
    fun `failed sidecars fall back and changed NFO is reloaded`() = runBlocking {
        var version = 1L
        var reads = 0
        val backend = FakeBackend({
            listOf(
                file("Demo.mp4").copy(thumbnailUrl = "https://example.com/thumb"),
                file("movie.nfo").copy(modifiedAtEpochMs = version), file("poster.jpg"),
            )
        }) {
            if (++reads == 1) throw IOException("Unavailable")
            "<movie><title>Version $version</title></movie>".encodeToByteArray()
        }
        val provider = backend.provider { _, _ -> throw IOException("Missing artwork") }
        val key = MediaKey(provider.descriptor.id, "/Demo.mp4")
        val fallback = provider.detail(key).item
        assertEquals("Demo", fallback.title)
        assertEquals("https://example.com/thumb", fallback.posterUrl)
        assertEquals("Version 1", provider.detail(key).item.title)
        assertEquals("Version 1", provider.detail(key).item.title)
        version++
        assertEquals("Version 2", provider.detail(key).item.title)
        assertEquals(3, reads)
    }

    @Test
    fun searchPagesReuseOneTraversalButNewQueriesRefreshTheListing() = runBlocking {
        var rows = listOf(file("Movie 1.mkv"), file("Movie 2.mkv"), file("Film.mkv"))
        val backend = FakeBackend({ rows })
        val provider = backend.provider()
        val query = ProviderSearchRequest("Movie", pageSize = 1)
        val first = provider.search(query)
        rows = listOf(file("Movie 3.mkv"), file("Film.mkv"))
        val next = provider.search(query.copy(pageToken = first.nextPageToken))
        assertEquals("/Movie 2.mkv", next.items.single().key.itemId)
        assertEquals(1, backend.listed.size)
        assertEquals("/Movie 3.mkv", provider.search(query).items.single().key.itemId)
        rows = listOf(file("Movie 4.mkv"), file("Film.mkv"))
        assertEquals("/Movie 4.mkv", provider.search(query.copy(pageToken = "0")).items.single().key.itemId)
        assertEquals("Film", provider.search(ProviderSearchRequest("Film")).items.single().title)
        assertEquals(4, backend.listed.size)
    }

    @Test(expected = IOException::class)
    fun failedRootSearchCanBeRetriedInsteadOfReportingNoMatches() = runBlocking {
        FakeBackend({ throw IOException("offline") }).provider().search(ProviderSearchRequest("Movie"))
        Unit
    }

    @Test(expected = CancellationException::class)
    fun `search does not swallow cancellation`() = runBlocking {
        val backend = FakeBackend({ throw CancellationException() })
        backend.provider().search(ProviderSearchRequest("Movie"))
        Unit
    }

    @Test
    fun `search bounds large folders and visits each directory once`() = runBlocking {
        val root = RemoteFile("/", "root", true)
        val sub = RemoteFile("/child", "child", true)
        val backend = FakeBackend({ path ->
            if (path == "/") listOf(root, sub, sub) else listOf(RemoteFile("/child/movie.nfo", "movie.nfo", false))
        }) { "<movie><title>Folder title</title></movie>".encodeToByteArray() }
        val folder = backend.provider().search(ProviderSearchRequest("child"))
        assertEquals("Folder title", folder.items.single().title)
        assertEquals(listOf("/", "/child"), backend.listed)

        val large = FakeBackend({ List(1_500) { file("Movie-$it.mkv") } })
        val page = large.provider().search(ProviderSearchRequest("movie", pageToken = "998"))
        assertEquals(1_000, page.totalCount)
        assertEquals(2, page.items.size)
        assertNull(page.nextPageToken)
    }

    @Test
    fun `uncached video or local STRM target and subtitles use one listing`() = runBlocking {
        val rows = listOf(file("Demo.strm"), file("Demo.iso").copy(size = 123), file("Demo.en.srt"))
        val backend = FakeBackend({ rows }) { "Demo.iso".encodeToByteArray() }
        val provider = backend.provider()
        for (path in listOf("/Demo.iso", "/Demo.strm")) {
            val request = UnifiedPlaybackRequest(MediaKey(provider.descriptor.id, path))
            val candidate = provider.resolve(request).single()
            assertEquals("/Demo.iso?size=123", candidate.url)
            assertTrue(candidate.isDiscImage)
            assertEquals("Demo.en.srt", candidate.subtitles.single().label)
        }
        assertEquals(listOf("/", "/"), backend.listed)
    }

    @Test
    fun `shared artwork downloads once and only the final file remains`() = runBlocking {
        val reads = AtomicInteger()
        val backend = FakeBackend({ emptyList() }) {
            reads.incrementAndGet()
            yield()
            "poster".encodeToByteArray()
        }
        val directory = temp.newFolder()
        val cache = NetworkArtworkCache(directory)
        val files = List(12) { async { cache.get(backend, "/poster.jpg") } }.awaitAll()
        assertEquals(1, reads.get())
        val poster = directory.listFiles()!!.single()
        assertEquals("poster", poster.readText())
        assertTrue(files.all { it == poster })
    }

    private class FakeBackend(
        val rows: (String) -> List<RemoteFile>,
        val readBytes: suspend (String) -> ByteArray = { error("Unexpected read of $it") },
    ) : NetworkBackend {
        override val connection = NetworkStorageRepositoryTest.connection
        val listed = mutableListOf<String>()
        override suspend fun list(path: String): List<RemoteFile> {
            listed += path
            return rows(path)
        }
        override suspend fun read(path: String, maxBytes: Int) = readBytes(path)
        override suspend fun resolve(file: RemoteFile) = ResolvedResource("${file.path}?size=${file.size}")
        fun provider(artwork: suspend (NetworkBackend, String) -> String? = { _, path -> path }) =
            NetworkStorageMediaProvider(connection, this, artwork) { _, _ -> null }
    }

    private companion object {
        val connection = NetworkStorageConnection("test", "Test", NetworkStorageKind.OPENLIST, "https://example.com/")
        fun file(name: String) = RemoteFile("/$name", name, false)
    }
}
