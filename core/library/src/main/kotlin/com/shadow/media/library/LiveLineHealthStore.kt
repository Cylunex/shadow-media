package com.shadow.media.library

import android.content.Context
import androidx.core.content.edit
import com.shadow.media.model.*
import org.json.JSONObject
import java.security.MessageDigest

class LiveLineHealthStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("live_line_health", 0)
    private val siteTimes = context.applicationContext.getSharedPreferences("tvbox_resolution", 0)
    private fun key(entry: ExternalMediaEntry) = MessageDigest.getInstance("SHA-256").digest(liveLineKey(entry).toByteArray()).joinToString("") { "%02x".format(it) }
    fun resolveMs(source: String, site: String): Long? =
        siteTimes.getLong("resolve:$source:$site", -1).takeIf { it >= 0 }
    @Synchronized fun recordResolve(source: String, site: String, elapsed: Long) {
        val old = resolveMs(source, site) ?: elapsed
        siteTimes.edit { putLong("resolve:$source:$site", (old * 3 + elapsed) / 4) }
    }
    @Synchronized fun health(entry: ExternalMediaEntry): LiveLineHealth = readHealth(key(entry))

    private fun readHealth(key: String): LiveLineHealth = runCatching {
        val value = JSONObject(preferences.getString(key, "{}") ?: "{}")
        LiveLineHealth(value.optInt("successes"), value.optInt("failures"), value.optInt("consecutive"), value.optLong("failedAt"))
    }.getOrDefault(LiveLineHealth())
    @Synchronized fun record(entry: ExternalMediaEntry, success: Boolean) {
        val currentKey = key(entry)
        val previous = readHealth(currentKey)
        val now = System.currentTimeMillis()
        val value = JSONObject()
            .put("successes", previous.successes + if (success) 1 else 0)
            .put("failures", previous.failures + if (success) 0 else 1)
            .put("consecutive", if (success) 0 else previous.consecutiveFailures + 1)
            .put("failedAt", if (success) previous.lastFailureMs else now)
            .put("updated", now)
        val entries = preferences.all
        preferences.edit {
            if (entries.size >= 512 && currentKey !in entries) {
                entries.map { (id, raw) ->
                    id to runCatching { JSONObject(raw as String).optLong("updated") }.getOrDefault(0L)
                }.sortedBy { it.second }.take(64).forEach { remove(it.first) }
            }
            putString(currentKey, value.toString())
        }
    }
}
