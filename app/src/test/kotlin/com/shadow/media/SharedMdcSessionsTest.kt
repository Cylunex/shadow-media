package com.shadow.media

import android.app.Application
import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.library.NovelApiException
import com.shadow.media.library.NovelRepository
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SharedMdcSessionsTest {
    private val primary = CatalogConnection(id = "one", name = "One", kind = CatalogKind.OPDS,
        url = "https://example.com/novel/", oidcIssuer = "https://example.com/auth",
        oidcSubject = "reader", oidcAuthState = "REPLACE_SESSION")
    private val other = primary.copy(id = "two", name = "Two", oidcSubject = "other")
    private var accounts = listOf(primary, other)
    private val repository by lazy { NovelRepository(RuntimeEnvironment.getApplication(), connectionLoader = { accounts }) }
    private val manifest get() = JSONObject("""{"services":[{"id":"mdc","base_url":"https://example.com/novel/services/mdc/"}]}""")

    @Test fun failedAccountRetriesWithoutRefetchingHealthyAccountsOrReusingAnotherIdentity() = runBlocking {
        val counts = ConcurrentHashMap<String, AtomicInteger>()
        var status = 503
        val sessions = SharedMdcSessions(repository) { account ->
            counts.computeIfAbsent(account.id) { AtomicInteger() }.incrementAndGet()
            if (account.id == primary.id && status != 200) throw NovelApiException(status, "unavailable", JSONObject())
            manifest
        }
        assertEquals(listOf("One"), sessions.discover())
        status = 200
        accounts = listOf(primary, other.copy(oidcAuthState = "REPLACE_ROTATED"))
        assertTrue(sessions.discover().isEmpty())
        assertEquals(1, counts.getValue(other.id).get())
        assertEquals(2, counts.getValue(primary.id).get())
        assertEquals(listOf("shared-mdc:one", "shared-mdc:two"), sessions.connections().map { it.id })
        status = 503
        assertEquals(listOf("One"), sessions.discover(force = true))
        assertEquals(2, sessions.connections().size)
        accounts = listOf(primary.copy(oidcSubject = "someone-else"))
        assertTrue(sessions.connections().isEmpty())
        assertEquals(listOf("One"), sessions.discover())
        assertTrue(sessions.connections().isEmpty())
    }

    @Test fun slowAccountDoesNotBlockOtherDiscoveryAndAnAuthorizationFailureDropsTheService() = runBlocking {
        val secondStarted = CompletableDeferred<Unit>()
        var stage = 0
        val sessions = SharedMdcSessions(repository, timeoutMs = 300) { account ->
            if (account.id == other.id) secondStarted.complete(Unit)
            else when (stage) {
                0 -> secondStarted.await()
                1 -> awaitCancellation()
                2 -> throw NovelApiException(403, "forbidden", JSONObject())
            }
            manifest
        }
        withTimeout(5_000) {
            assertTrue(sessions.discover().isEmpty())
            stage = 1
            assertEquals(listOf("One"), sessions.discover(force = true))
            assertEquals(2, sessions.connections().size)
            stage = 2
            assertEquals(listOf("One"), sessions.discover())
            assertEquals(listOf("shared-mdc:two"), sessions.connections().map { it.id })
        }
    }

    @Test fun cancellingARefreshDoesNotPublishAPartialSnapshot() = runBlocking {
        val blocked = CompletableDeferred<Unit>()
        var refresh = false
        val sessions = SharedMdcSessions(repository) { account ->
            if (!refresh) manifest else if (account.id == primary.id) JSONObject() else {
                blocked.complete(Unit)
                awaitCancellation()
            }
        }
        sessions.discover()
        refresh = true
        val job = async { sessions.discover(force = true) }
        withTimeout(5_000) { blocked.await() }
        job.cancelAndJoin()
        assertEquals(2, sessions.connections().size)
        accounts = listOf(primary.copy(oidcAuthState = ""))
        assertTrue(sessions.connections().isEmpty())
    }
}
