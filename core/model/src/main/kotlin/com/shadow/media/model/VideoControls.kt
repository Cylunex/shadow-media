package com.shadow.media.model

data class ExternalSubtitle(
    val uri: String,
    val mimeType: String,
    val label: String,
    val requestHeaders: Map<String, String> = emptyMap(),
    val credentialOrigin: String? = null,
    val language: String? = null,
    val forced: Boolean = false,
    val hearingImpaired: Boolean = false,
    val default: Boolean? = null,
    val manualOnly: Boolean = false,
)

fun subtitleMimeType(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
    "srt" -> "application/x-subrip"
    "ass", "ssa" -> "text/x-ssa"
    "vtt" -> "text/vtt"
    else -> null
}

private val subtitleLanguages = java.util.Locale.getISOLanguages().toSet()
private val subtitleLanguageAliases = mapOf(
    "chs" to "zh-Hans", "简中" to "zh-Hans", "简体" to "zh-Hans",
    "cht" to "zh-Hant", "繁中" to "zh-Hant", "繁体" to "zh-Hant",
    "chi" to "zh", "zho" to "zh", "中文" to "zh", "eng" to "en", "jpn" to "ja", "kor" to "ko",
)
private val languageTag = Regex("[a-z]{2}(-[a-z]{4})?(-[a-z]{2})?")

/** Only recognized subtitle tags can follow the complete video stem, including its cut and episode. */
fun companionSubtitle(videoName: String, subtitleName: String, uri: String): ExternalSubtitle? {
    val mime = subtitleMimeType(subtitleName) ?: return null
    val video = videoName.substringBeforeLast('.').lowercase()
    val subtitle = subtitleName.substringBeforeLast('.').lowercase()
    if (video.isBlank() || (subtitle != video && !subtitle.startsWith("$video."))) return null
    var language: String? = null
    var forced = false
    var hearingImpaired = false
    var default: Boolean? = null
    if (subtitle != video) for (tag in subtitle.substring(video.length + 1).replace('_', '-').split('.')) {
        when (tag) {
            "forced" -> forced = true
            "sdh", "cc" -> hearingImpaired = true
            "hi" -> if (language == null) language = "hi" else hearingImpaired = true
            "default" -> default = true
            else -> {
                val code = subtitleLanguageAliases[tag]
                    ?: tag.takeIf { languageTag.matches(it) && it.substringBefore('-') in subtitleLanguages }
                    ?: return null
                if (language == null) language = code
            }
        }
    }
    return ExternalSubtitle(uri, mime, subtitleName, language = language, forced = forced,
        hearingImpaired = hearingImpaired, default = default)
}

fun isCompanionSubtitle(videoName: String, subtitleName: String): Boolean =
    companionSubtitle(videoName, subtitleName, "") != null

fun gestureSeekPosition(positionMs: Long, durationMs: Long, fraction: Float): Long =
    (positionMs + (fraction * 120_000L).toLong()).coerceIn(0, durationMs.coerceAtLeast(0))
