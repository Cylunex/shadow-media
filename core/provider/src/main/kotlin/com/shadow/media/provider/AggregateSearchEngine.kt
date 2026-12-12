package com.shadow.media.provider

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem

data class ProviderSearchFailure(
    val providerId: String,
    val providerName: String,
    val message: String,
    val pageToken: String? = null,
)

data class AggregateSearchResult(
    val items: List<UnifiedMediaItem>,
    val failures: List<ProviderSearchFailure>,
    val pendingProviderIds: Set<String> = emptySet(),
    val nextPageTokens: Map<String, String> = emptyMap(),
)

class AggregateSearchEngine(private val timeoutMs: Long = 12_000, private val concurrency: Int = 4) {
    init { require(timeoutMs > 0); require(concurrency > 0) }

    suspend fun search(
        providers: List<MediaProvider>,
        request: ProviderSearchRequest,
    ): AggregateSearchResult = searchSnapshots(providers, request).last()

    fun searchSnapshots(
        providers: List<MediaProvider>,
        request: ProviderSearchRequest,
        sourcePenalty: (UnifiedMediaItem) -> Int = { 0 },
    ): Flow<AggregateSearchResult> = channelFlow {
        val normalizedQuery = request.query.trim()
        require(normalizedQuery.isNotEmpty()) { "搜索内容不能为空" }
        val searchable = providers.distinctBy { it.descriptor.id }.filter {
            it.descriptor.enabled && it.descriptor.facets.catalog.searchable
        }
        val pending = searchable.map { it.descriptor.id }.toMutableSet()
        val query = request.copy(query = normalizedQuery)
        val seen = hashSetOf<MediaKey>()
        val ranked = sortedSetOf(
            compareByDescending<RankedItem> { it.relevance }
                .thenBy { it.penalty }
                .thenByDescending { it.item.rating ?: 0.0 }
                .thenByDescending { it.item.year ?: 0 }
                .thenBy { it.item.title }
                .thenBy { it.item.key.providerId }
                .thenBy { it.item.key.itemId }
        )
        var items = emptyList<UnifiedMediaItem>()
        val next = linkedMapOf<String, String>()
        val failures = mutableListOf<ProviderSearchFailure>()
        val mutex = Mutex()
        val semaphore = Semaphore(concurrency)
        suspend fun publish() {
            send(AggregateSearchResult(items, failures.toList(), pending.toSet(), next.toMap()))
        }
        publish()
        searchable.forEach { provider ->
            launch {
                val outcome = try {
                    val page = semaphore.withPermit {
                        withTimeoutOrNull(timeoutMs) { provider.search(query) }
                    }
                    page to if (page == null) "搜索超时" else page.failedSources.takeIf { it.isNotEmpty() }?.joinToString(prefix = "未响应站点：")
                } catch (cancelled: CancellationException) {
                    // A provider may have timed out its own child request. Only propagate caller cancellation.
                    currentCoroutineContext().ensureActive()
                    null to if (cancelled is TimeoutCancellationException) "搜索超时" else "来源请求已取消，可重试"
                } catch (_: Exception) {
                    null to "来源暂不可用（offline），请重试"
                }
                mutex.withLock {
                    val id = provider.descriptor.id
                    outcome.first?.let { page ->
                        page.items.forEach { item ->
                            if (seen.add(item.key)) {
                                ranked += RankedItem(item, relevance(item, normalizedQuery), sourcePenalty(item))
                            }
                        }
                        if (ranked.size != items.size) items = ranked.map { it.item }
                        page.nextPageToken?.takeIf { it.isNotBlank() && it != request.pageToken }?.let { next[id] = it }
                    }
                    outcome.second?.let { failures += ProviderSearchFailure(id, provider.descriptor.name, it, request.pageToken) }
                    pending.remove(id)
                    publish()
                }
            }
        }
    }

    private data class RankedItem(val item: UnifiedMediaItem, val relevance: Int, val penalty: Int)

    private fun relevance(item: UnifiedMediaItem, query: String): Int {
        val title = item.title.trim()
        val subtitle = item.subtitle.orEmpty()
        return when {
            title.equals(query, true) -> 100
            title.startsWith(query, true) -> 80
            title.contains(query, true) -> 60
            subtitle.contains(query, true) -> 30
            else -> 0
        } + if (!item.overview.isNullOrBlank()) 2 else 0
    }
}
