package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * Green-phase behaviour tests for the note render session/coordinator degradation contracts
 * (P15 v4 §6.2.2, 15 rows): degraded commits are accepted for the current token but never cached,
 * K1 -> K2 materialization returns Ready and caches only K2, and every stale identity/token/key/
 * clear-generation path is rejected.
 */
class NoteRenderDegradationSessionTest {

    private val strings = ResourceFileAppStrings()

    private fun defaultIdentity(): NoteImageStateIdentity =
        NoteImageStateIdentity(imageService = FakeImageService, imageRevision = 0L, refreshTick = 0L)

    private fun key(
        rawHtml: String = "<p>Hello</p>",
        fingerprint: String = "FP1"
    ): NoteRenderKey = noteRenderKeyFor(
        rawHtml = rawHtml,
        isDarkTheme = false,
        isCompactPreview = true,
        usePaperBackground = false,
        systemLocale = Locale.US,
        strings = strings,
        imageFingerprint = fingerprint
    )

    private fun snapshot(html: String = "<html>doc</html>", hash: Int = 123): NoteDocumentSnapshot =
        NoteDocumentSnapshot(html = html, contentHash = hash)

    @Test
    fun degradedCommitIsAcceptedForCurrentTokenButNeverCached() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val identity = defaultIdentity()
        val k1 = key(fingerprint = "FP1")
        val snap = snapshot()
        val loading = session.beginRender(identity, k1) as Loading

        assertTrue(
            session.commitRender(
                identity,
                loading.token,
                k1,
                snap,
                degradation = NoteRenderDegradation.IMAGES_DROPPED
            )
        )
        assertEquals(0, session.cacheSize)
        assertEquals(0L, session.cacheEstimatedBytes)
        assertNull(cache.get(k1))
        assertTrue(session.isCurrentRender(identity, loading.token, k1))

