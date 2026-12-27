package com.shadow.media.reading

import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp

/** Keep the same service and progress writer when the reader is closed. */
@Composable
fun NarrationOrAudioBar(audioPlaying: Boolean, audio: @Composable () -> Unit) {
    val state by ReaderNarrationService.state.collectAsState()
    val context = LocalContext.current
    var preferSpeech by remember { mutableStateOf(state.session != null && !audioPlaying) }
    LaunchedEffect(state.session, state.playing, audioPlaying) {
        if (state.playing) preferSpeech = true else if (audioPlaying) preferSpeech = false
    }
    if (state.session == null || state.assetId == null || !state.playing && (!preferSpeech || audioPlaying)) {
        audio()
        return
    }
    Surface(tonalElevation = 3.dp) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            TextButton(modifier = Modifier.weight(1f), onClick = {
                val latest = ReaderNarrationService.state.value
                if (latest.session != state.session || latest.assetId == null) return@TextButton
                context.startActivity(android.content.Intent(context, ReaderActivity::class.java)
                    .putExtra("assetId", latest.assetId).putExtra("novelLocator", latest.locator))
            }) {
                Column {
                    Text(listOf(state.book, state.title).filter(String::isNotBlank).distinct().joinToString(" · ")
                        .ifBlank { "返回朗读位置" }, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    if (state.deadline != null || state.listeningMs != null) TimerCountdown(state.deadline, state.listeningMs)
                    else if (state.stopAtChapter || state.chaptersRemaining != null) Text("剩 ${state.chaptersRemaining ?: 1} 章")
                }
            }
            TextButton(onClick = { ReaderNarrationService.command(context,
                if (state.playing) ReaderNarrationService.PAUSE else ReaderNarrationService.PLAY) }) {
                Text(if (state.playing) "暂停" else "继续")
            }
            TextButton(onClick = { ReaderNarrationService.command(context, ReaderNarrationService.STOP) }) { Text("结束") }
        }
    }
}

