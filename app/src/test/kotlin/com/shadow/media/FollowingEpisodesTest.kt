package com.shadow.media

import android.app.Application
import androidx.room.Room
import com.shadow.media.database.LocalMediaStateRepository
import com.shadow.media.database.MediaHistoryEntity
import com.shadow.media.database.ShadowMediaDatabase
import com.shadow.media.model.EmbySession
import com.shadow.media.model.MediaItem
import java.time.LocalDate
import java.time.ZoneId
import com.shadow.media.network.ClientIdentity
import com.shadow.media.network.DefaultEmbyRepository
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class FollowingEpisodesTest {
    private val active = EmbySession("https://example.com", "server", "alice", "甲", "REPLACE_TOKEN", false)
    private val other = active.copy(userId = "bob", userName = "乙")
    private val repository = DefaultEmbyRepository(OkHttpClient(), ClientIdentity("Test", "test", "test"))

    @Test fun onlySharedHistoryShowsNextEpisodesFromOtherAccounts() {
        val state = MainUiState(session = active, savedSessions = listOf(other, active, other))
        assertEquals(listOf(active), followingAccounts(MediaModule.VIDEO, state))
        assertTrue(followingAccounts(MediaModule.VIDEO, state.copy(session = null)).isEmpty())
        assertEquals(listOf(active, other), followingAccounts(null, state))
        for (module in MediaModule.entries - MediaModule.VIDEO) assertTrue(followingAccounts(module, state).isEmpty())
    }

    private fun episode(id: String, season: Int?, number: Int, date: String? = null) = MediaItem(
        id, "第 $number 集", "Episode", "示例", season, number, null, 0, false, false,
        seriesId = "series", nextUp = true, premiereDate = date,
    )

    @Test fun localMarksDoNotCountReplaysOrCrossAccountsAndLateEndsCannotUndoManualChanges() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("following_episode_marks", 0).edit().clear().commit()
        val marks = EpisodeWatchMarks(app)
        val first = episode("first", 1, 1)
        val second = episode("second", 2, 1)
        val list = listOf(active to first, active to first.copy(id = "another-cut"), active to second)
        val key = episodeMarkKey(active.providerId, first)
        marks.finish(key, null)
        val replay = marks.read(key)
        marks.finish(key, replay)
        assertEquals(replay, marks.read(key))
        assertEquals(listOf(first), followingRows(list, marks, FollowingFilter.WATCHED).map { it.item })
        assertEquals(listOf(second), followingRows(list, marks, FollowingFilter.PENDING).map { it.item })
        assertFalse(marks.watched(episodeMarkKey(other.providerId, first)))
        assertFalse(marks.watched(episodeMarkKey(active.providerId, first.copy(seriesId = "different"))))
        assertFalse(marks.watched(episodeMarkKey(active.providerId, first.copy(seasonNumber = null))))
        marks.mark(key, false)
        marks.finish(key, replay)
        marks.finish(key, null)
        val restored = EpisodeWatchMarks(app)
        assertFalse(restored.watched(key))
        assertEquals(2, followingRows(list, restored, FollowingFilter.PENDING).size)
        restored.finish(key, restored.read(key))
        assertTrue(restored.watched(key))
    }

    @Test fun dateOnlyValuesAreNotShiftedAndUnknownOrRescheduledEpisodesStayInPending() {
        val zone = ZoneId.of("Asia/Shanghai")
        val monday = LocalDate.of(2026, 1, 5)
        assertEquals(monday, episodeAirDate("2026-01-05", zone))
        assertEquals(monday, episodeAirDate("2026-01-04T23:30:00Z", zone))
        assertNull(episodeAirDate("2026-01-04T23:30:00", zone))
        assertNull(episodeAirDate("unknown", zone))
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("following_episode_marks", 0).edit().clear().commit()
        val marks = EpisodeWatchMarks(app)
        val rows = listOf(active to episode("a", 1, 1, "2026-01-05"), active to episode("b", 1, 2, "2026-01-05"),
            active to episode("c", 1, 3))
        assertEquals(listOf("a", "b"), followingRows(rows, marks, FollowingFilter.THIS_WEEK, monday).map { it.item.id })
        val rescheduled = rows.drop(1) + (active to rows.first().second.copy(premiereDate = "2026-01-12"))
        assertEquals(listOf("b"), followingRows(rescheduled, marks, FollowingFilter.THIS_WEEK, monday).map { it.item.id })
        assertEquals(3, followingRows(rescheduled, marks, FollowingFilter.PENDING, monday).size)
    }

    @Test fun followingSkipsUnfinishedSeriesAndStartedEpisodesOnlyInTheirOwnAccount() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java).build()
        try {
            val local = LocalMediaStateRepository(db.dao())
            MockWebServer().use { server ->
                val account = active.copy(serverUrl = server.url("/").toString(), allowInsecureHttp = true)
                suspend fun save(owner: EmbySession, id: String, position: Long, completed: Boolean = false) {
                    local.recordHistory(MediaHistoryEntity("${owner.providerId}:$id", owner.providerId, id, id,
                        positionMs = position, completed = completed, lastPlayedAtEpochMs = 100))
                }
                save(account, "started", 1000)
                save(account, "watched", 0, true)
                save(other, "available", 1000)
                save(account, "available", 0)
                server.enqueue(MockResponse().setBody("""{"Items":[
                    {"Id":"started","Name":"Started","Type":"Episode"},
                    {"Id":"watched","Name":"Watched","Type":"Episode"},
                    {"Id":"next","Name":"Next","Type":"Episode","SeriesId":"series"},
                    {"Id":"resume","Name":"Resume","Type":"Episode","SeriesId":"second","UserData":{"PlaybackPositionTicks":3000}},
                    {"Id":"second-next","Name":"Next","Type":"Episode","SeriesId":"second"},
                    {"Id":"available","Name":"Available","Type":"Episode","PremiereDate":"2026-01-05"}]}"""))
                server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"current","Name":"Current","Type":"Episode","SeriesId":"series","UserData":{"PlaybackPositionTicks":1000}}]}"""))
                val results = loadFollowingEpisodes(account, repository, local)
                assertEquals(listOf("available"), results.map { it.id })
                assertEquals("2026-01-05", results.single().premiereDate)
                assertEquals(2, server.requestCount)
                server.enqueue(MockResponse().setBody("""{"Items":[]}"""))
                assertTrue(loadFollowingEpisodes(account, repository, local).isEmpty())
                assertEquals(3, server.requestCount)
            }
        } finally { db.close() }
    }
}
