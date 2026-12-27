package com.shadow.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import androidx.media3.common.Player
import com.shadow.media.model.FeatureId
import com.shadow.media.model.MediaKey
import com.shadow.media.model.NetworkPolicy
import com.shadow.media.model.PlaybackPlan
import com.shadow.media.network.ResourcePriority
import com.shadow.media.network.ResourceScheduler
import com.shadow.media.playback.FeedPreloadPool
import com.shadow.media.playback.VideoDecoderMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal fun remainingPlaybackMs(durationMs: Long, positionMs: Long, speed: Float): Long? {
    if (durationMs <= 0 || positionMs !in 0L until durationMs || !speed.isFinite() || speed <= 0f) return null
    return ((durationMs - positionMs) / speed.toDouble()).toLong()
}

private data class PreparedNext(val plan: PlaybackPlan, val resolutionMs: Long, val at: Long)

/** A resolved plan alone says nothing about the foreground player's buffer. */
internal class FeedPlaybackGate {
    private var owner: Any? = null
    private var readyPlan by mutableStateOf<PlaybackPlan?>(null, referentialEqualityPolicy())
    private var buffered by mutableStateOf(false)

    fun attach(token: Any) {
        owner = token
        readyPlan = null
    }

    fun update(token: Any, plan: PlaybackPlan, playing: Boolean, ready: Boolean, loading: Boolean,
        remainingMs: Long?, bufferedMs: Long) {
        if (owner !== token) return
        readyPlan = plan.takeIf { playing && ready && !loading && remainingMs != null && remainingMs in 1L..50_000L }
        buffered = bufferedMs > 5_000L
    }

    fun release(token: Any) {
        if (owner === token) {
            owner = null
            readyPlan = null
        }
    }

    fun allows(plan: PlaybackPlan?) = plan != null && readyPlan === plan
    fun allowsBytes(plan: PlaybackPlan?) = allows(plan) && buffered
}

@Composable
internal fun ObserveFeedPlayer(pool: FeedPreloadPool?, plan: PlaybackPlan, player: Player) {
    if (pool == null) return
    val gate = LocalVideoControlState.current.feedPlayback
    val token = remember(gate, pool, player, plan) { Any() }
    fun update() = gate.update(token, plan, player.isPlaying, player.playbackState == Player.STATE_READY, player.isLoading,
        remainingPlaybackMs(player.duration, player.currentPosition, player.playbackParameters.speed), player.totalBufferedDuration)
    DisposableEffect(token) {
        gate.attach(token)
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = update()
        }
        player.addListener(listener)
        update()
        onDispose { player.removeListener(listener); gate.release(token) }
    }
    LaunchedEffect(token) {
        while (true) { delay(500); update() }
    }
}

