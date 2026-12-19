package com.shadow.media

import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.provider.ProviderBrowseRequest
import com.shadow.media.provider.ProviderSearchRequest
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class MdcIntegrationTest {
    @Test fun realMobileCatalogAndPlaylistContract() = runBlocking {
        val url = System.getenv("MDC_VALIDATION_URL").orEmpty()
        assumeTrue("Run scripts/verify-mdc-integration.py for an isolated MDC service", url.isNotEmpty())
        val base = url.toHttpUrl()
        require(base.host == "127.0.0.1" && base.encodedPath == "/" && !base.isHttps)
        val owner = UUID.randomUUID().toString()
        val connection = CatalogConnection(name = "Fixture", kind = CatalogKind.OPDS, url = url,
            username = owner, token = "REPLACE_MOBILE_TOKEN", allowHttp = true)
        val provider = MdcMediaProvider(connection, OkHttpClient())
        provider.checkConnection()
        assertTrue(MdcTvBoxProvider(provider).supported())
        assertTrue("queue_v1" in provider.features())
        val merged = provider.queuePage(1, null).items.single()
        assertEquals("fixture-lighthouse", merged.id)
        assertEquals("queue", merged.site)
        val local = provider.queueResolve(merged)
        assertEquals(2, local.choices.size)
        val file = local.streams.single().second
        val ranged = okhttp3.Request.Builder().url(file.url).header("Range", "bytes=0-3").apply {
            file.requestHeaders.forEach { (key, value) -> header(key, value) }
        }.build()
        OkHttpClient().newCall(ranged).execute().use {
            assertEquals(206, it.code)
            assertEquals("test", it.body!!.string())
        }
        val remote = provider.queueResolve(merged, local.choices.last()).streams.single().second
        assertTrue(remote.url.startsWith(url + "api/media/v1/swipe/plugins/stream/"))
        assertEquals(file.credentialOrigin, remote.credentialOrigin)
        val first = provider.browse(ProviderBrowseRequest(pageSize = 1))
        val next = provider.browse(ProviderBrowseRequest(pageSize = 1, pageToken = requireNotNull(first.nextPageToken)))
        assertNull(next.nextPageToken)
        assertEquals(setOf("fixture-lighthouse", "fixture-harbor"), setOf(first.items.single().key.itemId, next.items.single().key.itemId))
        val work = provider.search(ProviderSearchRequest("Lighthouse")).items.single()
        assertEquals("fixture-lighthouse", work.key.itemId)
        assertEquals(90_000L, provider.detail(work.key).item.durationMs)
        val request = UUID.randomUUID().toString()
        val created = provider.newPlaylist("Fixture", request, work.key.itemId)
        assertEquals(created.id, provider.newPlaylist("Fixture", request, work.key.itemId).id)
        val saved = provider.listDirectory(true, work.key.itemId).single()
        assertTrue(saved.containsWork)
        val updated = provider.setMember(saved, work.key.itemId, false)
        assertTrue(updated.revision > saved.revision)
        assertFalse(provider.listDirectory(true, work.key.itemId).single().containsWork)
    }
}
