package com.shadow.media

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import com.shadow.media.ui.theme.ShadowMediaTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi", application = android.app.Application::class)
class MdcCatalogControlsTest {
    @get:Rule val compose = createMediaComposeRule()

    @Test fun actorProfileCanNarrowToJointAppearancesAndUndoTheGuestWithoutLosingTheLead() {
        var filters by mutableStateOf(MdcFilters(actor = "lead", actorName = "主角"))
        val profile = JSONObject("""{"name":"主角","work_ids":["1","2","3"],"years":[2025,2023],
            "collaborators":[{"id":"guest","name":"合演者","count":2}]}""")
        compose.setContent {
            ShadowMediaTheme {
                Column {
                    MdcActorHeader(profile, "", null, filters) { filters = it }
                    MdcWorkControls(filters, JSONObject(), 3, 3, false, {}, { filters = it }, {})
                }
            }
        }
        compose.onNodeWithText("3 部作品 · 2023–2025").assertExists()
        compose.onNodeWithText("合演者 · 2").performClick()
        assertTrue(filters.actorsAll)
        assertEquals("lead", filters.actor)
        compose.onNodeWithText("合演者 ×").performClick()
        assertTrue(filters.otherActors.isEmpty())
        assertEquals("lead", filters.actor)
    }

    @Test fun removingTheLeadRetainsJointFilteringForTwoOtherPeople() {
        var filters by mutableStateOf(MdcFilters(actor = "lead", actorName = "云舟",
            otherActors = mapOf("b" to "小满", "c" to "青禾"), actorsAll = true))
        val profile = JSONObject("""{"name":"云舟","aliases":["行云"],"work_ids":["1","2","3"],"years":[2026,2023],
            "biography":"参演作品收录于城市风景系列。","collaborators":[{"id":"b","name":"小满","count":2},
            {"id":"c","name":"青禾","count":1}],"series":[{"id":"se","name":"城市风景","count":2}]}""")
        compose.setContent {
            ShadowMediaTheme {
                Surface {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        MdcActorHeader(profile, "", null, filters) { filters = it }
                        MdcSearchField("", "片名、番号、演员、片商", {}, {})
                        MdcWorkControls(filters, JSONObject(), 1, 1, false, {}, { filters = it }, {})
                    }
                }
            }
        }
        compose.onNodeWithText("云舟 ×").assertIsDisplayed()
        System.getenv("NATIVE_READER_SCREENSHOTS")?.let { directory ->
            val bitmap = compose.runOnIdle {
                val view = compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            File(directory).mkdirs()
            File(directory, "mdc-actor-controls.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        compose.onNodeWithText("云舟 ×").performClick()
        assertTrue(filters.actorsAll)
        assertEquals("", filters.actor)
        assertEquals(setOf("b", "c"), filters.otherActors.keys)
    }

    @Test fun searchKeyboardAndTagModesWorkOnANarrowScreen() {
        var search by mutableStateOf("")
        var submitted = ""
        var filters by mutableStateOf(MdcFilters())
        val tags = JSONArray("""[{"id":"one","name":"标签甲","count":4}]""")
        compose.setContent {
            ShadowMediaTheme {
                Column {
                    MdcSearchField(search, "搜索演员姓名或别名", { search = it }) { submitted = search }
                    MdcTagFilters(tags, filters) { filters = it }
                }
            }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Alex")
        compose.onNode(hasSetTextAction()).performImeAction()
        assertEquals("Alex", submitted)
        compose.onNodeWithContentDescription("清空搜索").performClick()
        assertEquals("", search)
        compose.onNodeWithText("标签甲 · 4").performClick()
        assertTrue("one" in filters.tags)
        compose.onNodeWithText("排除标签").performClick()
        compose.onNodeWithText("标签甲 · 4").performClick()
        assertTrue("one" in filters.excludeTags)
        assertTrue(filters.tags.isEmpty())
    }
}
