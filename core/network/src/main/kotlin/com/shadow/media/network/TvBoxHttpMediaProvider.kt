package com.shadow.media.network

import androidx.collection.LruCache
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import com.shadow.media.model.ExternalCatalogSite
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

class TvBoxHttpMediaProvider(
    private val site: ExternalCatalogSite,
    private val client: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : MediaProvider {
    override val descriptor = ProviderDescriptor(
        id = "tvbox:${site.id}",
        name = site.name,
        kind = ProviderKind.DECLARATIVE_HTTP,
        capabilities = setOf(
            ProviderCapability.HOME,
            ProviderCapability.BROWSE,
            ProviderCapability.SEARCH,
            ProviderCapability.DETAIL,
            ProviderCapability.PLAYBACK,
        ),
    )

    // Bound each site's retained payload. Replacing a title also drops its removed episodes.
    private abstract class CatalogCache<V : Any> : LruCache<String, V>(CACHE_CHARS) {
        fun store(key: String, value: V) {
            if (sizeOf(key, value) > CACHE_CHARS) remove(key) else put(key, value)
        }
    }

    private val itemCache = object : CatalogCache<VodRecord>() {
        override fun sizeOf(key: String, value: VodRecord) = with(value) {
            512 + id.length + title.length + type.length + remark.orEmpty().length + poster.orEmpty().length +
                overview.orEmpty().length + actor.length + director.length + genre.length + playFrom.length + playUrl.length
        }
    }
    private val candidateCache = object : CatalogCache<Map<String, PlaybackCandidate>>() {
        override fun sizeOf(key: String, value: Map<String, PlaybackCandidate>) = 128 + key.length +
            value.entries.sumOf { (id, candidate) ->
                256 + id.length + candidate.url.length + candidate.requiredHeaders.values.sumOf { it.length }
            }
    }

    override suspend fun home(): List<ProviderSection> {
        val page = fetchPage(endpoint("ac" to "detail", "pg" to "1"))
        return page.items.takeIf(List<*>::isNotEmpty)?.let {
            listOf(ProviderSection("${descriptor.id}:latest", "${site.name} · 最近更新", it))
        }.orEmpty()
    }

    override suspend fun browse(request: ProviderBrowseRequest): UnifiedMediaPage = fetchPage(
        endpoint(
            "ac" to "detail",
            "pg" to (request.pageToken?.toIntOrNull() ?: 1).coerceAtLeast(1).toString(),
            "t" to request.type.orEmpty(),
        )
    )

    override suspend fun search(request: ProviderSearchRequest): UnifiedMediaPage = fetchPage(
        endpoint(
            "ac" to "detail",
            "wd" to request.query.trim(),
            "pg" to (request.pageToken?.toIntOrNull() ?: 1).coerceAtLeast(1).toString(),
        )
    )

    override suspend fun detail(key: MediaKey): MediaDetail = loadDetail(key).first

    private suspend fun loadDetail(key: MediaKey): Pair<MediaDetail, Map<String, PlaybackCandidate>> = withContext(Dispatchers.Default) {
        require(key.providerId == descriptor.id) { "媒体不属于这个 Provider" }
        val parentId = parentId(key)
        val record = records(fetch(endpoint("ac" to "detail", "ids" to parentId))).firstOrNull { it.id == parentId }
            ?.also { itemCache.store(it.id, it) }
            ?: itemCache[parentId]
            ?: throw IOException("站点没有返回详情")
        val candidates = linkedMapOf<String, PlaybackCandidate>()
        val children = record.episodes(candidates)
        candidateCache.store(parentId, candidates)
        val detail = if (parentId != key.itemId) {
            MediaDetail(children.firstOrNull { it.key == key } ?: throw IOException("分集或线路已变更"))
        } else MediaDetail(
            item = record.toItem(),
            children = children,
            genres = record.genre.split(',', '/', ' ').filter(String::isNotBlank).distinct(),
            people = listOf(record.director, record.actor).flatMap { value ->
                value.split(',', '/', ' ').filter(String::isNotBlank)
            }.distinct(),
        )
        detail to candidates
    }

    private fun parentId(key: MediaKey) = EPISODE_KEY.matchEntire(key.itemId)?.groupValues?.get(1) ?: key.itemId

    override suspend fun resolve(request: UnifiedPlaybackRequest): List<PlaybackCandidate> {
        val key = request.key
        require(key.providerId == descriptor.id) { "媒体不属于这个 Provider" }
        val parent = parentId(key)
        if (request.refresh) {
            candidateCache.remove(parent)
            itemCache.remove(parent)
        } else candidateCache[parent]?.get(key.itemId)?.let { return listOf(it) }
        // Even a very large series that cannot stay cached must resolve from this response.
        val candidates = loadDetail(key).second
        val candidate = if (parent == key.itemId) candidates.values.firstOrNull() else candidates[key.itemId]
        return listOf(candidate ?: throw IOException("这个条目没有可播放分集"))
    }

    private suspend fun fetchPage(url: HttpUrl): UnifiedMediaPage = withContext(Dispatchers.Default) {
        val root = fetch(url)
        val records = records(root)
        records.forEach { itemCache.store(it.id, it) }
        val page = root.string("page")?.toIntOrNull() ?: 1
        val pageCount = root.string("pagecount")?.toIntOrNull()
        UnifiedMediaPage(
            items = records.map { it.toItem() },
            nextPageToken = if (pageCount != null && page < pageCount) (page + 1).toString() else null,
            totalCount = root.string("total")?.toIntOrNull(),
        )
    }

    private suspend fun fetch(url: HttpUrl): JsonObject {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain;q=0.8")
            .build()
        return client.readCancellable(request) { response ->
            if (!response.isSuccessful) throw IOException("${site.name} 请求失败（HTTP ${response.code}）")
            val finalUrl = response.request.url
            if (finalUrl.host.isLoopbackHost()) throw IOException("站点重定向到了本机地址")
            if (url.scheme == "https" && finalUrl.scheme != "https") throw IOException("已拒绝 HTTPS 降级重定向")
            val body = response.body
            if (body.contentLength() > MAX_RESPONSE_BYTES) throw IOException("站点响应超过安全上限")
            val source = body.source()
            if (source.request(MAX_RESPONSE_BYTES + 1L)) throw IOException("站点响应超过安全上限")
            val decoded = source.readUtf8().removePrefix("\uFEFF").trim()
            json.parseToJsonElement(decoded) as? JsonObject ?: throw IOException("站点返回格式无效")
        }
    }

    private fun records(root: JsonObject): List<VodRecord> = (root["list"] as? JsonArray)
        .orEmpty().asSequence()
        .mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val id = item.string("vod_id", "id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val title = item.string("vod_name", "name")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            VodRecord(
                id = id,
                title = title,
                type = item.string("type_name", "vod_class").orEmpty(),
                remark = item.string("vod_remarks", "remarks"),
                poster = item.string("vod_pic", "pic"),
                overview = item.string("vod_content", "content")?.replace(HTML_TAG, "")?.trim(),
                year = item.string("vod_year", "year")?.toIntOrNull(),
                rating = item.string("vod_score", "score")?.toDoubleOrNull(),
                actor = item.string("vod_actor", "actor").orEmpty(),
                director = item.string("vod_director", "director").orEmpty(),
                genre = item.string("vod_class", "type_name").orEmpty(),
                playFrom = item.string("vod_play_from").orEmpty(),
                playUrl = item.string("vod_play_url").orEmpty(),
            )
        }
        .take(MAX_PAGE_ITEMS).toList()

    private fun VodRecord.toItem() = UnifiedMediaItem(
        key = MediaKey(descriptor.id, id),
        title = title,
        type = if (playUrl.contains('#')) "Series" else "Movie",
        subtitle = remark ?: type.takeIf(String::isNotBlank),
        overview = overview,
        posterUrl = poster?.validatedAssetUrl(),
        year = year,
        rating = rating,
    )

    private fun VodRecord.episodes(candidates: MutableMap<String, PlaybackCandidate>): List<UnifiedMediaItem> {
        val artwork = poster?.validatedAssetUrl()
        val sourceNames = playFrom.split("\$\$\$")
        return playUrl.split("\$\$\$").flatMapIndexed { sourceIndex, sourcePayload ->
            sourcePayload.split('#').mapIndexedNotNull { episodeIndex, raw ->
                val separator = raw.lastIndexOf('$')
                if (separator <= 0 || separator >= raw.lastIndex) return@mapIndexedNotNull null
                val title = raw.substring(0, separator).trim().ifEmpty { "第 ${episodeIndex + 1} 集" }
                val candidate = raw.substring(separator + 1).trim().toCandidate() ?: return@mapIndexedNotNull null
                val childId = "$id::$sourceIndex::$episodeIndex"
                candidates[childId] = candidate
                UnifiedMediaItem(
                    key = MediaKey(descriptor.id, childId),
                    title = title,
                    type = "Episode",
                    subtitle = sourceNames.getOrNull(sourceIndex)?.takeIf(String::isNotBlank) ?: site.name,
                    posterUrl = artwork,
                )
            }
        }
    }

    private fun String.toCandidate(): PlaybackCandidate? {
        val parts = split('|', limit = 2)
        val rawUrl = parts.first().trim()
        val url = site.apiUrl.toHttpUrl().resolve(rawUrl) ?: rawUrl.toHttpUrlOrNull() ?: return null
        if (url.host.isLoopbackHost()) return null
        if (url.scheme != "https" && !(url.scheme == "http" && site.allowInsecureHttp)) return null
        val headers = parts.getOrNull(1).orEmpty().split('&').mapNotNull { header ->
            val name = header.substringBefore('=').trim().lowercase()
            val rawValue = header.substringAfter('=', "").trim()
            val canonical = when (name) {
                "user-agent", "http-user-agent" -> "User-Agent"
                "referer", "referrer" -> "Referer"
                "origin" -> "Origin"
                else -> null
            }
            canonical?.let {
                it to runCatching { URLDecoder.decode(rawValue, StandardCharsets.UTF_8.name()) }
                    .getOrDefault(rawValue)
            }
        }.toMap()
        return PlaybackCandidate(url.toString(), PlayMethod.DIRECT_PLAY, headers)
    }

    private fun String.validatedAssetUrl(): String? {
        val url = site.apiUrl.toHttpUrl().resolve(this) ?: toHttpUrlOrNull() ?: return null
        if (url.host.isLoopbackHost()) return null
        if (url.scheme != "https" && !(url.scheme == "http" && site.allowInsecureHttp)) return null
        return url.toString()
    }

    private fun endpoint(vararg query: Pair<String, String>): HttpUrl = site.apiUrl.toHttpUrl().newBuilder().apply {
        query.forEach { (name, value) ->
            removeAllQueryParameters(name)
            if (value.isNotEmpty()) addQueryParameter(name, value)
        }
    }.build()

    private fun JsonObject.string(vararg names: String): String? = names.firstNotNullOfOrNull { name ->
        (this[name] as? JsonPrimitive)?.contentOrNull
    }

    private fun String.isLoopbackHost() = equals("localhost", true) || this == "127.0.0.1" || this == "::1"

    private data class VodRecord(
        val id: String,
        val title: String,
        val type: String,
        val remark: String?,
        val poster: String?,
        val overview: String?,
        val year: Int?,
        val rating: Double?,
        val actor: String,
        val director: String,
        val genre: String,
        val playFrom: String,
        val playUrl: String,
    )

    private companion object {
        private val EPISODE_KEY = Regex("""(.+)::[0-9]+::[0-9]+""")
        private val HTML_TAG = Regex("<[^>]+>")
        const val CACHE_CHARS = 512 * 1024
        const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        const val MAX_PAGE_ITEMS = 120
    }
}
