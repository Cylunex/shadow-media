package com.shadow.media

import com.shadow.media.model.MediaDetail
import com.shadow.media.model.MediaKey
import com.shadow.media.model.PlayMethod
import com.shadow.media.model.PlaybackCandidate
import com.shadow.media.model.ProviderCapability
import com.shadow.media.model.ProviderDescriptor
import com.shadow.media.model.ProviderKind
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.model.UnifiedMediaPage
import com.shadow.media.model.UnifiedPlaybackRequest
import com.shadow.media.provider.MediaProvider
import com.shadow.media.provider.ProviderBrowseRequest
import com.shadow.media.provider.ProviderSearchRequest
import com.shadow.media.provider.ProviderSection
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal suspend fun <T> Semaphore.requestSite(block: suspend () -> T): T? = withPermit {
    try {
        withTimeoutOrNull(12_000) { block() }
    } catch (e: CancellationException) {
        currentCoroutineContext().ensureActive()
        null
    } catch (_: Exception) {
        null
    }
}

internal data class ResolvedEpisode(
    val key: MediaKey,
    val candidate: PlaybackCandidate,
    val failed: Set<String>,
    val requested: MediaKey,
    val confirmed: Boolean,
    val line: String?,
    val fallbackReason: String?,
    val attemptId: String?,
    val playlistId: String? = null,
) {
    fun description(preference: String?) = when {
        !confirmed -> "线路未确认"
        key != requested -> "已切至 ${line ?: "备用线路"} · 原线路不可用"
        else -> line ?: preference ?: "已确认线路"
    }
}
internal data class MdcTvBoxChoice(val id: String, val name: String)
internal data class MdcTvBoxGroup(val id: String, val name: String, val sites: List<String>)

internal data class TvBoxSelection(val key: MediaKey, val confirmed: Boolean, val playlist: String?)

/** Native /watch and /resolve use episode IDs, unlike the aggregate queue's site IDs. */
internal fun decodeTvBoxSelection(
    key: MediaKey, body: JSONObject, locked: Boolean, playlist: String? = null,
): TvBoxSelection {
    val episode = key.itemId.substringAfterLast(':')
    val chosen = body.optJSONObject("chosen")
    require(body.isNull("chosen") || chosen != null)
    fun JSONObject.idField(field: String): String? {
        if (isNull(field)) return null
        val value = opt(field) as? String
        require(value != null && value != "null" && Regex("[a-zA-Z0-9_-]+").matches(value)) { "影视仓返回了无效分集" }
        return value
    }
    val reported = body.idField("actual_source_id")
    val actual = chosen?.let { requireNotNull(it.idField("id")) } ?: reported
    require(body.idField("requested_episode_id")?.let { it == episode } != false)
    require(reported == null || reported == actual)
    check(!locked || actual == null || actual == episode) { "原线路不可用，请重新选择" }
    val list = chosen?.idField("playlist_id") ?: chosen?.idField("playlistId")
    if (actual == null || actual == episode) require(playlist == null || list == null || playlist == list) { "播放列表已变更" }
    val selected = if (actual == null) key else key.copy(itemId = key.itemId.substringBeforeLast(':') + ":" + actual)
    return TvBoxSelection(selected, reported != null, list ?: playlist?.takeIf { selected == key })
}

internal class MdcTvBoxProvider(val mdc: MdcMediaProvider) : MediaProvider {
    override val descriptor = ProviderDescriptor(
        id = "mdc-tvbox:${mdc.connection.id}",
        name = "${mdc.connection.name} · TVBox",
        kind = ProviderKind.DECLARATIVE_HTTP,
        capabilities = setOf(ProviderCapability.BROWSE, ProviderCapability.SEARCH,
            ProviderCapability.DETAIL, ProviderCapability.PLAYBACK),
    )
    val connection get() = mdc.connection
    val includeInSearch get() = mdc.connection.includeInSearch

    internal suspend fun features(): Set<String> = mdc.features()

    internal suspend fun supported(): Boolean = "tvbox_v1" in features()

    suspend fun groups(): List<MdcTvBoxGroup> {
        if ("tvbox_groups" !in features()) return emptyList()
        val choices = mdc.api("tvbox/groups").getJSONArray("items")
        return (0 until choices.length()).map { index ->
            val row = choices.getJSONObject(index)
            val members = row.getJSONArray("site_ids")
            MdcTvBoxGroup(row.getString("id"), row.getString("name"),
                (0 until members.length()).map(members::getString))
        }
    }

