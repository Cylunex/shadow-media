package com.shadow.media

import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.NovelRepository
import com.shadow.media.library.novelId
import com.shadow.media.library.novelObjects
import org.json.JSONArray
import org.json.JSONObject

internal fun novelCatalogKey(item: JSONObject): String =
    item.novelId("id") ?: item.optJSONObject("work")?.novelId("id") ?: item.getString("name")

/** The server paginates live lists. A repeated row still consumes a position in the response. */
private fun JSONObject.pageRows(start: Int): List<JSONObject> {
    require(start >= 0 && optInt("offset", start) == start) { "分页位置已变化，请刷新列表" }
    val count = optJSONArray("items")?.length() ?: 0
    val end = start.toLong() + count
    put("_has_more", count > 0 && end < optInt("total"))
    put("_next", end)
    return novelObjects("items")
}

/** The active screen indexes new rows once. Rebuild on back navigation to a different snapshot. */
internal class NovelCatalogPages(private val key: (JSONObject) -> String = ::novelCatalogKey) {
    private val items = linkedMapOf<String, JSONObject>()
    private var latest: JSONObject? = null

    fun append(page: JSONObject, start: Int, previous: JSONObject?): JSONObject {
        require(start == 0 || previous?.nextNovelOffset() == start) { "分页位置已变化，请刷新列表" }
        val additions = page.pageRows(start).map { key(it) to it }
        if (start == 0 || previous !== latest) {
            val restored = if (start == 0) emptyList() else previous?.novelObjects("items").orEmpty()
            val rebuilt = restored.map { key(it) to it }
            items.clear()
            rebuilt.forEach { (id, row) -> items.putIfAbsent(id, row) }
        }
        additions.forEach { (id, row) -> items.putIfAbsent(id, row) }
        // Navigation snapshots own their arrays. Never append to a page still in the back stack.
        page.put("items", JSONArray(items.values))
        latest = page
        return page
    }
}

internal fun JSONObject.mergeNovelPage(
    start: Int,
    previous: List<JSONObject> = emptyList(),
    key: (JSONObject) -> String = ::novelCatalogKey,
): JSONObject {
    val rows = pageRows(start)
    val unique = (previous + rows).distinctBy(key)
    if (previous.isNotEmpty() || unique.size != rows.size) put("items", JSONArray(unique))
    return this
}

internal fun JSONObject.nextNovelOffset(): Int? =
    optInt("_next").takeIf { it > 0 && optBoolean("_has_more") }

internal val novelAuthorSorts = listOf("title" to "书名", "recent" to "最近", "popularity" to "热度")

internal fun novelAuthorSort(sort: String): String =
    sort.takeIf { value -> novelAuthorSorts.any { it.first == value } } ?: "title"

internal suspend fun NovelRepository.createBooklistWithWork(connection: CatalogConnection, title: String, workId: String) {
    require(title.isNotBlank() && workId.isNotBlank()) { "书单名称或作品标识不能为空" }
    // Novel creates the list and its initial members in one transaction.
    mutate(connection, listOf("booklists"), "POST",
        JSONObject().put("title", title.trim()).put("work_ids", JSONArray().put(workId)))
}
