package com.shadow.media

import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.model.UnifiedMediaPage
import com.shadow.media.provider.ProviderSearchFailure
import org.junit.Assert.*
import org.junit.Test

class DiscoverSearchTest {
    private fun item(id: String) = UnifiedMediaItem(MediaKey("a", id), id, "Movie")

    @Test fun retryAfterLoadingMorePreservesLaterCursorAndOtherFailedPages() {
        val initial = MainUiState(
            discoverResults = listOf(item("1")),
            providerSearchFailures = listOf(ProviderSearchFailure("a", "甲", "超时")),
            providerSearchNext = mapOf("a" to "2", "b" to "60"),
        )
        val partial = initial.withSearchPage("a", "甲", "2",
            UnifiedMediaPage(listOf(item("1"), item("2")), "3", failedSources = listOf("慢站")))
        assertEquals(listOf(null, "2"), partial.providerSearchFailures.map { it.pageToken })
        val retry = partial.withSearchPage("a", "甲", null,
            UnifiedMediaPage(listOf(item("1"), item("3"), item("3")), "2"))
        assertEquals(listOf("1", "2", "3"), retry.discoverResults.map { it.title })
        assertEquals("2", retry.providerSearchFailures.single().pageToken)
        assertEquals(mapOf("a" to "3", "b" to "60"), retry.providerSearchNext)
        val recovered = retry.withSearchPage("a", "甲", "2", UnifiedMediaPage(emptyList(), "4"))
        assertTrue(recovered.providerSearchFailures.isEmpty())
        assertEquals("4", recovered.providerSearchNext["a"])
    }

    @Test fun opaqueCursorCyclesStopAndEditingTheQueryResetsAllPageState() {
        var state = MainUiState(providerSearchNext = mapOf("a" to "x"))
        for ((cursor, next) in listOf("x" to "y", "y" to "x")) {
            state = state.withSearchPage("a", "甲", cursor, UnifiedMediaPage(listOf(item(cursor)), next))
        }
        assertTrue(state.providerSearchNext.isEmpty())
        assertEquals(MainUiState(discoverQuery = "新词"), state.resetSearch("新词"))
        assertEquals("y", state.resetSearch("新词")
            .withSearchPage("a", "甲", "x", UnifiedMediaPage(emptyList(), "y")).providerSearchNext["a"])
    }

    @Test fun retryingOldFailureCannotReopenExhaustedSearch() {
        val state = MainUiState().withSearchPage("a", "甲", "2",
            UnifiedMediaPage(emptyList(), "3", failedSources = listOf("慢站")))
            .withSearchPage("a", "甲", "3", UnifiedMediaPage(listOf(item("3"))))
            .withSearchPage("a", "甲", "2", UnifiedMediaPage(listOf(item("2")), "4"))
        assertTrue(state.providerSearchNext.isEmpty())
        assertTrue(state.providerSearchFailures.isEmpty())
    }
}