    suspend fun sites(): List<MdcTvBoxChoice> = choices(mdc.api("tvbox/sites"))

    suspend fun categories(site: String): List<MdcTvBoxChoice> = choices(mdc.api("tvbox/sites/$site/categories"))

    suspend fun items(site: String, category: String, page: String, query: String = ""): UnifiedMediaPage =
        parsePage(mdc.api("tvbox/sites/$site/items", mapOf("category" to category, "page" to page, "q" to query.trim().take(200))
            .filterValues(String::isNotBlank)))

    override suspend fun home(): List<ProviderSection> = emptyList()

    override suspend fun browse(request: ProviderBrowseRequest): UnifiedMediaPage {
        val site = sites().firstOrNull() ?: return UnifiedMediaPage(emptyList())
        return items(site.id, "", request.pageToken ?: "1")
    }

    override suspend fun search(request: ProviderSearchRequest): UnifiedMediaPage {
        if (request.query.isBlank() || !supported()) return UnifiedMediaPage(emptyList())
        return searchGroup(request.query, request.pageToken ?: "1", "")
    }

    suspend fun searchGroup(query: String, page: String, group: String): UnifiedMediaPage =
        parsePage(mdc.api("tvbox/search", mapOf("q" to query.trim().take(200), "page" to page, "group_id" to group)
            .filterValues(String::isNotBlank)))

    suspend fun searchSites(sites: List<MdcTvBoxChoice>, query: String, page: String,
        cursors: MdcSiteCursors = MdcSiteCursors(), onPartial: (UnifiedMediaPage) -> Unit): UnifiedMediaPage = coroutineScope {
        val limit = Semaphore(4)
        val completed = Channel<Pair<MdcSiteCursors.Request, UnifiedMediaPage?>>(Channel.UNLIMITED)
        val requests = cursors.requests(sites, page)
        requests.forEach { request -> launch {
            val result = limit.requestSite { items(request.site.id, "", request.page.toString(), query) }
            completed.send(request to result)
        } }
        val hits = linkedMapOf<MediaKey, UnifiedMediaItem>()
        val failed = linkedSetOf<String>()
        val pending = mutableListOf<MdcSiteCursors.Request>()
        fun snapshot() = UnifiedMediaPage(hits.values.toList(), failedSources = failed.toList())
        repeat(requests.size) {
            val (request, result) = completed.receive()
            result?.items?.forEach { hits[it.key] = it }
            if (result == null || result.failedSources.isNotEmpty()) {
                if (result == null) failed += request.site.name else failed += result.failedSources
                pending += request.copy(failedBatch = page)
            } else {
                val next = result.nextPageToken?.toIntOrNull()
                if (next != null && next > request.page) pending += request.copy(page = next, failedBatch = null)
            }
            onPartial(snapshot())
        }
        ensureActive()
        cursors.complete(page, requests, pending)
        snapshot().copy(nextPageToken = cursors.next)
    }

    override suspend fun detail(key: MediaKey): MediaDetail {
        val target = target(key)
        val body = mdc.api(target.path)
        val episodes = body.getJSONArray("episodes")
        val unsafe = (0 until episodes.length()).any {
            val row = episodes.getJSONObject(it)
            row.optBoolean("truncated_line") || row.optBoolean("truncatedLine") ||
                row.optBoolean("ambiguous_line") || row.optBoolean("ambiguousLine")
        }
        val parent = card(body).copy(episodesComplete = if (unsafe) false else body.episodesComplete())
        val requestedSeries = if (target.episode == null) key.itemId else key.itemId.substringBeforeLast(':')
        require(parent.key.itemId == requestedSeries) { "影视仓返回了其他作品" }
        val children = (0 until episodes.length()).map { index ->
            val episode = episodes.getJSONObject(index)
            UnifiedMediaItem(
                MediaKey(descriptor.id, "${parent.key.itemId}:${episode.getString("id")}"),
                "${parent.title} · ${episode.getString("title")}",
                "Episode",
                subtitle = (episode.opt("line") as? String).orEmpty().trim(),
                season = episode.optString("season").toIntOrNull()?.takeIf { it >= 0 },
                episodeNumber = sequenceOf("number", "episode_number", "episodeNumber")
                    .firstNotNullOfOrNull { episode.optString(it).toIntOrNull()?.takeIf { n -> n >= 0 } },
                playlistId = ((episode.opt("playlist_id") as? String) ?: (episode.opt("playlistId") as? String))
                    ?.takeIf { it.isNotBlank() },
            )
        }
        require(children.distinctBy { it.key }.size == children.size) { "影视仓返回了重复的分集标识" }
        if (target.episode != null) return MediaDetail(
            requireNotNull(children.firstOrNull { it.key == key }) { "分集或线路已变更" },
        )
        return MediaDetail(parent, children = children)
    }

