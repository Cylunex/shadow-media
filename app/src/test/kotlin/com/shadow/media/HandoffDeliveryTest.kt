package com.shadow.media

import android.app.Application
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class HandoffDeliveryTest {
    private val prefs get() = RuntimeEnvironment.getApplication().getSharedPreferences("handoff-test", 0)

    @Test fun timeoutThenRetryOnlyAcknowledgesPlaybackOfMatchingAttempt() = runTest {
        val delivery = HandoffDelivery(prefs) { testScheduler.currentTime }
        val tokens = mutableListOf<String>()
        fun poll() = delivery.poll(this, "owner", "cmd", { 1 }, { throw it }) {
            tokens += it.token
            if (tokens.size == 1) awaitCancellation()
        }
        poll()
        runCurrent()
        poll()
        advanceTimeBy(32_999)
        poll()
        runCurrent()
        assertEquals(1, tokens.size)
        assertNull(delivery.acknowledgement("owner"))
        advanceTimeBy(1)
        poll()
        runCurrent()
        assertEquals(2, tokens.distinct().size)
        delivery.started(tokens.first())
        delivery.playerChanged(tokens.last())
        assertNull(delivery.acknowledgement("owner"))
        poll()
        runCurrent()
        delivery.started(tokens.last())
        val restored = HandoffDelivery(prefs)
        assertEquals("cmd", restored.acknowledgement("owner"))
        assertNull(restored.acknowledgement("other"))
        restored.poll(this, "owner", "cmd", { 1 }, { throw it }) { fail("duplicate delivery") }
        assertEquals(2, tokens.size)
    }

    @Test fun supersededCommandCancelsResolutionAndLeavingPlayerSuppressesReplay() = runTest {
        val delivery = HandoffDelivery(prefs)
        var cancelled = false
        var latest = ""
        delivery.poll(this, "owner", "old", { 1 }, { throw it }) {
            try { awaitCancellation() } finally { cancelled = true }
        }
        runCurrent()
        delivery.poll(this, "owner", "new", { 1 }, { throw it }) { latest = it.token }
        runCurrent()
        assertTrue(cancelled)
        assertTrue(latest.isNotEmpty())
        delivery.playerChanged(null)
        delivery.started(latest)
        assertNull(delivery.acknowledgement("owner"))
        HandoffDelivery(prefs).poll(this, "owner", "new", { 2 }, { throw it }) { fail("restarted after exit") }
    }

    @Test fun navigationAbandonsRetryAndAccountChangeDiscardsOldToken() = runTest {
        val delivery = HandoffDelivery(prefs) { testScheduler.currentTime }
        var navigation = 0L
        delivery.poll(this, "account", "item", { navigation }, { throw it }) { throw IOException() }
        runCurrent()
        navigation++
        advanceTimeBy(3000)
        delivery.poll(this, "account", "item", { navigation }, { throw it }) { fail("navigation ignored") }
        var old = ""
        delivery.poll(this, "account", "next", { navigation }, { throw it }) { old = it.token }
        runCurrent()
        var active = ""
        delivery.poll(this, "other", "next", { navigation }, { throw it }) { active = it.token }
        runCurrent()
        delivery.started(old)
        assertNull(delivery.acknowledgement("account"))
        assertNull(delivery.acknowledgement("other"))
        delivery.started(active)
        assertEquals("next", delivery.acknowledgement("other"))
    }

    @Test fun terminalFailureStopsImmediatelyAndTransientFailureStopsAfterThreeAttempts() = runTest {
        val delivery = HandoffDelivery(prefs) { testScheduler.currentTime }
        val failures = mutableListOf<String?>()
        var attempts = 0
        for (id in listOf("invalid", "network")) {
            repeat(5) {
                delivery.poll(this, "owner", id, { 0 }, { failures += it.message }) {
                    attempts++
                    if (id == "invalid") throw IllegalArgumentException(id)
                    throw IOException(id)
                }
                delay(6000)
            }
        }
        assertEquals(4, attempts)
        assertEquals(listOf("invalid", "network"), failures)
        assertNull(delivery.acknowledgement("owner"))
    }
}
