package com.shadow.media.audio

import com.shadow.media.database.AudioChapterEntity
import com.shadow.media.database.AudioQueueSource
import com.shadow.media.database.MusicDao

internal data class AudioQueueMetadata(val source: AudioQueueSource, val chapters: List<AudioChapterEntity>)

/** Read each distinct asset once. Callers still create a separate player item for every occurrence. */
internal suspend fun MusicDao.queueMetadata(ids: List<String>): Map<String, AudioQueueMetadata> {
    val result = mutableMapOf<String, AudioQueueMetadata>()
    for (batch in ids.distinct().chunked(400)) {
        val sources = queueSources(batch)
        val chapters = queueChapters(batch).groupBy { it.assetId }
        for (source in sources) {
            result[source.id] = AudioQueueMetadata(source,
                chapters[source.id].orEmpty().filter { it.resourceRevision == source.revision })
        }
    }
    return result
}
