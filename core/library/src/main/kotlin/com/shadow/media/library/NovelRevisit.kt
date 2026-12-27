package com.shadow.media.library

import com.shadow.media.database.NovelPublicationEntity
import com.shadow.media.database.NovelReadingStateEntity
import org.json.JSONObject

/** Inspecting a receipt, search match or annotation never seeds either progress store. */
class NovelRevisit internal constructor(
    val prepared: NovelRepository.Prepared,
    val publication: NovelPublicationEntity,
    val chapterId: String,
    internal val revision: Long,
    internal val initial: NovelReadingStateEntity?,
    internal val rulesRevision: Int? = null,
    val comparison: Boolean = false,
    val previewHash: String? = null,
)

/** Metadata-only when a conflict side or linked source has no verified local window. */
suspend fun NovelRepository.compareCached(scope: String, workId: String, position: JSONObject): NovelRevisit? {
    val version = position.novelId("version_id") ?: return null
    val chapter = position.novelId("chapter_id") ?: return null
    val prepared = cachedChapter(scope, workId, version, chapter) ?: return null
    val pub = dao.publication(prepared.asset.id) ?: return null
    if (pub.scope != scope || pub.workId != workId || pub.versionId != version || prepared.asset.providerId != scope) return null
    val mapping = NovelPublicationMap(JSONObject(pub.mappingJson))
    val locator = mapping.locator(position) ?: return null
    return NovelRevisit(prepared.copy(locator = locator.toString()), pub, chapter, 0, null, comparison = true)
}

/** A local annotation has no server receipt. Resolve only within the requested book and account. */
suspend fun NovelRepository.revisitCached(
    scope: String, workId: String, versionId: String, assetId: String, locator: String,
): NovelRevisit {
    val initial = dao.state(NovelRepository.stateId(scope, workId))
    val pub = requireNotNull(dao.publication(assetId)) { "原文未下载，请先下载对应版本" }
    require(pub.scope == scope && pub.workId == workId && pub.versionId == versionId) { "作品或版本已变更" }
    val mapping = NovelPublicationMap(JSONObject(pub.mappingJson))
    val location = JSONObject(locator)
    val position = requireNotNull(mapping.position(location)) { "记录没有有效的阅读位置" }
    val chapterId = position.getString("chapter_id")
    // A verified alias can retain its original workId while its package has the canonical ID.
    require(mapping.versionId == versionId &&
        position.getJSONObject("anchor").has("text_v1")) { "记录缺少准确的原文位置" }
    val revision = textRules(scope).optInt("revision")
    require(location.getJSONObject("native_text").optInt("rules_revision", revision) == revision) {
        "正文替换规则已变化，请重新查找"
    }
    val cached = requireNotNull(cachedChapter(scope, workId, versionId, chapterId)) { "原文未下载或已损坏，请重新下载" }
    val window = requireNotNull(dao.publication(cached.asset.id))
    require(window.scope == scope && window.workId == workId && window.versionId == versionId &&
        cached.asset.providerId == scope) { "章节缓存已更换，请重新打开" }
    // A missing local state has no trusted remote revision. A later write must compare against zero.
    return NovelRevisit(cached.copy(locator = locator), window, chapterId, initial?.revision ?: 0, initial, revision)
}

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
    var previewHash: String? = null
    val asset = cachedChapter(scope, work, version, chapter)?.asset ?: run {
        check(!LibraryResources.offlineOnly) { "本机没有此章，请先下载" }
        if (discover(c).optJSONObject("capabilities")?.optBoolean("excerpt_ranges_v1") == true) {
            val text = requireNotNull(evidence.cachedText(scope, version, chapter)) { "暂无已缓存的原文，请先下载此章" }
            previewHash = LibraryRepository.digest(text)
        }
        check(connection(scope).retainsAccountOf(c) && !LibraryResources.offlineOnly) { "连接已切换" }
        cache.previewWindow(c, work, version, offset, chapter).asset
    }
    val publication = requireNotNull(dao.publication(asset.id))
    val mapping = NovelPublicationMap(JSONObject(publication.mappingJson))
    val locator = requireNotNull(mapping.locator(position)) { "记录没有有效的阅读位置" }
    require(publication.scope == scope && publication.workId == work && publication.versionId == version)
    return NovelRevisit(NovelRepository.Prepared(asset, locator.toString()), publication, chapter,
        open.getLong("revision"), initial, previewHash = previewHash)
}
