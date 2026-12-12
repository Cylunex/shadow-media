package com.shadow.media.network

import com.shadow.media.model.ExternalCatalogSite
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedPlaybackRequest
import com.shadow.media.provider.ProviderSearchRequest
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TvBoxHttpMediaProviderTest {
    private val site = ExternalCatalogSite("fixture", "sub", "Fixture", "https://example.com/catalog", false)

    private fun provider(body: () -> String) = TvBoxHttpMediaProvider(site, OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body().toResponseBody()).build()
        }.build())

    private fun episodes(count: Int): String {
        val urls = (1..count).joinToString("#") { "Episode $it\$https://example.com/$it.mp4" }
        return """{"list":[{"vod_id":"series","vod_name":"Show","vod_play_url":"$urls"}]}"""
    }

    @Test fun updatingATitleDropsRemovedEpisodes() = runBlocking {
        var count = 2
        val catalog = provider { episodes(count) }
        val parent = MediaKey(catalog.descriptor.id, "series")
        val old = catalog.detail(parent).children.last().key
        count = 1
        catalog.detail(parent)
        try {
            catalog.resolve(UnifiedPlaybackRequest(old))
            fail("a removed episode must not play from the previous detail")
        } catch (e: IOException) {
            assertEquals("分集或线路已变更", e.message)
        }
    }

    @Test fun forcedRefreshNeverReusesTheRemovedTitleOrItsEpisodes() = runBlocking {
        var body = episodes(1)
        val catalog = provider { body }
        val key = catalog.detail(MediaKey(catalog.descriptor.id, "series")).children.single().key
        body = """{"list":[]}"""
        for (refresh in listOf(true, false)) {
            try {
                catalog.resolve(UnifiedPlaybackRequest(key, refresh = refresh))
                fail("the old playback URL must be invalidated")
            } catch (e: IOException) {
                assertEquals("站点没有返回详情", e.message)
            }
        }
    }

    @Test fun episodesBeyondCacheCapacityResolveFromTheCurrentResponse() = runBlocking {
        val payload = episodes(2100)
        val catalog = provider { payload }
        val key = MediaKey(catalog.descriptor.id, "series::0::0")
        val result = catalog.resolve(UnifiedPlaybackRequest(key, refresh = true))
        assertEquals("https://example.com/1.mp4", result.single().url)
    }

    @Test fun cancellationStopsTheInFlightHttpCall() = runBlocking {
        val started = CompletableDeferred<Call>()
        val cancelled = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    cancelled.complete(Unit)
                    release.countDown()
                }
            }).addInterceptor { chain ->
                started.complete(chain.call())
                release.await(5, TimeUnit.SECONDS)
                throw IOException("request closed")
            }.build()
        val task = launch { TvBoxHttpMediaProvider(site, client).search(ProviderSearchRequest("Show")) }
        try {
            withTimeout(3000) {
                val call = started.await()
                task.cancel()
                cancelled.await()
                task.join()
                assertTrue(call.isCanceled())
                assertTrue(task.isCancelled)
            }
        } finally {
            release.countDown()
        }
    }
}
