package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** Red tests for bounded document-cache memory use and clear-versus-commit ordering. */
class NoteImageCacheLifecycleTest {

    private val strings = ResourceFileAppStrings()

    private fun key(rawHtml: String) = noteRenderKeyFor(
        rawHtml,
        false,
        false,
        false,
        null,
        Locale.US,
        strings
    )

    @Test
    fun documentCacheClearRejectsInFlightCommitWithoutRepopulating() {
        val cache = NoteDocumentCache(maxEntries = 4)
        val coordinator = NoteRenderCoordinator(cache)
        val key = noteRenderKeyFor(
            "<p>cache</p>",
            false,
            false,
            false,
            null,
            Locale.US,
            ResourceFileAppStrings()
        )
        val loading = coordinator.begin(key) as Loading
        cache.clear()
        assertFalse(coordinator.commit(loading.token, key, "<html>old</html>"))
        assertNull(cache.get(key))
    }

    @Test
    fun defaultDocumentCacheBoundsLargeDocumentsByMemoryBudget() {
        val cache = NoteDocumentCache(maxEntries = 4)
        val huge = "x".repeat(10_000_000)
        val k1 = key("<p>huge 1</p>")
        val k2 = key("<p>huge 2</p>")
        val k3 = key("<p>huge 3</p>")
        cache.put(k1, huge)
        cache.put(k2, huge)
        cache.put(k3, huge)
        assertTrue("size=${cache.size}", cache.size < 2)

        val k = key("<p>small then huge</p>")
        cache.put(k, "small")
        cache.put(k, huge)
        assertNull(cache.get(k))
    }
}
