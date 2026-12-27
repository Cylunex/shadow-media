package com.shadow.media.reading

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.NovelRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

/** A short, cancellable audition. Never acquires a reader session or starts a media service. */
@Composable
internal fun SentenceAudition(state: NarrationState) {
    if (state.playing) return
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    DisposableEffect(state.session, state.assetId, state.locator, state.voice, state.dialogueVoice, state.speed) {
        onDispose { job?.cancel() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { job?.cancel() }
    fun preview(replay: Boolean, dialogue: Boolean = false) {
        if (job != null) return
        message = null
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                var marks = emptyList<Pair<IntRange, String>>()
                val text = if (replay) {
                    val library = LibraryRepository(context)
                    val novel = NovelRepository(context, library)
                    val asset = requireNotNull(library.dao.asset(requireNotNull(state.assetId))) { "图书已移除" }
                    val locator = JSONObject(requireNotNull(state.locator))
                    val pub = novel.dao.publication(asset.id)
                    val chapter = NativeTextSource(library, novel).chapter(asset, pub, locator.getString("href"))
                    chapter.revisitSelection(locator)
                    val range = requireNotNull(chapter.sentences.containing(chapter.restore(locator))) { "此处没有可重听的句子" }
                    marks = ReaderAnnotations(context, readerBookSettingsKey(asset.id, pub)).voices(chapter).mapNotNull { (span, voice) ->
                        val start = maxOf(span.first, range.first)
                        val end = minOf(span.last, range.last)
                        if (start <= end) (start - range.first)..(end - range.first) to voice else null
                    }
                    chapter.text.substring(range)
                } else if (dialogue) "我们明天再见。" else "小雨过后，屋檐还在滴水。"
                val latest = ReaderNarrationService.state.value
                if (latest.playing || latest.session != state.session || latest.assetId != state.assetId || latest.locator != state.locator)
                    return@launch
                ReadAloud(context).use { reader ->
                    reader.previewOnly = true
                    reader.speed = state.speed
                    reader.voiceName = if (dialogue) state.dialogueVoice ?: state.voice else state.voice
                    reader.dialogueVoice = state.dialogueVoice
                    reader.readText(SpeechSentences(text), 0, voiceAt = marks) { }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "暂时无法试听" }
            finally { job = null }
        }
        job?.start()
    }
    Row {
        if (job != null) TextButton(onClick = { job?.cancel() }) { Text("停止试听") }
        else {
            TextButton(onClick = { preview(false) }) { Text("试听旁白") }
            TextButton(onClick = { preview(false, true) }) { Text("试听对白") }
            if (state.assetId != null && state.locator?.contains("\"native_text\"") == true)
                TextButton(onClick = { preview(true) }) { Text("重听本句") }
        }
    }
    message?.let { Text(it) }
}
