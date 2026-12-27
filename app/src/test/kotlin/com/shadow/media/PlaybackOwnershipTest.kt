package com.shadow.media

import org.junit.Assert.*
import org.junit.Test
import com.shadow.media.model.*

class PlaybackOwnershipTest {
    private val alice = EmbySession("https://example.com", "server", "alice", "Alice", "test-only", false)
    private val bob = alice.copy(userId = "bob", userName = "Bob")
    private val movie = MediaItem("same-item", "影片", "Movie", null, null, null, null, 0, false, false)

    @Test fun switchingPlaybackAccountClearsStaleLibraryAndDeletionButKeepsDiscovery() {
        val state = MainUiState(
            session = alice, screen = Screen.DISCOVER, discoverQuery = "影片",
            wallItems = listOf(movie), wallFolders = listOf(movie), wallHasMore = true,
            lastFeedLibraryId = "old", selectedSeries = movie, detailEpisodes = listOf(movie),
            pendingDeleteItem = movie, isDeleting = true, isLoading = true,
            selectedItem = movie, playbackPlan = plan("old"),
        )
        val next = state.forEmbyPlayback(bob, movie, Screen.DISCOVER)
        assertEquals(bob, next.session)
        assertEquals("影片", next.discoverQuery)
        assertEquals(Screen.DISCOVER, next.playerReturnScreen)
        assertEquals(listOf(movie), next.items)
        assertTrue(next.wallItems.isEmpty() && next.wallFolders.isEmpty() && next.detailEpisodes.isEmpty())
        assertFalse(next.wallHasMore || next.isDeleting || next.isLoading)
        assertNull(next.lastFeedLibraryId)
        assertNull(next.pendingDeleteItem)
        assertNull(next.selectedSeries)
        assertNull(next.playbackPlan)
        assertEquals(listOf(movie), state.forEmbyPlayback(alice, movie, Screen.MDC).wallItems)
    }

    @Test fun favoritesStayConsistentAcrossWallPlayerDetailAndHome() {
        val state = MainUiState(
            items = listOf(movie), selectedItem = movie, selectedSeries = movie,
            detailEpisodes = listOf(movie), wallItems = listOf(movie),
        )
        val saved = state.withFavorites(mapOf(movie.id to true), movie)
        val again = saved.withFavorites(mapOf(movie.id to true), movie)
        assertTrue(again.homeSections.single().items.single().favorite)
        assertTrue(again.selectedItem!!.favorite && again.items.single().favorite)
        assertTrue(again.selectedSeries!!.favorite && again.detailEpisodes.single().favorite)
        assertTrue(again.wallItems.single().favorite)
        assertEquals(state, again.withFavorites(mapOf(movie.id to false)))
        assertSame(state, state.withFavorites(emptyMap()))
    }

    private fun plan(session: String) = PlaybackPlan("same-item", "source", session,
        listOf(PlaybackCandidate("https://example.com/video", PlayMethod.DIRECT_STREAM, emptyMap())), null, null, null, null, null)
    @Test fun `late stop remains owned by account that opened external player`() {
        val ownership = PlaybackOwnership(); val old = plan("old"); val current = plan("current")
        ownership.remember(old, alice); ownership.remember(current, bob)
        assertEquals(alice, ownership.session(old, PlaybackEvent.STOPPED))
        assertEquals(bob, ownership.session(current, PlaybackEvent.STARTED))
        assertNull(ownership.session(old, PlaybackEvent.STOPPED))
    }
    @Test fun `unknown callback is ignored instead of attributed to active account`() {
        assertNull(PlaybackOwnership().session(plan("unknown"), PlaybackEvent.STARTED))
    }
    @Test fun `retained plans are bounded`() {
        val ownership = PlaybackOwnership()
        repeat(20) { ownership.remember(plan(it.toString()), alice) }
        assertNull(ownership.session(plan("0"), PlaybackEvent.STARTED))
        assertEquals(alice, ownership.session(plan("19"), PlaybackEvent.STARTED))
    }
}
