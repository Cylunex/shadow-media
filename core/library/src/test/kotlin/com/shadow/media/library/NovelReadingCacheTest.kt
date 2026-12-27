package com.shadow.media.library

import com.shadow.media.database.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real immutable EPUBs and HTTP requests exercise cache/session separation without a live service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class NovelReadingCacheTest {
    private class Service(val total: Int = 8, val volumes: Set<Int> = emptySet(), val sparse: Boolean = false) : AutoCloseable {
        val server = MockWebServer()
        val cached = mutableSetOf<Int>()
        val broken = mutableSetOf<Int>()
        val badXml = mutableSetOf<Int>()
        val requests = CopyOnWriteArrayList<String>()
        val packages = CopyOnWriteArrayList<Pair<Int, Int>>()
        val progressBodies = CopyOnWriteArrayList<String>()
        @Volatile var remotePosition: JSONObject? = null
        var historical: JSONObject? = null
        var savedAt: String? = null
        var canonical = "work"
        var detail = "work"
        var badVersion = false
        var staleManifest = false
        var bodyVersion: String? = null
        var packageVersion: String? = null
        var openingVersion: String? = null
        var complete = true
        var cacheJobs = false
        var jobVersion = "v1"
        var jobChapters = emptyList<String>()
        val c: CatalogConnection
        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = requireNotNull(request.requestUrl)
                    val path = url.encodedPath.removePrefix("/api/v1/")
                    requests += "${request.method} $path"
                    val version = url.queryParameter("version_id") ?: "v1"
                    val offset = url.queryParameter("offset")?.toInt() ?: 0
                    val limit = url.queryParameter("limit")?.toInt() ?: 3
                    fun json(value: JSONObject) = MockResponse().setBody(value.toString())
                    return when {
                        path == "integration" -> json(JSONObject()
                            .put("schema", "shadow.novel.integration/v1").put("api_version", 1)
                            .put("capabilities", JSONObject().put("reading_cache_jobs", cacheJobs)
                                .put("epub_windows", true).put("progress_sync", true)))
                        path == "works/work/cache-jobs" && request.method == "POST" -> {
                            val body = JSONObject(request.body.clone().readUtf8())
                            jobChapters = body.novelStrings("chapter_ids")
                            json(JSONObject().put("job_id", "cache-job").put("work_id", "work").put("version_id", "v1").put("total", jobChapters.size))
                        }
                        path == "jobs/cache-job" -> {
                            cached += jobChapters.map { it.removePrefix("c").toInt() }
                            json(JSONObject().put("kind", "reading_cache").put("state", "succeeded")
                                .put("payload", JSONObject().put("work_id", "work").put("version_id", jobVersion).put("chapter_ids", JSONArray(jobChapters)))
                                .put("result", JSONObject().put("version_id", jobVersion).put("total", jobChapters.size).put("completed", jobChapters.size).put("failed", 0)
                                    .put("items", JSONArray(jobChapters.map { JSONObject().put("chapter_id", it).put("state", "succeeded") }))))
                        }
                        path == "me/progress/work" && request.method == "PUT" -> {
                            progressBodies += request.body.clone().readUtf8()
                            val remote = remotePosition
                            if (remote != null && JSONObject(progressBodies.last()).getLong("expected_revision") != remote.getLong("revision")) {
                                json(JSONObject().put("detail", JSONObject().put("code", "progress_conflict").put("current", remote))).setResponseCode(409)
                            } else json(JSONObject().put("work_id", canonical).put("revision", 14))
                        }
                        request.method != "GET" -> MockResponse().setResponseCode(400)
                        path == "works/work" -> json(JSONObject().put("id", detail))
                        path.endsWith("/open") -> {
                            val remote = remotePosition
                            val selected = url.queryParameter("chapter_id") ?: remote?.getString("chapter_id")
                            val opening = JSONObject().put("version_id", openingVersion ?: version).put("quality", "exact").put("revision", remote?.getLong("revision") ?: 0)
                                .put("first_chapter_id", "c0").put("position", remote ?: JSONObject.NULL)
                                .put("chapters", if (sparse || remote != null) JSONArray() else JSONArray((0 until total).map(::chapter)))
                            savedAt = url.queryParameter("saved_at")
                            if (savedAt != null && historical != null) opening.put("mapping_basis", "saved_position").put("position", historical)
                            if (selected != null) opening.put("chapter_offset", selected.removePrefix("c").toInt())
                            json(opening)
                        }
                        path.endsWith("/contents") && sparse -> {
                            val row = requireNotNull(url.queryParameter("anchor_id")).removePrefix("c").toInt()
                            json(JSONObject().put("version_id", version).put("offset", row)
                                .put("items", JSONArray().put(chapter(row))))
                        }
                        path.endsWith("/reading-manifest") -> json(manifest(version, offset, limit))
                        path.startsWith("chapters/") -> {
                            val n = path.substringAfter("chapters/c").toInt()
                            if (n in broken || n in volumes) MockResponse().setResponseCode(503).setBody("{}")
                            else { cached += n; json(JSONObject().put("id", "c$n").put("version_id", bodyVersion ?: version).put("content", "正文$n")) }
                        }
                        path.endsWith("/publication.epub") -> {
                            packages += offset to limit
                            val missing = (offset until minOf(offset + limit, total)).filter { it !in volumes && it !in cached }
                            if (missing.isNotEmpty()) MockResponse().setResponseCode(409).setBody(JSONObject().put("detail", JSONObject()
                                .put("code", "publication_not_cached").put("missing_chapter_ids", JSONArray(missing.map { "c$it" }))).toString())
                            else MockResponse().setBody(okio.Buffer().write(epub(packageVersion ?: version, offset, limit)))
                        }
                        path.startsWith("me/progress/") -> json(remotePosition ?: JSONObject().put("revision", 14))
                        else -> MockResponse().setResponseCode(404).setBody("{}")
                    }
                }
            }
            server.start()
            c = CatalogConnection(name = "isolated", kind = CatalogKind.OPDS, url = server.url("/").toString(), allowHttp = true)
        }
        private fun chapter(n: Int) = JSONObject().put("id", "c$n").put("title", "第${n + 1}章").put("ordinal", if (sparse) (n + 1) * 10 else n)
            .put("readable", n !in volumes).put("cached", staleManifest || n in cached).put("href", if (n in volumes) JSONObject.NULL else "chapters/c$n.xhtml").put("body_hash", "h$n")
        fun manifest(version: String, offset: Int, limit: Int) = JSONObject().put("schema", "shadow.novel.reading/v1").put("work_id", canonical)
            .put("version_id", if (badVersion) "another-version" else version).put("title", "缓存测试").put("version_complete", complete)
            .put("total", total).put("readable_total", total - volumes.size).put("offset", offset).put("limit", limit)
            .put("next_offset", (offset + limit).takeIf { it < total } ?: JSONObject.NULL)
            .put("items", JSONArray((offset until minOf(offset + limit, total)).map(::chapter)))
        private fun epub(version: String, offset: Int, limit: Int): ByteArray {
            val entries = (offset until minOf(offset + limit, total)).filterNot { it in volumes }
            val map = JSONObject().put("schema", "shadow.novel.publication/v1").put("work_id", canonical).put("version_id", version)
                .put("offset", offset).put("limit", limit).put("total", total).put("next_offset", (offset + limit).takeIf { it < total } ?: JSONObject.NULL)
                .put("complete", offset == 0 && offset + limit >= total).put("version_complete", complete)
                .put("chapters", JSONArray(entries.map { chapter(it).apply { remove("readable"); remove("cached") } }))
            val bytes = ByteArrayOutputStream()
            ZipOutputStream(bytes).use { zip ->
                fun entry(name: String, value: String) { zip.putNextEntry(ZipEntry(name).apply { time = 0 }); zip.write(value.toByteArray()); zip.closeEntry() }
                entry("mimetype", "application/epub+zip")
                entry("META-INF/container.xml", """<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="book.opf"/></rootfiles></container>""")
                entry("book.opf", """<package xmlns="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/"><metadata><dc:title>缓存测试</dc:title></metadata><manifest/><spine/></package>""")
                entry("shadow-novel.json", map.toString())
                for (n in entries) entry("chapters/c$n.xhtml", if (n in badXml) "<html><body><p>malformed" else """<html xmlns="http://www.w3.org/1999/xhtml"><body><p>第${n + 1}章</p><p>正文$n。</p></body></html>""")
            }
            return bytes.toByteArray()
        }
        override fun close() { server.shutdown() }
    }
    private fun repository(service: Service): NovelRepository = NovelRepository(RuntimeEnvironment.getApplication(), api = NovelApi(), connectionLoader = { listOf(service.c) })

    private fun remote(row: Int, revision: Int) = JSONObject().put("version_id", "v1").put("chapter_id", "c$row")
        .put("ratio", .5).put("revision", revision).put("anchor", JSONObject())

    private fun visit() = JSONObject("""{"work_id":"work","version_id":"v1","chapter_id":"c2","last":1797000001.125}""")

    private fun localLocator() = JSONObject().put("href", "chapters/c1.xhtml")
        .put("locations", JSONObject().put("progression", .5))
        .put("native_text", JSONObject().put("schema", 1).put("chapter_id", "c1").put("version_id", "v1")
            .put("offset", 4).put("text_hash", LibraryRepository.digest("第2章\n正文1。")))

    @Test fun localReferencesStayReadOnlyUntilOneExplicitContinue() = runBlocking {
        Service().use { service ->
            val repo = repository(service)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            val scope = novelScope(service.c)
            val stateId = NovelRepository.stateId(scope, "work")
            val item = repo.cache.window(service.c, "work", "v1", 1, 1).asset
            service.requests.clear()
            val locator = localLocator()
            val preview = repo.revisitCached(scope, "work", "v1", item.id, locator.toString())
            assertNull(repo.dao.state(stateId))
            assertNull(library.dao.progress(item.id))
            assertNull(library.dao.progressSession(item.id))
            assertTrue(service.requests.isEmpty())
            val wrongText = localLocator().also { it.getJSONObject("native_text").put("text_hash", "0".repeat(64)) }
            assertTrue(runCatching { repo.continueRevisit(preview, wrongText) }.isFailure)
            assertNull(repo.dao.state(stateId))
            repo.continueRevisit(preview, locator)
            assertTrue(runCatching { repo.continueRevisit(preview, locator) }.isFailure)
            val committed = requireNotNull(repo.dao.state(stateId))
            assertEquals(1L, committed.localSequence)
            assertEquals(0L, committed.revision)
            assertEquals("c1", JSONObject(committed.localPosition).getString("chapter_id"))
            assertEquals(locator.toString(), library.dao.progress(item.id)?.locatorJson)
            assertTrue(service.requests.isEmpty())
        }
    }

    @Test fun localReferenceRejectsStaleAccountPackageAndProgressWithoutFetchingOrWriting() = runBlocking {
        Service().use { service ->
            val repo = repository(service)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            val scope = novelScope(service.c)
            val stateId = NovelRepository.stateId(scope, "work")
            val original = repo.prepare(service.c, "work", "v1", "c5")
            val item = repo.cache.window(service.c, "work", "v1", 1, 1).asset
            val prior = requireNotNull(repo.dao.state(stateId))
            val saved = library.dao.progress(original.asset.id)
            service.requests.clear()
            val locator = localLocator()
            val preview = repo.revisitCached(scope, "work", "v1", item.id, locator.toString())
            for ((account, work, version) in listOf(Triple("other", "work", "v1"),
                Triple(scope, "other", "v1"), Triple(scope, "work", "other"))) {
                assertTrue(runCatching { repo.revisitCached(account, work, version, item.id, locator.toString()) }.isFailure)
            }
            assertEquals(prior, repo.dao.state(stateId))
            val newer = prior.copy(revision = prior.revision + 1)
            repo.dao.putState(newer)
            assertTrue(runCatching { repo.continueRevisit(preview, locator) }.isFailure)
            val current = repo.revisitCached(scope, "work", "v1", item.id, locator.toString())
            library.localFile(item).writeText("damaged")
            assertTrue(runCatching { repo.continueRevisit(current, locator) }.isFailure)
            assertTrue(runCatching { repo.revisitCached(scope, "work", "v1", item.id, locator.toString()) }.isFailure)
            assertEquals(newer, repo.dao.state(stateId))
            assertEquals(saved, library.dao.progress(original.asset.id))
            assertNull(library.dao.progress(item.id))
            assertTrue(service.requests.isEmpty())
        }
    }

    @Test fun onlyConfirmedHandoffRevokesTheOldWindowWriterAndAStaleCallbackCannotOverwriteIt() = runBlocking {
        Service().use { service ->
            val repo = repository(service)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            val scope = novelScope(service.c)
            val original = repo.prepare(service.c, "work", "v1", "c5")
            val oldSession = ProgressWriter.begin(library, original.asset)
            val item = repo.cache.window(service.c, "work", "v1", 1, 1).asset
            val target = repo.revisitCached(scope, "work", "v1", item.id, localLocator().toString())
            val id = NovelRepository.stateId(scope, "work")
            val before = requireNotNull(repo.dao.state(id))
            assertNotNull(library.dao.progressSession(original.asset.id))
            repo.continueRevisit(target, localLocator())
            assertNull(library.dao.progressSession(original.asset.id))
            ProgressWriter.begin(library, item)
            ProgressWriter.save(library, oldSession, "text", JSONObject(requireNotNull(original.locator)), .9)
            ProgressWriter.flush()
            val current = requireNotNull(repo.dao.state(id))
            assertEquals(before.localSequence + 1, current.localSequence)
            assertEquals("c1", JSONObject(current.localPosition).getString("chapter_id"))
        }
    }

    @Test fun comparingBothSidesOfAConflictOnlyUsesVerifiedCachedPositions() = runBlocking {
        Service().use { service ->
            val repo = repository(service)
            val scope = novelScope(service.c)
            val item = repo.cache.window(service.c, "work", "v1", 1, 2).asset
            val cloud = remote(2, 8)
            val state = NovelReadingStateEntity(NovelRepository.stateId(scope, "work"), scope, "work", "device",
                localPosition = remote(1, 7).toString(), localSequence = 3,
                conflictJson = JSONObject().put("current", cloud).put("code", "progress_conflict").toString(),
                requestJson = """{"mutation_id":"frozen"}""")
            repo.dao.putState(state)
            service.requests.clear()
            val local = requireNotNull(repo.compareCached(scope, "work", JSONObject(state.localPosition)))
            val other = requireNotNull(repo.compareCached(scope, "work", cloud))
            assertEquals("c1", local.chapterId)
            assertEquals("c2", other.chapterId)
            assertNull(repo.compareCached(scope, "work", remote(4, 9)))
            assertNull(repo.compareCached("other", "work", cloud))
            assertTrue(runCatching { repo.continueRevisit(other, JSONObject(other.prepared.locator!!)) }.isFailure)
            assertEquals(state, repo.dao.state(state.id))
            assertNull(LibraryRepository(RuntimeEnvironment.getApplication()).dao.progress(item.id))
            assertTrue(service.requests.isEmpty())
        }
    }

    @Test fun calendarRevisitDoesNotSeedProgressAndOnlyExplicitResumeUsesCurrentRevision() = runBlocking {
        Service().use { service ->
            service.remotePosition = remote(5, 12)
            service.cached += 2
            service.historical = remote(2, 4).put("updated_at", 1797000001.125).put("ratio", .25)
            val repo = repository(service)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            val id = NovelRepository.stateId(novelScope(service.c), "work")
            val preview = repo.revisit(service.c, visit(), historical = true)
            assertFalse(service.requests.any { it.startsWith("GET chapters/") })
            assertEquals(1797000001.125, service.savedAt!!.toDouble(), 0.0)
            val location = JSONObject(preview.prepared.locator!!)
            assertEquals(.25, location.getJSONObject("locations").getDouble("progression"), .00001)
            assertNull(repo.dao.state(id))
            assertNull(library.dao.progress(preview.prepared.asset.id))
            assertTrue(service.progressBodies.isEmpty())
            // The reader resolves a legacy percentage to a fresh native locator before continuing.
            location.getJSONObject("locations").put("progression", .42)
            location.put("native_text", JSONObject()
                .put("schema", 1).put("version_id", "v1").put("chapter_id", "c2")
                .put("offset", 3).put("text_hash", LibraryRepository.digest("第3章\n正文2。"))
                .put("rules_revision", 0))
            service.remotePosition = remote(6, 13)
            assertTrue(runCatching { repo.continueRevisit(preview, location) }.isFailure)
            assertNull(repo.dao.state(id))
            assertNull(library.dao.progress(preview.prepared.asset.id))
            service.remotePosition = remote(5, 12)
            repo.continueRevisit(preview, location)
            assertTrue(repo.dao.state(id)!!.pending)
            assertTrue(repo.sync())
            val body = JSONObject(service.progressBodies.single())
            assertEquals("c2", body.getString("chapter_id"))
            assertEquals(.42, body.getDouble("ratio"), .00001)
            assertEquals(12L, body.getLong("expected_revision"))
        }
    }

    @Test fun ignoreMissingHistoricalBasisMismatchedChapterOrTimestampEvenWithCachedBody() = runBlocking {
        Service().use { service ->
            val repo = repository(service)
            service.remotePosition = remote(2, 7)
            val regular = repo.prepare(service.c, "work")
            val id = NovelRepository.stateId(novelScope(service.c), "work")
            val previous = repo.dao.state(id)
            for (position in listOf(null, remote(3, 1).put("updated_at", 1797000001.125), remote(2, 3).put("updated_at", 1797000001.0))) {
                service.historical = position
                assertTrue(runCatching { repo.revisit(service.c, visit(), true) }.isFailure)
            }
            assertEquals(previous, repo.dao.state(id))
            assertEquals("chapters/c2.xhtml", JSONObject(regular.locator!!).getString("href"))
        }
    }

    @Test fun journalRetainsPreciseAnchorAndRefusesToReplacePositionChangedDuringPreview() = runBlocking {
        Service().use { service ->
            val repo = repository(service)
            val id = NovelRepository.stateId(novelScope(service.c), "work")
            service.remotePosition = remote(1, 6)
            service.cached += 2
            val anchor = JSONObject().put("text_v1", JSONObject().put("offset", 7).put("text_hash", "a".repeat(64)))
            val note = visit().put("ratio", .27).put("anchor", anchor)
            val target = repo.revisit(service.c, note, historical = false)
            assertFalse(service.requests.any { it.startsWith("GET chapters/") })
            assertNull(service.savedAt)
            val locator = JSONObject(target.prepared.locator!!)
            assertEquals(7, locator.getJSONObject("native_text").getInt("offset"))
            assertEquals("chapters/c2.xhtml", locator.getString("href"))
            repo.prepare(service.c, "work")
            val previous = repo.dao.state(id)
            assertTrue(runCatching { repo.continueRevisit(target, locator) }.isFailure)
            assertEquals(previous, repo.dao.state(id))
            assertTrue(service.progressBodies.isEmpty())
        }
    }

    @Test fun cachedAndUncachedChapterTurnsPreserveTheRevisionUntilRemoteProgressIsAccepted() = runBlocking {
        for (cached in listOf(false, true)) {
            Service(total = 60).use { service ->
                val repo = repository(service)
                val scope = novelScope(service.c)
                val id = NovelRepository.stateId(scope, "work")
                service.remotePosition = remote(9, 7)
                val first = repo.prepare(service.c, "work")
                assertEquals("chapters/c9.xhtml", JSONObject(first.locator!!).getString("href"))
                val original = requireNotNull(repo.dao.state(id))
                assertEquals(7L, original.revision)
                if (cached) repo.cache.window(service.c, "work", "v1", 10, 1)
                service.remotePosition = remote(49, 8)
                val next = repo.cachedChapter(scope, "work", "v1", "c10")
                    ?: repo.prepare(service.c, "work", "v1", "c10")
                val locator = JSONObject(next.locator!!)
                assertEquals("chapters/c10.xhtml", locator.getString("href"))
                assertEquals(original, repo.dao.state(id))
                val library = LibraryRepository(RuntimeEnvironment.getApplication())
                val session = ProgressWriter.begin(library, next.asset)
                ProgressWriter.save(library, session, "text", locator, 10.0 / 60)
                ProgressWriter.flush()
                assertTrue(repo.sync())
                val sent = JSONObject(service.progressBodies.single())
                assertEquals("c10", sent.getString("chapter_id"))
                assertEquals(7L, sent.getLong("expected_revision"))
                val conflict = requireNotNull(repo.dao.state(id))
                assertTrue(conflict.pending)
                assertEquals("c49", JSONObject(conflict.conflictJson).getJSONObject("current").getString("chapter_id"))
                val accepted = repo.useRemote(scope, "work")
                assertEquals("chapters/c49.xhtml", JSONObject(accepted.locator!!).getString("href"))
                val resolved = requireNotNull(repo.dao.state(id))
                assertEquals(8L, resolved.revision)
                assertFalse(resolved.pending)
            }
        }
    }

    @Test fun adoptingCloudInTheSameWindowFencesOlderCallbacksAndKeepsTheReaderWritable() = runBlocking {
        Service().use { service ->
            val repo = repository(service)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            val scope = novelScope(service.c)
            val id = NovelRepository.stateId(scope, "work")
            service.remotePosition = remote(1, 4)
            val window = repo.cache.window(service.c, "work", "v1", 0, 3)
            val prepared = repo.prepare(service.c, "work")
            assertEquals(window.asset.id, prepared.asset.id)
            val reader = ProgressWriter.begin(library, prepared.asset)
            val old = JSONObject(prepared.locator!!)
            ProgressWriter.save(library, reader, "text", old, .2)
            ProgressWriter.flush()
            val stale = reader.snapshot()
            service.remotePosition = remote(2, 5)
            assertTrue(repo.sync())
            assertTrue(repo.dao.state(id)!!.pending)
            val adopted = repo.useRemote(scope, "work", reader)
            assertEquals(window.asset.id, adopted.asset.id)
            assertFalse(repo.dao.state(id)!!.pending)
            library.saveProgress(stale, "text", old, .2)
            val record = requireNotNull(library.dao.progress(window.asset.id))
            assertEquals(2.5 / service.total, record.progression!!, 1e-6)
            assertEquals("chapters/c2.xhtml", JSONObject(record.locatorJson).getString("href"))
            val next = JSONObject(adopted.locator!!)
            next.getJSONObject("locations").put("progression", .75)
            ProgressWriter.save(library, reader, "text", next, .4)
            ProgressWriter.flush()
            assertTrue(repo.dao.state(id)!!.pending)
            assertTrue(repo.sync())
            val sent = JSONObject(service.progressBodies.last())
            assertEquals("c2", sent.getString("chapter_id"))
            assertEquals(.75, sent.getDouble("ratio"), 1e-6)
            assertEquals(5L, sent.getLong("expected_revision"))
            assertFalse(repo.dao.state(id)!!.pending)
        }
    }

    @Test fun offlineSummaryCountsOverlappingChaptersOnceAndSkipsMissingFilesAndOtherAccounts() = runBlocking {
        Service().use { service ->
            val repo = repository(service)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            val scope = novelScope(service.c)
            val first = repo.cache.window(service.c, "work", "v1", 0, 3)
            val other = repo.cache.window(service.c, "work", "v1", 2, 2)
            val missing = repo.cache.window(service.c, "work", "v1", 6, 1)
            assertTrue(library.localFile(missing.asset).delete())
            repo.dao.putState(NovelReadingStateEntity(NovelRepository.stateId(scope, "work"), scope, "work", "device",
                localPosition = remote(3, 1).put("asset_id", other.asset.id).toString()))
            service.requests.clear()
            val result = repo.downloadedVersions(scope).single()
            assertEquals(other.asset.id, result.asset.id)
            assertEquals(setOf("c0", "c1", "c2", "c3"), result.chapters)
            assertEquals("c3", result.currentChapter)
            assertEquals(library.localFile(first.asset).length() + library.localFile(other.asset).length(), result.bytes)
            assertTrue(repo.downloadedVersions("novel:other").isEmpty())
            assertTrue(service.requests.isEmpty())
        }
    }

    @Test fun offlineHistoryOnlyShowsActualReadsForThisAccountAndFollowsReplacementPackages() = runBlocking {
        Service().use { service ->
            val repo = repository(service)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            val scope = novelScope(service.c)
            val window = repo.cache.window(service.c, "work", "v1", 0, 3)
            val replacement = repo.cache.window(service.c, "work", "v1", 2, 1)
            service.requests.clear()
            LibraryResources.offlineOnly = true
            try {
                val locator = requireNotNull(window.mapping.locator(remote(2, 0).put("ratio", .63)))
                repo.beginReading(window.publication, locator)
                assertTrue(repo.localHistory(scope, includeSynced = true).isEmpty())
                val session = ProgressWriter.begin(library, window.asset)
                ProgressWriter.save(library, session, "text", locator, .4)
                val row = repo.localHistory(scope).single()
                assertEquals("work", row.getString("id"))
                assertEquals("缓存测试", row.getString("title"))
                assertEquals("第3章", row.getString("last_chapter_title"))
                assertEquals(.63, row.getJSONObject("progress").getDouble("ratio"), 1e-6)
                assertTrue(row.getBoolean("_pending"))
                assertTrue(repo.localHistory("novel:other", includeSynced = true).isEmpty())
                assertTrue(library.localFile(window.asset).delete())
                assertEquals(replacement.asset.id, repo.prepare(service.c, "work").asset.id)
                assertEquals("work", repo.localHistory(scope).single().getString("id"))
                assertTrue(service.requests.isEmpty())
            } finally { LibraryResources.offlineOnly = false }
            assertTrue(repo.sync())
            assertTrue(repo.localHistory(scope).isEmpty())
            assertFalse(repo.localHistory(scope, includeSynced = true).single().getBoolean("_pending"))
            assertTrue(library.localFile(replacement.asset).delete())
            assertTrue(repo.localHistory(scope, includeSynced = true).isEmpty())
        }
    }

    @Test fun onlineResumeUsesDownloadedWindowAndStillAppliesNewCloudLocator() = runBlocking {
        Service(total = 20).use { service ->
            val repo = repository(service)
            val scope = novelScope(service.c)
            val task = NovelDownloadTask(scope, "work", "v1", "示例")
            assertEquals(20, downloadNovelContents(repo, service.c, task) {}.completed)
            val local = requireNotNull(repo.cachedChapter(scope, "work", "v1", "c7"))
            service.remotePosition = remote(7, 8)
            service.requests.clear()
            val resume = repo.prepare(service.c, "work")
            assertEquals(local.asset.id, resume.asset.id)
            val locator = JSONObject(resume.locator!!)
            assertEquals("chapters/c7.xhtml", locator.getString("href"))
            assertEquals(.5, locator.getJSONObject("locations").getDouble("progression"), 1e-6)
            service.remotePosition = remote(13, 9)
            val later = repo.prepare(service.c, "work")
            assertEquals(local.asset.id, later.asset.id)
            assertEquals("chapters/c13.xhtml", JSONObject(later.locator!!).getString("href"))
            assertEquals(9L, requireNotNull(repo.dao.state(NovelRepository.stateId(scope, "work"))).revision)
            assertEquals(listOf("GET works/work/open", "GET works/work/open"), service.requests.toList())
        }
    }

    @Test fun missingPendingChapterRepairsTheExactVersionWithoutAdoptingCloudProgress() = runBlocking {
        Service(total = 20, sparse = true).use { service ->
            val repo = repository(service)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            val scope = novelScope(service.c)
            service.cached += 6 // The v2 chapter body already exists on the service.
            val old = repo.cache.window(service.c, "work", "v2", 6, 1)
            val elsewhere = repo.cache.window(service.c, "work", "v1", 2, 1)
            val saved = remote(6, 7).put("version_id", "v2").put("asset_id", old.asset.id).put("ratio", .72)
                .put("anchor", JSONObject().put("text_v1", JSONObject().put("offset", 2).put("text_hash", "a".repeat(64))))
            val initial = NovelReadingStateEntity(NovelRepository.stateId(scope, "work"), scope, "work", "device",
                revision = 7, localSequence = 1, localPosition = saved.toString())
            repo.dao.putState(initial)
            library.localFile(old.asset).writeText("damaged")
            service.remotePosition = remote(2, 8)
            service.requests.clear()
            assertNull(repo.resumeCached(elsewhere.publication))
            assertEquals(elsewhere.asset.id, repo.resumeCached(elsewhere.publication, pinVersion = true)?.asset?.id)
            LibraryResources.offlineOnly = true
            try {
                assertTrue(runCatching { repo.prepare(service.c, "work") }.exceptionOrNull()?.message.orEmpty().contains("联网恢复"))
                assertTrue(service.requests.isEmpty())
                assertEquals(initial, repo.dao.state(initial.id))
            } finally { LibraryResources.offlineOnly = false }
            val prepared = repo.prepare(service.c, "work")
            val locator = JSONObject(prepared.locator!!)
            assertEquals("chapters/c6.xhtml", locator.getString("href"))
            assertEquals(.72, locator.getJSONObject("locations").getDouble("progression"), 1e-6)
            assertEquals(2, locator.getJSONObject("native_text").getInt("offset"))
            assertEquals("v2", repo.dao.publication(prepared.asset.id)?.versionId)
            assertFalse(service.requests.any { it.endsWith("/open") || it.contains("progress/") })
            assertEquals(initial, repo.dao.state(initial.id))
            assertTrue(repo.sync())
            assertEquals(7L, JSONObject(service.progressBodies.single()).getLong("expected_revision"))
            val conflict = requireNotNull(repo.dao.state(initial.id))
            assertTrue(conflict.conflictJson.isNotBlank())
            service.requests.clear()
            assertEquals(prepared.locator, repo.prepare(service.c, "work").locator)
            assertTrue(service.requests.isEmpty())
            assertEquals(conflict, repo.dao.state(initial.id))
        }
    }

    @Test fun explicitVersionRejectsAChangedServerSelectionBeforeDownloadingOrSeedingProgress() = runBlocking {
        Service().use { service ->
            service.openingVersion = "v1"
            service.remotePosition = remote(2, 8)
            val repo = repository(service)
            val failure = runCatching { repo.prepare(service.c, "work", "v2") }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(listOf("GET works/work/open"), service.requests.toList())
            assertNull(repo.dao.state(NovelRepository.stateId(novelScope(service.c), "work")))
        }
    }

    @Test fun sparseOrdinalsOpenUsingOldServiceAnchorAndCrossVolumeHeading() = runBlocking {
        Service(volumes = setOf(2), sparse = true).use { service ->
            val repository = repository(service)
            val opened = repository.prepare(service.c, "work", "v1", "c1")
            val publication = requireNotNull(repository.dao.publication(opened.asset.id))
            val chapter = requireNotNull(NovelPublicationMap(JSONObject(publication.mappingJson)).chapter("c1"))
            assertEquals(20, chapter.getInt("ordinal"))
            assertEquals(1, chapter.novelRowOffset())
            assertEquals("c3", repository.adjacentChapter(publication, chapter.novelRowOffset(), 1)?.getString("id"))
            assertEquals(opened.asset.id, repository.cachedChapter(publication.scope, "work", "v1", "c1")?.asset?.id)
        }
    }

    @Test fun shelfResumeUsesNewestWindowAndSourceWithoutDiscardingOtherWindows() = runBlocking {
        Service().use { service ->
            val repository = repository(service)
            val first = repository.cache.window(service.c, "work", "v1", 0, 1)
            service.cached += 4
            val latest = repository.cache.window(service.c, "work", "v2", 4, 1)
            val position = JSONObject().put("asset_id", latest.asset.id).put("version_id", "v2").put("chapter_id", "c4").put("ratio", .6)
            repository.dao.putState(NovelReadingStateEntity(NovelRepository.stateId(novelScope(service.c), "work"), novelScope(service.c), "work", "device", localPosition = position.toString()))
            val resumed = repository.resumeCached(first.publication)!!
            assertEquals(latest.asset.id, resumed.asset.id)
            assertEquals("chapters/c4.xhtml", JSONObject(resumed.locator!!).getString("href"))
            val before = service.requests.size
            val narration = requireNotNull(repository.localBookTarget(first.asset.id))
            assertEquals(latest.asset.id, narration.asset.id)
            assertEquals("chapters/c4.xhtml", JSONObject(narration.locator!!).getString("href"))
            assertEquals(.6, JSONObject(narration.locator!!).getJSONObject("locations").getDouble("progression"), 1e-6)
            assertEquals(before, service.requests.size)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            val windows = setOf(first.asset.id, latest.asset.id)
            assertEquals(1, library.dao.searchPage("BOOK", "%缓存测试%", 0, 1000).count { it.id in windows })
            assertEquals(2, repository.dao.publications(novelScope(service.c)).size)
            assertTrue(library.localFile(latest.asset).delete())
            assertNull("Do not narrate an older package when the saved position is unavailable", repository.localBookTarget(first.asset.id))
        }
    }

    @Test fun enteringAChapterPrefetchesThreeReadableChaptersWithoutTouchingFrozenProgress() = runBlocking {
        Service(volumes = setOf(1)).use { service ->
            val repository = repository(service)
            val current = repository.cache.window(service.c, "work", "v1", 0, 1)
            val state = NovelReadingStateEntity(NovelRepository.stateId(novelScope(service.c), "work"), novelScope(service.c), "work", "device",
                revision = 9, localSequence = 7, localPosition = """{"version_id":"v1","asset_id":"${current.asset.id}","chapter_id":"c0","ratio":0.4}""", requestJson = """{"mutation_id":"frozen"}""", requestSequence = 6)
            repository.dao.putState(state)
            service.requests.clear()
            repository.cache.prefetch(service.c, current.publication, ordinal = 0)
            assertEquals(1, service.requests.count { it.endsWith("reading-manifest") })
            assertEquals(3, service.requests.count { it.endsWith("publication.epub") })
            assertEquals(setOf(0, 2, 3, 4), service.cached)
            assertTrue(repository.cachedContents(current.publication).all { it.getBoolean("readable") })
            assertEquals(state, repository.dao.state(state.id))
            assertNotNull(repository.cachedChapter(novelScope(service.c), "work", "v1", "c4"))
            val restarted = repository(service)
            val beforeAdjacency = service.requests.size
            assertEquals("c2", restarted.cache.adjacent(novelScope(service.c), "work", "v1", 0, 1)!!.chapter!!.getString("id"))
            assertEquals(beforeAdjacency, service.requests.size)
            assertNull(repository.cachedChapter("novel:another-account", "work", "v1", "c4"))
            assertEquals(1, repository.downloaded(novelScope(service.c)).size)
            restarted.cache.prefetch(service.c, current.publication, ordinal = 0)
            assertEquals("A complete local lookahead needs no HTTP requests after restart", beforeAdjacency, service.requests.size)
            assertTrue(service.requests.all { it.startsWith("GET ") })
            assertFalse(service.requests.any { it.contains("/open") || it.contains("progress/") })
        }
    }

    @Test fun prefetchRepairsOnlyTheDamagedPackageAndDoesNotSkipGapsOrUseAnotherAccount() = runBlocking {
        Service(total = 6, sparse = true).use { service ->
            val repo = repository(service)
            val current = repo.cache.window(service.c, "work", "v1", 0, 1)
            val later = repo.cache.window(service.c, "work", "v1", 2, 1)
            service.requests.clear()
            val wrong = current.publication.copy(scope = "novel:unrelated")
            val rejected = runCatching { repo.cache.prefetch(service.c, wrong, ordinal = 0) }.exceptionOrNull()
            assertTrue(rejected is IllegalArgumentException)
            assertTrue(service.requests.isEmpty())
            repo.cache.prefetch(service.c, current.publication, ordinal = 0)
            assertEquals(setOf(0, 1, 2, 3), service.cached)
            assertEquals(1, service.requests.count { it.endsWith("reading-manifest") })
            assertEquals(2, service.requests.count { it.endsWith("publication.epub") })
            LibraryRepository(RuntimeEnvironment.getApplication()).localFile(later.asset).writeText("damaged")
            service.requests.clear()
            repo.cache.prefetch(service.c, current.publication, ordinal = 0)
            assertEquals(listOf("GET works/work/reading-manifest", "GET works/work/publication.epub"), service.requests.toList())
            assertNotNull(repo.cachedChapter(current.publication.scope, "work", "v1", "c2"))
        }
    }

    @Test fun downloadedLookaheadCrossesWindowsAndVolumeHeadingsWithoutNetwork() = runBlocking {
        Service(total = 24, volumes = setOf(20), sparse = true).use { service ->
            val repo = repository(service)
            val scope = novelScope(service.c)
            val task = NovelDownloadTask(scope, "work", "v1", "示例")
            assertEquals(23, downloadNovelContents(repo, service.c, task) {}.completed)
            val published = requireNotNull(repo.cachedChapter(scope, "work", "v1", "c19"))
            val publication = requireNotNull(repo.dao.publication(published.asset.id))
            val last = requireNotNull(repo.cachedChapter(scope, "work", "v1", "c23"))
            val finalWindow = requireNotNull(repo.dao.publication(last.asset.id))
            service.requests.clear()
            var ready = 0
            repo.cache.prefetch(service.c, publication, ordinal = 19) { ready++ }
            repo.cache.prefetch(service.c, finalWindow, ordinal = 23) { fail("No adjacent chapter at the end") }
            assertEquals(1, ready)
            assertTrue(service.requests.isEmpty())
            assertNull(repo.dao.state(NovelRepository.stateId(scope, "work")))
        }
    }

    @Test fun fullBookFailureIsIsolatedAndRestartDownloadsOnlyMissingChapters() = runBlocking {
        Service(total = 25, volumes = setOf(10)).use { service ->
            val repository = repository(service)
            service.broken += 4
            val initial = NovelDownloadTask(novelScope(service.c), "work", "v1", "书名")
            val first = downloadNovelContents(repository, service.c, initial) {}
            assertEquals("partial", first.state); assertEquals(24, first.total); assertEquals(23, first.completed); assertEquals(1, first.failed)
            assertNull(repository.dao.state(NovelRepository.stateId(initial.scope, initial.workId)))
            service.broken.clear()
            service.cached.clear() // Simulate eviction on the service, leaving all verified local packages intact.
            service.packages.clear()
            val restarted = repository(service)
            val last = downloadNovelContents(restarted, service.c, first.copy(operation = "retry")) {}
            assertEquals("completed", last.state); assertEquals(24, last.completed); assertEquals(0, last.failed)
            assertEquals(setOf(4), service.cached)
            assertEquals(listOf(4 to 1), service.packages.toList())
            assertNotNull(restarted.cache.savedDirectory(initial.scope, "work", "v1"))
            assertTrue(service.requests.none { it.contains("progress/") || it.endsWith("/open") })
        }
    }

    @Test fun rangeDownloadSplitsAtSavedChaptersAndRetriesWithoutNetworkWhenComplete() = runBlocking {
        Service(total = 10, volumes = setOf(2), sparse = true).use { service ->
            val repo = repository(service)
            val task = NovelDownloadTask(novelScope(service.c), "work", "v1", "示例", start = 1, end = 9)
            for (index in listOf(0, 4, 6, 9)) repo.cache.window(service.c, "work", "v1", index, 1)
            service.cached.clear()
            service.packages.clear()
            val progress = mutableListOf<Int>()
            val result = downloadNovelContents(repo, service.c, task) { progress += it.completed }
            assertEquals(listOf(2, 4, 5, 7), progress.distinct())
            assertEquals("completed", result.state)
            assertEquals(setOf(1, 3, 5, 7, 8), service.cached)
            assertEquals(listOf(1 to 3, 5 to 1, 7 to 2), service.packages.toList())

            service.requests.clear()
            val retry = downloadNovelContents(repository(service), service.c, task) {}
            assertEquals(7, retry.completed)
            assertEquals("completed", retry.state)
            assertTrue(service.requests.isEmpty())
            assertNull(repo.dao.state(NovelRepository.stateId(task.scope, task.workId)))
        }
    }

    @Test fun batchRechecksTheMiddleChapterAndForegroundReusesItsInstalledWindow() = runBlocking {
        Service(total = 5).use { service ->
            val repository = repository(service)
            val scope = novelScope(service.c)
            val task = NovelDownloadTask(scope, "work", "v1", "书名")
            var first = true
            val result = downloadNovelContents(repository, service.c, task) {
                if (first) {
                    first = false
                    // Install after the download planned its five-row batch but before acquisition.
                    repository.cache.window(service.c, "work", "v1", 2, 1, "c2")
                }
            }
            assertEquals(5, result.completed)
            assertEquals(listOf(2 to 1, 0 to 2, 3 to 2), service.packages.toList())
            service.requests.clear()
            val single = repository.cache.window(service.c, "work", "v1", 3, 1, "c3")
            assertEquals(listOf("c3", "c4"), single.mapping.chapters.map { it.getString("id") })
            assertTrue(service.requests.isEmpty())
            assertNull(repository.dao.state(NovelRepository.stateId(scope, "work")))
        }
    }

    @Test fun cancellingOneChapterWaiterCannotCancelItsBatchOrBlockAnotherAccount() = runBlocking {
        Service().use { service ->
            val gate = NovelChapterGate()
            val release = CompletableDeferred<Unit>()
            val work = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.run(service.c, "work", "v1", listOf("c1", "c2")) { release.await() }
            }
            val abandoned = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.run(service.c, "work", "v1", listOf("c1")) { fail("cancelled waiter resumed") }
            }
            val survivor = async(start = CoroutineStart.UNDISPATCHED) {
                gate.run(service.c, "work", "v1", listOf("c2", "c3")) { "ready" }
            }
            try {
                abandoned.cancelAndJoin()
                assertTrue(work.isActive)
                assertFalse(survivor.isCompleted)
                withTimeout(2_000) {
                    gate.run(service.c.copy(id = "other"), "work", "v1", listOf("c1")) { }
                    gate.run(service.c, "work", "v2", listOf("c1")) { }
                    gate.run(service.c, "other", "v1", listOf("c1")) { }
                }
            } finally { release.complete(Unit) }
            withTimeout(2_000) { work.join(); assertEquals("ready", survivor.await()) }
        }
    }

    @Test fun mismatchedDownloadAccountCannotFetchAnotherUsersBook() = runBlocking {
        Service().use { service ->
            val task = NovelDownloadTask("novel:other", "work", "v1", "示例")
            val failure = runCatching { downloadNovelContents(repository(service), service.c, task) {} }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertTrue(service.requests.isEmpty())
        }
    }

    @Test fun selectedRangeAndIncompleteSourceDoNotClaimACompleteBook() = runBlocking {
        Service(total = 12, volumes = setOf(3)).use { service ->
            service.complete = false
            val repository = repository(service)
            val task = downloadNovelContents(repository, service.c, NovelDownloadTask(novelScope(service.c), "work", "v1", "test", start = 2, end = 7)) {}
            assertEquals(setOf(2, 4, 5, 6), service.cached)
            assertFalse(task.fullBook); assertFalse(task.versionComplete); assertEquals(4, task.completed)
            val snapshot = repository.cache.savedDirectory(task.scope, task.workId, task.versionId)!!
            val page = novelSavedDirectoryContents(snapshot, NovelContentsQuery("v1", q = "第12章"))
            assertEquals(1, page.getInt("total")); assertTrue(page.getBoolean("_directory_cached")); assertFalse(page.has("_downloaded_only"))
        }
    }

    @Test fun canonicalWorkPackagesAreAcceptedOnlyAfterAliasProofWithoutRekeyingOutbox() = runBlocking {
        Service().use { service ->
            service.canonical = "canonical-work"; service.detail = "canonical-work"
            val repository = repository(service)
            val frozen = """{"version_id":"v1","chapter_id":"c0","ratio":0.2,"anchor":{},"expected_revision":8,"client_id":"old-client","client_seq":2,"mutation_id":"original"}"""
            val state = NovelReadingStateEntity(NovelRepository.stateId(novelScope(service.c), "work"), novelScope(service.c), "work", "old-client",
                revision = 8, localSequence = 1, localPosition = """{"version_id":"v1","chapter_id":"c0","ratio":0.2,"anchor":{}}""", requestJson = frozen, requestSequence = 1, nextClientSeq = 2)
            repository.dao.putState(state)
            val window = repository.cache.window(service.c, "work", "v1", 0, 1)
            assertEquals("canonical-work", window.mapping.workId)
            assertEquals("work", window.publication.workId)
            assertTrue(service.requests.contains("GET works/work"))
            assertEquals(state, repository.dao.state(state.id))
            assertTrue(repository.sync())
            assertEquals(frozen, service.progressBodies.single())
            assertTrue(service.requests.contains("PUT me/progress/work"))
            assertNull(repository.dao.state(NovelRepository.stateId(novelScope(service.c), "canonical-work")))
            service.detail = "unrelated-work"
            try { repository.cache.window(service.c, "work", "v1", 1, 1); fail("unproven work must be rejected") } catch (_: IllegalArgumentException) {}
            assertFalse(1 in service.cached)
        }
    }

    @Test fun staleManifestRecoveryValidatesTheBodyBeforeRetryingThePackage() = runBlocking {
        Service(total = 2).use { service ->
            val repo = repository(service)
            service.staleManifest = true
            service.bodyVersion = "v2"
            val failure = runCatching { repo.cache.window(service.c, "work", "v1", 0, 1, "c0") }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(listOf(0 to 1), service.packages.toList())
            assertTrue(repo.dao.publications(novelScope(service.c)).isEmpty())

            service.bodyVersion = null
            val recovered = repo.cache.window(service.c, "work", "v1", 1, 1, "c1")
            assertEquals("v1", recovered.mapping.versionId)
            assertEquals(listOf(0 to 1, 1 to 1, 1 to 1), service.packages.toList())
        }
    }

    @Test fun wrongVersionOrMismatchedPackageCannotReplaceCurrentContent() = runBlocking {
        Service().use { service ->
            val repository = repository(service)
            val current = repository.cache.window(service.c, "work", "v1", 0, 1)
            service.badVersion = true
            try { repository.cache.prefetch(service.c, current.publication, 0); fail("wrong manifest") } catch (_: IllegalArgumentException) {}
            assertEquals(setOf(0), service.cached)
            service.badVersion = false; service.packageVersion = "v2"
            try { repository.cache.window(service.c, "work", "v1", 1, 1); fail("wrong package") } catch (_: IllegalArgumentException) {}
            assertEquals(1, repository.dao.publications(novelScope(service.c)).size)
            assertNotNull(repository.cachedChapter(novelScope(service.c), "work", "v1", "c0"))
            assertNull(repository.dao.state(NovelRepository.stateId(novelScope(service.c), "work")))
        }
    }

    @Test fun damagedLocalPackageIsRepairedAndNeverCountedAsAlreadyDownloaded() = runBlocking {
        Service(total = 3).use { service ->
            val repository = repository(service)
            val first = repository.cache.window(service.c, "work", "v1", 0, 3)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            library.localFile(first.asset).writeText("damaged")
            assertTrue(repository.cache.chapters(first.publication.scope, "work", "v1", verify = true).isEmpty())
            val repaired = downloadNovelContents(repository, service.c, NovelDownloadTask(novelScope(service.c), "work", "v1", "test")) {}
            assertEquals("completed", repaired.state); assertEquals(3, repaired.completed)
            assertEquals(3, repository.cache.chapters(first.publication.scope, "work", "v1", verify = true).size)
        }
    }

    @Test fun overlappingWindowRecoversBookmarkAfterFirstPackageIsDamaged() = runBlocking {
        Service(total = 3).use { service ->
            val repository = repository(service)
            val first = repository.cache.window(service.c, "work", "v1", 1, 1)
            val alternate = repository.cache.window(service.c, "work", "v1", 0, 3)
            val saved = JSONObject().put("href", "chapters/c1.xhtml").toString()
            LibraryRepository(RuntimeEnvironment.getApplication()).localFile(first.asset).writeText("damaged")
            val result = repository.bookmarkTarget(first.asset.id, saved)
            assertEquals(alternate.asset.id, result.asset.id)
            assertEquals(saved, result.locator)
        }
    }

    @Test fun staleWorkerCannotOverwritePauseOrResumedOperation() = runBlocking {
        val store = NovelDownloads(RuntimeEnvironment.getApplication())
        val task = NovelDownloadTask("novel:unique-${java.util.UUID.randomUUID()}", "work", "v1", "test")
        assertTrue(store.save(task))
        assertTrue(store.save(task.copy(state = "paused", completed = 2), task.operation))
        assertFalse(store.save(task.copy(state = "completed", completed = 100), task.operation))
        val resumed = task.copy(operation = "new-operation")
        assertTrue(store.save(resumed))
        assertFalse(store.save(task.copy(state = "failed"), task.operation))
        assertEquals(resumed, NovelDownloads(RuntimeEnvironment.getApplication()).read(task.key))
    }

    @Test fun brokenAheadChapterDoesNotPreventLaterReadableChaptersFromPrefetching() = runBlocking {
        Service(total = 5).use { service ->
            val repository = repository(service)
            val current = repository.cache.window(service.c, "work", "v1", 0, 1)
            service.broken += 1
            try { repository.cache.prefetch(service.c, current.publication, 0); fail("partial prefetch must remain visible") } catch (_: NovelApiException) {}
            assertEquals(setOf(0, 2, 3), service.cached)
            assertNotNull(repository.cachedChapter(current.publication.scope, "work", "v1", "c0"))
            assertEquals("c1", repository.cache.adjacent(current.publication.scope, "work", "v1", 0, 1)!!.chapter!!.getString("id"))
        }
    }

    @Test fun nextChapterIsExposedForLayoutBeforeFartherDownloadsAndWhenAlreadyCached() = runBlocking {
        Service(total = 4).use { service ->
            val repository = repository(service)
            val current = repository.cache.window(service.c, "work", "v1", 0, 1)
            var ready = 0
            repository.cache.prefetch(service.c, current.publication, 0) {
                ready++
                assertNotNull(repository.cachedChapter(current.publication.scope, "work", "v1", "c1"))
                assertFalse("The immediate neighbour must be warmed first", 2 in service.cached)
            }
            assertEquals(1, ready)
            repository.cache.prefetch(service.c, current.publication, 0) { ready++ }
            assertEquals("Already downloaded chapters also trigger layout warmup", 2, ready)
            assertNull(repository.dao.state(NovelRepository.stateId(current.publication.scope, "work")))
        }
    }

    @Test fun serverCacheCompletionIsNotLocalDownloadCompletionUntilPackageValidation() = runBlocking {
        Service(total = 3).use { service ->
            service.cacheJobs = true
            val repository = repository(service)
            val updates = mutableListOf<NovelDownloadTask>()
            val task = NovelDownloadTask(novelScope(service.c), "work", "v1", "test")
            service.packageVersion = "wrong-package-version"
            try { downloadNovelContents(repository, service.c, task) { updates += it }; fail("invalid local EPUB") } catch (_: IllegalArgumentException) {}
            assertTrue(service.requests.contains("POST works/work/cache-jobs"))
            assertTrue(service.requests.none { it.startsWith("GET chapters/") })
            assertTrue(updates.all { it.completed == 0 && it.state != "completed" })
            assertTrue(repository.dao.publications(task.scope).isEmpty())
            service.packageVersion = null
            val final = downloadNovelContents(repository, service.c, task) {}
            assertEquals("completed", final.state); assertEquals(3, final.completed)
        }
    }

    @Test fun resumingServerWarmupReusesItsJobAndRejectsAnotherVersionsResult() = runBlocking {
        Service(total = 3).use { service ->
            service.cacheJobs = true; service.jobChapters = listOf("c0", "c1", "c2")
            val repository = repository(service)
            val task = NovelDownloadTask(novelScope(service.c), "work", "v1", "test", serverJobId = "cache-job",
                serverSelection = LibraryRepository.digest("c0/c1/c2"))
            val final = downloadNovelContents(repository, service.c, task) {}
            assertEquals(3, final.completed)
            assertFalse(service.requests.any { it == "POST works/work/cache-jobs" })
        }
        Service(total = 3).use { service ->
            service.cacheJobs = true; service.jobVersion = "v2"
            val repository = repository(service)
            try { downloadNovelContents(repository, service.c, NovelDownloadTask(novelScope(service.c), "work", "v1", "test")) {}; fail("wrong server job version") }
            catch (_: IllegalArgumentException) {}
            assertFalse(service.requests.any { it.endsWith("publication.epub") })
        }
    }

    @Test fun offlineBookEntryUsesTheLastReadWindowInsteadOfTheLatestPrefetchedWindow() = runBlocking {
        Service().use { service ->
            val repository = repository(service)
            val first = repository.cache.window(service.c, "work", "v1", 0, 1)
            val read = repository.cache.window(service.c, "work", "v1", 3, 1)
            repository.cache.window(service.c, "work", "v1", 6, 1)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            library.dao.putProgress(ContentProgressEntity(first.asset.id, locatorType = "text", locatorJson = "{}", updatedAt = 100))
            library.dao.putProgress(ContentProgressEntity(read.asset.id, locatorType = "text", locatorJson = "{}", updatedAt = 200))
            repository.dao.putState(NovelReadingStateEntity(NovelRepository.stateId(first.publication.scope, "work"), first.publication.scope, "work", "device",
                localPosition = """{"version_id":"another-version","asset_id":"another-window"}"""))
            assertEquals(read.asset.id, repository.downloaded(first.publication.scope).single().id)
        }
    }

    @Test fun offlineOpenSkipsDamagedWindowsAndHonorsExplicitChapterAndVersion() = runBlocking {
        Service().use { service ->
            val repository = repository(service)
            val broken = repository.cache.window(service.c, "work", "v1", 0, 1)
            val later = repository.cache.window(service.c, "work", "v1", 4, 1)
            repository.cache.window(service.c, "work", "v2", 0, 1)
            val library = LibraryRepository(RuntimeEnvironment.getApplication())
            library.localFile(broken.asset).writeText("truncated")
            val before = service.requests.size
            LibraryResources.offlineOnly = true
            try {
                val opened = repository.prepare(service.c, "work", "v1")
                assertEquals(later.asset.id, opened.asset.id)
                assertEquals("chapters/c4.xhtml", JSONObject(opened.locator!!).getString("href"))
                val missing = runCatching { repository.prepare(service.c, "work", "v1", "c0") }.exceptionOrNull()
                assertEquals("此章节尚未下载", missing?.message)
                assertEquals(before, service.requests.size)
                assertNull(repository.dao.state(NovelRepository.stateId(novelScope(service.c), "work")))
            } finally { LibraryResources.offlineOnly = false }
        }
    }

    @Test fun unreadDownloadOpensAfterDisconnectWhileServerRejectionsRemainVisible() = runBlocking {
        Service().use { service ->
            val repository = repository(service)
            repository.cache.window(service.c, "work", "v1", 5, 1)
            val first = repository.cache.window(service.c, "work", "v1", 1, 1)
            service.server.dispatcher = QueueDispatcher()
            service.server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
            val rejected = runCatching { repository.prepare(service.c, "work") }.exceptionOrNull()
            assertEquals(403, (rejected as NovelApiException).status)
            service.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            }
            val opened = repository.prepare(service.c, "work")
            assertEquals(first.asset.id, opened.asset.id)
            assertEquals("chapters/c1.xhtml", JSONObject(opened.locator!!).getString("href"))
            assertNull(repository.dao.state(NovelRepository.stateId(novelScope(service.c), "work")))
        }
    }

    @Test fun redirectedDetailRemainsAvailableAfterNavigationToTheCanonicalWorkOffline() = runBlocking {
        Service().use { service ->
            service.detail = "canonical"
            val repository = repository(service)
            assertEquals("canonical", repository.get(service.c, listOf("works", "work")).getString("id"))
            val before = service.requests.size
            LibraryResources.offlineOnly = true
            try {
                val page = repository.get(service.c, listOf("works", "canonical"))
                assertEquals("canonical", page.getString("id")); assertTrue(page.has("_cached_at"))
                assertEquals(before, service.requests.size)
            } finally { LibraryResources.offlineOnly = false }
        }
    }

    @Test fun malformedChapterCannotBeCountedAsLocallyReadableAndOtherChaptersSurvive() = runBlocking {
        Service(total = 3).use { service ->
            service.badXml += 1
            val repository = repository(service)
            val task = downloadNovelContents(repository, service.c, NovelDownloadTask(novelScope(service.c), "work", "v1", "test")) {}
            assertEquals("partial", task.state); assertEquals(2, task.completed); assertEquals(1, task.failed)
            assertEquals(setOf("c0", "c2"), repository.cache.chapters(task.scope, "work", "v1").map { it.getString("id") }.toSet())
        }
    }

    @Test fun unreadableFollowingPackageChapterCannotBlockOpeningTheCurrentChapter() = runBlocking {
        Service(total = 3).use { service ->
            service.badXml += 1
            val repository = repository(service)
            val prepared = repository.prepare(service.c, "work", "v1", "c0")
            assertFalse(service.requests.any { it == "GET chapters/c1" || it == "GET chapters/c2" })
            val publication = repository.dao.publication(prepared.asset.id)!!
            assertEquals(listOf("c0"), NovelPublicationMap(JSONObject(publication.mappingJson)).chapters.map { it.getString("id") })
            assertFalse(repository.dao.state(NovelRepository.stateId(novelScope(service.c), "work"))!!.pending)
        }
    }
}
