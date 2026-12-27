package com.shadow.media

import android.content.Context
import androidx.core.content.edit
import com.shadow.media.library.LibraryRepository
import com.shadow.media.model.scopedContentId
import com.shadow.media.model.videoCompleted
import org.json.JSONObject

/** A ticket is transient. Reissue only an explicit, stable selection against the current card. */
internal class QueueResume(context: Context, provider: MdcMediaProvider, card: QueueCard) {
    private val prefs = context.applicationContext.getSharedPreferences("queue_selection_v1", Context.MODE_PRIVATE)
    private val key = with(provider.connection) {
        LibraryRepository.digest(scopedContentId(id, url, username, oidcIssuer, oidcSubject, card.key))
    }
    private val choiceKey = "choice.$key"

    fun last(): QueueChoice? = prefs.getString(choiceKey, null)?.let { raw ->
        runCatching { JSONObject(raw).queueChoice().copy(label = "上次手选分集") }.getOrNull()
    }

    fun presented(result: QueuePlayback) {
        val request = result.requested
        if (request == null || request.expandsTo(result.selected)) {
            prefs.edit { remove(choiceKey) }
            return
        }
        if (!request.matches(result.selected)) return
        val selected = result.selected
        if (selected.playlist == null && !result.confirmed) return
        val stable = Regex("[a-zA-Z0-9_.-]{1,256}")
        if (!stable.matches(selected.id) || selected.playlist?.let { !stable.matches(it) } == true) return
        val choice = JSONObject().put("id", selected.id).put("playlistId", selected.playlist)
            .put("season", selected.season).put("episodeNumber", selected.number)
        prefs.edit { putString(choiceKey, choice.toString()) }
    }

    private fun positionKey(result: QueuePlayback): String? {
        val choice = result.selected
        if (!result.confirmed || choice.season == null || choice.number == null || choice.season <= 0 || choice.number <= 0 ||
            choice.playlist == null || result.streams.first().second.sourceId.startsWith("mdc-tvbox:")) return null
        return "point." + LibraryRepository.digest(scopedContentId(key, choice.playlist, choice.id,
            choice.season.toString(), choice.number.toString()))
    }

    fun position(result: QueuePlayback): Long = positionKey(result)?.let { prefs.getLong(it, 0L) } ?: 0L

    fun save(result: QueuePlayback, point: QueuePosition, ended: Boolean) {
        val id = positionKey(result) ?: return
        if (!ended && (point.durationMs == null || point.positionMs < 0)) return
        if (videoCompleted(point.positionMs, point.durationMs, ended)) prefs.edit { remove(id) }
        else prefs.edit { putLong(id, point.positionMs) }
    }
}