        val next = session.beginRender(identity, k1)
        assertTrue("a degraded commit must never turn the next begin into Ready", next is Loading)
        next as Loading
        assertNotEquals(loading.token, next.token)
        assertFalse(session.isCurrentRender(identity, loading.token, k1))
    }

    @Test
    fun degradedCommitOnStaleTokenIsRejected() {
        val session = NoteRenderSession()
        val identity = defaultIdentity()
        val k1 = key(fingerprint = "FP1")
        val first = session.beginRender(identity, k1) as Loading
        val second = session.beginRender(identity, k1) as Loading

        assertFalse(
            session.commitRender(
                identity,
                first.token,
                k1,
                snapshot(),
                degradation = NoteRenderDegradation.IMAGES_DROPPED
            )
        )
        assertEquals(0, session.cacheSize)
        assertTrue(session.isCurrentRender(identity, second.token, k1))
    }

    @Test
    fun degradedCommitOnStaleKeyIsRejected() {
        val session = NoteRenderSession()
        val identity = defaultIdentity()
        val k1 = key(rawHtml = "<p>First</p>", fingerprint = "FP1")
        val k2 = key(rawHtml = "<p>Second</p>", fingerprint = "FP2")
        val first = session.beginRender(identity, k1) as Loading
        val second = session.beginRender(identity, k2) as Loading

        assertFalse(
            session.commitRender(
                identity,
                second.token,
                k1,
                snapshot(),
                degradation = NoteRenderDegradation.IMAGES_DROPPED
            )
        )
        assertFalse(
            session.commitRender(
                identity,
                first.token,
                k1,
                snapshot(),
                degradation = NoteRenderDegradation.IMAGES_DROPPED
            )
        )
        assertEquals(0, session.cacheSize)
    }

    @Test
    fun degradedCommitAfterCacheClearIsRejected() {
        val cache = NoteDocumentCache()
        val coordinator = NoteRenderCoordinator(cache)
        val k1 = key(fingerprint = "FP1")
        val loading = coordinator.begin(k1) as Loading
        cache.clear()

        assertFalse(
            coordinator.commit(
                loading.token,
                k1,
                "<html>doc</html>",
                123,
                NoteRenderDegradation.IMAGES_DROPPED
            )
        )
        assertFalse(coordinator.commit(loading.token, k1, "<html>doc</html>", 123))
        assertEquals(0, cache.size)
    }

    @Test
    fun degradedCommitAfterIdentityChangeIsRejected() {
        val session = NoteRenderSession()
        val identityA = defaultIdentity()
        val identityB = identityA.copy(imageRevision = 1L)
        val k1 = key(fingerprint = "FP1")
        val loading = session.beginRender(identityA, k1) as Loading
        session.beginImageResolution(identityB)

        assertFalse(
            session.commitRender(
                identityA,
                loading.token,
                k1,
                snapshot(),
                degradation = NoteRenderDegradation.IMAGES_DROPPED
            )
        )
        assertFalse(session.isCurrentRender(identityA, loading.token, k1))
        assertFalse(session.isCurrentRender(identityB, loading.token, k1))
        assertEquals(0, session.cacheSize)
    }

    @Test
    fun degradedCommitAfterInvalidateIsRejected() {
        val session = NoteRenderSession()
        val identity = defaultIdentity()
        val k1 = key(fingerprint = "FP1")
        val loading = session.beginRender(identity, k1) as Loading
        session.invalidate()

        assertFalse(
            session.commitRender(
                identity,
                loading.token,
                k1,
                snapshot(),
                degradation = NoteRenderDegradation.IMAGES_DROPPED
            )
        )
        assertFalse(session.isCurrentRender(identity, loading.token, k1))
        assertEquals(0, session.cacheSize)
    }

    @Test
    fun isCurrentRenderGatesPlainTextPublishing() {
        val session = NoteRenderSession()
        val identityA = defaultIdentity()
        val identityB = identityA.copy(imageRevision = 1L)
        val k1 = key(fingerprint = "FP1")

        val first = session.beginRender(identityA, k1) as Loading
        assertTrue(session.isCurrentRender(identityA, first.token, k1))

        val second = session.beginRender(identityA, k1) as Loading
        assertFalse(session.isCurrentRender(identityA, first.token, k1))
        assertTrue(session.isCurrentRender(identityA, second.token, k1))

        session.beginImageResolution(identityB)
        assertFalse(session.isCurrentRender(identityA, second.token, k1))
        assertFalse(session.isCurrentRender(identityB, second.token, k1))
        val freshB = session.beginRender(identityB, k1) as Loading
        assertTrue(session.isCurrentRender(identityB, freshB.token, k1))

        val invalidated = NoteRenderSession()
        val identity = defaultIdentity()
        val loading = invalidated.beginRender(identity, k1) as Loading
        assertTrue(invalidated.isCurrentRender(identity, loading.token, k1))
        invalidated.invalidate()
        assertFalse(invalidated.isCurrentRender(identity, loading.token, k1))
    }

    @Test
    fun normalCommitStillCachesAndServesReady() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val identity = defaultIdentity()
        val k1 = key(fingerprint = "FP1")
        val snap = snapshot()
        val loading = session.beginRender(identity, k1) as Loading

        assertTrue(session.commitRender(identity, loading.token, k1, snap))
        assertEquals(1, session.cacheSize)
        assertEquals(snap.estimatedBytes, session.cacheEstimatedBytes)

        val hit = session.beginRender(identity, k1)
        assertTrue(hit is Ready)
        hit as Ready
        assertEquals(k1, hit.key)
        assertEquals(snap.html, hit.html)
        assertEquals(snap.contentHash, hit.contentHash)
    }

    @Test
    fun degradedCommitLeavesUnrelatedCacheEntriesUntouched() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val identity = defaultIdentity()
        val keyOther = key(rawHtml = "<p>Other</p>", fingerprint = "FP2")
        val keyK = key(rawHtml = "<p>Third</p>", fingerprint = "FP3")

        val otherLoading = session.beginRender(identity, keyOther) as Loading
        val otherSnap = snapshot(html = "<html>other</html>", hash = 11)
        assertTrue(session.commitRender(identity, otherLoading.token, keyOther, otherSnap))
        assertEquals(1, session.cacheSize)

        val kLoading = session.beginRender(identity, keyK) as Loading
        val kSnap = snapshot(html = "<html>k</html>", hash = 12)
        assertTrue(
            session.commitRender(
                identity,
                kLoading.token,
                keyK,
                kSnap,
                degradation = NoteRenderDegradation.IMAGES_DROPPED
            )
        )
        assertEquals(1, session.cacheSize)
        assertEquals(otherSnap.html, cache.get(keyOther))
        assertNull(cache.get(keyK))
    }

    @Test
    fun degradedDocumentIsNotServedByNextBeginRender() {
        val session = NoteRenderSession()
        val identity = defaultIdentity()
        val k1 = key(fingerprint = "FP1")
        val snap = snapshot()
        val loading = session.beginRender(identity, k1) as Loading
        assertTrue(
            session.commitRender(
                identity,
                loading.token,
                k1,
                snap,
                degradation = NoteRenderDegradation.IMAGES_DROPPED
            )
        )

        val next = session.beginRender(identity, k1)
        assertTrue("a degraded commit must not be served by beginRender", next is Loading)
        val ready = Ready(k1, snap.html, snap.contentHash)
        assertEquals(snap.html, session.currentDocument(identity, ready, k1))
    }

    @Test
    fun acceptImageFreeSnapshotCachesK2OnlyAndReturnsReady() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val identity = defaultIdentity()
        val k1 = key(fingerprint = "FP1")
        val k2 = k1.copy(imageFingerprint = "")
        val snap = snapshot()
        val loading = session.beginRender(identity, k1) as Loading

        val ready = session.acceptImageFreeSnapshot(identity, loading.token, k1, snap)

        assertNotNull("expected Ready(K2), got null", ready)
        val readyK2 = ready!!
        assertEquals(k2, readyK2.key)
        assertEquals("", readyK2.key.imageFingerprint)
        assertEquals(snap.html, readyK2.html)
        assertEquals(snap.contentHash, readyK2.contentHash)
        assertEquals(1, session.cacheSize)
        assertEquals(snap.estimatedBytes, session.cacheEstimatedBytes)
        assertNull(cache.get(k1))
        assertEquals(snap.html, cache.get(k2))

        val hit = session.beginRender(identity, k2)
        assertTrue("K2 must be served from the cache as Ready", hit is Ready)
        hit as Ready
        assertEquals(snap.html, hit.html)
        assertEquals(snap.contentHash, hit.contentHash)

        val k1Again = session.beginRender(identity, k1)
        assertTrue("K1 must never be cached", k1Again is Loading)
    }

    @Test
    fun acceptImageFreeSnapshotRejectsStaleTokenIdentityKeyOrClearedCache() {
        val snap = snapshot()

        // Stale token.
        run {
            val cache = NoteDocumentCache()
            val session = NoteRenderSession(cache)
            val identity = defaultIdentity()
            val k1 = key(fingerprint = "FP1")
            val k2 = k1.copy(imageFingerprint = "")
            val first = session.beginRender(identity, k1) as Loading
            session.beginRender(identity, k1)
            assertNull(session.acceptImageFreeSnapshot(identity, first.token, k1, snap))
            assertEquals(0, session.cacheSize)
            assertNull(cache.get(k2))
            assertTrue(session.beginRender(identity, k2) is Loading)
        }

        // Identity change.
        run {
            val cache = NoteDocumentCache()
            val session = NoteRenderSession(cache)
            val identityA = defaultIdentity()
            val identityB = identityA.copy(imageRevision = 1L)
            val k1 = key(fingerprint = "FP1")
            val k2 = k1.copy(imageFingerprint = "")
            val loading = session.beginRender(identityA, k1) as Loading
            session.beginImageResolution(identityB)
            assertNull(session.acceptImageFreeSnapshot(identityA, loading.token, k1, snap))
            assertEquals(0, session.cacheSize)
            assertNull(cache.get(k2))
            assertTrue(session.beginRender(identityB, k2) is Loading)
        }

        // Key mismatch.
        run {
            val cache = NoteDocumentCache()
            val session = NoteRenderSession(cache)
            val identity = defaultIdentity()
            val k1 = key(rawHtml = "<p>First</p>", fingerprint = "FP1")
            val k2 = k1.copy(imageFingerprint = "")
            val kOther = key(rawHtml = "<p>Other</p>", fingerprint = "FP2")
            val loading = session.beginRender(identity, k1) as Loading
            assertNull(session.acceptImageFreeSnapshot(identity, loading.token, kOther, snap))
            assertEquals(0, session.cacheSize)
            assertNull(cache.get(k2))
            assertTrue(session.beginRender(identity, k2) is Loading)
        }

        // Invalidate.
        run {
            val cache = NoteDocumentCache()
            val session = NoteRenderSession(cache)
            val identity = defaultIdentity()
            val k1 = key(fingerprint = "FP1")
            val k2 = k1.copy(imageFingerprint = "")
            val loading = session.beginRender(identity, k1) as Loading
            session.invalidate()
            assertNull(session.acceptImageFreeSnapshot(identity, loading.token, k1, snap))
            assertEquals(0, session.cacheSize)
            assertNull(cache.get(k2))
            assertTrue(session.beginRender(identity, k2) is Loading)
        }

        // Cleared cache bumps clearGeneration.
        run {
            val cache = NoteDocumentCache()
            val session = NoteRenderSession(cache)
            val identity = defaultIdentity()
            val k1 = key(fingerprint = "FP1")
            val k2 = k1.copy(imageFingerprint = "")
            val loading = session.beginRender(identity, k1) as Loading
            cache.clear()
            assertNull(session.acceptImageFreeSnapshot(identity, loading.token, k1, snap))
            assertEquals(0, session.cacheSize)
            assertNull(cache.get(k2))
            assertTrue(session.beginRender(identity, k2) is Loading)
        }
    }

    @Test
    fun acceptImageFreeSnapshotWithAlreadyImageFreeKeyIsIdentitySafe() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val identity = defaultIdentity()
        val keyNoFp = key(fingerprint = "")
        val snap = snapshot()
        val loading = session.beginRender(identity, keyNoFp) as Loading

        val ready = session.acceptImageFreeSnapshot(identity, loading.token, keyNoFp, snap)

        assertNotNull("expected Ready for the already image-free key, got null", ready)
        val readyK2 = ready!!
        assertEquals(keyNoFp, readyK2.key)
        assertEquals("", readyK2.key.imageFingerprint)
        assertEquals(snap.html, readyK2.html)
        assertEquals(snap.contentHash, readyK2.contentHash)
        assertEquals(1, session.cacheSize)

        val hit = session.beginRender(identity, keyNoFp)
        assertTrue(hit is Ready)
        hit as Ready
        assertEquals(snap.html, hit.html)
        assertEquals(snap.contentHash, hit.contentHash)
    }

    @Test
    fun acceptImageFreeSnapshotOverBudgetK2StillReturnsReadyWithoutCaching() {
        val cache = NoteDocumentCache(maxBytes = 1024)
        val session = NoteRenderSession(cache)
        val identity = defaultIdentity()
        val k1 = key(fingerprint = "FP1")
        val k2 = k1.copy(imageFingerprint = "")
        val snap = NoteDocumentSnapshot(
            html = "<html>" + "x".repeat(600) + "</html>",
            contentHash = 1
        )
        assertTrue("fixture snapshot must exceed the 1 KiB cache budget", snap.estimatedBytes > 1024L)
        val loading = session.beginRender(identity, k1) as Loading

        val ready = session.acceptImageFreeSnapshot(identity, loading.token, k1, snap)

        assertNotNull("an over-budget K2 must still be returned as Ready", ready)
        val readyK2 = ready!!
        assertEquals(k2, readyK2.key)
        assertEquals(snap.html, readyK2.html)
        assertEquals(0, session.cacheSize)
        assertEquals(0L, session.cacheEstimatedBytes)
        val next = session.beginRender(identity, k2)
        assertTrue("an over-budget K2 must be handed back once instead of forcing a third render", next is Ready)
        next as Ready
        assertEquals(snap.html, next.html)
        assertEquals(snap.contentHash, next.contentHash)
        assertEquals(0, session.cacheSize)
        assertEquals(0L, session.cacheEstimatedBytes)
        assertTrue(session.beginRender(identity, key(fingerprint = "FP2")) is Loading)
    }

    @Test
    fun overBudgetK2HandoffDoesNotSurviveInvalidateOrIdentityChange() {
        val snapshot = NoteDocumentSnapshot(
            html = "<html>" + "x".repeat(600) + "</html>",
            contentHash = 1
        )
        val k1 = key(fingerprint = "FP1")
        val k2 = k1.copy(imageFingerprint = "")

        val invalidated = NoteRenderSession(NoteDocumentCache(maxBytes = 1024))
        val identity = defaultIdentity()
        val loading = invalidated.beginRender(identity, k1) as Loading
        assertNotNull(invalidated.acceptImageFreeSnapshot(identity, loading.token, k1, snapshot))
        invalidated.invalidate()
        assertTrue("invalidate must drop the non-cached handoff", invalidated.beginRender(identity, k2) is Loading)

        val switched = NoteRenderSession(NoteDocumentCache(maxBytes = 1024))
        val loading2 = switched.beginRender(identity, k1) as Loading
        assertNotNull(switched.acceptImageFreeSnapshot(identity, loading2.token, k1, snapshot))
        val otherIdentity = identity.copy(imageRevision = 1L)
        assertTrue(
            "an identity change must drop the non-cached handoff",
            switched.beginRender(otherIdentity, k2) is Loading
        )
    }

    @Test
    fun levelOneDegradedFlowRendersExactlyTwiceAndNeverCachesK1() {
        val cache = NoteDocumentCache()
        val session = NoteRenderSession(cache)
        val identity = defaultIdentity()
        val k1 = key(fingerprint = "FP1")
        val k2 = k1.copy(imageFingerprint = "")
        val images = mapOf("KEYA0001" to available("KEYA0001", pngBytes(2, 2)))
        val snap = NoteDocumentSnapshot("<html>img-free</html>", 7)
        val calls = mutableListOf<Map<String, NoteImageLocalResult>>()
        val stages = NoteRenderStages(
            renderHtml = { keyArg, renderedImages, _ ->
                assertEquals(k1, keyArg)
                calls += renderedImages
                if (renderedImages.isNotEmpty()) throw OutOfMemoryError("SENTINEL_FLOW_OOM")
                snap.html
            },
            onOutOfMemory = {}
        )
        val start = session.beginRender(identity, k1) as Loading

        val result = runBlocking {
            renderNoteDocumentWithFallback(key = k1, inlineImages = images, stages = stages)
        }
        assertTrue(result is NoteDisplayRenderResult.Document)
        assertEquals(NoteRenderDegradation.IMAGES_DROPPED, (result as NoteDisplayRenderResult.Document).degradation)
        assertEquals(2, calls.size)
        assertTrue(calls[0].isNotEmpty())
        assertTrue(calls[1].isEmpty())

        val publication = routeNoteRenderResult(result, session, identity, start.token, k1, NoteRenderUiState())
        assertTrue("expected Apply, got $publication", publication is NoteRenderPublication.Apply)
        val apply = publication as NoteRenderPublication.Apply
        assertTrue(apply.clearResolvedInlineImages)
        assertEquals(1, apply.next.renderEpoch)
        assertEquals(k2, apply.next.lastReadyDocument?.key)
        assertEquals(snap.html, apply.next.lastDisplayedDocument?.html)
        assertEquals(2, calls.size)

        val recombined = session.beginRender(identity, k2)
        assertTrue("K2 must hit the cache after routing", recombined is Ready)
        assertEquals("no third render may happen", 2, calls.size)
        assertEquals(1, session.cacheSize)
        assertNull(cache.get(k1))

        val k1Again = session.beginRender(identity, k1)
        assertTrue("K1 must remain uncached", k1Again is Loading)
    }

    private fun available(key: String, bytes: ByteArray): NoteImageLocalResult.Available =
        NoteImageLocalResult.Available(
            attachmentKey = key,
            source = NoteImageLocalSource.DIRECT_MIRROR,
            mimeType = NoteImageMime.PNG,
            bytes = bytes,
            width = 2,
            height = 2
        )

    private fun pngBytes(width: Int, height: Int): ByteArray {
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

    private object FakeImageService : NoteImageLocalService {
        override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> =
            emptyMap()

        override suspend fun resolveOne(key: String): NoteImageLocalResult =
            error("resolveOne must not be used")
    }
}
