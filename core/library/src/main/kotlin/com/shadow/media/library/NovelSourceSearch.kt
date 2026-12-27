package com.shadow.media.library

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray

fun readableNovelSource(row: JSONObject): Boolean =
    row.novelStrings("capabilities").containsAll(listOf("detail", "toc", "chapter"))

data class NovelSourceFeatures(
    val searchModes: Boolean = false, val chapterOpen: Boolean = false, val intakeReuse: Boolean = false,
    val autoBind: Boolean = false, val versionPrepare: Boolean = false, val bodyPreview: Boolean = false,
    val previewSearch: Boolean = false, val previewTiming: Boolean = false, val revisionGuard: Boolean = false,
)

fun novelPreviewUrl(row: JSONObject) = row.novelId("chapter_url")?.takeIf { row.optBoolean("readable", true) }

private fun JSONObject.candidateRevision(): Long? = (opt("revision") as? Number)?.toLong()?.takeIf { it >= 0 }

private fun JSONObject.matchesPreviewSource(row: JSONObject): Boolean {
    fun matches(source: JSONObject) =
        (source.novelId("provider_id") ?: row.novelId("provider_id")) == row.novelId("provider_id") &&
            (source.novelId("bookUrl") ?: row.novelId("bookUrl")) == row.novelId("bookUrl")
    return matches(this) && optJSONObject("source")?.let(::matches) != false
}

private fun JSONObject.guardSource(row: JSONObject, features: NovelSourceFeatures) {
    if (features.revisionGuard) put("expected_provider_revision", requireNotNull(row.candidateRevision()) {
        "候选缺少书源修订，请重新搜索"
    })
}
class NovelVersionSelectionRequired(val workId: String, val versionId: String) : IllegalStateException("版本间位置无法精确恢复，请从目录选择章节")

data class NovelSourceOpening(val workId: String, val versionId: String, val chapterId: String? = null)

/** Online results and job state stay in memory; their source URLs are only sent back to Novel. */
class NovelSourceSearch(private val api: NovelApi, private val waitMillis: Long = 60_000) {
    private data class Trial(val account: CatalogConnection, val source: String, val revision: Long?,
        val toc: Boolean, val body: Boolean, val chapter: String?, val request: String)
    private val activeTrials = linkedMapOf<String, Trial>()
    private val jobs = NovelJobPoller(api)
    private data class ChoiceKey(val connection: CatalogConnection, val filter: NovelSourceFilter, val explore: Boolean)
    private data class ChoicePage(val loaded: Long, val rows: List<String>)
    private val choiceLock = Mutex()
    private val choicePages = linkedMapOf<ChoiceKey, ChoicePage>()
    suspend fun invalidateChoices() = choiceLock.withLock { choicePages.clear() }
    suspend fun choices(connection: CatalogConnection, filter: NovelSourceFilter, explore: Boolean = false,
        refresh: Boolean = false): List<JSONObject> = withContext(Dispatchers.Default) {
        choiceLock.withLock {
            val key = ChoiceKey(connection, filter, explore)
            val cached = choicePages[key]?.takeIf { !refresh && System.nanoTime() - it.loaded < 30_000_000_000L }
            if (cached != null) return@withLock cached.rows.map(::JSONObject)
            val browser = api.json(connection, listOf("source-browser"),
                listOf("mode" to if (explore) "explore" else "search") + filter.groups.map { "group_id" to it })
            val defaultScope = if (explore) NovelSourceFilter(exploreEnabled = "true")
                else NovelSourceFilter(enabled = "true", capability = "search")
            val allowed = if (filter.copy(groups = emptyList()) == defaultScope) null
                else NovelLibraryTools(api).selection(connection, filter).toSet()
            val rows = browser.novelObjects("items").filter { allowed == null || it.optString("id") in allowed }
            choicePages[key] = ChoicePage(System.nanoTime(), rows.map { it.toString() })
            while (choicePages.size > 4) choicePages.remove(choicePages.keys.first())
            rows
        }
    }