@Composable
internal fun NarrationControls(onFromHere: () -> Unit, onFollow: () -> Unit, onContinue: () -> Unit = onFromHere) {
    val state by ReaderNarrationService.state.collectAsState()
    val context = LocalContext.current
    fun command(action: String) = ReaderNarrationService.command(context, action)
    if (state.title.isNotBlank()) Text(state.title)
    Row {
        TextButton(onClick = { command(ReaderNarrationService.PREVIOUS) }, enabled = state.assetId != null) { Text("上一句") }
        TextButton(onClick = { if (state.playing) command(ReaderNarrationService.PAUSE) else onContinue() }) { Text(if (state.playing) "暂停" else "继续听") }
        TextButton(onClick = { command(ReaderNarrationService.NEXT) }, enabled = state.assetId != null) { Text("下一句") }
    }
    Row {
        TextButton(onClick = onFromHere) { Text("从这里听") }
        TextButton(onClick = onFollow, enabled = state.locator != null) { Text("回到正在听") }
    }
    SentenceAudition(state)
    Row {
        TextButton(onClick = { ReaderNarrationService.command(context, ReaderNarrationService.OPTIONS) { putExtra("speed", state.speed - .25f) } }) { Text("慢一点") }
        Text("${state.speed}×")
        TextButton(onClick = { ReaderNarrationService.command(context, ReaderNarrationService.OPTIONS) { putExtra("speed", state.speed + .25f) } }) { Text("快一点") }
    }
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(state.stopAtChapter, onCheckedChange = { checked ->
            ReaderNarrationService.command(context, ReaderNarrationService.OPTIONS) { putExtra("chapter", checked) }
        })
        Text("本章结束停止")
        var expanded by remember { mutableStateOf(false) }
        Box {
            TextButton(onClick = { expanded = true }) {
                Text(state.chaptersRemaining?.let { "剩 $it 章" } ?: "按章定时")
            }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                listOf(2, 3, 5, 0).forEach { count ->
                    DropdownMenuItem(text = { Text(if (count == 0) "取消按章停止" else "再听 $count 章") }, onClick = {
                        expanded = false
                        ReaderNarrationService.command(context, ReaderNarrationService.OPTIONS) { putExtra("chapters", count) }
                    })
                }
            }
        }
    }
    if (state.stopAtChapter) Text("手动跳章后，听到目标章末停止")
    if (state.chaptersRemaining != null) Text("包括正在听的章节，手动跳章不扣次数")
    var listening by remember(state.listeningMs != null) { mutableStateOf(state.listeningMs != null) }
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        RadioButton(!listening, onClick = { listening = false })
        Text("距现在")
        RadioButton(listening, onClick = { listening = true })
        Text("再听（暂停不计时）")
    }
    Row {
        listOf(15, 30, 60, 0).forEach { minutes ->
            TextButton(onClick = { ReaderNarrationService.command(context, ReaderNarrationService.OPTIONS) {
                putExtra("minutes", minutes)
                putExtra("listening", listening)
            } }) {
                Text(if (minutes == 0) "取消定时" else "$minutes 分钟")
            }
        }
    }
    if (state.deadline != null || state.listeningMs != null) TimerCountdown(state.deadline, state.listeningMs)
    if (!state.playing) {
        val jobs = rememberCoroutineScope()
        var busy by remember { mutableStateOf(false) }
        var problem by remember { mutableStateOf<String?>(null) }
        TextButton(enabled = !busy, onClick = {
            busy = true
            problem = null
            jobs.launch {
                try { ReaderNarrationService.refreshOfflineVoices(context) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { problem = e.message ?: "无法读取系统语音" }
                finally { busy = false }
            }
        }) { Text(if (busy) "正在读取音色" else "刷新本机离线音色") }
        problem?.let { Text(it) }
    }
    if (state.voices.isNotEmpty()) {
        var dialogue by remember { mutableStateOf(false) }
        Box {
            TextButton(onClick = { dialogue = true }) {
                Text("对白音色 · " + (state.voices.firstOrNull { it.first == state.dialogueVoice }?.first ?: "跟随旁白"))
            }
            DropdownMenu(dialogue, onDismissRequest = { dialogue = false }) {
                (listOf("" to "跟随旁白") + state.voices).forEach { (name, language) ->
                    DropdownMenuItem(text = { Text("$language $name") }, onClick = {
                        dialogue = false
                        ReaderNarrationService.command(context, ReaderNarrationService.OPTIONS) { putExtra("dialogue", name) }
                    })
                }
            }
        }
        var expanded by remember { mutableStateOf(false) }
        Box {
            TextButton(onClick = { expanded = true }) { Text("音色 · ${state.voices.firstOrNull { it.first == state.voice }?.second ?: "系统默认"}") }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                DropdownMenuItem(text = { Text("跟随系统离线音色") }, onClick = {
                    expanded = false
                    ReaderNarrationService.command(context, ReaderNarrationService.OPTIONS) { putExtra("voice", "") }
                })
                state.voices.forEach { (name, language) ->
                    DropdownMenuItem(text = { Text("$language · $name") }, onClick = {
                        expanded = false
                        ReaderNarrationService.command(context, ReaderNarrationService.OPTIONS) { putExtra("voice", name) }
                    })
                }
            }
        }
    }
    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    TextButton(onClick = {
        runCatching { context.startActivity(android.content.Intent("com.android.settings.TTS_SETTINGS")) }
    }) { Text("系统语音设置") }
    TextButton(onClick = { command(ReaderNarrationService.STOP); onFollow() }, enabled = state.assetId != null) { Text("结束听读，回正文") }
}

@Composable
private fun TimerCountdown(deadline: Long?, listeningMs: Long?) {
    val now by produceState(SystemClock.elapsedRealtime(), deadline) {
        do {
            value = SystemClock.elapsedRealtime()
            if (deadline == null || value >= deadline) break
            delay(1000L)
        } while (true)
    }
    val seconds = ((deadline?.minus(now) ?: listeningMs ?: 0L).coerceAtLeast(0L) + 999) / 1000
    val label = when {
        listeningMs == null -> "距停止"
        deadline == null -> "计时暂停，还可听"
        else -> "还可听"
    }
    Text("$label ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}")
}
