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
internal fun JSONObject.mergeNovelPage(
    start: Int,
    previous: List<JSONObject> = emptyList(),
    key: (JSONObject) -> String = ::novelCatalogKey,
): JSONObject {
    require(optInt("offset", start) == start) { "分页位置已变化，请刷新列表" }
    val rows = novelObjects("items")
    val end = start.toLong() + rows.size
    put("_has_more", rows.isNotEmpty() && end < optInt("total"))
    put("_next", end)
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
