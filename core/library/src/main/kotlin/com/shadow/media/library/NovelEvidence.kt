package com.shadow.media.library

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** Explicitly requested reads and confirmations. Never store excerpts in the catalog page cache. */
class NovelEvidence internal constructor(private val repository: NovelRepository, private val api: NovelApi) {
    private suspend fun <T> request(scope: String, feature: String, block: suspend JSONObject.(CatalogConnection) -> T): T {
        check(!LibraryResources.offlineOnly) { "离线模式下只可查看本机记录" }
        val connection = repository.connection(scope)
        val capabilities = repository.discover(connection).getJSONObject("capabilities")
        check(capabilities.opt(feature) == true) { "当前服务未提供这项能力，本机记录已保留" }
        fun checkAccount() = check(!LibraryResources.offlineOnly && repository.connection(scope) == connection) { "连接已切换" }
        currentCoroutineContext().ensureActive()
        checkAccount()
        val result = capabilities.block(connection)
        currentCoroutineContext().ensureActive()
        checkAccount()
        return result
    }

    suspend fun cachedText(scope: String, version: String, chapter: String): String? =
        request(scope, "excerpt_ranges_v1") { c ->
            val response = api.json(c, listOf("chapters", chapter), listOf("navigation" to "true", "cached_only" to "true"))
            if (response.length() == 0) return@request null
            verifiedBody(response, version, chapter)
        }

    /** Called only after the user has chosen a source and a concrete chapter for reading. */
    suspend fun selectedText(scope: String, version: String, chapter: String): String =
        request(scope, "chapters") { c ->
            verifiedBody(api.json(c, listOf("chapters", chapter), listOf("navigation" to "true")), version, chapter)
        }

    private fun verifiedBody(response: JSONObject, version: String, chapter: String): String {
        require(response.getString("id") == chapter && response.getString("version_id") == version &&
            response.optString("rules_warning").isBlank()) { "章节、版本或净化规则不匹配" }
        val body = requireNotNull(response.opt("content") as? String) { "章节正文为空" }
        val text = body.splitToSequence(Regex("\\r\\n|[\\n\\r\\u000B\\u000C\\u001C-\\u001E\\u0085\\u2028\\u2029]"))
            .filter { it.isNotBlank() }.joinToString("\n")
        require(text.isNotBlank() && LibraryRepository.digest(text) == response.getString("text_hash")) { "正文校验失败" }
        return text
    }

    suspend fun confirm(scope: String, work: String, version: String, chapter: String,
        hash: String, start: Int, end: Int, listening: Boolean = false) = request(scope, "read_intervals_v1") { c ->
        require(start >= 0 && end > start)
        val kind = if (listening) "listen" else "read"
        val result = api.json(c, listOf("works", work, "read-intervals"), method = "POST", body = JSONObject()
            .put("version_id", version).put("chapter_id", chapter).put("text_hash", hash)
            .put("start", start).put("end", end).put("kind", kind))
        val ranges = result.getJSONArray(kind)
        check((0 until ranges.length()).any { i ->
            val range = ranges.getJSONArray(i)
            range.getInt(0) <= start && range.getInt(1) >= end
        }) { "服务未确认所选区间" }
    }

