package com.shadow.media.network

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import com.shadow.media.database.*
import com.shadow.media.model.*
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class EmbyCatalogCacheTest {
    @Test fun overlayBindsOnlyVisibleIdsAndChunksLongEpisodeLists() = runBlocking {
        val session = EmbySession("https://example.com", "server", "one", "A", "test", false)
        val queries = mutableListOf<List<*>>()
        val dao = Proxy.newProxyInstance(LibraryStateDao::class.java.classLoader, arrayOf(LibraryStateDao::class.java)) { _, method, args ->
            assertEquals("favoritesForItems", method.name)
            assertEquals(session.providerId, args[0])
            val ids = args[1] as List<*>
            queries += ids
            listOf(ItemFavorite(ids.first() as String, true))
        } as LibraryStateDao
        val remote = Proxy.newProxyInstance(EmbyRepository::class.java.classLoader, arrayOf(EmbyRepository::class.java)) { _, _, _ ->
            error("Reading favorites must stay local")
        } as EmbyRepository
        val state = EmbyUserState(dao, remote)
        val rows = List(2001) { BaseItemDto(it.toString(), "Episode").toModel() }
        assertTrue(state.overlay(session, emptyList()).isEmpty())
        assertTrue(queries.isEmpty())
        val overlay = state.overlay(session, rows)
        assertEquals(listOf(900, 900, 201), queries.map { it.size })
        assertEquals(rows.map { it.id }, queries.flatten())
        assertEquals(listOf("0", "900", "1800"), overlay.filter { it.favorite }.map { it.id })
        assertSame(rows[1], overlay[1])
    }

    private fun memory(failure: (String) -> Throwable? = { null }): Pair<EmbyCatalogCache, MutableMap<String, CatalogPageEntity>> {
        val pages = mutableMapOf<String, CatalogPageEntity>()
        val dao = Proxy.newProxyInstance(LibraryStateDao::class.java.classLoader, arrayOf(LibraryStateDao::class.java)) { _, method, args ->
            failure(method.name)?.let { throw it }
            when (method.name) {
                "catalogPage" -> pages[args[0]]
                "cacheCatalogPage" -> { val row = args[0] as CatalogPageEntity; pages[row.id] = row; Unit }
                "trimCatalogPages" -> Unit
                else -> error(method.name)
            }
        } as LibraryStateDao
        return EmbyCatalogCache(dao) to pages
    }
    @Test fun cachedPagePreservesSourceCountAndCanReadPreUpgradePayloads() = runBlocking {
        val (cache, pages) = memory()
        val card = BaseItemDto("id", "title")
        cache.write("new", EmbyCatalogSnapshot(listOf(card), total = 9, sourceCount = 3))
        assertEquals(3, cache.read("new")?.sourceCount)
        cache.write("old", EmbyCatalogSnapshot(listOf(card), total = 9))
        assertFalse(pages.getValue("old").payload.contains("sourceCount"))
        assertEquals(1, cache.read("old")?.sourceCount)
    }

    @Test fun emptyFailureAndOfflineReadsKeepLastMetadataWithoutNetwork() = runBlocking {
        val (cache, _) = memory()
        val original = EmbyCatalogSnapshot(listOf(BaseItemDto("id", "标题")))
        assertFalse(cache.fetch("key") { original }.second)
        assertEquals(original to true, cache.fetch("key") { EmbyCatalogSnapshot() })
        assertEquals(original to true, cache.fetch("key") { error("offline") })
        try {
            NetworkPolicy.offlineOnly = true
            assertEquals(original to true, cache.fetch("key") { error("must not request") })
        } finally { NetworkPolicy.offlineOnly = false }
    }
    @Test fun oversizeFreshResultDoesNotPretendOldCacheWasFresh() = runBlocking {
        val (cache, _) = memory()
        cache.write("key", EmbyCatalogSnapshot(listOf(BaseItemDto("old", "旧目录"))))
        val large = EmbyCatalogSnapshot(listOf(BaseItemDto("new", "新目录", overview = "a".repeat(3 * 1024 * 1024))))
        assertEquals(large to false, cache.fetch("key") { large })
        assertEquals("old", cache.read("key")!!.items.single().id)
    }
    @Test fun reverseProxyAndUserScopeSeparateSnapshotsWithoutStoringCredentials() {
        val (cache, _) = memory()
        val a = EmbySession("https://example.com/a", "same", "same", "A", "private", false)
        assertNotEquals(cache.key(a, "home"), cache.key(a.copy(serverUrl = "https://example.com/b"), "home"))
        assertFalse(cache.key(a, "home").contains("private"))
    }
    @Test fun cacheWriteFailureKeepsSuccessfulNetworkResultAndOldOfflineCopy() = runBlocking {
        var writeFails = false
        val (cache, _) = memory { if (writeFails && it == "cacheCatalogPage") IllegalStateException("disk full") else null }
        val old = EmbyCatalogSnapshot(listOf(BaseItemDto("old", "旧目录")))
        val fresh = EmbyCatalogSnapshot(listOf(BaseItemDto("new", "新目录")))
        cache.write("key", old)
        writeFails = true
        assertEquals(fresh to false, cache.fetch("key") { fresh })
        assertEquals(old, cache.read("key"))
    }
    @Test fun unreadableCacheDoesNotPreventNetworkFetch() = runBlocking {
        val (cache, _) = memory { if (it == "catalogPage") IllegalStateException("cache unavailable") else null }
        val fresh = EmbyCatalogSnapshot(listOf(BaseItemDto("new", "新目录")))
        assertNull(cache.read("key"))
        assertEquals(fresh to false, cache.fetch("key") { fresh })
    }
    @Test fun cancellationDuringCacheAccessDoesNotBecomeCacheMissOrSuccess() = runBlocking {
        for (operation in listOf("catalogPage", "cacheCatalogPage")) {
            val (cache, _) = memory { if (it == operation) CancellationException("cancelled") else null }
            assertTrue(runCatching { cache.fetch("key") { EmbyCatalogSnapshot() } }.exceptionOrNull() is CancellationException)
        }
    }
}
