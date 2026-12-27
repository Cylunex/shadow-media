package com.shadow.media

import com.shadow.media.model.BrowseRequest
import com.shadow.media.model.MediaFilter
import com.shadow.media.model.MediaItem
import com.shadow.media.model.MediaLibrary
import com.shadow.media.model.MediaPage
import com.shadow.media.model.MediaSort
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class FeedPageKey(val start: Int, val randomSample: Boolean = false)

/** Resuming from the library picker has no poster wall to return to. */
internal fun MainUiState.startingFeed(library: MediaLibrary, filter: FeedFilter) = copy(
    feedFilter = filter,
    selectedLibrary = library,
    items = emptyList(),
    feedMode = true,
    feedAppendFailed = false,
    playerReturnScreen = screen,
    isLoading = true,
    errorMessage = null,
)

/** One cursor per library/filter visit. Source offsets advance before client-side filtering. */
internal class FeedPagination(
    private val libraryId: String,
    private val filter: FeedFilter,
    private val seenInPage: suspend (List<String>) -> Set<String>,
    resumeOffset: Int,
    resumeSample: Boolean = true,
    private val browse: suspend (BrowseRequest) -> MediaPage,
) {
    private val origin = resumeOffset.coerceAtLeast(0)
    private val pageById = mutableMapOf<String, FeedPageKey>()
    private var offset: Int? = origin
    private var wrapped = false
    // A server-side random sample gives every item a chance in the first batch. Paging a
    // shuffled server result would skip rows, so subsequent requests scan in stable order.
    private var sample = resumeSample && filter.order == FeedOrder.RANDOM && !filter.hideSeen && origin == 0
    val hasMore get() = offset != null
    fun pageOf(item: String) = pageById[item] ?: FeedPageKey(0)

    // Preserve the displayed order after shuffling, resuming and deleting items.
    fun pageOrder(items: List<MediaItem>, index: Int): List<String> {
        val key = pageOf(items[index].id)
        var first = index
        var last = index
        while (first > 0 && pageOf(items[first - 1].id) == key) first--
        while (last < items.lastIndex && pageOf(items[last + 1].id) == key) last++
        return items.subList(first, last + 1).map(MediaItem::id)
    }

    suspend fun next(): List<MediaItem> {
        val skipped = mutableSetOf<Pair<String, String>>()
        while (true) {
            currentCoroutineContext().ensureActive()
            val start = offset ?: return emptyList()
            val page = browse(BrowseRequest(
                parentId = libraryId,
                includeItemTypes = setOf("Movie", "Episode", "Video"),
                sort = if (sample) MediaSort.RANDOM else MediaSort.DATE_ADDED,
                filter = when (filter.order) {
                    FeedOrder.UNWATCHED -> MediaFilter.UNPLAYED
                    FeedOrder.FAVORITES -> MediaFilter.FAVORITES
                    else -> MediaFilter.ALL
                },
                startIndex = start,
                limit = if (wrapped) minOf(PAGE_SIZE, origin - start) else PAGE_SIZE,
            ))
            currentCoroutineContext().ensureActive()
            // A cancelled/failed lookup must leave the cursor on this page for retry.
            val seen = if (filter.hideSeen && page.items.isNotEmpty()) seenInPage(page.items.map(MediaItem::id)) else emptySet()
            currentCoroutineContext().ensureActive()
            val next = page.nextIndex
            val more = page.items.isNotEmpty() && page.hasMore && next > start && (!wrapped || next < origin)
            offset = when {
                sample && more -> 0
                more -> next
                !wrapped && origin > 0 -> { wrapped = true; 0 }
                else -> null
            }
            val key = FeedPageKey(start, sample)
            sample = false
            // A stale server/cache may repeat the same page despite a new StartIndex.
            val items = page.items.filter { it.id !in pageById && filter.includes(it, seen) }.distinctBy(MediaItem::id)
            if (items.isEmpty()) {
                if (page.items.isNotEmpty() && !skipped.add(page.items.first().id to page.items.last().id)) {
                    offset = null
                    return emptyList()
                }
                continue
            }
            // Keep the full metadata in the catalog cache, not in every visited player page.
            val compact = items.map {
                pageById[it.id] = key
                it.copy(overview = null, externalIds = emptyMap(), music = null, backdropImageTag = null)
            }
            return if (filter.order == FeedOrder.RANDOM) compact.shuffled() else compact
        }
    }

    companion object { const val PAGE_SIZE = 120 }
}

internal fun FeedFilter.includes(item: MediaItem, seen: Set<String>) =
    (!hideSeen || item.id !in seen) && when (order) {
        FeedOrder.UNWATCHED -> !item.played
        FeedOrder.FAVORITES -> item.favorite
        else -> true
    }
