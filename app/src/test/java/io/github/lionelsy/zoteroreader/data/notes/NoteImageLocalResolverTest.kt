package io.github.lionelsy.zoteroreader.data.notes

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.NoteImageAttachmentMetadataSource
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLimits
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalFileSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceFailure
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import io.github.lionelsy.zoteroreader.domain.isValidNoteImageAttachmentKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Pure-JVM behavior of the local-only note image resolver: key validation, metadata
 * classification, local source priority, magic-byte validation and byte/pixel/count budgets.
 * The fakes record every call so "no metadata/file access" and "no fallback after a bad mirror"
 * are asserted as observable behavior rather than inferred from production source.
 */
class NoteImageLocalResolverTest {

    // -----------------------------------------------------------------------------------------
    // Format validation and dimension reporting
    // -----------------------------------------------------------------------------------------

    @Test
    fun supportedFormatsUseMagicBytesForMimeAndReportDimensions(): Unit = runBlocking {
        val png = onePixelPng
        val jpeg = jpegBytes(width = 3, height = 2, withApp0 = true)
        val gif = gifBytes(width = 4, height = 5)
        val webpVp8x = webpVp8x(width = 7, height = 8)
        val webpVp8l = webpVp8l(width = 9, height = 10)
        val webpVp8 = webpVp8(width = 11, height = 12)
        val rows = mapOf(
            "PNGKEY01" to imageRow("PNGKEY01", contentType = "image/jpeg"),
            "JPGKEY01" to imageRow("JPGKEY01", contentType = "image/jpeg"),
            "GIFKEY01" to imageRow("GIFKEY01", contentType = "image/gif"),
            "WEBXKEY1" to imageRow("WEBXKEY1", contentType = "image/webp"),
            "WEBLKEY1" to imageRow("WEBLKEY1", contentType = "image/webp"),
            "WEBBKEY1" to imageRow("WEBBKEY1", contentType = "image/webp")
        )
        val mirrorByKey = mapOf(
            "PNGKEY01" to png,
            "JPGKEY01" to jpeg,
            "GIFKEY01" to gif,
            "WEBXKEY1" to webpVp8x,
            "WEBLKEY1" to webpVp8l,
            "WEBBKEY1" to webpVp8
        )
        val files = RecordingLocalFileSource(
            onMirror = { key ->
                NoteImageLocalSourceResult.Found(
                    NoteImageLocalSource.DIRECT_MIRROR,
                    mirrorByKey.getValue(key)
                )
            }
        )
        val resolver = resolver(rows = rows, localFiles = files)

        val results = resolver.resolve(listOf("PNGKEY01", "JPGKEY01", "GIFKEY01", "WEBXKEY1", "WEBLKEY1", "WEBBKEY1"))

        assertAvailable(results.getValue("PNGKEY01"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.PNG, 1, 1, png)
        assertAvailable(results.getValue("JPGKEY01"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.JPEG, 3, 2, jpeg)
        assertAvailable(results.getValue("GIFKEY01"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.GIF, 4, 5, gif)
        assertAvailable(results.getValue("WEBXKEY1"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.WEBP, 7, 8, webpVp8x)
        assertAvailable(results.getValue("WEBLKEY1"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.WEBP, 9, 10, webpVp8l)
        assertAvailable(results.getValue("WEBBKEY1"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.WEBP, 11, 12, webpVp8)
        assertTrue("cache must not be consulted after a valid mirror image", files.cacheCalls.isEmpty())
    }

    @Test
    fun magicBytesRejectSvgHtmlTextAndTruncatedHeaders(): Unit = runBlocking {
        val payloads = listOf(
            "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".toByteArray(),
            "<?xml version=\"1.0\"?><svg/>".toByteArray(),
            "<html><body>not an image</body></html>".toByteArray(),
            pngHeader(width = 1, height = 1).copyOfRange(0, 10),
            byteArrayOf(0x42, 0x4D) + ByteArray(40),
            webpVp8l(width = 2, height = 2).also { it[20] = 0x00 }
        )
        val keys = payloads.indices.map { "BADIMG0$it" }
        val rows = keys.associateWith { key -> imageRow(key, contentType = "image/png") }
        val mirrorByKey = keys.zip(payloads).toMap()
        val files = RecordingLocalFileSource(
            onMirror = { key ->
                NoteImageLocalSourceResult.Found(
                    NoteImageLocalSource.DIRECT_MIRROR,
                    mirrorByKey.getValue(key)
                )
            }
        )
        val resolver = resolver(rows = rows, localFiles = files)

        val results = resolver.resolve(keys)

        for (key in keys) {
            assertUnavailable(results.getValue(key), NoteImageUnavailableReason.INVALID_IMAGE_DATA, key)
        }
        assertTrue("a malformed mirror image must not fall back to the cache", files.cacheCalls.isEmpty())
    }

    // -----------------------------------------------------------------------------------------
    // Key validation and metadata classification
    // -----------------------------------------------------------------------------------------

    @Test
    fun invalidKeysAreRejectedWithoutMetadataOrFileAccess(): Unit = runBlocking {
        val invalidKeys = listOf(
            "../evil.png",
            "abc/def",
            "abc\\def",
            "abc def",
            "abc\u0000def",
            "é",
            "",
            " ABC ",
            "abc_def",
            "abc-def",
            "a".repeat(65),
            "\nabc",
            "abc\n",
            "ABC1234\n"
        )
        val metadata = RecordingMetadataSource()
        val files = RecordingLocalFileSource()
        val resolver = resolver(metadataSource = metadata, localFiles = files)

        val results = resolver.resolve(invalidKeys)

        assertEquals(invalidKeys.toSet(), results.keys)
        for (key in invalidKeys) {
            assertUnavailable(results.getValue(key), NoteImageUnavailableReason.INVALID_KEY, key)
        }
        assertTrue("invalid keys must not trigger a metadata query: ${metadata.calls}", metadata.calls.isEmpty())
        assertTrue("invalid keys must not touch the mirror: ${files.mirrorCalls}", files.mirrorCalls.isEmpty())
        assertTrue("invalid keys must not touch the cache: ${files.cacheCalls}", files.cacheCalls.isEmpty())
    }

    @Test
    fun missingDeletedNonImageAndUnsupportedRowsStopBeforeFileSources(): Unit = runBlocking {
        val rows = mapOf(
            "DELETED1" to imageRow("DELETED1", isDeleted = true),
            "HTMLDOC1" to AttachmentEntity(
                key = "HTMLDOC1",
                filename = "note.html",
                contentType = "text/html"
            ),
            "PDFDOC01" to AttachmentEntity(
                key = "PDFDOC01",
                filename = "Paper.pdf",
                contentType = "application/pdf"
            ),
            "SVGDOC01" to AttachmentEntity(
                key = "SVGDOC01",
                filename = "diagram.svg",
                contentType = "image/svg+xml"
            ),
            "BMPDOC01" to AttachmentEntity(
                key = "BMPDOC01",
                filename = "diagram.bmp",
                contentType = "image/bmp"
            ),
            "SVGNAME1" to AttachmentEntity(
                key = "SVGNAME1",
                filename = "diagram.svg",
                contentType = ""
            ),
            "BINNAME1" to AttachmentEntity(
                key = "BINNAME1",
                filename = "data.bin",
                contentType = ""
            ),
            "OCTET001" to AttachmentEntity(
                key = "OCTET001",
                filename = "diagram.png",
                contentType = "application/octet-stream"
            )
        )
        val metadata = RecordingMetadataSource(rows)
        val files = RecordingLocalFileSource(
            onMirror = { key ->
                if (key == "OCTET001") {
                    NoteImageLocalSourceResult.Found(NoteImageLocalSource.DIRECT_MIRROR, onePixelPng)
                } else {
                    NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR)
                }
            }
        )
        val resolver = resolver(metadataSource = metadata, localFiles = files)
        val keys = listOf(
            "MISSING1",
            "DELETED1",
            "HTMLDOC1",
            "PDFDOC01",
            "SVGDOC01",
            "BMPDOC01",
            "SVGNAME1",
            "BINNAME1",
            "OCTET001"
        )

        val results = resolver.resolve(keys)

        assertEquals(listOf(keys), metadata.calls)
        assertUnavailable(results.getValue("MISSING1"), NoteImageUnavailableReason.MISSING_ATTACHMENT, "MISSING1")
        assertUnavailable(results.getValue("DELETED1"), NoteImageUnavailableReason.DELETED_ATTACHMENT, "DELETED1")
        assertUnavailable(results.getValue("HTMLDOC1"), NoteImageUnavailableReason.NOT_IMAGE_ATTACHMENT, "HTMLDOC1")
        assertUnavailable(results.getValue("PDFDOC01"), NoteImageUnavailableReason.NOT_IMAGE_ATTACHMENT, "PDFDOC01")
        assertUnavailable(results.getValue("SVGDOC01"), NoteImageUnavailableReason.UNSUPPORTED_IMAGE_TYPE, "SVGDOC01")
        assertUnavailable(results.getValue("BMPDOC01"), NoteImageUnavailableReason.UNSUPPORTED_IMAGE_TYPE, "BMPDOC01")
        assertUnavailable(results.getValue("SVGNAME1"), NoteImageUnavailableReason.UNSUPPORTED_IMAGE_TYPE, "SVGNAME1")
        assertUnavailable(results.getValue("BINNAME1"), NoteImageUnavailableReason.NOT_IMAGE_ATTACHMENT, "BINNAME1")
        assertAvailable(
            results.getValue("OCTET001"),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageMime.PNG,
            1,
            1,
            onePixelPng
        )
        assertEquals(
            "only the image candidate may reach the local file source",
            listOf("OCTET001" to 5L * 1024L * 1024L),
            files.mirrorCalls
        )
        assertTrue(files.cacheCalls.isEmpty())
    }

    @Test
    fun contentTypesWithParametersAndFilenameInferenceAreRecognized(): Unit = runBlocking {
        val rows = mapOf(
            "PARAM001" to imageRow("PARAM001", contentType = " Image/PNG ; charset=binary"),
            "NOCTJPG1" to AttachmentEntity(key = "NOCTJPG1", filename = "Photo.JPG", contentType = ""),
            "NOCTGIF1" to AttachmentEntity(key = "NOCTGIF1", filename = "anim.gif", contentType = "application/octet-stream"),
            "NOCTWEB1" to AttachmentEntity(key = "NOCTWEB1", filename = "shot.webp", contentType = ""),
            "NOCTSVG1" to AttachmentEntity(key = "NOCTSVG1", filename = "vector.svg", contentType = "application/octet-stream"),
            "NOCTBMP1" to AttachmentEntity(key = "NOCTBMP1", filename = "scan.bmp", contentType = "")
        )
        val files = RecordingLocalFileSource(
            onMirror = { key ->
                when (key) {
                    "PARAM001" -> NoteImageLocalSourceResult.Found(NoteImageLocalSource.DIRECT_MIRROR, onePixelPng)
                    "NOCTJPG1" -> NoteImageLocalSourceResult.Found(NoteImageLocalSource.DIRECT_MIRROR, jpegBytes(2, 2))
                    "NOCTGIF1" -> NoteImageLocalSourceResult.Found(NoteImageLocalSource.DIRECT_MIRROR, gifBytes(2, 2))
                    "NOCTWEB1" -> NoteImageLocalSourceResult.Found(NoteImageLocalSource.DIRECT_MIRROR, webpVp8x(2, 2))
                    else -> NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR)
                }
            }
        )
        val resolver = resolver(rows = rows, localFiles = files)

        val results = resolver.resolve(rows.keys.toList())

        assertAvailable(results.getValue("PARAM001"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.PNG, 1, 1, onePixelPng)
        assertAvailable(results.getValue("NOCTJPG1"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.JPEG, 2, 2, jpegBytes(2, 2))
        assertAvailable(results.getValue("NOCTGIF1"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.GIF, 2, 2, gifBytes(2, 2))
        assertAvailable(results.getValue("NOCTWEB1"), NoteImageLocalSource.DIRECT_MIRROR, NoteImageMime.WEBP, 2, 2, webpVp8x(2, 2))
        assertUnavailable(results.getValue("NOCTSVG1"), NoteImageUnavailableReason.UNSUPPORTED_IMAGE_TYPE, "NOCTSVG1")
        assertUnavailable(results.getValue("NOCTBMP1"), NoteImageUnavailableReason.NOT_IMAGE_ATTACHMENT, "NOCTBMP1")
        assertEquals(
            listOf("PARAM001", "NOCTJPG1", "NOCTGIF1", "NOCTWEB1").map { it to 5L * 1024L * 1024L },
            files.mirrorCalls
        )
    }

    // -----------------------------------------------------------------------------------------
    // Local source priority and failure mapping
    // -----------------------------------------------------------------------------------------

    @Test
    fun mirrorHitIsPreferredAndCacheIsNeverRead(): Unit = runBlocking {
        val cache = RecordingLocalFileSource(
            onCache = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.APP_CACHE, onePixelPng) }
        )
        val mirror = RecordingLocalFileSource(
            onMirror = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.SAF_MIRROR, onePixelPng) }
        )
        val resolver = resolver(
            rows = mapOf("SAFKEY01" to imageRow("SAFKEY01")),
            metadataSource = RecordingMetadataSource(mapOf("SAFKEY01" to imageRow("SAFKEY01"))),
            localFiles = mirror
        )

        val result = resolver.resolveOne("SAFKEY01")

        assertAvailable(result, NoteImageLocalSource.SAF_MIRROR, NoteImageMime.PNG, 1, 1, onePixelPng)
        assertEquals(listOf("SAFKEY01" to 5L * 1024L * 1024L), mirror.mirrorCalls)
        assertTrue("cache must not be touched on a mirror hit", mirror.cacheCalls.isEmpty())
        assertTrue(cache.mirrorCalls.isEmpty())
    }

    @Test
    fun mirrorMissingOrUnavailableFallsBackToValidCachedImage(): Unit = runBlocking {
        val mirrorOutcomes = listOf(
            NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR),
            NoteImageLocalSourceResult.Unavailable(
                NoteImageLocalSource.DIRECT_MIRROR,
                NoteImageLocalSourceFailure.FOLDER_UNAVAILABLE
            ),
            NoteImageLocalSourceResult.Unavailable(
                NoteImageLocalSource.SAF_MIRROR,
                NoteImageLocalSourceFailure.SAF_PERMISSION_REVOKED
            ),
            NoteImageLocalSourceResult.Unavailable(
                NoteImageLocalSource.SAF_MIRROR,
                NoteImageLocalSourceFailure.SAF_UNAVAILABLE
            ),
            NoteImageLocalSourceResult.Unavailable(
                NoteImageLocalSource.SAF_MIRROR,
                NoteImageLocalSourceFailure.MATCH_REFUSED
            ),
            NoteImageLocalSourceResult.Unavailable(
                NoteImageLocalSource.DIRECT_MIRROR,
                NoteImageLocalSourceFailure.FILE_UNREADABLE
            ),
            NoteImageLocalSourceResult.Unavailable(
                NoteImageLocalSource.DIRECT_MIRROR,
                NoteImageLocalSourceFailure.BUSY
            )
        )
        for (mirrorOutcome in mirrorOutcomes) {
            val files = RecordingLocalFileSource(
                onMirror = { mirrorOutcome },
                onCache = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.APP_CACHE, onePixelPng) }
            )
            val resolver = resolver(
                rows = mapOf("FALLKEY1" to imageRow("FALLKEY1")),
                localFiles = files
            )

            val result = resolver.resolveOne("FALLKEY1")

            assertAvailable(result, NoteImageLocalSource.APP_CACHE, NoteImageMime.PNG, 1, 1, onePixelPng)
            assertEquals(listOf("FALLKEY1" to 5L * 1024L * 1024L), files.cacheCalls)
        }
    }

