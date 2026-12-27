package com.shadow.media

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import androidx.media3.common.Player
import com.shadow.media.database.LocalMediaStateRepository
import com.shadow.media.model.BrowseRequest
import com.shadow.media.model.EmbySession
import com.shadow.media.model.MediaFilter
import com.shadow.media.model.MediaItem
import com.shadow.media.model.mergeContinueAndNextUp
import com.shadow.media.model.scopedContentId
import com.shadow.media.network.EmbyRepository
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID

/** Module history is account-scoped. Only the shared history page spans saved accounts. */
internal fun followingAccounts(module: MediaModule?, state: MainUiState): List<EmbySession> = when (module) {
    MediaModule.VIDEO -> listOfNotNull(state.session)
    null -> (listOfNotNull(state.session) + state.savedSessions).distinctBy { it.providerId }
    else -> emptyList()
}

internal suspend fun loadFollowingEpisodes(
    account: EmbySession,
    repository: EmbyRepository,
    local: LocalMediaStateRepository,
    marks: EpisodeWatchMarks? = null,
): List<MediaItem> {
    val next = repository.nextUp(account)
    if (next.none { it.nextUp }) return emptyList()
    val resume = repository.browse(account, BrowseRequest(
        "", setOf("Episode"), filter = MediaFilter.RESUMABLE, limit = 200,
    )).items
    val candidates = mergeContinueAndNextUp(resume + next.filter { !it.nextUp && it.playbackPositionTicks > 0 }, next)
        .filter { it.nextUp }
    val started = local.startedVideoIds(account.providerId, candidates.map { it.id })
    return candidates.filterNot { it.id in started && marks?.read(episodeMarkKey(account.providerId, it)) == null }
}

/** Prefer a complete episode identity. An unnumbered item can only match itself. */
internal fun episodeMarkKey(providerId: String, item: MediaItem): String {
    val series = item.seriesId
    val season = item.seasonNumber
    val episode = item.episodeNumber
    return if (!series.isNullOrBlank() && season != null && season >= 0 && episode != null && episode > 0)
        scopedContentId(providerId, "episode", series, season.toString(), episode.toString())
    else scopedContentId(providerId, "item", item.id)
}

/** Local marks are independent of resume position. A new operation invalidates any older EOF. */
internal class EpisodeWatchMarks(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("following_episode_marks", Context.MODE_PRIVATE)
    fun read(key: String): String? = prefs.getString(key, null)
    fun watched(key: String): Boolean = read(key)?.startsWith("seen:") == true

    fun mark(key: String, watched: Boolean) = synchronized(prefs) {
        markAll(listOf(key), watched)
    }

    fun markEpisodes(provider: String, items: Collection<MediaItem>, watched: Boolean) {
        val rows = items.filter { it.type == "Episode" && it.id.isNotBlank() }.associateBy { episodeMarkKey(provider, it) }
        markAll(rows.keys, watched, rows)
    }

    // Keep the latest intent per stable key until a provider can acknowledge its exact operation.
    // The episode metadata lets the user undo an offline change after Next Up drops that card.
    fun markAll(keys: Collection<String>, watched: Boolean, rows: Map<String, MediaItem> = emptyMap()) = synchronized(prefs) {
        prefs.edit {
            for (key in keys.distinct()) {
                val previous = read(key)
                val row = rows[key]
                val unchanged = previous != null && this@EpisodeWatchMarks.watched(key) == watched
                if (unchanged && (row == null || prefs.contains("operation.$key"))) continue
                val status = if (watched) "seen" else "unseen"
                val operation = if (unchanged) requireNotNull(previous).substringAfter(':') else UUID.randomUUID().toString()
                putString(key, "$status:$operation")
                val pending = JSONObject().put("operation", operation).put("watched", watched)
                if (row != null) pending.put("item", JSONObject().put("id", row.id).put("name", row.name)
                    .put("series", row.seriesId).put("seriesName", row.seriesName).put("season", row.seasonNumber)
                    .put("number", row.episodeNumber).put("duration", row.runTimeTicks).put("air", row.premiereDate))
                putString("operation.$key", pending.toString())
            }
        }
    }

    fun localEpisodes(provider: String): List<MediaItem> {
        val prefix = "operation." + scopedContentId(provider)
        val entries = prefs.all
        return entries.mapNotNull { (key, value) ->
            if (!key.startsWith(prefix)) return@mapNotNull null
            runCatching {
                val operation = JSONObject(value as String)
                val row = operation.getJSONObject("item")
                val watched = operation.getBoolean("watched")
                val item = MediaItem(row.getString("id"), row.getString("name"), "Episode", row.optString("seriesName"),
                    row.optInt("season").takeUnless { row.isNull("season") }, row.optInt("number").takeUnless { row.isNull("number") },
                    row.optLong("duration").takeIf { it > 0 }, 0L, watched, false,
                    seriesId = row.optString("series"), premiereDate = row.optString("air"))
                val id = episodeMarkKey(provider, item)
                val status = if (watched) "seen" else "unseen"
                item.takeIf { key == "operation.$id" && entries[id] == "$status:" + operation.getString("operation") }
            }.getOrNull()
        }
    }

    fun finish(key: String, initialMark: String?, item: MediaItem? = null) = synchronized(prefs) {
        if (read(key) == initialMark) markAll(listOf(key), true, if (item == null) emptyMap() else mapOf(key to item))
    }
}

