package com.shadow.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CancellationException
import com.shadow.media.database.LocalMediaStateRepository
import com.shadow.media.database.PlaybackMetricEntity
import com.shadow.media.database.SourceHealthEntity
import com.shadow.media.playback.PlaybackTelemetrySink
import com.shadow.media.playback.PlaybackTelemetrySnapshot

class RoomPlaybackTelemetrySink(
    private val repository: LocalMediaStateRepository,
    private val scope: CoroutineScope,
) : PlaybackTelemetrySink {
    private val pending = Channel<PlaybackTelemetrySnapshot>(Channel.UNLIMITED)

    override fun record(snapshot: PlaybackTelemetrySnapshot) {
        pending.trySend(snapshot)
    }

    init {
        // Preserve callback order, including the read/modify/write of a host's failure count.
        scope.launch(Dispatchers.IO) {
            val finished = linkedSetOf<String>()
            for (snapshot in pending) {
                if (snapshot.id in finished) continue
                try {
                    persist(snapshot)
                    if (snapshot.terminal) {
                        finished.add(snapshot.id)
                        if (finished.size > 512) finished.remove(finished.first())
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Diagnostics must not stop subsequent samples. */ }
            }
        }
    }

    private suspend fun persist(snapshot: PlaybackTelemetrySnapshot) {
        repository.upsertPlaybackMetric(
            PlaybackMetricEntity(
                id = snapshot.id,
                providerId = snapshot.providerId,
                itemId = snapshot.itemId,
                playSessionId = snapshot.playSessionId,
                method = snapshot.method,
                requestHost = snapshot.requestHost,
                candidateIndex = snapshot.candidateIndex,
                startedAtEpochMs = snapshot.startedAtEpochMs,
                firstFrameMs = snapshot.firstFrameMs,
                bufferingCount = snapshot.bufferingCount,
                bufferingDurationMs = snapshot.bufferingDurationMs,
                errorCode = snapshot.errorCode,
                errorMessage = snapshot.errorMessage,
                completed = snapshot.completed,
            )
        )
        if (snapshot.terminal && (snapshot.errorCode != null || snapshot.completed && snapshot.firstFrameMs != null))
            updateSourceHealth(snapshot)
    }

    private suspend fun updateSourceHealth(snapshot: PlaybackTelemetrySnapshot) {
        val host = snapshot.requestHost ?: return
        val key = "${snapshot.providerId}:$host"
        val current = repository.sourceHealth(key)
        val successes = (current?.successes ?: 0) + if (snapshot.completed) 1 else 0
        val failures = (current?.failures ?: 0) + if (snapshot.completed) 0 else 1
        val averageFirstFrame = snapshot.firstFrameMs?.let { latest ->
            val previous = current?.averageFirstFrameMs
            if (previous == null) latest else ((previous * 3L) + latest) / 4L
        } ?: current?.averageFirstFrameMs
        repository.upsertSourceHealth(
            SourceHealthEntity(
                sourceKey = key,
                providerId = snapshot.providerId,
                successes = successes,
                failures = failures,
                consecutiveFailures = if (snapshot.completed) 0 else (current?.consecutiveFailures ?: 0) + 1,
                averageFirstFrameMs = averageFirstFrame,
                lastError = if (snapshot.completed) null else snapshot.errorMessage,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
        )
    }
}
