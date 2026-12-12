package com.shadow.media

import com.shadow.media.model.BrowseRequest
import com.shadow.media.model.MediaPage
import com.shadow.media.model.MediaItem

/** Pagination belongs to the submitted query, not the editable field or deduplicated wall size. */
internal class WallPagination {
    private var submitted: BrowseRequest? = null
    private var nextIndex = 0
    fun reset(request: BrowseRequest) { submitted = request.copy(startIndex = 0); nextIndex = 0 }
    fun request(): BrowseRequest? = submitted?.copy(startIndex = nextIndex)
    fun advance(page: MediaPage) { nextIndex = page.nextIndex }
}

/** A cached preview and a fresh result occupy the same page, never two consecutive pages. */
internal class WallPage(private val previous: List<MediaItem>) {
    private val previousIds = previous.mapTo(hashSetOf(), MediaItem::id)

    fun merge(visible: List<MediaItem>, page: MediaPage): List<MediaItem> {
        if (previousIds.isEmpty()) return page.items
        val retained = if (visible === previous) previous else visible.filter { it.id in previousIds }
        return retained + page.items.filterNot { it.id in previousIds }
    }
}
