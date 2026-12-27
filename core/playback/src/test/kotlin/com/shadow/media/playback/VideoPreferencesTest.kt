package com.shadow.media.playback

import android.content.Context
import androidx.media3.common.*
import com.shadow.media.model.ExternalSubtitle
import java.lang.reflect.Proxy
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(manifest = Config.NONE, sdk = [28])
class VideoPreferencesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    @Before fun reset() { context.getSharedPreferences("video_preferences", 0).edit().clear().commit() }
    @Test fun delayingAndAdvancingSubtitlesShiftsTheTextClockAcrossSeeks() {
        val calls = mutableListOf<Pair<String, Long>>()
        val type = androidx.media3.exoplayer.Renderer::class.java
        val delegate = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            calls.add(method.name to args!![0] as Long)
            if (method.name == "getDurationToProgressUs") 20L else null
        } as androidx.media3.exoplayer.Renderer
        var offset = 500
        val renderer = SubtitleOffsetRenderer(delegate) { offset }
        renderer.render(2_000_000, 1)
        offset = -500
        renderer.resetPosition(2_000_000, true)
        assertEquals(20L, renderer.getDurationToProgressUs(2_000_000, 2))
        assertEquals(listOf("render" to 1_500_000L, "resetPosition" to 2_500_000L,
            "getDurationToProgressUs" to 2_500_000L), calls)
    }

    @Test fun subtitleOffsetSurvivesRecreationAndCanBeMovedBothWays() {
        val store = VideoPreferenceStore(context)
        store.update { it.copy(subtitleOffsetMs = -500) }
        assertEquals(-500, VideoPreferenceStore(context).settings.value.subtitleOffsetMs)
        store.update { it.copy(subtitleOffsetMs = 50000) }
        assertEquals(10000, VideoPreferenceStore(context).settings.value.subtitleOffsetMs)
    }
    @Test fun `decoder retries languages and subtitle appearance survive recreation`() {
        val store = VideoPreferenceStore(context)
        store.update { it.copy(decoder = VideoDecoderMode.SOFTWARE, retries = 5, audioLanguage = "ja", subtitleLanguage = "zh", subtitleScale = 1.3f, subtitleBackground = true, autoSwitchLines = false) }
        assertEquals(store.settings.value, VideoPreferenceStore(context).settings.value)
        store.update { it.copy(subtitleScale = Float.NaN, retries = 999) }
        assertEquals(1f, store.settings.value.subtitleScale)
        assertEquals(5, store.settings.value.retries)
    }
    @Test fun `semantic track selection survives changed group id without crossing account scope`() {
        val store = VideoPreferenceStore(context)
        val original = Format.Builder().setId("old-id").setSampleMimeType("audio/aac").setLanguage("ja").setLabel("Main").setChannelCount(2).build()
        store.saveTrack("account-one:movie", C.TRACK_TYPE_AUDIO, original)
        val group = TrackGroup("new-group", original.buildUpon().setId("new-id").build())
        val fake = TrackPlayer(listOf(Tracks.Group(group, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))))
        store.restoreTracks("account-one:movie", fake.player)
        assertEquals(listOf(0), fake.parameters.overrides[group]?.trackIndices)
        val other = TrackPlayer(fake.tracks.groups)
        store.restoreTracks("account-two:movie", other.player)
        assertTrue(other.parameters.overrides.isEmpty())
    }
    @Test fun `ambiguous equal language tracks fall back instead of guessing old indices`() {
        val store = VideoPreferenceStore(context)
        val format = Format.Builder().setSampleMimeType("audio/aac").setLanguage("en").build()
        store.saveTrack("movie", C.TRACK_TYPE_AUDIO, format)
        val group = TrackGroup(format.buildUpon().setId("one").build(), format.buildUpon().setId("two").build())
        val fake = TrackPlayer(listOf(Tracks.Group(group, false, intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(true, false))))
        store.restoreTracks("movie", fake.player)
        assertTrue(fake.parameters.overrides.isEmpty())
    }
    @Test fun `subtitle off preference persists independently for the selected movie`() {
        val store = VideoPreferenceStore(context)
        store.saveTrack("movie-one", C.TRACK_TYPE_TEXT, null)
        val fake = TrackPlayer(emptyList())
        store.restoreTracks("movie-one", fake.player)
        assertTrue(fake.parameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
        val other = TrackPlayer(emptyList())
        store.restoreTracks("movie-two", other.player)
        assertFalse(other.parameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
    }
    private fun supported(group: TrackGroup) = Tracks.Group(
        group, false, IntArray(group.length) { C.FORMAT_HANDLED }, BooleanArray(group.length),
    )

    @Test fun manualOffAndAutoSurviveRetriesWithoutLosingLanguageOrAudio() {
        val store = VideoPreferenceStore(context)
        store.update { it.copy(subtitleLanguage = "zh") }
        val audio = Format.Builder().setSampleMimeType("audio/aac").setLanguage("en").build()
        val text = Format.Builder().setSampleMimeType("text/vtt").setLanguage("ja").build()
        val speech = TrackGroup("audio", audio)
        val captions = TrackGroup("text", text)
        val fake = TrackPlayer(listOf(supported(speech), supported(captions)))
        store.applyLanguages(fake.player)
        store.saveTrack("one", C.TRACK_TYPE_TEXT, text)
        store.saveTrack("one", C.TRACK_TYPE_AUDIO, audio)
        store.restoreTracks("one", fake.player)
        assertEquals(SubtitleMode.MANUAL, store.subtitleMode("one"))
        assertTrue(fake.parameters.overrides.containsKey(captions))
        fake.tracks = Tracks(listOf(supported(speech)))
        store.restoreTracks("one", fake.player)
        assertFalse(fake.parameters.overrides.containsKey(captions))
        assertEquals(SubtitleMode.MANUAL, store.subtitleMode("one"))
        val replacement = TrackGroup("new-text", text.buildUpon().setId("replacement").build())
        fake.tracks = Tracks(listOf(supported(speech), supported(replacement)))
        store.restoreTracks("one", fake.player)
        assertTrue(fake.parameters.overrides.containsKey(replacement))
        store.saveTrack("one", C.TRACK_TYPE_TEXT, null)
        store.applyLanguages(fake.player)
        VideoPreferenceStore(context).restoreTracks("one", fake.player)
        assertEquals(SubtitleMode.OFF, store.subtitleMode("one"))
        assertTrue(C.TRACK_TYPE_TEXT in fake.parameters.disabledTrackTypes)
        assertFalse(fake.parameters.overrides.containsKey(replacement))
        store.useAutomaticSubtitles("one", fake.player)
        VideoPreferenceStore(context).restoreTracks("one", fake.player)
        assertEquals(SubtitleMode.AUTO, store.subtitleMode("one"))
        assertFalse(C.TRACK_TYPE_TEXT in fake.parameters.disabledTrackTypes)
        assertEquals(setOf(speech), fake.parameters.overrides.keys)
        assertEquals(listOf("zh"), fake.parameters.preferredTextLanguages)
    }

    @Test fun forcedAndDefaultTracksOfOneLanguageCanBeReorderedOrDisabled() {
        val store = VideoPreferenceStore(context)
        val base = Format.Builder().setSampleMimeType("text/vtt").setLanguage("zh")
        val forced = base.setSelectionFlags(C.SELECTION_FLAG_FORCED).build()
        val normal = base.setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        store.saveTrack("show:1", C.TRACK_TYPE_TEXT, forced)
        val reordered = TrackGroup("new", normal, forced)
        val fake = TrackPlayer(listOf(supported(reordered)))
        store.restoreTracks("show:1", fake.player)
        assertEquals(listOf(1), fake.parameters.overrides[reordered]?.trackIndices)
        store.saveTrack("show:1", C.TRACK_TYPE_TEXT, null)
        store.restoreTracks("show:1", fake.player)
        assertTrue(C.TRACK_TYPE_TEXT in fake.parameters.disabledTrackTypes)
        assertTrue(fake.parameters.overrides.isEmpty())
        store.restoreTracks("show:2", fake.player)
        assertFalse(C.TRACK_TYPE_TEXT in fake.parameters.disabledTrackTypes)
        assertTrue(fake.parameters.overrides.isEmpty())
    }

    @Test fun unverifiedSidecarsCannotForceTheirOwnAutomaticSelection() {
        val file = ExternalSubtitle("content://example.com/sub", "text/vtt", "title.vtt",
            language = "zh", forced = true, hearingImpaired = true)
        val verified = file.configuration(true)
        assertEquals(C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED, verified.selectionFlags)
        assertEquals(C.ROLE_FLAG_CAPTION, verified.roleFlags)
        assertEquals("zh", verified.language)
        val unverified = file.copy(manualOnly = true).configuration(true)
        assertEquals(0, unverified.selectionFlags)
        assertEquals(0, unverified.roleFlags)
        assertNull(unverified.language)
    }

    @Test fun pickedFileResolvesByCurrentConfigurationAndCannotOverrideALaterOffOrAuto() {
        val store = VideoPreferenceStore(context)
        val file = ExternalSubtitle("content://example.com/file/one", "text/vtt", "same.vtt")
        store.saveSubtitle("one", file)
        val format = Format.Builder().setSampleMimeType(file.mimeType).setLabel(file.label).build()
        val embedded = TrackGroup("embedded", format.buildUpon().setId("embedded").build())
        val sidecar = TrackGroup("attached", format.buildUpon().setId("shadow-sidecar-2").build())
        val fake = TrackPlayer(listOf(supported(embedded)))
        fake.item = MediaItem.Builder().setUri("content://example.com/video")
            .setSubtitleConfigurations(listOf(MediaItem.SubtitleConfiguration.Builder(android.net.Uri.parse(file.uri))
                .setId("shadow-sidecar-2").setLabel(file.label).setMimeType(file.mimeType).build())).build()
        store.restoreTracks("one", fake.player)
        assertTrue(fake.parameters.overrides.isEmpty())
        fake.tracks = Tracks(listOf(supported(embedded), supported(sidecar)))
        VideoPreferenceStore(context).restoreTracks("one", fake.player)
        assertEquals(setOf(sidecar), fake.parameters.overrides.keys)
        store.saveTrack("one", C.TRACK_TYPE_TEXT, null)
        store.restoreTracks("one", fake.player)
        assertTrue(C.TRACK_TYPE_TEXT in fake.parameters.disabledTrackTypes)
        assertTrue(fake.parameters.overrides.isEmpty())
        store.useAutomaticSubtitles("one", fake.player)
        VideoPreferenceStore(context).restoreTracks("one", fake.player)
        assertEquals(file, store.subtitle("one"))
        assertTrue(fake.parameters.overrides.isEmpty())
        assertFalse(C.TRACK_TYPE_TEXT in fake.parameters.disabledTrackTypes)
        assertNull(store.subtitle("two"))
    }

    private inner class TrackPlayer(groups: List<Tracks.Group>) {
        var tracks = Tracks(groups)
        var item: MediaItem? = null
        var parameters = TrackSelectionParameters.Builder(context).build()
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "getCurrentTracks" -> tracks
                "getCurrentMediaItem" -> item
                "getTrackSelectionParameters" -> parameters
                "setTrackSelectionParameters" -> { parameters = args!![0] as TrackSelectionParameters; null }
                else -> null
            }
        } as Player
    }
}
