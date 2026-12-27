package com.shadow.media

import com.shadow.media.database.MediaHistoryEntity
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

// episodeHistory appends the final colon. MDC work history uses the legacy external: namespace.
internal fun MediaKey.mdcHistoryPrefix() = externalHistoryKey(providerId, "$itemId:version")

private val mdcVersionPattern = Regex("[A-Za-z0-9_-]{1,128}")
internal fun String.isMdcVersion() = this != "null" && mdcVersionPattern.matches(this)

internal fun MediaKey.mdcVersionId(): String? {
    if (":version:" !in itemId) return null
    val version = itemId.substringAfter(":version:")
    require(version.isMdcVersion()) { "在线版本标识无效" }
    return version
}

internal fun UnifiedMediaItem.mdcVersionHandoff(version: String, positionMs: Long) = copy(
    key = key.copy(itemId = key.itemId.substringBefore(":version:") + ":version:" + version),
    progressMs = positionMs.coerceAtLeast(0),
)

internal data class MdcVersionProgress(
    val version: String,
    val positionMs: Long,
    val durationMs: Long?,
    val completed: Boolean,
) {
    fun handoff(work: UnifiedMediaItem) = work.mdcVersionHandoff(version, positionMs)
}

internal fun mdcVersionProgress(work: MediaKey, records: List<MediaHistoryEntity>): List<MdcVersionProgress> {
    val prefix = work.mdcHistoryPrefix()
    return records.sortedByDescending { it.lastPlayedAtEpochMs }.distinctBy { it.stableKey }.mapNotNull { row ->
        if (row.providerId != prefix.providerId || !row.itemId.startsWith(prefix.itemId + ":")) return@mapNotNull null
        val version = row.itemId.removePrefix(prefix.itemId + ":")
        if (!version.isMdcVersion()) return@mapNotNull null
        val duration = row.durationMs?.takeIf { it > 0 }
        val completed = row.completed || (duration != null && row.positionMs >= duration)
        if (!completed && row.positionMs <= 0) return@mapNotNull null
        MdcVersionProgress(version, if (completed) 0 else row.positionMs, duration, completed)
    }
}

private val localRevision = Regex("[a-f0-9]{32}")
private val localFile = Regex("/api/media/v1/swipe/queue/file/[a-zA-Z0-9_-]{1,128}/[a-zA-Z0-9_-]{1,128}")

internal fun JSONObject.isLocalWorkSource(): Boolean {
    val revision = optString("asset_revision")
    val path = optString("url")
    return localRevision.matches(revision) && optString("version_id") == "local-$revision" &&
        localFile.matches(path) && path.substringAfterLast('/') == optString("source_id")
}

internal fun JSONObject.hasSafeWorkUrl(): Boolean {
    if (optString("version_id").startsWith("local-")) return isLocalWorkSource()
    return optString("url").toHttpUrlOrNull()?.let { it.username.isEmpty() && it.password.isEmpty() } == true
}

private fun JSONObject.mdcAvailableSources(): List<JSONObject> {
    val rows = optJSONArray("sources") ?: return emptyList()
    return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.filter { row ->
        row.optBoolean("playable_in_app") && row.optBoolean("probe_ok", true) &&
            row.hasSafeWorkUrl()
    }
}

private fun JSONObject.hasMdcVersion() = !isNull("version_id") && optString("version_id").isMdcVersion()

internal fun JSONObject.mdcPlayableSources() = mdcAvailableSources().filter { it.hasMdcVersion() }

internal fun JSONObject.defaultMdcSource(): JSONObject {
    val available = mdcAvailableSources()
    check(available.isNotEmpty()) { "暂无已确认的播放线路，可在作品详情关联 Emby" }
    return available.firstOrNull { it.hasMdcVersion() } ?: error("播放线路缺少版本标识，请更新 MDC 服务后重试")
}

internal enum class MdcPlaybackAction { DEFAULT, BROWSE, RESUME }

internal data class MdcWorkPlan(
    val plan: JSONObject,
    val sources: List<JSONObject>,
    val automatic: JSONObject? = null,
    val emby: Boolean = false,
    val versionMissing: Boolean = false,
    val needsVersionSupport: Boolean = false,
)

/** A lost cut must never transfer its time to a different cut, even when only one is playable. */
internal fun mdcWorkPlan(
    plan: JSONObject, action: MdcPlaybackAction, progress: List<MdcVersionProgress>,
): MdcWorkPlan {
    if (plan.optJSONObject("emby") != null) {
        check(action == MdcPlaybackAction.DEFAULT) { "未能获取在线版本，请重新选择线路" }
        return MdcWorkPlan(plan, emptyList(), emby = true)
    }
    val resumable = progress.filterNot { it.completed }.map { it.version }.distinct()
    val ranks = resumable.withIndex().associate { it.value to it.index }
    val available = plan.mdcAvailableSources()
    val sources = available.filter { it.hasMdcVersion() }.sortedBy {
        ranks[it.getString("version_id")] ?: Int.MAX_VALUE
    }
    val automatic = when (action) {
        MdcPlaybackAction.DEFAULT -> sources.singleOrNull()
        MdcPlaybackAction.BROWSE -> null
        MdcPlaybackAction.RESUME -> sources.firstOrNull { it.getString("version_id") == resumable.firstOrNull() }
    }
    val unsupported = sources.isEmpty() && available.isNotEmpty()
    return MdcWorkPlan(plan, sources, automatic,
        versionMissing = !unsupported && action == MdcPlaybackAction.RESUME && automatic == null,
        needsVersionSupport = unsupported)
}

internal fun UnifiedMediaItem.mdcMatchQuery() = (externalIds["code"]?.takeIf { it.isNotBlank() } ?: title).trim().take(200)
