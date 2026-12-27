package com.shadow.media

import com.shadow.media.model.EmbySession
import com.shadow.media.model.PlaybackEvent
import com.shadow.media.model.PlaybackPlan

/** Late external-player callbacks belong to the account that resolved the plan, never the UI account. */
internal class PlaybackOwnership {
    private class Owner(val plan: PlaybackPlan, val session: EmbySession, var repeated: Boolean)
    private val sessions = mutableListOf<Owner>()
    fun remember(plan: PlaybackPlan, session: EmbySession) {
        val copies = sessions.filter { it.plan == plan }
        if (copies.any { it.plan === plan && it.session == session }) return
        copies.forEach { it.repeated = true }
        sessions.add(Owner(plan, session, copies.isNotEmpty()))
        while (sessions.size > 16) sessions.removeAt(0)
    }
    fun session(plan: PlaybackPlan, event: PlaybackEvent): EmbySession? {
        val owner = sessions.singleOrNull { it.plan === plan }
            ?: sessions.singleOrNull { !it.repeated && it.plan == plan } ?: return null
        if (event == PlaybackEvent.STOPPED) sessions.remove(owner)
        return owner.session
    }
}
