package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64
import java.util.Locale

/**
 * JVM behaviour tests for the inline-image resolution side of the note render pipeline:
 * key extraction, service-call bounds, normalization, render fingerprinting, render-key cache
 * invalidation and end-to-end document output. The fakes record every call so "only surviving
 * keys are requested, once, and local-only" is asserted as observable behaviour.
 */
class NoteInlineImagePipelineTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun inlineLimitsDefaultsMatchTheLocalResolverBounds() {
        val limits = NoteImageInlineLimits()
        assertEquals(5L * 1024L * 1024L, limits.maxBytesPerImage)
        assertEquals(20L * 1024L * 1024L, limits.maxTotalBytes)
        assertEquals(16_000_000L, limits.maxPixelsPerImage)
        assertEquals(16_000_000L, limits.maxTotalPixels)
        assertEquals(32, limits.maxImages)
    }

    @Test
    fun resolveReturnsEmptyWithoutServiceCallsWhenUnavailableOrNotNeeded(): Unit = runBlocking {
        val keyedHtml = """<img data-attachment-key="ABCD1234" alt="x">"""
        val fake = FakeImageService()

        assertEquals(NoteResolvedInlineImages.EMPTY, resolveNoteInlineImages(keyedHtml, null, strings))
        assertEquals(NoteResolvedInlineImages.EMPTY, resolveNoteInlineImages("", fake, strings))
        assertEquals(
            NoteResolvedInlineImages.EMPTY,
            resolveNoteInlineImages("<p>plain note</p>", fake, strings)
        )
        assertEquals(
            NoteResolvedInlineImages.EMPTY,
            resolveNoteInlineImages("""<p>data-attachment-key="ABCD1234"</p>""", fake, strings)
        )
        assertEquals(
            NoteResolvedInlineImages.EMPTY,
            resolveNoteInlineImages(
                """<p>before</p><script><img data-attachment-key="ABCD1234"></script>""",
                fake,
                strings
            )
        )
        val oversized = keyedHtml + "a".repeat(MAX_NOTE_HTML_SANITIZE_CHARS)
        assertTrue(oversized.length > MAX_NOTE_HTML_SANITIZE_CHARS)
        assertEquals(NoteResolvedInlineImages.EMPTY, resolveNoteInlineImages(oversized, fake, strings))

        assertTrue("no local service call is allowed for skipped notes", fake.calls.isEmpty())
        assertEquals(0, fake.resolveOneCalls)
    }

    @Test
    fun resolveRequestsOnlySurvivingValidKeysOnceInDocumentOrder(): Unit = runBlocking {
        val longKey = "C".repeat(65)
        val html = """
            <p>intro</p>
            <img alt="a" data-attachment-key="KEYA0001">
            <!-- <img data-attachment-key="COMMENT1"> -->
            <script><img data-attachment-key="SCRIPT01"></script>
            <img data-attachment-key="bad-key" src="data:image/png;base64,AA">
            <img data-attachment-key="KEYB0002">
            <img data-attachment-key="KEYA0001">
            <img data-attachment-key="$longKey">
        """.trimIndent()
        assertEquals(listOf("KEYA0001", "KEYB0002"), noteImageAttachmentKeys(html, strings))
        val png = pngBytes(1, 1)
        val fake = FakeImageService { keys ->
            // Return the map in reverse order to prove normalization keeps document order.
            keys.reversed().associateWith { key ->
                NoteImageLocalResult.Available(
                    attachmentKey = key,
                    source = NoteImageLocalSource.DIRECT_MIRROR,
                    mimeType = NoteImageMime.PNG,
                    bytes = png,
                    width = 1,
                    height = 1
                )
            }
        }

        val resolved = resolveNoteInlineImages(html, fake, strings)

        assertEquals(listOf(listOf("KEYA0001", "KEYB0002")), fake.calls)
        assertEquals(0, fake.resolveOneCalls)
        assertEquals(listOf("KEYA0001", "KEYB0002"), resolved.results.keys.toList())
        assertTrue(resolved.results.getValue("KEYA0001") is NoteImageLocalResult.Available)
        assertTrue(resolved.results.getValue("KEYB0002") is NoteImageLocalResult.Available)
        assertFalse(resolved.fingerprint.isEmpty())
        assertEquals(noteImageRenderFingerprint(resolved.results), resolved.fingerprint)
    }

    @Test
    fun resolveNormalizesMissingMismatchedAndUnavailableEntries(): Unit = runBlocking {
        val png = pngBytes(1, 1)
        val html = """
            <img data-attachment-key="GOODKEY1">
            <img data-attachment-key="OTHERKEY">
            <img data-attachment-key="MISSKEY1">
            <img data-attachment-key="LOCALKEY">
            <img data-attachment-key="MISMKEY1">
        """.trimIndent()
        val fake = FakeImageService {
            mapOf(
                "GOODKEY1" to NoteImageLocalResult.Available(
                    "GOODKEY1", NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.PNG, png, 1, 1
                ),
                "OTHERKEY" to NoteImageLocalResult.Available(
                    "WRONGKEY", NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.PNG, png, 1, 1
                ),
                "LOCALKEY" to NoteImageLocalResult.Unavailable(
                    "LOCALKEY", NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND
                ),
                "MISMKEY1" to NoteImageLocalResult.Unavailable(
                    "OTHERKEY", NoteImageUnavailableReason.INVALID_IMAGE_DATA
                ),
                "EXTRAKEY" to NoteImageLocalResult.Unavailable(
                    "EXTRAKEY", NoteImageUnavailableReason.IMAGE_TOO_LARGE
                )
            )
        }

        val resolved = resolveNoteInlineImages(html, fake, strings)

        assertEquals(
            listOf("GOODKEY1", "OTHERKEY", "MISSKEY1", "LOCALKEY", "MISMKEY1"),
            resolved.results.keys.toList()
        )
        assertTrue(resolved.results.getValue("GOODKEY1") is NoteImageLocalResult.Available)
        assertUnavailable("OTHERKEY", resolved.results.getValue("OTHERKEY"), NoteImageUnavailableReason.MISSING_ATTACHMENT)
        assertUnavailable("MISSKEY1", resolved.results.getValue("MISSKEY1"), NoteImageUnavailableReason.MISSING_ATTACHMENT)
        assertUnavailable("LOCALKEY", resolved.results.getValue("LOCALKEY"), NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND)
        assertUnavailable("MISMKEY1", resolved.results.getValue("MISMKEY1"), NoteImageUnavailableReason.MISSING_ATTACHMENT)
    }

    @Test
    fun resolveSwallowsServiceFailureButPropagatesCancellation(): Unit = runBlocking {
        val html = """<img data-attachment-key="ABCD1234">"""
        val failing = FakeImageService(failure = IllegalStateException("/data/user/0/secret.png"))

        val failed = resolveNoteInlineImages(html, failing, strings)
        assertEquals(NoteResolvedInlineImages.EMPTY, failed)
        assertEquals("", failed.fingerprint)
        assertTrue(failed.results.isEmpty())

        val cancelling = FakeImageService(failure = CancellationException("cancelled"))
        try {
            resolveNoteInlineImages(html, cancelling, strings)
            fail("CancellationException must propagate to the caller")
        } catch (cancellation: CancellationException) {
            assertEquals("cancelled", cancellation.message)
        }
    }

    @Test
    fun resolveTruncatesRequestedKeysToMaxImages(): Unit = runBlocking {
        val html = """
            <img data-attachment-key="KEYA0001">
            <img data-attachment-key="KEYB0002">
            <img data-attachment-key="KEYC0003">
        """.trimIndent()
        val png = pngBytes(1, 1)
        val fake = FakeImageService { keys ->
            keys.associateWith { key ->
                NoteImageLocalResult.Available(
                    key, NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.PNG, png, 1, 1
                )
            }
        }

        val resolved = resolveNoteInlineImages(
            rawHtml = html,
            imageService = fake,
            strings = strings,
            limits = NoteImageInlineLimits(maxImages = 2)
        )
        assertEquals(listOf(listOf("KEYA0001", "KEYB0002")), fake.calls)
        assertEquals(listOf("KEYA0001", "KEYB0002"), resolved.results.keys.toList())

        val zeroFake = FakeImageService()
        val zero = resolveNoteInlineImages(
            rawHtml = html,
            imageService = zeroFake,
            strings = strings,
            limits = NoteImageInlineLimits(maxImages = 0)
        )
        assertTrue(zeroFake.calls.isEmpty())
        assertEquals(NoteResolvedInlineImages.EMPTY, zero)
    }

    @Test
    fun fingerprintIsOrderIndependentAndTracksImageStateChanges() {
        val bytes = pngBytes(1, 1)
        val availableA = available("KEYA", bytes, NoteImageMime.PNG, 1, 1)
        val unavailableB = NoteImageLocalResult.Unavailable(
            "KEYB", NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND
        )
        val base = noteImageRenderFingerprint(mapOf("KEYA" to availableA, "KEYB" to unavailableB))
        assertTrue("SHA-256 hex fingerprint expected", Regex("""^[0-9a-f]{64}$""").matches(base))
        assertEquals(
            "map insertion order must not change the fingerprint",
            base,
            noteImageRenderFingerprint(mapOf("KEYB" to unavailableB, "KEYA" to availableA))
        )
        assertEquals("", noteImageRenderFingerprint(emptyMap()))

        val changedBytes = pngBytes(1, 1).also { it[it.lastIndex] = 7 }
        assertNotEquals(base, noteImageRenderFingerprint(mapOf("KEYA" to available("KEYA", changedBytes, NoteImageMime.PNG, 1, 1), "KEYB" to unavailableB)))
        assertNotEquals(base, noteImageRenderFingerprint(mapOf("KEYA" to available("KEYA", bytes, NoteImageMime.JPEG, 1, 1), "KEYB" to unavailableB)))
        assertNotEquals(base, noteImageRenderFingerprint(mapOf("KEYA" to available("KEYA", bytes, NoteImageMime.PNG, 2, 1), "KEYB" to unavailableB)))
        assertNotEquals(base, noteImageRenderFingerprint(mapOf("KEYA" to available("KEYA", bytes, NoteImageMime.PNG, 1, 2), "KEYB" to unavailableB)))
        assertNotEquals(
            base,
            noteImageRenderFingerprint(
                mapOf(
                    "KEYA" to NoteImageLocalResult.Unavailable("KEYA", NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND),
                    "KEYB" to unavailableB
                )
            )
        )
        assertNotEquals(
            base,
            noteImageRenderFingerprint(
                mapOf(
                    "KEYA" to availableA,
                    "KEYB" to NoteImageLocalResult.Unavailable("KEYB", NoteImageUnavailableReason.SAF_UNAVAILABLE)
                )
            )
        )
        assertNotEquals(
            base,
            noteImageRenderFingerprint(mapOf("KEYA" to availableA, "KEYB" to unavailableB, "KEYC" to availableA))
        )
    }

    @Test
    fun renderKeyIncludesImageFingerprintAndInvalidatesCoordinatorCache() {
        fun key(fingerprint: String) = noteRenderKeyFor(
            rawHtml = """<p>Hello</p><img data-attachment-key="KEYA">""",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            systemLocale = Locale.US,
            strings = strings,
            imageFingerprint = fingerprint
        )

        val defaultKey = noteRenderKeyFor(
            rawHtml = """<p>Hello</p><img data-attachment-key="KEYA">""",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            systemLocale = Locale.US,
            strings = strings
        )
        assertEquals("", defaultKey.imageFingerprint)
        val firstKey = key("fingerprint-one")
        val secondKey = key("fingerprint-two")
        assertEquals(firstKey, key("fingerprint-one"))
        assertNotEquals(defaultKey, firstKey)
        assertNotEquals(firstKey, secondKey)

        val cache = NoteDocumentCache(maxEntries = 4)
        val coordinator = NoteRenderCoordinator(cache)
        val inlineImages = mapOf("KEYA" to available("KEYA", pngBytes(1, 1)))
        val startFirst = coordinator.begin(firstKey)
        assertTrue(startFirst is Loading)
        val firstToken = (startFirst as Loading).token
        val renderedFirst = renderNoteDocument(firstKey, inlineImages = inlineImages)
        assertTrue(renderedFirst.contains("data:image/png;base64,"))
        assertTrue(coordinator.commit(firstToken, firstKey, renderedFirst))

        val startSecond = coordinator.begin(secondKey)
        assertTrue("a changed image fingerprint must miss the cached document", startSecond is Loading)
        assertFalse(coordinator.commit(firstToken, firstKey, "stale"))
        val renderedSecond = renderNoteDocument(secondKey)
        assertTrue(coordinator.commit((startSecond as Loading).token, secondKey, renderedSecond))
        assertEquals(renderedFirst, cache.get(firstKey))
        assertEquals(renderedSecond, cache.get(secondKey))

        val cachedHit = coordinator.begin(firstKey)
        assertTrue(cachedHit is Ready)
        assertEquals(renderedFirst, (cachedHit as Ready).html)
    }

    @Test
    fun renderNoteDocumentInlinesValidatedImagesAndOmitsUnavailable() {
        val bytes = pngBytes(2, 2)
        val rawHtml = """
            <p>中文正文内容。</p>
            <img alt="good" width="10" height="20" data-attachment-key="GOODKEY1">
            <img alt="miss" data-attachment-key="MISSKEY1">
        """.trimIndent()
        val inlineImages = mapOf(
            "GOODKEY1" to available("GOODKEY1", bytes, NoteImageMime.PNG, 2, 2),
            "MISSKEY1" to NoteImageLocalResult.Unavailable(
                "MISSKEY1", NoteImageUnavailableReason.MISSING_ATTACHMENT
            )
        )
        val key = noteRenderKeyFor(
            rawHtml = rawHtml,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            systemLocale = Locale.US,
            strings = strings,
            imageFingerprint = noteImageRenderFingerprint(inlineImages)
        )

        val document = renderNoteDocument(key, inlineImages = inlineImages)

        val payload = Base64.getEncoder().encodeToString(bytes)
        assertEquals(1, Regex("""src=""").findAll(document).count())
        assertTrue(document.contains("src=\"data:image/png;base64,$payload\""))
        assertTrue(document.contains("alt=\"good\""))
        assertTrue(document.contains("width=\"10\""))
        assertTrue(document.contains("height=\"20\""))
        assertTrue(document.contains("data-attachment-key=\"GOODKEY1\""))
        val missingTag = Regex("""<img[^>]*data-attachment-key="MISSKEY1"[^>]*>""").find(document)?.value
        assertTrue("the unavailable image tag must remain: $document", missingTag != null)
        assertTrue(missingTag!!.contains("alt=\"miss\""))
        assertFalse("an unavailable image must have no src: $missingTag", missingTag.contains("src="))
        assertTrue(document.contains("<html lang=\"zh-CN\">"))
        assertTrue(document.contains(EXPECTED_CSP_META))
        assertFalse(document.contains("data:image/svg", ignoreCase = true))
        assertFalse(document.contains("img-src https", ignoreCase = true))

        val withoutInline = renderNoteDocument(key)
        assertFalse("no image is injected without local results", withoutInline.contains("src="))
    }

    @Test
    fun serviceFailureFallbackShowsPlaceholderWithoutLeakingErrorText(): Unit = runBlocking {
        val rawHtml = """
            <p>中文正文内容。</p>
            <img alt="secret figure" width="12" height="34" data-attachment-key="SECRET01">
        """.trimIndent()
        val secretPath = "/data/user/0/secret/account.png"
        val failing = FakeImageService(
            failure = IllegalStateException("$secretPath failed for account user@example.com")
        )

        val resolved = resolveNoteInlineImages(rawHtml, failing, strings)
        assertEquals(NoteResolvedInlineImages.EMPTY, resolved)
        assertTrue("a failed resolution must carry no image results", resolved.results.isEmpty())

        val key = noteRenderKeyFor(
            rawHtml = rawHtml,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            systemLocale = Locale.US,
            strings = strings,
            imageFingerprint = resolved.fingerprint
        )
        val document = renderNoteDocument(key, inlineImages = resolved.results)
        val label = strings.stringByName()["reader_note_inline_image_unavailable_placeholder"]
        assertNotNull("the unavailable placeholder copy must exist", label)

        assertTrue(
            "the failed image must render a fallback wrapper: $document",
            document.contains("class=\"zoterood-note-image-fallback\"")
        )
        assertTrue("the fallback must show the Chinese unavailable copy: $document", document.contains(label!!))
        assertTrue(document.contains("alt=\"secret figure\""))
        assertTrue(document.contains("width=\"12\""))
        assertTrue(document.contains("height=\"34\""))
        assertTrue(document.contains("data-attachment-key=\"SECRET01\""))
        assertFalse("the fallback must not leak the local path", document.contains(secretPath))
        assertFalse(document.contains("account.png"))
        assertFalse(document.contains("user@example.com"))
        assertFalse(document.contains("IllegalStateException"))
        assertFalse("the fallback must not render an image source", document.contains("src="))
        assertFalse("the fallback must not inline image data", document.contains("data:image"))
    }

    private fun assertUnavailable(
        key: String,
        result: NoteImageLocalResult,
        expectedReason: NoteImageUnavailableReason
    ) {
        assertTrue("expected Unavailable for $key but was $result", result is NoteImageLocalResult.Unavailable)
        val unavailable = result as NoteImageLocalResult.Unavailable
        assertEquals(key, unavailable.attachmentKey)
        assertEquals(expectedReason, unavailable.reason)
    }

    private class FakeImageService(
        var failure: Throwable? = null,
        var respond: (Collection<String>) -> Map<String, NoteImageLocalResult> = { emptyMap() }
    ) : NoteImageLocalService {
        val calls = ArrayList<List<String>>()
        var resolveOneCalls = 0

        override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> {
            calls += keys.toList()
            failure?.let { throw it }
            return respond(keys)
        }

        override suspend fun resolveOne(key: String): NoteImageLocalResult {
            resolveOneCalls += 1
            error("resolveOne must not be used by note rendering")
        }
    }

    private companion object {
        const val EXPECTED_CSP =
            "default-src 'none'; img-src data:; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'; frame-src 'none'; object-src 'none'"
        const val EXPECTED_CSP_META =
            "<meta http-equiv=\"Content-Security-Policy\" content=\"$EXPECTED_CSP\" />"

        fun available(
            key: String,
            bytes: ByteArray,
            mime: NoteImageMime = NoteImageMime.PNG,
            width: Int = 1,
            height: Int = 1
        ): NoteImageLocalResult.Available = NoteImageLocalResult.Available(
            attachmentKey = key,
            source = NoteImageLocalSource.DIRECT_MIRROR,
            mimeType = mime,
            bytes = bytes,
            width = width,
            height = height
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
