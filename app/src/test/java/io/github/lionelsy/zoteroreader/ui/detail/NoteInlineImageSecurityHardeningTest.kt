package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Locale

/**
 * JVM behaviour tests for the N5 note inline image security boundaries.
 *
 * Attack model: hostile synced note HTML controls `data-attachment-key` values and authored
 * `data:image` URIs. Any image carrying a `data-attachment-key` attribute must lose its authored
 * source regardless of whether the key is valid, entity-encoded, empty or malformed. Authored
 * unkeyed data URIs must be capped and validated by magic bytes, MIME, dimensions and the shared
 * inline image budgets before reaching the WebView. The main-frame network gate must not become
 * an allow-all for arbitrary URLs.
 */
class NoteInlineImageSecurityHardeningTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun malformedKeyedImageDropsAuthoredSourceAndNeverBecomesUnkeyed() {
        val authoredSrc = "data:image/png;base64,iVBORw0KGgo="
        val cases = listOf(
            "hyphenated key" to
                """<img alt="bad" data-attachment-key="BAD-KEY" src="$authoredSrc">""",
            "whitespace key" to
                """<img alt="space" data-attachment-key="ABCD 1234" src="$authoredSrc">""",
            "leading whitespace key" to
                """<img alt="lead" data-attachment-key=" ABCD1234" src="$authoredSrc">""",
            "empty value key" to
                """<img alt="empty" data-attachment-key="" src="$authoredSrc">""",
            "boolean key" to
                """<img alt="boolean" data-attachment-key src="$authoredSrc">""",
            "entity-encoded key" to
                """<img alt="entity" data-attachment-key="&#65;BCD1234" src="$authoredSrc">"""
        )

        for ((name, html) in cases) {
            val result = sanitizeNoteHtmlWithImages(rawHtml = html, strings = strings)
            assertFalse(
                "$name: an image carrying data-attachment-key must drop its authored src: ${result.html}",
                result.html.contains("src=")
            )
            assertFalse(
                "$name: no authored data:image may survive: ${result.html}",
                result.html.contains("data:image", ignoreCase = true)
            )
            assertTrue(
                "$name: a malformed key must not be offered as a referenced attachment key: ${result.referencedImageKeys}",
                result.referencedImageKeys.isEmpty()
            )
            assertTrue(
                "$name: nothing may be inlined for a malformed key: ${result.inlinedImageKeys}",
                result.inlinedImageKeys.isEmpty()
            )

            val singleDocument = buildEditorialNoteHtml(
                rawHtml = html,
                isDarkTheme = false,
                isCompactPreview = false,
                usePaperBackground = true,
                systemLocale = Locale.US,
                strings = strings
            )
            assertFalse(
                "$name: editorial output must not keep the authored source",
                singleDocument.contains("src=")
            )
            assertFalse(
                "$name: editorial output must not carry any image data URI",
                singleDocument.contains("data:image", ignoreCase = true)
            )
            val label = strings[R.string.reader_note_inline_image_unavailable_placeholder]
            assertTrue(
                "$name: editorial output must show the safe fallback placeholder: $singleDocument",
                singleDocument.contains("class=\"zoterood-note-image-fallback\"") &&
                    singleDocument.contains(label)
            )
        }