    @Test
    fun mirrorFailureReasonWinsWhenCacheHasNothingAndCacheFailuresMapWhenMirrorIsMissing(): Unit = runBlocking {
        val mirrorFailures = listOf(
            NoteImageLocalSourceFailure.FOLDER_UNAVAILABLE to NoteImageUnavailableReason.LOCAL_FOLDER_UNAVAILABLE,
            NoteImageLocalSourceFailure.SAF_PERMISSION_REVOKED to NoteImageUnavailableReason.SAF_PERMISSION_REVOKED,
            NoteImageLocalSourceFailure.SAF_UNAVAILABLE to NoteImageUnavailableReason.SAF_UNAVAILABLE,
            NoteImageLocalSourceFailure.MATCH_REFUSED to NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND,
            NoteImageLocalSourceFailure.FILE_UNREADABLE to NoteImageUnavailableReason.LOCAL_FILE_UNREADABLE,
            NoteImageLocalSourceFailure.BUSY to NoteImageUnavailableReason.LOCAL_SOURCE_BUSY
        )
        for ((sourceFailure, expectedReason) in mirrorFailures) {
            val files = RecordingLocalFileSource(
                onMirror = {
                    NoteImageLocalSourceResult.Unavailable(NoteImageLocalSource.DIRECT_MIRROR, sourceFailure)
                },
                onCache = {
                    NoteImageLocalSourceResult.Unavailable(
                        NoteImageLocalSource.APP_CACHE,
                        NoteImageLocalSourceFailure.CACHE_UNVERIFIED
                    )
                }
            )
            val resolver = resolver(rows = mapOf("REASON01" to imageRow("REASON01")), localFiles = files)

            assertUnavailable(
                resolver.resolveOne("REASON01"),
                expectedReason,
                "REASON01"
            )
        }

        val cacheFailures = listOf(
            NoteImageLocalSourceFailure.CACHE_UNVERIFIED to NoteImageUnavailableReason.LOCAL_COPY_UNVERIFIED,
            NoteImageLocalSourceFailure.FILE_UNREADABLE to NoteImageUnavailableReason.LOCAL_FILE_UNREADABLE,
            NoteImageLocalSourceFailure.BUSY to NoteImageUnavailableReason.LOCAL_SOURCE_BUSY,
            NoteImageLocalSourceFailure.MATCH_REFUSED to NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND,
            NoteImageLocalSourceFailure.FOLDER_UNAVAILABLE to NoteImageUnavailableReason.LOCAL_FOLDER_UNAVAILABLE
        )
        for ((sourceFailure, expectedReason) in cacheFailures) {
            val files = RecordingLocalFileSource(
                onMirror = { NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR) },
                onCache = {
                    NoteImageLocalSourceResult.Unavailable(
                        NoteImageLocalSource.APP_CACHE,
                        sourceFailure
                    )
                }
            )
            val resolver = resolver(rows = mapOf("CACHKEY1" to imageRow("CACHKEY1")), localFiles = files)

            assertUnavailable(resolver.resolveOne("CACHKEY1"), expectedReason, "CACHKEY1")
        }

