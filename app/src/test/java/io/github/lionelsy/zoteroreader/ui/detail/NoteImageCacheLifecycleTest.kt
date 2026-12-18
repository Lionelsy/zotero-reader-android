package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Locale

/**
 * Behaviour tests for bounded note document caching and image-state invalidation lifecycles:
 * byte/entry eviction, clear-versus-commit ordering, identity changes from cache wipes, account
 * switches and foreground resumes, and stale image/render token rejection.
 */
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

    @Test
    fun documentCacheEvictsByEstimatedBytesAndKeepsLruOrder() {
        val cache = NoteDocumentCache(maxEntries = 10, maxBytes = 100L)
        val k1 = key("<p>1</p>")
        val k2 = key("<p>2</p>")
        val k3 = key("<p>3</p>")
        val k4 = key("<p>4</p>")

        cache.put(k1, "a".repeat(15))
        cache.put(k2, "b".repeat(15))
        assertEquals(60L, cache.estimatedBytes)
        assertNotNull(cache.get(k1))

        cache.put(k3, "c".repeat(15))
        assertEquals(3, cache.size)
        assertEquals(90L, cache.estimatedBytes)

        cache.put(k4, "d".repeat(15))
        assertEquals(3, cache.size)
        assertEquals(90L, cache.estimatedBytes)
        assertNull("the least recently used document must be evicted first", cache.get(k2))
        assertNotNull(cache.get(k1))
        assertNotNull(cache.get(k3))
        assertNotNull(cache.get(k4))
    }

    @Test
    fun documentCacheEnforcesEntryLimitAndDropsOversizedReplacement() {
        val entryBounded = NoteDocumentCache(maxEntries = 2, maxBytes = 1_000L)
        val k1 = key("<p>1</p>")
        val k2 = key("<p>2</p>")
        val k3 = key("<p>3</p>")
        entryBounded.put(k1, "one")
        entryBounded.put(k2, "two")
        entryBounded.put(k3, "three")
        assertEquals(2, entryBounded.size)
        assertNull(entryBounded.get(k1))
        assertNotNull(entryBounded.get(k2))
        assertNotNull(entryBounded.get(k3))

        val byteBounded = NoteDocumentCache(maxEntries = 4, maxBytes = 100L)
        val k = key("<p>small then huge</p>")
        byteBounded.put(k, "small")
        assertEquals("small", byteBounded.get(k))
        byteBounded.put(k, "z".repeat(60))
        assertNull("an oversized document must remove its stale same-key entry", byteBounded.get(k))
        assertEquals(0, byteBounded.size)
        assertEquals(0L, byteBounded.estimatedBytes)
    }

    @Test
    fun documentCacheClearResetsBudgetAndBumpsGeneration() {
        val cache = NoteDocumentCache(maxEntries = 4, maxBytes = 1_000L)
        val k = key("<p>clear</p>")
        cache.put(k, "payload")
        assertEquals(14L, cache.estimatedBytes)
        val generation = cache.clearGeneration

        cache.clear()

        assertEquals(0, cache.size)
        assertEquals(0L, cache.estimatedBytes)
        assertEquals(generation + 1L, cache.clearGeneration)
        assertNull(cache.get(k))
    }

    @Test
    fun coordinatorInvalidateRejectsInFlightWorkAndClearsCache() {
        val cache = NoteDocumentCache(maxEntries = 4)
        val coordinator = NoteRenderCoordinator(cache)
        val firstKey = key("<p>one</p>")
        val firstStart = coordinator.begin(firstKey) as Loading
        assertTrue(coordinator.commit(firstStart.token, firstKey, "<html>one</html>"))
        assertNotNull(cache.get(firstKey))

        val secondKey = key("<p>two</p>")
        val secondStart = coordinator.begin(secondKey) as Loading
        val beforeInvalidate = coordinator.generation
        coordinator.invalidate()

        assertTrue(coordinator.generation > beforeInvalidate)
        assertNull(coordinator.activeKey)
        assertNull(cache.get(firstKey))
        assertFalse(coordinator.commit(secondStart.token, secondKey, "<html>two</html>"))
        assertNull(cache.get(secondKey))
    }

    @Test
    fun sessionRejectsOldImageResolutionAndRenderTokensAfterIdentityChange() {
        val service = FakeImageService()
        val session = NoteRenderSession()
        val identityA = NoteImageStateIdentity(service, 0L, 0L)
        val identityB = identityA.copy(imageRevision = 1L)
        val renderKey = key("<p>identity</p>")

        val resolutionA = session.beginImageResolution(identityA)
        assertTrue(session.isCurrentImageResolution(resolutionA, identityA))
        val renderA = session.beginRender(identityA, renderKey) as Loading

        val resolutionB = session.beginImageResolution(identityB)

        assertFalse(session.isCurrentImageResolution(resolutionA, identityA))
        assertFalse(session.isCurrentImageResolution(resolutionA, identityB))
        assertTrue(session.isCurrentImageResolution(resolutionB, identityB))
        assertFalse(
            session.commitRender(
                identityA,
                renderA.token,
                renderKey,
                NoteDocumentSnapshot("<html>old</html>", 1)
            )
        )
        assertEquals(0, session.cacheSize)
        assertEquals(0L, session.cacheEstimatedBytes)

        val renderB = session.beginRender(identityB, renderKey) as Loading
        val snapshot = NoteDocumentSnapshot(html = "<html>new</html>", contentHash = 2)
        assertTrue(session.commitRender(identityB, renderB.token, renderKey, snapshot))
        assertEquals(1, session.cacheSize)
        assertEquals(snapshot.estimatedBytes, session.cacheEstimatedBytes)
        assertEquals(
            "<html>new</html>",
            session.currentDocument(
                identityB,
                Ready(renderKey, snapshot.html, snapshot.contentHash),
                renderKey
            )
        )
        assertNull(
            session.currentDocument(
                identityA,
                Ready(renderKey, snapshot.html, snapshot.contentHash),
                renderKey
            )
        )
    }

    @Test
    fun foregroundResumeRefreshesImageIdentityOnlyForKeyedImageNotes() {
        val plainNote = "<p>Plain note without images.</p>"
        val unkeyedDataNote =
            """<p>Note</p><img src="data:image/png;base64,iVBORw0KGgo=">"""
        val keyedImageNote = """<p>Note</p><img data-attachment-key="ABCD1234">"""

        assertEquals(
            "an image-less note must keep its identity on resume",
            0L,
            nextNoteImageRefreshTick(0L, plainNote, hasImageService = true)
        )
        assertEquals(
            "an unkeyed inline data image does not need a foreground refresh",
            0L,
            nextNoteImageRefreshTick(0L, unkeyedDataNote, hasImageService = true)
        )
        assertEquals(
            "without an image service there is nothing to refresh",
            0L,
            nextNoteImageRefreshTick(0L, keyedImageNote, hasImageService = false)
        )
        assertEquals(
            "a keyed image note must refresh on foreground resume",
            1L,
            nextNoteImageRefreshTick(0L, keyedImageNote, hasImageService = true)
        )
        assertEquals(
            "each resume advances the tick only for keyed image notes",
            2L,
            nextNoteImageRefreshTick(1L, keyedImageNote, hasImageService = true)
        )

        val plainIdentity = NoteImageStateIdentity(null, 0L, 0L)
        val resumedIdentity = plainIdentity.copy(
            refreshTick = nextNoteImageRefreshTick(
                plainIdentity.refreshTick,
                plainNote,
                hasImageService = true
            )
        )
        assertEquals(
            "an unchanged refresh tick must keep the image state identity stable",
            plainIdentity,
            resumedIdentity
        )
    }

    @Test
    fun sessionRefreshTickChangeInvalidatesTokensAndCache() {
        val session = NoteRenderSession()
        val identity = NoteImageStateIdentity(null, 0L, 0L)
        val renderKey = key("<p>tick</p>")
        val resolutionToken = session.beginImageResolution(identity)
        val loading = session.beginRender(identity, renderKey) as Loading
        val snapshot = NoteDocumentSnapshot("<html>doc</html>", 3)
        assertTrue(session.commitRender(identity, loading.token, renderKey, snapshot))
        assertEquals(1, session.cacheSize)

        val resumedIdentity = identity.copy(refreshTick = 1L)
        val resumedToken = session.beginImageResolution(resumedIdentity)

        assertFalse(session.isCurrentImageResolution(resolutionToken, identity))
        assertTrue(session.isCurrentImageResolution(resumedToken, resumedIdentity))
        assertEquals(0, session.cacheSize)
        assertFalse(
            session.commitRender(
                identity,
                loading.token,
                renderKey,
                NoteDocumentSnapshot("<html>stale</html>", 4)
            )
        )
    }

    @Test
    fun sessionInvalidateClearsCacheAndInvalidatesImageAndRenderTokens() {
        val service = FakeImageService()
        val session = NoteRenderSession()
        val identity = NoteImageStateIdentity(service, 0L, 0L)
        val renderKey = key("<p>invalidate</p>")
        val resolutionToken = session.beginImageResolution(identity)
        val loading = session.beginRender(identity, renderKey) as Loading
        val snapshot = NoteDocumentSnapshot("<html>doc</html>", 7)
        assertTrue(session.commitRender(identity, loading.token, renderKey, snapshot))
        assertEquals(1, session.cacheSize)

        session.invalidate()

        assertEquals(0, session.cacheSize)
        assertEquals(0L, session.cacheEstimatedBytes)
        assertFalse(session.isCurrentImageResolution(resolutionToken, identity))
        assertFalse(
            session.commitRender(
                identity,
                loading.token,
                renderKey,
                NoteDocumentSnapshot("<html>late</html>", 8)
            )
        )
        assertEquals(0, session.cacheSize)

        val freshStart = session.beginRender(identity, renderKey) as Loading
        assertTrue(session.commitRender(identity, freshStart.token, renderKey, snapshot))
        assertEquals(1, session.cacheSize)
    }

    @Test
    fun imageByteChangeAndDeletionMissOldRenderAndRejectStaleTokens() = runBlocking {
        val service = FakeImageService()
        val html = """<p>pic</p><img alt="diagram" data-attachment-key="KEYA0001">"""
        val oldBytes = pngBytes(1, 1, byteArrayOf(1))
        val newBytes = pngBytes(1, 1, byteArrayOf(2))
        val oldPayload = Base64.getEncoder().encodeToString(oldBytes)
        val newPayload = Base64.getEncoder().encodeToString(newBytes)

        service.result = available("KEYA0001", oldBytes)
        val first = resolveNoteInlineImages(html, service, strings)
        val firstKey = noteRenderKeyFor(
            html,
            false,
            false,
            false,
            null,
            Locale.US,
            strings,
            imageFingerprint = first.fingerprint
        )
        val firstDocument = renderNoteDocument(firstKey, inlineImages = first.results)
        assertTrue(firstDocument.contains("src=\"data:image/png;base64,$oldPayload\""))

        val session = NoteRenderSession()
        val identityA = NoteImageStateIdentity(service, service.noteImageRevision.value, 0L)
        val resolutionA = session.beginImageResolution(identityA)
        assertTrue(session.isCurrentImageResolution(resolutionA, identityA))
        val renderA = session.beginRender(identityA, firstKey) as Loading
        assertTrue(
            session.commitRender(
                identityA,
                renderA.token,
                firstKey,
                NoteDocumentSnapshot(firstDocument, firstDocument.hashCode())
            )
        )

        service.result = available("KEYA0001", newBytes)
        service.invalidateNoteImageState()
        val identityB = NoteImageStateIdentity(service, service.noteImageRevision.value, 0L)
        assertNotEquals(identityA, identityB)
        val resolutionB = session.beginImageResolution(identityB)
        assertFalse(session.isCurrentImageResolution(resolutionA, identityA))
        assertTrue(session.isCurrentImageResolution(resolutionB, identityB))
        assertEquals(0, session.cacheSize)
        assertFalse(
            session.commitRender(
                identityA,
                renderA.token,
                firstKey,
                NoteDocumentSnapshot("<html>late</html>", 1)
            )
        )

        val second = resolveNoteInlineImages(html, service, strings)
        assertNotEquals(
            "changed bytes must change the render fingerprint",
            first.fingerprint,
            second.fingerprint
        )
        val secondKey = noteRenderKeyFor(
            html,
            false,
            false,
            false,
            null,
            Locale.US,
            strings,
            imageFingerprint = second.fingerprint
        )
        assertNotEquals(firstKey, secondKey)
        val secondDocument = renderNoteDocument(secondKey, inlineImages = second.results)
        assertTrue(secondDocument.contains("src=\"data:image/png;base64,$newPayload\""))
        assertFalse(secondDocument.contains(oldPayload))
        val renderB = session.beginRender(identityB, secondKey) as Loading
        assertTrue(
            session.commitRender(
                identityB,
                renderB.token,
                secondKey,
                NoteDocumentSnapshot(secondDocument, secondDocument.hashCode())
            )
        )
        assertEquals(
            secondDocument,
            session.currentDocument(
                identityB,
                Ready(secondKey, secondDocument, secondDocument.hashCode()),
                secondKey
            )
        )

        service.result = NoteImageLocalResult.Unavailable(
            "KEYA0001",
            NoteImageUnavailableReason.DELETED_ATTACHMENT
        )
        service.invalidateNoteImageState()
        val identityC = NoteImageStateIdentity(service, service.noteImageRevision.value, 0L)
        val resolutionC = session.beginImageResolution(identityC)
        assertTrue(session.isCurrentImageResolution(resolutionC, identityC))
        assertEquals(0, session.cacheSize)
        assertFalse(
            session.commitRender(
                identityB,
                renderB.token,
                secondKey,
                NoteDocumentSnapshot(secondDocument, secondDocument.hashCode())
            )
        )

        val third = resolveNoteInlineImages(html, service, strings)
        val thirdKey = noteRenderKeyFor(
            html,
            false,
            false,
            false,
            null,
            Locale.US,
            strings,
            imageFingerprint = third.fingerprint
        )
        assertNotEquals(secondKey, thirdKey)
        val thirdDocument = renderNoteDocument(thirdKey, inlineImages = third.results)
        assertFalse(
            "a deleted attachment must not leave old image bytes in the rendered document",
            thirdDocument.contains("src=\"data:")
        )
        assertFalse(thirdDocument.contains(oldPayload))
        assertFalse(thirdDocument.contains(newPayload))
    }

    @Test
    fun accountSwitchRevisionDropsOldRenderedPayloadAndRendersNewState() = runBlocking {
        val service = FakeImageService()
        val html = """<img alt="pic" data-attachment-key="KEYA0001">"""
        val oldBytes = pngBytes(1, 1, byteArrayOf(3))
        val newBytes = pngBytes(1, 1, byteArrayOf(4))
        val oldPayload = Base64.getEncoder().encodeToString(oldBytes)
        val newPayload = Base64.getEncoder().encodeToString(newBytes)

        service.result = available("KEYA0001", oldBytes)
        val oldResolved = resolveNoteInlineImages(html, service, strings)
        val oldKey = noteRenderKeyFor(
            html,
            false,
            false,
            false,
            null,
            Locale.US,
            strings,
            imageFingerprint = oldResolved.fingerprint
        )
        val oldDocument = renderNoteDocument(oldKey, inlineImages = oldResolved.results)
        assertTrue(oldDocument.contains(oldPayload))

        val session = NoteRenderSession()
        val beforeSwitch = NoteImageStateIdentity(service, service.noteImageRevision.value, 0L)
        val renderBefore = session.beginRender(beforeSwitch, oldKey) as Loading
        assertTrue(
            session.commitRender(
                beforeSwitch,
                renderBefore.token,
                oldKey,
                NoteDocumentSnapshot(oldDocument, oldDocument.hashCode())
            )
        )
        assertEquals(1, session.cacheSize)

        service.result = available("KEYA0001", newBytes)
        service.invalidateNoteImageState()
        val afterSwitch = NoteImageStateIdentity(service, service.noteImageRevision.value, 0L)
        session.beginImageResolution(afterSwitch)

        assertEquals("a switch must drop documents carrying old bytes", 0, session.cacheSize)
        assertEquals(0L, session.cacheEstimatedBytes)
        assertFalse(
            session.commitRender(
                beforeSwitch,
                renderBefore.token,
                oldKey,
                NoteDocumentSnapshot(oldDocument, oldDocument.hashCode())
            )
        )
        assertEquals(0, session.cacheSize)

        val newResolved = resolveNoteInlineImages(html, service, strings)
        val newKey = noteRenderKeyFor(
            html,
            false,
            false,
            false,
            null,
            Locale.US,
            strings,
            imageFingerprint = newResolved.fingerprint
        )
        val newDocument = renderNoteDocument(newKey, inlineImages = newResolved.results)
        assertTrue(newDocument.contains(newPayload))
        assertFalse(newDocument.contains(oldPayload))
    }

    @Test
    fun themeAndLanguageKeysStayDistinctAndInvalidationClearsAllDocuments() {
        val session = NoteRenderSession()
        val identity = NoteImageStateIdentity(null, 0L, 0L)
        val lightKey = noteRenderKeyFor(
            "<p>same</p>",
            false,
            false,
            true,
            null,
            Locale.US,
            strings
        )
        val darkKey = noteRenderKeyFor(
            "<p>same</p>",
            true,
            false,
            true,
            null,
            Locale.US,
            strings
        )
        val englishKey = noteRenderKeyFor(
            "<p>same</p>",
            false,
            false,
            true,
            null,
            Locale.US,
            EnglishTestStrings()
        )
        assertEquals(3, setOf(lightKey, darkKey, englishKey).size)

        for ((renderKey, html) in listOf(
            lightKey to "<html>light</html>",
            darkKey to "<html>dark</html>",
            englishKey to "<html>english</html>"
        )) {
            val loading = session.beginRender(identity, renderKey) as Loading
            assertTrue(
                session.commitRender(
                    identity,
                    loading.token,
                    renderKey,
                    NoteDocumentSnapshot(html, html.hashCode())
                )
            )
        }
        assertEquals(3, session.cacheSize)

        session.invalidate()

        assertEquals(0, session.cacheSize)
        assertEquals(0L, session.cacheEstimatedBytes)
        assertTrue(
            "invalidated documents must be re-rendered, not reused",
            session.beginRender(identity, lightKey) is Loading
        )
    }

    private class FakeImageService : NoteImageLocalService, NoteImageInvalidationSource {
        private val revision = MutableStateFlow(0L)
        override val noteImageRevision: StateFlow<Long> = revision
        var result: NoteImageLocalResult? = null

        override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> =
            keys.associateWith { key ->
                val current = result
                if (current != null && current.attachmentKey == key) {
                    current
                } else {
                    NoteImageLocalResult.Unavailable(
                        key,
                        NoteImageUnavailableReason.MISSING_ATTACHMENT
                    )
                }
            }

        override suspend fun resolveOne(key: String): NoteImageLocalResult =
            resolve(listOf(key))[key] ?: NoteImageLocalResult.Unavailable(
                key,
                NoteImageUnavailableReason.MISSING_ATTACHMENT
            )

        override fun invalidateNoteImageState() {
            revision.update { it + 1L }
        }
    }

    private companion object {
        fun available(key: String, bytes: ByteArray): NoteImageLocalResult.Available =
            NoteImageLocalResult.Available(
                attachmentKey = key,
                source = NoteImageLocalSource.DIRECT_MIRROR,
                mimeType = NoteImageMime.PNG,
                bytes = bytes,
                width = 1,
                height = 1
            )

        fun pngBytes(width: Int, height: Int, suffix: ByteArray = ByteArray(0)): ByteArray {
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
            return header + suffix
        }
    }
}
