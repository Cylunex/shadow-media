package com.shadow.media.reading

import android.content.Intent
import android.media.session.MediaSession
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.core.os.BundleCompat
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.ProgressWriter
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowTextToSpeech

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ReaderNarrationServiceTest {
    @Implements(TextToSpeech::class)
    class RangedSpeech : ShadowTextToSpeech() {
        private var first = true

        @Implementation
        override fun speak(text: CharSequence, queueMode: Int, params: android.os.Bundle?, utteranceId: String): Int {
            if (!first) return super.speak(text, queueMode, params, utteranceId)
            first = false
            utteranceProgressListener.onStart(utteranceId)
            utteranceProgressListener.onRangeStart(utteranceId, 2, 4, 0)
            utteranceProgressListener.onRangeStart(utteranceId, 4, 6, 0)
            // Leave this utterance in flight until the user pauses it.
            return TextToSpeech.SUCCESS
        }
    }

    @Config(shadows = [RangedSpeech::class])
    @Test fun pausingMidSentenceCheckpointsTheLatestWordAndResumesWithoutRepeatingThePrefix() = kotlinx.coroutines.runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val library = LibraryRepository(context)
        val file = java.io.File(context.cacheDir, "word-range.txt").apply { writeText("星光照船月光照岸。") }
        val id = LibraryRepository.digest("word-range")
        val item = library.importPrepared(id, "local", id, "远航", "txt", file)
        val controller = Robolectric.buildService(ReaderNarrationService::class.java).create()
        fun offset(raw: String?) = raw?.let { JSONObject(it).getJSONObject("native_text").getInt("offset") }
        fun waitUntil(condition: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000
            while (!condition() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }
            assertNull(ReaderNarrationService.state.value.error)
            assertTrue(condition())
        }
        try {
            ShadowTextToSpeech.addVoice(android.speech.tts.Voice("test-zh", java.util.Locale.SIMPLIFIED_CHINESE,
                400, 200, false, emptySet()))
            val speech = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
            speech.onInitListener.onInit(TextToSpeech.SUCCESS)
            val service = controller.get()
            service.onStartCommand(Intent(ReaderNarrationService.PLAY).putExtra("asset", item.id), 0, 1)
            waitUntil { offset(ReaderNarrationService.state.value.locator) == 4 }
            ProgressWriter.flush()
            assertEquals(0, offset(library.dao.progress(item.id)?.locatorJson))
            service.onStartCommand(Intent(ReaderNarrationService.PAUSE), 0, 2)
            ProgressWriter.flush()
            assertEquals(4, offset(library.dao.progress(item.id)?.locatorJson))
            val saved = context.getSharedPreferences("reader_narration", 0)
            assertEquals(4, offset(saved.getString(item.id, null)))
            service.onStartCommand(Intent(ReaderNarrationService.PLAY), 0, 3)
            waitUntil { !ReaderNarrationService.state.value.playing }
            assertEquals(listOf("月光照岸。"), speech.spokenTextList)
        } finally { controller.destroy() }
    }

    @Test fun commuteAndCarResumeFlushTheLastReadLocatorBeforeStartingSpeech() = kotlinx.coroutines.runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val library = com.shadow.media.library.LibraryRepository(context)
        val novel = com.shadow.media.library.NovelRepository(context, library)
        val file = java.io.File(context.cacheDir, "resume-speech.txt").apply { writeText("星光照船。月光照岸。") }
        val id = com.shadow.media.library.LibraryRepository.digest("resume-speech")
        val item = library.importPrepared(id, "local", id, "远航", "txt", file)
        val locator = NativeTextSource(library, novel).chapter(item, null, null).locator(5)
        val session = com.shadow.media.library.ProgressWriter.begin(library, item)
        com.shadow.media.library.ProgressWriter.save(library, session, "text", locator, .5)
        val commands = mutableListOf<Intent>()
        val recorder = object : android.content.ContextWrapper(context) {
            override fun startForegroundService(service: Intent): android.content.ComponentName? {
                commands += service
                return service.component
            }
        }
        assertTrue(ReaderNarrationService.resumeBook(recorder, novel, id, 20))
        assertTrue(ReaderNarrationService.resumeBook(recorder, novel, id))
        assertFalse(ReaderNarrationService.resumeBook(recorder, novel, "missing"))
        assertEquals(listOf(20, 0), commands.map { it.getIntExtra("commute_minutes", -1) })
        commands.forEach {
            assertEquals(ReaderNarrationService.PLAY, it.action)
            assertEquals(id, it.getStringExtra("asset"))
            assertEquals(locator.toString(), it.getStringExtra("locator"))
        }
    }

    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    @Test fun comicCropsOnlyPaperMarginsAndKeepsBlankPagesIntact() {
        val bitmap = android.graphics.Bitmap.createBitmap(160, 160, android.graphics.Bitmap.Config.ARGB_8888)
        val file = java.io.File.createTempFile("comic-border", ".png")
        try {
            fun save() = file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.eraseColor(android.graphics.Color.WHITE); save()
            assertNull(comicContentRegion(file, 160, 160))
            android.graphics.Canvas(bitmap).drawRect(24f, 24f, 136f, 136f, android.graphics.Paint().apply { color = android.graphics.Color.BLACK })
            save()
            val rect = requireNotNull(comicContentRegion(file, 160, 160))
            assertTrue(rect.contains(24, 24) && rect.contains(135, 135))
            assertTrue(rect.left > 0 && rect.right < 160)
        } finally { bitmap.recycle(); file.delete() }
    }

    @Test fun carBrowserUsesTheExistingNarrationSessionAndOnlyGrantsTrustedRoots() {
        val narrator = Robolectric.buildService(ReaderNarrationService::class.java).create()
        val binder = narrator.get().onBind(null) as ReaderNarrationService.NarrationBinder
        val name = android.content.ComponentName(narrator.get(), ReaderNarrationService::class.java)
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(name, binder)
        val browser = Robolectric.buildService(NarrationBrowserService::class.java).create()
        try {
            assertNull(browser.get().onGetRoot("untrusted", 123456, null))
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(browser.get().sessionToken)
            assertNotNull(browser.get().onGetRoot("android", android.os.Process.SYSTEM_UID, null))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(binder.token, browser.get().sessionToken)
        } finally { browser.destroy(); narrator.destroy() }
    }

    @Test fun notificationOwnsMediaControlsAndStopDoesNotAutoResume() {
        val context = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildService(ReaderNarrationService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(Intent(context, ReaderNarrationService::class.java).setAction(ReaderNarrationService.OPTIONS)
                .putExtra("speed", 1.5f).putExtra("chapter", true), 0, 1)
            val notification = shadowOf(service).lastForegroundNotification
            assertEquals(4, notification.actions.size)
            assertTrue(notification.actions.all { it.getIcon() != null })
            val token = BundleCompat.getParcelable(notification.extras, "android.mediaSession", MediaSession.Token::class.java)
            assertNotNull(token)
            service.onStartCommand(Intent(context, ReaderNarrationService::class.java).setAction(ReaderNarrationService.PAUSE), 0, 2)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(ReaderNarrationService.state.value.playing)
            assertEquals(1.5f, ReaderNarrationService.state.value.speed)
            service.onStartCommand(Intent(context, ReaderNarrationService::class.java).setAction(ReaderNarrationService.STOP), 0, 3)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertTrue(shadowOf(service).isForegroundStopped)
            assertFalse(ReaderNarrationService.state.value.playing)
        } finally { controller.destroy() }
    }
    @Test fun serviceReadsAcrossChaptersWithoutAnActivityAndPersistsTheSpokenLocation() = kotlinx.coroutines.runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val library = com.shadow.media.library.LibraryRepository(context)
        val file = java.io.File(context.cacheDir, "background-speech.txt").apply {
            writeText("第一章 起航\n星光照船。\n第二章 归来\n月光照岸。")
        }
        val id = com.shadow.media.library.LibraryRepository.digest("background-speech")
        val item = library.importPrepared(id, "local", id, "远航", "txt", file)
        // Start with no paused book. A timer for another book must not transfer on a switch.
        context.getSharedPreferences("reader_narration", 0).edit().clear().commit()
        org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.flow.MutableStateFlow<NarrationState>>(
            ReaderNarrationService::class.java, "snapshot"
        ).value = NarrationState()
        val controller = Robolectric.buildService(ReaderNarrationService::class.java).create()
        val service = controller.get()
        try {
            org.robolectric.shadows.ShadowTextToSpeech.addVoice(android.speech.tts.Voice("test-zh", java.util.Locale.SIMPLIFIED_CHINESE,
                400, 200, false, emptySet()))
            val engine = org.robolectric.shadows.ShadowTextToSpeech.getLastTextToSpeechInstance()
            val shadow = shadowOf(engine)
            shadow.onInitListener.onInit(android.speech.tts.TextToSpeech.SUCCESS)
            service.onStartCommand(Intent(context, ReaderNarrationService::class.java).setAction(ReaderNarrationService.OPTIONS)
                .putExtra("chapter", true), 0, 1)
            service.onStartCommand(Intent(context, ReaderNarrationService::class.java).setAction(ReaderNarrationService.PLAY)
                .putExtra("asset", item.id), 0, 2)
            val deadline = System.nanoTime() + 5_000_000_000
            while ((ReaderNarrationService.state.value.playing || shadow.spokenTextList.isEmpty()) && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }
            assertNull(ReaderNarrationService.state.value.error)
            assertTrue(shadow.spokenTextList.any { it.contains("星光照船") })
            assertFalse(shadow.spokenTextList.any { it.contains("月光照岸") })
            assertTrue(ReaderNarrationService.state.value.stopAtChapter)
            service.onStartCommand(Intent(context, ReaderNarrationService::class.java).setAction(ReaderNarrationService.PLAY), 0, 3)
            val resumed = System.nanoTime() + 5_000_000_000
            while (ReaderNarrationService.state.value.playing && System.nanoTime() < resumed) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }
            assertTrue(shadow.spokenTextList.any { it.contains("月光照岸") })
            assertEquals(1, shadow.spokenTextList.count { it.contains("星光照船") })
            assertNotNull(ReaderNarrationService.state.value.locator)
            assertNotNull(context.getSharedPreferences("reader_narration", 0).getString(item.id, null))
            com.shadow.media.library.ProgressWriter.flush()
            assertNotNull(library.dao.progress(item.id))
        } finally { controller.destroy() }
    }
    @Test fun timerAndChapterOptionsConfiguredBeforePlaybackSurviveServiceRestart() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("reader_narration", 0).edit().clear().commit()
        val snapshot = org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.flow.MutableStateFlow<NarrationState>>(
            ReaderNarrationService::class.java, "snapshot")
        snapshot.value = NarrationState()
        val first = Robolectric.buildService(ReaderNarrationService::class.java).create()
        first.get().onStartCommand(Intent(context, ReaderNarrationService::class.java).setAction(ReaderNarrationService.OPTIONS)
            .putExtra("minutes", 15).putExtra("chapter", true), 0, 1)
        val deadline = ReaderNarrationService.state.value.deadline
        assertNotNull(deadline)
        first.destroy()
        val second = Robolectric.buildService(ReaderNarrationService::class.java).create()
        try {
            second.get().onStartCommand(Intent(context, ReaderNarrationService::class.java).setAction(ReaderNarrationService.PLAY)
                .putExtra("asset", "book-to-load"), 0, 2)
            assertEquals(deadline, ReaderNarrationService.state.value.deadline)
            assertTrue(ReaderNarrationService.state.value.stopAtChapter)
            second.get().onStartCommand(Intent(context, ReaderNarrationService::class.java).setAction(ReaderNarrationService.STOP), 0, 3)
            assertNull(ReaderNarrationService.state.value.deadline)
        } finally { second.destroy() }
    }

    @Test fun freshServiceRestoresDurablePausedLocationWithoutStartingPlayback() {
        val context = RuntimeEnvironment.getApplication()
        val locator = """{"href":"chapter.xhtml","native_text":{"offset":17}}"""
        context.getSharedPreferences("reader_narration", 0).edit()
            .putString("last_asset", "saved-book").putString("saved-book", locator).commit()
        val snapshot = org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.flow.MutableStateFlow<NarrationState>>(
            ReaderNarrationService::class.java, "snapshot")
        snapshot.value = NarrationState()
        val controller = Robolectric.buildService(ReaderNarrationService::class.java).create()
        try {
            assertEquals("saved-book", ReaderNarrationService.state.value.assetId)
            assertEquals(locator, ReaderNarrationService.state.value.locator)
            assertFalse(ReaderNarrationService.state.value.playing)
        } finally { controller.destroy() }
    }

    @Test fun sentenceNavigationPreservesUtf16BoundariesAndStopsAtChapterEnd() {
        val text = "甲😀。乙。"
        assertEquals(4, narrationSentenceStep(text, 0, 1))
        assertEquals(0, narrationSentenceStep(text, 4, -1))
        assertEquals(text.length, narrationSentenceStep(text, 4, 1))
        assertEquals(0, narrationSentenceStep(text, 0, -1))
    }

    @Test fun followUsesTheLatestWordOnlyForTheCurrentSessionBookAndChapter() {
        val state = NarrationState(assetId = "book", session = 12, locator =
            """{"native_text":{"chapter_id":"two","offset":42}}""")
        assertNull(state.locationFor(11, "book", "two"))
        assertNull(state.locationFor(12, "another", "two"))
        assertNull(state.locationFor(12, "book", "one"))
        assertNull(state.copy(session = null).locationFor(12, "book", "two"))
        assertEquals(42, state.locationFor(12, "book", "two")!!.getJSONObject("native_text").getInt("offset"))
    }

    @Test fun coldPausedSentenceCommandsOnlyChangeTheListeningPoint() = kotlinx.coroutines.runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val library = LibraryRepository(context)
        val file = java.io.File(context.cacheDir, "paused-steps.txt").apply { writeText("甲。乙。丙。") }
        val id = LibraryRepository.digest("paused-steps")
        library.importPrepared(id, "local", id, "断句", "txt", file)
        val snapshot = org.robolectric.util.ReflectionHelpers.getStaticField<kotlinx.coroutines.flow.MutableStateFlow<NarrationState>>(
            ReaderNarrationService::class.java, "snapshot")
        snapshot.value = NarrationState(assetId = id)
        val controller = Robolectric.buildService(ReaderNarrationService::class.java).create()
        try {
            val speech = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance())
            speech.onInitListener.onInit(TextToSpeech.SUCCESS)
            val service = controller.get()
            service.onStartCommand(Intent(ReaderNarrationService.NEXT), 0, 1)
            val until = System.nanoTime() + 5_000_000_000
            while (snapshot.value.locator == null && System.nanoTime() < until) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
                Thread.sleep(10)
            }
            fun offset() = JSONObject(snapshot.value.locator!!).getJSONObject("native_text").getInt("offset")
            assertEquals(2, offset())
            service.onStartCommand(Intent(ReaderNarrationService.PREVIOUS), 0, 2)
            assertEquals(0, offset())
            assertFalse(snapshot.value.playing)
            assertTrue(speech.spokenTextList.isEmpty())
            assertNull(library.dao.progress(id))
        } finally { controller.destroy() }
    }
}