        val bothMissing = RecordingLocalFileSource()
        val resolver = resolver(
            rows = mapOf("NONEKEY1" to imageRow("NONEKEY1")),
            localFiles = bothMissing
        )
        assertUnavailable(
            resolver.resolveOne("NONEKEY1"),
            NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND,
            "NONEKEY1"
        )
        assertEquals(1, bothMissing.mirrorCalls.size)
        assertEquals(1, bothMissing.cacheCalls.size)
    }

    @Test
    fun invalidMirrorBytesOrLimitsFailImmediatelyWithoutCacheFallback(): Unit = runBlocking {
        val cases = listOf(
            NoteImageLocalSourceResult.Found(
                NoteImageLocalSource.DIRECT_MIRROR,
                "not an image".toByteArray()
            ) to NoteImageUnavailableReason.INVALID_IMAGE_DATA,
            NoteImageLocalSourceResult.Unavailable(
                NoteImageLocalSource.SAF_MIRROR,
                NoteImageLocalSourceFailure.TOO_LARGE
            ) to NoteImageUnavailableReason.IMAGE_TOO_LARGE
        )
        for ((mirrorOutcome, expectedReason) in cases) {
            val files = RecordingLocalFileSource(
                onMirror = { mirrorOutcome },
                onCache = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.APP_CACHE, onePixelPng) }
            )
            val resolver = resolver(
                rows = mapOf("BADMIR01" to imageRow("BADMIR01")),
                localFiles = files
            )

            assertUnavailable(resolver.resolveOne("BADMIR01"), expectedReason, "BADMIR01")
            assertTrue("a bad mirror must not be masked by a cached copy", files.cacheCalls.isEmpty())
        }

        val oversizedFiles = RecordingLocalFileSource(
            onMirror = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.DIRECT_MIRROR, onePixelPng) },
            onCache = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.APP_CACHE, onePixelPng) }
        )
        val oversizedResolver = resolver(
            rows = mapOf("BIGMIR01" to imageRow("BIGMIR01")),
            localFiles = oversizedFiles,
            limits = NoteImageLimits(maxBytesPerImage = onePixelPng.size - 1L)
        )
        assertUnavailable(
            oversizedResolver.resolveOne("BIGMIR01"),
            NoteImageUnavailableReason.IMAGE_TOO_LARGE,
            "BIGMIR01"
        )
        assertTrue(oversizedFiles.cacheCalls.isEmpty())

        val badCache = RecordingLocalFileSource(
            onMirror = { NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR) },
            onCache = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.APP_CACHE, "<svg/>".toByteArray()) }
        )
        val badCacheResolver = resolver(
            rows = mapOf("BADCACH1" to imageRow("BADCACH1")),
            localFiles = badCache
        )
        assertUnavailable(
            badCacheResolver.resolveOne("BADCACH1"),
            NoteImageUnavailableReason.INVALID_IMAGE_DATA,
            "BADCACH1"
        )
        assertEquals(1, badCache.cacheCalls.size)

        val oversizedCache = RecordingLocalFileSource(
            onMirror = { NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR) },
            onCache = {
                NoteImageLocalSourceResult.Unavailable(
                    NoteImageLocalSource.APP_CACHE,
                    NoteImageLocalSourceFailure.TOO_LARGE
                )
            }
        )
        val oversizedCacheResolver = resolver(
            rows = mapOf("BIGCACH1" to imageRow("BIGCACH1")),
            localFiles = oversizedCache
        )
        assertUnavailable(
            oversizedCacheResolver.resolveOne("BIGCACH1"),
            NoteImageUnavailableReason.IMAGE_TOO_LARGE,
            "BIGCACH1"
        )
    }

    // -----------------------------------------------------------------------------------------
    // Byte, pixel and count limits
    // -----------------------------------------------------------------------------------------

    @Test
    fun perImageAndPixelLimitsAcceptExactBoundariesAndRejectOverflow(): Unit = runBlocking {
        val exactBytes = pngHeader(width = 2, height = 2)
        val rows = mapOf(
            "EXACTB01" to imageRow("EXACTB01"),
            "OVERB001" to imageRow("OVERB001"),
            "EXACTP01" to imageRow("EXACTP01"),
            "OVERP001" to imageRow("OVERP001"),
            "OVERPROD" to imageRow("OVERPROD")
        )
        val mirrorByKey = mapOf(
            "EXACTB01" to exactBytes,
            "OVERB001" to exactBytes + byteArrayOf(0),
            "EXACTP01" to pngHeader(2, 2),
            "OVERP001" to pngHeader(3, 2),
            "OVERPROD" to gifBytes(65535, 65535)
        )
        val files = RecordingLocalFileSource(
            onMirror = { key ->
                NoteImageLocalSourceResult.Found(
                    NoteImageLocalSource.DIRECT_MIRROR,
                    mirrorByKey.getValue(key)
                )
            }
        )

        val byteResolver = resolver(
            rows = rows,
            localFiles = files,
            limits = NoteImageLimits(
                maxBytesPerImage = exactBytes.size.toLong(),
                maxPixelsPerImage = 100_000_000L
            )
        )
        assertAvailable(
            byteResolver.resolveOne("EXACTB01"),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageMime.PNG,
            2,
            2,
            exactBytes
        )
        assertUnavailable(
            byteResolver.resolveOne("OVERB001"),
            NoteImageUnavailableReason.IMAGE_TOO_LARGE,
            "OVERB001"
        )

        val pixelResolver = resolver(
            rows = rows,
            localFiles = files,
            limits = NoteImageLimits(maxPixelsPerImage = 4L)
        )
        assertAvailable(
            pixelResolver.resolveOne("EXACTP01"),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageMime.PNG,
            2,
            2,
            pngHeader(2, 2)
        )
        assertUnavailable(
            pixelResolver.resolveOne("OVERP001"),
            NoteImageUnavailableReason.IMAGE_TOO_MANY_PIXELS,
            "OVERP001"
        )

        val largePixelResolver = resolver(
            rows = rows,
            localFiles = files,
            limits = NoteImageLimits(maxPixelsPerImage = 16_000_000L)
        )
        assertUnavailable(
            largePixelResolver.resolveOne("OVERPROD"),
            NoteImageUnavailableReason.IMAGE_TOO_MANY_PIXELS,
            "OVERPROD"
        )
    }

    @Test
    fun totalByteBudgetCountsOnlySuccessfullyRetainedImages(): Unit = runBlocking {
        val valid200 = pngHeader(1, 1) + ByteArray(200 - 33)
        val valid400 = pngHeader(1, 1) + ByteArray(400 - 33)
        val valid300 = pngHeader(1, 1) + ByteArray(300 - 33)
        val valid33 = pngHeader(1, 1)
        val rows = listOf("TOTB01", "TOTERR1", "TOTB02", "TOTB03", "TOTB04").associateWith { imageRow(it) }
        val mirrorByKey = mapOf(
            "TOTB01" to valid200,
            "TOTERR1" to "broken".toByteArray(),
            "TOTB02" to valid400,
            "TOTB03" to valid300,
            "TOTB04" to valid33
        )
        val files = RecordingLocalFileSource(
            onMirror = { key ->
                NoteImageLocalSourceResult.Found(
                    NoteImageLocalSource.DIRECT_MIRROR,
                    mirrorByKey.getValue(key)
                )
            }
        )
        val resolver = resolver(
            rows = rows,
            localFiles = files,
            limits = NoteImageLimits(maxBytesPerImage = 500L, maxTotalBytes = 500L)
        )

        val results = resolver.resolve(listOf("TOTB01", "TOTERR1", "TOTB02", "TOTB03", "TOTB04"))

        val first = assertAvailable(
            results.getValue("TOTB01"),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageMime.PNG,
            1,
            1,
            valid200
        )
        assertEquals(200L, first.sizeBytes)
        assertUnavailable(results.getValue("TOTERR1"), NoteImageUnavailableReason.INVALID_IMAGE_DATA, "TOTERR1")
        assertUnavailable(results.getValue("TOTB02"), NoteImageUnavailableReason.TOTAL_BYTES_EXCEEDED, "TOTB02")
        assertAvailable(
            results.getValue("TOTB03"),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageMime.PNG,
            1,
            1,
            valid300
        )
        assertUnavailable(results.getValue("TOTB04"), NoteImageUnavailableReason.TOTAL_BYTES_EXCEEDED, "TOTB04")
        assertEquals(5, files.mirrorCalls.size)
    }

    @Test
    fun maxImagesLimitSkipsExcessKeysBeforeMetadataAndFileAccess(): Unit = runBlocking {
        val keys = listOf("../bad", "IMG00001", "IMG00002", "IMG00003", "IMG00004", "IMG00001")
        val rows = (1..4).associate { index ->
            "IMG0000$index" to imageRow("IMG0000$index")
        }
        val metadata = RecordingMetadataSource(rows)
        val files = RecordingLocalFileSource(
            onMirror = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.DIRECT_MIRROR, onePixelPng) }
        )
        val resolver = resolver(
            metadataSource = metadata,
            localFiles = files,
            limits = NoteImageLimits(maxImagesPerResolve = 2)
        )

        val results = resolver.resolve(keys)

        assertEquals(listOf("../bad", "IMG00001", "IMG00002", "IMG00003", "IMG00004"), results.keys.toList())
        assertUnavailable(results.getValue("../bad"), NoteImageUnavailableReason.INVALID_KEY, "../bad")
        assertAvailable(
            results.getValue("IMG00001"),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageMime.PNG,
            1,
            1,
            onePixelPng
        )
        assertAvailable(
            results.getValue("IMG00002"),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageMime.PNG,
            1,
            1,
            onePixelPng
        )
        assertUnavailable(results.getValue("IMG00003"), NoteImageUnavailableReason.TOO_MANY_IMAGES, "IMG00003")
        assertUnavailable(results.getValue("IMG00004"), NoteImageUnavailableReason.TOO_MANY_IMAGES, "IMG00004")
        assertEquals(listOf(listOf("IMG00001", "IMG00002")), metadata.calls)
        assertEquals(
            listOf("IMG00001" to 5L * 1024L * 1024L, "IMG00002" to 5L * 1024L * 1024L),
            files.mirrorCalls
        )

        val zeroMetadata = RecordingMetadataSource(rows)
        val zeroFiles = RecordingLocalFileSource()
        val zeroResolver = resolver(
            metadataSource = zeroMetadata,
            localFiles = zeroFiles,
            limits = NoteImageLimits(maxImagesPerResolve = 0)
        )
        val zeroResults = zeroResolver.resolve(listOf("IMG00001", "../bad"))
        assertUnavailable(zeroResults.getValue("IMG00001"), NoteImageUnavailableReason.TOO_MANY_IMAGES, "IMG00001")
        assertUnavailable(zeroResults.getValue("../bad"), NoteImageUnavailableReason.INVALID_KEY, "../bad")
        assertTrue(zeroMetadata.calls.isEmpty())
        assertTrue(zeroFiles.mirrorCalls.isEmpty())
        assertTrue(zeroFiles.cacheCalls.isEmpty())
    }

    // -----------------------------------------------------------------------------------------
    // Metadata failures, source exceptions and resolveOne
    // -----------------------------------------------------------------------------------------

    @Test
    fun metadataFailureIsMappedPerAttemptedKeyAndCancellationPropagates(): Unit = runBlocking {
        val metadata = RecordingMetadataSource(
            failure = IllegalStateException("database unavailable")
        )
        val files = RecordingLocalFileSource()
        val resolver = resolver(metadataSource = metadata, localFiles = files)

        val results = resolver.resolve(listOf("META0001", "../bad", "META0002"))

        assertUnavailable(results.getValue("META0001"), NoteImageUnavailableReason.METADATA_UNAVAILABLE, "META0001")
        assertUnavailable(results.getValue("../bad"), NoteImageUnavailableReason.INVALID_KEY, "../bad")
        assertUnavailable(results.getValue("META0002"), NoteImageUnavailableReason.METADATA_UNAVAILABLE, "META0002")
        assertEquals(listOf(listOf("META0001", "META0002")), metadata.calls)
        assertTrue(files.mirrorCalls.isEmpty())
        assertTrue(files.cacheCalls.isEmpty())

        val cancellingMetadata = RecordingMetadataSource(failure = CancellationException("stop"))
        val cancellingResolver = resolver(metadataSource = cancellingMetadata, localFiles = files)
        try {
            cancellingResolver.resolve(listOf("META0003"))
            fail("CancellationException must propagate from metadata loading")
        } catch (cancellation: CancellationException) {
            assertEquals("stop", cancellation.message)
        }
        assertTrue(files.mirrorCalls.isEmpty())
        assertTrue(files.cacheCalls.isEmpty())
    }

    @Test
    fun sourceExceptionsBecomeUnavailableWithoutLeakingDetailsAndResolveOneDelegates(): Unit = runBlocking {
        val files = RecordingLocalFileSource(
            onCache = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.APP_CACHE, onePixelPng) }
        )
        files.mirrorFailure = RuntimeException("/secret/path/leak")
        val resolver = resolver(rows = mapOf("EXCKEY01" to imageRow("EXCKEY01")), localFiles = files)

        val fallback = resolver.resolveOne("EXCKEY01")
        assertAvailable(fallback, NoteImageLocalSource.APP_CACHE, NoteImageMime.PNG, 1, 1, onePixelPng)
        assertTrue("raw exception text must not leak into results", fallback.toString().contains("/secret/path") == false)

        files.cacheFailure = RuntimeException("/secret/cache/leak")
        val first = resolver.resolveOne("EXCKEY01")
        assertUnavailable(first, NoteImageUnavailableReason.LOCAL_FILE_UNREADABLE, "EXCKEY01")
        assertTrue("raw exception text must not leak into results", first.toString().contains("/secret/cache") == false)

        val emptyResolver = resolver(metadataSource = RecordingMetadataSource(), localFiles = RecordingLocalFileSource())
        assertTrue(emptyResolver.resolve(emptyList()).isEmpty())
        assertUnavailable(
            emptyResolver.resolveOne("../bad"),
            NoteImageUnavailableReason.INVALID_KEY,
            "../bad"
        )
    }

    // -----------------------------------------------------------------------------------------
    // Image invalidation revision and fresh reads
    // -----------------------------------------------------------------------------------------

    @Test
    fun resolverDelegatesInvalidationAndReadsFreshBytesEveryResolve(): Unit = runBlocking {
        val rows = mapOf("FRESH01" to imageRow("FRESH01"))
        val firstBytes = pngHeader(width = 1, height = 1)
        val secondBytes = pngHeader(width = 2, height = 2)
        val files = InvalidatingLocalFileSource(firstBytes)
        val resolver = NoteImageLocalResolver(
            loadAttachments = RecordingMetadataSource(rows),
            localFiles = files,
            limits = NoteImageLimits(),
            ioDispatcher = Dispatchers.Unconfined
        )

        assertEquals(0L, resolver.noteImageRevision.value)
        val first = resolver.resolveOne("FRESH01") as NoteImageLocalResult.Available
        assertArrayEquals(firstBytes, first.bytes)
        assertEquals(1, first.width)

        files.bytes = secondBytes
        files.invalidateNoteImageState()

        assertEquals(1L, resolver.noteImageRevision.value)
        assertEquals(1, files.invalidateCalls)
        val second = resolver.resolveOne("FRESH01") as NoteImageLocalResult.Available
        assertArrayEquals(
            "a changed local source must be read fresh on the next resolve",
            secondBytes,
            second.bytes
        )
        assertEquals(2, second.width)
        assertEquals(2, second.height)

        resolver.invalidateNoteImageState()
        assertEquals(2L, resolver.noteImageRevision.value)
        assertEquals(2, files.invalidateCalls)
    }

    @Test
    fun resolverUsesOwnRevisionWhenLocalSourceHasNoInvalidationHook(): Unit = runBlocking {
        val files = RecordingLocalFileSource(
            onMirror = { NoteImageLocalSourceResult.Found(NoteImageLocalSource.DIRECT_MIRROR, onePixelPng) }
        )
        val resolver = resolver(
            rows = mapOf("OWNKEY01" to imageRow("OWNKEY01")),
            localFiles = files
        )

        assertEquals(0L, resolver.noteImageRevision.value)
        resolver.invalidateNoteImageState()

        assertEquals(1L, resolver.noteImageRevision.value)
        assertAvailable(
            resolver.resolveOne("OWNKEY01"),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageMime.PNG,
            1,
            1,
            onePixelPng
        )
    }

    // -----------------------------------------------------------------------------------------
    // Helpers and fixtures
    // -----------------------------------------------------------------------------------------

    private fun resolver(
        rows: Map<String, AttachmentEntity> = emptyMap(),
        metadataSource: RecordingMetadataSource = RecordingMetadataSource(rows),
        localFiles: RecordingLocalFileSource = RecordingLocalFileSource(),
        limits: NoteImageLimits = NoteImageLimits()
    ): NoteImageLocalResolver = NoteImageLocalResolver(
        loadAttachments = metadataSource,
        localFiles = localFiles,
        limits = limits,
        ioDispatcher = Dispatchers.Unconfined
    )

    private fun imageRow(
        key: String,
        filename: String = "diagram.png",
        contentType: String = "image/png",
        isDeleted: Boolean = false
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = filename,
        contentType = contentType,
        isDeleted = isDeleted
    )

    private fun assertAvailable(
        result: NoteImageLocalResult,
        source: NoteImageLocalSource,
        mime: NoteImageMime,
        width: Int,
        height: Int,
        bytes: ByteArray
    ): NoteImageLocalResult.Available {
        assertTrue("expected Available but was $result", result is NoteImageLocalResult.Available)
        val available = result as NoteImageLocalResult.Available
        assertEquals(source, available.source)
        assertEquals(mime, available.mimeType)
        assertEquals(width, available.width)
        assertEquals(height, available.height)
        assertEquals(bytes.size.toLong(), available.sizeBytes)
        assertArrayEquals(bytes, available.bytes)
        return available
    }

    private fun assertUnavailable(
        result: NoteImageLocalResult,
        reason: NoteImageUnavailableReason,
        key: String
    ): NoteImageLocalResult.Unavailable {
        assertTrue("expected Unavailable but was $result", result is NoteImageLocalResult.Unavailable)
        val unavailable = result as NoteImageLocalResult.Unavailable
        assertEquals(key, unavailable.attachmentKey)
        assertEquals(reason, unavailable.reason)
        return unavailable
    }

    private class RecordingMetadataSource(
        var rows: Map<String, AttachmentEntity> = emptyMap(),
        var failure: Throwable? = null
    ) : NoteImageAttachmentMetadataSource {
        val calls = ArrayList<List<String>>()

        override suspend fun loadAttachments(keys: List<String>): List<AttachmentEntity> {
            calls += keys.toList()
            failure?.let { throw it }
            return keys.mapNotNull { rows[it] }
        }
    }

    private class RecordingLocalFileSource(
        var onMirror: (String) -> NoteImageLocalSourceResult = {
            NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR)
        },
        var onCache: (String) -> NoteImageLocalSourceResult = {
            NoteImageLocalSourceResult.Missing(NoteImageLocalSource.APP_CACHE)
        }
    ) : NoteImageLocalFileSource {
        val mirrorCalls = ArrayList<Pair<String, Long>>()
        val cacheCalls = ArrayList<Pair<String, Long>>()
        var mirrorFailure: Throwable? = null
        var cacheFailure: Throwable? = null

        override suspend fun readMirrorImage(
            attachment: AttachmentEntity,
            safeKey: String,
            maxBytes: Long
        ): NoteImageLocalSourceResult {
            assertTrue("unsafe key reached mirror source: $safeKey", isValidNoteImageAttachmentKey(safeKey))
            mirrorCalls += safeKey to maxBytes
            mirrorFailure?.let { throw it }
            return onMirror(safeKey)
        }

        override suspend fun readCachedImage(
            attachment: AttachmentEntity,
            safeKey: String,
            maxBytes: Long
        ): NoteImageLocalSourceResult {
            assertTrue("unsafe key reached cache source: $safeKey", isValidNoteImageAttachmentKey(safeKey))
            cacheCalls += safeKey to maxBytes
            cacheFailure?.let { throw it }
            return onCache(safeKey)
        }
    }

    private class InvalidatingLocalFileSource(
        var bytes: ByteArray
    ) : NoteImageLocalFileSource, NoteImageInvalidationSource {
        private val revision = MutableStateFlow(0L)
        override val noteImageRevision: StateFlow<Long> = revision
        var invalidateCalls: Int = 0
            private set

        override suspend fun readMirrorImage(
            attachment: AttachmentEntity,
            safeKey: String,
            maxBytes: Long
        ): NoteImageLocalSourceResult = NoteImageLocalSourceResult.Found(
            NoteImageLocalSource.DIRECT_MIRROR,
            bytes.copyOf()
        )

        override suspend fun readCachedImage(
            attachment: AttachmentEntity,
            safeKey: String,
            maxBytes: Long
        ): NoteImageLocalSourceResult = NoteImageLocalSourceResult.Missing(NoteImageLocalSource.APP_CACHE)

        override fun invalidateNoteImageState() {
            invalidateCalls++
            revision.update { it + 1L }
        }
    }

    private companion object {
        /** A complete 1x1 transparent PNG. */
        val onePixelPng: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        )

        fun pngHeader(width: Int, height: Int): ByteArray {
            val out = ByteArray(33)
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(out, 0)
            writeU32Be(out, 8, 13L)
            out[12] = 'I'.code.toByte()
            out[13] = 'H'.code.toByte()
            out[14] = 'D'.code.toByte()
            out[15] = 'R'.code.toByte()
            writeU32Be(out, 16, width.toLong())
            writeU32Be(out, 20, height.toLong())
            return out
        }

        fun jpegBytes(width: Int, height: Int, withApp0: Boolean = false): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            if (withApp0) {
                out.write(byteArrayOf(0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10))
                out.write(ByteArray(14))
            }
            out.write(byteArrayOf(0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08))
            out.write(
                byteArrayOf(
                    ((height shr 8) and 0xFF).toByte(),
                    (height and 0xFF).toByte(),
                    ((width shr 8) and 0xFF).toByte(),
                    (width and 0xFF).toByte()
                )
            )
            out.write(ByteArray(10))
            return out.toByteArray()
        }

        fun gifBytes(width: Int, height: Int): ByteArray = ByteArray(13).apply {
            "GIF89a".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
            this[6] = (width and 0xFF).toByte()
            this[7] = ((width shr 8) and 0xFF).toByte()
            this[8] = (height and 0xFF).toByte()
            this[9] = ((height shr 8) and 0xFF).toByte()
        }

        fun riffWebp(fourcc: String, payload: ByteArray): ByteArray {
            val total = 20 + payload.size
            val out = ByteArray(total)
            "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
            writeU32Le(out, 4, (total - 8).toLong())
            "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
            fourcc.toByteArray(Charsets.US_ASCII).copyInto(out, 12)
            writeU32Le(out, 16, payload.size.toLong())
            payload.copyInto(out, 20)
            return out
        }

        fun webpVp8x(width: Int, height: Int): ByteArray {
            val payload = ByteArray(10)
            val w = width - 1
            val h = height - 1
            payload[4] = (w and 0xFF).toByte()
            payload[5] = ((w shr 8) and 0xFF).toByte()
            payload[6] = ((w shr 16) and 0xFF).toByte()
            payload[7] = (h and 0xFF).toByte()
            payload[8] = ((h shr 8) and 0xFF).toByte()
            payload[9] = ((h shr 16) and 0xFF).toByte()
            return riffWebp("VP8X", payload)
        }

        fun webpVp8l(width: Int, height: Int): ByteArray {
            val payload = ByteArray(5)
            payload[0] = 0x2F
            val bits = (width - 1).toLong() or ((height - 1).toLong() shl 14)
            writeU32Le(payload, 1, bits)
            return riffWebp("VP8L", payload)
        }

        fun webpVp8(width: Int, height: Int): ByteArray {
            val payload = ByteArray(10)
            payload[3] = 0x9D.toByte()
            payload[4] = 0x01
            payload[5] = 0x2A
            payload[6] = (width and 0xFF).toByte()
            payload[7] = ((width shr 8) and 0x3F).toByte()
            payload[8] = (height and 0xFF).toByte()
            payload[9] = ((height shr 8) and 0x3F).toByte()
            return riffWebp("VP8 ", payload)
        }

        fun writeU32Be(target: ByteArray, offset: Int, value: Long) {
            target[offset] = ((value shr 24) and 0xFF).toByte()
            target[offset + 1] = ((value shr 16) and 0xFF).toByte()
            target[offset + 2] = ((value shr 8) and 0xFF).toByte()
            target[offset + 3] = (value and 0xFF).toByte()
        }

        fun writeU32Le(target: ByteArray, offset: Int, value: Long) {
            target[offset] = (value and 0xFF).toByte()
            target[offset + 1] = ((value shr 8) and 0xFF).toByte()
            target[offset + 2] = ((value shr 16) and 0xFF).toByte()
            target[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
    }
}