    suspend fun search(scope: String, work: String, version: String, chapter: String, hash: String,
        offset: Int, term: String, continuation: JSONObject? = null, direction: String = "reverse",
        range: String = "confirmed", aliases: Boolean = false, person: String? = null) = request(scope, "evidence_search_v1") { c ->
        require(term.isNotBlank() && term.codePointCount(0, term.length) <= 200)
        require(range in setOf("confirmed", "before", "all") && direction in setOf("forward", "reverse"))
        val body = JSONObject().put("version_id", version).put("anchor_id", chapter).put("text_hash", hash)
            .put("offset", offset).put("scope", range).put("terms", JSONArray().put(term)).put("limit", 3)
        if (optBoolean("evidence_direction_v1")) body.put("direction", direction)
        else require(direction == if (range == "all") "forward" else "reverse") { "当前服务不支持更换方向" }
        if (aliases) {
            require(optBoolean("evidence_aliases_v1")) { "当前服务不支持按人物检索" }
            body.put("expand_aliases", true).put("person_id", person)
        }
        continuation?.keys()?.forEach { name ->
            require(name in setOf("after", "resume")) { "检索游标已变化，请重新搜索" }
            body.put(name, continuation.get(name))
        }
        api.json(c, listOf("works", work, "evidence-search"), method = "POST", body = body).also {
            check(!it.optBoolean("anchor_changed")) { "正文已变化，请重新选择" }
            if (body.has("direction")) check(it.optString("direction") == direction) { "检索方向已变化，请重试" }
        }
    }

    suspend fun shelf(scope: String, term: String, after: JSONObject?) = request(scope, "library_evidence_search_v1") { c ->
        api.json(c, listOf("evidence-search"), method = "POST", body = JSONObject().put("shelf", true)
            .put("scope", "confirmed").put("terms", JSONArray().put(term)).put("limit", 20).put("after", after))
    }

    suspend fun people(scope: String, work: String, version: String, chapter: String, hash: String, start: Int) =
        request(scope, "evidence_aliases_v1") { c ->
            api.json(c, listOf("works", work, "evidence-aliases", "list"), method = "POST", body = JSONObject()
                .put("version_id", version).put("anchor_id", chapter).put("text_hash", hash)
                .put("offset", start).put("scope", "confirmed"))
        }

    suspend fun alias(scope: String, work: String, version: String, chapter: String, hash: String,
        start: Int, term: String, person: String?, fromAnotherVersion: Boolean = false) = request(scope, "evidence_aliases_v1") { c ->
        require(term.isNotBlank() && term.length <= 200)
        if (fromAnotherVersion) require(!person.isNullOrBlank() && optBoolean("work_person_ids_v1")) {
            "当前服务不支持跨版本复用人物编号"
        }
        api.json(c, listOf("works", work, "evidence-aliases"), method = "POST", body = JSONObject()
            .put("version_id", version).put("chapter_id", chapter).put("text_hash", hash)
            .put("start", start).put("end", start + term.length).put("term", term).put("person_id", person))
            .getString("person_id")
    }

    suspend fun recap(scope: String, work: String) = request(scope, "reading_recap_v1") { c ->
        api.json(c, listOf("works", work, "recap"), listOf("scope" to "confirmed")).also {
            check(it.getString("scope") == "confirmed") { "无法确认回顾范围" }
        }
    }

    suspend fun restore(scope: String, id: String, work: String, history: JSONObject, row: JSONObject) =
        request(scope, "note_history_v1") { c ->
            val revision = history.getDouble("expected_updated_at")
            val head = history.getLong("head")
            val snapshot = row.getJSONObject("snapshot")
            require(row.getLong("id") in 1L..head && snapshot.getString("work_id") == work &&
                revision.isFinite() && revision >= 0 && history.novelObjects("items").any { it === row })
            val body = JSONObject().put("history_id", row.getLong("id")).put("head", head)
                .put("expected_updated_at", revision)
            val result = api.json(c, listOf("me", "notes", id, "restore"), method = "POST", body = body)
            check(result.getString("id") == id && result.getDouble("updated_at") > revision &&
                result.getString("work_id") == work) { "尚未确认恢复结果，请重新读取历史" }
        }

    suspend fun noteHistory(scope: String, id: String, offset: Int = 0) = request(scope, "note_history_v1") { c ->
        api.json(c, listOf("me", "notes", id, "history"), listOf("offset" to offset.toString(), "limit" to "20"))
    }