    suspend fun features(connection: CatalogConnection): NovelSourceFeatures {
        val caps = try { api.json(connection, listOf("integration")).let {
            if (it.has("capabilities")) it.novelCapabilities() else null
        } }
        catch (e: NovelApiException) { if (e.status in setOf(404, 405)) null else throw e }
        return NovelSourceFeatures(caps?.optBoolean("source_search_modes") == true,
            caps?.optBoolean("source_chapter_open") == true, caps?.optBoolean("source_intake_reuse") == true, caps?.optBoolean("source_search_auto_bind") == true,
            caps?.optBoolean("source_version_prepare") == true, caps?.optBoolean("source_body_preview") == true,
            caps?.optBoolean("source_preview_search_v1") == true, caps?.optBoolean("source_preview_timing_v1") == true,
            caps?.optBoolean("source_revision_guard_v1") == true)
    }
    suspend fun scope(connection: CatalogConnection, filter: NovelSourceFilter): List<String> {
        return choices(connection, filter).mapNotNull { it.novelId("id") }.distinct().also {
            require(it.size <= 5000) { "一次最多搜索 5000 个书源，请缩小范围" }
        }
    }

    suspend fun search(connection: CatalogConnection, query: String, onUpdate: (JSONObject) -> Unit): JSONObject {
        return search(connection, query, NovelSearchOptions(), onUpdate = onUpdate)
    }

    suspend fun search(connection: CatalogConnection, query: String, options: NovelSearchOptions,
        onJob: (String) -> Unit = {}, onUpdate: (JSONObject) -> Unit): JSONObject {
        val keyword = query.trim()
        require(keyword.isNotBlank() && keyword.length <= 200) { "请输入 1～200 字的书名或作者" }
        val job = api.json(connection, listOf("search-jobs"), method = "POST", body = options.body(keyword))
        onJob(job.getString("job_id"))
        return resumeSearch(connection, job.getString("job_id"), onUpdate)
    }

    // A search across thousands of sources may outlive a screen visit. Cancellation still stops HTTP polling.
    suspend fun resumeSearch(connection: CatalogConnection, id: String, onUpdate: (JSONObject) -> Unit): JSONObject = jobs.await(connection, id, timeoutMillis = 0, allowCancelled = true, onUpdate = onUpdate)

    suspend fun bind(connection: CatalogConnection, workId: String, row: JSONObject): JSONObject {
        require(workId.isNotBlank() && readableNovelSource(row)) { "此来源暂无可读内容" }
        val body = JSONObject().put("work_id", workId).put("provider_id", row.getString("provider_id"))
            .put("url", row.getString("bookUrl"))
        val binding = api.json(connection, listOf("source-bindings"), method = "POST", body = body)
        requireNovelWork(api, connection, workId, binding.getString("work_id"))
        awaitJob(connection, binding.getString("job_id")) {}
        return binding
    }

