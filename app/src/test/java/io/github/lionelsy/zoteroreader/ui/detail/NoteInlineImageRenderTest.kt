package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale

/**
 * JVM behaviour tests for safe inline rendering of note images referenced by
 * `data-attachment-key`.
 *
 * A keyed image must never keep an author-supplied `src`: the only image source the reader may
 * inject is one built from validated local bytes, so the authored data URI is dropped and the
 * safe placeholder attributes survive. Unkeyed inline data images keep their existing sanitizer
 * behaviour and serve as a regression guard.
 */
class NoteInlineImageRenderTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun keyedImageDropsAuthoredSourceAndKeepsSafePlaceholderAttributes() {
        val html =
            """<img alt="diagram" width="640" height="480" data-attachment-key="ABCD1234" src="data:image/png;base64,AA">"""

        val sanitized = sanitizeNoteHtml(html, strings = strings)
        assertFalse(
            "a keyed image must drop the authored src: $sanitized",
            sanitized.contains("src=")
        )
        assertTrue(
            "the placeholder key must survive: $sanitized",
            sanitized.contains("data-attachment-key=\"ABCD1234\"")
        )
        assertTrue(sanitized.contains("alt=\"diagram\""))
        assertTrue(sanitized.contains("width=\"640\""))
        assertTrue(sanitized.contains("height=\"480\""))

