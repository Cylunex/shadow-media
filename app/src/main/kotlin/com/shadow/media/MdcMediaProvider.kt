package com.shadow.media

import com.shadow.media.library.CatalogConnection
import com.shadow.media.model.*
import com.shadow.media.provider.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject

/** Dedicated catalog connection. Credentials never travel to a playback host. */
internal class MdcMediaProvider(
    val connection: CatalogConnection,
    client: OkHttpClient,
    private val accessToken: (suspend (String?) -> String)? = null,
) : MediaProvider {
    private val apiClient = client.newBuilder().followRedirects(false).followSslRedirects(false).build()
    private val base = connection.base()
    private val apiPrefix = base.newBuilder().addPathSegments("api/media/v1/").build().encodedPath

    // Only playlist requests use the chosen Web space. Keep token renewal bound to the original account.
    internal fun forPlaylistSpace(space: String): MdcMediaProvider {
        if (space.isBlank() || space == connection.username) return this
        require(connection.isSharedMdc() && space.matches(Regex("[A-Za-z0-9_-]{1,100}")))
        return MdcMediaProvider(connection.copy(username = space), apiClient, accessToken)
    }

    private fun checkScope(request: Request) {
        if (request.url.scheme != base.scheme || request.url.host != base.host || request.url.port != base.port ||
            !request.url.encodedPath.startsWith(apiPrefix)) throw java.io.IOException("拒绝跨来源 MDC 请求")
    }

    private suspend fun token(rejected: String? = null): String = accessToken?.invoke(rejected) ?: connection.token

    private fun Request.authorized(token: String): Request = newBuilder()
        .header("Authorization", "Bearer $token")
        .header("X-Catalog-Owner", connection.username.ifBlank { connection.id }).build()

    internal val imageClient = apiClient.newBuilder().addInterceptor { chain ->
        val request = chain.request()
        checkScope(request)
        val first = runBlocking { token() }
        val response = chain.proceed(request.authorized(first))
        if (response.code != 401 || accessToken == null) response else {
            response.close()
            chain.proceed(request.authorized(runBlocking { token(first) }))
        }
    }.build()

    private suspend fun <T> execute(request: Request, consume: (okhttp3.Response) -> T): T {
        checkScope(request)
        return withContext(Dispatchers.IO) {
            var access = token()
            for (attempt in 0..1) {
                val call = apiClient.newCall(request.authorized(access))
                val cancellation = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    call.execute().use { response ->
                        if (response.code != 401 || accessToken == null || attempt == 1) {
                            return@withContext consume(response)
                        }
                    }
                } catch (e: java.io.IOException) {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    throw e
                } finally { cancellation.cancel() }
                access = token(access)
            }
            error("MDC 请求未完成")
        }
    }

    suspend fun tvboxStream(path: String, mimeType: String): PlaybackCandidate {
        require(TVBOX_STREAM.matches(path)) { "MDC 返回的播放地址无效" }
        return protectedStream(path, mimeType)
    }

    suspend fun swipeStream(path: String, mimeType: String): PlaybackCandidate {
        require(SWIPE_STREAM.matches(path)) { "MDC 返回的混刷地址无效" }
        return protectedStream(path, mimeType)
    }

    internal suspend fun queueSubtitles(card: QueueCard, selected: QueueChoice, body: JSONObject): List<com.shadow.media.model.ExternalSubtitle> {
        val rows = body.optJSONArray("subtitles") ?: return emptyList()
        val local = "/api/media/v1/swipe/queue/subtitle/"
        val plugin = "/api/media/v1/swipe/plugins/"
        val safePart = Regex("[a-zA-Z0-9_.-]{1,1100}")
        return (0 until minOf(rows.length(), 64)).mapNotNull { i ->
            val row = rows.optJSONObject(i) ?: return@mapNotNull null
            val path = row.optString("url")
            if (!path.endsWith(".vtt")) return@mapNotNull null
            val parts = path.substringAfter("/api/media/v1/swipe/", "").split('/')
            if (parts.any { !safePart.matches(it) || it == "." || it == ".." }) return@mapNotNull null
            when {
                path.startsWith(local) && parts.size == 5 && card.site == "queue" &&
                    parts[2] == card.ticket && parts[3] == selected.id -> Unit
                path.startsWith(plugin) && parts.size == 4 && parts[2] == "subtitle" &&
                    (card.site == "hpp:" + parts[1] || card.site == "queue" && selected.id.startsWith("site-")) -> Unit
                else -> return@mapNotNull null
            }
            val file = protectedStream(path, "text/vtt")
            com.shadow.media.model.ExternalSubtitle(file.url, "text/vtt", row.optString("label", "字幕"),
                file.requiredHeaders, file.credentialOrigin, language = row.opt("language") as? String,
                forced = row.optBoolean("forced"), hearingImpaired = row.optBoolean("hearing_impaired"),
                default = row.optBoolean("default"))
        }.distinctBy { it.uri }
    }

    private suspend fun protectedStream(path: String, mimeType: String): PlaybackCandidate {
        val url = base.newBuilder().addPathSegments(path.removePrefix("/")).build()
        return PlaybackCandidate(url.toString(), PlayMethod.DIRECT_PLAY, mapOf("Authorization" to "Bearer ${token()}"),
            credentialOrigin = base.toString(), mimeType = mimeType)
    }

    override val descriptor = ProviderDescriptor(
        "mdc:${connection.id}", connection.name, ProviderKind.DECLARATIVE_HTTP,
        setOf(ProviderCapability.BROWSE, ProviderCapability.SEARCH, ProviderCapability.DETAIL, ProviderCapability.PLAYBACK),
    )

    suspend fun api(path: String, query: Map<String, String> = emptyMap(), post: Boolean = false, body: JSONObject? = null): JSONObject =
        withContext(Dispatchers.IO) {
            val url = connection.base().newBuilder().addPathSegments("api/media/v1/$path").apply {
                query.forEach { (key, value) -> addQueryParameter(key, value) }
            }.build()
            val request = Request.Builder().url(url)
                .apply { if (body != null) post(body.toString().toRequestBody("application/json".toMediaType()))
                    else if (post) post(ByteArray(0).toRequestBody()) }.build()
            execute(request) { response ->
                val responseText = response.body.string()
                if (response.code == 422 && path == "swipe/resolve" && body?.optString("site")?.startsWith("tube:") == true) {
                    val detail = runCatching { JSONObject(responseText).optJSONObject("detail") }.getOrNull()
                    if (detail?.optString("code") == "external_playback") {
                        val page = detail.opt("page") as? String
                        if (!page.isNullOrBlank()) throw MdcOfficialPageException(page)
                    }
                }
                if (response.code == 404 && path.startsWith("swipe/") &&
                    (path.endsWith("/resolve") || body?.has("cursor") == true)
                ) throw MdcStaleCursorException()
                if (response.code == 409 && path.startsWith("catalog/playlists/") && path.endsWith("/page")) {
                    throw MdcStaleCursorException()
                }
                if (response.code == 400 && (
                        path == "catalog/people-cards" && "cursor" in query ||
                        path == "catalog/works/query" && body?.has("cursor") == true
                    )) throw MdcStaleCursorException()
                check(response.isSuccessful) {
                    when (response.code) {
                        401 -> if (accessToken == null) "MDC 访问令牌无效" else "统一账号登录已失效，请在 Novel 重新登录"
                        409 -> runCatching { JSONObject(responseText).optString("detail") }.getOrDefault("尚未关联 Emby 条目")
                        404, 502 -> if (path.startsWith("tvbox/")) {
                            runCatching { JSONObject(responseText).getString("detail") }.getOrDefault("影视仓请求失败（${response.code}）")
                        } else "MDC 请求失败（${response.code}）"
                        else -> "MDC 请求失败（${response.code}）"
                    }
                }
                JSONObject(responseText)
            }
        }

    private companion object {
        val WORK_ID = Regex("[a-zA-Z0-9_-]+")
        val SUBTITLE_KEY = Regex("[a-f0-9]{32}")
        val SWIPE_STREAM = Regex("/api/media/v1/swipe/(?:queue/file|tube|tvbox/stream|plugins/stream/[a-zA-Z0-9_-]+)" +
            "/[a-zA-Z0-9_-]{1,128}/[a-zA-Z0-9_-]{1,128}")
        val TVBOX_STREAM = Regex("/api/media/v1/tvbox/stream/[a-zA-Z0-9_-]{32}/[a-zA-Z0-9_-]{16}")
    }

    private data class Capabilities(val version: Int?, val features: Set<String>)
    private val featureLock = Mutex()
    private var knownCapabilities: Capabilities? = null

    /** One successful discovery per connection, shared by the catalog, actors and TVBox. */
    private suspend fun capabilities(): Capabilities = featureLock.withLock {
        knownCapabilities?.let { return@withLock it }
        val response = api("capabilities")
        val version = if (response.has("api_version")) response.getInt("api_version") else null
        check(version == null || version == 1) { "MDC 接口版本不兼容" }
        val values = response.getJSONArray("features")
        val features = (0 until values.length()).map { values.getString(it) }.toSet()
        Capabilities(version, features).also { knownCapabilities = it }
    }

    internal suspend fun features(): Set<String> = capabilities().features

    suspend fun checkConnection() {
        val (version, features) = capabilities()
        check(version == 1) { "MDC 接口版本不兼容" }
        check("catalog" in features && "playback_plan" in features) { "请先更新 MDC 服务以使用统一片库" }
    }

    internal fun item(row: JSONObject) = UnifiedMediaItem(
        key = MediaKey(descriptor.id, row.getString("id")),
        title = row.getString("title"), type = "Movie",
        subtitle = listOf(row.optString("code").takeUnless { it == "null" }.orEmpty(),
            row.optJSONArray("actors")?.let { values -> (0 until values.length()).joinToString(" / ") { values.getString(it) } }.orEmpty())
            .filter { it.isNotBlank() }.joinToString(" · "),
        posterUrl = row.optString("poster").takeUnless { it.isBlank() || it == "null" }?.let {
            connection.base().newBuilder().addPathSegments(it.removePrefix("/")).build().toString()
        },
        overview = row.optString("overview").takeUnless { it == "null" },
        year = row.optInt("year").takeIf { it > 0 },
        rating = row.optDouble("rating_value").takeIf { it.isFinite() && it >= 0 },
        ratingMax = row.optDouble("rating_max").takeIf { it.isFinite() && it > 0 },
        externalIds = row.optString("code").takeUnless { it.isBlank() || it == "null" }?.let { mapOf("code" to it) }.orEmpty(),
        durationMs = if (row.isNull("duration_ms")) null else row.getLong("duration_ms"),
    )

    suspend fun people(): List<MdcPerson> = withContext(Dispatchers.IO) {
        val url = connection.base().newBuilder().addPathSegments("api/media/v1/catalog/people").build()
        execute(Request.Builder().url(url).build()) {
            check(it.isSuccessful) { "演员目录读取失败（${it.code}）" }
            val rows = org.json.JSONArray(it.body.string())
            (0 until rows.length()).map { index ->
                personCard(rows.getJSONObject(index))
            }
        }
    }

    internal data class PeopleBatch(val items: List<MdcPerson>, val next: String?)

    suspend fun peoplePage(query: String, cursor: String? = null, sort: String = "works"): PeopleBatch {
        require(sort == "works" || sort == "name")
        val term = query.trim().take(200)
        if ("people_cards_paged" !in features()) {
            val matches = people().filter { person ->
                (listOf(person.name) + person.aliases).any { it.contains(term, ignoreCase = true) }
            }
            return PeopleBatch(if (sort == "name") matches.sortedBy { it.name.lowercase() } else matches, null)
        }
        val parameters = mutableMapOf("q" to term, "sort" to sort, "limit" to "48")
        if (cursor != null) parameters["cursor"] = cursor
        val page = api("catalog/people-cards", parameters)
        val items = page.getJSONArray("items")
        return PeopleBatch((0 until items.length()).map { personCard(items.getJSONObject(it)) },
            page.optString("next_cursor").takeUnless { it.isBlank() || it == "null" || it == cursor })
    }

    private fun personCard(row: JSONObject): MdcPerson {
        val id = row.getString("id")
        val aliases = row.getJSONArray("aliases")
        return MdcPerson(id, row.getString("name"), (0 until aliases.length()).map { aliases.getString(it) },
            row.optInt("work_count", row.optJSONArray("work_ids")?.length() ?: 0), portrait(row), row.optBoolean("same_name"))
    }

    fun portrait(row: JSONObject): String {
        val id = row.getString("id")
        val version = row.optString("image_url").substringAfter("/api/media/v1/catalog/people/$id/image?v=", "")
            .takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,128}")) } ?: row.optInt("revision", 1).toString()
        return base.newBuilder().addPathSegments("api/media/v1/catalog/people").addPathSegment(id)
            .addPathSegment("image").addQueryParameter("v", version).build().toString()
    }

    suspend fun person(id: String): JSONObject = api("catalog/people/$id")

    private suspend fun array(path: String, compact: Boolean = false): org.json.JSONArray = withContext(Dispatchers.IO) {
        val url = connection.base().newBuilder().addPathSegments("api/media/v1/catalog/$path").apply {
            if (compact) addQueryParameter("compact", "true")
        }.build()
        execute(Request.Builder().url(url).build()) {
            check(it.isSuccessful) { "目录读取失败（${it.code}）" }
            org.json.JSONArray(it.body.string())
        }
    }
    suspend fun playlists(): List<MdcPlaylist> {
        val rows = array("playlists", compact = true)
        return (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            MdcPlaylist(row.getString("id"), row.getString("name"), row.optInt("work_count", row.optJSONArray("work_ids")?.length() ?: 0))
        }
    }
    suspend fun playlistWorks(id: String): List<Pair<String, String>> {
        val rows = array("playlists/$id/works")
        return (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            row.getString("id") to row.getString("title")
        }
    }

    suspend fun catalog(filters: JSONObject): Pair<UnifiedMediaPage, Int> {
        val result = api("catalog/works/query", body = filters)
        val rows = result.getJSONArray("items")
        return UnifiedMediaPage((0 until rows.length()).map { item(rows.getJSONObject(it)) },
            nextPageToken = result.optString("next_cursor").takeUnless {
                it.isBlank() || it == "null" || it == filters.optString("cursor")
            }) to result.getInt("total")
    }
    suspend fun facets(filters: JSONObject): JSONObject = api("catalog/facets", body = filters)
    suspend fun workFilters(key: MediaKey): List<MdcWorkFilter> {
        require(key.providerId == descriptor.id)
        val rows = array("works/" + key.itemId + "/filters")
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.getJSONObject(index)
            MdcWorkFilter.from(row.getString("dimension"), row.getString("id"), row.getString("name"))
        }
    }

    suspend fun workSubtitles(key: MediaKey, plan: JSONObject, source: JSONObject? = null) =
        workSubtitleTracks(key, plan).forSource(source)

    private data class SubtitleTrack(val binding: JSONObject, val subtitle: com.shadow.media.model.ExternalSubtitle)

    internal suspend fun cueTracks(key: MediaKey, plan: JSONObject): List<MdcTextTrack> {
        val sources = plan.mdcPlayableSources().mapTo(hashSetOf()) {
            it.getString("version_id") to it.cueIdentity()
        }
        return workSubtitleTracks(key, plan).map { row ->
            val identity = row.binding.cueIdentity()
            val version = row.binding.optString("version_id").takeIf { id ->
                (id to identity) in sources && cueRevisionFields.any { field ->
                    !row.binding.isNull(field) && row.binding.optString(field).let { it.isNotBlank() && it != "null" }
                }
            }
            MdcTextTrack(row.subtitle.label, row.subtitle.uri, version, identity)
        }.distinctBy { Triple(it.uri, it.version, it.identity) }
    }

    internal suspend fun cues(track: MdcTextTrack) = execute(Request.Builder().url(track.uri).build()) { response ->
        check(response.isSuccessful)
        timedCues(response.body.byteStream().timedBody())
    }

    private fun List<SubtitleTrack>.forSource(source: JSONObject?) = mapNotNull { (row, subtitle) ->
        // Older plans only bind subtitles to a work. Never ignore a more specific binding.
        for (field in subtitleBindingFields) {
            if (row.isNull(field)) continue
            val target = source?.optString(field)
            if (target.isNullOrBlank() || target == "null" || row.optString(field) != target) return@mapNotNull null
        }
        val unbound = source == null || subtitleBindingFields.any {
            !source.isNull(it) && row.isNull(it)
        }
        if (unbound) subtitle.copy(manualOnly = true) else subtitle
    }

    private suspend fun workSubtitleTracks(key: MediaKey, plan: JSONObject): List<SubtitleTrack> {
        if (key.providerId != descriptor.id || !WORK_ID.matches(key.itemId)) return emptyList()
        if (!plan.isNull("work_id") && plan.optString("work_id") != key.itemId) return emptyList()
        val rows = plan.optJSONArray("subtitles") ?: return emptyList()
        if (rows.length() == 0) return emptyList()
        val base = connection.base()
        val prefix = "/api/media/v1/works/" + key.itemId + "/subtitles/"
        val headers = mapOf("Authorization" to "Bearer " + token())
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            if (!row.isNull("work_id") && row.optString("work_id") != key.itemId) return@mapNotNull null
            val path = row.optString("url")
            if (!path.startsWith(prefix) || !SUBTITLE_KEY.matches(path.removePrefix(prefix))) return@mapNotNull null
            val url = base.newBuilder().addPathSegments("api/media/v1/works").addPathSegment(key.itemId)
                .addPathSegment("subtitles").addPathSegment(path.removePrefix(prefix)).build()
            SubtitleTrack(row, com.shadow.media.model.ExternalSubtitle(
                url.toString(), "text/vtt", row.optString("label", "片库字幕"), headers, base.toString(),
                language = row.optString("language").takeIf { it.isNotBlank() && it != "null" },
                forced = row.optBoolean("forced"),
                hearingImpaired = row.optBoolean("hearing_impaired"),
                default = row.optBoolean("default").takeUnless { row.isNull("default") },
            ))
        }
    }
    suspend fun workStream(source: JSONObject): PlaybackCandidate {
        require(source.hasSafeWorkUrl()) { "MDC 返回的播放地址无效" }
        val url = source.getString("url")
        val mime = source.optString("mime_type").takeUnless { it.isBlank() || it == "null" }
        return if (source.isLocalWorkSource()) swipeStream(url, mime ?: "video/mp4")
        else PlaybackCandidate(url, PlayMethod.DIRECT_STREAM, emptyMap(), mimeType = mime)
    }

    suspend fun plan(
        key: MediaKey, online: Boolean = false, versionId: String? = null, localSubtitles: Boolean = false,
    ): JSONObject {
        require(key.providerId == descriptor.id)
        require(versionId == null || versionId.isMdcVersion()) { "在线版本标识无效" }
        return api("works/${key.itemId}/plan", query = buildMap {
            // Previous servers ignore version_id. Keep online=true and match the returned cut locally.
            if (online || versionId != null) put("online", "true")
            if (versionId != null) put("version_id", versionId)
            if (localSubtitles) put("local_subtitles", "true")
        }, post = true)
    }

    override suspend fun home() = listOf(ProviderSection("recent", "最近入库", browse(ProviderBrowseRequest()).items))
    override suspend fun browse(request: ProviderBrowseRequest) = page("", request.pageToken, request.pageSize)
    override suspend fun search(request: ProviderSearchRequest) = page(request.query, request.pageToken, request.pageSize)
    private suspend fun page(query: String, cursor: String?, size: Int): UnifiedMediaPage {
        val result = api("works", buildMap {
            put("q", query.trim().take(200)); put("limit", size.coerceIn(1, 100).toString())
            cursor?.let { put("cursor", it) }
        })
        val rows = result.getJSONArray("items")
        return UnifiedMediaPage((0 until rows.length()).map { item(rows.getJSONObject(it)) },
            nextPageToken = result.optString("next_cursor").takeUnless { it.isBlank() || it == "null" || it == cursor })
    }
    override suspend fun detail(key: MediaKey): MediaDetail {
        require(key.providerId == descriptor.id)
        return MediaDetail(item(api("works/${key.itemId.substringBefore(":version:")}")).copy(key = key))
    }
    suspend fun embyTarget(key: MediaKey): Pair<String, String> {
        require(key.providerId == descriptor.id)
        val result = api("works/${key.itemId}/resolve", post = true)
        return result.getString("server_id") to result.getString("item_id")
    }
    suspend fun candidates(key: MediaKey, query: String): List<Pair<String, String>> {
        require(key.providerId == descriptor.id)
        val result = withContext(Dispatchers.IO) {
            val url = connection.base().newBuilder().addPathSegments("api/media/v1/works/${key.itemId}/emby-candidates")
                .addQueryParameter("q", query.trim().take(200)).build()
            execute(Request.Builder().url(url).build()) {
                check(it.isSuccessful) { "无法读取 Emby 候选（${it.code}）" }
                org.json.JSONArray(it.body.string())
            }
        }
        return (0 until result.length()).map { result.getJSONObject(it).let { row -> row.getString("id") to row.getString("title") } }
    }
    suspend fun bind(key: MediaKey, itemId: String) = withContext(Dispatchers.IO) {
        require(key.providerId == descriptor.id)
        val url = connection.base().newBuilder().addPathSegments("api/media/v1/works/${key.itemId}/binding").build()
        val body = JSONObject().put("item_id", itemId).toString().toRequestBody("application/json".toMediaType())
        execute(Request.Builder().url(url).put(body).build()) {
            check(it.isSuccessful) { "无法保存 Emby 关联（${it.code}）" }
        }
    }
    override suspend fun resolve(request: UnifiedPlaybackRequest): List<PlaybackCandidate> {
        val work = request.key.copy(itemId = request.key.itemId.substringBefore(":version:"))
        val versionId = request.key.mdcVersionId()
        val resolved = plan(work, online = true, versionId = versionId)
        val sources = resolved.mdcPlayableSources().filter {
            versionId == null || it.optString("version_id") == versionId
        }
        if (sources.isEmpty()) return emptyList()
        val subtitles = workSubtitleTracks(work, resolved)
        return sources.map { source ->
            workStream(source).copy(subtitles = subtitles.forSource(source))
        }
    }

}

internal class MdcOfficialPageException(val page: String) : IllegalStateException("此线路仅支持在原站播放")
internal class MdcStaleCursorException : IllegalStateException("片库已更新，请重新加载")
internal data class MdcPerson(val id: String, val name: String, val aliases: List<String>, val workCount: Int,
    val imageUrl: String? = null, val sameName: Boolean = false)


internal fun selectMdcRecoverySource(
    plan: JSONObject, versionId: String, sourceId: String,
): JSONObject? {
    val matching = plan.mdcPlayableSources().filter { it.getString("version_id") == versionId }
    return matching.firstOrNull { it.optString("source_id") == sourceId } ?: matching.firstOrNull()
}

internal data class MdcPlaylist(val id: String, val name: String, val workCount: Int)
