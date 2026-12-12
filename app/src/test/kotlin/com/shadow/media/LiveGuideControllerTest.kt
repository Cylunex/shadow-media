package com.shadow.media

import android.app.Application
import androidx.room.Room
import com.shadow.media.database.LocalMediaStateRepository
import com.shadow.media.database.ShadowMediaDatabase
import com.shadow.media.model.*
import com.shadow.media.network.LiveGuideRepository
import java.util.concurrent.atomic.AtomicInteger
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
            local.updateEpg(source.id, listOf(program("a", "昨日回看", -27), program("a", "旧预告", 0),
                program("a", "后日预告", 48), program("a", "覆盖区间内旧档", 3),
                program("b", "保留预告", 0), program("other", "无关台", 0)).groupBy(LiveProgram::channelId))
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER keep_b BEFORE DELETE ON epg_programs WHEN OLD.channelId = 'b' " +
                    "BEGIN SELECT RAISE(ABORT, 'replaced unchanged channel'); END")
            var failAll = false
            val repository = object : LiveGuideRepository {
                override suspend fun load(sourceId: String, url: String, allowInsecureHttp: Boolean,
                    channelIds: Set<String>?): List<LiveProgram> {
                    assertEquals(setOf("a", "b"), channelIds)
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
            assertEquals(listOf("昨日回看", "新预告", "明日", "后日预告"), fresh.livePrograms.getValue("a").map { it.title })
            assertEquals("保留预告", fresh.livePrograms.getValue("b").single().title)
            assertTrue(fresh.liveGuideMessage!!.contains("沿用缓存"))
            assertEquals(setOf("a", "b"), local.epg(source.id, 0, Long.MAX_VALUE).map { it.channelId }.toSet())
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

    @Test fun individualFeedTimeoutKeepsOtherSourcesAndCancellingRefreshStopsPendingFeeds() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java).build()
        try {
            val local = LocalMediaStateRepository(db.dao())
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val repository = object : LiveGuideRepository {
                override suspend fun load(sourceId: String, url: String, allowInsecureHttp: Boolean,
                    channelIds: Set<String>?): List<LiveProgram> {
                    if (url.endsWith("/b.xml")) withTimeout(10) { awaitCancellation() }
                    if (url.endsWith("/pending.xml")) {
                        started.complete(Unit)
                        try { awaitCancellation() } finally { cancelled.complete(Unit) }
                    }
                    return listOf(program("a", "正常节目", 0))
                }
            }
            val controller = LiveGuideController(this, local, repository)
            controller.load(source, lines)
            val first = withTimeout(8000) { controller.state.first { !it.isLoadingGuide } }
            assertEquals("正常节目", first.livePrograms.getValue("a").single().title)
            assertTrue(first.liveGuideMessage!!.contains("部分来源"))
            controller.load(source, listOf(lines.first().copy(epgUrl = "https://example.com/pending.xml")))
            withTimeout(8000) { started.await() }
            controller.clear()
            withTimeout(8000) { cancelled.await() }
            assertEquals(LiveGuideUiState(), controller.state.value)
        } finally { db.close() }
    }

    @Test fun boundedDownloadsKeepSubscriptionPriorityAndAnIdenticalRefreshSkipsRewritingRoom() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java)
            .allowMainThreadQueries().build()
        try {
            val local = LocalMediaStateRepository(db.dao())
            val active = AtomicInteger()
            val peak = AtomicInteger()
            val requests = AtomicInteger()
            val firstReady = CompletableDeferred<Unit>()
            val secondReady = CompletableDeferred<Unit>()
            val repository = object : LiveGuideRepository {
                override suspend fun load(sourceId: String, url: String, allowInsecureHttp: Boolean,
                    channelIds: Set<String>?): List<LiveProgram> {
                    requests.incrementAndGet()
                    peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                    try {
                        val index = url.substringAfterLast('/').toInt()
                        if (index == 0) {
                            firstReady.complete(Unit)
                            secondReady.await()
                        }
                        if (index == 1) {
                            firstReady.await()
                            secondReady.complete(Unit)
                        }
                        return listOf(program("a", "源$index", 0))
                    } finally { active.decrementAndGet() }
                }
            }
            val controller = LiveGuideController(this, local, repository)
            val feeds = List(7) { lines.first().copy(epgUrl = "https://example.com/$it") }
            suspend fun refresh(): LiveGuideUiState {
                controller.load(source, feeds + feeds.first())
                return withTimeout(8_000) { controller.state.first { !it.isLoadingGuide } }
            }
            assertEquals("源0", refresh().livePrograms.getValue("a").single().title)
            assertEquals(7, requests.get())
            assertEquals(2, peak.get())
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER check_epg BEFORE DELETE ON epg_programs BEGIN SELECT RAISE(ABORT, 'rewrite'); END")
            assertTrue(refresh().liveGuideMessage!!.startsWith("已更新"))
            assertEquals(14, requests.get())
        } finally { db.close() }
    }

    @Test fun multipleWriteBatchesAreAtomicAndCannotCrossSubscriptions() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java).build()
        try {
            val local = LocalMediaStateRepository(db.dao())
            val initial = List(1_001) { program("channel-$it", "原节目", 0) }
            local.updateEpg(source.id, initial.groupBy(LiveProgram::channelId))
            val changes = initial.map { it.copy(title = "修改后") }.toMutableList()
            changes[1_000] = changes[1_000].copy(sourceId = "other")
            val failure = runCatching { local.updateEpg(source.id, changes.groupBy(LiveProgram::channelId)) }
            assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
            assertEquals(initial.toSet(), local.epg(source.id, 0, Long.MAX_VALUE).toSet())
            assertTrue(local.epg("other", 0, Long.MAX_VALUE).isEmpty())
        } finally { db.close() }
    }

    @Test fun quickTogglesAndACancelledInitialLoadStillMatchStoredFavorites() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java).build()
        try {
            val local = LocalMediaStateRepository(db.dao())
            val channel = lines.toLiveChannels().first()
            val key = "external:${source.id}:${channel.id}"
            val repository = object : LiveGuideRepository {
                override suspend fun load(sourceId: String, url: String, allowInsecureHttp: Boolean,
                    channelIds: Set<String>?): List<LiveProgram> = error("No guide URL")
            }
            coroutineScope {
                val controller = LiveGuideController(this, local, repository)
                controller.load(source, emptyList())
                controller.cancel()
                controller.toggleFavorite(source, channel)
                controller.load(source, emptyList())
                withTimeout(8_000) { controller.state.first { !it.isLoadingGuide } }
                assertEquals(setOf(key), controller.state.value.liveFavoriteKeys)
                controller.toggleFavorite(source, channel)
                controller.toggleFavorite(source, channel)
            }
            assertEquals(setOf(key), local.favoriteKeys("external:${source.id}"))
        } finally { db.close() }
    }
}
