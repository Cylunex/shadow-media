package com.shadow.media

import com.shadow.media.database.MediaHistoryEntity
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

// episodeHistory appends the final colon. MDC work history uses the legacy external: namespace.
internal fun MediaKey.mdcHistoryPrefix() = externalHistoryKey(providerId, "$itemId:version")

internal data class MdcVersionProgress(
    val version: String,
    val positionMs: Long,
    val durationMs: Long?,
    val completed: Boolean,
) {
    fun handoff(work: UnifiedMediaItem) = work.copy(
        key = work.key.copy(itemId = work.key.itemId + ":version:" + version),
        progressMs = positionMs,
    )
}

internal fun mdcVersionProgress(work: MediaKey, records: List<MediaHistoryEntity>): List<MdcVersionProgress> {
    val prefix = work.mdcHistoryPrefix()
    return records.sortedByDescending { it.lastPlayedAtEpochMs }.distinctBy { it.stableKey }.mapNotNull { row ->
        if (row.providerId != prefix.providerId || !row.itemId.startsWith(prefix.itemId + ":")) return@mapNotNull null
        val version = row.itemId.removePrefix(prefix.itemId + ":")
        if (version.isBlank() || version == "null" || ':' in version) return@mapNotNull null
        val duration = row.durationMs?.takeIf { it > 0 }
        val completed = row.completed || (duration != null && row.positionMs >= duration)
        if (!completed && row.positionMs <= 0) return@mapNotNull null
        MdcVersionProgress(version, if (completed) 0 else row.positionMs, duration, completed)
    }
}

private fun JSONObject.mdcAvailableSources(): List<JSONObject> {
    val rows = optJSONArray("sources") ?: return emptyList()
    return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.filter { row ->
        row.optBoolean("playable_in_app") && row.optBoolean("probe_ok", true) &&
            row.optString("url").toHttpUrlOrNull() != null
    }
}

private fun JSONObject.hasMdcVersion() = !isNull("version_id") &&
    optString("version_id").isNotBlank() && optString("version_id") != "null"

internal fun JSONObject.mdcPlayableSources() = mdcAvailableSources().filter { it.hasMdcVersion() }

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
    val resumable = progress.filterNot { it.completed }.map { it.version }
    val available = plan.mdcAvailableSources()
    val sources = available.filter { it.hasMdcVersion() }.sortedBy {
        resumable.indexOf(it.getString("version_id")).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE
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
