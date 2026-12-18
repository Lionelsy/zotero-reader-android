package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    private val english = EnglishTestStrings()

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

    @Test
    fun largeUnkeyedInlinedDataUriDoesNotFlipDocumentLanguage() {
        val largePng = pngBytes(1, 1, ByteArray(40_000))
        val dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(largePng)

        val html = """<p>中文正文内容。</p><img alt="chart" src="$dataUri">"""
        val document = buildEditorialNoteHtml(
            rawHtml = html,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            systemLocale = Locale.US,
            strings = strings
        )
        assertTrue(document.contains("<html lang=\"zh-CN\">"))
        assertTrue(document.contains("src=\"$dataUri\""))

        // A huge unkeyed data URI that leads the note must not hide the Chinese prose after it.
        val leadingHtml = """<img alt="chart" src="$dataUri"><p>中文正文内容。</p>"""
        val leadingDocument = buildEditorialNoteHtml(
            rawHtml = leadingHtml,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            systemLocale = Locale.US,
            strings = strings
        )
        assertTrue(leadingDocument.contains("<html lang=\"zh-CN\">"))
        assertTrue(leadingDocument.contains("src=\"$dataUri\""))

        // When a keyed image switches language detection to the sanitized raw HTML, an unkeyed
        // large data URI in the same note must not flip the language either.
        val mixedHtml =
            """<p>中文正文内容。</p><img alt="chart" src="$dataUri"><img data-attachment-key="LANGKEY1">"""
        val mixedDocument = buildEditorialNoteHtml(
            rawHtml = mixedHtml,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            systemLocale = Locale.US,
            strings = strings,
            inlineImages = mapOf("LANGKEY1" to available("LANGKEY1", pngBytes(1, 1)))
        )
        assertTrue(mixedDocument.contains("<html lang=\"zh-CN\">"))
        assertTrue(mixedDocument.contains("src=\"data:image/png;base64,"))
        assertTrue(mixedDocument.contains("data-attachment-key=\"LANGKEY1\""))
    }

    @Test
    fun unavailableAndOversizedFallbackCopyExistsInChineseAndEnglish() {
        val zh = strings.stringByName()
        val en = english.stringByName()
        val zhUnavailable = requiredCopy(zh, UNAVAILABLE_COPY_KEY)
        val zhOversized = requiredCopy(zh, OVERSIZED_COPY_KEY)
        val enUnavailable = requiredCopy(en, UNAVAILABLE_COPY_KEY)
        val enOversized = requiredCopy(en, OVERSIZED_COPY_KEY)

        assertEquals("图片不可用", zhUnavailable)
        assertEquals("图片超出显示限制", zhOversized)
        assertEquals("Image unavailable", enUnavailable)
        assertEquals("Image exceeds display limit", enOversized)

        val hasChineseOrFullwidth = { text: String ->
            text.any { ch ->
                ch.code in 0x4E00..0x9FFF ||
                    ch.code in 0x3000..0x303F ||
                    ch.code in 0xFF00..0xFFEF
            }
        }
        assertFalse(
            "English fallback copy must not contain Chinese or fullwidth text: $enUnavailable",
            hasChineseOrFullwidth(enUnavailable)
        )
        assertFalse(
            "English fallback copy must not contain Chinese or fullwidth text: $enOversized",
            hasChineseOrFullwidth(enOversized)
        )
    }

    @Test
    fun sanitizeNoteHtmlStaysConvergentAndBareWhileEditorialDocumentShowsFallback() {
        val raw =
            """<p>Intro</p><img alt="Figure 1" width="40" height="30" data-attachment-key="ABCD1234" src="https://evil.example/x.png">"""
        val first = sanitizeNoteHtml(raw, strings = strings)
        assertFalse(
            "sanitizeNoteHtml must not emit the editorial fallback wrapper: $first",
            first.contains("zoterood-note-image-fallback")
        )
        assertEquals(
            "sanitizeNoteHtml must converge in one pass",
            first,
            sanitizeNoteHtml(first, strings = strings)
        )
        assertFalse("a keyed image must drop the authored source: $first", first.contains("src="))
        assertTrue(first.contains("data-attachment-key=\"ABCD1234\""))
        assertTrue(first.contains("alt=\"Figure 1\""))
        assertTrue(first.contains("width=\"40\""))
        assertTrue(first.contains("height=\"30\""))

        val label = requiredCopy(strings.stringByName(), UNAVAILABLE_COPY_KEY)
        val document = buildEditorial(
            rawHtml = raw,
            inlineImages = mapOf(
                "ABCD1234" to NoteImageLocalResult.Unavailable(
                    "ABCD1234",
                    NoteImageUnavailableReason.MISSING_ATTACHMENT
                )
            )
        )
        assertTrue(
            "the editorial document must wrap the omitted image in a fallback: $document",
            document.contains("class=\"zoterood-note-image-fallback\"")
        )
        assertTrue(
            "the editorial document must show the localized unavailable copy: $document",
            document.contains(label)
        )
        assertFalse("the editorial document must not keep the authored source", document.contains("src="))
        assertFalse(document.contains("evil.example"))
    }

    @Test
    fun everyUnavailableReasonMapsToTheRightLocalizedPlaceholder() {
        val zh = strings.stringByName()
        val unavailableLabel = requiredCopy(zh, UNAVAILABLE_COPY_KEY)
        val oversizedLabel = requiredCopy(zh, OVERSIZED_COPY_KEY)
        val oversizedReasons = setOf(
            NoteImageUnavailableReason.IMAGE_TOO_LARGE,
            NoteImageUnavailableReason.IMAGE_TOO_MANY_PIXELS,
            NoteImageUnavailableReason.TOTAL_BYTES_EXCEEDED,
            NoteImageUnavailableReason.TOO_MANY_IMAGES
        )
        val allReasons = NoteImageUnavailableReason.values().toSet()
        assertTrue(allReasons.containsAll(oversizedReasons))
        assertTrue("expected at least one non-oversized reason", allReasons.any { it !in oversizedReasons })

        for (reason in allReasons) {
            val key = "FALLBK01"
            val raw = """<img alt="Figure 1" width="40" height="30" data-attachment-key="$key">"""
            val document = buildEditorial(
                rawHtml = raw,
                inlineImages = mapOf(key to NoteImageLocalResult.Unavailable(key, reason))
            )
            val expected = if (reason in oversizedReasons) oversizedLabel else unavailableLabel
            val other = if (reason in oversizedReasons) unavailableLabel else oversizedLabel

            assertTrue(
                "$reason must render a fallback wrapper: $document",
                document.contains("class=\"zoterood-note-image-fallback\"")
            )
            assertTrue("$reason must show \"$expected\": $document", document.contains(expected))
            assertFalse("$reason must not show \"$other\": $document", document.contains(other))
            assertFalse("$reason must not render any image source", document.contains("src="))
            assertFalse("$reason must not inline image data", document.contains("data:image"))
            val blocks = placeholderBlocks(document)
            assertEquals("$reason must render one fallback per occurrence", 1, blocks.size)
            assertPlaceholderBlock(
                blocks[0],
                expected,
                alt = "Figure 1",
                width = "40",
                height = "30",
                key = key
            )
            assertFalse(
                "$reason visible text must not leak the attachment key",
                visibleText(blocks[0]).contains(key)
            )
        }
    }

    @Test
    fun decodeFailuresAndMalformedImagesShowUnavailablePlaceholderWithoutSource() {
        val unavailableLabel = requiredCopy(strings.stringByName(), UNAVAILABLE_COPY_KEY)
        val cases: List<Pair<String, NoteImageLocalResult.Available>> = listOf(
            "EMPTY001" to available("EMPTY001", ByteArray(0)),
            "TRUNC001" to available("TRUNC001", pngBytes(1, 1).copyOfRange(0, 10)),
            "MISMKEY1" to available("MISMKEY1", pngBytes(1, 1), NoteImageMime.JPEG),
            "SVGKEY01" to available(
                "SVGKEY01",
                """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>""".toByteArray()
            ),
            "HTMLKEY1" to available(
                "HTMLKEY1",
                """<html><body><script>alert(1)</script></body></html>""".toByteArray()
            ),
            "ZEROW001" to available("ZEROW001", pngBytes(0, 5)),
            "ZEROH001" to available("ZEROH001", pngBytes(5, 0)),
            "TEXTBYT1" to available("TEXTBYT1", "not an image".toByteArray())
        )
        val raw = cases.joinToString("") { (key, _) ->
            """<img alt="alt-$key" width="10" height="20" data-attachment-key="$key" src="data:image/png;base64,AA">"""
        }
        val document = buildEditorial(rawHtml = raw, inlineImages = cases.toMap())

        assertFalse("no authored or generated source may survive", document.contains("src="))
        assertFalse(document.contains("data:image", ignoreCase = true))
        assertFalse(document.contains("alert(1)"))
        assertFalse(document.contains("<svg", ignoreCase = true))
        val blocks = placeholderBlocks(document)
        assertEquals(
            "every malformed image must get an unavailable placeholder",
            cases.size,
            blocks.size
        )
        for ((key, _) in cases) {
            val block = blocks.single { it.contains("data-attachment-key=\"$key\"") }
            assertPlaceholderBlock(
                block,
                unavailableLabel,
                alt = "alt-$key",
                width = "10",
                height = "20",
                key = key
            )
        }
    }

    @Test
    fun singleAndTotalLimitsShowOversizedPlaceholderAndKeepAlt() {
        val zh = strings.stringByName()
        val unavailableLabel = requiredCopy(zh, UNAVAILABLE_COPY_KEY)
        val oversizedLabel = requiredCopy(zh, OVERSIZED_COPY_KEY)
        val pngOne = pngBytes(1, 1)
        val payload = Base64.getEncoder().encodeToString(pngOne)

        val singleDocument = buildEditorial(
            rawHtml = """
                <img alt="big-bytes" width="51" height="52" data-attachment-key="BIGBYTES">
                <img alt="big-pixels" width="53" height="54" data-attachment-key="BIGPIXEL">
            """.trimIndent(),
            inlineImages = mapOf(
                "BIGBYTES" to available("BIGBYTES", pngBytes(1, 1, ByteArray(40)), NoteImageMime.PNG, 1, 1),
                "BIGPIXEL" to available("BIGPIXEL", pngBytes(5, 5), NoteImageMime.PNG, 5, 5)
            ),
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 50L,
                maxTotalBytes = 100_000L,
                maxPixelsPerImage = 16L,
                maxTotalPixels = 100_000L,
                maxImages = 10
            )
        )
        assertFalse(singleDocument.contains("src="))
        assertFalse(singleDocument.contains("data:image"))
        assertFalse(singleDocument.contains(unavailableLabel))
        val singleBlocks = placeholderBlocks(singleDocument)
        assertEquals("both per-image limit violations need placeholders", 2, singleBlocks.size)
        assertPlaceholderBlock(
            singleBlocks.single { it.contains("alt=\"big-bytes\"") },
            oversizedLabel,
            alt = "big-bytes",
            width = "51",
            height = "52",
            key = "BIGBYTES"
        )
        assertPlaceholderBlock(
            singleBlocks.single { it.contains("alt=\"big-pixels\"") },
            oversizedLabel,
            alt = "big-pixels",
            width = "53",
            height = "54",
            key = "BIGPIXEL"
        )

        val totalBytesDocument = buildEditorial(
            rawHtml = """
                <img alt="byte-first" width="11" height="12" data-attachment-key="TOTBYT01">
                <img alt="byte-second" width="13" height="14" data-attachment-key="TOTBYT01">
            """.trimIndent(),
            inlineImages = mapOf("TOTBYT01" to available("TOTBYT01", pngOne)),
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 40L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 1000L,
                maxImages = 10
            )
        )
        assertEquals(1, Regex("""src=""").findAll(totalBytesDocument).count())
        assertTrue(totalBytesDocument.contains("src=\"data:image/png;base64,$payload\""))
        val totalBytesBlocks = placeholderBlocks(totalBytesDocument)
        assertEquals(1, totalBytesBlocks.size)
        assertPlaceholderBlock(
            totalBytesBlocks[0],
            oversizedLabel,
            alt = "byte-second",
            width = "13",
            height = "14",
            key = "TOTBYT01"
        )
        assertFalse(totalBytesBlocks[0].contains("alt=\"byte-first\""))

        val fourPx = pngBytes(4, 4)
        val totalPixelsDocument = buildEditorial(
            rawHtml = """
                <img alt="pix-first" width="21" height="22" data-attachment-key="PIXA0001">
                <img alt="pix-second" width="23" height="24" data-attachment-key="PIXB0002">
                <img alt="pix-third" width="25" height="26" data-attachment-key="PIXC0003">
            """.trimIndent(),
            inlineImages = mapOf(
                "PIXA0001" to available("PIXA0001", fourPx, NoteImageMime.PNG, 4, 4),
                "PIXB0002" to available("PIXB0002", fourPx, NoteImageMime.PNG, 4, 4),
                "PIXC0003" to available("PIXC0003", pngOne, NoteImageMime.PNG, 1, 1)
            ),
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 1000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 20L,
                maxImages = 10
            )
        )
        assertEquals(1, Regex("""src=""").findAll(totalPixelsDocument).count())
        val totalPixelsBlocks = placeholderBlocks(totalPixelsDocument)
        assertEquals(2, totalPixelsBlocks.size)
        assertPlaceholderBlock(
            totalPixelsBlocks.single { it.contains("alt=\"pix-second\"") },
            oversizedLabel,
            alt = "pix-second",
            width = "23",
            height = "24",
            key = "PIXB0002"
        )
        assertPlaceholderBlock(
            totalPixelsBlocks.single { it.contains("alt=\"pix-third\"") },
            oversizedLabel,
            alt = "pix-third",
            width = "25",
            height = "26",
            key = "PIXC0003"
        )

        val maxImagesDocument = buildEditorial(
            rawHtml = """
                <img alt="many-first" width="31" height="32" data-attachment-key="MANYIMG1">
                <img alt="many-second" width="33" height="34" data-attachment-key="MANYIMG1">
                <img alt="many-third" width="35" height="36" data-attachment-key="MANYIMG1">
            """.trimIndent(),
            inlineImages = mapOf("MANYIMG1" to available("MANYIMG1", pngOne)),
            imageLimits = NoteImageInlineLimits(
                maxBytesPerImage = 100L,
                maxTotalBytes = 1000L,
                maxPixelsPerImage = 100L,
                maxTotalPixels = 1000L,
                maxImages = 2
            )
        )
        assertEquals(2, Regex("""src=""").findAll(maxImagesDocument).count())
        val maxImagesBlocks = placeholderBlocks(maxImagesDocument)
        assertEquals(1, maxImagesBlocks.size)
        assertPlaceholderBlock(
            maxImagesBlocks[0],
            oversizedLabel,
            alt = "many-third",
            width = "35",
            height = "36",
            key = "MANYIMG1"
        )
        assertFalse(maxImagesDocument.contains(unavailableLabel))
    }

    @Test
    fun placeholderPreservesAltAndIsRenderedWithCompactCss() {
        val unavailableLabel = requiredCopy(strings.stringByName(), UNAVAILABLE_COPY_KEY)
        val key = "CSSKEY01"
        val document = buildEditorial(
            rawHtml = """<p>Body</p><img alt="Chart A" width="120" height="80" data-attachment-key="$key">""",
            inlineImages = mapOf(
                key to NoteImageLocalResult.Unavailable(key, NoteImageUnavailableReason.MISSING_ATTACHMENT)
            )
        )
        val style = document.substringAfter("<style>", "").substringBefore("</style>", "")
        assertTrue(
            "the fallback CSS rule must be part of the rendered document",
            Regex("""\.zoterood-note-image-fallback\s*\{""").containsMatchIn(style)
        )
        val blocks = placeholderBlocks(document)
        assertEquals(1, blocks.size)
        val block = blocks[0]
        assertPlaceholderBlock(
            block,
            unavailableLabel,
            alt = "Chart A",
            width = "120",
            height = "80",
            key = key
        )
        assertFalse("the fallback document must not keep any source", document.contains("src="))
        assertFalse("the fallback document must not inline image data", document.contains("data:image"))
        val text = visibleText(block)
        assertFalse("the placeholder must not be blank", text.isEmpty())
        assertTrue(
            "visible placeholder text must contain alt and the localized copy: $text",
            text.contains("Chart A") && text.contains(unavailableLabel)
        )
        assertTrue(
            "the visible alt element must be part of the fallback: $block",
            block.contains("zoterood-note-image-fallback-alt")
        )

        val missingAltKey = "NOALT001"
        val blankAltKey = "BLANK001"
        val noAltDocument = buildEditorial(
            rawHtml = """
                <img data-attachment-key="$missingAltKey">
                <img alt="   " width="10" height="20" data-attachment-key="$blankAltKey">
            """.trimIndent(),
            inlineImages = mapOf(
                missingAltKey to NoteImageLocalResult.Unavailable(
                    missingAltKey,
                    NoteImageUnavailableReason.MISSING_ATTACHMENT
                ),
                blankAltKey to NoteImageLocalResult.Unavailable(
                    blankAltKey,
                    NoteImageUnavailableReason.MISSING_ATTACHMENT
                )
            )
        )
        val noAltBlocks = placeholderBlocks(noAltDocument)
        assertEquals(2, noAltBlocks.size)
        for (noAltBlock in noAltBlocks) {
            assertFalse("no-alt placeholder must not be blank", visibleText(noAltBlock).isEmpty())
            assertTrue(
                "no-alt placeholder must still show the localized copy: $noAltBlock",
                visibleText(noAltBlock).contains(unavailableLabel)
            )
            assertFalse(
                "no-alt placeholder must not emit an empty alt span: $noAltBlock",
                noAltBlock.contains("zoterood-note-image-fallback-alt")
            )
            assertFalse(noAltBlock.contains("src="))
        }
        val blankBlock = noAltBlocks.single { it.contains("data-attachment-key=\"$blankAltKey\"") }
        assertTrue(blankBlock.contains("width=\"10\""))
        assertTrue(blankBlock.contains("height=\"20\""))
        val missingBlock = noAltBlocks.single { it.contains("data-attachment-key=\"$missingAltKey\"") }
        assertFalse("the missing-alt placeholder must not be blank", visibleText(missingBlock).isEmpty())
    }

    @Test
    fun fallbackMarkupEscapesAltAndRejectsAttributeOrTagInjection() {
        val unavailableLabel = requiredCopy(strings.stringByName(), UNAVAILABLE_COPY_KEY)
        val maliciousAltRaw =
            "Fig&#34; onerror=&#34;alert(1)&#34; &#60;script&#62;alert(2)&#60;/script&#62; class=&#34;hijack&#34;"
        val maliciousAltEscaped =
            "Fig&quot; onerror=&quot;alert(1)&quot; &lt;script&gt;alert(2)&lt;/script&gt; class=&quot;hijack&quot;"
        val longKey = "A".repeat(65)
        val raw = """
            <p>Intro</p>
            <img alt="$maliciousAltRaw" width="10" height="20" data-attachment-key="EVILKEY1" onerror="alert(3)" class="authored" src="https://evil.example/x.png">
            <img alt="long-key-figure" width="30" height="40" data-attachment-key="$longKey" src="data:image/png;base64,AA">
            <script>alert(5)</script>
        """.trimIndent()
        val document = buildEditorial(
            rawHtml = raw,
            inlineImages = mapOf(
                "EVILKEY1" to NoteImageLocalResult.Unavailable(
                    "EVILKEY1",
                    NoteImageUnavailableReason.MISSING_ATTACHMENT
                )
            )
        )

        assertFalse(document.contains("<script", ignoreCase = true))
        assertFalse(document.contains("alert(5)"))
        assertFalse(document.contains("alert(3)"))
        assertFalse(document.contains("evil.example"))
        assertFalse(document.contains("src="))
        assertFalse("raw event-handler attributes must not survive", document.contains("onerror=\""))
        assertFalse("injected class attributes must not survive", document.contains("class=\"hijack\""))

        val blocks = placeholderBlocks(document)
        assertEquals(2, blocks.size)

        val evilBlock = blocks.single { it.contains("data-attachment-key=\"EVILKEY1\"") }
        val outerTag = Regex("""<span\b[^>]*>""").find(evilBlock)?.value
        assertNotNull("the fallback must be wrapped in a span", outerTag)
        val outer = outerTag!!
        assertTrue(
            "the outer wrapper must use the fixed fallback class: $outer",
            outer.contains("class=\"zoterood-note-image-fallback\"")
        )
        assertFalse(outer.contains("hijack"))
        assertFalse(outer.contains("onerror"))
        val imgTag = Regex("""<img\b[^>]*>""").find(evilBlock)?.value
        assertNotNull("the fallback must retain the inner image tag", imgTag)
        val img = imgTag!!
        assertTrue(
            "the alt attribute must escape quotes and markup: $img",
            img.contains("alt=\"$maliciousAltEscaped\"")
        )
        assertFalse("the inner image must not carry a source: $img", img.contains("src="))
        assertFalse("the inner image must not carry an injected handler: $img", img.contains("onerror=\""))
        assertFalse(
            "the inner image must not carry an injected class: $img",
            img.contains("class=\"hijack\"")
        )
        assertFalse(evilBlock.contains("<script", ignoreCase = true))
        val evilVisible = visibleText(evilBlock)
        assertTrue(
            "visible alt text must be escaped: $evilVisible",
            evilVisible.contains(maliciousAltEscaped)
        )
        assertFalse("visible alt text must not contain raw markup: $evilVisible", evilVisible.contains("<script"))
        assertTrue(evilBlock.contains(unavailableLabel))

        val longBlock = blocks.single { it.contains("data-attachment-key=\"$longKey\"") }
        val longOuterTag = Regex("""<span\b[^>]*>""").find(longBlock)?.value
        assertNotNull("the long-key fallback must be wrapped in a span", longOuterTag)
        val longOuter = longOuterTag!!
        assertTrue(
            "the long-key wrapper must use the fixed fallback class: $longOuter",
            longOuter.contains("class=\"zoterood-note-image-fallback\"")
        )
        assertTrue(longBlock.contains("alt=\"long-key-figure\""))
        assertTrue(longBlock.contains("width=\"30\""))
        assertTrue(longBlock.contains("height=\"40\""))
        assertFalse(longBlock.contains("src="))
        assertTrue(longBlock.contains(unavailableLabel))
        assertFalse(
            "visible fallback text must not leak the attachment key",
            visibleText(longBlock).contains(longKey)
        )
    }

    @Test
    fun fallbackCopyFollowsUiLanguageWithoutChangingDocumentLanguage() {
        val zh = strings.stringByName()
        val en = english.stringByName()
        val zhUnavailable = requiredCopy(zh, UNAVAILABLE_COPY_KEY)
        val enUnavailable = requiredCopy(en, UNAVAILABLE_COPY_KEY)
        val inline = mapOf(
            "LANGKEY1" to NoteImageLocalResult.Unavailable(
                "LANGKEY1",
                NoteImageUnavailableReason.MISSING_ATTACHMENT
            )
        )

        val enBody =
            """<p>The quick brown fox jumps over the lazy dog in an English note.</p><img alt="Figure EN" width="10" height="20" data-attachment-key="LANGKEY1">"""
        val zhUiDocument = buildEditorial(
            rawHtml = enBody,
            inlineImages = inline,
            uiStrings = strings,
            systemLocale = Locale.US
        )
        assertTrue(
            "English body must keep lang=en under Chinese UI strings",
            zhUiDocument.contains("<html lang=\"en\">")
        )
        assertTrue(zhUiDocument.contains(zhUnavailable))
        assertFalse(zhUiDocument.contains(enUnavailable))

        val zhBody =
            """<p>中文正文内容用于检测文档语言。</p><img alt="图一" width="10" height="20" data-attachment-key="LANGKEY1">"""
        val enUiDocument = buildEditorial(
            rawHtml = zhBody,
            inlineImages = inline,
            uiStrings = english,
            systemLocale = Locale.US
        )
        assertTrue(
            "Chinese body must keep lang=zh-CN under English UI strings",
            enUiDocument.contains("<html lang=\"zh-CN\">")
        )
        assertTrue(enUiDocument.contains(enUnavailable))
        assertFalse(enUiDocument.contains(zhUnavailable))

        val pureImage =
            """<img alt="Only image" width="5" height="6" data-attachment-key="PUREIMG1">"""
        val pureInline = mapOf(
            "PUREIMG1" to NoteImageLocalResult.Unavailable(
                "PUREIMG1",
                NoteImageUnavailableReason.MISSING_ATTACHMENT
            )
        )
        val pureZhUi = buildEditorial(
            rawHtml = pureImage,
            inlineImages = pureInline,
            uiStrings = strings,
            systemLocale = Locale.US
        )
        assertTrue(
            "a pure image note must fall back to en-US, got: ${pureZhUi.substringBefore('\n')}",
            pureZhUi.contains("<html lang=\"en-US\">")
        )
        assertTrue(pureZhUi.contains(zhUnavailable))
        assertFalse(pureZhUi.contains(enUnavailable))

        val pureEnUi = buildEditorial(
            rawHtml = pureImage,
            inlineImages = pureInline,
            uiStrings = english,
            systemLocale = Locale.US
        )
        assertTrue(
            "a pure image note must fall back to en-US even with English copy",
            pureEnUi.contains("<html lang=\"en-US\">")
        )
        assertTrue(pureEnUi.contains(enUnavailable))
        assertFalse(pureEnUi.contains(zhUnavailable))
    }

    @Test
    fun plainTextFallbackIncludesAltAndLocalizedPlaceholder() {
        val zhUnavailable = requiredCopy(strings.stringByName(), UNAVAILABLE_COPY_KEY)
        val enUnavailable = requiredCopy(english.stringByName(), UNAVAILABLE_COPY_KEY)
        val raw =
            """<p>Before</p><img alt="Figure ONE" width="40" height="30" data-attachment-key="PLAIN001"><p>After</p>"""

        val zhPlain = htmlToSafePlainTextFallback(raw, strings)
        assertTrue(
            "plain fallback must keep surrounding text: $zhPlain",
            zhPlain.contains("Before") && zhPlain.contains("After")
        )
        assertTrue("plain fallback must include the alt text: $zhPlain", zhPlain.contains("Figure ONE"))
        assertTrue(
            "plain fallback must include the localized unavailable copy: $zhPlain",
            zhPlain.contains(zhUnavailable)
        )
        assertFalse("plain fallback must not contain markup: $zhPlain", zhPlain.contains("<"))
        assertFalse(zhPlain.contains("zoterood-note-image-fallback"))
        assertFalse(zhPlain.contains("data-attachment-key"))
        assertFalse("plain fallback must not leak the attachment key", zhPlain.contains("PLAIN001"))
        assertEquals(
            "repeated plain fallback calls must be stable",
            zhPlain,
            htmlToSafePlainTextFallback(raw, strings)
        )

        val enPlain = htmlToSafePlainTextFallback(raw, english)
        assertTrue(enPlain.contains("Figure ONE"))
        assertTrue(enPlain.contains(enUnavailable))
        assertFalse(enPlain.contains(zhUnavailable))
        assertFalse(enPlain.contains("<"))
        assertEquals(enPlain, htmlToSafePlainTextFallback(raw, english))
    }

    private fun requiredCopy(map: Map<String, String>, name: String): String {
        val copy = map[name]
        assertNotNull("string resource $name must exist", copy)
        return copy!!
    }

    private fun buildEditorial(
        rawHtml: String,
        inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
        imageLimits: NoteImageInlineLimits = NoteImageInlineLimits(),
        uiStrings: AppStrings = strings,
        systemLocale: Locale = Locale.US
    ): String = buildEditorialNoteHtml(
        rawHtml = rawHtml,
        isDarkTheme = false,
        isCompactPreview = false,
        usePaperBackground = true,
        systemLocale = systemLocale,
        strings = uiStrings,
        inlineImages = inlineImages,
        imageLimits = imageLimits
    )

    private fun placeholderBlocks(document: String): List<String> {
        val outerStart = Regex("""<span\b[^>]*\bclass="zoterood-note-image-fallback"[^>]*>""")
        val spanToken = Regex("""<span\b|</span\s*>""", RegexOption.IGNORE_CASE)
        val blocks = ArrayList<String>()
        var from = 0
        while (true) {
            val startMatch = outerStart.find(document, from) ?: break
            val start = startMatch.range.first
            var depth = 0
            var cursor = start
            var end = -1
            while (true) {
                val token = spanToken.find(document, cursor) ?: break
                if (token.value.startsWith("</")) {
                    depth -= 1
                    if (depth == 0) {
                        end = token.range.last + 1
                        break
                    }
                } else {
                    depth += 1
                }
                cursor = token.range.last + 1
            }
            if (end <= start) break
            blocks += document.substring(start, end)
            from = end
        }
        return blocks
    }

    private fun visibleText(fragment: String): String =
        fragment.replace(Regex("""<[^>]+>"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun assertPlaceholderBlock(
        block: String,
        label: String,
        alt: String? = null,
        width: String? = null,
        height: String? = null,
        key: String? = null
    ) {
        assertTrue(
            "fallback wrapper must use the fixed class: $block",
            block.contains("class=\"zoterood-note-image-fallback\"")
        )
        assertFalse("fallback must not carry any image source: $block", block.contains("src="))
        val text = visibleText(block)
        assertTrue("fallback visible text must show $label: $block", text.contains(label))
        if (alt != null) {
            assertTrue("fallback must keep alt=\"$alt\": $block", block.contains("alt=\"$alt\""))
            assertTrue("fallback visible text must show $alt: $block", text.contains(alt))
        }
        if (width != null) {
            assertTrue("fallback must keep width=\"$width\": $block", block.contains("width=\"$width\""))
        }
        if (height != null) {
            assertTrue("fallback must keep height=\"$height\": $block", block.contains("height=\"$height\""))
        }
        if (key != null) {
            assertTrue(
                "fallback must keep data-attachment-key=\"$key\": $block",
                block.contains("data-attachment-key=\"$key\"")
            )
        }
    }

    private data class ImageCase(
        val key: String,
        val bytes: ByteArray,
        val mime: NoteImageMime,
        val dataUriPrefix: String
    )

    private companion object {
        const val UNAVAILABLE_COPY_KEY = "reader_note_inline_image_unavailable_placeholder"
        const val OVERSIZED_COPY_KEY = "reader_note_inline_image_oversized_placeholder"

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
