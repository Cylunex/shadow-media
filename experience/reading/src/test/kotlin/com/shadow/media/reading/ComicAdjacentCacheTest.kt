package com.shadow.media.reading

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ComicAdjacentCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun delayedPrefetchCannotReplaceNewerPageOrDeleteAVisibleFile() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val cache = ComicAdjacentCache { index, _ ->
            if (index == 1) release.await()
            folder.newFile("$index.img")
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { cache.warm(1) }
        cache.warm(2)
        release.complete(Unit)
        first.join()
        assertFalse(File(folder.root, "1.img").exists())
        val visible = cache.take(2)
        cache.warm(3)
        cache.close()
        assertTrue(visible.exists())
        assertFalse(File(folder.root, "3.img").exists())
    }

    @Test fun cancelledNonInterruptibleRenderDoesNotLeaveAnUnclaimedPage() = runBlocking {
        for (visible in listOf(false, true)) {
            val release = CompletableDeferred<Unit>()
            val cache = ComicAdjacentCache { _, _ ->
                withContext(NonCancellable) { release.await() }
                folder.newFile()
            }
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                if (visible) cache.take(0) else cache.warm(0)
            }
            job.cancel()
            release.complete(Unit)
            job.join()
            assertTrue(folder.root.listFiles()!!.isEmpty())
            cache.close()
        }
    }
}
