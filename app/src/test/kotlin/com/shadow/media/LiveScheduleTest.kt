package com.shadow.media

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.LiveProgram
import com.shadow.media.model.toLiveChannels
import com.shadow.media.ui.theme.ShadowMediaTheme
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiveScheduleTest {
    @get:Rule val compose = createMediaComposeRule()
    private val now = LocalDate.of(2026, 12, 12).atTime(13, 15).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val stream = ExternalMediaEntry("line", "source", "城市纪实", "https://example.com/live",
        epgId = "ch", catchupSource = "?t={utc}", catchupDays = 1)
    private fun program(name: String, offset: Int, duration: Int, category: String? = null, desc: String? = null) =
        LiveProgram("source", "ch", name, desc, category, now + offset * 60_000L, now + (offset + duration) * 60_000L)
    private val programs = listOf(
        program("城市档案 · 老站", -1500, 30),
        program("城市档案 · 渡口", -1200, 30),
        program("午间新闻", -75, 30),
        program("沿海岸线", -45, 30, "旅行", "沿着海岸，探访小镇与灯塔。"),
        program("城市档案 · 归来", -15, 60, "纪录片", "老街改造后，第一批居民回到了熟悉的街巷。"),
        program("海洋深处", 45, 60, "自然"),
        program("城市档案 · 远方", 1440, 60),
    )

    @Test fun searchAcrossChannelsPrefersCurrentThenUpcomingThenMostRecentPast() = runBlocking {
        val matches = matchGuide(mapOf(
            "a" to programs, "b" to programs.filterNot { it.onAir(now) },
            "c" to programs.take(4), "d" to programs.subList(2, 4),
        ), "城市档案", now)
        assertEquals(mapOf("a" to programs[4], "b" to programs.last(), "c" to programs[1]), matches)
    }

    @Test fun selectedDateAndSearchSurvivePlaybackAndExpiredProgramsCannotReplay() {
        var showing by mutableStateOf(true)
        var watched: LiveProgram? = null
        var live: ExternalMediaEntry? = null
        compose.setContent {
            val pages = rememberSaveableStateHolder()
            if (showing) pages.SaveableStateProvider("external-items") { ShadowMediaTheme { Surface(Modifier.fillMaxSize()) {
                LiveSchedule(stream, programs, "", now, false, {}, { live = it }, { _, program ->
                    watched = program
                    showing = false
                })
            } } }
        }
        compose.onNodeWithText("直播").performClick()
        assertEquals(stream, live)
        compose.onNodeWithText("昨天").performClick()
        compose.onNodeWithText("城市档案 · 老站").assertIsDisplayed()
        compose.onAllNodesWithText("回看").assertCountEquals(1)
        compose.onNode(hasSetTextAction()).performTextInput("渡口")
        compose.onNodeWithText("全部日期 · 1 个节目").assertIsDisplayed()
        compose.onNodeWithText("回看").performClick()
        compose.waitForIdle()
        assertEquals(programs[1], watched)
        compose.runOnIdle { showing = true }
        compose.onNodeWithText("全部日期 · 1 个节目").assertIsDisplayed()
        compose.onNodeWithContentDescription("清空节目搜索").performClick()
        compose.onNodeWithText("昨天").assertIsSelected()
        compose.onNodeWithText("明天").performClick()
        compose.onNodeWithText("城市档案 · 远方").assertIsDisplayed()
        compose.onNodeWithText("回看").assertDoesNotExist()
        compose.onNodeWithText("回到当前").performClick()
        compose.onNodeWithText("今天").assertIsSelected()
        compose.onNodeWithText("城市档案 · 归来").assertIsDisplayed()
        System.getenv("NATIVE_READER_SCREENSHOTS")?.let { dir ->
            val bitmap = compose.runOnIdle {
                val view = compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            File(dir, "live-schedule-320.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun changingLineOrReachingTheEndRefreshesReplayActions() {
        val noArchive = stream.copy(id = "first", url = "https://example.com/first", catchupSource = null)
        val channel = listOf(noArchive, stream).toLiveChannels().single()
        var clock by mutableLongStateOf(now)
        var opening: Pair<ExternalMediaEntry, Boolean>? = null
        compose.setContent { ShadowMediaTheme {
            LiveChannelCard(channel, programs, clock, false, programs[1], { line, match -> opening = line to match },
                false, {}, { "可用" }, {}, { _, _ -> })
        } }
        compose.onNodeWithText("还剩", substring = true).assertDoesNotExist()
        compose.onNodeWithText("沿海岸线", substring = true).assertDoesNotExist()
        compose.onNodeWithText("线路 2 · 可用").performClick()
        compose.onNodeWithText("沿海岸线", substring = true).assertExists()
        compose.onNodeWithText("查看匹配").performClick()
        assertEquals(stream to true, opening)
        compose.runOnIdle { clock += 45 * 60_000L }
        compose.onNodeWithText("直播中 · 海洋深处").assertExists()
        compose.onNodeWithText("13:00 城市档案 · 归来").assertExists()
    }
}
