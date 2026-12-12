package com.shadow.media.library

import com.shadow.media.database.NovelPublicationEntity
import com.shadow.media.database.NovelReadingStateEntity
import org.json.JSONObject

/** Reading a calendar receipt or a journal entry must not seed or advance either progress store. */
class NovelRevisit internal constructor(
    val prepared: NovelRepository.Prepared,
    val publication: NovelPublicationEntity,
    val chapterId: String,
    internal val revision: Long,
    internal val initial: NovelReadingStateEntity?,
)

suspend fun NovelRepository.revisit(c: CatalogConnection, row: JSONObject, historical: Boolean): NovelRevisit {
    val work = requireNotNull(row.novelId("work_id"))
    val version = requireNotNull(row.novelId("version_id"))
    val chapter = requireNotNull(row.novelId("chapter_id"))
    val scope = novelScope(c)
    val initial = dao.state(NovelRepository.stateId(scope, work))
    val saved = if (historical) requireNotNull(row.novelId("last")) else null
    val query = listOfNotNull("compact" to "true", "version_id" to version, "chapter_id" to chapter,
        saved?.let { "saved_at" to it })
    val open = live(c, listOf("works", work, "open"), query)
    val position = if (historical) {
        check(open.optString("mapping_basis") == "saved_position") { "当前服务无法回看这条记录" }
        open.getJSONObject("position").also {
            check(it.getDouble("updated_at") == saved!!.toDouble()) { "记录时间不匹配，请刷新日历" }
        }
    } else row
    check(open.getString("version_id") == version && position.novelId("version_id") == version &&
        position.novelId("chapter_id") == chapter) { "记录与当前章节不匹配" }
    val offset = open.getInt("chapter_offset")
    require(offset >= 0)
    val asset = cachedChapter(scope, work, version, chapter)?.asset
        ?: cache.window(c, work, version, offset, 1, chapter).asset
    val publication = requireNotNull(dao.publication(asset.id))
    val mapping = NovelPublicationMap(JSONObject(publication.mappingJson))
    val locator = requireNotNull(mapping.locator(position)) { "记录没有有效的阅读位置" }
    require(publication.scope == scope && publication.workId == work && publication.versionId == version)
    return NovelRevisit(NovelRepository.Prepared(asset, locator.toString()), publication, chapter,
        open.getLong("revision"), initial)
}
