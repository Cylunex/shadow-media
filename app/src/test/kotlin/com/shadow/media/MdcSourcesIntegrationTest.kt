package com.shadow.media

import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class MdcSourcesIntegrationTest {
    @Test fun localAndOpenListPlayback() = runBlocking {
        val receipt = System.getenv("MDC_VALIDATION_RECEIPT").orEmpty()
        assumeTrue("Run the isolated source integration check", receipt.isNotEmpty())
        val root = requireNotNull(System.getenv("MDC_VALIDATION_URL")).toHttpUrl()
        require(root.host == "127.0.0.1" && root.encodedPath == "/" && !root.isHttps)
        val client = OkHttpClient.Builder().followRedirects(false).build()
        val provider = MdcMediaProvider(CatalogConnection(
            name = "Test", kind = CatalogKind.OPDS, url = root.toString(), username = UUID.randomUUID().toString(),
            token = "REPLACE_MOBILE_TOKEN", allowHttp = true,
        ), client)
        provider.checkConnection()
        val cards = provider.queuePage(7, null, libraryOnly = true).items
        val expected = setOf("test-local", "test-cloud")
        assertEquals(expected, cards.map { it.id }.toSet())
        assertEquals(expected.size, cards.size)
        assertEquals(expected, provider.queuePage(7, null).items.map { it.id }.toSet())
        val paths = cards.sortedBy { it.id }.map { card ->
            val first = provider.queueResolve(card)
            val entry = provider.queueResolve(card, first.selected, refresh = true).streams.single().second
            val url = entry.url.toHttpUrl()
            assertEquals(root, url.resolve("/"))
            assertTrue(url.encodedPath.startsWith("/api/media/v1/swipe/queue/"))
            assertNull(url.query)
            val request = Request.Builder().url(url).header("Range", "bytes=0-255").apply {
                entry.requestHeaders.forEach { (key, value) -> header(key, value) }
            }.build()
            client.newCall(request).execute().use {
                assertEquals(206, it.code)
                assertTrue(it.header("Content-Range").orEmpty().startsWith("bytes 0-255/"))
                assertEquals(256, it.body!!.bytes().size)
            }
            url.encodedPath
        }
        assertEquals(2, paths.distinct().size)
        val file = File(receipt)
        require(file.createNewFile())
        file.writeText(paths.joinToString("\n"))
    }
}
