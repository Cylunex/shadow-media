package com.shadow.media

import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.ExternalSourceKind
import com.shadow.media.model.ExternalSourceSummary
import com.shadow.media.model.UnifiedPlaybackRequest
import com.shadow.media.provider.ProviderBrowseRequest
import com.shadow.media.provider.ProviderSearchRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LiveMediaProviderTest {
    private val source = ExternalSourceSummary("guide", "电视", "https://example.com/tv",
        ExternalSourceKind.LIVE_PLAYLIST, inspectedAtEpochMs = 1)
    private fun line(n: Int, stream: Int = 1) = ExternalMediaEntry("$n-$stream", source.id,
        "台$n", "https://example.com/$n/$stream", group = if (n % 2 == 0) "新闻" else "影视", epgId = "tv::$n")

    @Test fun pagingResumesAtNextMatchingChannelAndStopsOnAnExactBoundary() = runBlocking {
        val provider = LiveMediaProvider(source, (1..9).map { line(it) } + line(2, 2))
        val first = provider.search(ProviderSearchRequest(" 新闻 ", pageSize = 2))
        assertEquals(listOf("台2", "台4"), first.items.map { it.title })
        val last = provider.search(ProviderSearchRequest("新闻", pageToken = requireNotNull(first.nextPageToken), pageSize = 2))
        assertEquals(listOf("台6", "台8"), last.items.map { it.title })
        assertNull(last.nextPageToken)
        assertTrue(provider.browse(ProviderBrowseRequest(pageToken = "999")).items.isEmpty())
        assertEquals(listOf("台8", "台9"), provider.browse(ProviderBrowseRequest(pageToken = "7")).items.map { it.title })
    }

    @Test fun channelNamesThatLookLikeStreamKeysCannotHijackAnotherChannelsLine() = runBlocking {
        val provider = LiveMediaProvider(source, listOf(line(2), line(2, 2),
            line(3).copy(epgId = "tv::2::1"), line(4).copy(epgId = "tv::2::1:")))
        val channels = provider.browse(ProviderBrowseRequest()).items
        val children = provider.detail(channels.first().key).children
        assertEquals("guide:tv::2::0", children.first().key.itemId)
        assertTrue(channels.none { it.key == children[1].key })
        assertEquals(children[1], provider.detail(children[1].key).item)
        assertEquals(line(2, 2).url, provider.resolve(UnifiedPlaybackRequest(children[1].key)).single().url)
        assertEquals(line(3).url, provider.resolve(UnifiedPlaybackRequest(channels[1].key)).single().url)
        assertEquals(line(4).url, provider.resolve(UnifiedPlaybackRequest(channels[2].key)).single().url)
    }

    @Test fun secondStreamKeepsItsNumberAndAddressWhenReopened() = runBlocking {
        val provider = LiveMediaProvider(source, listOf(line(2), line(2, 2)))
        val channel = provider.browse(ProviderBrowseRequest()).items.single()
        val second = provider.detail(channel.key).children[1]
        assertEquals("台2 · 线路 2", provider.detail(second.key).item.title)
        assertEquals(line(2, 2).url, provider.resolve(UnifiedPlaybackRequest(second.key)).single().url)
        assertEquals(line(2).url, provider.resolve(UnifiedPlaybackRequest(channel.key)).single().url)
        assertTrue(runCatching { provider.detail(second.key.copy(providerId = "other")) }.isFailure)
    }
}