        // Generated fallback copy is not author text: it must not flip language detection or
        // leak any malformed key into the rendered document.
        val combined = buildString {
            append("<p>OK</p>")
            for ((_, html) in cases) append(html)
        }
        val document = buildEditorialNoteHtml(
            rawHtml = combined,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            systemLocale = Locale.US,
            strings = strings
        )
        assertFalse(
            "editorial output must not keep any authored image source: $document",
            document.contains("src=")
        )
        assertFalse(
            "editorial output must not carry data:image: $document",
            document.contains("data:image", ignoreCase = true)
        )
        val fallbackLabel = strings[R.string.reader_note_inline_image_unavailable_placeholder]
        assertEquals(
            "every malformed keyed image must become one safe fallback block",
            cases.size,
            Regex("class=\"zoterood-note-image-fallback\"").findAll(document).count()
        )
        assertEquals(
            "every fallback block must carry the localized unavailable label",
            cases.size,
            Regex(Regex.escape(fallbackLabel)).findAll(document).count()
        )
        assertTrue(
            "generated fallback copy must not flip a Latin note to Chinese: $document",
            document.contains("<html lang=\"en\">")
        )
        assertFalse("a malformed key must not leak into the document", document.contains("BAD-KEY"))
        assertFalse("an entity-encoded key must not leak into the document", document.contains("&#65;"))
    }

    @Test
    fun authoredDataImageUriIsValidatedAgainstMagicBytesPixelAndByteBudgets() {
        val oneByOne = pngBytes(1, 1)
        val oneByOnePayload = Base64.getEncoder().encodeToString(oneByOne)

        val validResult = sanitizeNoteHtmlWithImages(
            rawHtml = """<img alt="ok" src="${dataUri("image/png", oneByOne)}">""",
            strings = strings
        )
        assertTrue(
            "a valid small PNG data URI must remain usable: ${validResult.html}",
            validResult.html.contains("src=\"data:image/png;base64,$oneByOnePayload\"")
        )
        assertEquals(1, Regex("""src=""").findAll(validResult.html).count())

        // Regression fixture: the tiny 8-byte PNG signature stays accepted.
        val legacySignature = "iVBORw0KGgo="
        val legacyResult = sanitizeNoteHtmlWithImages(
            rawHtml = """<img src="data:image/png;base64,$legacySignature">""",
            strings = strings
        )
        assertTrue(
            "the tiny PNG signature fixture must stay accepted: ${legacyResult.html}",
            legacyResult.html.contains("src=\"data:image/png;base64,$legacySignature\"")
        )

        val svgBytes = """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>"""
            .toByteArray(Charsets.UTF_8)
        val htmlBytes = """<html><body><script>alert(1)</script></body></html>"""
            .toByteArray(Charsets.UTF_8)
        val avifBytes = "ftypavif".toByteArray(Charsets.US_ASCII) + ByteArray(8)

        val rejectedCases = listOf(
            "oversized PNG header" to
                """<img src="${dataUri("image/png", pngBytes(65_535, 65_535))}">""",
            "oversized GIF header" to
                """<img src="${dataUri("image/gif", gifBytes(65_535, 65_535))}">""",
            "oversized JPEG header" to
                """<img src="${dataUri("image/jpeg", jpegBytes(65_535, 65_535))}">""",
            "SVG bytes masquerading as PNG" to
                """<img src="${dataUri("image/png", svgBytes)}">""",
            "HTML bytes masquerading as PNG" to
                """<img src="${dataUri("image/png", htmlBytes)}">""",
            "unsupported AVIF MIME" to
                """<img src="${dataUri("image/avif", avifBytes)}">""",
            "SVG MIME" to
                """<img src="data:image/svg+xml;base64,PHN2Zz4=">"""
        )
        for ((name, html) in rejectedCases) {
            val result = sanitizeNoteHtmlWithImages(rawHtml = html, strings = strings)
            assertFalse("$name must be rejected without src=: ${result.html}", result.html.contains("src="))
            assertFalse(
                "$name must not emit a data:image source: ${result.html}",
                result.html.contains("data:image", ignoreCase = true)
            )
        }

        val bigBytes = pngBytes(1, 1, ByteArray(40))
        val byteResult = sanitizeNoteHtmlWithImages(
            rawHtml = """<img src="${dataUri("image/png", bigBytes)}">""",
            strings = strings,
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 40L,
                maxTotalBytes = 10_000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 10_000L,
                maxImages = 10
            )
        )
        assertFalse(
            "an authored image above maxBytesPerImage must be rejected: ${byteResult.html}",
            byteResult.html.contains("src=")
        )
        assertFalse(byteResult.html.contains("data:image", ignoreCase = true))

        val firstBytes = pngBytes(1, 1)
        val secondBytes = pngBytes(1, 2)
        val firstPayload = Base64.getEncoder().encodeToString(firstBytes)
        val secondPayload = Base64.getEncoder().encodeToString(secondBytes)
        val twoSmallHtml =
            """<img alt="first" src="${dataUri("image/png", firstBytes)}">""" +
                """<img alt="second" src="${dataUri("image/png", secondBytes)}">"""

        fun assertOnlyFirstSurvives(name: String, limits: NoteImageInlineLimits) {
            val result = sanitizeNoteHtmlWithImages(
                rawHtml = twoSmallHtml,
                strings = strings,
                imageLimits = limits
            )
            assertTrue(
                "$name: the first image should still fit: ${result.html}",
                result.html.contains("src=\"data:image/png;base64,$firstPayload\"")
            )
            assertFalse(
                "$name: the second image must not keep its authored source: ${result.html}",
                result.html.contains(secondPayload)
            )
            assertFalse(
                "$name: the rejected table must stay source-less: ${result.html}",
                result.html.contains("alt=\"second\" src=")
            )
            assertEquals(
                "$name: only the first image may carry a src: ${result.html}",
                1,
                Regex("""src=""").findAll(result.html).count()
            )
        }

        assertOnlyFirstSurvives(
            "maxImages budget",
            NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 1_000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 1_000L,
                maxImages = 1
            )
        )
        assertOnlyFirstSurvives(
            "maxTotalBytes budget",
            NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 40L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 1_000L,
                maxImages = 10
            )
        )

        val fourByFour = pngBytes(4, 4)
        val twoByEight = pngBytes(2, 8)
        val fourByFourPayload = Base64.getEncoder().encodeToString(fourByFour)
        val twoByEightPayload = Base64.getEncoder().encodeToString(twoByEight)
        val twoPixelHtml =
            """<img alt="first" src="${dataUri("image/png", fourByFour)}">""" +
                """<img alt="second" src="${dataUri("image/png", twoByEight)}">"""
        val pixelResult = sanitizeNoteHtmlWithImages(
            rawHtml = twoPixelHtml,
            strings = strings,
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 1_000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 20L,
                maxImages = 10
            )
        )
        assertTrue(
            "maxTotalPixels: the first 16-pixel image should fit: ${pixelResult.html}",
            pixelResult.html.contains("src=\"data:image/png;base64,$fourByFourPayload\"")
        )
        assertFalse(
            "maxTotalPixels: the second image must not keep its source: ${pixelResult.html}",
            pixelResult.html.contains(twoByEightPayload)
        )
        assertEquals(1, Regex("""src=""").findAll(pixelResult.html).count())

        val exhaustedCases = listOf(
            "maxImages=0" to NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 1_000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 1_000L,
                maxImages = 0
            ),
            "maxTotalBytes below the first image" to NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 10L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 1_000L,
                maxImages = 10
            ),
            "maxTotalPixels below the first image" to NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 1_000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 8L,
                maxImages = 10
            )
        )
        for ((name, limits) in exhaustedCases) {
            val result = sanitizeNoteHtmlWithImages(
                rawHtml = twoPixelHtml,
                strings = strings,
                imageLimits = limits
            )
            assertFalse("$name: no authored image may keep src=: ${result.html}", result.html.contains("src="))
            assertFalse(
                "$name: no authored image may emit data:image: ${result.html}",
                result.html.contains("data:image", ignoreCase = true)
            )
        }

        // Authored data URIs share the same per-render budget as keyed local images.
        val keyedResult = sanitizeNoteHtmlWithImages(
            rawHtml = """<img alt="keyed" data-attachment-key="ABCD1234">""" +
                """<img alt="authored" src="${dataUri("image/png", oneByOne)}">""",
            strings = strings,
            inlineImages = mapOf("ABCD1234" to available("ABCD1234", oneByOne)),
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 1_000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 1_000L,
                maxImages = 1
            )
        )
        assertTrue(
            "the keyed image should consume the single image slot: ${keyedResult.html}",
            keyedResult.html.contains("src=\"data:image/png;base64,$oneByOnePayload\"")
        )
        assertFalse(
            "the authored image must not bypass the shared image budget: ${keyedResult.html}",
            keyedResult.html.contains("alt=\"authored\" src=")
        )
        assertEquals(1, Regex("""src=""").findAll(keyedResult.html).count())
    }

    @Test
    fun mainFrameSubresourceGateDoesNotAllowArbitraryUrls() {
        val blockedMainFrameUrls = listOf(
            "https://evil.example/",
            "http://evil.example/note",
            "file:///sdcard/a.png",
            "content://x/y",
            "javascript:alert(1)",
            "data:image/svg+xml;base64,PHN2Zz4=",
            "https://zoterood.local.evil/",
            "https://zoterood.local:443/",
            "https://user@zoterood.local/",
            "https://zoterood.local\\@evil.example/"
        )
        for (url in blockedMainFrameUrls) {
            assertFalse(
                "the main-frame gate must not allow $url",
                shouldAllowNoteSubresource(url, isForMainFrame = true)
            )
        }

        val allowedMainFrameUrls = listOf(
            "about:blank",
            "data:text/html;charset=utf-8;base64,PGh0bWw+",
            "https://zoterood.local/",
            "https://zoterood.local/#section"
        )
        for (url in allowedMainFrameUrls) {
            assertTrue(
                "the app-generated main frame must stay allowed: $url",
                shouldAllowNoteSubresource(url, isForMainFrame = true)
            )
        }

        // Existing subresource contract is unchanged.
        assertTrue(shouldAllowNoteSubresource("data:image/png;base64,iVBORw0KGgo=", isForMainFrame = false))
        assertFalse(shouldAllowNoteSubresource("data:image/svg+xml;base64,PHN2Zz4=", isForMainFrame = false))
        assertFalse(shouldAllowNoteSubresource("https://evil.example/px.gif", isForMainFrame = false))
        assertFalse(shouldAllowNoteSubresource("file:///sdcard/secret.pdf", isForMainFrame = false))
    }

    private fun dataUri(mime: String, bytes: ByteArray): String =
        "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}"

    private fun available(key: String, bytes: ByteArray): NoteImageLocalResult.Available =
        NoteImageLocalResult.Available(
            attachmentKey = key,
            source = NoteImageLocalSource.DIRECT_MIRROR,
            mimeType = NoteImageMime.PNG,
            bytes = bytes,
            width = 1,
            height = 1
        )

    private fun pngBytes(width: Int, height: Int, suffix: ByteArray = ByteArray(0)): ByteArray {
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

    private fun jpegBytes(width: Int, height: Int): ByteArray {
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

    private fun gifBytes(width: Int, height: Int): ByteArray = ByteArray(13).apply {
        "GIF89a".toByteArray(Charsets.US_ASCII).copyInto(this, 0)
        this[6] = (width and 0xFF).toByte()
        this[7] = ((width shr 8) and 0xFF).toByte()
        this[8] = (height and 0xFF).toByte()
        this[9] = ((height shr 8) and 0xFF).toByte()
    }
}
