package com.shadow.media

import android.app.Application
import androidx.room.Room
import com.shadow.media.database.LocalMediaStateRepository
import com.shadow.media.database.MediaHistoryEntity
import com.shadow.media.database.ShadowMediaDatabase
import com.shadow.media.model.EmbySession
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
                    {"Id":"available","Name":"Available","Type":"Episode"}]}"""))
                server.enqueue(MockResponse().setBody("""{"Items":[{"Id":"current","Name":"Current","Type":"Episode","SeriesId":"series","UserData":{"PlaybackPositionTicks":1000}}]}"""))
                val results = loadFollowingEpisodes(account, repository, local)
                assertEquals(listOf("available"), results.map { it.id })
                assertEquals(2, server.requestCount)
                server.enqueue(MockResponse().setBody("""{"Items":[]}"""))
                assertTrue(loadFollowingEpisodes(account, repository, local).isEmpty())
                assertEquals(3, server.requestCount)
            }
        } finally { db.close() }
    }
}
