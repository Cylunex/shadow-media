package com.shadow.media.reading

/** Elapsed realtime deadlines run through pauses. A listening budget has a deadline only during speech. */
internal fun NarrationState.withMinutes(minutes: Int, listening: Boolean, speaking: Boolean, now: Long): NarrationState {
    val duration = minutes.coerceIn(0, 480).takeIf { it > 0 }?.times(60_000L)
    return copy(
        listeningMs = duration.takeIf { listening },
        deadline = duration?.takeIf { !listening || speaking }?.let { now + it },
    )
}

internal fun NarrationState.withSpeech(speaking: Boolean, now: Long): NarrationState {
    val budget = listeningMs ?: return this
    return when {
        speaking && deadline == null -> copy(deadline = now + budget)
        !speaking && deadline != null && now < deadline -> copy(deadline = null, listeningMs = deadline - now)
        // An expired timer stays expired until the service processes it, including at a chapter boundary.
        else -> this
    }
}

internal fun NarrationState.withChapters(count: Int): NarrationState =
    copy(stopAtChapter = count == 1, chaptersRemaining = count.coerceIn(0, 99).takeIf { it > 1 })

internal fun NarrationState.withoutTimers() =
    copy(stopAtChapter = false, chaptersRemaining = null, listeningMs = null, deadline = null)

internal fun NarrationState.forTarget(asset: String, location: String?, sameBook: Boolean): NarrationState {
    val options = if (assetId == null || assetId == asset || sameBook) this else withoutTimers()
    return NarrationState(assetId = asset, locator = location, speed = speed, voice = voice, dialogueVoice = dialogueVoice,
        stopAtChapter = options.stopAtChapter, chaptersRemaining = options.chaptersRemaining,
        deadline = options.deadline, listeningMs = options.listeningMs)
}

/** Consume a chapter exactly once, before fetching the next one. Manual jumps keep the full budget. */
internal fun NarrationState.afterChapter(natural: Boolean, now: Long): Pair<NarrationState, Boolean> {
    if (!mayContinueNarration(this, natural, now)) return this to false
    val remaining = chaptersRemaining ?: return this to true
    if (!natural) return this to true
    return copy(chaptersRemaining = (remaining - 1).takeIf { it > 0 }) to (remaining > 1)
}
