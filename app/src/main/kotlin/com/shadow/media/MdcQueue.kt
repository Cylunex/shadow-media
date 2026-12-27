package com.shadow.media

import com.shadow.media.model.ExternalMediaEntry
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

private fun JSONArray.rows() = (0 until length()).map { getJSONObject(it) }
private fun JSONObject.optional(key: String) = if (isNull(key)) null else getString(key).takeIf(String::isNotBlank)

private val watchHost = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}""")
private val sourceIdPart = Regex("[a-zA-Z0-9_-]+")

/** The service binds a watch page to a ticket. Only hand a canonical, credential-free URL to Android. */
internal fun checkedQueuePage(raw: String): HttpUrl {
    require(raw.length in 1..8192)
    val page = requireNotNull(raw.toHttpUrlOrNull()) { "原站地址无效" }
    val host = page.host
    require(host.length <= 253 && watchHost.matches(host) && !host.endsWith(".localhost") &&
        !host.endsWith(".local") && !host.endsWith(".internal"))
    require(raw == "https://$host${page.encodedPath}" && page.encodedPath != "/" &&
        page.pathSegments.none { segment ->
            segment.any { it.isISOControl() || it in "\\/?#" }
        }) { "原站地址无效" }
    return page
}

private fun QueueCard.directPage(raw: String): HttpUrl {
    val page = checkedQueuePage(raw)
    val path = page.encodedPath
    require(sourceIdPart.matches(id) && (
        path == "/videos/$id" || path == "/video-$id.htm" || path == "/video.$id" || path.startsWith("/video.$id/")
    )) { "原站地址与当前卡片不一致" }
    return page
}

internal suspend fun MdcMediaProvider.queuePage(
    seed: Int, cursor: String?, workId: String? = null, libraryOnly: Boolean = false,
    query: String = "",
): QueuePage {
    val body = JSONObject().put("seed", seed).put("cursor", cursor).put("workId", workId)
        .put("mode", if (libraryOnly) "library" else "mixed").put("limit", 12)
    if (workId == null && query.isNotBlank()) body.put("query", query.trim())
    if ("swipe_feed_retries_v1" in features()) body.put("retryPages", true)
    val payload = api("swipe/queue/page", body = body)
    val cards = payload.getJSONArray("items").rows().map { row ->
        QueueCard(row.getString("site"), row.getString("id"), row.getString("ticket"),
            row.getString("title"), row.optional("siteName") ?: row.getString("site"),
            row.optInt("season", -1).takeIf { it >= 0 })
    }
    val retries = payload.optJSONArray("retries")?.rows().orEmpty().mapNotNull { row ->
        if (!row.optBoolean("retryable", true) || row.optString("stage", "page") != "page") return@mapNotNull null
        val site = row.optional("site") ?: return@mapNotNull null
        val token = row.optional("cursor")?.takeUnless { it == cursor } ?: return@mapNotNull null
        QueueRetry(site, row.optional("name") ?: site, token)
    }.distinctBy { it.site }
    return QueuePage(cards.distinctBy { it.key },
        payload.optional("nextCursor")?.takeUnless { it == cursor || !payload.optBoolean("hasMore", true) },
        payload.optJSONArray("failures")?.length() ?: 0, retries, payload.optJSONArray("stops")?.length() ?: 0)
}

internal fun JSONObject.queueChoice(): QueueChoice {
    val season = optInt("season", -1).takeIf { it >= 0 }
    val number = optInt("episodeNumber", -1).takeIf { it >= 0 }
    val label = listOfNotNull(optional("line"), season?.let { "第 $it 季" }, optional("title")).joinToString(" · ")
    return QueueChoice(getString("id").also { require(it.isNotBlank()) }, optional("playlistId"), label, season, number)
}

internal suspend fun MdcMediaProvider.queueResolve(
    card: QueueCard, choice: QueueChoice? = null, refresh: Boolean = false,
): QueuePlayback {
    val body = JSONObject().put("site", card.site).put("ticket", card.ticket)
        .put("reason", if (refresh) "refresh" else "play")
    if (choice != null) {
        body.put("selection", JSONObject().put("id", choice.id).put("playlistId", choice.playlist))
        if ((card.site.startsWith("tvbox:") || card.site == "queue") && "tvbox_playback_policy_v1" in features())
            body.put("policy", "locked")
    }
    val tube = card.site.startsWith("tube:") && card.site.length > 5
    val response = try {
        api(if (card.site == "queue") "swipe/queue/resolve" else "swipe/resolve", body = body)
    } catch (e: MdcOfficialPageException) {
        if (!tube) throw e
        val main = QueueChoice("main", null, "正片")
        require(choice == null || main.matches(choice))
        return QueuePlayback(listOf(main), main, emptyList(), choice, officialPage = card.directPage(e.page))
    }
    val choices = response.getJSONArray("episodes").rows().map { it.queueChoice() }
    require(choices.distinctBy { it.playlist to it.id }.size == choices.size) { "分集标识重复，请刷新列表" }
    val tvBox = card.site.startsWith("tvbox:")
    val actual = if (tvBox) response.optional("actual_source_id") else null
    val reported = response.optJSONObject("chosen")?.queueChoice()
    require(response.isNull("chosen") || reported != null)
    val selected = reported ?: actual?.let { id -> choices.singleOrNull { it.id == id } }
        ?: choice ?: choices.singleOrNull() ?: error("未能确认分集，请重新选择")
    require(actual == null || actual == selected.id) { "实际线路与返回分集不一致" }
    if (choices.isNotEmpty()) require(choices.count { it.matches(selected) } == 1) { "分集列表已变化" }
    val expanded = card.site == "queue" && choice?.expandsTo(selected) == true
    if ((tvBox || card.site == "queue") && choice != null)
        require(response.optional("requested_episode_id")?.let { it == choice.id || expanded && it == selected.id } != false)
    if (choice != null) require(selected.matches(choice) || expanded) { "所选线路不可用，请重新选择分集" }
    if (card.season != null && selected.season != null) require(card.season == selected.season) {
        "分季信息已变化，请重新选择"
    }
    if (tvBox) require(listOf(card.site.removePrefix("tvbox:"), card.id, selected.id).all {
        it != "null" && sourceIdPart.matches(it)
    }) { "影视仓返回了无效分集" }
    val qualities = response.getJSONArray("qualities")
    if (qualities.length() == 0) {
        require(reported != null && choices.isNotEmpty())
        require(card.site == "queue" && selected.id.startsWith("site-") ||
            tube && selected.id == "main" && selected.playlist == null)
        val page = checkedQueuePage(response.opt("official_page") as? String ?: error("没有可播放的线路"))
        if (tube) require(sourceIdPart.matches(card.id) && page.encodedPath == "/videos/${card.id}")
        return QueuePlayback(choices, selected, emptyList(), choice, officialPage = page)
    }
    val confirmed = when {
        tvBox -> actual != null
        card.site == "queue" && selected.id.startsWith("site-") -> response.optional("actual_source_id") != null
        else -> reported != null
    }
    val subtitles = queueSubtitles(card, selected, response)
    val streams = qualities.rows().map { row ->
        if (tvBox) require(row.optional("source_id")?.let { it == selected.id } != false)
        val candidate = swipeStream(row.getString("url"), row.getString("mime_type"))
        val entry = ExternalMediaEntry(
            id = if (tvBox) "${card.site.removePrefix("tvbox:")}:${card.id}:${selected.id}"
                else com.shadow.media.model.scopedContentId(card.key, selected.playlist.orEmpty(), selected.id),
            sourceId = if (tvBox) "mdc-tvbox:${connection.id}" else descriptor.id,
            title = card.title, url = candidate.url, requestHeaders = candidate.requiredHeaders,
            credentialOrigin = candidate.credentialOrigin, mimeType = candidate.mimeType,
            lineConfirmed = confirmed,
            subtitles = subtitles,
        )
        row.getString("label") to entry
    }
    return QueuePlayback(choices, selected, streams, choice, confirmed, response.optional("fallback_reason"),
        response.optional("attempt_id"))
}
