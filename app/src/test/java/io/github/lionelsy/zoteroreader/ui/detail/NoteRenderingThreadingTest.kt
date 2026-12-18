package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.ContinuationInterceptor

/**
 * JVM behaviour tests for keeping note image resolution, document rendering and document hashing
 * off the main thread. Large rendered notes can inline megabytes of base64 image data, so the
 * render path must dispatch that CPU work to [Dispatchers.Default] and carry the precomputed
 * content hash instead of scanning the rendered string on the caller thread.
 */
class NoteRenderingThreadingTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun inlineImageResolutionRunsOnDefaultDispatcherOffTheCallerThread() = runBlocking {
        val callerThread = Thread.currentThread()
        val observedThreads = CopyOnWriteArrayList<Thread>()
        val observedDispatcher = AtomicReference<CoroutineDispatcher?>()
        val service = object : NoteImageLocalService {
            override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> {
                observedThreads += Thread.currentThread()
                observedDispatcher.set(
                    currentCoroutineContext()[ContinuationInterceptor] as? CoroutineDispatcher
                )
                return keys.associateWith { key ->
                    NoteImageLocalResult.Available(
                        attachmentKey = key,
                        source = NoteImageLocalSource.DIRECT_MIRROR,
                        mimeType = NoteImageMime.PNG,
                        bytes = pngBytes(1, 1),
                        width = 1,
                        height = 1
                    )
                }
            }

            override suspend fun resolveOne(key: String): NoteImageLocalResult =
                error("resolveOne must not be used by note rendering")
        }

        val resolved = resolveNoteInlineImagesForRender(
            rawHtml = """<p>intro</p><img alt="diagram" data-attachment-key="KEYA0001">""",
            imageService = service,
            strings = strings
        )

        assertEquals(setOf("KEYA0001"), resolved.results.keys)
        assertTrue(resolved.results.getValue("KEYA0001") is NoteImageLocalResult.Available)
        assertFalse("the render fingerprint must be computed", resolved.fingerprint.isEmpty())
        assertEquals(1, observedThreads.size)
        assertNotEquals(callerThread, observedThreads.single())
        assertSame(Dispatchers.Default, observedDispatcher.get())
    }

    @Test
    fun documentRenderingAndContentHashRunOnDefaultDispatcherOffTheCallerThread() = runBlocking {
        val callerThread = Thread.currentThread()
        val observedThreads = CopyOnWriteArrayList<Thread>()
        val recordingStrings = RecordingAppStrings(strings, observedThreads)
        val key = noteRenderKeyFor(
            rawHtml = """<p>Hello</p><img alt="pic" width="2" height="2" data-attachment-key="KEYA0001">""",
            isDarkTheme = false,
            isCompactPreview = true,
            usePaperBackground = true,
            systemLocale = Locale.US,
            strings = recordingStrings,
            imageFingerprint = "fingerprint"
        )
        val images = mapOf(
            "KEYA0001" to NoteImageLocalResult.Available(
                attachmentKey = "KEYA0001",
                source = NoteImageLocalSource.DIRECT_MIRROR,
                mimeType = NoteImageMime.PNG,
                bytes = pngBytes(2, 2),
                width = 2,
                height = 2
            )
        )

        val snapshot = renderNoteDocumentForDisplay(key = key, inlineImages = images)

        val renderedThreads = observedThreads.toList()
        assertTrue("rendering must resolve localized notice copy", renderedThreads.isNotEmpty())
        assertTrue(
            "rendering must stay off the caller thread: ${renderedThreads.map { it.name }}",
            renderedThreads.all { it !== callerThread }
        )
        assertTrue(
            "rendering must run on the Default dispatcher: ${renderedThreads.map { it.name }}",
            renderedThreads.all {
                it.name.substringBefore(" @coroutine").startsWith("DefaultDispatcher-worker")
            }
        )
        val expected = renderNoteDocument(key.copy(strings = strings), inlineImages = images)
        assertTrue(snapshot.html.contains("data:image/png;base64,"))
        assertEquals(expected, snapshot.html)
        assertEquals(expected.hashCode(), snapshot.contentHash)
    }

    @Test
    fun coordinatorKeepsPrecomputedContentHashAcrossCommitAndCacheHit() {
        val cache = NoteDocumentCache(maxEntries = 4)
        val coordinator = NoteRenderCoordinator(cache)
        val key = noteRenderKeyFor(
            rawHtml = "<p>cached</p>",
            isDarkTheme = false,
            isCompactPreview = true,
            usePaperBackground = false,
            systemLocale = Locale.US,
            strings = strings
        )
        val html = "<html><body>cached document</body></html>"
        val start = coordinator.begin(key)
        assertTrue(start is Loading)
        val precomputedHash = html.hashCode() xor 0x13579BDF
        assertNotEquals(html.hashCode(), precomputedHash)

        assertTrue(
            coordinator.commit(
                token = (start as Loading).token,
                key = key,
                html = html,
                contentHash = precomputedHash
            )
        )

        assertEquals(html, cache.get(key))
        val hit = coordinator.begin(key)
        assertTrue(hit is Ready)
        hit as Ready
        assertEquals(html, hit.html)
        assertEquals(
            "cache hits must reuse the stored hash instead of rehashing the document",
            precomputedHash,
            hit.contentHash
        )
    }

    private class RecordingAppStrings(
        private val delegate: AppStrings,
        private val threads: MutableList<Thread>
    ) : AppStrings {
        override fun get(id: Int): String {
            threads += Thread.currentThread()
            return delegate[id]
        }

        override fun format(id: Int, vararg args: Any?): String {
            threads += Thread.currentThread()
            return delegate.format(id, *args)
        }

        override fun plural(id: Int, count: Int, vararg args: Any?): String {
            threads += Thread.currentThread()
            return delegate.plural(id, count, *args)
        }
    }

    private companion object {
        fun pngBytes(width: Int, height: Int): ByteArray {
            val header = ByteArray(33)
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(header, 0)
            header[11] = 13
            header[12] = 'I'.code.toByte()
            header[13] = 'H'.code.toByte()
            header[14] = 'D'.code.toByte()
            header[15] = 'R'.code.toByte()
            header[16] = (width ushr 24).toByte()
            header[17] = (width ushr 16).toByte()
            header[18] = (width ushr 8).toByte()
            header[19] = width.toByte()
            header[20] = (height ushr 24).toByte()
            header[21] = (height ushr 16).toByte()
            header[22] = (height ushr 8).toByte()
            header[23] = height.toByte()
            return header
        }
    }
}
