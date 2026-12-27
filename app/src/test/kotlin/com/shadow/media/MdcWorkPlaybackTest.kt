package com.shadow.media

import com.shadow.media.database.MediaHistoryEntity
import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.model.UnifiedPlaybackRequest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class MdcWorkPlaybackTest {
    private val work = UnifiedMediaItem(MediaKey("mdc:one", "film"), "影片名称", "Movie", subtitle = "示例演员")
    private fun record(version: String, time: Long, key: MediaKey = work.key, position: Long = 12_000, done: Boolean = false): MediaHistoryEntity {
        val history = externalHistoryKey(key.providerId, key.itemId + ":version:" + version)
        return MediaHistoryEntity(history.stableId, history.providerId, history.itemId, work.title,
            positionMs = position, durationMs = 30_000, completed = done, lastPlayedAtEpochMs = time)
    }
    private fun source(version: String) = JSONObject().put("version_id", version)
        .put("url", "https://example.com/video/$version").put("playable_in_app", true)
        .put("mime_type", "application/vnd.apple.mpegurl")
    private fun plan(vararg sources: JSONObject) = JSONObject().put("sources", JSONArray(sources.toList()))

    @Test fun localSubtitlesOnlyAuthorizeExactRevisionAndFileOnTheConnectedServer() = runBlocking {
        val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
            url = "https://example.com/", token = "REPLACE_TEST"), OkHttpClient())
        val revision = "a".repeat(32)
        val path = "/api/media/v1/swipe/queue/file/ticket/asset"
        val local = source("local-$revision").put("asset_revision", revision)
            .put("source_id", "asset").put("url", path).put("mime_type", "video/mp4")
        val candidate = provider.workStream(plan(local).defaultMdcSource())
        assertEquals("https://example.com$path", candidate.url)
        assertEquals("Bearer REPLACE_TEST", candidate.requiredHeaders["Authorization"])
        val online = provider.workStream(source("online"))
        assertTrue(online.requiredHeaders.isEmpty())
        assertNull(online.credentialOrigin)
        for (bad in listOf("https://example.com$path", "https://example.org$path", "$path?q=x",
            "$path/../asset", "$path-other", path.replace("ticket", "%2F"))) {
            val fake = JSONObject(local.toString()).put("url", bad)
            assertTrue(plan(fake).mdcPlayableSources().isEmpty())
            assertTrue(runCatching { provider.workStream(fake) }.isFailure)
        }
        assertTrue(plan(local.put("asset_revision", "b".repeat(32))).mdcPlayableSources().isEmpty())
        assertTrue(plan(source("online").put("url", path)).mdcPlayableSources().isEmpty())
    }

    @Test fun subtitleSearchRequiresTheExactRevisionAndEpisodeAcrossManyCuts() = runBlocking {
        val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
            url = "https://example.com/", token = "REPLACE_TEST"), OkHttpClient())
        val key = MediaKey(provider.descriptor.id, "film")
        val sources = JSONArray()
        val tracks = JSONArray()
        repeat(256) { i ->
            sources.put(source("v$i").put("asset_revision", "r$i").put("season", 1).put("episode_number", i + 1))
            val id = i.toString(16).padStart(32, '0')
            tracks.put(JSONObject().put("url", "/api/media/v1/works/film/subtitles/$id")
                .put("version_id", "v$i").put("asset_revision", "r$i").put("season", 1).put("episode_number", i + 1))
        }
        tracks.getJSONObject(0).remove("asset_revision")
        tracks.getJSONObject(1).put("asset_revision", "r2")
        tracks.getJSONObject(2).put("season", 2)
        tracks.getJSONObject(3).put("episode_number", 99)
        val plan = JSONObject().put("sources", sources).put("subtitles", tracks)
        val results = provider.cueTracks(key, plan)
        assertEquals(256, results.size)
        assertTrue(results.take(4).all { it.version == null })
        assertEquals((4..255).map { "v$it" }, results.drop(4).map { it.version })
    }

    @Test fun historyIsIsolatedByConnectionWorkAndVersionAndOnlyUnfinishedCutsCanResume() {
        assertEquals(MediaKey("external:mdc:one", "film:version"), work.key.mdcHistoryPrefix())
        val progress = mdcVersionProgress(work.key, listOf(
            record("first", 10), record("second", 20), record("finished", 30, done = true),
            record("end", 31, position = 30_000), record("empty", 40, position = 0),
            record("first", 50, work.key.copy(providerId = "mdc:two")),
            record("other", 60, work.key.copy(itemId = "film2")), record("", 70),
        ))
        assertEquals(listOf("end", "finished", "second", "first"), progress.map { it.version })
        assertTrue(progress.take(2).all { it.completed && it.positionMs == 0L })
        val target = progress.first { !it.completed }.handoff(work)
        assertEquals(MediaKey("mdc:one", "film:version:second"), target.key)
        assertEquals(12_000L, target.progressMs)
    }

    @Test fun exactVersionResumeKeepsOtherLinesAvailableWithoutTransferringTime() {
        val progress = mdcVersionProgress(work.key, listOf(record("first", 10), record("second", 20)))
        val plan = plan(source("new"), source("first"), source("second"))
        val resume = mdcWorkPlan(plan, MdcPlaybackAction.RESUME, progress)
        assertEquals("second", resume.automatic!!.getString("version_id"))
        assertEquals(listOf("second", "first", "new"), resume.sources.map { it.getString("version_id") })
        assertNull(mdcWorkPlan(plan, MdcPlaybackAction.DEFAULT, progress).automatic)
        val missing = mdcWorkPlan(plan(source("first")), MdcPlaybackAction.RESUME, progress)
        assertTrue(missing.versionMissing)
        assertNull(missing.automatic)
        assertEquals("first", missing.sources.single().getString("version_id"))
    }

    @Test fun defaultPlaybackKeepsEmbyPriorityAndOnlyStartsOneConfirmedRoute() {
        val plan = plan(source("one"), source("two").put("probe_ok", false),
            source("three").put("playable_in_app", false), source("four").put("url", "file:///video"),
            source("five").put("version_id", JSONObject.NULL), source("six").put("url", JSONObject.NULL))
        assertEquals("one", mdcWorkPlan(plan, MdcPlaybackAction.DEFAULT, emptyList()).automatic?.getString("version_id"))
        assertNull(mdcWorkPlan(plan, MdcPlaybackAction.BROWSE, emptyList()).automatic)
        assertNull(selectMdcRecoverySource(plan, "two", ""))
        plan.put("emby", JSONObject().put("item_id", "exact"))
        assertTrue(mdcWorkPlan(plan, MdcPlaybackAction.DEFAULT, emptyList()).emby)
        assertThrows(IllegalStateException::class.java) { mdcWorkPlan(plan, MdcPlaybackAction.RESUME, emptyList()) }
    }

    @Test fun oldServerWithoutVersionIdentityIsDistinguishedFromNoPlayableSources() {
        val legacy = plan(source("first").put("version_id", JSONObject.NULL).put("probe_ok", JSONObject.NULL))
        val result = mdcWorkPlan(legacy, MdcPlaybackAction.RESUME, emptyList())
        assertTrue(result.needsVersionSupport)
        assertFalse(result.versionMissing)
        assertNull(result.automatic)
        assertFalse(mdcWorkPlan(plan(), MdcPlaybackAction.BROWSE, emptyList()).needsVersionSupport)
        val skipped = plan(source("valid").put("probe_ok", JSONObject.NULL))
        assertEquals("valid", mdcWorkPlan(skipped, MdcPlaybackAction.DEFAULT, emptyList()).automatic?.getString("version_id"))
    }

    @Test fun directPlaySkipsUnusableRoutesAndRequiresAnUnambiguousPortableVersion() {
        val invalid = listOf(source("failed").put("probe_ok", false), source("web").put("playable_in_app", false),
            source("file").put("url", "file:///example"), source("embedded").put("url", "https://u@example.com/video"),
            source("bad:version:id"), source("null"), source("a".repeat(129)))
        val mixed = plan(*(invalid + source("cut-B_2")).toTypedArray())
        assertEquals("cut-B_2", mixed.defaultMdcSource().getString("version_id"))
        assertEquals(1, mixed.mdcPlayableSources().size)
        assertThrows(IllegalStateException::class.java) { plan(*invalid.toTypedArray()).defaultMdcSource() }
        assertNull(work.key.mdcVersionId())
        for (bad in listOf("", "null", "a:b", "a/b", "a".repeat(129))) {
            assertThrows(IllegalArgumentException::class.java) {
                work.key.copy(itemId = "film:version:$bad").mdcVersionId()
            }
        }
    }

    @Test fun choosingAnotherPartForHandoffDropsThePreviousPartsIdentityAndPosition() {
        val prior = work.mdcVersionHandoff("cd1", 90_000)
        val next = prior.mdcVersionHandoff("cd2", 0)
        val handoff = requireNotNull(next.key.toHandoffUri(next.progressMs).toMediaHandoffOrNull())
        assertEquals("film:version:cd2", handoff.key.itemId)
        assertEquals("cd2", handoff.key.mdcVersionId())
        assertEquals(0L, handoff.positionMs)
    }

    @Test fun versionedProviderResolvePreservesMimeForExtensionlessStreams() = runBlocking {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(id = "one", name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/library/").toString(), allowHttp = true), OkHttpClient())
            server.enqueue(MockResponse().setBody(plan(source("other"), source("correct").put("probe_ok", JSONObject.NULL)).toString()))
            val response = provider.resolve(UnifiedPlaybackRequest(work.key.copy(itemId = "film:version:correct")))
            assertEquals("/library/api/media/v1/works/film/plan?online=true&version_id=correct", server.takeRequest().path)
            assertEquals("https://example.com/video/correct", response.single().url)
            assertEquals("application/vnd.apple.mpegurl", response.single().mimeType)
            assertTrue(response.single().requiredHeaders.isEmpty())
        }
    }

    @Test fun exactResumeCannotUseAnUnrelatedPartEvenIfTheServerIgnoresTheFilter() = runBlocking {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(id = "one", name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/").toString(), allowHttp = true), OkHttpClient())
            val other = plan(source("cd1"))
            repeat(3) { server.enqueue(MockResponse().setBody(other.toString())) }
            val missing = provider.resolve(UnifiedPlaybackRequest(work.key.copy(itemId = "film:version:cd2")))
            assertTrue(missing.isEmpty())
            assertEquals("/api/media/v1/works/film/plan?online=true&version_id=cd2", server.takeRequest().path)
            provider.plan(work.key)
            assertEquals("/api/media/v1/works/film/plan", server.takeRequest().path)
            provider.plan(work.key, online = true)
            assertEquals("/api/media/v1/works/film/plan?online=true", server.takeRequest().path)
        }
    }

    @Test fun classificationsNavigateByStableIdAndUnknownTermsAreIgnored() {
        val terms = mdcTaxonomyFilters(JSONObject("""{"release_year":2024,"classification_refs":{
            "contents":[{"id":"contents:a","name":"甲"}],"regions":[{"id":"regions:b","name":"乙"},{"name":"缺失"}],
            "unknown":[{"id":"c","name":"丙"}]}}"""))
        assertEquals(3, terms.size)
        assertEquals("2024", terms.first().filters.year)
        for ((key, id) in mapOf("contents" to "contents:a", "regions" to "regions:b")) {
            val request = terms.single { key in it.filters.terms }.filters.request("")
            assertEquals(id, request.getJSONArray(key).getString(0))
        }
        assertEquals("演员甲", MdcWorkFilter.from("actor", "person", "演员甲")!!.filters.actorName)
    }

    @Test fun bindingNeverUsesActorNamesAsTheSearchTerm() {
        assertEquals("影片名称", work.mdcMatchQuery())
        assertEquals("MOVIE-1", work.copy(externalIds = mapOf("code" to "MOVIE-1")).mdcMatchQuery())
        assertEquals(200, work.copy(title = "片".repeat(250)).mdcMatchQuery().length)
    }
}
