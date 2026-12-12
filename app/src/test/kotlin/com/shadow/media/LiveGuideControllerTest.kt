package com.shadow.media

import android.app.Application
import androidx.room.Room
import com.shadow.media.database.LocalMediaStateRepository
import com.shadow.media.database.ShadowMediaDatabase
import com.shadow.media.model.*
import com.shadow.media.network.LiveGuideRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class LiveGuideControllerTest {
    private val now = System.currentTimeMillis()
    private val source = ExternalSourceSummary("source", "直播", "https://example.com/index",
        ExternalSourceKind.LIVE_PLAYLIST, inspectedAtEpochMs = now)
    private val lines = listOf("a", "b").map { id ->
        ExternalMediaEntry(id, source.id, id, "https://example.com/$id", epgId = id,
            epgUrl = "https://example.com/$id.xml")
    }
    private fun program(id: String, name: String, hours: Int) = LiveProgram(source.id, id, name,
        startEpochMs = now + hours * 3_600_000L, endEpochMs = now + (hours + 1) * 3_600_000L)

    @Test fun partialSuccessRefreshesMatchingChannelsAndKeepsTheOtherGuideAndOlderReplay() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java).build()
        try {
            val local = LocalMediaStateRepository(db.dao())
            local.replaceEpg(source.id, listOf(program("a", "昨日回看", -27), program("a", "旧预告", 0),
                program("b", "保留预告", 0), program("other", "无关台", 0)))
            var failAll = false
            val repository = object : LiveGuideRepository {
                override suspend fun load(sourceId: String, url: String, allowInsecureHttp: Boolean): List<LiveProgram> {
                    if (url.endsWith("/b.xml") || failAll) throw java.io.IOException("unavailable")
                    return listOf(program("a", "明日", 24), program("a", "新预告", 0), program("a", "重复", 0),
                        program("other", "不在订阅", 2), program("a", "其他来源", 1).copy(sourceId = "other"))
                }
            }
            val controller = LiveGuideController(this, local, repository)
            suspend fun load(): LiveGuideUiState {
                controller.load(source, lines)
                return withTimeout(8_000) { controller.state.first { !it.isLoadingGuide } }
            }
            val fresh = load()
            assertEquals(setOf("a", "b"), fresh.livePrograms.keys)
            assertEquals(listOf("昨日回看", "新预告", "明日"), fresh.livePrograms.getValue("a").map { it.title })
            assertEquals("保留预告", fresh.livePrograms.getValue("b").single().title)
            assertTrue(fresh.liveGuideMessage!!.contains("沿用缓存"))
            failAll = true
            controller.clear()
            val offline = load()
            assertEquals(fresh.livePrograms, offline.livePrograms)
            assertTrue(offline.liveGuideMessage!!.contains("本机缓存"))
            controller.clear()
            controller.load(source.copy(id = "different"), lines)
            assertTrue(withTimeout(8_000) { controller.state.first { !it.isLoadingGuide } }.livePrograms.isEmpty())
        } finally { db.close() }
    }
}
