@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.shadow.media

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shadow.media.playback.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import kotlinx.coroutines.delay
import com.shadow.media.model.ExternalSubtitle
import com.shadow.media.model.subtitleMimeType
import kotlin.math.abs
import kotlin.math.roundToInt

internal class VideoControlState {
    var panelOpen by mutableStateOf(false)
    var locked by mutableStateOf(false)
    var sleepExpired = false
    val feedPlayback = FeedPlaybackGate()
}
internal val LocalVideoControlState = compositionLocalOf { VideoControlState() }
internal val LocalMinimizeVideo = compositionLocalOf<(() -> Unit)?> { null }
private fun Context.videoActivity(): Activity? = when (this) { is Activity -> this; is ContextWrapper -> baseContext.videoActivity(); else -> null }

internal fun seriesTrackKeys(state: MainUiState): Set<String> {
    val provider = state.session?.providerId ?: return emptySet()
    if (!state.detailQueue || state.screen != Screen.PLAYER || state.selectedSeries?.id.isNullOrBlank()) return emptySet()
    val series = state.items.firstOrNull()?.seriesId?.takeIf { it.isNotBlank() } ?: return emptySet()
    if (state.items.any { it.type != "Episode" || it.id.isBlank() || it.seriesId != series }) return emptySet()
    return state.items.mapTo(mutableSetOf()) { "$provider:${it.id}" }
}

@Composable
internal fun ObserveSeriesTrackPreferences(state: MainUiState) {
    val session = state.session ?: return
    val members = remember(session, state.items, state.detailQueue, state.screen, state.selectedSeries?.id) { seriesTrackKeys(state) }
    val current = state.items.getOrNull(state.currentIndex) ?: return
    if (members.isEmpty()) return
    val context = LocalContext.current
    DisposableEffect(session, state.selectedSeries?.id, current.seriesId, members) {
        val queue = VideoPreferenceStore.get(context).beginSeriesQueue(members, "${session.providerId}:${current.id}")
        onDispose { queue.close() }
    }
}

