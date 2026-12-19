package com.shadow.media

import com.shadow.media.model.ExternalMediaEntry
import org.json.JSONArray
import org.json.JSONObject

internal data class QueueCard(
    val site: String, val id: String, val ticket: String, val title: String, val source: String,
) {
    val key get() = "$site:$id"
}
internal data class QueuePage(val items: List<QueueCard>, val next: String?, val failures: Int)
internal data class QueueChoice(val id: String, val playlist: String?, val label: String)
internal data class QueuePlayback(
    val choices: List<QueueChoice>, val selected: QueueChoice, val streams: List<Pair<String, ExternalMediaEntry>>,
)

private fun JSONArray.rows() = (0 until length()).map { getJSONObject(it) }
private fun JSONObject.optional(key: String) = if (isNull(key)) null else getString(key).takeIf(String::isNotBlank)

internal suspend fun MdcMediaProvider.queuePage(
    seed: Int, cursor: String?, workId: String? = null, libraryOnly: Boolean = false,
    query: String = "",
): QueuePage {
    val body = JSONObject().put("seed", seed).put("cursor", cursor).put("workId", workId)
        .put("mode", if (libraryOnly) "library" else "mixed").put("limit", 12)
    if (workId == null && query.isNotBlank()) body.put("query", query.trim())
    val payload = api("swipe/queue/page", body = body)
    val cards = payload.getJSONArray("items").rows().map { row ->
        QueueCard(row.getString("site"), row.getString("id"), row.getString("ticket"),
            row.getString("title"), row.optional("siteName") ?: row.getString("site"))
    }
    return QueuePage(cards.distinctBy { it.key }, payload.optional("nextCursor")?.takeUnless { it == cursor },
        payload.optJSONArray("failures")?.length() ?: 0)
}

private fun JSONObject.choice(): QueueChoice {
    val label = listOfNotNull(optional("line"), optional("title")).joinToString(" · ")
    return QueueChoice(getString("id"), optional("playlistId"), label)
}

internal suspend fun MdcMediaProvider.queueResolve(
    card: QueueCard, choice: QueueChoice? = null, refresh: Boolean = false,
): QueuePlayback {
    val body = JSONObject().put("site", card.site).put("ticket", card.ticket)
        .put("reason", if (refresh) "refresh" else "play")
    if (choice != null) body.put("selection", JSONObject().put("id", choice.id).put("playlistId", choice.playlist))
    val response = api(if (card.site == "queue") "swipe/queue/resolve" else "swipe/resolve", body = body)
    val selected = response.getJSONObject("chosen").choice()
    val streams = response.getJSONArray("qualities").rows().map { row ->
        val candidate = swipeStream(row.getString("url"), row.getString("mime_type"))
        val entry = ExternalMediaEntry(
            id = "${card.key}:${selected.playlist.orEmpty()}:${selected.id}", sourceId = descriptor.id,
            title = card.title, url = candidate.url, requestHeaders = candidate.requiredHeaders,
            credentialOrigin = candidate.credentialOrigin, mimeType = candidate.mimeType,
        )
        row.getString("label") to entry
    }
    check(streams.isNotEmpty()) { "没有可播放的线路" }
    return QueuePlayback(response.getJSONArray("episodes").rows().map { it.choice() }, selected, streams)
}
