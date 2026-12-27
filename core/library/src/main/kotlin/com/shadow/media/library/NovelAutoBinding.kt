package com.shadow.media.library

import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.json.JSONArray

private val sourceWhitespace = Regex("[\\s\\p{Z}]+")
private val authorPrefix = Regex("^作者\\s*[:：]\\s*")
private val unknownNames = setOf(
    "", "null", "未知", "未知作者", "作者未知", "作者待补全", "暂无", "佚名", "unknown", "anonymous",
    "无", "无作者", "待定", "待补全", "unknown author", "anon", "n/a", "none",
)

private fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
    .trim().replace(sourceWhitespace, " ").lowercase(Locale.ROOT)

private fun authorKey(value: String) = normalized(value).replace(authorPrefix, "")

/** Match only a known title and author. Normalize the work once per result list. */
private class WorkIdentity(work: JSONObject) {
    private val title = normalized(work.optString("title"))
    private val author = authorKey(work.optString("author"))
    private val known = !work.optBoolean("author_unknown") &&
        title.any(Char::isLetterOrDigit) && title !in unknownNames &&
        author.any(Char::isLetterOrDigit) && author !in unknownNames

    fun matches(source: JSONObject) = known && title == normalized(source.optString("name")) &&
        author == authorKey(novelSourceAuthor(source).orEmpty())
}

fun sameNovelIdentity(work: JSONObject, source: JSONObject): Boolean = WorkIdentity(work).matches(source)

fun novelSourceIdentity(row: JSONObject): String = com.shadow.media.model.scopedContentId(row.optString("provider_id"), row.optString("bookUrl"))

/** Stable ordering keeps streamed results usable; filtering never changes association rules. */
fun novelWorkSourceResults(work: JSONObject?, rows: List<JSONObject>, matchingOnly: Boolean = false): List<JSONObject> {
    if (work == null) return if (matchingOnly) emptyList() else rows
    val identity = WorkIdentity(work)
    if (matchingOnly) return rows.filter(identity::matches)
    val (exact, other) = rows.partition(identity::matches)
    return exact + other
}

fun novelSourceNeedsRetry(source: JSONObject): Boolean = !source.optBoolean("ok") ||
    !source.optBoolean("auto_bind_complete", true) || (source.optJSONObject("auto_bind")?.optInt("failed") ?: 0) > 0

/** Retrying a subset replaces its receipts without dropping successful results from other sources. */
fun mergeNovelSourceRetry(base: JSONObject?, incoming: JSONObject): JSONObject {
    if (base == null) return incoming
    return JSONObject(incoming.toString()).put("items", JSONArray(
        (base.novelObjects("items") + incoming.novelObjects("items")).associateBy(::novelSourceIdentity).values.toList()
    )).put("sources", JSONArray(
        (base.novelObjects("sources") + incoming.novelObjects("sources")).associateBy { it.optString("provider_id") }.values.toList()
    ))
}

/** Compatible with existing Novel services. Association does not await/download chapter bodies or move progress. */
suspend fun NovelSourceSearch.autoBindMatches(
    connection: CatalogConnection, work: JSONObject, rows: List<JSONObject>, features: NovelSourceFeatures,
    attempted: MutableSet<String>, onBound: (String, JSONObject) -> Unit, onFailure: (String, String) -> Unit,
) {
    val workId = work.novelId("id") ?: return
    val identity = WorkIdentity(work)
    for (row in rows) {
        if (row.novelId("provider_id") == null || row.novelId("bookUrl") == null) continue
        val key = novelSourceIdentity(row)
        if (features.autoBind) {
            val marker = row.optJSONObject("auto_bind") ?: continue
            if (marker.optString("status") == "skipped") continue
            try {
                val receipt = automaticReceipt(connection, workId, row)
                if (receipt != null) onBound(key, receipt)
                else onFailure(key, "${marker.optString("reason").ifBlank { "association_failed" }}：重新搜索可重试")
            } catch (e: CancellationException) { attempted.remove(key); throw e }
            catch (e: Exception) { onFailure(key, e.message ?: "无法确认关联结果") }
            continue
        }
        if (!identity.matches(row)) continue
        if (!features.intakeReuse && !readableNovelSource(row)) continue
        if (!attempted.add(key)) continue
        try { onBound(key, collect(connection, row, workId, features = features)) }
        catch (e: CancellationException) { attempted.remove(key); throw e }
        catch (e: Exception) { onFailure(key, e.message ?: "自动关联失败，可重试") }
    }
}
