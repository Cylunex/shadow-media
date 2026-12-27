package com.shadow.media.playback

import android.content.Context
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.security.MessageDigest
import com.shadow.media.model.ExternalSubtitle

/** Applies only to ordinary video. A software mode needs a software codec installed on the device. */
enum class VideoDecoderMode { AUTO, HARDWARE, SOFTWARE }
enum class SubtitleMode { AUTO, OFF, MANUAL }
data class VideoSettings(
    val decoder: VideoDecoderMode = VideoDecoderMode.AUTO,
    val retries: Int = 2,
    val audioLanguage: String = "",
    val subtitleLanguage: String = "",
    val subtitleScale: Float = 1f,
    val subtitleBackground: Boolean = false,
    val subtitleBottomPadding: Float = .08f,
    val autoSwitchLines: Boolean = true,
    val subtitleOffsetMs: Int = 0,
    val autoplayEpisodes: Boolean = true,
    val confirmAutoplay: Boolean = false,
)

class VideoPreferenceStore internal constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("video_preferences", 0)
    private class SeriesQueue(val members: Set<String>) {
        val choices = mutableMapOf<Int, JSONObject>()
    }
    private var series: SeriesQueue? = null

    /** Only the active, verified series queue may share intent. No track IDs or URIs leave their item. */
    fun beginSeriesQueue(members: Set<String>, current: String): AutoCloseable {
        require(current in members)
        val queue = SeriesQueue(members.toSet())
        series = queue
        for (type in listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) {
            itemTrack(current, type)?.let { rememberChoice(current, type, it) }
        }
        return AutoCloseable { if (series === queue) series = null }
    }

    private fun rememberChoice(key: String, type: Int, choice: JSONObject) {
        val queue = series?.takeIf { key in it.members } ?: return
        val language = choice.optString("language")
        when {
            choice.optBoolean("disabled") -> queue.choices[type] = JSONObject().put("disabled", true)
            language.isBlank() || language == "und" -> queue.choices.remove(type)
            else -> queue.choices[type] = JSONObject().put("inherited", true)
                .put("language", language).put("roles", choice.optInt("roles"))
                .put("forced", choice.optBoolean("forced"))
        }
    }
    private val mutableSettings = MutableStateFlow(read())
    val settings = mutableSettings.asStateFlow()
    private fun read() = VideoSettings(
        runCatching { VideoDecoderMode.valueOf(preferences.getString("decoder", "AUTO")!!) }.getOrDefault(VideoDecoderMode.AUTO),
        preferences.getInt("retries", 2).coerceIn(0, 5), preferences.getString("audio", "").orEmpty(), preferences.getString("text", "").orEmpty(),
        preferences.getFloat("scale", 1f).takeIf { it.isFinite() }?.coerceIn(.5f, 2f) ?: 1f,
        preferences.getBoolean("background", false), preferences.getFloat("bottom", .08f).takeIf { it.isFinite() }?.coerceIn(0f, .4f) ?: .08f, preferences.getBoolean("autoSwitchLines", true),
        preferences.getInt("subtitleOffset", 0).coerceIn(-10000, 10000),
        preferences.getBoolean("autoplayEpisodes", true), preferences.getBoolean("confirmAutoplay", false))
    @Synchronized fun update(change: (VideoSettings) -> VideoSettings) {
        val next = change(settings.value).let { it.copy(subtitleOffsetMs = it.subtitleOffsetMs.coerceIn(-10000, 10000), retries = it.retries.coerceIn(0, 5), subtitleScale = it.subtitleScale.takeIf { value -> value.isFinite() }?.coerceIn(.5f, 2f) ?: 1f, subtitleBottomPadding = it.subtitleBottomPadding.takeIf { value -> value.isFinite() }?.coerceIn(0f, .4f) ?: .08f) }
        preferences.edit().putInt("subtitleOffset", next.subtitleOffsetMs).putString("decoder", next.decoder.name).putInt("retries", next.retries).putString("audio", next.audioLanguage)
            .putString("text", next.subtitleLanguage).putFloat("scale", next.subtitleScale).putBoolean("background", next.subtitleBackground)
            .putFloat("bottom", next.subtitleBottomPadding).putBoolean("autoSwitchLines", next.autoSwitchLines)
            .putBoolean("autoplayEpisodes", next.autoplayEpisodes).putBoolean("confirmAutoplay", next.confirmAutoplay).apply()
        mutableSettings.value = next
    }
    private fun scoped(key: String, kind: String) = "$kind:" + MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
    fun saveTrack(key: String, type: Int, format: Format?) {
        val value = JSONObject().put("disabled", format == null).put("language", format?.language.orEmpty())
            .put("label", format?.label.orEmpty()).put("mime", format?.sampleMimeType.orEmpty()).put("roles", format?.roleFlags ?: 0)
            .put("channels", format?.channelCount ?: -1)
        if (type == C.TRACK_TYPE_TEXT) {
            value.put("sidecar", format?.id?.startsWith("shadow-sidecar-") == true)
                .put("forced", ((format?.selectionFlags ?: 0) and C.SELECTION_FLAG_FORCED) != 0)
        }
        preferences.edit().putString(scoped(key, "track:$type"), value.toString()).apply()
        rememberChoice(key, type, value)
    }

    private fun savedTrack(key: String, type: Int) =
        itemTrack(key, type) ?: series?.takeIf { key in it.members }?.choices?.get(type)

    private fun itemTrack(key: String, type: Int): JSONObject? {
        val payload = preferences.getString(scoped(key, "track:$type"), null)
        if (payload != null) return runCatching { JSONObject(payload) }.getOrNull()
        // Older versions saved a picked document separately, without a track selection.
        return if (type == C.TRACK_TYPE_TEXT && subtitle(key) != null) JSONObject().put("document", true) else null
    }

    private fun JSONObject?.mode() = when {
        this == null || optBoolean("auto") -> SubtitleMode.AUTO
        optBoolean("disabled") -> SubtitleMode.OFF
        else -> SubtitleMode.MANUAL
    }

    fun subtitleMode(key: String) = savedTrack(key, C.TRACK_TYPE_TEXT).mode()

    fun useAutomaticSubtitles(key: String, player: Player) {
        // Keep the document available in the picker, but release the per-item override.
        val value = JSONObject().put("auto", true)
        preferences.edit().putString(scoped(key, "track:${C.TRACK_TYPE_TEXT}"), value.toString()).apply()
        rememberChoice(key, C.TRACK_TYPE_TEXT, value)
        restoreTracks(key, player)
    }
    fun applyLanguages(player: Player) {
        val settings = settings.value
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(settings.audioLanguage.ifBlank { null })
            .setPreferredTextLanguage(settings.subtitleLanguage.ifBlank { null }).build()
    }
    fun restoreTracks(key: String, player: Player) {
        var builder = player.trackSelectionParameters.buildUpon()
        for (type in listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) {
            val saved = savedTrack(key, type)
            if (type == C.TRACK_TYPE_TEXT) {
                val mode = saved.mode()
                builder = builder.clearOverridesOfType(type).setTrackTypeDisabled(type, mode == SubtitleMode.OFF)
                if (mode != SubtitleMode.MANUAL) continue
            }
            if (saved == null || saved.optBoolean("disabled")) continue
            if (type == C.TRACK_TYPE_AUDIO) builder = builder.clearOverridesOfType(type)
            val documentId = if (saved.optBoolean("document")) {
                val uri = subtitle(key)?.uri ?: continue
                player.currentMediaItem?.localConfiguration?.subtitleConfigurations
                    ?.singleOrNull { it.uri.toString() == uri }?.id ?: continue
            } else null
            val matches = player.currentTracks.groups.filter { it.type == type }.flatMap { group ->
                (0 until group.length).filter { index ->
                    val format = group.getTrackFormat(index)
                    if (!group.isTrackSupported(index)) return@filter false
                    if (documentId != null) return@filter format.id == documentId
                    if (saved.has("sidecar") && saved.optBoolean("sidecar") != (format.id?.startsWith("shadow-sidecar-") == true)) return@filter false
                    if (type == C.TRACK_TYPE_TEXT && saved.has("forced") && saved.optBoolean("forced") != ((format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0)) return@filter false
                    if (format.language.orEmpty() != saved.optString("language") || format.roleFlags != saved.optInt("roles")) return@filter false
                    saved.optBoolean("inherited") || (format.label.orEmpty() == saved.optString("label") &&
                        format.sampleMimeType.orEmpty() == saved.optString("mime") && format.channelCount == saved.optInt("channels", -1))
                }.map { group to it }
            }
            // Keep a live manual choice among identical tracks, but never guess an index on reload.
            val choice = matches.singleOrNull() ?: matches.singleOrNull { (group, index) ->
                !saved.optBoolean("inherited") &&
                player.trackSelectionParameters.overrides[group.mediaTrackGroup]?.trackIndices == listOf(index)
            }
            choice?.let { (group, index) ->
                builder = builder.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(index)))
            }
        }
        val parameters = builder.build()
        if (parameters != player.trackSelectionParameters) player.trackSelectionParameters = parameters
    }
    fun saveSubtitle(key: String, subtitle: ExternalSubtitle) {
        require(subtitle.uri.startsWith("content:"))
        val value = JSONObject().put("document", true)
        preferences.edit().putString(scoped(key, "subtitle"), JSONObject().put("uri", subtitle.uri).put("mime", subtitle.mimeType).put("label", subtitle.label).toString())
            .putString(scoped(key, "track:${C.TRACK_TYPE_TEXT}"), value.toString()).apply()
        rememberChoice(key, C.TRACK_TYPE_TEXT, value)
    }
    fun subtitle(key: String): ExternalSubtitle? = runCatching {
        val value = JSONObject(preferences.getString(scoped(key, "subtitle"), null) ?: return null)
        ExternalSubtitle(value.getString("uri"), value.getString("mime"), value.getString("label"))
    }.getOrNull()
    companion object {
        @Volatile private var instance: VideoPreferenceStore? = null
        fun get(context: Context) = instance ?: synchronized(this) { instance ?: VideoPreferenceStore(context).also { instance = it } }
    }
}

