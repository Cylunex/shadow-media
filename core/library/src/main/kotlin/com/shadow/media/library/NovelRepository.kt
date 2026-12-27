package com.shadow.media.library

import android.content.Context
import androidx.core.content.edit
import androidx.room.withTransaction
import androidx.work.*
import com.shadow.media.database.*
import com.shadow.media.model.scopedContentId
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

class NovelRepository(private val context: Context, private val library: LibraryRepository = LibraryRepository(context), api: NovelApi? = null,
    private val database: ShadowMediaDatabase = ShadowMediaDatabase.create(context), connectionLoader: (() -> List<CatalogConnection>)? = null) {
    // Reuse the existing encrypted connection format; this vault exclusively holds Novel roots.
    val store = CatalogConnectionStore(context, "novel_connections", "shadow_novel_connections_v1")
    val oidc = NovelOidcTokens(context, store)
    private val api = api ?: NovelApi(bearer = oidc)
    val evidence = NovelEvidence(this, this.api)
    val sourceSearch = NovelSourceSearch(this.api)
    val tools = NovelLibraryTools(this.api)
    private val rulesStore = context.getSharedPreferences("novel_text_rules", Context.MODE_PRIVATE)
    suspend fun textRules(scope: String?, refresh: Boolean = false): JSONObject {
        val key = scope ?: "local"
        val cached = rulesStore.getString(key, null)?.let(::JSONObject) ?: JSONObject().put("revision", 0).put("items", org.json.JSONArray())
        // Reading cached text must never wait for a network round trip. The UI refreshes separately.
        if (scope == null || LibraryResources.offlineOnly || !refresh) return cached
        return live(connection(scope), listOf("reading-rules")).also {
            rulesStore.edit { putString(key, it.toString()) }
        }
    }
    suspend fun saveTextRules(scope: String?, items: org.json.JSONArray, revision: Int): JSONObject {
        val body = JSONObject().put("items", items).put("expected_revision", revision)
        val result = if (scope == null) JSONObject().put("items", items).put("revision", revision + 1)
            else mutate(connection(scope), listOf("reading-rules"), "PUT", body)
        rulesStore.edit { putString(scope ?: "local", result.toString()) }
        return result
    }
    suspend fun live(c: CatalogConnection, path: List<String>, query: List<Pair<String, String>> = emptyList()) = this.api.json(c, path, query)
    suspend fun liveToc(c: CatalogConnection, work: String, body: JSONObject) =
        api.json(c, listOf("works", work, "toc-preview"), method = "POST", body = body)
    private val connections = connectionLoader ?: store::load
    fun availableConnections(): List<CatalogConnection> = connections()
    private val covers = object : android.util.LruCache<String, ByteArray>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray) = value.size
    }
    suspend fun cover(c: CatalogConnection, workId: String, revision: String): ByteArray? {
        val key = scopedContentId(novelScope(c), workId, revision)
        covers.get(key)?.let { return it }
        if (LibraryResources.offlineOnly) return null
        return try { api.cover(c, workId).also { covers.put(key, it) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }
    val dao = database.novelDao()
    val cache = NovelReadingCache(context, library, this.api, dao, database.libraryStateDao())
    val downloads = NovelDownloads(context)
    val cacheJobs = NovelCacheJobs(this.api)
    fun connection(scope: String) = connections().singleOrNull { novelScope(it) == scope } ?: error("Novel 连接已移除，离线内容与进度仍保留")
    suspend fun discover(c: CatalogConnection): JSONObject = api.json(c, listOf("integration")).also {
        it.put("capabilities", it.novelCapabilities())
        require(it.optString("schema") == "shadow.novel.integration/v1" && it.optInt("api_version") == 1) { "此服务不支持 Novel 原生接入 v1" }
        require(it.optJSONObject("capabilities")?.optBoolean("epub_windows") == true && it.optJSONObject("capabilities")?.optBoolean("progress_sync") == true) { "此 Novel 服务尚未提供原生阅读包与进度同步能力" }
    }
    suspend fun get(c: CatalogConnection, path: List<String>, query: List<Pair<String, String>> = emptyList()): JSONObject {
        val key = "novel-page:" + hash(scopedContentId(novelScope(c), path.joinToString("/"), query.toString()))
        val cache = database.libraryStateDao()
        if (LibraryResources.offlineOnly) return cache.catalogPage(key)?.let { JSONObject(it.payload).put("_cached_at", it.updatedAt) } ?: error("此页面尚未缓存，已下载内容可从离线阅读打开")
        try {
            return api.json(c, path, query).also { value ->
                val clean = (novelCacheValue(value) as JSONObject).toString()
                if (clean.toByteArray().size <= 2 * 1024 * 1024) {
                    val now = System.currentTimeMillis()
                    cache.cacheCatalogPage(CatalogPageEntity(key, clean, now))
                    if (path.size == 2 && path.first() == "works") value.novelId("id")?.takeIf { it != path[1] }?.let { canonical ->
                        val canonicalKey = "novel-page:" + hash(scopedContentId(novelScope(c), "works/$canonical", query.toString()))
                        cache.cacheCatalogPage(CatalogPageEntity(canonicalKey, clean, now))
                    }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            // Authentication and application errors must stay visible, not be disguised as stale success.
            if (e is NovelApiException) throw e
            return cache.catalogPage(key)?.let { JSONObject(it.payload).put("_cached_at", it.updatedAt) } ?: throw e
        }
    }
    suspend fun mutate(c: CatalogConnection, path: List<String>, method: String, body: JSONObject? = null): JSONObject = api.json(c, path, method = method, body = body).also {
        if (path.firstOrNull() in setOf("providers", "source-groups")) sourceSearch.invalidateChoices()
    }
    data class DownloadedVersion(
        val asset: LibraryAssetEntity, val workId: String, val versionId: String,
        val chapters: Set<String>, val currentChapter: String?, val bytes: Long,
        val unavailablePackages: Int = 0,
    )

    /** Read each window once. Keep the per-work locator out of the window query to avoid duplicating large anchors. */
    suspend fun downloadedVersions(scope: String): List<DownloadedVersion> = withContext(Dispatchers.IO) {
        val saved = dao.savedLocations(scope).associate { it.workId to it.localPosition }
        dao.offlineWindows(scope).groupBy { it.workId to it.versionId }.mapNotNull { (key, rows) ->
            val (work, version) = key
            val position = saved[work]?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?.takeIf { it.optString("version_id") == version }
            val preferred = position?.novelId("asset_id")
            val chapters = mutableSetOf<String>()
            var bytes = 0L
            val windows = rows.mapNotNull window@{ row ->
                ensureActive()
                val file = runCatching { library.localFile(row.asset) }.getOrNull()?.takeIf { it.isFile } ?: return@window null
                val mapping = runCatching { NovelPublicationMap(JSONObject(row.mappingJson)) }.getOrNull() ?: return@window null
                bytes += file.length()
                mapping.chapters.mapTo(chapters) { it.getString("id") }
                row to mapping.json.optInt("offset")
            }
            val selected = windows.minWithOrNull(compareByDescending<Pair<NovelOfflineWindow, Int>> { it.first.asset.id == preferred }
                .thenByDescending { it.first.lastRead ?: 0L }.thenBy { it.second }.thenBy { it.first.asset.id })
            DownloadedVersion(selected?.first?.asset ?: rows.first().asset, work, version, chapters,
                position?.novelId("chapter_id"), bytes, rows.size - windows.size)
        }.sortedByDescending { it.asset.addedAt }
    }

    suspend fun downloaded(scope: String): List<LibraryAssetEntity> = downloadedVersions(scope).map { it.asset }

    fun observe(scope: String, workId: String) = dao.observe(stateId(scope, workId))

    /** Only actual reading movements count. Downloaded windows and initial open locators are not history. */
    suspend fun localHistory(scope: String, includeSynced: Boolean = false, limit: Int = 20): List<JSONObject> {
        require(limit in 1..50)
        ProgressWriter.flush()
        return withContext(Dispatchers.IO) {
            val books = mutableListOf<JSONObject>()
            for (state in dao.recentReads(scope, includeSynced, limit * 2)) {
                ensureActive()
                try {
                    val position = JSONObject(state.localPosition)
                    val version = position.getString("version_id")
                    val chapter = position.getString("chapter_id")
                    val previous = position.novelId("asset_id")?.let { dao.publication(it) }
                    val pub = previous?.takeIf {
                        it.scope == scope && it.workId == state.workId && it.versionId == version && cache.valid(it)
                    } ?: cache.chapterWindows(scope, state.workId, version, listOf(chapter))[chapter] ?: continue
                    val mapping = NovelPublicationMap(JSONObject(pub.mappingJson))
                    val locator = mapping.locator(position) ?: continue
                    val asset = library.dao.asset(pub.assetId)?.takeIf { it.providerId == scope } ?: continue
                    books += JSONObject().put("id", state.workId).put("title", asset.title).put("author", asset.author)
                        .put("availability", JSONArray().put("cached")).put("last_chapter_title", locator.optString("title"))
                        .put("progress", position.put("revision", state.revision).put("updated_at", state.updatedAt / 1000.0))
                        .put("_local_history", true).put("_pending", state.pending)
                    if (books.size == limit) break
                } catch (e: CancellationException) { throw e }
                catch (_: org.json.JSONException) { /* A damaged row should not hide other books. */ }
                catch (_: IllegalArgumentException) { /* An old, invalid chapter mapping is not a resume target. */ }
            }
            books
        }
    }
    suspend fun cachedContents(publication: NovelPublicationEntity): List<JSONObject> =
        cache.chapters(publication.scope, publication.workId, publication.versionId)

    suspend fun nextChapter(publication: NovelPublicationEntity): String? {
        val current = NovelPublicationMap(JSONObject(publication.mappingJson))
        if (current.json.isNull("next_offset")) return null
        val offset = current.json.getInt("next_offset")
        for (window in dao.searchPackages(publication.scope, publication.workId, publication.versionId)) {
            val json = runCatching { JSONObject(window.mappingJson) }.getOrNull() ?: continue
            if (json.optInt("offset") != offset || !runCatching { library.localFile(window.asset).isFile }.getOrDefault(false)) continue
            val mapping = runCatching { NovelPublicationMap(json) }.getOrNull() ?: continue
            if (mapping.versionId == publication.versionId) {
                return mapping.chapters.first().getString("id")
            }
        }
        var start = offset
        while (true) {
            val page = get(connection(publication.scope), listOf("works", publication.workId, "contents"), listOf("version_id" to publication.versionId, "offset" to start.toString(), "limit" to "100"))
            page.novelObjects("items").firstOrNull { it.optBoolean("readable") }?.let { return it.getString("id") }
            start += 100
            if (start >= page.optInt("total")) return null
        }
    }

    private suspend fun chapterOffset(c: CatalogConnection, workId: String, versionId: String, chapterId: String, complete: List<JSONObject>): Int {
        val scope = novelScope(c)
        val saved = cache.savedDirectory(scope, workId, versionId)?.novelObjects("items").orEmpty()
        for (rows in listOf(complete, saved)) {
            val exact = rows.indexOfFirst { it.getString("id") == chapterId && it.optBoolean("readable") }
            if (exact >= 0) return exact
        }
        val path = listOf("works", workId, "contents")
        val fixed = listOf("version_id" to versionId, "order" to "asc")
        try {
            val anchored = live(c, path, fixed + listOf("anchor_id" to chapterId, "limit" to "1"))
            val offset = anchored.optInt("offset", -1)
            if (offset >= 0 && anchored.optString("version_id") == versionId &&
                anchored.novelObjects("items").singleOrNull()?.let { it.getString("id") == chapterId && it.optBoolean("readable") } == true) return offset
        } catch (e: NovelApiException) {
            if (e.status !in setOf(400, 404, 422)) throw e
        }
        var offset = 0
        repeat(500) {
            val page = cache.manifest(c, workId, versionId, offset, 200)
            page.novelObjects("items").firstOrNull { it.getString("id") == chapterId && it.optBoolean("readable") }
                ?.let { return it.novelRowOffset() }
            offset = novelContentsNext(page) ?: error("章节不属于所选版本")
        }
        error("目录过长，未能定位所选章节")
    }

    suspend fun adjacentChapter(publication: NovelPublicationEntity, offset: Int, direction: Int): JSONObject? {
        require(direction in listOf(-1, 1))
        val scope = publication.scope
        val work = publication.workId
        val version = publication.versionId
        cache.adjacent(scope, work, version, offset, direction)?.let { return it.chapter }
        cache.cachedChapterAt(publication, offset + direction)?.let { return it }
        val mapping = NovelPublicationMap(JSONObject(publication.mappingJson))
        val total = mapping.json.getInt("total")
        var edge = offset + direction
        while (edge in 0 until total) {
            val start = if (direction > 0) edge else (edge - 99).coerceAtLeast(0)
            val count = if (direction > 0) minOf(100, total - edge) else edge - start + 1
            val page = cache.manifest(connection(scope), work, version, start, count)
            val rows = page.novelObjects("items")
            check(rows.size == count) { "目录页不完整" }
            (if (direction > 0) rows else rows.asReversed()).firstOrNull { it.optBoolean("readable") }?.let { return it }
            edge = if (direction > 0) start + count else start - 1
        }
        return null
    }

    data class Prepared(val asset: LibraryAssetEntity, val locator: String?)

    suspend fun bookmarkTarget(assetId: String, locator: String): Prepared {
        val publication = dao.publication(assetId)
        val asset = library.dao.asset(assetId)
        if (publication == null) return Prepared(requireNotNull(asset) { "书签对应文件已移除" }, locator)
        val position = JSONObject(locator)
        val mapping = NovelPublicationMap(JSONObject(publication.mappingJson))
        val chapter = mapping.chapterForHref(position.optString("href"))?.getString("id")
            ?: error("书签未包含有效章节")
        val target = cachedChapter(publication.scope, publication.workId, publication.versionId, chapter)
            ?: prepare(connection(publication.scope), publication.workId, publication.versionId, chapter)
        return target.copy(locator = locator)
    }

    private suspend fun savedPosition(publication: NovelPublicationEntity) =
        dao.state(stateId(publication.scope, publication.workId))?.localPosition
            ?.takeIf(String::isNotBlank)?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** A shelf card follows the work across versions. An offline version picker pins its selection. */
    suspend fun resumeCached(publication: NovelPublicationEntity, pinVersion: Boolean = false): Prepared? {
        ProgressWriter.flush()
        return resumeCached(publication.scope, publication.workId, publication.versionId.takeIf { pinVersion },
            null, savedPosition(publication))
    }

    /** A shelf id identifies the work. Its last read chapter can be in a different local package or source. */
    suspend fun localBookTarget(assetId: String): Prepared? {
        ProgressWriter.flush()
        val item = library.dao.asset(assetId)?.takeIf { it.kind == "BOOK" } ?: return null
        if (!item.providerId.startsWith("novel:")) {
            if (item.localUri.isBlank()) return null
            return Prepared(item, library.dao.progress(item.id)?.locatorJson)
        }
        val publication = dao.publication(item.id)?.takeIf { it.scope == item.providerId } ?: return null
        // Speech immediately writes progress. Never start another chapter when the saved one is unavailable.
        val saved = savedPosition(publication)
        return if (saved != null) cachedPosition(publication.scope, publication.workId, saved)
            else resumeCached(publication.scope, publication.workId, null, null, null)
    }

    private suspend fun resumeCached(scope: String, work: String, version: String?, chapter: String?, position: JSONObject?): Prepared? {
        val saved = position?.takeIf { chapter == null && (version == null || version == it.optString("version_id")) }
        // A missing or damaged saved chapter must not silently turn an unrelated prefetch into a resume.
        if (saved?.novelId("chapter_id") != null && saved.novelId("version_id") != null)
            return cachedPosition(scope, work, saved)
        val windows = dao.resumeWindows(scope, work, version).map { it to NovelPublicationMap(JSONObject(it.publication.mappingJson)) }
            .sortedWith(compareByDescending<Pair<NovelResumeWindow, NovelPublicationMap>> { it.first.lastRead }
                .thenBy { it.second.chapters.first().novelRowOffset() }.thenBy { it.first.publication.assetId })
        for ((row, mapping) in windows) {
            if (chapter != null && mapping.chapter(chapter) == null) continue
            if (!cache.valid(row.publication, verify = true)) continue
            val asset = library.dao.asset(row.publication.assetId) ?: continue
            if (chapter == null && row.locatorJson != null) return Prepared(asset, row.locatorJson)
            val start = JSONObject().put("version_id", mapping.versionId)
                .put("chapter_id", chapter ?: mapping.chapters.first().getString("id")).put("ratio", 0)
            return Prepared(asset, mapping.locator(start)?.toString())
        }
        return null
    }

    suspend fun cachedChapter(scope: String, workId: String, versionId: String, chapterId: String): Prepared? {
        val start = JSONObject().put("version_id", versionId).put("chapter_id", chapterId).put("ratio", 0)
        return cachedPosition(scope, workId, start)
    }

    private suspend fun cachedPosition(scope: String, workId: String, position: JSONObject): Prepared? {
        val versionId = position.optString("version_id")
        val chapterId = position.optString("chapter_id")
        val existing = cache.chapterWindows(scope, workId, versionId, listOf(chapterId), verify = true)[chapterId] ?: return null
        val mapping = NovelPublicationMap(JSONObject(existing.mappingJson))
        val asset = library.dao.asset(existing.assetId) ?: return null
        val locator = mapping.locator(position) ?: return null
        return Prepared(asset, locator.toString())
    }
    suspend fun prepare(c: CatalogConnection, workId: String, versionId: String? = null, chapterId: String? = null, useRemote: Boolean = false,
        deferProgress: Boolean = false): Prepared = readingLock.withLock {
        ProgressWriter.flush()
        val scope = novelScope(c)
        val state = dao.state(stateId(scope, workId))
        val local = state?.localPosition?.takeIf { it.isNotBlank() }?.let(::JSONObject)
        if (chapterId != null && versionId != null) {
            cachedChapter(scope, workId, versionId, chapterId)?.let { return@withLock it }
        }
        if (!useRemote && state != null && (state.pending || state.conflictJson.isNotBlank()) && chapterId == null &&
            (versionId == null || versionId == local?.optString("version_id"))) {
            val saved = requireNotNull(local) { "本机待同步的位置不完整，请从目录选择章节" }
            val savedVersion = requireNotNull(saved.novelId("version_id")) { "本机待同步的位置缺少版本" }
            val savedChapter = requireNotNull(saved.novelId("chapter_id")) { "本机待同步的位置缺少章节" }
            val cached = cachedPosition(scope, workId, saved)
            if (cached != null) {
                if (!LibraryResources.offlineOnly && state.conflictJson.isBlank()) schedule(context)
                return@withLock cached
            }
            check(!LibraryResources.offlineOnly) { "上次阅读的章节不在本机，请联网恢复或从目录另选章节" }
            // Repair the exact saved version without adopting a cloud locator or a new compare-and-write revision.
            val offset = chapterOffset(c, workId, savedVersion, savedChapter, emptyList())
            val restored = cache.window(c, workId, savedVersion, offset, 1, savedChapter)
            val locator = requireNotNull(restored.mapping.locator(saved)) { "本机待同步的位置无效，请从目录选择章节" }
            check(dao.state(state.id)?.localPosition == state.localPosition) { "阅读位置刚刚变化，请重新打开" }
            return@withLock Prepared(restored.asset, locator.toString())
        }
        if (LibraryResources.offlineOnly) {
            return@withLock resumeCached(scope, workId, versionId, chapterId, local) ?: error("此章节尚未下载")
        }
        val open = try { api.json(c, listOf("works", workId, "open"), listOfNotNull("compact" to "true", versionId?.let { "version_id" to it }, chapterId?.let { "chapter_id" to it })) }
        catch (e: CancellationException) { throw e }
        catch (e: java.io.IOException) {
            if (e !is NovelApiException) resumeCached(scope, workId, versionId, chapterId, local)?.let { return@withLock it }
            throw e
        }
        val selectedVersion = open.getString("version_id")
        require(versionId == null || selectedVersion == versionId) { "返回的版本与所选版本不一致，请重新选择" }
        val remote = open.optJSONObject("position")
        if (chapterId == null && open.optString("quality") != "exact" && !open.optBoolean("offset_preserved")) throw NovelVersionSelectionRequired(workId, selectedVersion)
        val chosen = chapterId ?: remote?.optString("chapter_id")?.takeIf(String::isNotBlank) ?: open.getString("first_chapter_id")
        val position = (if (chapterId == null) remote else null) ?: JSONObject().put("version_id", selectedVersion).put("chapter_id", chosen).put("ratio", 0)
        require(position.optString("version_id") == selectedVersion && position.optString("chapter_id") == chosen) { "续读位置与所选版本或章节不一致" }
        // Resolve by chapter identity before asking for a new one-chapter EPUB. Full downloads use larger windows.
        val prepared = cachedPosition(scope, workId, position) ?: run {
            val offset = open.optInt("chapter_offset", -1).takeIf { it >= 0 }
                ?: chapterOffset(c, workId, selectedVersion, chosen, open.novelObjects("chapters"))
            val window = cache.window(c, workId, selectedVersion, offset, 1, chosen)
            Prepared(window.asset, window.mapping.locator(position)?.toString())
        }
        if (deferProgress) return@withLock prepared
        val initialPosition = JSONObject(position.toString()).put("asset_id", prepared.asset.id)
        database.withTransaction {
            val latest = dao.state(stateId(scope, workId))
            if (latest == null) dao.putState(NovelReadingStateEntity(stateId(scope, workId), scope, workId, UUID.randomUUID().toString(), revision = open.optLong("revision"), localPosition = initialPosition.toString()))
            // An explicit chapter turn did not adopt the server's position. Keep its original compare-and-write base.
            else if (chapterId == null && latest == state && !latest.pending && latest.conflictJson.isBlank()) {
                dao.putState(latest.copy(revision = open.optLong("revision"), localPosition = initialPosition.toString()))
            }
            prepared.locator?.let { library.dao.seedProgress(ContentProgressEntity(prepared.asset.id, locatorType = "text", locatorJson = it, updatedAt = System.currentTimeMillis())) }
        }
        prepared
    }

    /** Only an explicit choice to continue here turns the preview into a local progress mutation. */
    suspend fun continueRevisit(target: NovelRevisit, locator: JSONObject, listen: Boolean = false): Prepared = readingLock.withLock {
        check(!target.comparison) { "请返回原页面确认要保留的位置" }
        ProgressWriter.flush()
        val pub = target.publication
        val asset = target.prepared.asset
        val id = stateId(pub.scope, pub.workId)
        val mapping = NovelPublicationMap(JSONObject(pub.mappingJson))
        val position = requireNotNull(mapping.position(locator))
        require(position.getString("chapter_id") == target.chapterId)
        val currentRules = textRules(pub.scope).optInt("revision")
        check(locator.optJSONObject("native_text")?.optInt("rules_revision", currentRules) == currentRules) {
            "正文规则刚刚变化，请重新打开"
        }
        if (target.rulesRevision == null && !LibraryResources.offlineOnly) {
            val c = connection(pub.scope)
            val remote = withTimeoutOrNull(5000L) { api.json(c, listOf("me", "progress", pub.workId)) }
            check(remote != null && remote.optLong("revision", 0) == target.revision &&
                connection(pub.scope).retainsAccountOf(c)) { "无法确认原进度，或另一设备已更新进度，请重新打开" }
        }
        target.rulesRevision?.let { revision ->
            val prior = JSONObject(requireNotNull(target.prepared.locator)).getJSONObject("native_text")
            val anchor = requireNotNull(position.getJSONObject("anchor").optJSONObject("text_v1"))
            check(anchor.getString("text_hash") == prior.getString("text_hash") &&
                cache.valid(pub, verify = true) && textRules(pub.scope).optInt("revision") == revision) {
                "原文或替换规则已变化，请重新打开"
            }
        }
        database.withTransaction {
            val current = dao.state(id)
            check(current == target.initial) { "阅读进度刚刚变化，请重新打开这条记录" }
            check(current?.conflictJson.isNullOrBlank()) { "请先在阅读器中选择要保留的进度" }
            check(dao.publication(asset.id) == pub && library.dao.asset(asset.id)?.revision == asset.revision) {
                "章节缓存已更换，请重新打开"
            }
            if (current == null) dao.putState(NovelReadingStateEntity(id, pub.scope, pub.workId,
                UUID.randomUUID().toString(), revision = target.revision))
            // Preserve the reviewed revision. The service records the first audible position itself.
            if (listen) return@withTransaction
            // Progress belongs to the work, while writers are keyed by immutable EPUB windows.
            library.dao.removeNovelProgressSessions(pub.scope, pub.workId)
            val row = requireNotNull(mapping.chapter(target.chapterId)).novelRowOffset()
            library.dao.putProgress(ContentProgressEntity(asset.id, locatorType = "text", locatorJson = locator.toString(),
                progression = (row + position.getDouble("ratio")) / mapping.json.getInt("total").coerceAtLeast(1),
                updatedAt = System.currentTimeMillis()))
            record(database, asset, locator)
        }
        Prepared(asset, locator.toString())
    }

    /** A downloaded book becomes a reading session only when the reader intentionally opens it. */
    suspend fun beginReading(publication: NovelPublicationEntity, locator: JSONObject?) {
        val id = stateId(publication.scope, publication.workId)
        if (dao.state(id) != null) return
        val revision = if (LibraryResources.offlineOnly) 0 else try {
            withTimeout(1_500) { api.json(connection(publication.scope), listOf("me", "progress", publication.workId)).optLong("revision") }
        } catch (_: TimeoutCancellationException) { 0 } catch (e: CancellationException) { throw e } catch (_: Exception) { 0 }
        val mapping = NovelPublicationMap(JSONObject(publication.mappingJson))
        val position = locator?.let(mapping::position)?.put("asset_id", publication.assetId)?.toString().orEmpty()
        database.withTransaction {
            if (dao.state(id) == null) dao.putState(NovelReadingStateEntity(id, publication.scope, publication.workId, UUID.randomUUID().toString(), revision = revision, localPosition = position))
        }
    }

    /** Only a clean snapshot can adopt an unchanged remote position without a user decision. */
    suspend fun checkForeground(pub: NovelPublicationEntity, stillCurrent: () -> Boolean) {
        if (LibraryResources.offlineOnly || !stillCurrent()) return
        val c = connections().singleOrNull { novelScope(it) == pub.scope } ?: return
        ProgressWriter.flush()
        val initial = dao.state(stateId(pub.scope, pub.workId)) ?: return
        if (initial.conflictJson.isNotBlank() || initial.localPosition.isBlank()) return
        if (initial.pending) { schedule(context); return }
        val local = JSONObject(initial.localPosition)
        if (local.optString("version_id") != pub.versionId || !stillCurrent()) return
        val remote = kotlinx.coroutines.withTimeoutOrNull(5000L) {
            api.json(c, listOf("me", "progress", pub.workId))
        } ?: return
        val revision = remote.optLong("revision")
        if (revision <= initial.revision || remote.optString("work_id", pub.workId) != pub.workId ||
            remote.optString("version_id").isBlank() || remote.optString("chapter_id").isBlank() ||
            remote.optDouble("ratio") !in 0.0..1.0 || !stillCurrent()) return
        val here = local.optJSONObject("anchor")?.optJSONObject("text_v1")
        val there = remote.optJSONObject("anchor")?.optJSONObject("text_v1")
        val same = listOf("version_id", "chapter_id").all { local.optString(it) == remote.optString(it) } &&
            if (here != null && there != null) {
                here.optString("text_hash").isNotBlank() && here.optString("text_hash") == there.optString("text_hash") &&
                    here.optInt("offset", -1) >= 0 && here.optInt("offset") == there.optInt("offset", -1)
            } else here == null && there == null && local.optDouble("ratio") == remote.optDouble("ratio") &&
                local.optJSONObject("anchor")?.toString() == remote.optJSONObject("anchor")?.toString()
        ProgressWriter.flush()
        database.withTransaction {
            if (dao.state(initial.id) != initial || dao.publication(pub.assetId) != pub || !stillCurrent() ||
                LibraryResources.offlineOnly || connections().none { it.id == c.id && it.retainsAccountOf(c) }) return@withTransaction
            dao.putState(if (same) initial.copy(revision = revision) else initial.copy(
                conflictJson = JSONObject().put("code", "progress_conflict").put("current", remote).toString(),
                message = "另一设备已有进度，等待选择"))
        }
    }

    /** At most one process-owned sync loop; HTTP never holds a Room transaction. */
    suspend fun sync(): Boolean = syncLock.withLock {
        if (LibraryResources.offlineOnly) return@withLock true
        var retry = false
        for (c in connections()) for (initial in dao.pending(novelScope(c))) {
            var rounds = 0
            while (rounds++ < 8) {
                val state = database.withTransaction {
                    val current = dao.state(initial.id) ?: return@withTransaction null
                    if (!current.pending || current.conflictJson.isNotBlank()) return@withTransaction null
                    if (current.requestJson.isNotBlank()) return@withTransaction current
                    val position = JSONObject(current.localPosition)
                    val request = JSONObject().put("version_id", position.getString("version_id")).put("chapter_id", position.getString("chapter_id"))
                        .put("ratio", position.getDouble("ratio")).put("anchor", position.getJSONObject("anchor"))
                        .put("expected_revision", current.revision).put("client_id", current.clientId).put("client_seq", current.nextClientSeq + 1)
                        .put("mutation_id", UUID.randomUUID().toString())
                    current.copy(requestJson = request.toString(), requestSequence = current.localSequence, nextClientSeq = current.nextClientSeq + 1).also { dao.putState(it) }
                } ?: break
                // Scope changes or removals during a request never redirect its data to another account.
                if (connections().none { it.id == c.id && it.retainsAccountOf(c) }) break
                try {
                    val response = api.json(c, listOf("me", "progress", state.workId), method = "PUT", body = JSONObject(state.requestJson))
                    if (connections().none { it.id == c.id && it.retainsAccountOf(c) }) break
                    database.withTransaction {
                        val current = dao.state(state.id) ?: return@withTransaction
                        if (current.requestJson == state.requestJson) dao.putState(current.acknowledged(response.getLong("revision")))
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (connections().none { it.id == c.id && it.retainsAccountOf(c) }) break
                    database.withTransaction {
                        val current = dao.state(state.id) ?: return@withTransaction
                        if (current.requestJson != state.requestJson) return@withTransaction
                        val conflict = (e as? NovelApiException)?.takeIf { it.status == 409 && it.code == "progress_conflict" }
                        dao.putState(current.copy(conflictJson = conflict?.detail?.toString().orEmpty(), message = when {
                            conflict != null -> "另一设备已有进度，等待选择"
                            e is NovelApiException && e.status in setOf(401, 403) -> "Novel 认证失败，本机位置已保留，请检查连接凭据"
                            e is NovelApiException && e.status in 400..499 && e.status != 429 -> "Novel 拒绝进度（HTTP ${e.status}），本机位置已保留"
                            else -> "进度尚未同步，可稍后重试"
                        }))
                    }
                    if (e !is NovelApiException || e.status >= 500 || e.status == 429) retry = true
                    break
                }
            }
            if (rounds >= 8) retry = true
        }
        !retry
    }

    suspend fun keepLocal(scope: String, workId: String) {
        database.withTransaction {
            val state = requireNotNull(dao.state(stateId(scope, workId)))
            val conflict = JSONObject(state.conflictJson)
            require(conflict.optString("code") == "progress_conflict") { "此同步错误需要重新连接或选择有效版本" }
            val remote = conflict.optJSONObject("current")
            dao.putState(state.copy(revision = remote?.optLong("revision") ?: 0,
                localSequence = if (state.pending) state.localSequence else state.localSequence + 1,
                requestJson = "", requestSequence = 0, conflictJson = "", message = ""))
        }
        schedule(context)
    }
    suspend fun useRemote(scope: String, workId: String, reader: ProgressSession? = null): Prepared {
        ProgressWriter.flush()
        val state = requireNotNull(dao.state(stateId(scope, workId)))
        val conflict = JSONObject(state.conflictJson)
        require(conflict.optString("code") == "progress_conflict") { "此同步错误需要重新连接或选择有效版本" }
        val remote = conflict.optJSONObject("current") ?: error("另一设备没有可恢复的位置")
        val version = remote.getString("version_id")
        val chapter = remote.getString("chapter_id")
        val prepared = cachedChapter(scope, workId, version, chapter)
            ?: prepare(connection(scope), workId, version, chapter, useRemote = true)
        val publication = requireNotNull(dao.publication(prepared.asset.id))
        val mapping = NovelPublicationMap(JSONObject(publication.mappingJson))
        val locator = requireNotNull(mapping.locator(remote)).toString()
        val row = requireNotNull(mapping.chapter(chapter)).novelRowOffset()
        val fraction = (row + remote.getDouble("ratio")) / mapping.json.getInt("total").coerceAtLeast(1)
        database.withTransaction {
            val current = requireNotNull(dao.state(state.id))
            require(current.localSequence == state.localSequence && current.conflictJson == state.conflictJson) { "阅读位置刚刚变化，请重新选择" }
            check(dao.publication(prepared.asset.id) == publication && library.dao.asset(prepared.asset.id)?.revision == prepared.asset.revision) {
                "章节缓存已更换，请重新打开"
            }
            // The native reader reuses its writer within one EPUB window. Advance its sequence
            // past queued callbacks instead of destroying the session on a same-window conflict.
            val record = ContentProgressEntity(prepared.asset.id, locatorType = "text", locatorJson = locator,
                progression = fraction.coerceIn(0.0, 1.0), updatedAt = System.currentTimeMillis())
            if (reader != null && reader.record.assetId == prepared.asset.id) {
                check(library.dao.saveAndEnqueue(record, null, reader.snapshot())) { "阅读会话已切换，请重新打开" }
            } else {
                library.dao.removeProgressSession(prepared.asset.id)
                library.dao.putProgress(record)
            }
            dao.putState(current.copy(revision = remote.getLong("revision"), acknowledgedSequence = current.localSequence,
                localPosition = JSONObject(remote.toString()).put("asset_id", prepared.asset.id).toString(), requestJson = "", requestSequence = 0, conflictJson = "", message = ""))
        }
        return prepared.copy(locator = locator)
    }

    companion object {
        const val WINDOW = 3
        private val readingLock = Mutex()
        private val syncLock = Mutex()
        fun stateId(scope: String, work: String) = scopedContentId(scope, work)
        private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
        fun schedule(context: Context) {
            val manager = WorkManager.getInstance(context)
            manager.enqueueUniqueWork("novel-progress", ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<NovelProgressWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS).build())
        }
        /** Called inside the same Room transaction as the accepted versioned reader snapshot. */
        internal suspend fun record(database: ShadowMediaDatabase, asset: LibraryAssetEntity, locator: JSONObject) {
            val dao = database.novelDao()
            val publication = dao.publication(asset.id) ?: return
            val position = NovelPublicationMap(JSONObject(publication.mappingJson)).position(locator) ?: return
            val id = stateId(publication.scope, publication.workId)
            val state = dao.state(id) ?: return
            position.put("asset_id", asset.id)
            // ReaderActivity excludes its initial emission; every accepted movement is a new local snapshot.
            dao.putState(state.copy(localPosition = position.toString(), localSequence = state.localSequence + 1, updatedAt = System.currentTimeMillis()))
        }
    }
}

class NovelProgressWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = try {
        if (NovelRepository(applicationContext).sync()) Result.success() else Result.retry()
    } catch (e: CancellationException) { throw e } catch (_: Exception) { Result.retry() }
}