    suspend fun alternateEpisodes(key: MediaKey): List<MediaKey> {
        val parent = MediaKey(descriptor.id, key.itemId.substringBeforeLast(':'))
        return tvBoxAlternates(detail(parent), key).map { it.key }
    }

    private fun JSONObject.episodesComplete(): Boolean? {
        fun JSONObject.complete(): Boolean? {
            if (optBoolean("truncated") || optBoolean("has_more") || optBoolean("hasMore") ||
                listOf("next", "next_page", "next_cursor", "nextCursor").any { !isNull(it) && optString(it).isNotBlank() }
            ) return false
            return listOf("episodes_complete", "episodesComplete", "complete", "isComplete")
                .filterNot { isNull(it) }.takeIf { it.isNotEmpty() }?.all { optBoolean(it) }
                ?: true.takeIf { opt("truncated") == false }
        }
        val overall = complete()
        val playlists = optJSONArray("playlists") ?: return overall
        val statuses = (0 until playlists.length()).map { playlists.optJSONObject(it)?.complete() }
        return when {
            overall == false || false in statuses -> false
            overall == true || statuses.isNotEmpty() && statuses.all { it == true } -> true
            else -> null
        }
    }

    suspend fun resolveEpisode(request: UnifiedPlaybackRequest, failedItems: Set<String>, switchLines: Boolean,
        retryCurrent: Boolean = false, playlistId: String? = null): ResolvedEpisode {
        val failed = failedItems.toMutableSet()
        var lastError: Exception? = null
        suspend fun tryLine(key: MediaKey, playlist: String? = playlistId): ResolvedEpisode? = try {
            val resolved = resolveLine(key, locked = !switchLines || failed.isNotEmpty(), playlist = playlist)
            check(resolved.key.itemId !in failed || retryCurrent && resolved.key == request.key && key == request.key) {
                "服务端返回了已失败的线路"
            }
            if (resolved.key != key) failed += key.itemId
            resolved.copy(requested = request.key, failed = failed.toSet())
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failed += key.itemId; lastError = e; null }

        if (request.key.itemId !in failed) tryLine(request.key)?.let { return it }
        if (switchLines) {
            val alternatives = try {
                val parent = request.key.copy(itemId = request.key.itemId.substringBeforeLast(':'))
                tvBoxAlternates(detail(parent), request.key)
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { lastError = e; emptyList() }
            alternatives.filter { it.key.itemId !in failed }.forEach { tryLine(it.key, it.playlistId)?.let { line -> return line } }
        }
        if (retryCurrent) tryLine(request.key)?.let { return it }
        throw lastError ?: IllegalStateException("本集可用线路已尝试完毕")
    }

    override suspend fun resolve(request: UnifiedPlaybackRequest): List<PlaybackCandidate> =
        listOf(resolveLine(request.key, locked = false).candidate)

    private suspend fun resolveLine(key: MediaKey, locked: Boolean, playlist: String? = null): ResolvedEpisode {
        val target = target(key)
        val episode = requireNotNull(target.episode) { "请先选择分集" }
        val selection = JSONObject().put("episode_id", episode)
        val features = features()
        if ("tvbox_playback_policy_v1" in features) {
            playlist?.takeIf { Regex("[a-f0-9]{32}").matches(it) }?.let { selection.put("playlist_id", it) }
            if (locked) selection.put("policy", "locked")
        }
        val proxy = "tvbox_stream" in features
        val body = mdc.api(target.path + if (proxy) "/watch" else "/resolve", body = selection)
        val chosen = body.optJSONObject("chosen")
        val actual = decodeTvBoxSelection(key, body, locked, playlist)
        if (actual.key != key) {
            val parent = key.copy(itemId = key.itemId.substringBeforeLast(':'))
            val details = detail(parent)
            val source = details.children.singleOrNull { it.key == key }
            require(source != null && (playlist == null || source.playlistId == playlist)) { "原分集已变化，请重新选择" }
            val alternative = tvBoxAlternates(details, key).singleOrNull { it.key == actual.key }
            require(alternative != null && (actual.playlist == null || alternative.playlistId == actual.playlist) &&
                (chosen == null || chosen.isNull("season") || chosen.optInt("season", -1) == alternative.season) &&
                (chosen == null || chosen.isNull("number") || chosen.optInt("number", -1) == alternative.episodeNumber)) {
                "备用线路无法核实为同一集，请重新选集"
            }
        }
        val candidate = if (proxy) mdc.tvboxStream(body.getString("url"), body.getString("mime_type")) else directStream(body)
        return ResolvedEpisode(actual.key, candidate, emptySet(), key, actual.confirmed,
            (chosen?.opt("line") as? String)?.takeIf(String::isNotBlank),
            body.opt("fallback_reason") as? String, body.opt("attempt_id") as? String, actual.playlist)
    }

    private fun directStream(body: JSONObject): PlaybackCandidate {
        val url = body.getString("url").toHttpUrl()
        require(url.username.isEmpty() && url.password.isEmpty()) { "播放地址格式无效" }
        val values = body.getJSONObject("headers")
        val headers = listOf("Referer", "Origin", "User-Agent").filter(values::has).associateWith(values::getString)
        return PlaybackCandidate(
            url.toString(), PlayMethod.DIRECT_PLAY, headers, mimeType = body.getString("mime_type"),
        )
    }

    private fun target(key: MediaKey): Target {
        require(key.providerId == descriptor.id)
        val segments = key.itemId.split(':')
        require(segments.size in 2..3 && segments.all { SAFE_ID.matches(it) })
        return Target("tvbox/sites/${segments[0]}/items/${segments[1]}", segments.getOrNull(2))
    }

    private fun choices(body: JSONObject): List<MdcTvBoxChoice> {
        val items = body.getJSONArray("items")
        return (0 until items.length()).map {
            val row = items.getJSONObject(it)
            MdcTvBoxChoice(row.getString("id"), row.getString("name"))
        }
    }

    private fun parsePage(body: JSONObject): UnifiedMediaPage {
        val rows = body.getJSONArray("items")
        val failures = body.optJSONArray("failures")?.let { names ->
            (0 until names.length()).map(names::getString).distinct()
        }.orEmpty()
        return UnifiedMediaPage(
            failedSources = failures,
            items = (0 until rows.length()).map { card(rows.getJSONObject(it)) },
            nextPageToken = body.optInt("next_page").takeIf { it > 0 }?.toString(),
        )
    }

    private fun card(body: JSONObject): UnifiedMediaItem = UnifiedMediaItem(
        MediaKey(descriptor.id, "${body.getString("site_id")}:${body.getString("id")}"),
        body.getString("title"), "Series", overview = body.optString("overview"),
        year = body.optString("year").toIntOrNull(),
        subtitle = body.optString("remarks").takeIf { it.isNotBlank() },
        posterUrl = if (body.optBoolean("image")) connection.base().newBuilder()
            .addPathSegments("api/media/v1/tvbox/sites").addPathSegment(body.getString("site_id"))
            .addPathSegment("items").addPathSegment(body.getString("id")).addPathSegment("image").build().toString() else null,
    )

    private data class Target(val path: String, val episode: String?)

    private companion object {
        val SAFE_ID = Regex("[a-zA-Z0-9_-]+")
    }
}

/** The warehouse footer counts batches. Each site can independently fail, finish or skip a page. */
internal class MdcSiteCursors {
    data class Request(val site: MdcTvBoxChoice, val page: Int, val failedBatch: String? = null)

    private val remaining = linkedMapOf<String, Request>()
    private var latestBatch = 0
    val next get() = (latestBatch + 1).takeIf { remaining.values.any { it.failedBatch == null } }?.toString()

    fun requests(sites: List<MdcTvBoxChoice>, batch: String): List<Request> {
        val number = batch.toInt()
        if (latestBatch == 0) return sites.distinctBy { it.id }.map { Request(it, number) }
        val retry = batch.takeIf { number <= latestBatch }
        return remaining.values.filter { it.failedBatch == retry }
    }

    fun complete(batch: String, requests: List<Request>, pending: List<Request>) {
        latestBatch = maxOf(latestBatch, batch.toInt())
        requests.forEach { remaining.remove(it.site.id) }
        pending.forEach { remaining[it.site.id] = it }
    }
}
