package com.shadow.media

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.Lifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import com.shadow.media.model.FeatureId
import com.shadow.media.model.MediaKey
import com.shadow.media.model.NetworkPolicy
import com.shadow.media.playback.FeedPreloadPool
import com.shadow.media.playback.VideoDecoderMode
import com.shadow.media.network.ResourceScheduler
import com.shadow.media.network.ResourcePriority

@Composable internal fun rememberFeedPreloading(state: MainUiState, viewModel: MainViewModel, container: AppContainer, scrolling: Boolean): FeedPreloadPool? {
    val flags by viewModel.featureFlags.collectAsStateWithLifecycle()
    val session = state.session
    if (!state.feedMode || flags[FeatureId.FEED_PRELOAD] != true || session == null) return null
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
        awaitDispose { runCatching { connectivity.unregisterNetworkCallback(callback) } }
    }
    var deviceAllowed by remember { mutableStateOf(container.backgroundResourcesAllowed()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val lifecycleState by lifecycle.currentStateAsState()
    val foreground = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    LaunchedEffect(foreground, container) {
        if (foreground) while (true) { deviceAllowed = container.backgroundResourcesAllowed(); delay(5000) }
    }
    val pool = remember(session, lifecycle, container) {
        FeedPreloadPool(context, session, container.clientIdentity,
            allowed = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && connectivity.hasUnmeteredNetwork() && container.backgroundResourcesAllowed() },
            record = { metrics -> context.getSharedPreferences("feed_preload_metrics", Context.MODE_PRIVATE).edit()
                .putLong("bytes", metrics.bytes).putLong("discardedBytes", metrics.discardedBytes).putInt("hits", metrics.hits)
                .putInt("failures", metrics.failures).putInt("peakPssKb", metrics.peakPssKb).apply() })
    }
    DisposableEffect(pool) {
        viewModel.feedPreloader = pool
        onDispose { if (viewModel.feedPreloader === pool) viewModel.feedPreloader = null; pool.close() }
    }
    val next = state.items.getOrNull(state.currentIndex + 1)?.takeIf { it.playbackPositionTicks == 0L }
    val canPreload = foreground && unmetered && deviceAllowed
    val ready = state.playbackPlan != null
    LaunchedEffect(pool, state.currentIndex, next?.id, scrolling, canPreload, ready) {
        pool.position(state.currentIndex, !scrolling && ready, next?.id, canPreload)
        if (scrolling || !ready || !canPreload || next == null) return@LaunchedEffect
        delay(600)
        if (pool.preparedPlan(session, next.id) != null || NetworkPolicy.offlineOnly) return@LaunchedEffect
        try {
            if (viewModel.offlineVideo(MediaKey(session.providerId, next.id)) != null) return@LaunchedEffect
            if (NetworkPolicy.offlineOnly || !container.backgroundResourcesAllowed() || !connectivity.hasUnmeteredNetwork()) return@LaunchedEffect
            val start = SystemClock.elapsedRealtime()
            val plan = ResourceScheduler.process.run(ResourcePriority.ADJACENT) {
                if (NetworkPolicy.offlineOnly || !connectivity.hasUnmeteredNetwork() ||
                    !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@run null
                container.embyRepository.playbackPlan(session, next.id)
            } ?: return@LaunchedEffect
            pool.add(plan, state.currentIndex + 1, SystemClock.elapsedRealtime() - start)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Foreground resolution remains independent and can retry. */ }
    }
    return pool
}

private fun ConnectivityManager.hasUnmeteredNetwork(): Boolean = try {
    getNetworkCapabilities(activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true
} catch (_: RuntimeException) {
    false
}
