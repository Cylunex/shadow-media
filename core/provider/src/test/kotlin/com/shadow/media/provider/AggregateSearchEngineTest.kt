package com.shadow.media.provider

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import com.shadow.media.model.MediaDetail
import com.shadow.media.model.MediaKey
import com.shadow.media.model.PlaybackCandidate
import com.shadow.media.model.ProviderCapability
import com.shadow.media.model.ProviderDescriptor
import com.shadow.media.model.ProviderKind
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.model.UnifiedMediaPage
import com.shadow.media.model.UnifiedPlaybackRequest

class AggregateSearchEngineTest {
    @Test
    fun `merges partial results and ranks exact title first`() = runBlocking {
        val exact = SearchProvider("a", "源 A", listOf(item("a", "银河")))
        val partial = SearchProvider("b", "源 B", listOf(item("b", "银河护卫队")))
        val broken = SearchProvider("c", "源 C", emptyList(), IllegalStateException("offline"))

        val result = AggregateSearchEngine().search(
            listOf(partial, broken, exact),
            ProviderSearchRequest("银河"),
        )

        assertEquals("银河", result.items.first().title)
        assertEquals(2, result.items.size)
        assertEquals("c", result.failures.single().providerId)
        assertTrue(result.failures.single().message.contains("offline"))
    }

    @Test fun aPartiallySuccessfulPageRetainsItsItemsAndRetryCursor() = runBlocking {
        val entry = item("warehouse", "银河")
        val provider = SearchProvider("warehouse", "影视仓", listOf(entry), failedSites = listOf("站点 A"))
        val result = AggregateSearchEngine().search(listOf(provider), ProviderSearchRequest("银河", pageToken = "2"))
        assertEquals(listOf(entry), result.items)
        assertEquals("2", result.failures.single().pageToken)
        assertTrue(result.failures.single().message.contains("站点 A"))
    }

    @Test fun snapshotsOnlyScoreEachDistinctKeyOnceAndKeepPreviousResultsImmutable() = runBlocking {
        val pages = (1..8).map { number ->
            val id = "source-$number"
            val batch = (1..60).map { item(id, "银河 $it") }
            SearchProvider(id, id, batch + batch.first())
        }
        var scores = 0
        val results = AggregateSearchEngine().searchSnapshots(pages, ProviderSearchRequest(" 银河 ")) {
            scores++
            if (it.key.providerId == "source-8") 0 else 1
        }.toList()
        assertEquals(480, scores)
        assertEquals((0..8).map { it * 60 }, results.map { it.items.size })
        assertEquals("source-8", results.last().items.first().key.providerId)
    }

    @Test fun compositeIdsDoNotCollideAndTiesAreIndependentOfArrivalOrder() = runBlocking {
        val a = item("a", "b:c").copy(title = "同名")
        val b = item("a:b", "c").copy(title = "同名")
        val providers = listOf(SearchProvider("a:b", "乙", listOf(b)), SearchProvider("a", "甲", listOf(a)))
        for (order in listOf(providers, providers.reversed())) {
            val result = AggregateSearchEngine(concurrency = 1).search(order, ProviderSearchRequest("同名"))
            assertEquals(listOf(a, b), result.items)
        }
    }

    @Test fun providerTimeoutCompletesItsSnapshotAndDoesNotCancelOtherSources() = runBlocking {
        val slow = SearchProvider("slow", "慢", emptyList(), onSearch = { withTimeout(1) { awaitCancellation() } })
        val fast = SearchProvider("fast", "快", listOf(item("fast", "银河")))
        val result = AggregateSearchEngine().search(listOf(slow, fast), ProviderSearchRequest("银河"))
        assertTrue(result.pendingProviderIds.isEmpty())
        assertEquals("slow", result.failures.single().providerId)
        assertEquals("银河", result.items.single().title)
    }

    @Test fun cancellingSearchCancelsActiveRequestAndSkipsQueuedProviders() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var cancelled = false
        var queuedRan = false
        val active = SearchProvider("active", "甲", emptyList(), onSearch = {
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled = true }
        })
        val queued = SearchProvider("queued", "乙", emptyList(), onSearch = { queuedRan = true })
        val task = async { AggregateSearchEngine(concurrency = 1).search(listOf(active, queued), ProviderSearchRequest("银河")) }
        started.await()
        task.cancelAndJoin()
        assertTrue(cancelled && !queuedRan)
    }

    private fun item(providerId: String, title: String) = UnifiedMediaItem(
        key = MediaKey(providerId, title),
        title = title,
        type = "Movie",
    )
}

private class SearchProvider(
    id: String,
    name: String,
    private val items: List<UnifiedMediaItem>,
    private val failure: Throwable? = null,
    private val failedSites: List<String> = emptyList(),
    private val onSearch: suspend () -> Unit = {},
) : MediaProvider {
    override val descriptor = ProviderDescriptor(
        id,
        name,
        ProviderKind.DECLARATIVE_HTTP,
        setOf(ProviderCapability.SEARCH),
    )

    override suspend fun home() = emptyList<ProviderSection>()
    override suspend fun browse(request: ProviderBrowseRequest) = UnifiedMediaPage(emptyList())
    override suspend fun search(request: ProviderSearchRequest): UnifiedMediaPage {
        onSearch()
        failure?.let { throw it }
        return UnifiedMediaPage(items, failedSources = failedSites)
    }
    override suspend fun detail(key: MediaKey) = MediaDetail(items.first { it.key == key })
    override suspend fun resolve(request: UnifiedPlaybackRequest) = emptyList<PlaybackCandidate>()
}
