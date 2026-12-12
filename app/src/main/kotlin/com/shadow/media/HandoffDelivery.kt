package com.shadow.media

import androidx.core.content.edit
import android.content.SharedPreferences
import android.os.SystemClock
import com.shadow.media.library.NovelApiException
import com.shadow.media.network.EmbyApiException
import java.util.UUID
import kotlinx.coroutines.*

/** The local token binds a playback callback to one attempt, even for two requests for the same movie. */
internal class HandoffAttempt(val navigation: Long, val token: String = UUID.randomUUID().toString())

/** Confined to the main thread. Polling must continue while another device is resolving a slow source. */
internal class HandoffDelivery(
    private val prefs: SharedPreferences,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private class Pending(val owner: String, val id: String, val navigation: Long) {
        var job: Job? = null
        var attempt: HandoffAttempt? = null
        var failures = 0
        var retryAt = 0L
        var handedOff = false
    }

    private var pending: Pending? = null

    fun acknowledgement(owner: String) = prefs.getString("handled:$owner", null)

    fun clear() {
        pending?.job?.cancel()
        pending = null
    }

    fun playerChanged(token: String?) {
        val request = pending ?: return
        if (request.handedOff && request.attempt?.token != token) stop(request)
    }

    fun started(token: String) {
        val request = pending?.takeIf { it.attempt?.token == token && it.handedOff } ?: return
        prefs.edit { putString("handled:" + request.owner, request.id) }
        pending = null
    }

    private fun stop(request: Pending) {
        // An abandoned command is suppressed locally, never reported as successfully played.
        prefs.edit { putString("abandoned:" + request.owner, request.id) }
        clear()
    }

    fun poll(
        scope: CoroutineScope,
        owner: String,
        id: String?,
        navigation: () -> Long,
        onFailure: (Exception) -> Unit,
        resolve: suspend (HandoffAttempt) -> Unit,
    ) {
        if (pending?.owner != owner || pending?.id != id) clear()
        if (id == null || acknowledgement(owner) == id || prefs.getString("abandoned:$owner", null) == id) return
        val request = pending ?: Pending(owner, id, navigation()).also { pending = it }
        // The engine owns reconnects after the handover. Never start a second player on a repeated poll.
        if (request.handedOff) return
        if (navigation() != request.navigation) return stop(request)
        if (request.job?.isActive == true || now() < request.retryAt) return
        val attempt = HandoffAttempt(request.navigation)
        request.attempt = attempt
        request.job = scope.launch {
            try {
                withTimeoutOrNull(30_000) { resolve(attempt) }
                    ?: throw java.net.SocketTimeoutException("设备接力解析超时")
                request.handedOff = true
            } catch (failure: Exception) {
                // A provider's own timeout is retryable. Cancellation by the parent must propagate.
                currentCoroutineContext().ensureActive()
                if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
                if (pending !== request) return@launch
                request.attempt = null
                if (navigation() != request.navigation) return@launch stop(request)
                val status = when (failure) {
                    is NovelApiException -> failure.status
                    is EmbyApiException -> failure.httpStatus
                    else -> null
                }
                val terminal = failure is IllegalArgumentException || failure is org.json.JSONException ||
                    (status != null && status in 400..499 && status !in setOf(408, 429))
                if (++request.failures >= 3 || terminal) {
                    stop(request)
                    onFailure(failure)
                } else {
                    request.retryAt = now() + 3000L * request.failures
                }
            }
        }
    }
}