    private fun checkNote(row: JSONObject, work: String, id: String, locator: JSONObject): JSONObject {
        val anchor = locator.getJSONObject("native_text")
        val excerpt = row.getJSONObject("excerpt")
        check(row.getString("id") == id && row.getString("work_id") == work && row.getString("kind") == "note" &&
            row.getString("chapter_id") == anchor.getString("chapter_id") &&
            excerpt.getString("version_id") == anchor.getString("version_id") &&
            excerpt.getString("text_hash") == anchor.getString("text_hash") &&
            excerpt.getString("quote") == locator.getString("original_quote") &&
            excerpt.getInt("start") == anchor.getInt("offset") &&
            excerpt.getInt("end") == locator.getInt("selection_end") &&
            row.getDouble("updated_at").let { it.isFinite() && it > 0 }) { "在线摘录与本机原句或位置不同，请核对历史" }
        return row
    }

    suspend fun currentNote(scope: String, work: String, id: String, locator: JSONObject) =
        request(scope, "excerpt_ranges_v1") { c ->
            checkNote(api.json(c, listOf("me", "notes", id)), work, id, locator)
        }

    suspend fun annotate(scope: String, work: String, id: String, locator: JSONObject, previous: JSONObject, draft: String) =
        request(scope, "excerpt_ranges_v1") { c ->
            val revision = checkNote(previous, work, id, locator).getDouble("updated_at")
            require(draft.length <= 4000)
            val body = JSONObject().put("work_id", work).put("chapter_id", previous.getString("chapter_id"))
                .put("kind", "note").put("text", draft)
            val saved = api.json(c, listOf("me", "notes", id), listOf("expected_updated_at" to revision.toString()), "PUT", body)
            checkNote(saved, work, id, locator).also {
                check(it.getDouble("updated_at") > revision && it.getString("text").trim() == draft.trim()) {
                    "尚未确认保存结果，请重新读取批注"
                }
            }
        }

    suspend fun verifyNote(scope: String, id: String, revision: Double) = request(scope, "excerpt_verify_v1") { c ->
        require(revision > 0 && revision.isFinite())
        api.json(c, listOf("me", "notes", id, "verify"), method = "POST",
            body = JSONObject().put("expected_updated_at", revision)).also {
            check(it.getString("id") == id && it.getJSONObject("excerpt").getString("status") == "verified")
        }
    }

    suspend fun locate(scope: String, id: String, version: String) = request(scope, "excerpt_ranges_v1") { c ->
        api.json(c, listOf("me", "notes", id, "locate"), listOf("version_id" to version)).also {
            require(it.getString("version_id") == version)
        }
    }

    suspend fun uploadNote(scope: String, work: String, note: String, locator: JSONObject): String =
        request(scope, "excerpt_ranges_v1") { c ->
            val anchor = locator.getJSONObject("native_text")
            val start = anchor.getInt("offset")
            val end = locator.getInt("selection_end")
            val quote = locator.optString("original_quote")
            require(quote.isNotBlank() && quote.length == end - start) { "这条摘录缺少原文范围，请重新选取" }
            val excerpt = JSONObject().put("text_hash", anchor.getString("text_hash"))
                .put("version_id", anchor.getString("version_id")).put("start", start).put("end", end).put("quote", quote)
            val result = api.json(c, listOf("me", "notes", note), listOf("expected_updated_at" to "0"), "PUT",
                JSONObject().put("work_id", work).put("chapter_id", anchor.getString("chapter_id"))
                    .put("kind", "note").put("text", "").put("excerpt", excerpt))
            val saved = result.getJSONObject("excerpt")
            checkNote(result, work, note, locator)
            require(listOf("version_id", "text_hash", "start", "end", "quote").all { saved.get(it) == excerpt.get(it) })
            when (saved.getString("status")) {
                "verified" -> "服务端已核对并保存原句"
                "pending" -> "原句已提交，服务端尚未核对"
                else -> error("未收到明确的保存状态")
            }
        }
}
