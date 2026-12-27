package com.shadow.media

import com.shadow.media.model.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class FeedPaginationTest {
    @Test fun feedReturnsToItsActualEntryPointWithoutInventingAnEmptyWall() {
        val library = MediaLibrary("library", "影视", null)
        for (origin in listOf(Screen.LIBRARIES, Screen.ITEMS)) {
            val before = MainUiState(screen = origin, wallItems = if (origin == Screen.ITEMS) listOf(video(1)) else emptyList())
            val loading = before.startingFeed(library, FeedFilter())
            assertEquals(origin, loading.screen)
            assertEquals(origin, loading.playerReturnScreen)
            assertEquals(before.wallItems, loading.wallItems)
            assertTrue(loading.feedMode && loading.isLoading)
        }
    }

    private fun video(index: Int) = MediaItem(index.toString(), "第 $index 集", "Episode", "剧集", 1, index,
        null, 0L, played = false, favorite = true)

    @Test fun firstBatchStartsImmediatelyAndPagingCrossesTwoThousand() = runTest {
        val starts = mutableListOf<Int>()
        val pager = FeedPagination("library", FeedFilter(), { emptySet() }, 0) { request ->
            starts += request.startIndex
            val end = minOf(2_001, request.startIndex + request.limit)
            MediaPage((request.startIndex until end).map(::video), request.startIndex, 2_001)
        }
        val items = pager.next().toMutableList()
        assertEquals(listOf(0), starts)
        assertEquals(120, items.size)
        while (pager.hasMore) items += pager.next()
        assertEquals((0..2_000).map { it.toString() }, items.map { it.id })
        assertEquals(1_920, pager.pageOf("2000").start)
        assertTrue(pager.next().isEmpty())
        assertEquals(17, starts.size)
    }

    @Test fun resumeLoadsSavedPageFirstAndWrapsOnce() = runTest {
        val starts = mutableListOf<Int>()
        val pager = FeedPagination("library", FeedFilter(), { emptySet() }, 240) { request ->
            starts += request.startIndex
            val end = minOf(265, request.startIndex + request.limit)
            MediaPage((request.startIndex until end).map(::video), request.startIndex, 265, cached = true)
        }
        val all = pager.next().toMutableList()
        assertEquals(listOf(240), starts)
        assertEquals("240", all.first().id)
        while (pager.hasMore) all += pager.next()
        assertEquals(listOf(240, 0, 120), starts)
        assertEquals(265, all.map { it.id }.distinct().size)
        assertEquals(265, all.size)
    }

    @Test fun skippedRowsAdvanceSourceOffsetAndAFailedAppendCanRetry() = runTest {
        val starts = mutableListOf<Int>()
        val pager = FeedPagination("library", FeedFilter(FeedOrder.FAVORITES, hideSeen = true), { setOf("0") }, 0) { request ->
            assertEquals(MediaFilter.FAVORITES, request.filter)
            starts += request.startIndex
            when (request.startIndex) {
                0 -> MediaPage(listOf(video(0), video(1).copy(favorite = false)), 0, 6)
                2 -> MediaPage(listOf(video(2), video(3)), 2, 6)
                else -> {
                    if (starts.size == 3) throw IOException("offline")
                    MediaPage(listOf(video(3), video(4)), 4, 6, cached = true)
                }
            }
        }
        assertEquals(listOf("2", "3"), pager.next().map { it.id })
        try { pager.next(); fail("expected temporary failure") } catch (_: IOException) { }
        assertTrue(pager.hasMore)
        assertEquals(listOf("4"), pager.next().map { it.id })
        assertEquals(listOf(0, 2, 4, 4), starts)
        assertFalse(pager.hasMore)
    }

    @Test fun randomSampleThenStableScanDoesNotSkipOrRepeatItems() = runTest {
        val sorts = mutableListOf<MediaSort>()
        val pager = FeedPagination("library", FeedFilter(FeedOrder.RANDOM), { emptySet() }, 0) { request ->
            sorts += request.sort
            val page = when {
                request.sort == MediaSort.RANDOM -> listOf(video(3), video(0))
                request.startIndex == 0 -> listOf(video(0), video(1))
                else -> listOf(video(2), video(3))
            }
            MediaPage(page, request.startIndex, 4)
        }
        val all = mutableListOf<MediaItem>()
        while (pager.hasMore) all += pager.next()
        assertEquals(listOf(MediaSort.RANDOM, MediaSort.DATE_ADDED, MediaSort.DATE_ADDED), sorts)
        assertEquals(listOf("0", "1", "2", "3"), all.map { it.id }.sorted())
        assertTrue(pager.pageOf("3").randomSample)
        assertFalse(pager.pageOf("1").randomSample)
        assertEquals(listOf("1"), pager.pageOrder(all, all.indexOfFirst { it.id == "1" }))
        val resumed = FeedPagination("library", FeedFilter(FeedOrder.RANDOM), { emptySet() }, 0, resumeSample = false) {
            assertEquals(MediaSort.DATE_ADDED, it.sort)
            MediaPage(listOf(video(1).copy(overview = "large")), 0, 1)
        }
        assertNull(resumed.next().single().overview)
    }

    @Test fun hiddenFeedStartsAtLastPageAndQueriesOnlyThatBatchEvenAfterRetry() = runTest {
        val lookups = mutableListOf<List<String>>()
        val starts = mutableListOf<Int>()
        val pager = FeedPagination("library", FeedFilter(hideSeen = true), { ids ->
            lookups += ids
            if (lookups.size == 1) throw IOException("temporary")
            setOf("240")
        }, 240) { request ->
            starts += request.startIndex
            MediaPage(listOf(video(request.startIndex), video(request.startIndex + 1)), request.startIndex, 242)
        }
        try { pager.next(); fail("expected failure") } catch (_: IOException) {}
        assertEquals(listOf("241"), pager.next().map { it.id })
        assertEquals(listOf(240, 240), starts)
        assertEquals(listOf(listOf("240", "241"), listOf("240", "241")), lookups)
        assertEquals(listOf("0", "1"), pager.next().map { it.id })
    }

    @Test fun repeatedServerPageTerminatesEvenIfEveryItemIsHidden() = runTest {
        var requests = 0
        val pager = FeedPagination("library", FeedFilter(hideSeen = true), { setOf("1") }, 0) { request ->
            requests++
            MediaPage(listOf(video(1)), request.startIndex, 10_000)
        }
        assertTrue(pager.next().isEmpty())
        assertFalse(pager.hasMore)
        assertEquals(2, requests)
    }

    @Test fun offlineAutoAdvanceRequiresAnAvailableCopyAndAnUnchangedTarget() = runTest {
        val session = EmbySession("https://example.com", "server", "one", "", "", false)
        val items = (1..3).map(::video)
        val entry = ExternalMediaEntry("1", session.providerId, "第一集", "shadow-cached://demo/resource.mp4")
        var current = MainUiState(screen = Screen.PLAYER, session = session, playerReturnScreen = Screen.DETAIL,
            selectedSeries = video(0).copy(type = "Series"), items = items, currentIndex = 0,
            selectedItem = items[0], cachedPlaybackEntry = entry)
        suspend fun next(lookup: suspend (MediaKey) -> Boolean) =
            nextPlayableEpisode(null, 0, entry, true, { current }, lookup)
        assertNull(next { false })
        assertNull(next { throw IOException("unavailable") })
        assertEquals(1, next { it == MediaKey(session.providerId, "2") })
        assertEquals(1, nextPlayableEpisode(null, 0, entry, false, { current }) { error("unnecessary lookup") })
        assertNull(next {
            current = current.copy(items = listOf(items[0], items[2]))
            true
        })
    }

    @Test fun cachedEpisodesAdvanceOnlyWhileTheirExactPlayerStillOwnsTheQueue() {
        val session = EmbySession("https://example.com", "server", "one", "", "", false)
        val items = (1..3).map(::video)
        val entry = ExternalMediaEntry("2", session.providerId, "第二集", "shadow-cached://demo/resource.mp4")
        val state = MainUiState(screen = Screen.PLAYER, session = session, playerReturnScreen = Screen.DETAIL,
            selectedSeries = video(0).copy(type = "Series"), items = items, currentIndex = 1,
            selectedItem = items[1], cachedPlaybackEntry = entry)
        assertEquals(2, state.nextDetailIndex(null, 1, entry))
        assertNull(state.nextDetailIndex(null, 1, entry.copy()))
        assertNull(state.copy(feedMode = true).nextDetailIndex(null, 1, entry))
        assertNull(state.copy(session = session.copy(userId = "two")).nextDetailIndex(null, 1, entry))
        assertNull(state.copy(items = items.take(2)).nextDetailIndex(null, 1, entry))
        assertNull(state.copy(cachedPlaybackEntry = null).nextDetailIndex(null, 1))
        assertNull(state.copy(isDeleting = true).nextDetailIndex(null, 1, entry))
    }

    @Test fun detailAdvancesOnlyForCurrentPlanAndNeverWrapsOrInterruptsFeed() {
        val items = (1..3).map(::video)
        val plan = PlaybackPlan("2", "s", "p", listOf(PlaybackCandidate("https://example.com/video",
            PlayMethod.DIRECT_PLAY, emptyMap())), "mp4", null, null, null, null)
        val state = MainUiState(screen = Screen.PLAYER, playerReturnScreen = Screen.DETAIL,
            selectedSeries = video(0).copy(type = "Series"), items = items, currentIndex = 1,
            selectedItem = items[1], playbackPlan = plan)
        assertTrue(state.detailQueue)
        assertEquals(2, state.nextDetailIndex(plan, 1))
        assertNull(state.nextDetailIndex(plan.copy(), 1))
        assertNull(state.nextDetailIndex(plan, 0))
        assertNull(state.copy(pendingDeleteItem = items[1]).nextDetailIndex(plan, 1))
        assertNull(state.copy(items = items.take(2)).nextDetailIndex(plan, 1))
        assertNull(state.copy(feedMode = true).nextDetailIndex(plan, 1))
        assertFalse(state.copy(feedMode = true).detailQueue)
        assertFalse(state.copy(handoffPlaybackToken = "one-movie").detailQueue)
        assertFalse(state.copy(playerReturnScreen = Screen.HOME).detailQueue)
    }
}
