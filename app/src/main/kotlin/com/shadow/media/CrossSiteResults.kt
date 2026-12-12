package com.shadow.media

import androidx.compose.runtime.mutableStateMapOf
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.model.UnifiedMediaPage

internal data class SiteMatch(val item: UnifiedMediaItem, val site: String, val name: String)

internal data class SitePage(val providerId: String, val site: String, val name: String, val page: Int = 1)

/** One query owns these cursors. A failed page never advances or discards earlier matches. */
internal class CrossSiteResults {
    private data class Cursor(val request: SitePage, val failed: Boolean)
    private val cursors = mutableStateMapOf<Pair<String, String>, Cursor>()
    private val matches = mutableStateMapOf<MediaKey, SiteMatch>()
    val hits get() = matches.values
    val failed get() = cursors.values.filter { it.failed }.map { it.request }
    val more get() = cursors.values.filterNot { it.failed }.map { it.request }

    fun complete(request: SitePage, result: UnifiedMediaPage?) {
        val key = request.providerId to request.site
        result?.items?.forEach { item ->
            matches[item.key] = SiteMatch(item, request.site, request.name)
        }
        val next = result?.nextPageToken?.toIntOrNull()
        when {
            result == null || result.failedSources.isNotEmpty() -> cursors[key] = Cursor(request, true)
            next != null && next > request.page -> cursors[key] = Cursor(request.copy(page = next), false)
            else -> cursors.remove(key)
        }
    }
}
