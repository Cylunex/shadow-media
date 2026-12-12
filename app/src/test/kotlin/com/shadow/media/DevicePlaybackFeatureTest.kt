package com.shadow.media

import android.app.Application
import androidx.room.Room
import com.shadow.media.database.ShadowMediaDatabase
import com.shadow.media.database.FeedSeenDao
import com.shadow.media.database.FeedSeenEntity
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.After
import com.shadow.media.library.*
import com.shadow.media.model.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DevicePlaybackFeatureTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val database = lazy { Room.inMemoryDatabaseBuilder(app, ShadowMediaDatabase::class.java).build() }
    @After fun close() { if (database.isInitialized()) database.value.close() }

    @Test fun portableHandoffHasNoCredentialsAndSurvivesDifferentLocalConnectionIds() {
        val source = CatalogConnection(id = "one", name = "library", url = "https://example.com/media/",
            kind = CatalogKind.OPDS, token = "test-only-secret")
        val key = portableMdc(source, true)
        assertFalse(key.contains(source.token))
        assertEquals(key, portableMdc(source.copy(id = "other", name = "TV"), true))
        assertNotEquals(key, portableMdc(source.copy(token = "other-identity"), true))
        assertNotEquals(key, portableMdc(source, false))
        val now = DevicePlayback(MediaKey(key, "site:video:ep"), "片名", 345678L)
        assertEquals(now, DevicePlayback.parse(now.json()))
    }
    @Test fun syncOptInFollowsVerifiedIdentityAcrossTokenRotationAndConnectionReuse() {
        val account = CatalogConnection(id = "slot", name = "one", url = "https://example.com/",
            kind = CatalogKind.OPDS, oidcIssuer = "issuer", oidcSubject = "reader", oidcClientId = "android")
        assertEquals(account.handoffAccount(), account.copy(oidcAuthState = "refreshed").handoffAccount())
        assertNotEquals(account.handoffAccount(), account.copy(oidcSubject = "another").handoffAccount())
        assertNotEquals(account.handoffAccount(), account.copy(url = "https://example.com/other/").handoffAccount())
    }

    @Test fun sharedEpisodeLinkResolvesDifferentDeviceSlotAndRetainsPositionAndLegacyLinks() {
        val phone = CatalogConnection(id = "phone", name = "片库", url = "https://example.com/mdc/",
            kind = CatalogKind.OPDS, token = "REPLACE_ACCOUNT")
        val tv = phone.copy(id = "tv")
        val saved = MediaKey(portableMdc(phone, true), "site:film:episode")
        val link = saved.toHandoffUri(123456, accountScopedMdc = true)
        assertFalse(link.toString().contains(phone.token))
        assertFalse(link.toString().contains(phone.id))
        val received = requireNotNull(link.toMediaHandoffOrNull())
        assertTrue(received.accountScopedMdc)
        assertEquals(123456L, received.positionMs)
        assertEquals(MediaKey("mdc-tvbox:tv", saved.itemId), received.key.localMdcKey(listOf(tv)))
        assertNull(received.key.localMdcKey(listOf(tv.copy(token = "REPLACE_OTHER"))))
        assertNull(received.key.localMdcKey(listOf(phone, tv)))
        val legacy = MediaKey("mdc-tvbox:phone", saved.itemId)
        assertEquals(MediaHandoff(legacy, 0), legacy.toHandoffUri().toMediaHandoffOrNull())
    }

    @Test fun pagingWritesOnlyCursorUntilQueueChangesAndRestoresDeepItem() = runTest {
        val store = FeedSessionStore(app, database.value.feedSeenDao(), this)
        val owner = EmbySession("https://example.com", "demo", "owner", "", "", false)
        fun item(id: String) = MediaItem(id, id, "Movie", null, null, null, null, 0L, false, false)
        store.reconcile(owner, "deep", listOf(item("a"), item("b")))
        store.markCurrent(owner, "deep", "c", 2, FeedPageKey(240)) { listOf("c", "d") }
        val queues = app.getSharedPreferences("feed_sessions", 0)
        val before = queues.all
        store.markCurrent(owner, "deep", "d", 3, FeedPageKey(240)) { error("same page") }
        assertEquals(before, queues.all)
        val restored = FeedSessionStore(app, database.value.feedSeenDao(), this)
        val previous = requireNotNull(restored.lastFor(owner))
        assertEquals(listOf("c", "d"), previous.orderedItemIds)
        assertEquals("d", previous.currentItemId)
        assertEquals(240, previous.pageStart)
        val samePage = restored.reconcile(owner, "deep", listOf(item("c"), item("d")), previous.pageStart)
        assertEquals(1, samePage.currentIndex)
        assertEquals("d", samePage.currentItemId)
    }

    @Test fun feedModesKeepTheirOwnQueuesAndSeenIsScopedToTheAccountAndLibrary() = runTest {
        val store = FeedSessionStore(app, database.value.feedSeenDao(), this)
        val owner = EmbySession("https://example.com", "demo", "owner", "", "", false)
        fun item(id: String, played: Boolean, favorite: Boolean) = MediaItem(id, id, "Movie", null, null, null, null, 0L, played, favorite)
        val items = listOf(item("a", false, true), item("b", true, false), item("c", false, false))
        val ids = items.map { it.id }
        assertEquals(ids, store.reconcile(owner, "library", items).orderedItemIds)
        store.markCurrent(owner, "library", "a", 0)
        assertTrue(store.seenInPage(owner, "library", ids).isEmpty())
        store.recordSeen(owner, "library", "a")
        store.recordSeen(owner, "library", "a")
        suspend fun feed(filter: FeedFilter): List<String> {
            store.setFilter(owner, "library", filter)
            val page = FeedPagination("library", filter, { store.seenInPage(owner, "library", it) }, 0) {
                MediaPage(items, 0, items.size)
            }.next()
            return store.reconcile(owner, "library", page).orderedItemIds
        }
        assertEquals(listOf("c"), feed(FeedFilter(FeedOrder.UNWATCHED, true)))
        assertEquals(listOf("a"), feed(FeedFilter(FeedOrder.FAVORITES)))
        assertTrue(store.seenInPage(owner, "other", ids).isEmpty())
        assertTrue(store.seenInPage(owner.copy(userId = "another"), "library", ids).isEmpty())
        assertEquals(listOf("a"), requireNotNull(store.lastFor(owner)).orderedItemIds)
        store.setFilter(owner, "library", FeedFilter())
        assertEquals(ids, requireNotNull(store.lastFor(owner)).orderedItemIds)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun historyCanStillFilterAndRetryWhenRoomWritesAreTemporarilyUnavailable() = runTest {
        val owner = EmbySession("https://example.com", "demo", "owner", "", "", false)
        val dao = database.value.feedSeenDao()
        var full = true
        val flaky = object : FeedSeenDao by dao {
            override suspend fun remember(items: List<FeedSeenEntity>) {
                if (full) throw android.database.sqlite.SQLiteFullException()
                dao.remember(items)
            }
        }
        val store = FeedSessionStore(app, flaky, this)
        val ids = listOf("played", "new")
        store.recordSeen(owner, "library", "played")
        advanceUntilIdle()
        assertTrue(dao.seen(owner.providerId, "library", ids).isEmpty())
        assertEquals(setOf("played"), store.seenInPage(owner, "library", ids))
        full = false
        val restored = FeedSessionStore(app, dao, this)
        assertEquals(setOf("played"), restored.seenInPage(owner, "library", ids))
        assertEquals(listOf("played"), dao.seen(owner.providerId, "library", ids))
    }

    @Test fun olderHistoryIsImportedOnceAndNewViewsDoNotRewriteTheWholeSet() = runTest {
        val owner = EmbySession("https://example.com", "demo", "owner", "", "", false)
        val store = FeedSessionStore(app, database.value.feedSeenDao(), this)
        val legacy = app.getSharedPreferences("feed_sessions", 0)
        val recent = app.getSharedPreferences("feed_positions", 0)
        val key = "seen:feed:https://example.com:demo:owner:library"
        legacy.edit().putStringSet(key, (1..2001).mapTo(hashSetOf()) { it.toString() }).apply()
        recent.edit().putStringSet(key, setOf("1", "2002")).apply()
        val page = listOf("1", "2001", "2002", "2003")
        assertEquals(page.take(3).toSet(), store.seenInPage(owner, "library", page))
        assertFalse(legacy.contains(key))
        assertFalse(recent.contains(key))
        store.recordSeen(owner, "library", "2003")
        store.recordSeen(owner, "library", "2003")
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        advanceUntilIdle()
        assertEquals(page.toSet(), store.seenInPage(owner, "library", page))
        assertFalse(recent.contains(key))
        assertEquals(setOf("500"), store.seenInPage(owner, "library", listOf("500")))
    }
}