internal fun videoRenderers(context: Context, mode: VideoDecoderMode): DefaultRenderersFactory = object : DefaultRenderersFactory(context) {
    private val settings = VideoPreferenceStore.get(context).settings
    override fun buildTextRenderers(context: Context, output: androidx.media3.exoplayer.text.TextOutput,
        outputLooper: android.os.Looper, extensionRendererMode: Int, out: ArrayList<androidx.media3.exoplayer.Renderer>) {
        val start = out.size
        super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, out)
        for (i in start until out.size) {
            out[i] = SubtitleOffsetRenderer(out[i]) { settings.value.subtitleOffsetMs }
        }
    }
}.setEnableDecoderFallback(mode == VideoDecoderMode.AUTO).setMediaCodecSelector(MediaCodecSelector { mime, secure, tunneling ->
        val codecs = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
        when (mode) {
            VideoDecoderMode.AUTO -> codecs
            VideoDecoderMode.HARDWARE -> codecs.filter { it.hardwareAccelerated }
            VideoDecoderMode.SOFTWARE -> codecs.filter { it.softwareOnly }
        }
    })


internal class SubtitleOffsetRenderer(renderer: androidx.media3.exoplayer.Renderer, private val offsetMs: () -> Int) :
    androidx.media3.exoplayer.ForwardingRenderer(renderer) {
    private fun subtitleTime(positionUs: Long) = positionUs - offsetMs() * 1000L

    override fun enable(configuration: androidx.media3.exoplayer.RendererConfiguration, formats: Array<out Format>,
        stream: androidx.media3.exoplayer.source.SampleStream, positionUs: Long, joining: Boolean,
        mayRenderStartOfStream: Boolean, startPositionUs: Long, offsetUs: Long,
        mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId) =
        super.enable(configuration, formats, stream, subtitleTime(positionUs), joining, mayRenderStartOfStream,
            startPositionUs, offsetUs, mediaPeriodId)

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) = super.render(subtitleTime(positionUs), elapsedRealtimeUs)
    override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) =
        super.resetPosition(subtitleTime(positionUs), sampleStreamIsResetToKeyFrame)
    override fun getDurationToProgressUs(positionUs: Long, elapsedRealtimeUs: Long): Long =
        super.getDurationToProgressUs(subtitleTime(positionUs), elapsedRealtimeUs)
}
