package com.shadow.media.library

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import com.shadow.media.database.ContentProgressEntity
import com.shadow.media.model.AudioMode
import com.shadow.media.model.UnifiedPlaybackRequest
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class DocumentImportTest {
    private lateinit var library: LibraryRepository
    private lateinit var source: File
    private val directory = Uri.parse("content://example.com/tree/album")
    private val book = Uri.parse("content://example.com/document/book")
    private var pages = listOf("10.jpg", "2.jpg", "nested.png", "notes.txt")
    private var queries = 0
    private var nested: List<String> = emptyList()
    private var stillLoading = false
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Before fun prepare() {
        val context: Context = RuntimeEnvironment.getApplication()
        library = LibraryRepository(context)
        source = File(context.cacheDir, "source.txt").apply { writeText("内容一") }
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "application/octet-stream"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, where: String?, args: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?) = 0
            override fun openFile(uri: Uri, mode: String) =
                ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                args: Array<out String>?, sort: String?): Cursor {
                queries++
                val columns = requireNotNull(projection)
                val cursor = MatrixCursor(columns)
                val names = when (uri.lastPathSegment) {
                    "children" -> if (uri.pathSegments.dropLast(1).last() == "nested.png") {
                        if (stillLoading) cursor.extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
                        nested
                    } else pages
                    "book" -> listOf("book.txt")
                    else -> listOf("album")
                }
                names.forEach { name ->
                    cursor.addRow(columns.map { column ->
                        when (column) {
                            Document.COLUMN_DISPLAY_NAME, Document.COLUMN_DOCUMENT_ID -> name
                            Document.COLUMN_MIME_TYPE -> if (name in setOf("album", "nested.png")) Document.MIME_TYPE_DIR else "image/jpeg"
                            else -> null
                        }
                    })
                }
                return cursor
            }
        }
        provider.attachInfo(context, ProviderInfo().apply { authority = "example.com" })
        ShadowContentResolver.registerProviderInternal("example.com", provider)
    }

    @Test fun reorderedDirectoryKeepsTheRevisionAndProgressButChangedPagesResetIt() = runBlocking {
        val first = library.importImageDirectory(directory)
        try {
            assertTrue("query names and types once per directory", queries <= 3)
            assertEquals(listOf("2.jpg", "10.jpg"), LibraryRepository.comicPages(library.localFile(first)))
            val progress = ContentProgressEntity(first.id, locatorType = "page", locatorJson = """{"page":1}""", updatedAt = 10)
            library.dao.putProgress(progress)
            pages = pages.reversed()
            val repeated = library.importImageDirectory(directory)
            assertEquals(first.revision, repeated.revision)
            assertEquals(progress, library.dao.progress(first.id))
            source.writeText("内容二")
            val changed = library.importImageDirectory(directory)
            assertNotEquals(first.revision, changed.revision)
            assertNull(library.dao.progress(first.id))
            assertFalse(library.folder(first.id).listFiles().orEmpty().any { it.extension == "part" })
        } finally { library.remove(first.id) }
    }

    @Test fun videoScanUsesOneListingPerDirectoryAndKeepsThePreviousSnapshotOnPartialRefresh() = runBlocking {
        val videos = LocalVideoRepository(app)
        app.getSharedPreferences("local_videos", 0).edit().putStringSet("folders", setOf(directory.toString())).commit()
        pages = listOf("film.mp4", "film.zh.srt", "nested.png") + List(200) { "ignore$it.txt" }
        nested = listOf("other.mp4", "film.en.srt", "nested.png")
        videos.refresh()
        val previous = videos.videos()
        assertEquals(listOf("film.mp4", "other.mp4"), previous.map { it.title })
        assertEquals(listOf("film.zh.srt"), videos.resolve(UnifiedPlaybackRequest(previous.first().key)).single().subtitles.map { it.label })
        assertTrue("metadata lookups grew with the file count: $queries", queries <= 4)
        pages = listOf("partial.mp4", "nested.png")
        stillLoading = true
        assertTrue(runCatching { videos.refresh() }.isFailure)
        assertEquals(previous, videos.videos())
        stillLoading = false
        videos.refresh()
        assertEquals(listOf("other.mp4", "partial.mp4"), videos.videos().map { it.title })
    }

    @Test fun subtitlesRespectDottedTitlesLanguageSuffixesAndPerVideoLimit() = runBlocking {
        val videos = LocalVideoRepository(app)
        app.getSharedPreferences("local_videos", 0).edit().putStringSet("folders", setOf(directory.toString())).commit()
        val tracks = "zh en fr de ja ko it es pt tr ru ar nl vi th pl fi el id sv".split(' ').map { "Film.$it.vtt" }
        pages = listOf("Film.mp4", "Film.Cut.mkv", "film.cut.ZH.srt", "Film.extra.ass", "Film2.zh.srt", "Film.1.vtt") + tracks
        videos.refresh()
        suspend fun subtitles(name: String) = videos.resolve(UnifiedPlaybackRequest(videos.videos().single { it.title == name }.key))
            .single().subtitles.map { it.label }
        assertEquals(listOf("film.cut.ZH.srt"), subtitles("Film.Cut.mkv"))
        assertEquals(tracks.take(16), subtitles("Film.mp4"))
    }

    @Test fun musicWalkKeepsFolderNamesAndMatchesLyricsWithoutPerSongNameQueries() = runBlocking {
        pages = listOf("Song.mp3", "song.LRC", "nested.png")
        nested = listOf("other.mp3", "unrelated.lrc")
        val music = MusicRepository(app, library)
        val progress = mutableListOf<Int>()
        assertEquals(2, music.importDirectory(directory) { progress += it })
        assertEquals(listOf(1, 2), progress)
        assertTrue("expected a root name and two listings, was $queries", queries <= 3)
        fun assetId(name: String) = LibraryRepository.digest("local:" + DocumentsContract.buildDocumentUriUsingTree(directory, name))
        val song = requireNotNull(music.dao.track(assetId("Song.mp3")))
        assertEquals("album", song.folder)
        assertEquals("内容一", song.lyrics)
        val other = requireNotNull(music.dao.track(assetId("other.mp3")))
        assertEquals("nested.png", other.folder)
        assertTrue(other.lyrics.isBlank())
    }

    @Test fun musicRejectsBooksWithoutAddingThemAndBookImportOnlyCopiesTheSource() = runBlocking {
        try {
            library.importDocument(book, AudioMode.MUSIC)
            fail("music importer accepted a book")
        } catch (_: IllegalArgumentException) {}
        val id = LibraryRepository.digest("local:$book")
        assertNull(library.dao.asset(id))
        val asset = library.importDocument(book)
        try {
            assertEquals("BOOK", asset.kind)
            assertEquals("内容一", library.localFile(asset).readText())
            assertFalse(library.folder(id).listFiles().orEmpty().any { it.extension == "part" })
        } finally { library.remove(id) }
        assertEquals("内容一", source.readText())
    }
}