        val doc = buildEditorialNoteHtml(
            rawHtml = html,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings
        )
        assertFalse(
            "the rendered note document must not carry the authored src",
            doc.contains("src=")
        )
        assertTrue(doc.contains("data-attachment-key=\"ABCD1234\""))
        assertTrue(doc.contains("alt=\"diagram\""))
        assertTrue(doc.contains("width=\"640\""))
        assertTrue(doc.contains("height=\"480\""))
    }

    @Test
    fun unkeyedInlineDataImageSourceIsPreserved() {
        val html = """<img src="data:image/png;base64,iVBORw0KGgo=">"""

        val sanitized = sanitizeNoteHtml(html, strings = strings)
        assertTrue(
            "an unkeyed safe data:image src must keep its existing behaviour: $sanitized",
            sanitized.contains("src=\"data:image/png;base64,iVBORw0KGgo=\"")
        )

        val doc = buildEditorialNoteHtml(
            rawHtml = html,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings
        )
        assertTrue(doc.contains("src=\"data:image/png;base64,iVBORw0KGgo=\""))
    }

    @Test
    fun availableKeyedImageIsInlinedAsBitmapDataUriWithSafeAttributes() {
        val bytes = pngBytes(1, 1)
        val html =
            """<p>before</p><img alt="diagram" width="640" height="480" data-attachment-key="ABCD1234" src="data:image/png;base64,AA">"""
        val result = sanitizeNoteHtmlWithImages(
            rawHtml = html,
            strings = strings,
            inlineImages = mapOf("ABCD1234" to available("ABCD1234", bytes))
        )

        val payload = Base64.getEncoder().encodeToString(bytes)
        assertTrue(
            "the validated local bytes must become the source: ${result.html}",
            result.html.contains("src=\"data:image/png;base64,$payload\"")
        )
        assertTrue(result.html.contains("alt=\"diagram\""))
        assertTrue(result.html.contains("width=\"640\""))
        assertTrue(result.html.contains("height=\"480\""))
        assertTrue(result.html.contains("data-attachment-key=\"ABCD1234\""))
        assertFalse(
            "the authored data URI must be gone: ${result.html}",
            result.html.contains("src=\"data:image/png;base64,AA\"")
        )
        assertEquals(1, Regex("""src=""").findAll(result.html).count())
        assertEquals(listOf("ABCD1234"), result.referencedImageKeys)
        assertEquals(listOf("ABCD1234"), result.inlinedImageKeys)
        assertTrue(result.omittedImageKeys.isEmpty())
    }

    @Test
    fun allSupportedBitmapFormatsUseMagicBytesForTheDataUriMime() {
        val cases = listOf(
            ImageCase("PNGKEY01", pngBytes(1, 1), NoteImageMime.PNG, "data:image/png"),
            ImageCase("JPGKEY01", jpegBytes(3, 2), NoteImageMime.JPEG, "data:image/jpeg"),
            ImageCase("GIFKEY01", gifBytes(4, 5), NoteImageMime.GIF, "data:image/gif"),
            ImageCase("WEBKEY01", webpVp8xBytes(7, 8), NoteImageMime.WEBP, "data:image/webp")
        )
        val html = cases.joinToString("") {
            """<img alt="${it.key}" data-attachment-key="${it.key}">"""
        }
        val result = sanitizeNoteHtmlWithImages(
            rawHtml = html,
            strings = strings,
            inlineImages = cases.associate { it.key to available(it.key, it.bytes, it.mime) }
        )

        assertEquals(cases.map { it.key }, result.referencedImageKeys)
        assertEquals(cases.map { it.key }, result.inlinedImageKeys)
        assertTrue(result.omittedImageKeys.isEmpty())
        for (case in cases) {
            val payload = Base64.getEncoder().encodeToString(case.bytes)
            assertTrue(
                "${case.key} must use its magic-byte MIME: ${result.html}",
                result.html.contains("src=\"${case.dataUriPrefix};base64,$payload\"")
            )
        }
        assertEquals(4, Regex("""src=""").findAll(result.html).count())
    }

    @Test
    fun mismatchedMimeAndMaliciousBytesAreOmittedWithoutSource() {
        val cases = listOf(
            "MISMKEY1" to available("MISMKEY1", pngBytes(1, 1), NoteImageMime.JPEG),
            "SVGKEY01" to available(
                "SVGKEY01",
                """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>""".toByteArray(),
                NoteImageMime.PNG
            ),
            "HTMLKEY1" to available(
                "HTMLKEY1",
                """<html><body><script>alert(1)</script></body></html>""".toByteArray(),
                NoteImageMime.PNG
            ),
            "TRUNCKEY" to available("TRUNCKEY", pngBytes(1, 1).copyOfRange(0, 10), NoteImageMime.PNG),
            "BMPKEY01" to available("BMPKEY01", byteArrayOf(0x42, 0x4D) + ByteArray(40), NoteImageMime.PNG),
            "EMPTYKEY" to available("EMPTYKEY", ByteArray(0), NoteImageMime.PNG)
        )
        val html = cases.joinToString("") {
            """<img alt="${it.first}" width="10" height="20" data-attachment-key="${it.first}" src="data:image/png;base64,AA">"""
        }
        val result = sanitizeNoteHtmlWithImages(
            rawHtml = html,
            strings = strings,
            inlineImages = cases.toMap()
        )

        assertFalse("no authored or generated source may survive: ${result.html}", result.html.contains("src="))
        assertFalse(result.html.contains("data:image", ignoreCase = true))
        assertFalse(result.html.contains("alert(1)"))
        assertFalse(result.html.contains("<svg", ignoreCase = true))
        for ((key, _) in cases) {
            assertTrue(result.html.contains("alt=\"$key\""))
            assertTrue(result.html.contains("width=\"10\""))
            assertTrue(result.html.contains("height=\"20\""))
            assertTrue(result.html.contains("data-attachment-key=\"$key\""))
        }
        assertEquals(cases.map { it.first }, result.referencedImageKeys)
        assertTrue(result.inlinedImageKeys.isEmpty())
        assertEquals(cases.map { it.first }, result.omittedImageKeys)
    }

    @Test
    fun base64PayloadCannotInjectMarkupIntoTheSourceAttribute() {
        val tail = "\"><script>alert('x')</script><img src=x onerror=alert(1)>'&".toByteArray()
        val bytes = pngBytes(2, 2, tail)
        val result = sanitizeNoteHtmlWithImages(
            rawHtml = """<img alt="a&quot;b" data-attachment-key="SAFEKEY1">""",
            strings = strings,
            inlineImages = mapOf("SAFEKEY1" to available("SAFEKEY1", bytes))
        )

        val srcMatch = Regex("src=\"([^\"]*)\"").find(result.html)
        assertTrue("expected a source attribute: ${result.html}", srcMatch != null)
        val srcValue = srcMatch!!.groupValues[1]
        assertTrue(
            "the injected source must be a standard base64 bitmap data URI: $srcValue",
            Regex("""^data:image/png;base64,[A-Za-z0-9+/=]+$""").matches(srcValue)
        )
        assertArrayEquals(
            bytes,
            Base64.getDecoder().decode(srcValue.substringAfter("base64,"))
        )
        assertEquals(1, Regex("""src=""").findAll(result.html).count())
        assertFalse(result.html.contains("<script", ignoreCase = true))
        assertFalse(result.html.contains("onerror", ignoreCase = true))
        assertTrue(result.html.contains("alt=\"a&quot;b\""))
    }

    @Test
    fun missingUnavailableWrongKeyAndOversizedKeyLeaveSafePlaceholders() {
        val bytes = pngBytes(1, 1)
        val longKey = "A".repeat(65)
        val html = """
            <img alt="missing" width="100" height="50" data-attachment-key="MISSKEY1">
            <img alt="unavailable" data-attachment-key="DOWNKEY1">
            <img alt="mismatch" data-attachment-key="WRONGKEY">
            <img alt="toolong" data-attachment-key="$longKey" src="data:image/png;base64,AA">
        """.trimIndent()
        val inline = mapOf(
            "DOWNKEY1" to NoteImageLocalResult.Unavailable(
                "DOWNKEY1",
                NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND
            ),
            "WRONGKEY" to available("OTHERKEY", bytes)
        )
        val result = sanitizeNoteHtmlWithImages(
            rawHtml = html,
            strings = strings,
            inlineImages = inline
        )

        assertFalse("no placeholder may carry a source: ${result.html}", result.html.contains("src="))
        assertTrue(result.html.contains("alt=\"missing\""))
        assertTrue(result.html.contains("width=\"100\""))
        assertTrue(result.html.contains("height=\"50\""))
        for (key in listOf("MISSKEY1", "DOWNKEY1", "WRONGKEY", longKey)) {
            assertTrue(result.html.contains("data-attachment-key=\"$key\""))
        }
        assertEquals(listOf("MISSKEY1", "DOWNKEY1", "WRONGKEY"), result.referencedImageKeys)
        assertTrue(result.inlinedImageKeys.isEmpty())
        assertEquals(listOf("MISSKEY1", "DOWNKEY1", "WRONGKEY", longKey), result.omittedImageKeys)
    }

    @Test
    fun singleImageLimitsSkipOnlyThatImageAndKeepLaterImages() {
        val bigBytes = pngBytes(1, 1, ByteArray(40))
        val bigPixels = pngBytes(5, 5)
        val good = pngBytes(2, 2)
        val inline = mapOf(
            "BIGBYTES" to available("BIGBYTES", bigBytes, NoteImageMime.PNG, 1, 1),
            "BIGPIXEL" to available("BIGPIXEL", bigPixels, NoteImageMime.PNG, 5, 5),
            "GOODKEY1" to available("GOODKEY1", good, NoteImageMime.PNG, 2, 2)
        )
        val html =
            """<img data-attachment-key="BIGBYTES"><img data-attachment-key="BIGPIXEL"><img data-attachment-key="GOODKEY1">"""
        val result = sanitizeNoteHtmlWithImages(
            rawHtml = html,
            strings = strings,
            inlineImages = inline,
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 50L,
                maxTotalBytes = 1000L,
                maxPixelsPerImage = 16L,
                maxTotalPixels = 1000L,
                maxImages = 5
            )
        )

        val payload = Base64.getEncoder().encodeToString(good)
        assertEquals(1, Regex("""src=""").findAll(result.html).count())
        assertTrue(result.html.contains("src=\"data:image/png;base64,$payload\""))
        assertEquals(listOf("BIGBYTES", "BIGPIXEL", "GOODKEY1"), result.referencedImageKeys)
        assertEquals(listOf("GOODKEY1"), result.inlinedImageKeys)
        assertEquals(listOf("BIGBYTES", "BIGPIXEL"), result.omittedImageKeys)
    }

    @Test
    fun totalBudgetsExhaustRemainingImagesAndDuplicatesCountEachOccurrence() {
        val png = pngBytes(1, 1)
        val inline = mapOf(
            "KEYA0001" to available("KEYA0001", png),
            "KEYB0002" to available("KEYB0002", png)
        )

        val byteHtml =
            """<img data-attachment-key="KEYA0001"><img data-attachment-key="KEYA0001"><img data-attachment-key="KEYB0002">"""
        val byteResult = sanitizeNoteHtmlWithImages(
            rawHtml = byteHtml,
            strings = strings,
            inlineImages = inline,
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 40L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 1000L,
                maxImages = 10
            )
        )
        assertEquals(1, Regex("""src=""").findAll(byteResult.html).count())
        assertEquals(listOf("KEYA0001", "KEYB0002"), byteResult.referencedImageKeys)
        assertEquals(listOf("KEYA0001"), byteResult.inlinedImageKeys)
        assertEquals(listOf("KEYA0001", "KEYB0002"), byteResult.omittedImageKeys)

        val manyHtml =
            """<img data-attachment-key="KEYA0001"><img data-attachment-key="KEYB0002"><img data-attachment-key="KEYA0001">"""
        val countResult = sanitizeNoteHtmlWithImages(
            rawHtml = manyHtml,
            strings = strings,
            inlineImages = inline,
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 1000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 1000L,
                maxImages = 2
            )
        )
        assertEquals(2, Regex("""src=""").findAll(countResult.html).count())
        assertEquals(listOf("KEYA0001", "KEYB0002"), countResult.referencedImageKeys)
        assertEquals(listOf("KEYA0001", "KEYB0002"), countResult.inlinedImageKeys)
        assertEquals(listOf("KEYA0001"), countResult.omittedImageKeys)

        val fourPx = pngBytes(4, 4)
        val onePx = pngBytes(1, 1)
        val pixelInline = mapOf(
            "PIXA0001" to available("PIXA0001", fourPx, NoteImageMime.PNG, 4, 4),
            "PIXB0002" to available("PIXB0002", fourPx, NoteImageMime.PNG, 4, 4),
            "PIXC0003" to available("PIXC0003", onePx, NoteImageMime.PNG, 1, 1)
        )
        val pixelHtml =
            """<img data-attachment-key="PIXA0001"><img data-attachment-key="PIXB0002"><img data-attachment-key="PIXC0003">"""
        val pixelResult = sanitizeNoteHtmlWithImages(
            rawHtml = pixelHtml,
            strings = strings,
            inlineImages = pixelInline,
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 1000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 20L,
                maxImages = 10
            )
        )
        assertEquals(1, Regex("""src=""").findAll(pixelResult.html).count())
        assertEquals(listOf("PIXA0001", "PIXB0002", "PIXC0003"), pixelResult.referencedImageKeys)
        assertEquals(listOf("PIXA0001"), pixelResult.inlinedImageKeys)
        assertEquals(listOf("PIXB0002", "PIXC0003"), pixelResult.omittedImageKeys)
    }

    @Test
    fun hugePixelProductIsRejectedWithoutIntegerOverflow() {
        val huge = pngBytes(65_536, 65_537)
        val good = pngBytes(1, 1)
        val inline = mapOf(
            "HUGEKEY1" to available("HUGEKEY1", huge, NoteImageMime.PNG, 65_536, 65_537),
            "GOODKEY1" to available("GOODKEY1", good)
        )
        val result = sanitizeNoteHtmlWithImages(
            rawHtml = """<img data-attachment-key="HUGEKEY1"><img data-attachment-key="GOODKEY1">""",
            strings = strings,
            inlineImages = inline
        )

        assertEquals(1, Regex("""src=""").findAll(result.html).count())
        assertTrue(result.html.contains("src=\"data:image/png;base64,${Base64.getEncoder().encodeToString(good)}\""))
        assertEquals(listOf("HUGEKEY1", "GOODKEY1"), result.referencedImageKeys)
        assertEquals(listOf("GOODKEY1"), result.inlinedImageKeys)
        assertEquals(listOf("HUGEKEY1"), result.omittedImageKeys)
    }

    @Test
    fun oversizedRawHtmlNeverInlinesImagesAndKeepsPlainTextFallback() {
        val raw = """<img data-attachment-key="ABCD1234">""" + "a".repeat(MAX_NOTE_HTML_SANITIZE_CHARS)
        val result = sanitizeNoteHtmlWithImages(
            rawHtml = raw,
            strings = strings,
            inlineImages = mapOf("ABCD1234" to available("ABCD1234", pngBytes(1, 1)))
        )

        assertTrue(result.html.isNotEmpty())
        assertFalse(result.html.contains("data:image"))
        assertFalse(result.html.contains("src="))
        assertTrue(result.referencedImageKeys.isEmpty())
        assertTrue(result.inlinedImageKeys.isEmpty())
        assertTrue(result.omittedImageKeys.isEmpty())
        assertEquals(sanitizeNoteHtml(raw, strings = strings), result.html)
    }

    @Test
    fun editorialCspStaysStrictAndHostileSourcesRemainBlocked() {
        val bytes = pngBytes(1, 1)
        val html = """
            <img alt="local" data-attachment-key="GOODKEY1" src="https://evil.example/x.png">
            <img src="https://evil.example/pixel.png" onerror="evil()">
            <img src="data:image/svg+xml;base64,PHN2Zz4=">
            <a href="javascript:alert(1)">x</a>
        """.trimIndent()
        val document = buildEditorialNoteHtml(
            rawHtml = html,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings,
            inlineImages = mapOf("GOODKEY1" to available("GOODKEY1", bytes))
        )

        val expectedCsp =
            "default-src 'none'; img-src data:; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'; frame-src 'none'; object-src 'none'"
        assertTrue(
            document.contains("<meta http-equiv=\"Content-Security-Policy\" content=\"$expectedCsp\" />")
        )
        assertTrue(document.contains("data:image/png;base64,"))
        assertFalse(document.contains("evil.example"))
        assertFalse(document.contains("onerror"))
        assertFalse(document.contains("javascript:", ignoreCase = true))
        assertFalse(document.contains("data:image/svg", ignoreCase = true))
        assertFalse(document.contains("img-src https"))
        assertFalse(document.contains("img-src 'self'"))
        assertEquals(1, Regex("""src=""").findAll(document).count())
    }

    @Test
    fun largeInlinedPayloadDoesNotFlipDocumentLanguage() {
        val largePng = pngBytes(1, 1, ByteArray(40_000))
        val html = """<p>中文正文内容。</p><img alt="chart" data-attachment-key="LANGKEY1">"""
        val document = buildEditorialNoteHtml(
            rawHtml = html,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            systemLocale = Locale.US,
            strings = strings,
            inlineImages = mapOf("LANGKEY1" to available("LANGKEY1", largePng))
        )

        assertTrue(document.contains("<html lang=\"zh-CN\">"))
        assertTrue(document.contains("src=\"data:image/png;base64,"))
    }

    private data class ImageCase(
        val key: String,
        val bytes: ByteArray,
        val mime: NoteImageMime,
        val dataUriPrefix: String
    )

    private companion object {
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

        fun jpegBytes(width: Int, height: Int): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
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

        fun webpVp8xBytes(width: Int, height: Int): ByteArray {
            val out = ByteArray(30)
            "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
            writeU32Le(out, 4, 22L)
            "WEBP".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
            "VP8X".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
            writeU32Le(out, 16, 10L)
            val w = width - 1
            val h = height - 1
            out[24] = (w and 0xFF).toByte()
            out[25] = ((w shr 8) and 0xFF).toByte()
            out[26] = ((w shr 16) and 0xFF).toByte()
            out[27] = (h and 0xFF).toByte()
            out[28] = ((h shr 8) and 0xFF).toByte()
            out[29] = ((h shr 16) and 0xFF).toByte()
            return out
        }

        fun writeU32Le(target: ByteArray, offset: Int, value: Long) {
            target[offset] = (value and 0xFF).toByte()
            target[offset + 1] = ((value shr 8) and 0xFF).toByte()
            target[offset + 2] = ((value shr 16) and 0xFF).toByte()
            target[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
    }
}
