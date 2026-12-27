package com.shadow.media

import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Optional check against a disposable loopback library. Only opaque MDC paths leave the client. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class MdcAssociationTest {
    @Test fun switchSourcesOfOneWorkInMixedQueue() = runBlocking {
        val path = System.getenv("MDC_ASSOCIATION_CONFIG").orEmpty()
        assumeTrue("Requires a private multi-source fixture", path.isNotEmpty())
        val config = JSONObject(File(path).readText())
        val root = config.getString("url").toHttpUrl()
        require(root.host == "127.0.0.1" && root.encodedPath == "/" && !root.isHttps)
        val http = OkHttpClient.Builder().followRedirects(false).readTimeout(35, TimeUnit.SECONDS).build()
        val provider = MdcMediaProvider(CatalogConnection(
            name = "Test", kind = CatalogKind.OPDS, url = root.toString(), username = UUID.randomUUID().toString(),
            token = config.getString("token"), allowHttp = true,
        ), http)
        provider.checkConnection()
        val work = config.getString("id")
        val query = config.getString("query")
        val library = provider.queuePage(7, null, libraryOnly = true, query = query).items.single { it.id == work }
        assertEquals("queue", library.site)
        assertEquals(2, provider.queueResolve(library).choices.size)
        val matches = mutableListOf<QueueCard>()
        var cursor: String? = null
        for (page in 1..3) {
            val batch = provider.queuePage(7, cursor, query = query)
            matches += batch.items.filter { it.key == library.key }
            cursor = batch.next ?: break
        }
        val merged = matches.single()
        val focused = provider.queuePage(7, null, workId = work).items.single()
        assertEquals(library.key, focused.key)
        val mixed = provider.queuePage(7, null).items.single { it.key == merged.key }
        val choices = provider.queueResolve(merged).choices
        for (card in listOf(focused, mixed)) {
            val ids = provider.queueResolve(card).choices.map { it.id }.toSet()
            assertTrue(choices.all { it.id in ids })
        }
        val selected = listOf("本库", "网盘").map { type -> choices.single { it.label.startsWith(type) } } +
            choices.filter { it.label.startsWith("在线") }
                .distinctBy { it.label.split(" · ").getOrNull(1) }.take(2)
        assertEquals(4, selected.size)
        val paths = (selected + selected.first()).map { choice ->
            val resolved = provider.queueResolve(merged, choice)
            assertTrue(choice.matches(resolved.selected) || choice.expandsTo(resolved.selected))
            val online = resolved.selected.id.startsWith("site-")
            val entry = resolved.streams.first().second
            val url = entry.url.toHttpUrl()
            require(url.resolve("/") == root && url.query == null)
            require(url.encodedPath.startsWith("/api/media/v1/swipe/"))
            val request = Request.Builder().url(url).apply {
                if (!online) header("Range", "bytes=0-255")
                entry.requestHeaders.forEach { (name, value) -> header(name, value) }
            }.build()
            http.newCall(request).execute().use {
                assertEquals(if (online) 200 else 206, it.code)
                if (it.header("Content-Type").orEmpty().contains("mpegurl", ignoreCase = true)) {
                    assertEquals("#EXTM3U", it.body.source().readUtf8LineStrict())
                } else {
                    assertTrue(it.body.source().request(128))
                }
            }
            url.encodedPath
        }
        assertEquals(paths.first(), paths.last())
        assertEquals(4, paths.toSet().size)
        val receipt = File(config.getString("receipt"))
        require(receipt.createNewFile())
        receipt.writeText(paths.joinToString("\n"))
    }
}
