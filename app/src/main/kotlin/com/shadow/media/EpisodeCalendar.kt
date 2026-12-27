package com.shadow.media

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import androidx.work.*
import com.shadow.media.library.LibraryRepository
import com.shadow.media.model.MediaItem
import com.shadow.media.model.scopedContentId
import org.json.JSONObject
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit

private const val AIR_CHANNEL = "episode_air"
private fun airTime(value: String?) = runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }.getOrNull()
private fun alarmKey(key: String) = "air-" + LibraryRepository.digest(key)

/** Keep episodes omitted from a later page. Only an explicit unfollow removes a series. */
internal class EpisodeCalendar(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("local_episode_calendar", Context.MODE_PRIVATE)
    private fun id(provider: String, series: String) = scopedContentId(provider, series)
    fun follows(provider: String, series: String) = prefs.contains(id(provider, series))
    fun alerts(provider: String, series: String) = snapshot(provider, series)?.optBoolean("alerts") == true
    private fun snapshot(provider: String, series: String) = prefs.getString(id(provider, series), null)
        ?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun entries(provider: String): List<MediaItem> = prefs.all.entries.filter { it.key.startsWith(scopedContentId(provider)) }
        .flatMap { (_, json) ->
            val book = runCatching { JSONObject(json as String) }.getOrNull() ?: return@flatMap emptyList()
            val rows = book.optJSONObject("episodes") ?: return@flatMap emptyList()
            rows.keys().asSequence().mapNotNull { key ->
                val row = rows.optJSONObject(key) ?: return@mapNotNull null
                MediaItem(row.optString("id"), row.optString("title"), "Episode", book.optString("title"),
                    row.optInt("season").takeUnless { row.isNull("season") }, row.optInt("number").takeUnless { row.isNull("number") },
                    row.optLong("duration").takeIf { it > 0 }, 0L, row.optBoolean("played"), false,
                    seriesId = book.optString("series"), premiereDate = row.optString("air").takeIf { it.isNotBlank() })
            }.toList()
        }

    fun update(provider: String, series: MediaItem, page: List<MediaItem>, alerts: Boolean) = synchronized(prefs) {
        val old = snapshot(provider, series.id)
        val rows = old?.optJSONObject("episodes") ?: JSONObject()
        for (episode in page) {
            if (episode.type != "Episode" || episode.seriesId != series.id || episode.id.isBlank()) continue
            val key = episodeMarkKey(provider, episode)
            rows.put(key, JSONObject().put("id", episode.id).put("title", episode.name)
                .put("scheduled", rows.optJSONObject(key)?.optLong("scheduled", 0) ?: 0L)
                .put("season", episode.seasonNumber).put("number", episode.episodeNumber)
                .put("duration", episode.runTimeTicks).put("played", episode.played)
                .put("air", episode.premiereDate.orEmpty()))
        }
        val value = JSONObject().put("title", series.name).put("series", series.id)
            .put("alerts", alerts).put("episodes", rows)
        val now = System.currentTimeMillis()
        for (key in rows.keys()) {
            val row = rows.getJSONObject(key)
            val at = airTime(row.optString("air"))
            val previous = row.optLong("scheduled", 0)
            val wanted = at?.takeIf { alerts && it > now && !row.optBoolean("played") }
            if (wanted == null) {
                if (previous > 0) cancel(key)
                row.remove("scheduled")
            } else if (previous != wanted) {
                val request = OneTimeWorkRequestBuilder<EpisodeReminder>()
                    .setInputData(workDataOf("provider" to provider, "series" to series.id, "key" to key, "at" to wanted))
                    .setInitialDelay(wanted - now, TimeUnit.MILLISECONDS).build()
                WorkManager.getInstance(app).enqueueUniqueWork(alarmKey(key), ExistingWorkPolicy.REPLACE, request)
                row.put("scheduled", wanted)
            }
        }
        prefs.edit { putString(id(provider, series.id), value.toString()) }
    }

    private fun cancel(key: String) {
        val name = alarmKey(key)
        WorkManager.getInstance(app).cancelUniqueWork(name)
        app.getSystemService(NotificationManager::class.java).cancel(name, 0)
    }
    fun remove(provider: String, series: String) = synchronized(prefs) {
        val rows = snapshot(provider, series)?.optJSONObject("episodes")
        prefs.edit { remove(id(provider, series)) }
        if (rows != null) for (key in rows.keys()) {
            if (rows.optJSONObject(key)?.optLong("scheduled", 0) != 0L) cancel(key)
        }
    }
    fun forget(provider: String) {
        prefs.all.filterKeys { it.startsWith(scopedContentId(provider)) }.values.forEach { json ->
            runCatching { remove(provider, JSONObject(json as String).getString("series")) }
        }
    }
    fun notifyIfCurrent(provider: String, series: String, key: String, at: Long) = synchronized(prefs) {
        val book = snapshot(provider, series) ?: return@synchronized
        val row = book.optJSONObject("episodes")?.optJSONObject(key) ?: return@synchronized
        if (!book.optBoolean("alerts") || airTime(row.optString("air")) != at ||
            System.currentTimeMillis() - at !in 0L..86_400_000L || EpisodeWatchMarks(app).watched(key)) return@synchronized
        val manager = app.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return@synchronized
        manager.createNotificationChannel(NotificationChannel(AIR_CHANNEL, "追剧提醒", NotificationManager.IMPORTANCE_DEFAULT))
        manager.notify(alarmKey(key), 0, Notification.Builder(app, AIR_CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher).setContentTitle(book.optString("title"))
            .setContentText(row.optString("title") + " 已到计划播出时间").setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).build())
    }
}

class EpisodeReminder(app: Context, parameters: WorkerParameters) : Worker(app, parameters) {
    override fun doWork(): Result {
        val container = (applicationContext as ShadowMediaApplication).container
        val provider = inputData.getString("provider") ?: return Result.failure()
        val series = inputData.getString("series") ?: return Result.failure()
        val key = inputData.getString("key") ?: return Result.failure()
        if (container.sessionStore.loadAll().none { it.providerId == provider }) return Result.success()
        try { container.episodeCalendar.notifyIfCurrent(provider, series, key, inputData.getLong("at", 0)) }
        catch (_: SecurityException) { return Result.failure() }
        return Result.success()
    }
}

@Composable internal fun SeriesCalendarControls(provider: String, series: MediaItem, page: List<MediaItem>) = key(provider, series.id) {
    val context = LocalContext.current
    val calendar = remember { EpisodeCalendar(context) }
    var follows by remember { mutableStateOf(calendar.follows(provider, series.id)) }
    var alerts by remember { mutableStateOf(calendar.alerts(provider, series.id)) }
    var denied by remember { mutableStateOf(false) }
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        denied = !it
        if (follows) alerts = it
    }
    LaunchedEffect(page, follows, alerts, series.name) {
        if (follows) calendar.update(provider, series, page, alerts)
    }
    Column {
        TextButton(onClick = {
            if (follows) { calendar.remove(provider, series.id); alerts = false }
            follows = !follows
        }) { Text(if (follows) "取消本机追剧" else "加入本机追剧日历") }
        if (follows) {
            Text("收录已加载分集，重新打开详情时更新。仅有明确时刻的分集可提醒。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = {
                if (!alerts && Build.VERSION.SDK_INT >= 33) grant.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                else alerts = !alerts
            }) { Text(if (alerts) "关闭播出提醒" else "开启播出提醒") }
            if (denied) Text("未获通知权限，仍可查看日历")
        }
    }
}
