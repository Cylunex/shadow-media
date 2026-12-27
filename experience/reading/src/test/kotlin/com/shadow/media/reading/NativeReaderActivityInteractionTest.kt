package com.shadow.media.reading

import android.content.Intent
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.descendants
import com.shadow.media.library.LibraryRepository
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 34], qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeReaderActivityInteractionTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun openingAndClosingTheMenuPreservesViewportAnchorAndBackClosesItFirst() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(context.cacheDir, "native-interaction.txt").apply { writeText("第一章 山海来信\n" + "山间的雾气渐渐散去，少年提灯前行。\n".repeat(80)) }
        val id = LibraryRepository.digest("native-interaction-book")
        val item = runBlocking { LibraryRepository(context).importPrepared(id, "local", id, "山海来信", "txt", file) }
        val controller = Robolectric.buildActivity(NativeTextReaderActivity::class.java, Intent(context, NativeTextReaderActivity::class.java).putExtra("assetId", item.id)).setup().visible()
        try {
            val activity = controller.get()
            // Pagination and the Compose AndroidView update finish on different frames.
            fun reader() = (activity.window.decorView as ViewGroup).descendants
                .filterIsInstance<NativeTextView>().firstOrNull()
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(16))
                val current = reader()
                current?.document != null && current.isEnabled && current.gesturesEnabled
            }
            compose.waitForIdle()
            val view = requireNotNull(reader())
            assertTrue(view.isEnabled && view.gesturesEnabled)
            assertNotNull(view.document)
            val document = view.document
            val anchor = view.readingOffset
            fun assertReadingBars() {
                val decor = activity.window.decorView
                assertTrue(WindowCompat.getInsetsController(activity.window, decor).isAppearanceLightStatusBars)
                // Before API 30 visibility is inferred from bar height, which is zero on Robolectric.
                if (Build.VERSION.SDK_INT >= 30) {
                    val insets = requireNotNull(ViewCompat.getRootWindowInsets(decor))
                    assertTrue("Clock and battery remain visible", insets.isVisible(WindowInsetsCompat.Type.statusBars()))
                }
            }
            assertReadingBars()
            val statusBackground = activity.window.decorView.findViewById<android.view.View>(android.R.id.statusBarBackground)
            assertFalse("The paper extends behind the status bar", statusBackground?.isShown == true)
            assertEquals(ReaderPaper.PARCHMENT.background,
                (activity.window.decorView.background as android.graphics.drawable.ColorDrawable).color)
            val now = SystemClock.uptimeMillis()
            for ((action, delay) in listOf(MotionEvent.ACTION_DOWN to 0, MotionEvent.ACTION_UP to 60)) {
                MotionEvent.obtain(now, now + delay, action, view.width / 2f, view.height / 2f, 0).also { view.onTouchEvent(it); it.recycle() }
            }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300))
            compose.waitForIdle()
            assertFalse(view.gesturesEnabled)
            assertReadingBars()
            assertSame(document, view.document); assertEquals(anchor, view.readingOffset)
            System.getenv("NATIVE_READER_SCREENSHOTS")?.let { folder ->
                val decor = activity.window.decorView
                val bitmap = android.graphics.Bitmap.createBitmap(decor.width, decor.height, android.graphics.Bitmap.Config.ARGB_8888)
                decor.draw(android.graphics.Canvas(bitmap))
                File(folder).mkdirs()
                File(folder, "native-reader-client-menu.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            activity.onBackPressedDispatcher.onBackPressed()
            compose.waitForIdle()
            assertTrue(view.gesturesEnabled)
            assertFalse(activity.isFinishing)
            assertSame(document, view.document); assertEquals(anchor, view.readingOffset)
            activity.onBackPressedDispatcher.onBackPressed()
            assertTrue(activity.isFinishing)
        } finally { controller.pause().stop().destroy(); file.delete() }
    }
}
