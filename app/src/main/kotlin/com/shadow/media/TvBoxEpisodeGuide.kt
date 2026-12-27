package com.shadow.media

import com.shadow.media.database.MediaHistoryEntity
import com.shadow.media.model.MediaDetail
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem

/** A playlist ID, when present, is the line's identity. Its label may be shared by other playlists. */
private fun UnifiedMediaItem.lineKey() =
    playlistId?.let { "playlist:$it" } ?: subtitle?.takeIf { it.isNotBlank() }?.let { "line:$it" }

private val alternateCut = Regex("导演|加长|删减|重制|未删|特别篇|番外|OVA|SP\\b|director.?s cut|extended|remaster|[上下]部|第[一二三四五六七八九十0-9]+部", RegexOption.IGNORE_CASE)

private val variantLine = Regex("""[季版篇]|[上中下]部|(?:season|vol\.?|part)\s*[._-]?\s*\d|(?<![a-z])s\d""", RegexOption.IGNORE_CASE)
private val namedEpisode = Regex("第[一二三四五六七八九十百千两]+集")

private fun UnifiedMediaItem.distinctCut() = variantLine.containsMatchIn(subtitle.orEmpty()) ||
    alternateCut.containsMatchIn(subtitle.orEmpty()) ||
    alternateCut.containsMatchIn(title.substringAfterLast(" · "))

internal fun tvBoxAlternates(detail: MediaDetail, key: MediaKey): List<UnifiedMediaItem> {
    if (!detail.canSelectTvBoxEpisode) return emptyList()
    val current = detail.children.singleOrNull { it.key == key } ?: return emptyList()
    if (current.season == 0 || current.episodeNumber == 0 || current.distinctCut()) return emptyList()
    val currentLine = current.lineKey() ?: return emptyList()
    val legacy = detail.children.none { it.season != null || it.episodeNumber != null || it.playlistId != null }
    val name = current.title.substringAfterLast(" · ")
    val sizes = detail.children.groupingBy { it.lineKey() }.eachCount()
    val unnumbered = current.episodeNumber == null && (current.season != null || detail.children.none { it.season != null })
    val matches = detail.children.filter { episode ->
        episode.lineKey() != null && !episode.distinctCut() && when {
            current.season != null && current.episodeNumber != null ->
                episode.season == current.season && episode.episodeNumber == current.episodeNumber
            current.season == null && current.episodeNumber != null && current.playlistId == null &&
                detail.children.none { it.season != null || it.playlistId != null } ->
                episode.episodeNumber == current.episodeNumber && episode.title == current.title
            // Old MDC responses have no numbering. Never mix known and unknown seasons.
            unnumbered && name == "正片" -> episode.title == current.title && episode.season == current.season &&
                episode.episodeNumber == null && sizes[episode.lineKey()] == 1
            unnumbered && (current.season != null || legacy) && namedEpisode.matches(name) -> episode.title == current.title && episode.season == current.season &&
                episode.episodeNumber == null
            legacy -> episode.title == current.title
            else -> false
        }
    }.groupBy { it.lineKey() }
    if (matches[currentLine]?.size != 1) return emptyList()
    return matches.values.mapNotNull { it.singleOrNull() }.filterNot { it.key == key }
}

internal val MediaDetail.canSelectTvBoxEpisode: Boolean
    get() = childrenNextPageToken == null && item.canSelectEpisode(children)

/** Pre-pagination MDC exposed a single flat array. A paged playlist must confirm it is complete. */
private fun UnifiedMediaItem.canSelectEpisode(children: List<UnifiedMediaItem>) =
    episodesComplete ?: children.none { it.playlistId != null }

internal data class TvBoxEpisodeGuide(
    val lineChoices: List<MdcTvBoxChoice>,
    val line: String?,
    val episodes: List<UnifiedMediaItem>,
    val target: UnifiedMediaItem?,
    val action: String,
    val needsSelection: Boolean,
)

internal fun tvBoxEpisodeGuide(
    series: UnifiedMediaItem,
    children: List<UnifiedMediaItem>,
    history: List<MediaHistoryEntity>,
    selectedLine: String?,
    canSelect: Boolean = series.canSelectEpisode(children),
): TvBoxEpisodeGuide {
    val records = history.groupBy { MediaKey(it.providerId, it.itemId) }
        .mapValues { (_, rows) -> rows.maxBy { it.lastPlayedAtEpochMs } }
        .filterValues { it.completed || it.positionMs > 0 }
    val groups = children.groupBy { it.lineKey().orEmpty() }
    val labels = groups.mapValues { (_, items) -> items.first().subtitle.orEmpty().ifBlank { "默认线路" } }
    val counts = labels.values.groupingBy { it }.eachCount()
    val ordinals = mutableMapOf<String, Int>()
    val lines = labels.map { (id, name) ->
        val number = ordinals.getOrDefault(name, 0) + 1
        ordinals[name] = number
        MdcTvBoxChoice(id, if (counts[name] == 1) name else "$name ($number)")
    }
    fun lastWatched(items: List<UnifiedMediaItem>) = items
        .filter { it.key in records }
        .maxByOrNull { records.getValue(it.key).lastPlayedAtEpochMs }
    val selected = lines.firstOrNull { it.id == selectedLine } ?: lines.singleOrNull { it.name == selectedLine }
    val missingLine = selectedLine != null && selected == null
    val lineId = selected?.id ?: lastWatched(children)?.let { it.lineKey().orEmpty() } ?: groups.keys.firstOrNull()
    val line = lines.firstOrNull { it.id == lineId }?.name
    val episodes = lineId?.let(groups::get).orEmpty().map { item ->
        val record = records[item.key] ?: return@map item
        item.copy(progressMs = if (record.completed) 0 else record.positionMs.coerceAtLeast(0), played = record.completed)
    }
    val latest = lastWatched(episodes)
    val remaining = if (canSelect && latest?.played == true) episodes.drop(episodes.indexOf(latest) + 1) else emptyList()
    val next = remaining.firstOrNull { !it.played }
    val gap = if (latest == null || next == null) false else {
        val path = listOf(latest) + remaining.take(remaining.indexOf(next) + 1)
        path.zipWithNext().any { (left, right) ->
            val a = left.episodeNumber
            val b = right.episodeNumber
            val season = left.season
            when {
                a == null && b == null && season == right.season -> false
                a == null || b == null || a <= 0 || b <= 0 -> true
                season == right.season -> b != a + 1
                else -> season == null || right.season != season + 1 || b != 1
            }
        }
    }
    val target = when {
        missingLine || gap -> null
        latest != null && !latest.played -> latest
        !canSelect -> null
        latest == null -> episodes.firstOrNull()
        else -> next ?: lastWatched(episodes.filter { !it.played }) ?: latest
    }
    val label = listOfNotNull(target?.season?.let { "第 $it 季" },
        target?.title?.removePrefix(series.title + " · ")).joinToString(" · ")
    val action = when {
        target == null && missingLine -> "原线路已变化，请重新选集"
        target == null && gap -> "分集顺序不连续，请手动选集"
        target == null && !canSelect -> "请手动选集"
        target == null -> "没有可播放分集"
        target.progressMs > 0 -> "继续 $label · ${formatDuration(target.progressMs)}"
        next != null -> "接着看 $label"
        target.played -> "重播 $label"
        else -> "播放 $label"
    }
    return TvBoxEpisodeGuide(lines, line, episodes, target, action, needsSelection = !canSelect || missingLine || gap)
}
