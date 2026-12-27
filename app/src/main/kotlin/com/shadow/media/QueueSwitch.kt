package com.shadow.media

import com.shadow.media.model.ExternalMediaEntry
import okhttp3.HttpUrl

internal data class QueueCard(
    val site: String, val id: String, val ticket: String, val title: String, val source: String,
    val season: Int? = null,
) {
    val key = com.shadow.media.model.scopedContentId(site, id, season?.toString().orEmpty())
}
internal data class QueueRetry(val site: String, val name: String, val cursor: String)
internal data class QueuePage(
    val items: List<QueueCard>, val next: String?, val failures: Int,
    val retries: List<QueueRetry> = emptyList(), val stopped: Int = 0,
)
internal data class QueueChoice(val id: String, val playlist: String?, val label: String,
    val season: Int? = null, val number: Int? = null) {
    fun matches(other: QueueChoice?) = other != null && id == other.id && playlist == other.playlist &&
        (season == null || other.season == null || season == other.season) &&
        (number == null || other.number == null || number == other.number)
    fun expandsTo(other: QueueChoice): Boolean {
        if (playlist != null || !id.startsWith("entry-")) return false
        val key = id.removePrefix("entry-")
        return key.isNotBlank() && other.id.startsWith("site-$key-") && other.id.length > key.length + 6
    }
}
internal data class QueuePlayback(
    val choices: List<QueueChoice>, val selected: QueueChoice, val streams: List<Pair<String, ExternalMediaEntry>>,
    val requested: QueueChoice? = null, val confirmed: Boolean = false, val fallbackReason: String? = null,
    val attemptId: String? = null, val officialPage: HttpUrl? = null,
) {
    init {
        require(streams.isEmpty() == (officialPage != null))
        require(officialPage == null || !confirmed)
    }

    val label get() = when {
        !confirmed -> "${selected.label} · 线路未确认"
        fallbackReason != null || requested != null && !selected.matches(requested) -> "${selected.label} · 已换线"
        else -> selected.label
    }
}

internal data class QueuePosition(
    val positionMs: Long = 0, val playing: Boolean = true, val durationMs: Long? = null, val speed: Float = 1f,
)

/** Reference identity distinguishes reselecting the same episode after A → B → A. */
internal class QueueSlot(val result: QueuePlayback, val quality: Int, val start: QueuePosition) {
    var replayRevision = 0L
        private set
    fun replayed() { replayRevision++ }
    val entry = result.streams[quality].second.copy(startPositionMs = start.positionMs, playWhenReady = start.playing)

    fun acceptsTimeline(duration: Long): Boolean {
        if (duration <= 0) return true
        if (start.positionMs > duration) return false
        return start.durationMs?.let { kotlin.math.abs(it - duration) <= maxOf(2000, it / 100) } ?: true
    }
}

/** Single-decoder handover. Keep the last presented frame's source and position until admission. */
internal data class QueueSwitch(
    val generation: Long = 0, val intent: QueueChoice? = null, val resolving: Boolean = true,
    val current: QueueSlot? = null, val candidate: QueueSlot? = null,
    val menu: QueuePlayback? = null, val failure: String? = null, val expired: Boolean = false,
    val officialPage: HttpUrl? = null,
) {
    val display get() = candidate ?: current
    val controls get() = current?.result ?: menu
    fun request(choice: QueueChoice?) = copy(generation = generation + 1, intent = choice,
        resolving = true, candidate = null, failure = null, expired = false, officialPage = null)

    fun resolved(token: Long, result: QueuePlayback, position: QueuePosition, savedMs: Long = 0L): QueueSwitch {
        if (!resolving || token != generation) return this
        // An external page is a manual action. Keep the admitted player and never create a decoder for it.
        if (result.officialPage != null) return copy(
            resolving = false, menu = current?.result ?: result, officialPage = result.officialPage,
        )
        val previous = current?.let { if (candidate == null) QueueSlot(it.result, it.quality, position) else it }
        val start = previous?.takeIf { result.selected.matches(it.result.selected) &&
            result.selected.season == it.result.selected.season && result.selected.number == it.result.selected.number }?.start
            ?: QueuePosition(positionMs = savedMs.coerceAtLeast(0), playing = position.playing, speed = position.speed)
        return copy(resolving = false, current = previous, candidate = QueueSlot(result, 0, start), menu = result)
    }

    fun rejected(token: Long, stale: Boolean): QueueSwitch =
        if (!resolving || token != generation) this else copy(resolving = false, expired = stale,
            failure = if (stale) "来源已过期" else "线路解析失败")

    fun quality(index: Int, position: QueuePosition): QueueSwitch {
        val old = current ?: return this
        if (index !in old.result.streams.indices || resolving || candidate != null) return this
        return copy(generation = generation + 1, current = QueueSlot(old.result, old.quality, position),
            candidate = QueueSlot(old.result, index, position), intent = old.result.requested,
            failure = null, expired = false, officialPage = null)
    }

    fun presented(slot: QueueSlot, duration: Long): QueueSwitch {
        if (candidate !== slot || resolving) return this
        if (!slot.acceptsTimeline(duration)) return copy(candidate = null, failure = "时间轴不匹配，请重新选择")
        return copy(current = slot, candidate = null, menu = slot.result)
    }

    fun failed(slot: QueueSlot, position: QueuePosition): QueueSwitch {
        if (display !== slot || resolving) return this
        if (candidate != null && current != null) return copy(candidate = null, failure = "切换失败，已恢复原线路")
        if (slot.quality < slot.result.streams.lastIndex) return copy(current = null,
            candidate = QueueSlot(slot.result, slot.quality + 1, if (candidate != null) slot.start else position))
        return copy(candidate = null, current = null, failure = "播放失败")
    }
}

internal class QueueEnd(val card: QueueCard, val slot: QueueSlot) {
    private val revision = slot.replayRevision
    private var cancelled = false
    fun cancel() { cancelled = true }
    fun canAdvance(visible: QueueCard?, active: QueueSlot?) =
        !cancelled && revision == slot.replayRevision && visible === card && active === slot
}
