package com.shadow.media

import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.model.UnifiedMediaPage
import org.junit.Assert.*
import org.junit.Test

class CrossSiteResultsTest {
    private val first = SitePage("p1", "same", "站点 A")
    private val other = SitePage("p2", "same", "站点 B")
    private fun item(site: SitePage, id: String) =
        UnifiedMediaItem(MediaKey(site.providerId, site.site + ":" + id), id, "Series")

    @Test fun independentCursorsRetryOnlyFailedPageAndDeduplicateAcrossPages() {
        val results = CrossSiteResults()
        val a = item(first, "1")
        val b = item(other, "1")
        val c = item(first, "2")
        results.complete(first, UnifiedMediaPage(listOf(a), "2"))
        results.complete(other, UnifiedMediaPage(listOf(b), "4"))
        val next = results.more
        assertEquals(setOf(first.copy(page = 2), other.copy(page = 4)), next.toSet())
        results.complete(next.single { it.providerId == "p2" }, null)
        results.complete(next.single { it.providerId == "p1" }, UnifiedMediaPage(listOf(a, c)))
        assertEquals(setOf(a, b, c), results.hits.map { it.item }.toSet())
        assertEquals(3, results.hits.size)
        assertTrue(results.more.isEmpty())
        assertEquals(other.copy(page = 4), results.failed.single())
        results.complete(results.failed.single(), UnifiedMediaPage(listOf(b), "5"))
        assertTrue(results.failed.isEmpty())
        assertEquals(other.copy(page = 5), results.more.single())
    }

    @Test fun partialResponseKeepsHitsAndRetriesSameSiteWithoutFollowingInvalidCursors() {
        val results = CrossSiteResults()
        val a = item(first, "1")
        results.complete(first, UnifiedMediaPage(listOf(a), "2", failedSources = listOf("A")))
        assertEquals(a, results.hits.single().item)
        assertEquals(first, results.failed.single())
        for (token in listOf("1", "-1", "oops", null)) {
            results.complete(first, UnifiedMediaPage(emptyList(), token))
            assertTrue(results.more.isEmpty())
            assertTrue(results.failed.isEmpty())
            assertEquals(a, results.hits.single().item)
        }
    }
}