@Composable
internal fun ObserveFollowingCompletion(providerId: String, item: MediaItem, player: Player, confirmed: () -> Boolean) {
    if (item.type != "Episode" || item.id.isBlank()) return
    val context = LocalContext.current
    val marks = remember(context) { EpisodeWatchMarks(context) }
    val current by rememberUpdatedState(confirmed)
    val key = episodeMarkKey(providerId, item)
    DisposableEffect(player, key) {
        val initial = marks.read(key)
        var active = true
        fun finish() {
            if (!active || !current()) return
            active = false
            marks.finish(key, initial, item)
        }
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) finish()
            }
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) finish()
            }
        }
        player.addListener(listener)
        onDispose { active = false; player.removeListener(listener) }
    }
}

internal fun episodeHasAired(value: String?, today: LocalDate): Boolean {
    if (value.isNullOrBlank()) return false
    return try {
        if (value.length == 10) !LocalDate.parse(value).isAfter(today)
        else !OffsetDateTime.parse(value).toInstant().isAfter(java.time.Instant.now())
    } catch (_: java.time.DateTimeException) { false }
}

internal fun episodeAirDate(value: String?, zone: ZoneId = ZoneId.systemDefault()): LocalDate? {
    if (value.isNullOrBlank()) return null
    return runCatching {
        if (value.length == 10) LocalDate.parse(value)
        else OffsetDateTime.parse(value).atZoneSameInstant(zone).toLocalDate()
    }.getOrNull()
}

internal enum class FollowingFilter(val label: String) {
    PENDING("待看"), THIS_WEEK("本周播出"), WATCHED("已看")
}

internal data class FollowingEpisode(
    val account: EmbySession, val item: MediaItem, val key: String, val watched: Boolean, val date: LocalDate?,
)

internal fun followingRows(
    items: List<Pair<EmbySession, MediaItem>>, marks: EpisodeWatchMarks, filter: FollowingFilter,
    today: LocalDate = LocalDate.now(),
): List<FollowingEpisode> {
    val episodes = items.map { (account, item) ->
        val key = episodeMarkKey(account.providerId, item)
        FollowingEpisode(account, item, key, if (marks.read(key) == null) item.played else marks.watched(key), episodeAirDate(item.premiereDate))
    }.distinctBy { it.key }
    return when (filter) {
        FollowingFilter.PENDING -> episodes.filterNot { it.watched }
        FollowingFilter.WATCHED -> episodes.filter { it.watched }
        FollowingFilter.THIS_WEEK -> {
            val monday = today.with(DayOfWeek.MONDAY)
            val week = monday..monday.plusDays(6)
            episodes.filter { it.date != null && it.date in week }.sortedBy { it.date }
        }
    }
}
