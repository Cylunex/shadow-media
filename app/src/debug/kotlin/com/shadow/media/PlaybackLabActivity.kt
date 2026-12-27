package com.shadow.media

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.MediaKey
import com.shadow.media.playback.PlaybackAttemptClock
import org.json.JSONObject

/** Debug source set only. Never opens a player, reads an account or sends a request. */
class PlaybackLabActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Surface { Lab() } } }
    }
}

private class LabState {
    val key = MediaKey("mdc-tvbox:demo", "site:show:A")
    val history = VideoHistorySession(key)
    var now by mutableLongStateOf(0L)
    var online by mutableStateOf(true)
    var locked by mutableStateOf(false)
    var selection by mutableStateOf(QueueSwitch(resolving = false))
    var clock = PlaybackAttemptClock({ now }, true)
    var message by mutableStateOf("等待模拟事件")
    var delayed = 0L
    var checkpoint by mutableLongStateOf(0L)
    var late by mutableLongStateOf(0L)
    fun request() {
        delayed = selection.generation
        selection = selection.request(QueueChoice("A", null, "线路 A"))
        message = "等待第 ${selection.generation} 次响应"
    }
    fun respond(json: String, token: Long = selection.generation) {
        if (!selection.resolving || token != selection.generation) {
            message = "忽略第 $token 次迟到响应"
            return
        }
        try {
            check(online) { "模拟断网" }
            val actual = decodeTvBoxSelection(key, JSONObject(json), locked)
            val id = actual.key.itemId.substringAfterLast(':')
            val choice = QueueChoice(id, actual.playlist, "线路 $id")
            val entry = ExternalMediaEntry(id, key.providerId, "样例", "about:blank")
            selection = selection.resolved(token, QueuePlayback(listOf(choice), choice,
                listOf("样例" to entry), selection.intent, actual.confirmed), QueuePosition(checkpoint))
            clock = PlaybackAttemptClock({ now }, true)
            message = "等待首帧"
        } catch (e: Exception) {
            selection = selection.rejected(token, false)
            message = e.message.orEmpty()
        }
    }
    fun event(name: String, action: () -> Unit) {
        action()
        message = "$name · 首帧 ${clock.firstFrameMs ?: "未到"} · 卡顿 ${clock.bufferingCount} 次 / ${clock.bufferingDurationMs} ms"
    }
    fun write(sequence: Long, position: Long, terminal: Boolean = false) {
        if (history.accept(sequence, terminal)) { checkpoint = position; message = "接受写入 $sequence" }
        else message = "已拒绝过期写入 $sequence"
    }
}

@Composable private fun Lab() {
    var lab by remember { mutableStateOf(LabState()) }
    val fallback = """{"requested_episode_id":"A","actual_source_id":"B","chosen":{"id":"B","line":"备用"}}"""
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp).verticalScroll(rememberScrollState())) {
        Text("播放调试台 · 仅内存模拟", style = MaterialTheme.typography.titleLarge)
        Text("时钟 ${lab.now} ms · 进度 ${lab.checkpoint} ms · ${lab.message}")
        Text("当前 ${lab.selection.current?.result?.label ?: "无"} · 候选 ${lab.selection.candidate?.result?.label ?: "无"}")
        Row {
            TextButton(onClick = { lab = LabState() }) { Text("重置") }
            TextButton(onClick = { lab.now += 1000 }) { Text("+1 秒") }
            TextButton(onClick = { lab.online = !lab.online }) { Text(if (lab.online) "模拟断网" else "恢复网络") }
            TextButton(onClick = { lab.locked = !lab.locked }) { Text(if (lab.locked) "已锁线" else "允许切换") }
        }
        Button(onClick = lab::request) { Text("发起 A 请求") }
        Row {
            TextButton(onClick = { lab.respond("{}") }) { Text("旧响应") }
            TextButton(onClick = { lab.respond(fallback) }) { Text("实际 B") }
            TextButton(onClick = { lab.respond(fallback, lab.delayed) }) { Text("旧请求晚到") }
        }
        Row {
            TextButton(onClick = { lab.selection.candidate?.let {
                lab.event("首帧") { lab.clock.frame(); lab.selection = lab.selection.presented(it, 120000L) }
            } }) { Text("首帧") }
            TextButton(onClick = { lab.selection.display?.let {
                lab.event("失败") { lab.clock.finish(); lab.selection = lab.selection.failed(it, it.start) }
            } }) { Text("失败") }
            TextButton(onClick = { lab.event("定位") { lab.clock.seek() } }) { Text("定位") }
        }
        Row {
            TextButton(onClick = { lab.event("缓冲") { lab.clock.buffering(true) } }) { Text("缓冲") }
            TextButton(onClick = { lab.event("就绪") { lab.clock.buffering(false) } }) { Text("就绪") }
            TextButton(onClick = { lab.event("暂停") { lab.clock.active(false) } }) { Text("暂停") }
            TextButton(onClick = { lab.event("继续") { lab.clock.active(true) } }) { Text("继续") }
        }
        TextButton(onClick = { lab.late = lab.history.capture() }) { Text("暂存 60 秒心跳") }
        TextButton(onClick = { lab.write(lab.history.capture(), 10000L) }) { Text("回拖到 10 秒") }
        TextButton(onClick = { lab.write(lab.late, 60000L) }) { Text("提交旧心跳") }
        TextButton(onClick = { lab.write(lab.history.capture(), 120000L, true) }) { Text("自然结束") }
    }
}
