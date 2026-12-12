package com.shadow.media

import androidx.compose.runtime.*
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal data class MdcListInfo(
    val id: String, val name: String, val count: Int,
    val revision: Int = 0, val dynamic: Boolean = false, val containsWork: Boolean = false,
)

private fun JSONObject.listInfo() = MdcListInfo(
    getString("id"), getString("name"), getInt("work_count"), getInt("revision"),
    optBoolean("dynamic") || !isNull("filters"), optBoolean("contains_work"),
)

internal suspend fun MdcMediaProvider.listDirectory(modern: Boolean, workId: String? = null): List<MdcListInfo> {
    if (!modern) return playlists().map { MdcListInfo(it.id, it.name, it.workCount) }
    val query = if (workId != null) mapOf("work_id" to workId) else emptyMap()
    val rows = api("catalog/playlist-summaries", query).getJSONArray("items")
    return (0 until rows.length()).map { rows.getJSONObject(it).listInfo() }
}

internal suspend fun MdcMediaProvider.newPlaylist(
    name: String, requestId: String, workId: String? = null, rules: MdcWorkQuery? = null,
): MdcListInfo {
    require(name.isNotBlank() && (workId == null || rules == null))
    val body = JSONObject().put("name", name.trim())
    if (workId != null) body.put("work_ids", org.json.JSONArray().put(workId))
    if (rules != null) body.put("filters", rules.request())
    return api("catalog/playlists", mapOf("compact" to "true", "request_id" to requestId), body = body).listInfo()
}

private fun listPath(id: String): String {
    require(id.matches(Regex("[a-zA-Z0-9_-]{1,100}"))) { "无效片单标识" }
    return "catalog/playlists/$id"
}

internal suspend fun MdcMediaProvider.setMember(list: MdcListInfo, workId: String, present: Boolean): MdcListInfo {
    require(!list.dynamic && list.revision > 0)
    return api(listPath(list.id) + "/membership", body = JSONObject()
        .put("work_id", workId).put("present", present).put("revision", list.revision)).listInfo()
}

internal data class MdcListQuery(val id: String, val text: String, val modern: Boolean)
internal data class MdcListPage(
    val query: MdcListQuery, val name: String, val revision: Int,
    val rows: List<UnifiedMediaItem>, val total: Int, val nextOffset: Int?,
)

@Stable
internal class MdcPlaylistShelf {
    var directory by mutableStateOf<List<MdcListInfo>?>(null)
        private set
    var page by mutableStateOf<MdcListPage?>(null)
        private set
    var generation by mutableIntStateOf(0)
        private set

    fun invalidate(id: String) {
        directory = null
        if (page?.query?.id == id) page = null
        generation++
    }

    suspend fun refreshDirectory(p: MdcMediaProvider, modern: Boolean) {
        val incoming = p.listDirectory(modern)
        currentCoroutineContext().ensureActive()
        directory = incoming
        val old = page ?: return
        if (!modern || incoming.none { it.id == old.query.id && it.revision == old.revision && !it.dynamic }) page = null
    }

    suspend fun loadPage(p: MdcMediaProvider, target: MdcListQuery, append: Boolean = false): Boolean {
        val old = page?.takeIf { it.query == target && append && it.nextOffset != null }
        if (append && old == null) return false
        val (id, text, modern) = target
        if (!modern) {
            val rows = p.playlistWorks(id).distinctBy { it.first }.map { (key, title) ->
                UnifiedMediaItem(MediaKey(p.descriptor.id, key), title, "Movie")
            }
            currentCoroutineContext().ensureActive()
            val title = directory?.find { it.id == id }?.name ?: "片单作品"
            page = MdcListPage(target, title, 0, rows, rows.size, null)
            return false
        }
        suspend fun fetch(previous: MdcListPage?): MdcListPage {
            val query = buildMap {
                put("limit", "48")
                if (text.isNotBlank()) put("q", text)
                if (previous != null) {
                    put("revision", previous.revision.toString())
                    put("offset", previous.nextOffset.toString())
                }
            }
            val response = p.api(listPath(id) + "/page", query)
            val items = response.getJSONArray("items")
            val incoming = (0 until items.length()).map { p.item(items.getJSONObject(it)) }
            val next = response.optInt("next_offset", -1).takeIf { it > (previous?.nextOffset ?: 0) }
            val revision = response.getInt("revision")
            if (previous != null && previous.revision != revision) throw MdcStaleCursorException()
            return MdcListPage(target, response.getString("name"), revision,
                (previous?.rows.orEmpty() + incoming).distinctBy { it.key }, response.getInt("total"), next)
        }
        var restarted = false
        val fresh = try { fetch(old) } catch (e: MdcStaleCursorException) {
            if (old == null) throw e
            restarted = true
            fetch(null)
        }
        currentCoroutineContext().ensureActive()
        if (old != null && page !== old) return true // Membership was edited while the next page loaded.
        page = fresh
        val current = directory?.find { it.id == id }
        if (current?.revision != fresh.revision || text.isBlank() && current.count != fresh.total) directory = null
        return restarted
    }
}
