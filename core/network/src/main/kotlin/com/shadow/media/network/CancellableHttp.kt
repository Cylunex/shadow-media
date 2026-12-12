package com.shadow.media.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Keep cancellation connected through the response body read, including blocked socket reads. */
internal suspend fun <T> OkHttpClient.readCancellable(request: Request, read: (Response) -> T): T =
    withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val call = newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            if (continuation.isActive) {
                continuation.resumeWith(runCatching { call.execute().use(read) })
            }
        }
    }