/** The middle of the frame owns gestures, leaving native controls and top navigation accessible. */
@Composable
internal fun VideoPlayerFeatures(
    player: Player,
    position: () -> Long = { player.currentPosition },
    duration: () -> Long = { player.duration },
    canSeek: () -> Boolean = { player.isCurrentMediaItemSeekable },
    seek: (Long) -> Unit = player::seekTo,
    onSubtitle: ((ExternalSubtitle) -> Unit)? = null,
    preferenceKey: String,
    onDecoderChange: ((VideoDecoderMode) -> Unit)? = null,
    onCast: (() -> Unit)? = null,
    onHandoff: (() -> Unit)? = null,
    matchedSubtitleCount: Int = 0,
) {
    val context = LocalContext.current
    val preferences = remember(context) { VideoPreferenceStore.get(context) }
    val settings by preferences.settings.collectAsStateWithLifecycle()
    val activity = context.videoActivity()
    val state = LocalVideoControlState.current
    val audio = remember { context.getSystemService(AudioManager::class.java) }
    var hint by remember(player) { mutableStateOf<String?>(null) }
    var panel by remember(player) { mutableStateOf<String?>(null) }
    DisposableEffect(state, player, panel) {
        state.panelOpen = panel != null
        onDispose { state.panelOpen = false }
    }
    var deadline by remember(player) { mutableLongStateOf(0L) }
    var remaining by remember(player) { mutableLongStateOf(0L) }
    var trackRevision by remember(player) { mutableIntStateOf(0) }
    var speeding by remember(player) { mutableStateOf(false) }
    val latestPosition by rememberUpdatedState(position)
    val latestDuration by rememberUpdatedState(duration)
    val latestSeek by rememberUpdatedState(seek)
    val latestCanSeek by rememberUpdatedState(canSeek)
    val owner = remember(player, preferenceKey) { Any() }
    val latestOwner by rememberUpdatedState(owner)
    val drag = remember(owner) { VideoSeekDrag() }
    fun seekDuration() = if (latestCanSeek()) latestDuration() else 0L
    BackHandler(enabled = state.locked) { state.locked = false }
    DisposableEffect(owner, activity) {
        val pip = (activity as? MainActivity)?.pipPlayback
        pip?.attach(owner, player.isPlaying)
        val window = activity?.window
        val brightness = window?.attributes?.screenBrightness
        val hadKeepAwake = window?.attributes?.flags?.and(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { pip?.update(owner, isPlaying) }
            override fun onMediaItemTransition(mediaItem: androidx.media3.common.MediaItem?, reason: Int) {
                drag.cancel()
            }
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                if (owner === latestOwner && seekDuration() <= 0) drag.cancel()
            }
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) { trackRevision++ }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) trackRevision++
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (playWhenReady) state.sleepExpired = false
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            drag.cancel()
            if (pip?.release(owner) == false) return@onDispose
            state.locked = false
            state.sleepExpired = false
            if (!hadKeepAwake) window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (brightness != null) window.attributes = window.attributes.apply { screenBrightness = brightness }
        }
    }
    LaunchedEffect(deadline, player) {
        if (deadline == 0L) { remaining = 0; return@LaunchedEffect }
        while (true) {
            remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            if (remaining == 0L) { player.pause(); state.sleepExpired = true; deadline = 0; hint = "睡眠定时已暂停播放"; break }
            delay(minOf(remaining, 1000))
        }
    }
    LaunchedEffect(hint, speeding) { if (!speeding && hint != null) { delay(1500); hint = null } }
    val subtitleMode = remember(trackRevision, owner) { preferences.subtitleMode(preferenceKey) }
    val missingSubtitle = subtitleMode == SubtitleMode.MANUAL &&
        player.trackSelectionParameters.overrides.keys.none { it.type == C.TRACK_TYPE_TEXT }
    var missingNotified by remember(owner) { mutableStateOf(false) }
    LaunchedEffect(owner, trackRevision, missingSubtitle) {
        if (player.playbackState == Player.STATE_READY) {
            if (missingSubtitle && !missingNotified) hint = "手选字幕不可用，可在播放设置恢复自动选择"
            missingNotified = missingSubtitle
        }
    }
    var pickerOwner by remember { mutableStateOf<Any?>(null) }
    val subtitlePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val sameItem = pickerOwner === latestOwner
        pickerOwner = null
        if (uri != null && sameItem) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val name = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }.orEmpty()
                val mime = subtitleMimeType(name)
                if (mime == null) hint = "请选择 SRT / ASS / VTT 字幕" else onSubtitle?.invoke(ExternalSubtitle(uri.toString(), mime, name))
            } catch (_: Exception) { hint = "无法读取字幕" }
        }
    }
    if ((activity as? MainActivity)?.inPictureInPicture == true) return
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val width = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val height = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val detector = remember(owner, width, height) {
            object {
                var startBrightness = 0.5f
                var startVolume = 0
                var axis = 0
                var oldSpeed = 1f
                var wasLongPress = false
                val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
                    override fun onDown(e: MotionEvent): Boolean {
                        axis = 0; wasLongPress = false
                        drag.begin(owner, latestPosition(), seekDuration())
                        startVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                        startBrightness = activity?.window?.attributes?.screenBrightness?.takeIf { it >= 0 }
                            ?: (Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
                        return true
                    }
                    override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                        if (!state.locked && !wasLongPress) { if (player.playWhenReady) player.pause() else player.play() }
                        return true
                    }
                    override fun onDoubleTap(e: MotionEvent): Boolean {
                        val length = seekDuration()
                        if (!state.locked && owner === latestOwner && length > 0) {
                            val delta = if (e.x < width / 2) -10_000L else 10_000L
                            latestSeek((latestPosition() + delta).coerceIn(0, length))
                            hint = if (delta < 0) "快退 10 秒" else "快进 10 秒"
                        }
                        return true
                    }
                    override fun onLongPress(e: MotionEvent) {
                        if (!state.locked) { oldSpeed = player.playbackParameters.speed; player.setPlaybackSpeed(2f); speeding = true; wasLongPress = true; hint = "2 倍速" }
                    }
                    override fun onScroll(first: MotionEvent?, current: MotionEvent, dx: Float, dy: Float): Boolean {
                        if (state.locked || speeding || first == null) return true
                        val x = current.x - first.x
                        val y = first.y - current.y
                        if (axis == 0) axis = if (abs(x) > abs(y)) 1 else 2
                        if (axis == 1) {
                            val target = drag.preview(latestOwner, seekDuration(), x / width)
                            hint = if (target != null) "跳转至 ${target / 60_000}:${(target / 1000 % 60).toString().padStart(2, '0')}"
                                else "当前不可拖动"
                        } else if (first.x < width / 2) {
                            val value = (startBrightness + y / height).coerceIn(0.01f, 1f)
                            activity?.window?.let { it.attributes = it.attributes.apply { screenBrightness = value } }
                            hint = "亮度 ${(value * 100).roundToInt()}%"
                        } else {
                            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            val value = (startVolume + y / height * max).roundToInt().coerceIn(0, max)
                            audio.setStreamVolume(AudioManager.STREAM_MUSIC, value, 0)
                            hint = "音量 ${value * 100 / max.coerceAtLeast(1)}%"
                        }
                        return true
                    }
                })
                fun touch(event: MotionEvent): Boolean {
                    if (!state.locked || event.actionMasked == MotionEvent.ACTION_CANCEL) gestures.onTouchEvent(event)
                    if (event.actionMasked in listOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) {
                        if (speeding) { player.setPlaybackSpeed(oldSpeed); speeding = false; hint = null }
                        if (event.actionMasked == MotionEvent.ACTION_UP && axis == 1 && !state.locked) {
                            drag.finish(latestOwner, seekDuration())?.let(latestSeek)
                        } else drag.cancel()
                        axis = 0
                    }
                    return true
                }
                fun cancel() {
                    val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                    try { touch(event) } finally { event.recycle() }
                }
            }
        }
        val focused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
        LaunchedEffect(detector, focused) { if (!focused) detector.cancel() }
        DisposableEffect(detector) { onDispose { detector.cancel() } }
        // Lock consumes the whole frame. Otherwise reserve space for the existing controls.
        Box(Modifier.fillMaxSize().then(if (state.locked) Modifier else Modifier.padding(top = minOf(maxHeight * .15f, 120.dp), bottom = minOf(maxHeight * .25f, 240.dp)))
            .pointerInteropFilter { detector.touch(it) })
        Row(Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 8.dp, bottom = 132.dp).background(Color.Black.copy(alpha = .6f))) {
            TextButton(onClick = { state.locked = !state.locked }) { Text(if (state.locked) "解锁" else "锁定", color = Color.White) }
            if (!state.locked) {
                if (onCast != null) TextButton(onClick = onCast) { Text("投屏", color = Color.White) }
                TextButton(onClick = { panel = "设置" }) { Text(if (remaining > 0) "${(remaining + 59_999) / 60_000} 分钟" else "播放设置", color = Color.White) }
                TextButton(onClick = {
                    if (activity?.packageManager?.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE) == true) {
                        activity.enterPictureInPictureMode(android.app.PictureInPictureParams.Builder().setAspectRatio(android.util.Rational(16, 9)).build())
                    }
                }) { Text("画中画", color = Color.White) }
            }
        }
        hint?.let { Text(it, Modifier.align(Alignment.Center).background(Color.Black.copy(alpha = .7f)).padding(16.dp), color = Color.White) }
    }
    if (panel != null) AlertDialog(onDismissRequest = { panel = null }, title = { Text("播放设置") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            LocalMinimizeVideo.current?.let { minimize ->
                TextButton(onClick = { panel = null; minimize() }) { Text("小窗播放并查看待看列表") }
            }
            if (onHandoff != null) TextButton(onClick = onHandoff) { Text("设备接力") }
            Text("解码器")
            Row { VideoDecoderMode.entries.forEach { mode -> TextButton(onClick = { if (onDecoderChange != null) onDecoderChange(mode) else preferences.update { it.copy(decoder = mode) } }) { Text((if (settings.decoder == mode) "✓ " else "") + when (mode) { VideoDecoderMode.AUTO -> "自动"; VideoDecoderMode.HARDWARE -> "硬件"; VideoDecoderMode.SOFTWARE -> "软件" }) } } }
            Text("软件模式使用设备提供的软件解码器；没有兼容解码器时可切回自动。", style = MaterialTheme.typography.bodySmall)
            Row { Text("直播与影视仓自动切换线路", Modifier.weight(1f)); Switch(settings.autoSwitchLines, { value -> preferences.update { it.copy(autoSwitchLines = value) } }) }
            Row { Text("剧集自动连播", Modifier.weight(1f)); Switch(settings.autoplayEpisodes, { value -> preferences.update { it.copy(autoplayEpisodes = value) } }) }
            if (settings.autoplayEpisodes) Row {
                Text("自动连播前确认", Modifier.weight(1f))
                Switch(settings.confirmAutoplay, { value -> preferences.update { it.copy(confirmAutoplay = value) } })
            }
            Text("自动重试次数")
            FlowRow { (0..5).forEach { limit -> TextButton(onClick = { preferences.update { it.copy(retries = limit) } }) { Text((if (settings.retries == limit) "✓ " else "") + limit) } } }
            Text("默认音轨 / 字幕语言")
            for (audioLanguage in listOf(true, false)) FlowRow {
                listOf("" to "默认", "zh" to "中文", "en" to "英语", "ja" to "日语").forEach { (language, label) -> TextButton(onClick = {
                    preferences.update { if (audioLanguage) it.copy(audioLanguage = language) else it.copy(subtitleLanguage = language) }
                    preferences.applyLanguages(player)
                }) { Text((if ((if (audioLanguage) settings.audioLanguage else settings.subtitleLanguage) == language) "✓ " else "") + label) } }
            }
            Text("字幕时间偏移 ${settings.subtitleOffsetMs / 1000.0} 秒")
            Row {
                fun changeOffset(value: Int) {
                    preferences.update { it.copy(subtitleOffsetMs = value) }
                    if (canSeek()) seek(position())
                }
                TextButton(onClick = { changeOffset(settings.subtitleOffsetMs - 500) }) { Text("提前 0.5 秒") }
                TextButton(onClick = { changeOffset(0) }) { Text("归零") }
                TextButton(onClick = { changeOffset(settings.subtitleOffsetMs + 500) }) { Text("延后 0.5 秒") }
            }
            Text("字幕大小 ${(settings.subtitleScale * 100).toInt()}%")
            Slider(settings.subtitleScale, { value -> preferences.update { it.copy(subtitleScale = value) } }, valueRange = .5f..2f)
            Row { Text("字幕背景", Modifier.weight(1f)); Switch(settings.subtitleBackground, { value -> preferences.update { it.copy(subtitleBackground = value) } }) }
            Text("字幕距底部 ${(settings.subtitleBottomPadding * 100).toInt()}%")
            Slider(settings.subtitleBottomPadding, { value -> preferences.update { it.copy(subtitleBottomPadding = value) } }, valueRange = 0f..0.4f)
            Text("睡眠定时")
            Row { listOf(0, 15, 30, 60).forEach { minutes -> TextButton(onClick = { state.sleepExpired = false; deadline = if (minutes == 0) 0 else SystemClock.elapsedRealtime() + minutes * 60_000L; panel = null }) { Text(if (minutes == 0) "关闭" else "$minutes 分") } } }
            Text("播放速度")
            Row { listOf(.5f, 1f, 1.5f, 2f).forEach { speed -> TextButton(onClick = { player.setPlaybackSpeed(speed) }) { Text("${speed}x") } } }
            // Reading revision keeps the dialog current when the manifest adds tracks asynchronously.
            val tracks = remember(trackRevision, player) { player.currentTracks.groups }
            for ((type, title) in listOf(C.TRACK_TYPE_AUDIO to "音轨", C.TRACK_TYPE_TEXT to "字幕")) {
                Text(title)
                if (type == C.TRACK_TYPE_TEXT) {
                    Row {
                        TextButton(onClick = {
                            preferences.useAutomaticSubtitles(preferenceKey, player)
                            trackRevision++
                        }) { Text(if (subtitleMode == SubtitleMode.AUTO) "✓ 自动选择" else "自动选择") }
                        TextButton(onClick = {
                            preferences.saveTrack(preferenceKey, type, null)
                            preferences.restoreTracks(preferenceKey, player)
                            trackRevision++
                        }) { Text(if (subtitleMode == SubtitleMode.OFF) "✓ 关闭字幕" else "关闭字幕") }
                    }
                    if (missingSubtitle) {
                        Text("手选字幕暂不可用，当前按默认语言选择", style = MaterialTheme.typography.bodySmall)
                    }
                }
                tracks.filter { it.type == type }.forEach { group ->
                    for (index in 0 until group.length) if (group.isTrackSupported(index)) {
                        val format = group.getTrackFormat(index)
                        TextButton(onClick = {
                            preferences.saveTrack(preferenceKey, type, format)
                            trackRevision++
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, false)
                                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, listOf(index))).build()
                            panel = null
                        }) { Text((if (group.isTrackSelected(index)) "✓ " else "") + (format.label ?: format.language ?: "$title ${index + 1}")) }
                    }
                }
            }
            if (matchedSubtitleCount > 0) Text("已匹配 " + matchedSubtitleCount + " 个外挂字幕，可在字幕音轨中选择。")
            if (onSubtitle != null) TextButton(onClick = {
                pickerOwner = owner
                subtitlePicker.launch(arrayOf("*/*"))
                panel = null
            }) { Text("选择外挂字幕") }
            Text("左右滑调进度，左侧上下滑调亮度，右侧调音量；双击两侧快退/快进，长按 2 倍速。", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = { TextButton(onClick = { panel = null }) { Text("完成") } })
}