    suspend fun preview(connection: CatalogConnection, row: JSONObject, includeToc: Boolean = false, includeBody: Boolean = false,
        chapterUrl: String? = null, previousJob: String? = null, features: NovelSourceFeatures = NovelSourceFeatures(),
        onJob: (String?) -> Unit = {}): JSONObject {
        val target = Trial(connection, novelResultKey(row), row.candidateRevision(), includeToc || includeBody, includeBody,
            chapterUrl, if (features.previewTiming) java.util.UUID.randomUUID().toString() else "")
        val trial = if (previousJob == null || !features.previewTiming) target else {
            val last = synchronized(activeTrials) { activeTrials[previousJob] }
            if (last == null || last.copy(request = target.request) != target) {
                onJob(null)
                error("试读请求已失效，请重新试读")
            }
            last
        }
        val id = previousJob ?: run {
            val body = JSONObject()
                .put("provider_id", row.getString("provider_id")).put("url", row.getString("bookUrl"))
                .put("include_toc", trial.toc).put("include_body", includeBody).put("chapter_url", chapterUrl.orEmpty())
            body.guardSource(row, features)
            if (features.previewTiming) body.put("request_id", trial.request)
            val receipt = api.json(connection, listOf("source-previews"), method = "POST", body = body)
            if (features.revisionGuard || features.previewTiming) {
                val source = receipt.getJSONObject("source")
                require(novelResultKey(source) == trial.source && (trial.revision == null ||
                    source.candidateRevision() == trial.revision)) { "书源已变化，请重新搜索" }
            }
            receipt.novelId("job_id") ?: run {
                if (!trial.toc) return receipt
                // Older services can return the directory and sample directly, without a polling job.
                require(!features.previewTiming && !features.revisionGuard &&
                    receipt.optJSONObject("toc")?.optJSONArray("items") != null &&
                    receipt.novelId("error") == null && receipt.novelId("toc_error") == null
                ) { "试读任务未获确认，请重试" }
                require(receipt.matchesPreviewSource(row)) { "试读书源已变化，请重新搜索" }
                return checkedPreview(receipt, includeBody)
            }
        }
        if (features.previewTiming) synchronized(activeTrials) {
            activeTrials[id] = trial
            if (activeTrials.size > 64) activeTrials.remove(activeTrials.keys.first())
        }
        onJob(id)
        val result = try {
            awaitJob(connection, id) { job ->
                val partial = job.optJSONObject("result")
                if (features.previewTiming && partial != null && !partial.isNull("request_id") &&
                    partial.optString("request_id") != trial.request) {
                    synchronized(activeTrials) { activeTrials.remove(id) }
                    onJob(null)
                    error("试读请求已过期")
                }
                if (job.optString("state") in setOf("succeeded", "failed", "cancelled")) {
                    synchronized(activeTrials) { activeTrials.remove(id) }
                    onJob(null)
                }
            }.getJSONObject("result")
        } catch (e: kotlinx.coroutines.CancellationException) {
            synchronized(activeTrials) { activeTrials.remove(id) }
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                kotlinx.coroutines.withTimeoutOrNull(1500L) { runCatching { cancel(connection, id) } }
            }
            throw e
        }
        if (features.previewTiming || features.revisionGuard) {
            require(novelResultKey(result) == trial.source &&
                (!features.previewTiming || result.novelId("request_id") == trial.request) &&
                (trial.revision == null || result.optLong("provider_revision", -1) == trial.revision)) {
                "试读请求或书源已变化，请重新搜索"
            }
        }
        return checkedPreview(result, includeBody)
    }

    private fun checkedPreview(result: JSONObject, includeBody: Boolean): JSONObject {
        if (includeBody) require(result.novelId("error") == null && result.novelId("toc_error") == null &&
            result.novelId("sample_error") == null && result.optJSONObject("sample")?.novelId("text") != null) {
            "试读正文为空或未完整解析，请重新试读"
        }
        return result
    }

    /** Pick an exact, readable row from this preview. Never substitute a first or same-title chapter. */
    suspend fun previewChapter(connection: CatalogConnection, row: JSONObject, directory: JSONObject, chapterUrl: String,
        previousJob: String? = null, features: NovelSourceFeatures = NovelSourceFeatures(), onJob: (String?) -> Unit = {}): JSONObject {
        fun containsChapter(result: JSONObject): Boolean {
            if (!result.matchesPreviewSource(row)) return false
            return novelPreviewChapters(result, "", false).singleOrNull {
                it.novelId("chapter_url") == chapterUrl
            }?.let(::novelPreviewUrl) == chapterUrl
        }
        require(chapterUrl.isNotBlank() && containsChapter(directory)) { "请从当前预览目录选择可读章节" }
        val result = preview(connection, row, includeToc = true, includeBody = true,
            chapterUrl = chapterUrl, previousJob = previousJob, features = features, onJob = onJob)
        val sample = result.optJSONObject("sample")
        require(result.novelId("sample_error") == null && result.novelId("toc_error") == null &&
            result.novelId("error") == null && containsChapter(result) &&
            sample != null && sample.novelId("chapter_url") == chapterUrl && sample.novelId("text") != null) {
            "本章试读失败或目录已变化，请重新选择"
        }
        return result
    }

    suspend fun collect(connection: CatalogConnection, row: JSONObject, workId: String? = null,
        createNew: Boolean = false, features: NovelSourceFeatures = NovelSourceFeatures()): JSONObject {
        require(workId == null || workId.isNotBlank())
        require(!createNew || (workId == null && features.intakeReuse)) { "当前服务不支持单独收录选择" }
        if (workId != null && !features.intakeReuse) {
            require(readableNovelSource(row)) { "此服务暂不支持将纯资料来源关联到已有作品" }
            return api.json(connection, listOf("source-bindings"), method = "POST", body = JSONObject()
                .put("work_id", workId).put("provider_id", row.getString("provider_id")).put("url", row.getString("bookUrl")))
                .also { requireNovelWork(api, connection, workId, it.getString("work_id")) }
        }
        val body = JSONObject().put("provider_id", row.getString("provider_id")).put("url", row.getString("bookUrl"))
            .put("title", row.getString("name").take(512)).put("author", novelSourceAuthor(row).orEmpty().take(256)).put("intro", row.optString("intro").take(2000))
        row.optJSONObject("popularity")?.let { body.put("popularity", it) }
        workId?.let { body.put("work_id", it) }
        if (createNew) body.put("create_new", true)
        if (features.versionPrepare) body.put("reuse_version", true)
        body.guardSource(row, features)
        // Collection is idempotent. Keep the receipt even if a subsequent TOC job fails.
        return api.json(connection, listOf("source-results", "collect"), method = "POST", body = body).also {
            require(it.novelId("work_id") != null) { "收录结果与作品身份不一致" }
            if (workId != null) requireNovelWork(api, connection, workId, it.getString("work_id"))
        }
    }

    suspend fun automaticReceipt(connection: CatalogConnection, workId: String, row: JSONObject): JSONObject? {
        val receipt = row.optJSONObject("auto_bind")?.takeIf { it.optString("status") == "bound" } ?: return null
        requireNovelWork(api, connection, workId, receipt.getString("work_id"))
        return JSONObject(receipt.toString())
    }

    suspend fun collectionVersion(connection: CatalogConnection, receipt: JSONObject): String {
        if (receipt.novelId("job_id") == null) receipt.novelId("version_id")?.let { return it }
        val job = requireNotNull(receipt.novelId("job_id")) { "此来源没有可读目录任务" }
        return requireNotNull(awaitJob(connection, job) {}.optJSONObject("result")?.novelId("version_id")) { "目录尚无可读版本，请重试获取目录" }
    }

    suspend fun openChapter(connection: CatalogConnection, receipt: JSONObject, version: String, chapterUrl: String): NovelSourceOpening {
        require(version.isNotBlank() && chapterUrl.isNotBlank()) { "所选章节缺少固定版本或地址" }
        val body = JSONObject().put("binding_id", receipt.getString("binding_id")).put("version_id", version).put("chapter_url", chapterUrl)
        val result = api.json(connection, listOf("source-results", "open-chapter"), method = "POST", body = body)
        require(result.novelId("version_id") == version && result.novelId("chapter_id") != null) { "章节身份与所选作品版本不一致" }
        requireNovelWork(api, connection, receipt.getString("work_id"), result.getString("work_id"))
        return NovelSourceOpening(result.getString("work_id"), version, result.getString("chapter_id"))
    }

    suspend fun cancel(connection: CatalogConnection, id: String) = api.json(connection, listOf("jobs", id, "cancel"), method = "POST")

    suspend fun awaitJob(connection: CatalogConnection, id: String, onUpdate: (JSONObject) -> Unit): JSONObject =
        jobs.await(connection, id, waitMillis, onUpdate = onUpdate)

}


data class NovelSearchOptions(
    val precise: Boolean = false, val groups: List<String> = emptyList(), val providerIds: List<String>? = null,
    val excludeIds: List<String> = emptyList(), val page: Int = 1,
    val mode: String? = null, val limit: Int = 12, val workId: String? = null, val previewOnly: Boolean = false,
) {
    fun body(keyword: String): JSONObject {
        require(mode == null || mode in setOf("batch", "auto", "all")) { "搜索模式无效" }
        require(page in 1..100 && limit in 1..24 && (providerIds == null || providerIds.size in 1..(if (mode == null) 24 else 5000))) { "书源或页码超出范围" }
        return JSONObject().put("q", keyword).put("precise", precise).put("group_ids", JSONArray(groups))
            .put("exclude_ids", JSONArray(excludeIds)).put("page", page).put("limit", limit).also {
                mode?.let { mode -> it.put("mode", mode) }
                if (previewOnly) it.put("preview_only", true)
                else workId?.takeIf(String::isNotBlank)?.let { work -> it.put("work_id", work) }
                providerIds?.let { ids -> it.put("provider_ids", JSONArray(ids)) }
            }
    }
}
