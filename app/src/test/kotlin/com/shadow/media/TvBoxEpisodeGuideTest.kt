package com.shadow.media

import com.shadow.media.database.MediaHistoryEntity
import com.shadow.media.model.MediaDetail
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import org.junit.Assert.*
import org.junit.Test

class TvBoxEpisodeGuideTest {
    private val series = UnifiedMediaItem(MediaKey("mdc-tvbox:test", "site:show"), "剧", "Series", episodesComplete = true)
    private fun episode(id: String, season: Int?, playlist: String) = UnifiedMediaItem(
        MediaKey(series.key.providerId, "site:show:$id"), "剧 · 第1集", "Episode", subtitle = "高清",
        season = season, episodeNumber = 1, playlistId = playlist,
    )
    private fun history(item: UnifiedMediaItem, position: Long = 0) = MediaHistoryEntity(
        item.key.stableId, item.key.providerId, item.key.itemId, item.title, positionMs = position,
        completed = position == 0L, lastPlayedAtEpochMs = 500,
    )

    @Test fun sameTitleInTheNextSeasonIsNotMarkedAsWatched() {
        val first = episode("s1", 1, "a")
        val second = episode("s2", 2, "a")
        val guide = tvBoxEpisodeGuide(series, listOf(first, second), listOf(history(first)), null)
        assertEquals(second, guide.target)
        assertEquals("接着看 第 2 季 · 第1集", guide.action)
        assertTrue(guide.episodes.first().played)
        assertFalse(guide.episodes.last().played)
    }

    @Test fun playlistSelectionSurvivesReorderingAndDoesNotMergeDuplicateLineLabels() {
        val first = episode("a1", 1, "a")
        val alternate = episode("b1", 1, "b")
        val wrongSeason = episode("c2", 2, "c")
        val children = listOf(first, alternate, wrongSeason)
        val detail = MediaDetail(series, children)
        assertEquals(listOf(alternate), tvBoxAlternates(detail, first.key))
        assertTrue(tvBoxAlternates(detail.copy(childrenNextPageToken = "cursor"), first.key).isEmpty())
        val guide = tvBoxEpisodeGuide(series, children, listOf(history(first)), null)
        assertEquals(first.key, guide.target?.key)
        assertEquals(3, guide.lineChoices.map { it.name }.distinct().size)
        val selected = guide.lineChoices[1].id
        val restored = tvBoxEpisodeGuide(series, children.reversed(), listOf(history(alternate, 8000)), selected)
        assertEquals(listOf(alternate.copy(progressMs = 8000)), restored.episodes)
        assertEquals(8000L, restored.target?.progressMs)
    }

    @Test fun incompleteListsAllowManualChoiceOrExactResumeButDoNotInventANextEpisode() {
        val first = episode("s1", 1, "a")
        val second = episode("s2", 2, "a")
        val children = listOf(first, second)
        for (complete in listOf(false, null)) {
            val partial = series.copy(episodesComplete = complete)
            val guide = tvBoxEpisodeGuide(partial, children, listOf(history(first)), null)
            assertTrue(guide.needsSelection)
            assertEquals(2, guide.episodes.size)
            assertNull(guide.target)
            assertNull(tvBoxEpisodeGuide(partial, children, emptyList(), null).target)
            val resume = tvBoxEpisodeGuide(partial, children, listOf(history(second, 42000)), null)
            assertEquals(second.copy(progressMs = 42000L), resume.target)
        }
    }

    @Test fun neitherSpecialsNorUnknownSeasonsAuthorizeAutomaticReplacement() {
        for (season in listOf(0, null)) {
            val current = episode("first", season, "a")
            val alternate = episode("backup", season, "b")
            val detail = MediaDetail(series, listOf(current, alternate))
            assertTrue(tvBoxAlternates(detail, current.key).isEmpty())
        }
    }
}
