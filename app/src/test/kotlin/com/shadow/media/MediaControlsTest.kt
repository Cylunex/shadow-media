package com.shadow.media

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w360dp-h640dp-mdpi", application = android.app.Application::class)
class MediaControlsTest {
    @get:Rule val compose = createMediaComposeRule()

    @Test fun credentialEditsAreMaskedAndANewFormDropsThePreviousValue() {
        var field by mutableStateOf(TextFieldState())
        var edits = 0
        compose.setContent { CredentialField(field, "密码", onEdit = { edits++ }) }
        val input = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        input.performTextInput("demo input")
        input.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.CopyText))
        compose.runOnIdle {
            assertEquals("demo input", field.text.toString())
            assertTrue(edits > 0)
            field = TextFieldState()
        }
        input.performTextInput("second")
        compose.runOnIdle { assertEquals("second", field.text.toString()) }
    }

    @Test fun remoteProgressFollowsDurationChangesAndDoesNotOverrideAnActiveSeek() {
        var state by mutableStateOf(CastPlaybackState(connected = true, positionMs = 100, durationMs = 1_000))
        val seeks = mutableListOf<Long>()
        compose.setContent { CastSeekSlider(state) { seeks.add(it) } }
        val slider = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        fun progress() = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(100f, progress().current, .01f)
        compose.runOnIdle { state = state.copy(positionMs = 400, durationMs = 2_000) }
        assertEquals(400f, progress().current, .01f)
        assertEquals(2_000f, progress().range.endInclusive, .01f)

        slider.performTouchInput {
            down(Offset(width * .2f, center.y))
            moveTo(Offset(width * .8f, center.y), delayMillis = 100)
        }
        val preview = progress().current
        assertTrue(preview > 1_000f)
        compose.runOnIdle {
            assertTrue(seeks.isEmpty())
            state = state.copy(positionMs = 500)
        }
        assertEquals(preview, progress().current, .01f)
        slider.performTouchInput { up() }
        compose.runOnIdle { assertEquals(listOf(preview.toLong()), seeks) }
    }
}
