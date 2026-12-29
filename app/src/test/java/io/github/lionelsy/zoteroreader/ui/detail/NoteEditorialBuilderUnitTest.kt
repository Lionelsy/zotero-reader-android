package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Green-phase behavior tests for the P1-5 Part A editorial builder: in-place trimIndent, the fused
 * notice localizer, streaming base64, exact-capacity counting/write passes, inline-image decisions,
 * budget/latch semantics and editorial document equivalence. Pure JVM; no Android/Robolectric.
 */
class NoteEditorialBuilderUnitTest {

    private val zhStrings = ResourceFileAppStrings()
    private val enStrings = EnglishTestStrings()
    private val pngBytes22 = pngBytes(2, 2)
    private val pngB64: String by lazy { base64(pngBytes22) }

    private fun pngHeader(width: Int, height: Int): ByteArray {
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

    private fun pngBytes(width: Int, height: Int, extraBytes: Int = 0): ByteArray =
        pngHeader(width, height) + ByteArray(extraBytes)

    private fun jpegBytes(width: Int, height: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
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

    private fun webpVp8xBytes(width: Int, height: Int): ByteArray {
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

    private fun writeU32Le(target: ByteArray, offset: Int, value: Long) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
        target[offset + 2] = ((value shr 16) and 0xFF).toByte()
        target[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun available(
        key: String,
        bytes: ByteArray,
        mime: NoteImageMime = NoteImageMime.PNG,
        width: Int = 2,
        height: Int = 2
    ): NoteImageLocalResult.Available = NoteImageLocalResult.Available(
        attachmentKey = key,
        source = NoteImageLocalSource.DIRECT_MIRROR,
        mimeType = mime,
        bytes = bytes,
        width = width,
        height = height
    )

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun occurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = text.indexOf(needle)
        while (index >= 0) {
            count++
            index = text.indexOf(needle, index + needle.length)
        }
        return count
    }

    private fun escapeHtmlOracle(plain: String): String = plain
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
        .replace("\n", "<br/>")

    private fun escapeAttrOracle(value: String): String = value
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun percentEncode(bytes: ByteArray): String {
        val hex = "0123456789ABCDEF"
        val sb = StringBuilder(bytes.size * 3)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append('%').append(hex[v ushr 4]).append(hex[v and 0x0F])
        }
        return sb.toString()
    }

    private fun enNoticeCopy(resId: Int): String =
        "<p><em>${escapeHtmlOracle(enStrings[resId])}</em></p>"

    private fun SanitizedNoteHtmlWithImages.metadata(): NoteSanitizedImageMetadata =
        NoteSanitizedImageMetadata(
            referencedImageKeys = referencedImageKeys,
            inlinedImageKeys = inlinedImageKeys,
            omittedImageKeys = omittedImageKeys,
            hasKeyedImageMarkup = hasKeyedImageMarkup
        )

    private val emptyMetadata = NoteSanitizedImageMetadata(
        emptyList(),
        emptyList(),
        emptyList(),
        hasKeyedImageMarkup = false
    )

    private fun writeBody(
        rawHtml: String,
        strings: AppStrings = enStrings,
        inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
        imageLimits: NoteImageInlineLimits = NoteImageInlineLimits(),
        emitImageFallbacks: Boolean = true
    ): Pair<String, NoteSanitizedImageMetadata> {
        val sb = StringBuilder()
        val localizer = NoteNoticeLocalisingSink(StringBuilderNoteHtmlSink(sb), strings)
        val metadata = sanitizeNoteHtmlWithImagesInto(
            output = localizer,
            rawHtml = rawHtml,
            darkTheme = false,
            strings = strings,
            inlineImages = inlineImages,
            imageLimits = imageLimits,
            emitImageFallbacks = emitImageFallbacks
        )
        localizer.flush()
        return sb.toString() to metadata
    }

    private fun renderBody(
        rawHtml: String,
        strings: AppStrings = enStrings,
        inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
        imageLimits: NoteImageInlineLimits = NoteImageInlineLimits(),
        emitImageFallbacks: Boolean = true
    ): String = writeBody(rawHtml, strings, inlineImages, imageLimits, emitImageFallbacks).first

    private val referenceDoc: String by lazy {
        buildEditorialNoteHtml(
            rawHtml = "<p>a</p>",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            systemLocale = Locale.US,
            strings = enStrings
        )
    }

    /**
     * Rebuilds the baseline untrimmed template + body and runs stdlib [String.trimIndent] on it:
     * the byte-for-byte oracle for the old whole-document `"""...$sanitized...""".trimIndent()`.
     */
    private fun expectedEditorialDoc(body: String, languageTag: String = "en-US"): String {
        val prefixTrimmed = referenceDoc.substringBefore("<p>a</p>").replace(
            "<html lang=\"en-US\">",
            "<html lang=\"$languageTag\">"
        )
        val suffixTrimmed = referenceDoc.substringAfter("<p>a</p>")
        val prefixRaw = "\n" + prefixTrimmed.split("\n").joinToString("\n") { "        $it" }
        val suffixLines = suffixTrimmed.split("\n")
        val suffixRaw = suffixLines.first() + "\n" +
            suffixLines.drop(1).joinToString("\n") { "        $it" } + "\n    "
        return (prefixRaw + body + suffixRaw).trimIndent()
    }

    private fun buildDoc(
        rawHtml: String,
        strings: AppStrings = enStrings,
        inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
        imageLimits: NoteImageInlineLimits = NoteImageInlineLimits(),
        documentLanguage: String? = null,
        systemLocale: Locale = Locale.US
    ): String = buildEditorialNoteHtml(
        rawHtml = rawHtml,
        isDarkTheme = false,
        isCompactPreview = false,
        usePaperBackground = false,
        documentLanguage = documentLanguage,
        systemLocale = systemLocale,
        strings = strings,
        inlineImages = inlineImages,
        imageLimits = imageLimits
    )

    private fun languageOf(doc: String): String =
        doc.substringAfter("<html lang=\"").substringBefore("\">")

    private enum class MapVariant { EMPTY, AVAILABLE, UNAVAILABLE }

    private data class KeyedCase(
        val name: String,
        val rawHtml: String,
        val attrs: String,
        val visibleAltHtml: String?,
        val prefix: String = "",
        val suffix: String = "",
        val occurrences: Int = 1,
        val languageTag: String = "en-US"
    )

    private data class FixedCase(
        val name: String,
        val rawHtml: String,
        val expectedUnlocalizedBody: String,
        val expectedLocalizedBody: String = expectedUnlocalizedBody,
        val languageTag: String = "en-US"
    )

    private data class MeasureInput(
        val name: String,
        val rawHtml: String,
        val strings: AppStrings,
        val inlineImages: Map<String, NoteImageLocalResult>,
        val imageLimits: NoteImageInlineLimits = NoteImageInlineLimits(),
        val expectedInlined: Int? = null,
        val expectedUnavailableFallbacks: Int? = null,
        val expectedOversizedFallbacks: Int? = null
    )

    private fun mapFor(variant: MapVariant): Map<String, NoteImageLocalResult> = when (variant) {
        MapVariant.EMPTY -> emptyMap()
        MapVariant.AVAILABLE -> mapOf("K" to available("K", pngBytes22, NoteImageMime.PNG, 2, 2))
        MapVariant.UNAVAILABLE -> mapOf(
            "K" to NoteImageLocalResult.Unavailable("K", NoteImageUnavailableReason.IMAGE_TOO_LARGE)
        )
    }

    private fun inlinedTag(attrs: String): String =
        "<img$attrs src=\"data:image/png;base64,$pngB64\">"

    private fun placeholderTag(attrs: String): String = "<img$attrs>"

    private fun fallbackPiece(attrs: String, visibleAltHtml: String?, label: String): String {
        val altSpan = if (visibleAltHtml != null) {
            "<span class=\"zoterood-note-image-fallback-alt\">$visibleAltHtml</span> "
        } else {
            ""
        }
        return "<span class=\"zoterood-note-image-fallback\"><img$attrs>" + altSpan +
            "<span class=\"zoterood-note-image-fallback-label\">$label</span></span>"
    }

    private fun expectedKeyedBody(c: KeyedCase, emit: Boolean, variant: MapVariant): String {
        val labelUnavailable = enStrings[R.string.reader_note_inline_image_unavailable_placeholder]
        val labelOversized = enStrings[R.string.reader_note_inline_image_oversized_placeholder]
        val inlined = inlinedTag(c.attrs)
        val placeholder = placeholderTag(c.attrs)
        val fallbackUnavailable = fallbackPiece(c.attrs, c.visibleAltHtml, labelUnavailable)
        val fallbackOversized = fallbackPiece(c.attrs, c.visibleAltHtml, labelOversized)
        val body = when (variant) {
            MapVariant.AVAILABLE -> {
                val inlineCount = minOf(c.occurrences, 32)
                val omittedPiece = if (emit) fallbackOversized else placeholder
                inlined.repeat(inlineCount) + omittedPiece.repeat(c.occurrences - inlineCount)
            }
            MapVariant.EMPTY -> (if (emit) fallbackUnavailable else placeholder).repeat(c.occurrences)
            MapVariant.UNAVAILABLE -> (if (emit) fallbackOversized else placeholder).repeat(c.occurrences)
        }
        return c.prefix + body + c.suffix
    }

    private fun expectedKeyedMetadata(c: KeyedCase, variant: MapVariant): NoteSanitizedImageMetadata {
        val refs = listOf("K")
        return when (variant) {
            MapVariant.AVAILABLE -> {
                val inlineCount = minOf(c.occurrences, 32)
                NoteSanitizedImageMetadata(
                    referencedImageKeys = refs,
                    inlinedImageKeys = List(inlineCount) { "K" },
                    omittedImageKeys = List(c.occurrences - inlineCount) { "K" },
                    hasKeyedImageMarkup = true
                )
            }
            MapVariant.EMPTY, MapVariant.UNAVAILABLE -> NoteSanitizedImageMetadata(
                referencedImageKeys = refs,
                inlinedImageKeys = emptyList(),
                omittedImageKeys = List(c.occurrences) { "K" },
                hasKeyedImageMarkup = true
            )
        }
    }

    private fun altKeyedCase(
        name: String,
        rawTag: String,
        decodedAlt: String?,
        accepted: Boolean
    ): KeyedCase {
        val attrs = if (accepted && decodedAlt != null) {
            " alt=\"${escapeAttrOracle(decodedAlt)}\" data-attachment-key=\"K\""
        } else {
            " data-attachment-key=\"K\""
        }
        val visible = if (accepted && decodedAlt != null && !decodedAlt.isBlank()) {
            escapeHtmlOracle(decodedAlt)
        } else {
            null
        }
        return KeyedCase(name, rawTag, attrs, visible)
    }

    private fun keyedCases(): List<KeyedCase> {
        val stdAttrs = " alt=\"A\" data-attachment-key=\"K\""
        val cases = ArrayList<KeyedCase>()
        cases += KeyedCase("A_glued_attrs", "<img alt=\"A\"data-attachment-key=\"K\">", stdAttrs, "A")
        cases += KeyedCase(
            "B_comment_bang_dash",
            "<!--x--!><img alt=\"A\" data-attachment-key=\"K\">",
            stdAttrs,
            "A"
        )
        cases += KeyedCase(
            "C_malformed_lt_retry",
            "<img<img alt=\"A\" data-attachment-key=\"K\">",
            stdAttrs,
            "A"
        )
        cases += KeyedCase(
            "D1_nul_tag_name",
            "<img\u0000 alt=\"A\" data-attachment-key=\"K\">",
            stdAttrs,
            "A"
        )
        cases += KeyedCase(
            "E_declaration_quote",
            "<!x \"a><img alt=\"A\" data-attachment-key=\"K\">b\">",
            stdAttrs,
            "A",
            suffix = "b\">"
        )
        val lt1024 = "<".repeat(1024)
        cases += altKeyedCase(
            "F_alt_1024_lt",
            "<img alt=\"$lt1024\" data-attachment-key=\"K\">",
            lt1024,
            accepted = true
        )
        val dq1024 = "\"".repeat(1024)
        cases += altKeyedCase(
            "F_alt_1024_quot",
            "<img alt='$dq1024' data-attachment-key=\"K\">",
            dq1024,
            accepted = true
        )
        val amp1024 = "&".repeat(1024)
        cases += altKeyedCase(
            "F_alt_1024_amp",
            "<img alt=\"$amp1024\" data-attachment-key=\"K\">",
            amp1024,
            accepted = true
        )
        val sq1024 = "'".repeat(1024)
        cases += altKeyedCase(
            "F_alt_1024_apos",
            "<img alt=\"$sq1024\" data-attachment-key=\"K\">",
            sq1024,
            accepted = true
        )
        val nl1024 = "\n".repeat(1024)
        cases += altKeyedCase(
            "F_alt_1024_newline",
            "<img alt=\"$nl1024\" data-attachment-key=\"K\">",
            nl1024,
            accepted = true
        )
        val a1024 = "A".repeat(1024)
        cases += altKeyedCase(
            "F_alt_1024_plain",
            "<img alt=\"$a1024\" data-attachment-key=\"K\">",
            a1024,
            accepted = true
        )
        cases += altKeyedCase(
            "F_alt_entity_lt_1024",
            "<img alt=\"${"&#60;".repeat(1024)}\" data-attachment-key=\"K\">",
            lt1024,
            accepted = true
        )
        cases += altKeyedCase(
            "F_alt_entity_quot_1024",
            "<img alt=\"${"&quot;".repeat(1024)}\" data-attachment-key=\"K\">",
            dq1024,
            accepted = true
        )
        cases += altKeyedCase(
            "F_alt_overlong_1025",
            "<img alt=\"${"A".repeat(1025)}\" data-attachment-key=\"K\">",
            null,
            accepted = false
        )
        cases += altKeyedCase(
            "F_alt_mixed_specials",
            "<img alt=\"<&>&quot;'\" data-attachment-key=\"K\">",
            "<&>\"'",
            accepted = true
        )
        val alt964 = "A".repeat(964)
        val visibleTag = "<img alt=\"$alt964\" data-attachment-key=\"K\">"
        cases += KeyedCase(
            "F_visible_alt_200k",
            visibleTag.repeat(200),
            " alt=\"$alt964\" data-attachment-key=\"K\"",
            alt964,
            occurrences = 200
        )
        return cases
    }

    private fun percentAuthoredSmallExpected(): Triple<String, String, String> {
        val header24 = pngHeader(2, 2).copyOf(24)
        val percent = percentEncode(header24)
        val raw = "<img src=\"da ta:image/png,$percent\">"
        val expected = "<img src=\"data:image/png;base64,${base64(header24)}\">"
        return Triple(raw, percent, expected)
    }

    private fun bigAuthoredPercentCase(): FixedCase {
        val header24 = pngHeader(1, 1).copyOf(24)
        val rawPrefix = "<img src=\"da ta:image/png,"
        val percent = percentEncode(header24)
        val cjkCount = MAX_NOTE_HTML_SANITIZE_CHARS - rawPrefix.length - percent.length - 2
        val raw = rawPrefix + percent + "中".repeat(cjkCount) + "\">"
        val bytes = ByteArray(24 + cjkCount * 3)
        header24.copyInto(bytes, 0)
        var index = 24
        repeat(cjkCount) {
            bytes[index++] = 0xE4.toByte()
            bytes[index++] = 0xB8.toByte()
            bytes[index++] = 0xAD.toByte()
        }
        val expected = "<img src=\"data:image/png;base64,${base64(bytes)}\">"
        return FixedCase("G_big_cjk_percent_authored", raw, expected)
    }

    private fun fixedCases(): List<FixedCase> {
        val markerTruncated = NoteStoredNotice.TRUNCATED_END_MARKER
        val markerOversized = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER
        val authoredSmall = "<img src=\"data:image/png;base64,iVBORw0KGgo=\">"
        val (percentRaw, _, percentExpected) = percentAuthoredSmallExpected()
        val cases = ArrayList<FixedCase>()
        cases += FixedCase(
            "D2_nul_notice_attribute",
            "<p data-zoterood\u0000-note-notice=truncated-end></p>",
            markerTruncated,
            expectedLocalizedBody = enNoticeCopy(R.string.reader_note_oversized_truncated_notice)
        )
        cases += FixedCase(
            "D2_unquoted_notice_marker",
            "<p data-zoterood-note-notice=truncated-end></p>",
            markerTruncated,
            expectedLocalizedBody = enNoticeCopy(R.string.reader_note_oversized_truncated_notice)
        )
        cases += FixedCase(
            "notice_oversized_marker_only",
            markerOversized,
            markerOversized,
            expectedLocalizedBody = enNoticeCopy(R.string.reader_note_oversized_inline_images_notice)
        )
        cases += FixedCase("G_authored_base64", authoredSmall, authoredSmall)
        cases += FixedCase(
            "G_authored_entity_scheme",
            "<img src=\"d&#97;ta:image/png;base64,iVBORw0KGgo=\">",
            authoredSmall
        )
        cases += FixedCase(
            "G_authored_nul_tag_name",
            "<im\u0000g src=\"data:image/png;base64,iVBORw0KGgo=\">",
            authoredSmall
        )
        cases += FixedCase("G_authored_percent_small", percentRaw, percentExpected)
        cases += FixedCase(
            "existing_bare_substring_1045000",
            "data-attachment-key".repeat(55_000),
            "data-attachment-key".repeat(55_000),
            languageTag = "en"
        )
        val quotes = "\"".repeat(1000)
        cases += FixedCase("existing_all_quotes", quotes, quotes)
        val lts = "<".repeat(1000)
        cases += FixedCase("existing_all_lt", lts, "&lt;".repeat(1000))
        cases += bigAuthoredPercentCase()
        return cases
    }

    private class RecordingStrings(private val delegate: AppStrings) : AppStrings {
        val reads = ArrayList<Int>()
        override fun get(id: Int): String {
            reads += id
            return delegate.get(id)
        }
        override fun format(id: Int, vararg args: Any?): String {
            reads += id
            return delegate.format(id, *args)
        }
        override fun plural(id: Int, count: Int, vararg args: Any?): String {
            reads += id
            return delegate.plural(id, count, *args)
        }
        fun count(id: Int): Int = reads.count { it == id }
        fun total(): Int = reads.size
        fun reset() { reads.clear() }
    }

    private class SpySink(private val delegate: NoteHtmlSink) : NoteHtmlSink {
        var base64Calls = 0
        var lastBase64: ByteArray? = null
        var maxCharAppend = 0
        var maxRangeAppend = 0
        override fun append(c: Char): NoteHtmlSink {
            if (maxCharAppend < 1) maxCharAppend = 1
            delegate.append(c)
            return this
        }
        override fun append(text: CharSequence): NoteHtmlSink {
            if (text.length > maxCharAppend) maxCharAppend = text.length
            delegate.append(text)
            return this
        }
        override fun append(text: CharSequence, start: Int, end: Int): NoteHtmlSink {
            if (end - start > maxRangeAppend) maxRangeAppend = end - start
            delegate.append(text, start, end)
            return this
        }
        override fun append(chars: CharArray, start: Int, end: Int): NoteHtmlSink {
            if (end - start > maxRangeAppend) maxRangeAppend = end - start
            delegate.append(chars, start, end)
            return this
        }
        override fun writeBase64(bytes: ByteArray): NoteHtmlSink {
            base64Calls++
            lastBase64 = bytes
            delegate.writeBase64(bytes)
            return this
        }
    }

    private class HostThreadAllocation(
        private val bean: Any,
        private val getter: java.lang.reflect.Method
    ) {
        fun allocatedBytes(threadId: Long): Long =
            (getter.invoke(bean, threadId) as Number).toLong()
    }

    private fun hostThreadAllocation(): HostThreadAllocation? = try {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val comSunMx = Class.forName("com.sun.management.ThreadMXBean")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        if (bean == null || !comSunMx.isInstance(bean)) {
            null
        } else {
            val supported =
                comSunMx.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as Boolean
            val enabled =
                comSunMx.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean
            if (!supported || !enabled) {
                null
            } else {
                HostThreadAllocation(
                    bean,
                    comSunMx.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
                )
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun countingPassAllocationAvailability(): String = try {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val comSunMx = Class.forName("com.sun.management.ThreadMXBean")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        if (bean == null) {
            "bean=null"
        } else if (!comSunMx.isInstance(bean)) {
            "bean=${bean.javaClass.name}"
        } else {
            val supported = comSunMx.getMethod("isThreadAllocatedMemorySupported").invoke(bean)
            val enabled = comSunMx.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean)
            "isThreadAllocatedMemorySupported=$supported, isThreadAllocatedMemoryEnabled=$enabled"
        }
    } catch (e: Exception) {
        "probe=${e.javaClass.simpleName}"
    }

    private fun countingPassAllocationUnavailableMessage(): String =
        "HotSpot ThreadMXBean thread allocation required for counting-pass allocation test but unavailable " +
            "(java.vm.name=${System.getProperty("java.vm.name")}, " +
            "java.version=${System.getProperty("java.version")}, " +
            "java.vm.version=${System.getProperty("java.vm.version")}, " +
            "${countingPassAllocationAvailability()}); failing explicitly instead of skipping"

    private val legacyOversizedHtml =
        "<p><em>（部分超大内嵌图片已省略以保障移动端稳定显示）</em></p>"
    private val legacyTruncatedHtml =
        "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>"

    @Test
    fun healthTruncationNotice() {
        val raw = "a".repeat(999934) + "<span title='abc'>" + "b".repeat(70) + "</span>"
        val note = io.github.lionelsy.zoteroreader.data.zotero.ZoteroJsonParser.parseNote(
            "NOTE0001", 1L, kotlinx.serialization.json.JsonObject(mapOf("note" to kotlinx.serialization.json.JsonPrimitive(raw))), { it })
        val marker = NoteStoredNotice.TRUNCATED_END_MARKER
        assertTrue(note.htmlContent.endsWith(marker))
        val body = sanitizeNoteHtml(note.htmlContent, strings = zhStrings)
        println("stored=${note.htmlContent.length} sanitized=${body.length} notice=${body.contains(marker)}")
        assertTrue("notice survives HTML sanitization", body.contains(marker))
    }

    @Test
    fun trimIndentInPlaceMatchesStdlibOnEdgeCases() {
        val edges = listOf(
            "",
            " ",
            "   ",
            "\n",
            "\n\n",
            "\n \n",
            " \n ",
            "\n \n \n",
            "a",
            "  a",
            "\ta",
            " a\n  b",
            " a\n\n  b",
            " a\r\n  b",
            " a\r  b",
            "a\n   \n b",
            "a\n",
            "a\n\n",
            "\n a \n \n  b \n",
            "\n\n a\n b\n\n",
            "  a\n \n  b",
            "  a\n   \n  b",
            "a\n\t\n b",
            "\u00A0a\n\u00A0\u00A0b",
            "\u3000a\n\u3000\u3000b",
            "a\n\u00A0\u00A0\u00A0\nb",
            "\u00A0\n\u3000\n\u00A0",
            "   \n ",
            "中\n  中文\n  x",
            "😀\n   😀x\n  😀",
            "a\r\n\r\nb",
            "a\n \r\n b",
            "a\n\rb",
            "\t \n\tb",
            "\uD83D\n  \uDE00",
            "\uD83D\uDE00\n  \uD83D"
        )
        for (input in edges) {
            val sb = StringBuilder(input)
            trimIndentInPlace(sb)
            assertEquals("edge input=${input.length}", input.trimIndent(), sb.toString())
        }
    }

    @Test
    fun trimIndentInPlaceMatchesStdlibOnDeterministicFuzz() {
        val alphabet = listOf(
            " ", "\t", "\n", "\r", "a", "<", ">", "\u00A0", "\u3000",
            "中", "\uD83D", "\uDE00", "x", ";"
        )
        val random = Random(20261223)
        repeat(2000) { caseIndex ->
            val length = random.nextInt(121)
            val input = StringBuilder(length)
            repeat(length) { input.append(alphabet[random.nextInt(alphabet.size)]) }
            val text = input.toString()
            val sb = StringBuilder(text)
            trimIndentInPlace(sb)
            assertEquals("fuzz case $caseIndex", text.trimIndent(), sb.toString())
        }
    }

    @Test
    fun noticeLocalisingSinkMatchesLegacyReplaceChainOnFuzzChunks() {
        val random = Random(20261223)
        val m1 = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER
        val m2 = NoteStoredNotice.TRUNCATED_END_MARKER
        val tokens = listOf(
            m1, m2, legacyOversizedHtml, legacyTruncatedHtml,
            "<p>", "</p>", "&lt;p", "<p data-zoterood", "<p data-zoterood-note-notice=\"",
            m1.take(10), m1.take(30), m1.dropLast(1), m2.take(20), m2.dropLast(1),
            legacyOversizedHtml.take(8), legacyOversizedHtml.dropLast(3),
            "<p><em>", "<p><em>（", "（部分", "（笔记", "<", "p", ">", "hello", "中文正文",
            m1 + m2, m2 + m1, legacyOversizedHtml + m2, legacyTruncatedHtml + m1,
            m1.take(58) + m2, "x" + m1 + "y", "&amp;", "\u00A0", "\n"
        )
        val stringSets = listOf(enStrings, zhStrings)
        repeat(1000) { caseIndex ->
            val strings = stringSets[caseIndex % 2]
            val tokenCount = 1 + random.nextInt(7)
            val input = StringBuilder()
            repeat(tokenCount) { input.append(tokens[random.nextInt(tokens.size)]) }
            val text = input.toString()
            val sb = StringBuilder()
            val sink = NoteNoticeLocalisingSink(StringBuilderNoteHtmlSink(sb), strings)
            val maxChunk = if (caseIndex % 3 == 0) 17 else 200
            var offset = 0
            while (offset < text.length) {
                val end = minOf(text.length, offset + 1 + random.nextInt(maxChunk))
                when (caseIndex % 4) {
                    0 -> sink.append(text, offset, end)
                    1 -> {
                        val chars = text.substring(offset, end).toCharArray()
                        sink.append(chars, 0, chars.size)
                    }
                    2 -> {
                        var i = offset
                        while (i < end) {
                            sink.append(text[i])
                            i++
                        }
                    }
                    else -> sink.append(text.substring(offset, end))
                }
                offset = end
            }
            sink.flush()
            assertEquals("notice fuzz case $caseIndex", localizeNoteNotices(text, strings), sb.toString())
        }
    }

    @Test
    fun noticeLocalisingSinkFlushesTrailingPrefixAndMatchesReference() {
        val patterns = listOf(
            NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER,
            legacyOversizedHtml,
            NoteStoredNotice.TRUNCATED_END_MARKER,
            legacyTruncatedHtml
        )
        for (strings in listOf(enStrings, zhStrings)) {
            for (pattern in patterns) {
                for (cut in 1 until pattern.length) {
                    val text = "lead<p>text</p>" + pattern.take(cut)
                    val sb = StringBuilder()
                    val sink = NoteNoticeLocalisingSink(StringBuilderNoteHtmlSink(sb), strings)
                    sink.append(text)
                    sink.flush()
                    assertEquals(
                        "trailing prefix cut=$cut",
                        localizeNoteNotices(text, strings),
                        sb.toString()
                    )
                }
            }
        }
        val sb = StringBuilder()
        val sink = NoteNoticeLocalisingSink(StringBuilderNoteHtmlSink(sb), enStrings)
        sink.append("plain")
        sink.flush()
        sink.flush()
        assertEquals("plain", sb.toString())
    }

    @Test
    fun noticeLocalisingSinkMatchesTruncatedEndMarkerOnlyAndAcrossChunks() {
        val m1 = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER
        val m2 = NoteStoredNotice.TRUNCATED_END_MARKER
        val enCopyText = enStrings[R.string.reader_note_oversized_truncated_notice]
        val zhCopyText = zhStrings[R.string.reader_note_oversized_truncated_notice]
        assertEquals(93, enCopyText.length)
        assertEquals(26, zhCopyText.length)

        fun runParts(parts: List<String>, strings: AppStrings): String {
            val sb = StringBuilder()
            val sink = NoteNoticeLocalisingSink(StringBuilderNoteHtmlSink(sb), strings)
            for (part in parts) sink.append(part)
            sink.flush()
            return sb.toString()
        }

        fun runChunks(text: String, chunk: Int, strings: AppStrings): String {
            val sb = StringBuilder()
            val sink = NoteNoticeLocalisingSink(StringBuilderNoteHtmlSink(sb), strings)
            var i = 0
            while (i < text.length) {
                val end = minOf(text.length, i + chunk)
                sink.append(text, i, end)
                i = end
            }
            sink.flush()
            return sb.toString()
        }

        for (strings in listOf(enStrings, zhStrings)) {
            val noticeText = escapeHtmlOracle(strings[R.string.reader_note_oversized_truncated_notice])
            val expectedMarkerCopy = "<p><em>$noticeText</em></p>"
            if (strings === enStrings) assertEquals(109, expectedMarkerCopy.length)
            if (strings === zhStrings) assertEquals(42, expectedMarkerCopy.length)
            assertEquals(expectedMarkerCopy, localizeNoteNotices(m2, strings))

            assertEquals("whole m2", expectedMarkerCopy, runParts(listOf(m2), strings))
            assertEquals("chars m2", expectedMarkerCopy, runParts(m2.map { it.toString() }, strings))
            for (cut in 1 until m2.length) {
                assertEquals(
                    "m2 split $cut",
                    expectedMarkerCopy,
                    runParts(listOf(m2.substring(0, cut), m2.substring(cut)), strings)
                )
            }
            for (prefixLen in listOf(1, 10, 30, 58)) {
                val prefix = m1.take(prefixLen)
                val input = prefix + m2
                val expected = localizeNoteNotices(input, strings)
                assertEquals("m1 prefix $prefixLen", prefix + expectedMarkerCopy, expected)
                assertEquals("prefix m2 parts $prefixLen", expected, runParts(listOf(prefix, m2), strings))
                assertEquals("prefix m2 chunks $prefixLen", expected, runChunks(input, 3, strings))
            }
            for (input in listOf(
                m1 + m2,
                m2 + m1,
                legacyOversizedHtml + m2,
                legacyTruncatedHtml + m2.take(48) + "x"
            )) {
                val expected = localizeNoteNotices(input, strings)
                assertEquals("mixed", expected, runChunks(input, 7, strings))
                assertEquals("mixed chars", expected, runParts(input.map { it.toString() }, strings))
            }
        }
    }

    @Test
    fun noticeLocalisingSinkWriteBase64WithPendingMatchesTextReference() {
        val m1 = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER
        val m2 = NoteStoredNotice.TRUNCATED_END_MARKER
        val pendingPrefixes = listOf(
            "<",
            m2.take(33),
            m2.dropLast(1),
            m1.dropLast(1),
            "<p data-zoterood-note-notice=\""
        )
        val byteArrays = listOf(
            byteArrayOf(0),
            byteArrayOf(0, 1),
            byteArrayOf(0, 1, 2),
            ByteArray(20_000) { (it * 31 + 7).toByte() }
        )
        for (strings in listOf(enStrings, zhStrings)) {
            for (prefix in pendingPrefixes) {
                for (bytes in byteArrays) {
                    val expected = localizeNoteNotices(prefix + base64(bytes), strings)
                    val sb = StringBuilder()
                    val spy = SpySink(StringBuilderNoteHtmlSink(sb))
                    val sink = NoteNoticeLocalisingSink(spy, strings)
                    sink.append(prefix)
                    sink.writeBase64(bytes)
                    sink.flush()
                    assertEquals(
                        "pending writeBase64 prefix=${prefix.length} bytes=${bytes.size}",
                        expected,
                        sb.toString()
                    )
                    assertEquals("pending writeBase64 must not fast-forward", 0, spy.base64Calls)
                }
            }
            val bytes = byteArrayOf(9, 8, 7, 6, 5)
            val sb = StringBuilder()
            val spy = SpySink(StringBuilderNoteHtmlSink(sb))
            val sink = NoteNoticeLocalisingSink(spy, strings)
            sink.writeBase64(bytes)
            sink.flush()
            assertEquals(base64(bytes), sb.toString())
            assertEquals(1, spy.base64Calls)
            assertArrayEquals(bytes, spy.lastBase64!!)
        }
    }

    @Test
    fun noticeLocalisingSinkEagerlyReadsBothNoticeCopiesLikeLegacy() {
        val oversizeId = R.string.reader_note_oversized_inline_images_notice
        val truncatedId = R.string.reader_note_oversized_truncated_notice
        val placeholderId = R.string.reader_note_web_view_empty_note_html
        val recording = RecordingStrings(enStrings)
        val sb = StringBuilder()
        val sink = NoteNoticeLocalisingSink(StringBuilderNoteHtmlSink(sb), recording)
        assertEquals(2, recording.total())
        assertEquals(1, recording.count(oversizeId))
        assertEquals(1, recording.count(truncatedId))
        sink.append("<p>no markers here</p>")
        sink.flush()
        assertEquals("<p>no markers here</p>", sb.toString())
        assertEquals(2, recording.total())

        recording.reset()
        val emptyDoc = buildEditorialNoteHtml(
            rawHtml = "",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            systemLocale = Locale.US,
            strings = recording
        )
        assertTrue(emptyDoc.contains(enStrings[placeholderId]))
        assertEquals(0, recording.count(oversizeId))
        assertEquals(0, recording.count(truncatedId))
        assertEquals(1, recording.count(placeholderId))
        assertEquals(1, recording.total())

        recording.reset()
        val emptyMeasure =
            measureEditorialBodyChars("", false, recording, emptyMap(), NoteImageInlineLimits())
        assertEquals(0L, emptyMeasure.chars)
        assertEquals(false, emptyMeasure.hasNonWhitespace)
        assertEquals(0, recording.total())
    }

    private data class IntoCase(
        val name: String,
        val rawHtml: String,
        val inlineImages: Map<String, NoteImageLocalResult>,
        val expectedBody: String,
        val expectedMetadata: NoteSanitizedImageMetadata,
        val expectBase64: Boolean
    )

    @Test
    fun streamedBase64MatchesJdkEncoderForLengthsAndSeededRandomBytes() {
        val lengths = listOf(
            0, 1, 2, 3, 4, 5, 6, 7, 57, 58, 59,
            12_287, 12_288, 12_289, 16_383, 16_384, 16_385, 65_536, 65_537, 65_538
        )
        val random = Random(20261224)
        val samples = ArrayList<ByteArray>()
        for (n in lengths) {
            samples += ByteArray(n) { (it * 73 + 11).toByte() }
        }
        repeat(50) {
            val bytes = ByteArray(random.nextInt(200_001))
            random.nextBytes(bytes)
            samples += bytes
        }
        for (bytes in samples) {
            val expected = Base64.getEncoder().encodeToString(bytes)
            val sb = StringBuilder()
            StringBuilderNoteHtmlSink(sb).writeBase64(bytes)
            assertEquals("writeBase64 n=${bytes.size}", expected, sb.toString())
            val chunks = StringBuilder()
            encodeStandardBase64Chunks(bytes) { chars, len -> chunks.append(chars, 0, len) }
            assertEquals("chunks n=${bytes.size}", expected, chunks.toString())
        }
    }

    @Test
    fun streamedBase64AppendsInBoundedChunks() {
        val n = 200_000
        val bytes = ByteArray(n) { (it * 17 + 3).toByte() }
        val expected = Base64.getEncoder().encodeToString(bytes)
        val sb = StringBuilder()
        val lens = ArrayList<Int>()
        val sink = StringBuilderNoteHtmlSink(sb, base64ChunkObserver = { lens += it })
        sink.writeBase64(bytes)
        assertEquals(expected, sb.toString())
        assertEquals(18, lens.size)
        assertTrue("chunk max ${lens.maxOrNull()}", lens.maxOrNull()!! <= NOTE_BASE64_CHUNK_CHARS)
        assertEquals("sum", 4L * ((n.toLong() + 2L) / 3L), lens.sum().toLong())
        val totalGroups = n / 3
        val fullChunks = totalGroups / (NOTE_BASE64_CHUNK_BYTES / 3)
        assertEquals(16, fullChunks)
        assertEquals("full chunks", fullChunks, lens.count { it == NOTE_BASE64_CHUNK_CHARS })
        assertEquals(4520, lens[lens.lastIndex - 1])
        assertEquals(4, lens.last())

        val sb2 = StringBuilder()
        val lens2 = ArrayList<Int>()
        val sink2 = StringBuilderNoteHtmlSink(sb2, base64ChunkObserver = { lens2 += it })
        sink2.writeBase64(bytes).writeBase64(bytes)
        assertEquals(expected + expected, sb2.toString())
        assertTrue(lens2.all { it <= NOTE_BASE64_CHUNK_CHARS })

        val emptyLens = ArrayList<Int>()
        val emptySb = StringBuilder()
        StringBuilderNoteHtmlSink(emptySb, base64ChunkObserver = { emptyLens += it })
            .writeBase64(ByteArray(0))
        assertEquals(0, emptyLens.size)
        assertEquals("", emptySb.toString())
    }

    @Test
    fun countingSinkWriteBase64CountsWithoutBuffering() {
        val bytes = ByteArray(1_000_003)
        val sink = CountingNoteHtmlSink()
        assertSame(sink, sink.writeBase64(bytes))
        assertEquals(4L * ((1_000_003L + 2L) / 3L), sink.count)
        assertTrue(sink.hasNonWhitespace)

        val emptySink = CountingNoteHtmlSink()
        assertSame(emptySink, emptySink.writeBase64(ByteArray(0)))
        assertEquals(0L, emptySink.count)
        assertEquals(false, emptySink.hasNonWhitespace)

        // E-P15-3: CharArray subrange with non-zero start and end < chars.size
        val chars = "  ab  ".toCharArray()
        val rangeSink = CountingNoteHtmlSink()
        assertSame(rangeSink, rangeSink.append(chars, 2, 4))
        assertEquals(2L, rangeSink.count)
        assertTrue(rangeSink.hasNonWhitespace)
        rangeSink.append(chars, 0, 2)
        assertEquals(4L, rangeSink.count)
        assertTrue(rangeSink.hasNonWhitespace)

        val wsChars = "xx  yy".toCharArray()
        val wsSink = CountingNoteHtmlSink()
        wsSink.append(wsChars, 2, 4)
        assertEquals(2L, wsSink.count)
        assertEquals(false, wsSink.hasNonWhitespace)
        wsSink.append(wsChars, 4, 6)
        assertEquals(4L, wsSink.count)
        assertTrue(wsSink.hasNonWhitespace)

        val seqSink = CountingNoteHtmlSink()
        seqSink.append("zz\tqzz", 2, 4)
        assertEquals(2L, seqSink.count)
        assertTrue(seqSink.hasNonWhitespace)
        seqSink.append(' ')
        assertEquals(3L, seqSink.count)
        assertTrue(seqSink.hasNonWhitespace)
        val seqWsSink = CountingNoteHtmlSink()
        seqWsSink.append("zz  zz", 2, 4)
        assertEquals(2L, seqWsSink.count)
        assertEquals(false, seqWsSink.hasNonWhitespace)
        seqWsSink.append(" \u00A0\u3000")
        assertEquals(5L, seqWsSink.count)
        assertEquals(false, seqWsSink.hasNonWhitespace)
    }

    @Test
    fun countingPassEncodesNoBase64WithinAllocationBudget() {
        val imageSize = 1_048_576
        val bigBytes = pngHeader(1, 1) + ByteArray(imageSize - 33)
        assertEquals(imageSize, bigBytes.size)
        val raw = "<img alt=\"A\" data-attachment-key=\"KEYA0001\">"
        val images = mapOf("KEYA0001" to available("KEYA0001", bigBytes, NoteImageMime.PNG, 1, 1))
        val limits = NoteImageInlineLimits()
        val prefix =
            "<img alt=\"A\" data-attachment-key=\"KEYA0001\" src=\"data:image/png;base64,"
        val expectedChars = 4L * ((imageSize.toLong() + 2L) / 3L) + prefix.length.toLong() + 2L
        val mx = hostThreadAllocation()
        if (mx == null) {
            val measure = measureEditorialBodyChars(raw, false, enStrings, images, limits)
            assertEquals(expectedChars, measure.chars)
            assertTrue(measure.hasNonWhitespace)
            throw AssertionError(countingPassAllocationUnavailableMessage())
        }
        val failure = AtomicReference<Throwable?>()
        val charsRef = AtomicLong(-1L)
        val nonWsRef = AtomicLong(-1L)
        val allocatedRef = AtomicLong(-1L)
        val worker = Thread {
            try {
                measureEditorialBodyChars(raw, false, enStrings, images, limits)
                val before = mx.allocatedBytes(Thread.currentThread().id)
                val measure = measureEditorialBodyChars(raw, false, enStrings, images, limits)
                val after = mx.allocatedBytes(Thread.currentThread().id)
                charsRef.set(measure.chars)
                nonWsRef.set(if (measure.hasNonWhitespace) 1L else 0L)
                allocatedRef.set(after - before)
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        worker.name = "c1a-counting-pass-allocation-probe"
        worker.start()
        worker.join(60_000L)
        if (worker.isAlive) {
            worker.interrupt()
            throw AssertionError("counting pass allocation probe did not finish within 60s")
        }
        failure.get()?.let { throw AssertionError("counting pass allocation probe failed", it) }
        assertEquals(expectedChars, charsRef.get())
        assertEquals(1L, nonWsRef.get())
        val allocated = allocatedRef.get()
        assertTrue(
            "counting-pass allocated=$allocated expected < ${512L * 1024L}",
            allocated < 512L * 1024L
        )
    }

    @Test
    fun streamedInlineWritesIntoOutputWithoutWholeDataUriString() {
        val bytes = pngHeader(1, 1) + ByteArray(262_144 - 33)
        val raw = "<img alt=\"A\" data-attachment-key=\"KEYA0001\">"
        val images = mapOf("KEYA0001" to available("KEYA0001", bytes, NoteImageMime.PNG, 1, 1))
        val limits = NoteImageInlineLimits()
        val expected =
            "<img alt=\"A\" data-attachment-key=\"KEYA0001\" src=\"data:image/png;base64,${base64(bytes)}\">"
        val sb = StringBuilder()
        val spy = SpySink(StringBuilderNoteHtmlSink(sb))
        val metadata = sanitizeNoteHtmlWithImagesInto(
            output = spy,
            rawHtml = raw,
            darkTheme = false,
            strings = enStrings,
            inlineImages = images,
            imageLimits = limits,
            emitImageFallbacks = true
        )
        assertEquals(expected, sb.toString())
        assertEquals(1, spy.base64Calls)
        assertArrayEquals(bytes, spy.lastBase64!!)
        assertTrue("maxCharAppend=${spy.maxCharAppend}", spy.maxCharAppend <= 512)
        assertTrue("maxRangeAppend=${spy.maxRangeAppend}", spy.maxRangeAppend <= 512)
        assertEquals(
            NoteSanitizedImageMetadata(
                listOf("KEYA0001"),
                listOf("KEYA0001"),
                emptyList(),
                hasKeyedImageMarkup = true
            ),
            metadata
        )
        val wrapper = sanitizeNoteHtmlWithImages(
            rawHtml = raw,
            darkTheme = false,
            strings = enStrings,
            inlineImages = images,
            imageLimits = limits,
            emitImageFallbacks = true
        )
        assertEquals(expected, wrapper.html)
        assertEquals(metadata, wrapper.metadata())
    }

    @Test
    fun sanitizeIntoWritesBytesThroughSingleSinkAndMatchesLegacyWrapper() {
        val labelUnavailable = enStrings[R.string.reader_note_inline_image_unavailable_placeholder]
        val key65 = "A".repeat(65)
        val key129 = "A".repeat(129)
        val availableMap = mapOf("KEYA0001" to available("KEYA0001", pngBytes22))
        val oversizedMap = mapOf(
            "KEYA0001" to NoteImageLocalResult.Unavailable(
                "KEYA0001",
                NoteImageUnavailableReason.IMAGE_TOO_LARGE
            )
        )
        val cases = listOf(
            IntoCase(
                "bad_key_hyphen",
                "<img alt=\"A\" data-attachment-key=\"BAD-KEY\">",
                emptyMap(),
                fallbackPiece(" alt=\"A\"", "A", labelUnavailable),
                NoteSanitizedImageMetadata(emptyList(), emptyList(), emptyList(), true),
                false
            ),
            IntoCase(
                "bad_key_space",
                "<img data-attachment-key=\"ABCD 1234\">",
                emptyMap(),
                fallbackPiece("", null, labelUnavailable),
                NoteSanitizedImageMetadata(emptyList(), emptyList(), emptyList(), true),
                false
            ),
            IntoCase(
                "bad_key_empty",
                "<img data-attachment-key=\"\">",
                emptyMap(),
                fallbackPiece("", null, labelUnavailable),
                NoteSanitizedImageMetadata(emptyList(), emptyList(), emptyList(), true),
                false
            ),
            IntoCase(
                "bad_key_boolean",
                "<img data-attachment-key>",
                emptyMap(),
                fallbackPiece("", null, labelUnavailable),
                NoteSanitizedImageMetadata(emptyList(), emptyList(), emptyList(), true),
                false
            ),
            IntoCase(
                "bad_key_entity",
                "<img data-attachment-key=\"&#65;BCD1234\">",
                emptyMap(),
                fallbackPiece("", null, labelUnavailable),
                NoteSanitizedImageMetadata(emptyList(), emptyList(), emptyList(), true),
                false
            ),
            IntoCase(
                "bad_key_129",
                "<img data-attachment-key=\"$key129\">",
                emptyMap(),
                fallbackPiece("", null, labelUnavailable),
                NoteSanitizedImageMetadata(emptyList(), emptyList(), emptyList(), true),
                false
            ),
            IntoCase(
                "bad_key_65_omitted_list",
                "<img data-attachment-key=\"$key65\">",
                emptyMap(),
                fallbackPiece(" data-attachment-key=\"$key65\"", null, labelUnavailable),
                NoteSanitizedImageMetadata(emptyList(), emptyList(), listOf(key65), true),
                false
            ),
            IntoCase(
                "authored_base64_valid",
                "<img src=\"data:image/png;base64,iVBORw0KGgo=\">",
                emptyMap(),
                "<img src=\"data:image/png;base64,iVBORw0KGgo=\">",
                emptyMetadata,
                false
            ),
            IntoCase(
                "authored_svg_invalid",
                "<img src=\"data:image/svg+xml;base64,PHN2Zz4=\">",
                emptyMap(),
                "<img>",
                emptyMetadata,
                false
            ),
            IntoCase(
                "keyed_available",
                "<img alt=\"A\" data-attachment-key=\"KEYA0001\">",
                availableMap,
                inlinedTag(" alt=\"A\" data-attachment-key=\"KEYA0001\""),
                NoteSanitizedImageMetadata(
                    listOf("KEYA0001"),
                    listOf("KEYA0001"),
                    emptyList(),
                    true
                ),
                true
            ),
            IntoCase(
                "keyed_unavailable_oversized",
                "<img alt=\"A\" data-attachment-key=\"KEYA0001\">",
                oversizedMap,
                fallbackPiece(
                    " alt=\"A\" data-attachment-key=\"KEYA0001\"",
                    "A",
                    enStrings[R.string.reader_note_inline_image_oversized_placeholder]
                ),
                NoteSanitizedImageMetadata(
                    listOf("KEYA0001"),
                    emptyList(),
                    listOf("KEYA0001"),
                    true
                ),
                false
            ),
            IntoCase(
                "keyed_missing",
                "<img data-attachment-key=\"MISSINGKEY\">",
                emptyMap(),
                fallbackPiece(" data-attachment-key=\"MISSINGKEY\"", null, labelUnavailable),
                NoteSanitizedImageMetadata(
                    listOf("MISSINGKEY"),
                    emptyList(),
                    listOf("MISSINGKEY"),
                    true
                ),
                false
            ),
            IntoCase(
                "plain_text",
                "<p>plain text</p>",
                emptyMap(),
                "<p>plain text</p>",
                emptyMetadata,
                false
            )
        )
        for (case in cases) {
            val sb = StringBuilder()
            val spy = SpySink(StringBuilderNoteHtmlSink(sb))
            val metadata = sanitizeNoteHtmlWithImagesInto(
                output = spy,
                rawHtml = case.rawHtml,
                darkTheme = false,
                strings = enStrings,
                inlineImages = case.inlineImages,
                imageLimits = NoteImageInlineLimits(),
                emitImageFallbacks = true
            )
            val wrapper = sanitizeNoteHtmlWithImages(
                rawHtml = case.rawHtml,
                darkTheme = false,
                strings = enStrings,
                inlineImages = case.inlineImages,
                imageLimits = NoteImageInlineLimits(),
                emitImageFallbacks = true
            )
            assertEquals("${case.name} body", case.expectedBody, sb.toString())
            assertEquals("${case.name} wrapper body", sb.toString(), wrapper.html)
            assertEquals("${case.name} metadata", case.expectedMetadata, metadata)
            assertEquals("${case.name} wrapper metadata", case.expectedMetadata, wrapper.metadata())
            if (case.expectBase64) {
                assertEquals("${case.name} base64 calls", 1, spy.base64Calls)
                assertArrayEquals("${case.name} original bytes", pngBytes22, spy.lastBase64!!)
            } else {
                assertEquals("${case.name} no base64 calls", 0, spy.base64Calls)
            }
        }
    }

    @Test
    fun inlineImageDataUriMatchesLegacyDataUriForAllSupportedMimes() {
        val fixtures = listOf(
            NoteImageMime.PNG to pngBytes22,
            NoteImageMime.JPEG to jpegBytes(2, 2),
            NoteImageMime.GIF to gifBytes(2, 2),
            NoteImageMime.WEBP to webpVp8xBytes(2, 2)
        )
        val raw = "<img data-attachment-key=\"KEYA0001\">"
        for ((mime, bytes) in fixtures) {
            val images = mapOf(
                "KEYA0001" to available("KEYA0001", bytes, mime, width = 2, height = 2)
            )
            val expectedTag =
                "<img data-attachment-key=\"KEYA0001\" src=\"data:${mime.value};base64,${base64(bytes)}\">"
            val doc = buildDoc(raw, inlineImages = images)
            assertEquals("mime=${mime.value} tag occurrences", 1, occurrences(doc, expectedTag))
            assertEquals("mime=${mime.value} src occurrences", 1, occurrences(doc, " src=\""))
            assertEquals(
                "mime=${mime.value} body",
                expectedTag,
                renderBody(raw, enStrings, images)
            )
            val wrapper = sanitizeNoteHtmlWithImages(
                rawHtml = raw,
                darkTheme = false,
                strings = enStrings,
                inlineImages = images,
                emitImageFallbacks = true
            )
            assertEquals("mime=${mime.value} wrapper", expectedTag, wrapper.html)
        }
    }

    @Test
    fun editorialBodyMeasureMatchesLocalizedSanitizedOutputLength() {
        val cases = listOf(
            MeasureInput("empty", "", enStrings, emptyMap()),
            MeasureInput("space", " ", enStrings, emptyMap()),
            MeasureInput("newline_tab", "\n\t", enStrings, emptyMap()),
            MeasureInput("nbsp", "\u00A0", enStrings, emptyMap()),
            MeasureInput("u3000", "\u3000", enStrings, emptyMap()),
            MeasureInput("nbsp_u3000_space", " \u00A0\u3000 ", enStrings, emptyMap()),
            MeasureInput("plain_en", "<p>hello <strong>world</strong></p>", enStrings, emptyMap()),
            MeasureInput("plain_zh", "<p>中文笔记内容 😀</p>", zhStrings, emptyMap()),
            MeasureInput("marker_only_en", NoteStoredNotice.TRUNCATED_END_MARKER, enStrings, emptyMap()),
            MeasureInput("marker_only_zh", NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER, zhStrings, emptyMap()),
            MeasureInput("legacy_en", legacyOversizedHtml, enStrings, emptyMap()),
            MeasureInput("legacy_zh", legacyTruncatedHtml, zhStrings, emptyMap()),
            MeasureInput(
                "keyed_unavailable",
                "<img alt=\"A\" data-attachment-key=\"KEYA0001\">",
                enStrings,
                emptyMap()
            ),
            MeasureInput(
                "keyed_available",
                "<img alt=\"A\" data-attachment-key=\"KEYA0001\">",
                enStrings,
                mapOf("KEYA0001" to available("KEYA0001", pngBytes22))
            ),
            MeasureInput(
                "keyed_oversized_reason",
                "<img data-attachment-key=\"KEYA0001\">",
                enStrings,
                mapOf(
                    "KEYA0001" to NoteImageLocalResult.Unavailable(
                        "KEYA0001",
                        NoteImageUnavailableReason.IMAGE_TOO_LARGE
                    )
                )
            ),
            MeasureInput(
                "authored_ok",
                "<img src=\"data:image/png;base64,iVBORw0KGgo=\">",
                enStrings,
                emptyMap()
            ),
            MeasureInput(
                "authored_bad",
                "<img src=\"data:image/svg+xml;base64,PHN2Zz4=\">",
                enStrings,
                emptyMap()
            ),
            MeasureInput(
                "script_language",
                "<script>console.log('x')</script><p>visible</p>",
                enStrings,
                emptyMap()
            ),
            MeasureInput(
                "mixed_keyed_text",
                "<p>mixed 混合</p><img data-attachment-key=\"KEYA0001\"><img data-attachment-key=\"MISSINGKEY\">",
                enStrings,
                mapOf("KEYA0001" to available("KEYA0001", pngBytes22))
            ),
            MeasureInput("exact_limit", "a".repeat(1_048_576), enStrings, emptyMap()),
            MeasureInput("over_limit", "<p>" + "x".repeat(1_048_576) + "</p>", enStrings, emptyMap())
        )
        for (input in cases) {
            val expected = localizeNoteNotices(
                sanitizeNoteHtmlWithImages(
                    rawHtml = input.rawHtml,
                    darkTheme = false,
                    strings = input.strings,
                    inlineImages = input.inlineImages,
                    imageLimits = input.imageLimits,
                    emitImageFallbacks = true
                ).html,
                input.strings
            )
            val measure = measureEditorialBodyChars(
                input.rawHtml,
                false,
                input.strings,
                input.inlineImages,
                input.imageLimits
            )
            assertEquals("${input.name} chars", expected.length.toLong(), measure.chars)
            assertEquals("${input.name} hasNonWhitespace", expected.isNotBlank(), measure.hasNonWhitespace)
        }
    }

    @Test
    fun editorialBodyMeasureCountsDuplicatesFallbacksAndAuthoredUris() {
        val raw4 = "<img alt=\"A\" data-attachment-key=\"KEYA0001\">".repeat(4)
        val bytes = pngBytes22
        val exactLimits = NoteImageInlineLimits(maxImages = 4, maxTotalBytes = 4L * bytes.size)
        val tightLimits = NoteImageInlineLimits(maxImages = 4, maxTotalBytes = 4L * bytes.size - 1L)
        val availMap = mapOf("KEYA0001" to available("KEYA0001", bytes))
        val oversizedMap = mapOf(
            "KEYA0001" to NoteImageLocalResult.Unavailable(
                "KEYA0001",
                NoteImageUnavailableReason.IMAGE_TOO_LARGE
            )
        )
        val rawMixed = "<p>混合 mixed</p>" +
            "<img alt=\"A\" data-attachment-key=\"KEYA0001\">" +
            "<img alt=\"B\" data-attachment-key=\"MISSINGKEY\">" +
            "<img src=\"data:image/png;base64,iVBORw0KGgo=\">" +
            "<img src=\"data:image/svg+xml;base64,PHN2Zz4=\">" +
            "<img data-attachment-key=\"BAD-KEY\">"
        val (percentRaw, _, percentExpected) = percentAuthoredSmallExpected()
        val cases = listOf(
            MeasureInput(
                "duplicate_exact_budget",
                raw4,
                enStrings,
                availMap,
                exactLimits,
                expectedInlined = 4,
                expectedUnavailableFallbacks = 0,
                expectedOversizedFallbacks = 0
            ),
            MeasureInput(
                "duplicate_tight_budget",
                raw4,
                enStrings,
                availMap,
                tightLimits,
                expectedInlined = 3,
                expectedUnavailableFallbacks = 0,
                expectedOversizedFallbacks = 1
            ),
            MeasureInput(
                "duplicate_unavailable_oversized",
                raw4,
                enStrings,
                oversizedMap,
                expectedInlined = 0,
                expectedUnavailableFallbacks = 0,
                expectedOversizedFallbacks = 4
            ),
            MeasureInput(
                "duplicate_empty_map",
                raw4,
                enStrings,
                emptyMap(),
                expectedInlined = 0,
                expectedUnavailableFallbacks = 4,
                expectedOversizedFallbacks = 0
            ),
            MeasureInput(
                "mixed_keyed_and_authored",
                rawMixed,
                enStrings,
                availMap,
                expectedInlined = 1,
                expectedUnavailableFallbacks = 2,
                expectedOversizedFallbacks = 0
            ),
            MeasureInput("authored_percent_small", percentRaw, enStrings, emptyMap())
        )
        val labelUnavailable = enStrings[R.string.reader_note_inline_image_unavailable_placeholder]
        val labelOversized = enStrings[R.string.reader_note_inline_image_oversized_placeholder]
        for (input in cases) {
            val expected = localizeNoteNotices(
                sanitizeNoteHtmlWithImages(
                    rawHtml = input.rawHtml,
                    darkTheme = false,
                    strings = input.strings,
                    inlineImages = input.inlineImages,
                    imageLimits = input.imageLimits,
                    emitImageFallbacks = true
                ).html,
                input.strings
            )
            val measure = measureEditorialBodyChars(
                input.rawHtml,
                false,
                input.strings,
                input.inlineImages,
                input.imageLimits
            )
            assertEquals("${input.name} chars", expected.length.toLong(), measure.chars)
            assertEquals("${input.name} hasNonWhitespace", expected.isNotBlank(), measure.hasNonWhitespace)
            input.expectedInlined?.let {
                assertEquals(
                    "${input.name} inlined occurrences",
                    it,
                    occurrences(expected, "data:image/png;base64,$pngB64")
                )
            }
            input.expectedUnavailableFallbacks?.let {
                assertEquals(
                    "${input.name} unavailable fallbacks",
                    it,
                    occurrences(
                        expected,
                        "<span class=\"zoterood-note-image-fallback-label\">$labelUnavailable</span>"
                    )
                )
            }
            input.expectedOversizedFallbacks?.let {
                assertEquals(
                    "${input.name} oversized fallbacks",
                    it,
                    occurrences(
                        expected,
                        "<span class=\"zoterood-note-image-fallback-label\">$labelOversized</span>"
                    )
                )
            }
            if (input.name == "authored_percent_small") {
                assertEquals(percentExpected, expected)
            }
            if (input.name == "mixed_keyed_and_authored") {
                assertTrue(expected.contains("data:image/png;base64,iVBORw0KGgo="))
                assertFalse(expected.contains("data:image/svg+xml"))
            }
        }
    }

    @Test
    fun blankMeasuredNoteWritesPlaceholderWithoutBodyPass() {
        val raw = "<!-- data-attachment-key -->" + " ".repeat(900_000)
        val availableMap = mapOf("KEYA0001" to available("KEYA0001", pngBytes22))
        val placeholder = enStrings[R.string.reader_note_web_view_empty_note_html]
        val oversizeId = R.string.reader_note_oversized_inline_images_notice
        val truncatedId = R.string.reader_note_oversized_truncated_notice
        val placeholderId = R.string.reader_note_web_view_empty_note_html
        val measure = measureEditorialBodyChars(
            raw,
            false,
            enStrings,
            availableMap,
            NoteImageInlineLimits()
        )
        assertEquals(900_000L, measure.chars)
        assertEquals(false, measure.hasNonWhitespace)

        val recording = RecordingStrings(enStrings)
        val measureRecording = measureEditorialBodyChars(
            raw,
            false,
            recording,
            availableMap,
            NoteImageInlineLimits()
        )
        assertEquals(900_000L, measureRecording.chars)
        assertEquals(false, measureRecording.hasNonWhitespace)
        assertEquals(2, recording.total())
        assertEquals(1, recording.count(oversizeId))
        assertEquals(1, recording.count(truncatedId))
        assertEquals(0, recording.count(placeholderId))

        recording.reset()
        val doc = buildEditorialNoteHtml(
            rawHtml = raw,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            systemLocale = Locale.US,
            strings = recording,
            inlineImages = availableMap
        )
        assertTrue(doc.contains(placeholder))
        assertTrue("doc length ${doc.length}", doc.length < 20_000)
        assertFalse(doc.contains(" ".repeat(1000)))
        assertEquals(2, recording.count(oversizeId) + recording.count(truncatedId))
        assertEquals(1, recording.count(placeholderId))
        assertEquals(3, recording.total())
        assertEquals(expectedEditorialDoc(placeholder, "en-US"), doc)
    }

    private fun assertExactCapacityCase(
        name: String,
        rawHtml: String,
        languageTag: String,
        inlineImages: Map<String, NoteImageLocalResult>,
        expectedLocalizedBody: String,
        expectedUnlocalizedBody: String,
        expectedMetadata: NoteSanitizedImageMetadata
    ) {
        val limits = NoteImageInlineLimits()
        val measure = measureEditorialBodyChars(rawHtml, false, enStrings, inlineImages, limits)
        val (written, writtenMetadata) = writeBody(
            rawHtml,
            enStrings,
            inlineImages,
            limits,
            emitImageFallbacks = true
        )
        assertEquals("$name measure.chars", written.length.toLong(), measure.chars)
        assertEquals(
            "$name measure.hasNonWhitespace",
            written.any { !it.isWhitespace() },
            measure.hasNonWhitespace
        )
        assertEquals("$name written body", expectedLocalizedBody, written)
        assertEquals("$name write metadata", expectedMetadata, writtenMetadata)

        val wrapper = sanitizeNoteHtmlWithImages(
            rawHtml = rawHtml,
            darkTheme = false,
            strings = enStrings,
            inlineImages = inlineImages,
            imageLimits = limits,
            emitImageFallbacks = true
        )
        assertEquals("$name wrapper body", expectedUnlocalizedBody, wrapper.html)
        assertEquals("$name wrapper metadata", expectedMetadata, wrapper.metadata())

        val buildDoc = buildDoc(
            rawHtml,
            enStrings,
            inlineImages,
            limits,
            documentLanguage = languageTag,
            systemLocale = Locale.US
        )
        assertEquals(
            "$name build doc",
            expectedEditorialDoc(expectedLocalizedBody, languageTag),
            buildDoc
        )
    }

    @Test
    fun exactCapacityMatchesWriteLengthOnAdversarialTokenizerCorpus() {
        for (c in keyedCases()) {
            for (variant in listOf(MapVariant.EMPTY, MapVariant.UNAVAILABLE, MapVariant.AVAILABLE)) {
                val expectedBody = expectedKeyedBody(c, emit = true, variant = variant)
                assertExactCapacityCase(
                    name = "${c.name}/$variant",
                    rawHtml = c.rawHtml,
                    languageTag = c.languageTag,
                    inlineImages = mapFor(variant),
                    expectedLocalizedBody = expectedBody,
                    expectedUnlocalizedBody = expectedBody,
                    expectedMetadata = expectedKeyedMetadata(c, variant)
                )
            }
        }
        for (c in fixedCases()) {
            for (variant in listOf(MapVariant.EMPTY, MapVariant.UNAVAILABLE)) {
                assertExactCapacityCase(
                    name = "${c.name}/$variant",
                    rawHtml = c.rawHtml,
                    languageTag = c.languageTag,
                    inlineImages = mapFor(variant),
                    expectedLocalizedBody = c.expectedLocalizedBody,
                    expectedUnlocalizedBody = c.expectedUnlocalizedBody,
                    expectedMetadata = emptyMetadata
                )
            }
        }

        // Empty, blank and >1 MiB boundary semantics of the exact measure path.
        val placeholder = enStrings[R.string.reader_note_web_view_empty_note_html]
        val emptyMeasure =
            measureEditorialBodyChars("", false, enStrings, emptyMap(), NoteImageInlineLimits())
        assertEquals(0L, emptyMeasure.chars)
        assertEquals(false, emptyMeasure.hasNonWhitespace)
        assertEquals(expectedEditorialDoc(placeholder, "en-US"), buildDoc(""))

        val blankMeasure =
            measureEditorialBodyChars("   ", false, enStrings, emptyMap(), NoteImageInlineLimits())
        assertEquals(3L, blankMeasure.chars)
        assertEquals(false, blankMeasure.hasNonWhitespace)
        assertEquals(expectedEditorialDoc(placeholder, "en-US"), buildDoc("   "))

        val overRaw = "<".repeat(1_048_577)
        val expectedOverFallback = enStrings.format(
            R.string.reader_note_web_view_oversized_plain_text_html,
            "&lt;".repeat(200_000)
        )
        val overMeasure =
            measureEditorialBodyChars(overRaw, false, enStrings, emptyMap(), NoteImageInlineLimits())
        assertEquals(expectedOverFallback.length.toLong(), overMeasure.chars)
        assertEquals(true, overMeasure.hasNonWhitespace)
        assertEquals(
            expectedEditorialDoc(expectedOverFallback, "en"),
            buildDoc(overRaw, documentLanguage = "en")
        )
    }

    @Test
    fun oldWrapperExactCapacityMatchesOutputOnAdversarialCorpus() {
        val limits = NoteImageInlineLimits()
        fun checkCase(
            name: String,
            rawHtml: String,
            emit: Boolean,
            variant: MapVariant,
            images: Map<String, NoteImageLocalResult>,
            expectedBody: String,
            expectedMeta: NoteSanitizedImageMetadata
        ) {
            val tag = "$name emit=$emit $variant"
            val counter = CountingNoteHtmlSink()
            sanitizeNoteHtmlWithImagesInto(
                output = counter,
                rawHtml = rawHtml,
                darkTheme = false,
                strings = enStrings,
                inlineImages = images,
                imageLimits = limits,
                emitImageFallbacks = emit
            )
            val result = sanitizeNoteHtmlWithImages(
                rawHtml = rawHtml,
                darkTheme = false,
                strings = enStrings,
                inlineImages = images,
                imageLimits = limits,
                emitImageFallbacks = emit
            )
            assertEquals("$tag counter.count", expectedBody.length.toLong(), counter.count)
            assertEquals(
                "$tag counter.hasNonWhitespace",
                expectedBody.any { !it.isWhitespace() },
                counter.hasNonWhitespace
            )
            assertEquals("$tag html.length == counter.count", counter.count, result.html.length.toLong())
            assertEquals("$tag html oracle", expectedBody, result.html)
            assertEquals("$tag metadata", expectedMeta, result.metadata())
        }

        for (c in keyedCases()) {
            for (emit in listOf(false, true)) {
                for (variant in listOf(MapVariant.EMPTY, MapVariant.AVAILABLE, MapVariant.UNAVAILABLE)) {
                    checkCase(
                        c.name,
                        c.rawHtml,
                        emit,
                        variant,
                        mapFor(variant),
                        expectedKeyedBody(c, emit, variant),
                        expectedKeyedMetadata(c, variant)
                    )
                }
            }
            assertEquals(
                "sanitizeNoteHtml ${c.name}",
                sanitizeNoteHtmlWithImages(c.rawHtml, false, enStrings).html,
                sanitizeNoteHtml(c.rawHtml, false, enStrings)
            )
        }
        for (c in fixedCases()) {
            for (emit in listOf(false, true)) {
                for (variant in listOf(MapVariant.EMPTY, MapVariant.AVAILABLE, MapVariant.UNAVAILABLE)) {
                    checkCase(
                        c.name,
                        c.rawHtml,
                        emit,
                        variant,
                        mapFor(variant),
                        c.expectedUnlocalizedBody,
                        emptyMetadata
                    )
                }
            }
            assertEquals(
                "sanitizeNoteHtml ${c.name}",
                sanitizeNoteHtmlWithImages(c.rawHtml, false, enStrings).html,
                sanitizeNoteHtml(c.rawHtml, false, enStrings)
            )
        }

        // F alt expansion through the htmlToSafePlainTextFallback(emitImageFallbacks = true) path.
        val alt964 = "A".repeat(964)
        val raw200k = "<img alt=\"$alt964\" data-attachment-key=\"K\">".repeat(200)
        assertEquals(200_000, raw200k.length)
        val attrs200k = " alt=\"$alt964\" data-attachment-key=\"K\""
        val fallback200k = fallbackPiece(
            attrs200k,
            alt964,
            enStrings[R.string.reader_note_inline_image_unavailable_placeholder]
        )
        val wrapper200 = sanitizeNoteHtmlWithImages(
            rawHtml = raw200k,
            darkTheme = false,
            strings = enStrings,
            emitImageFallbacks = true
        )
        assertEquals(fallback200k.repeat(200), wrapper200.html)
        val expectedPlain =
            (alt964 + " " + enStrings[R.string.reader_note_inline_image_unavailable_placeholder]).repeat(200)
        assertEquals(expectedPlain, htmlToSafePlainTextFallback(raw200k, enStrings))

        // F alt=1024 special characters through htmlToSafePlainTextFallback (emitImageFallbacks=true):
        // the visible alt is HTML-escaped once, then the plain-text fallback strips tags and unescapes.
        val unavailableLabel = enStrings[R.string.reader_note_inline_image_unavailable_placeholder]
        val plainLt1024 = "<".repeat(1024)
        val plainDq1024 = "\"".repeat(1024)
        val plainAmp1024 = "&".repeat(1024)
        val plainSq1024 = "'".repeat(1024)
        val plainNl1024 = "\n".repeat(1024)
        val plainAltCases = listOf(
            Pair(
                "<img alt=\"$plainLt1024\" data-attachment-key=\"K\">",
                "$plainLt1024 $unavailableLabel"
            ),
            Pair(
                "<img alt='$plainDq1024' data-attachment-key=\"K\">",
                "$plainDq1024 $unavailableLabel"
            ),
            Pair(
                "<img alt=\"$plainAmp1024\" data-attachment-key=\"K\">",
                "$plainAmp1024 $unavailableLabel"
            ),
            Pair(
                "<img alt=\"$plainSq1024\" data-attachment-key=\"K\">",
                "$plainSq1024 $unavailableLabel"
            ),
            Pair(
                "<img alt=\"$plainNl1024\" data-attachment-key=\"K\">",
                unavailableLabel
            ),
            Pair(
                "<img alt=\"${"&#60;".repeat(1024)}\" data-attachment-key=\"K\">",
                "$plainLt1024 $unavailableLabel"
            ),
            Pair(
                "<img alt=\"${"&quot;".repeat(1024)}\" data-attachment-key=\"K\">",
                "$plainDq1024 $unavailableLabel"
            )
        )
        for ((rawAlt, expectedPlainAlt) in plainAltCases) {
            assertEquals(
                "plain fallback alt length=${rawAlt.length}",
                expectedPlainAlt,
                htmlToSafePlainTextFallback(rawAlt, enStrings)
            )
        }

        // Empty raw and >1 MiB boundary branches stay byte-identical and bypass the counter.
        val empty = sanitizeNoteHtmlWithImages("", false, enStrings)
        assertEquals("", empty.html)
        assertEquals(emptyMetadata, empty.metadata())
        assertEquals("", sanitizeNoteHtml("", false, enStrings))

        val exactLimitRaw = "<p>" + "a".repeat(1_048_573)
        assertEquals(1_048_576, exactLimitRaw.length)
        val exactResult = sanitizeNoteHtmlWithImages(exactLimitRaw, false, enStrings)
        assertEquals(exactLimitRaw, exactResult.html)
        assertEquals(emptyMetadata, exactResult.metadata())
        val exactCounter = CountingNoteHtmlSink()
        sanitizeNoteHtmlWithImagesInto(
            output = exactCounter,
            rawHtml = exactLimitRaw,
            darkTheme = false,
            strings = enStrings,
            emitImageFallbacks = false
        )
        assertEquals(exactResult.html.length.toLong(), exactCounter.count)

        val overRaw = "<p>" + "a".repeat(1_048_574)
        assertEquals(1_048_577, overRaw.length)
        val expectedOver = enStrings.format(
            R.string.reader_note_web_view_oversized_plain_text_html,
            escapeHtmlOracle(overRaw.take(200_000))
        )
        val overResult = sanitizeNoteHtmlWithImages(overRaw, false, enStrings)
        assertEquals(expectedOver, overResult.html)
        assertEquals(emptyMetadata, overResult.metadata())
        assertEquals(expectedOver, sanitizeNoteHtml(overRaw, false, enStrings))
    }

    @Test
    fun duplicateOccurrencesStillReserveAndEncodePerOccurrence() {
        val raw = "<img alt=\"A\" data-attachment-key=\"KEYA0001\">".repeat(4)
        val bytes = pngBytes22
        val attrs = " alt=\"A\" data-attachment-key=\"KEYA0001\""
        val inlined = inlinedTag(attrs)
        val images = mapOf("KEYA0001" to available("KEYA0001", bytes))
        val exactLimits = NoteImageInlineLimits(maxImages = 4, maxTotalBytes = 4L * bytes.size)
        val exactExpected = inlined.repeat(4)
        val exactWrapper = sanitizeNoteHtmlWithImages(
            rawHtml = raw,
            darkTheme = false,
            strings = enStrings,
            inlineImages = images,
            imageLimits = exactLimits,
            emitImageFallbacks = true
        )
        assertEquals(exactExpected, exactWrapper.html)
        assertEquals(4, occurrences(exactWrapper.html, "data:image/png;base64,$pngB64"))
        assertEquals(
            NoteSanitizedImageMetadata(
                listOf("KEYA0001"),
                List(4) { "KEYA0001" },
                emptyList(),
                true
            ),
            exactWrapper.metadata()
        )
        assertEquals(
            expectedEditorialDoc(exactExpected, "en-US"),
            buildDoc(raw, inlineImages = images, imageLimits = exactLimits)
        )

        val tightLimits = NoteImageInlineLimits(maxImages = 4, maxTotalBytes = 4L * bytes.size - 1L)
        val tightExpected = inlined.repeat(3) + fallbackPiece(
            attrs,
            "A",
            enStrings[R.string.reader_note_inline_image_oversized_placeholder]
        )
        val tightWrapper = sanitizeNoteHtmlWithImages(
            rawHtml = raw,
            darkTheme = false,
            strings = enStrings,
            inlineImages = images,
            imageLimits = tightLimits,
            emitImageFallbacks = true
        )
        assertEquals(tightExpected, tightWrapper.html)
        assertEquals(3, occurrences(tightWrapper.html, "data:image/png;base64,$pngB64"))
        assertEquals(
            NoteSanitizedImageMetadata(
                listOf("KEYA0001"),
                List(3) { "KEYA0001" },
                listOf("KEYA0001"),
                true
            ),
            tightWrapper.metadata()
        )
        assertEquals(
            expectedEditorialDoc(tightExpected, "en-US"),
            buildDoc(raw, inlineImages = images, imageLimits = tightLimits)
        )
    }

    @Test
    fun budgetBoundaryJustEnoughAllowsAndOneLessExhaustsLatch() {
        val bytes = pngBytes22
        val raw = "<img alt=\"A\" data-attachment-key=\"KEYA0001\">".repeat(4)
        val images = mapOf("KEYA0001" to available("KEYA0001", bytes))
        val available = images.getValue("KEYA0001") as NoteImageLocalResult.Available
        val attrs = " alt=\"A\" data-attachment-key=\"KEYA0001\""
        val inlined = inlinedTag(attrs)
        val labelOversized = enStrings[R.string.reader_note_inline_image_oversized_placeholder]

        fun decideSequence(limits: NoteImageInlineLimits): Pair<List<NoteInlineImageDecision>, NoteInlineImageBudget> {
            val budget = NoteInlineImageBudget()
            val decisions = (1..4).map { decideInlineNoteImage(available, limits, budget) }
            return decisions to budget
        }

        val eightLimits = NoteImageInlineLimits(maxTotalPixels = 8L)
        val (eightDecisions, eightBudget) = decideSequence(eightLimits)
        assertTrue(eightDecisions[0] is NoteInlineImageDecision.Inlined)
        assertTrue(eightDecisions[1] is NoteInlineImageDecision.Inlined)
        assertTrue(eightDecisions[2] is NoteInlineImageDecision.Omitted)
        assertTrue(eightDecisions[3] is NoteInlineImageDecision.Omitted)
        assertEquals(
            NoteInlineImageFallbackKind.OVERSIZED,
            (eightDecisions[2] as NoteInlineImageDecision.Omitted).kind
        )
        assertEquals(
            NoteInlineImageFallbackKind.OVERSIZED,
            (eightDecisions[3] as NoteInlineImageDecision.Omitted).kind
        )
        assertTrue(eightBudget.isExhausted)
        assertEquals(2, eightBudget.imageCount)
        assertEquals(8L, eightBudget.totalPixels)
        assertEquals(66L, eightBudget.totalBytes)
        val eightExpected = inlined.repeat(2) +
            fallbackPiece(attrs, "A", labelOversized).repeat(2)
        val eightWrapper = sanitizeNoteHtmlWithImages(
            rawHtml = raw,
            darkTheme = false,
            strings = enStrings,
            inlineImages = images,
            imageLimits = eightLimits,
            emitImageFallbacks = true
        )
        assertEquals(eightExpected, eightWrapper.html)
        assertEquals(
            NoteSanitizedImageMetadata(
                listOf("KEYA0001"),
                List(2) { "KEYA0001" },
                List(2) { "KEYA0001" },
                true
            ),
            eightWrapper.metadata()
        )

        val sevenLimits = NoteImageInlineLimits(maxTotalPixels = 7L)
        val (sevenDecisions, sevenBudget) = decideSequence(sevenLimits)
        assertTrue(sevenDecisions[0] is NoteInlineImageDecision.Inlined)
        assertTrue(sevenDecisions[1] is NoteInlineImageDecision.Omitted)
        assertTrue(sevenDecisions[2] is NoteInlineImageDecision.Omitted)
        assertTrue(sevenDecisions[3] is NoteInlineImageDecision.Omitted)
        assertTrue(sevenBudget.isExhausted)
        assertEquals(1, sevenBudget.imageCount)
        assertEquals(4L, sevenBudget.totalPixels)
        val sevenExpected = inlined + fallbackPiece(attrs, "A", labelOversized).repeat(3)
        val sevenWrapper = sanitizeNoteHtmlWithImages(
            rawHtml = raw,
            darkTheme = false,
            strings = enStrings,
            inlineImages = images,
            imageLimits = sevenLimits,
            emitImageFallbacks = true
        )
        assertEquals(sevenExpected, sevenWrapper.html)
        assertEquals(1, occurrences(sevenWrapper.html, "data:image/png;base64,$pngB64"))

        val (oneDecisions, oneBudget) = decideSequence(NoteImageInlineLimits(maxImages = 1))
        assertTrue(oneDecisions[0] is NoteInlineImageDecision.Inlined)
        assertTrue(oneDecisions[1] is NoteInlineImageDecision.Omitted)
        assertTrue(oneBudget.isExhausted)
        assertEquals(1, oneBudget.imageCount)

        val (zeroDecisions, zeroBudget) = decideSequence(NoteImageInlineLimits(maxImages = 0))
        assertTrue(zeroDecisions.all { it is NoteInlineImageDecision.Omitted })
        assertTrue(zeroBudget.isExhausted)
        assertEquals(0, zeroBudget.imageCount)
        assertEquals(0L, zeroBudget.totalBytes)

        val allowBudget = NoteInlineImageBudget()
        assertTrue(
            decideInlineNoteImage(
                available,
                NoteImageInlineLimits(maxBytesPerImage = 33L),
                allowBudget
            ) is NoteInlineImageDecision.Inlined
        )
        assertEquals(1, allowBudget.imageCount)
        val rejectBudget = NoteInlineImageBudget()
        val rejected = decideInlineNoteImage(
            available,
            NoteImageInlineLimits(maxBytesPerImage = 32L),
            rejectBudget
        )
        assertTrue(rejected is NoteInlineImageDecision.Omitted)
        assertEquals(NoteInlineImageFallbackKind.OVERSIZED, (rejected as NoteInlineImageDecision.Omitted).kind)
        assertEquals(false, rejectBudget.isExhausted)
        assertEquals(0, rejectBudget.imageCount)
        assertEquals(0L, rejectBudget.totalBytes)

        val pixelOkBudget = NoteInlineImageBudget()
        assertTrue(
            decideInlineNoteImage(
                available,
                NoteImageInlineLimits(maxPixelsPerImage = 4L),
                pixelOkBudget
            ) is NoteInlineImageDecision.Inlined
        )
        val pixelRejectBudget = NoteInlineImageBudget()
        val pixelRejected = decideInlineNoteImage(
            available,
            NoteImageInlineLimits(maxPixelsPerImage = 3L),
            pixelRejectBudget
        )
        assertTrue(pixelRejected is NoteInlineImageDecision.Omitted)
        assertEquals(false, pixelRejectBudget.isExhausted)

        val totalLimits = NoteImageInlineLimits(maxTotalBytes = 33L)
        val (totalDecisions, totalBudget) = decideSequence(totalLimits)
        assertTrue(totalDecisions[0] is NoteInlineImageDecision.Inlined)
        assertTrue(totalDecisions[1] is NoteInlineImageDecision.Omitted)
        assertTrue(totalBudget.isExhausted)
        assertEquals(1, totalBudget.imageCount)
        assertEquals(33L, totalBudget.totalBytes)

        val fourAllowedLimits = NoteImageInlineLimits(maxImages = 4, maxTotalBytes = 132L)
        val (fourDecisions, _) = decideSequence(fourAllowedLimits)
        assertTrue(fourDecisions.all { it is NoteInlineImageDecision.Inlined })
    }

    @Test
    fun rejectedInlineImageDoesNotConsumeBudget() {
        val goodBytes = pngBytes22
        val good = available("GOODKEY", goodBytes)
        val emptyImage = available("BADKEY", ByteArray(0))
        val badMagicImage = available("BADKEY", byteArrayOf(0x00, 0x01, 0x02, 0x03))
        val labelUnavailable = enStrings[R.string.reader_note_inline_image_unavailable_placeholder]
        for (bad in listOf(emptyImage, badMagicImage)) {
            val limits = NoteImageInlineLimits(maxImages = 1)
            val budget = NoteInlineImageBudget()
            val badDecision = decideInlineNoteImage(bad, limits, budget)
            assertTrue(badDecision is NoteInlineImageDecision.Omitted)
            assertEquals(
                NoteInlineImageFallbackKind.UNAVAILABLE,
                (badDecision as NoteInlineImageDecision.Omitted).kind
            )
            assertEquals(false, budget.isExhausted)
            assertEquals(0, budget.imageCount)
            assertEquals(0L, budget.totalBytes)
            assertEquals(0L, budget.totalPixels)
            val goodDecision = decideInlineNoteImage(good, limits, budget)
            assertTrue(goodDecision is NoteInlineImageDecision.Inlined)
            assertEquals(1, budget.imageCount)
            assertEquals(goodBytes.size.toLong(), budget.totalBytes)
            assertEquals(4L, budget.totalPixels)
            assertEquals(false, budget.isExhausted)

            val images = mapOf("BADKEY" to bad, "GOODKEY" to good)
            val raw = "<img alt=\"A\" data-attachment-key=\"BADKEY\">" +
                "<img alt=\"B\" data-attachment-key=\"GOODKEY\">"
            val wrapper = sanitizeNoteHtmlWithImages(
                rawHtml = raw,
                darkTheme = false,
                strings = enStrings,
                inlineImages = images,
                imageLimits = limits,
                emitImageFallbacks = true
            )
            val expected = fallbackPiece(
                " alt=\"A\" data-attachment-key=\"BADKEY\"",
                "A",
                labelUnavailable
            ) + inlinedTag(" alt=\"B\" data-attachment-key=\"GOODKEY\"")
            assertEquals(expected, wrapper.html)
            assertEquals(
                NoteSanitizedImageMetadata(
                    listOf("BADKEY", "GOODKEY"),
                    listOf("GOODKEY"),
                    listOf("BADKEY"),
                    true
                ),
                wrapper.metadata()
            )
        }

        val tightLimits = NoteImageInlineLimits(maxBytesPerImage = 24L, maxTotalBytes = 24L)
        val hugeBytes = pngHeader(1, 1).copyOf(24) + ByteArray(1)
        val goodTightBytes = pngHeader(1, 1).copyOf(24)
        val huge = available("HUGEKEY", hugeBytes, NoteImageMime.PNG, 1, 1)
        val goodTight = available("GOODKEY", goodTightBytes, NoteImageMime.PNG, 1, 1)
        val tightBudget = NoteInlineImageBudget()
        val hugeDecision = decideInlineNoteImage(huge, tightLimits, tightBudget)
        assertTrue(hugeDecision is NoteInlineImageDecision.Omitted)
        assertEquals(
            NoteInlineImageFallbackKind.OVERSIZED,
            (hugeDecision as NoteInlineImageDecision.Omitted).kind
        )
        assertEquals(false, tightBudget.isExhausted)
        assertEquals(0, tightBudget.imageCount)
        val goodDecision = decideInlineNoteImage(goodTight, tightLimits, tightBudget)
        assertTrue(goodDecision is NoteInlineImageDecision.Inlined)
        assertEquals(1, tightBudget.imageCount)
        assertEquals(24L, tightBudget.totalBytes)
        assertEquals(1L, tightBudget.totalPixels)
        assertEquals(false, tightBudget.isExhausted)

        val images = mapOf("HUGEKEY" to huge, "GOODKEY" to goodTight)
        val raw = "<img data-attachment-key=\"HUGEKEY\"><img data-attachment-key=\"GOODKEY\">"
        val wrapper = sanitizeNoteHtmlWithImages(
            rawHtml = raw,
            darkTheme = false,
            strings = enStrings,
            inlineImages = images,
            imageLimits = tightLimits,
            emitImageFallbacks = true
        )
        val labelOversized = enStrings[R.string.reader_note_inline_image_oversized_placeholder]
        val expected = fallbackPiece(" data-attachment-key=\"HUGEKEY\"", null, labelOversized) +
            "<img data-attachment-key=\"GOODKEY\" src=\"data:image/png;base64,${base64(goodTightBytes)}\">"
        assertEquals(expected, wrapper.html)
        assertEquals(
            NoteSanitizedImageMetadata(
                listOf("HUGEKEY", "GOODKEY"),
                listOf("GOODKEY"),
                listOf("HUGEKEY"),
                true
            ),
            wrapper.metadata()
        )
    }

    @Test
    fun customLongAndNegativeLimitsDoNotOverflowOrCrash() {
        val bytes = pngBytes22
        val raw = "<p>x</p><img alt=\"A\" data-attachment-key=\"KEYA0001\">"
        val images = mapOf("KEYA0001" to available("KEYA0001", bytes))
        val expectedInlined = "<p>x</p>" +
            inlinedTag(" alt=\"A\" data-attachment-key=\"KEYA0001\"")
        val expectedFallback = "<p>x</p>" + fallbackPiece(
            " alt=\"A\" data-attachment-key=\"KEYA0001\"",
            "A",
            enStrings[R.string.reader_note_inline_image_oversized_placeholder]
        )
        val maxLimits = NoteImageInlineLimits(
            maxBytesPerImage = Long.MAX_VALUE,
            maxTotalBytes = Long.MAX_VALUE,
            maxPixelsPerImage = Long.MAX_VALUE,
            maxTotalPixels = Long.MAX_VALUE,
            maxImages = Int.MAX_VALUE
        )
        val maxDoc = buildDoc(raw, inlineImages = images, imageLimits = maxLimits)
        assertEquals(expectedEditorialDoc(expectedInlined, "en-US"), maxDoc)
        assertTrue("doc length ${maxDoc.length}", maxDoc.length < 20_000)
        assertEquals(expectedInlined, renderBody(raw, enStrings, images, maxLimits))

        val negativeLimits = listOf(
            NoteImageInlineLimits(-1L, -5L, -1L, -5L, -1),
            NoteImageInlineLimits(-1L, Long.MIN_VALUE, -1L, Long.MIN_VALUE, -1),
            NoteImageInlineLimits(0L, 0L, 0L, 0L, 0),
            NoteImageInlineLimits(Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE, Long.MIN_VALUE, Int.MIN_VALUE),
            NoteImageInlineLimits(Long.MAX_VALUE, -1L, Long.MAX_VALUE, -1L, 1),
            NoteImageInlineLimits(0L, Long.MAX_VALUE, 0L, Long.MAX_VALUE, Int.MAX_VALUE)
        )
        for (limits in negativeLimits) {
            val doc = buildDoc(raw, inlineImages = images, imageLimits = limits)
            assertEquals(expectedEditorialDoc(expectedFallback, "en-US"), doc)
            assertTrue("doc length ${doc.length}", doc.length < 20_000)
            val measured = measureEditorialBodyChars(raw, false, enStrings, images, limits)
            assertEquals(expectedFallback.length.toLong(), measured.chars)
            val plainDoc = buildDoc("<p>123</p>", inlineImages = images, imageLimits = limits)
            assertEquals(expectedEditorialDoc("<p>123</p>", "en-US"), plainDoc)
        }
        val hugeDoc = buildDoc(
            "<img data-attachment-key=\"KEYA0001\">",
            inlineImages = mapOf("KEYA0001" to available("KEYA0001", bytes)),
            imageLimits = maxLimits
        )
        assertTrue("huge-limit doc length ${hugeDoc.length}", hugeDoc.length < 20_000)
    }

    @Test
    fun hasImageKeysCollectionSemanticsReduceToHasKeyedImageMarkup() {
        val key65 = "A".repeat(65)
        val key129 = "A".repeat(129)
        val keyedExpectTrue = listOf(
            "<img data-attachment-key=\"BAD-KEY\">",
            "<img data-attachment-key=\"ABCD 1234\">",
            "<img data-attachment-key=\"\">",
            "<img data-attachment-key>",
            "<img data-attachment-key=\"&#65;BCD1234\">",
            "<img data-attachment-key=\"$key65\">",
            "<img data-attachment-key=\"$key129\">",
            "<img data-attachment-key=\"KEYA0001\">"
        )
        val maps: List<Map<String, NoteImageLocalResult>> = listOf(
            emptyMap(),
            mapOf("KEYA0001" to available("KEYA0001", pngBytes22)),
            mapOf(
                "KEYA0001" to NoteImageLocalResult.Unavailable(
                    "KEYA0001",
                    NoteImageUnavailableReason.IMAGE_TOO_LARGE
                )
            )
        )
        for (raw in keyedExpectTrue) {
            for (images in maps) {
                val result = sanitizeNoteHtmlWithImages(raw, false, enStrings, images)
                assertTrue("flag false for $raw", result.hasKeyedImageMarkup)
                val orSemantics = result.inlinedImageKeys.isNotEmpty() ||
                    result.omittedImageKeys.isNotEmpty() ||
                    result.referencedImageKeys.isNotEmpty() ||
                    result.hasKeyedImageMarkup
                assertEquals("OR semantics for $raw", result.hasKeyedImageMarkup, orSemantics)
                val emitResult = sanitizeNoteHtmlWithImages(
                    rawHtml = raw,
                    darkTheme = false,
                    strings = enStrings,
                    inlineImages = images,
                    emitImageFallbacks = true
                )
                assertTrue("emit flag false for $raw", emitResult.hasKeyedImageMarkup)
            }
        }
        val nonKeyed = listOf(
            "<img src=\"data:image/png;base64,iVBORw0KGgo=\">",
            "<p>plain text</p>",
            "<script><img data-attachment-key=\"KEYA0001\"></script>",
            "<!-- <img data-attachment-key=\"KEYA0001\"> -->",
            "<img alt=\"A\">"
        )
        for (raw in nonKeyed) {
            val result = sanitizeNoteHtmlWithImages(
                rawHtml = raw,
                darkTheme = false,
                strings = enStrings,
                inlineImages = mapOf("KEYA0001" to available("KEYA0001", pngBytes22))
            )
            assertFalse("flag true for $raw", result.hasKeyedImageMarkup)
            assertTrue(result.referencedImageKeys.isEmpty())
            assertTrue(result.inlinedImageKeys.isEmpty())
            assertTrue(result.omittedImageKeys.isEmpty())
            val orSemantics = result.inlinedImageKeys.isNotEmpty() ||
                result.omittedImageKeys.isNotEmpty() ||
                result.referencedImageKeys.isNotEmpty() ||
                result.hasKeyedImageMarkup
            assertEquals(result.hasKeyedImageMarkup, orSemantics)
        }
    }

    @Test
    fun emptyWhitespaceNbspAndNoticeOnlyNotesKeepPlaceholderSemantics() {
        val enPlaceholder = enStrings[R.string.reader_note_web_view_empty_note_html]
        val zhPlaceholder = zhStrings[R.string.reader_note_web_view_empty_note_html]
        val blanks = listOf("", " ", "\n\t", "\u00A0", "\u3000", "\u00A0\u3000", " \u00A0 ")
        assertTrue("\u00A0".isBlank())
        assertTrue("\u3000".isBlank())
        for (raw in blanks) {
            val docUs = buildDoc(raw, strings = enStrings, systemLocale = Locale.US)
            assertTrue("placeholder missing for raw=${raw.length}", docUs.contains(enPlaceholder))
            assertEquals("lang us", "en-US", languageOf(docUs))
            assertEquals(expectedEditorialDoc(enPlaceholder, "en-US"), docUs)
            val docCn = buildDoc(raw, strings = zhStrings, systemLocale = Locale.CHINA)
            assertTrue("zh placeholder missing for raw=${raw.length}", docCn.contains(zhPlaceholder))
            assertEquals("lang cn", "zh-CN", languageOf(docCn))
            assertEquals(expectedEditorialDoc(zhPlaceholder, "zh-CN"), docCn)
            val measure = measureEditorialBodyChars(
                raw,
                false,
                enStrings,
                emptyMap(),
                NoteImageInlineLimits()
            )
            assertEquals(raw.length.toLong(), measure.chars)
            assertEquals(false, measure.hasNonWhitespace)
        }

        val ignoredImages = mapOf("KEYA0001" to available("KEYA0001", pngBytes22))
        val emptyWithImages = buildEditorialNoteHtml(
            rawHtml = "",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            systemLocale = Locale.US,
            strings = enStrings,
            inlineImages = ignoredImages
        )
        assertTrue(emptyWithImages.contains(enPlaceholder))
        assertFalse(emptyWithImages.contains("data:image/png;base64,"))
        assertEquals(expectedEditorialDoc(enPlaceholder, "en-US"), emptyWithImages)

        val markerOnlyCases = listOf(
            NoteStoredNotice.TRUNCATED_END_MARKER to
                enNoticeCopy(R.string.reader_note_oversized_truncated_notice),
            NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER to
                enNoticeCopy(R.string.reader_note_oversized_inline_images_notice),
            legacyTruncatedHtml to
                enNoticeCopy(R.string.reader_note_oversized_truncated_notice),
            legacyOversizedHtml to
                enNoticeCopy(R.string.reader_note_oversized_inline_images_notice)
        )
        for ((raw, expectedCopy) in markerOnlyCases) {
            val doc = buildDoc(raw, strings = enStrings, systemLocale = Locale.US)
            assertFalse("marker-only must not use placeholder", doc.contains(enPlaceholder))
            assertTrue("localized copy missing", doc.contains(expectedCopy))
            val measure = measureEditorialBodyChars(
                raw,
                false,
                enStrings,
                emptyMap(),
                NoteImageInlineLimits()
            )
            assertEquals(expectedCopy.length.toLong(), measure.chars)
            assertEquals(true, measure.hasNonWhitespace)
        }
    }

    @Test
    fun largeInlinePayloadAndExplicitLanguageKeepLanguageTag() {
        val bigBytes = pngHeader(1, 1) + ByteArray(65_536)
        val images = mapOf("KEYA0001" to available("KEYA0001", bigBytes, NoteImageMime.PNG, 1, 1))
        val zhNoImage = "<p>这是中文笔记内容</p>"
        val zhWithImage = "<p>这是中文笔记内容</p><img alt=\"图\" data-attachment-key=\"KEYA0001\">"
        val zhBase = buildDoc(zhNoImage, strings = zhStrings, systemLocale = Locale.US)
        val zhInline = buildDoc(
            zhWithImage,
            strings = zhStrings,
            inlineImages = images,
            systemLocale = Locale.US
        )
        assertEquals("zh-CN", languageOf(zhBase))
        assertEquals(languageOf(zhBase), languageOf(zhInline))
        assertTrue(zhInline.contains("data:image/png;base64,"))
        assertTrue(zhInline.contains(base64(bigBytes)))

        val enNoImage = "<p>English note body</p>"
        val enWithImage = "<p>English note body</p><img data-attachment-key=\"KEYA0001\">"
        val enBase = buildDoc(enNoImage, strings = enStrings, systemLocale = Locale.US)
        val enInline = buildDoc(
            enWithImage,
            strings = enStrings,
            inlineImages = images,
            systemLocale = Locale.US
        )
        assertEquals("en", languageOf(enBase))
        assertEquals("en", languageOf(enInline))
        assertTrue(enInline.contains(base64(bigBytes)))

        val explicitJa = buildDoc(
            zhWithImage,
            strings = zhStrings,
            inlineImages = images,
            documentLanguage = "ja",
            systemLocale = Locale.US
        )
        assertEquals("ja", languageOf(explicitJa))
        val explicitJaEn = buildDoc(
            enWithImage,
            strings = enStrings,
            inlineImages = images,
            documentLanguage = " ja ",
            systemLocale = Locale.US
        )
        assertEquals("ja", languageOf(explicitJaEn))

        val invalidDoc = buildDoc(
            zhWithImage,
            strings = zhStrings,
            inlineImages = images,
            documentLanguage = "bad\" onclick=\"x",
            systemLocale = Locale.US
        )
        assertEquals("zh-CN", languageOf(invalidDoc))
        assertFalse(invalidDoc.contains("onclick"))
        assertFalse(invalidDoc.contains("bad"))
        assertEquals(zhInline, invalidDoc)
    }
}