@Composable internal fun rememberFeedPreloading(state: MainUiState, viewModel: MainViewModel, container: AppContainer, scrolling: Boolean): FeedPreloadPool? {
    val flags by viewModel.featureFlags.collectAsStateWithLifecycle()
    val session = state.session
    if ((!state.feedMode && !state.detailQueue) || flags[FeatureId.FEED_PRELOAD] != true || session == null) return null
    val settings by container.videoPreferences.settings.collectAsStateWithLifecycle()
    if (settings.decoder != VideoDecoderMode.AUTO || NetworkPolicy.offlineOnly || state.cachedPlaybackEntry != null) return null
    val context = LocalContext.current.applicationContext
    val connectivity = remember(context) { context.getSystemService(ConnectivityManager::class.java) } ?: return null
    val unmetered by produceState(initialValue = remember(connectivity) { connectivity.hasUnmeteredNetwork() }, connectivity) {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: android.net.Network, capabilities: android.net.NetworkCapabilities) { value = connectivity.hasUnmeteredNetwork() }
            override fun onLost(network: android.net.Network) { value = connectivity.hasUnmeteredNetwork() }
        }
        try {
            connectivity.registerDefaultNetworkCallback(callback)
        } catch (_: RuntimeException) {
            value = false
            return@produceState
        }
        val saver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { value = connectivity.hasUnmeteredNetwork() }
        }
        try {
            ContextCompat.registerReceiver(context, saver, IntentFilter(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (_: RuntimeException) {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
            value = false
            return@produceState
        }
        awaitDispose {
            context.unregisterReceiver(saver)
            runCatching { connectivity.unregisterNetworkCallback(callback) }
        }
    }
    var deviceAllowed by remember { mutableStateOf(container.backgroundResourcesAllowed()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateAsState()
    val foreground = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    LaunchedEffect(foreground, container) {
        if (foreground) while (true) { deviceAllowed = container.backgroundResourcesAllowed(); delay(5000) }
    }
    val pool = remember(session, lifecycle, container) {
        FeedPreloadPool(context, session, container.clientIdentity,
            allowed = { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && connectivity.hasUnmeteredNetwork() && container.backgroundResourcesAllowed() },
            record = { metrics ->
                context.getSharedPreferences("feed_preload_metrics", Context.MODE_PRIVATE).edit {
                    putLong("bytes", metrics.bytes)
                    putLong("discardedBytes", metrics.discardedBytes)
                    putInt("hits", metrics.hits)
                    putInt("failures", metrics.failures)
                    putInt("peakPssKb", metrics.peakPssKb)
                }
            },
        )
    }
    DisposableEffect(pool) {
        viewModel.feedPreloader = pool
        onDispose { if (viewModel.feedPreloader === pool) viewModel.feedPreloader = null; pool.close() }
    }
    val gate = LocalVideoControlState.current.feedPlayback
    val active = state.playbackPlan
    val next = state.items.getOrNull(state.currentIndex + 1)?.takeIf {
        it.playbackPositionTicks == 0L && it.id.isNotBlank() && it.id != active?.itemId
    }
    val canResolve = (state.feedMode || settings.autoplayEpisodes && !settings.confirmAutoplay) &&
        foreground && unmetered && deviceAllowed && !state.isLoading &&
        gate.allows(active) && active?.itemId == state.items.getOrNull(state.currentIndex)?.id
    val canRead = canResolve && gate.allowsBytes(active)
    var prepared by remember(pool, active, state.currentIndex, next?.id) { mutableStateOf<PreparedNext?>(null) }
    fun stillCurrent(): Boolean {
        val latest = viewModel.state.value
        return gate.allows(active) && latest.screen == Screen.PLAYER &&
            (latest.feedMode || latest.detailQueue && container.videoPreferences.settings.value.autoplayEpisodes &&
                !container.videoPreferences.settings.value.confirmAutoplay) && !latest.isLoading &&
            latest.session == session && latest.playbackPlan === active && latest.currentIndex == state.currentIndex &&
            latest.items.getOrNull(latest.currentIndex + 1) == next && !NetworkPolicy.offlineOnly &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && connectivity.hasUnmeteredNetwork() &&
            container.backgroundResourcesAllowed()
    }
    LaunchedEffect(pool, active, state.currentIndex, next?.id, scrolling, canResolve, canRead, prepared) {
        // Near the end, preserve samples already prepared for handoff but don't request more bytes.
        pool.position(state.currentIndex, !scrolling && canRead, next?.id, canResolve)
        val candidate = prepared ?: return@LaunchedEffect
        if (canRead && !scrolling && candidate.plan.itemId == next?.id && stillCurrent() &&
            gate.allowsBytes(active) && SystemClock.elapsedRealtime() - candidate.at < 5_000L) {
            try { pool.add(candidate.plan, state.currentIndex + 1, candidate.resolutionMs) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Invalid speculative plans cannot interrupt current playback. */ }
        }
    }
    LaunchedEffect(pool, active, state.currentIndex, next?.id, scrolling, canResolve) {
        prepared = null
        if (scrolling || !canResolve || next == null) return@LaunchedEffect
        delay(600)
        if (!stillCurrent() || pool.preparedPlan(session, next.id) != null) return@LaunchedEffect
        try {
            if (viewModel.offlineVideo(MediaKey(session.providerId, next.id)) != null) return@LaunchedEffect
            if (!stillCurrent()) return@LaunchedEffect
            val start = SystemClock.elapsedRealtime()
            val plan = ResourceScheduler.process.run(ResourcePriority.ADJACENT) {
                if (!stillCurrent()) return@run null
                container.embyRepository.playbackPlan(session, next.id)
            } ?: return@LaunchedEffect
            ensureActive()
            if (!stillCurrent() || plan.itemId != next.id) return@LaunchedEffect
            val now = SystemClock.elapsedRealtime()
            prepared = PreparedNext(plan, now - start, now)
            delay(5_000)
            prepared = null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Foreground resolution remains independent and can retry. */ }
    }
    return pool
}

private fun ConnectivityManager.hasUnmeteredNetwork(): Boolean = try {
    restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED &&
        getNetworkCapabilities(activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
} catch (_: RuntimeException) {
    false
}
