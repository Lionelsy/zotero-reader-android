package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroJsonParser
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/**
 * red-newapi tests for H3-05: [splitStoredNoticeBoundary] only separates the four canonical stored
 * notice prefix/suffix forms (current language-neutral marker or older Chinese sentence, each with
 * its single LF separator), returns unframed input by reference, keeps `prefix + bodyOf + suffix`
 * byte-identical to the raw row, and shares kinds/forms/resource ids with the display localizer.
 */
class NoteStoredNoticeBoundaryTest {

    private val zh = ResourceFileAppStrings()
    private val en = EnglishTestStrings()

    private val markerOversized = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER
    private val markerTruncated = NoteStoredNotice.TRUNCATED_END_MARKER

    private fun sanitize(raw: String, strings: AppStrings): String =
        sanitizeNoteHtml(raw, darkTheme = false, strings = strings)

    private fun runtime(vararg parts: String): String {
        val builder = StringBuilder()
        for (part in parts) builder.append(part)
        return builder.toString()
    }

    private fun assertFramedBoundary(raw: String, body: String, prefix: String, suffix: String) {
        val f = splitStoredNoticeBoundary(raw)
        assertTrue(f.hasFraming && f.hasPrefix && f.hasSuffix)
        assertEquals(prefix, f.prefix)
        assertEquals(suffix, f.suffix)
        assertEquals(StoredNoteNoticeKind.OVERSIZED_INLINE_IMAGES, f.prefixKind)
        assertEquals(StoredNoteNoticeKind.TRUNCATED_END, f.suffixKind)
        assertEquals(body, f.bodyOf(raw))
        assertEquals(raw, f.prefix + f.bodyOf(raw) + f.suffix)
        assertEquals(prefix.length, f.bodyStart)
        assertEquals(raw.length - suffix.length, f.bodyEnd)
        assertEquals(f.bodyEnd - f.bodyStart, f.bodyOf(raw).length)
        assertEquals(body.length, f.bodyOf(raw).length)
        assertEquals(raw.length, f.prefix.length + f.bodyOf(raw).length + f.suffix.length)
    }

    @Test
    fun boundaryFormsCoverCurrentAndLegacyPrefixAndSuffix() {
        val body = "<p>Body</p>"
        val prefixes = listOf(
            NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER + "\n",
            LEGACY_OVERSIZED_INLINE_IMAGES_HTML + "\n"
        )
        val suffixes = listOf(
            "\n" + NoteStoredNotice.TRUNCATED_END_MARKER,
            "\n" + LEGACY_NOTE_TRUNCATED_END_HTML
        )
        for (prefix in prefixes) {
            for (suffix in suffixes) {
                assertFramedBoundary(prefix + body + suffix, body, prefix, suffix)
            }
        }

        val parserPrefix = ZoteroJsonParser.OVERSIZED_BASE64_NOTICE_HTML
        val parserSuffix = ZoteroJsonParser.OVERSIZED_NOTE_TRUNCATED_NOTICE_HTML
        assertFramedBoundary(parserPrefix + body + parserSuffix, body, parserPrefix, parserSuffix)

        val currentPrefix = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER + "\n"
        val currentSuffix = "\n" + NoteStoredNotice.TRUNCATED_END_MARKER
        val loneLtBody = "<p>x</p><"
        val loneLtRaw = currentPrefix + loneLtBody + currentSuffix
        val loneLtBoundary = splitStoredNoticeBoundary(loneLtRaw)
        assertEquals(loneLtBody, loneLtBoundary.bodyOf(loneLtRaw))
        assertEquals(9, loneLtBoundary.bodyEnd - loneLtBoundary.bodyStart)
        assertEquals(loneLtRaw, loneLtBoundary.prefix + loneLtBoundary.bodyOf(loneLtRaw) + loneLtBoundary.suffix)
        assertEquals(currentPrefix + "<p>x</p>&lt;" + currentSuffix, sanitize(loneLtRaw, zh))

        val measureInputs = listOf(
            loneLtRaw,
            "<p>Body</p>" + "\n" + NoteStoredNotice.TRUNCATED_END_MARKER
        )
        for (raw in measureInputs) {
            val sb = StringBuilder()
            val localizer = NoteNoticeLocalisingSink(StringBuilderNoteHtmlSink(sb), zh)
            sanitizeNoteHtmlWithImagesInto(
                output = localizer,
                rawHtml = raw,
                darkTheme = false,
                strings = zh,
                inlineImages = emptyMap(),
                imageLimits = NoteImageInlineLimits(),
                emitImageFallbacks = true
            )
            localizer.flush()
            val measure = measureEditorialBodyChars(raw, false, zh, emptyMap(), NoteImageInlineLimits())
            assertEquals(sb.length.toLong(), measure.chars)
            assertEquals(sb.any { !it.isWhitespace() }, measure.hasNonWhitespace)
        }
    }

    @Test
    fun prefixOnlyAndSuffixOnlyFormsSplitCorrectly() {
        val body = "<p>Body</p>"
        val prefixForms = listOf(
            NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER + "\n",
            LEGACY_OVERSIZED_INLINE_IMAGES_HTML + "\n"
        )
        for (prefix in prefixForms) {
            val raw = prefix + body
            val f = splitStoredNoticeBoundary(raw)
            assertTrue(f.hasPrefix && !f.hasSuffix)
            assertEquals("", f.suffix)
            assertNull(f.suffixKind)
            assertEquals(body, f.bodyOf(raw))
            assertEquals(raw, f.prefix + f.bodyOf(raw) + f.suffix)
        }

        val suffixForms = listOf(
            "\n" + NoteStoredNotice.TRUNCATED_END_MARKER,
            "\n" + LEGACY_NOTE_TRUNCATED_END_HTML
        )
        for (suffix in suffixForms) {
            val raw = body + suffix
            val f = splitStoredNoticeBoundary(raw)
            assertTrue(!f.hasPrefix && f.hasSuffix)
            assertEquals("", f.prefix)
            assertNull(f.prefixKind)
            assertEquals(body, f.bodyOf(raw))
            assertEquals(raw, f.prefix + f.bodyOf(raw) + f.suffix)
        }

        val crlfSuffixRaw = body + "\r\n" + NoteStoredNotice.TRUNCATED_END_MARKER
        val crlfBoundary = splitStoredNoticeBoundary(crlfSuffixRaw)
        assertTrue(crlfBoundary.hasSuffix && !crlfBoundary.hasPrefix)
        assertEquals("\n" + NoteStoredNotice.TRUNCATED_END_MARKER, crlfBoundary.suffix)
        assertEquals(StoredNoteNoticeKind.TRUNCATED_END, crlfBoundary.suffixKind)
        assertEquals(body + "\r", crlfBoundary.bodyOf(crlfSuffixRaw))
        assertEquals(crlfSuffixRaw, crlfBoundary.prefix + crlfBoundary.bodyOf(crlfSuffixRaw) + crlfBoundary.suffix)
    }

    @Test
    fun unframedInputsKeepReferenceAndExactBounds() {
        val body = "<p>Body</p>"
        val plain = runtime("<p>Plain</p>")
        val inputs = listOf(
            "",
            plain,
            runtime(NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER),
            runtime(NoteStoredNotice.TRUNCATED_END_MARKER),
            runtime("<p>before</p>", markerOversized, "<p>after</p>"),
            runtime("<p>before</p>\n", markerTruncated, "<p>after</p>"),
            runtime("<p data-zoterood-note-notice=\"truncated-end\" class=\"notice\"></p>"),
            runtime("<p>Body</p>", markerOversized),
            runtime(body, markerTruncated),
            runtime(body, LEGACY_NOTE_TRUNCATED_END_HTML),
            runtime(markerOversized, body),
            runtime(markerOversized, "\r\n", body),
            runtime("<p data-zoterood-note-notice=\"other\"></p>")
        )
        for (raw in inputs) {
            val f = splitStoredNoticeBoundary(raw)
            assertFalse("expected unframed: ${raw.take(60)}", f.hasFraming)
            assertEquals("", f.prefix)
            assertEquals("", f.suffix)
            assertNull(f.prefixKind)
            assertNull(f.suffixKind)
            assertEquals(0, f.bodyStart)
            assertEquals(raw.length, f.bodyEnd)
            assertSame(raw, f.bodyOf(raw))
        }
    }

    @Test
    fun reconstructionMatchesRawForSeededPrefixSuffixBodyCombinations() {
        val random = Random(20261228)
        val prefixForms = listOf(
            "",
            NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER + "\n",
            LEGACY_OVERSIZED_INLINE_IMAGES_HTML + "\n"
        )
        val suffixForms = listOf(
            "",
            "\n" + NoteStoredNotice.TRUNCATED_END_MARKER,
            "\n" + LEGACY_NOTE_TRUNCATED_END_HTML
        )
        val bodyTokens = listOf(
            "<p>Body</p>",
            "<span title='abc",
            "<!-- c",
            "<script>x",
            "&lt;",
            "中文",
            "<",
            "\n",
            "<p>x</p><"
        )
        repeat(500) {
            val prefix = prefixForms[random.nextInt(prefixForms.size)]
            val suffix = suffixForms[random.nextInt(suffixForms.size)]
            val body = buildString {
                repeat(random.nextInt(9)) {
                    append(bodyTokens[random.nextInt(bodyTokens.size)])
                }
            }
            val raw = prefix + body + suffix
            val f = splitStoredNoticeBoundary(raw)
            assertEquals(raw, f.prefix + f.bodyOf(raw) + f.suffix)
            val expectedPrefixKind =
                if (prefix.isEmpty()) null else StoredNoteNoticeKind.OVERSIZED_INLINE_IMAGES
            val expectedSuffixKind =
                if (suffix.isEmpty()) null else StoredNoteNoticeKind.TRUNCATED_END
            assertEquals(expectedPrefixKind, f.prefixKind)
            assertEquals(expectedSuffixKind, f.suffixKind)
            assertEquals(body, f.bodyOf(raw))
            if (prefix.isEmpty() && suffix.isEmpty()) {
                assertSame(raw, f.bodyOf(raw))
            }
        }
    }

    @Test
    fun storedNoticeTableSharesKindsFormsAndResourceIds() {
        assertEquals(2, STORED_NOTE_NOTICES.size)
        assertEquals(
            listOf(StoredNoteNoticeKind.OVERSIZED_INLINE_IMAGES, StoredNoteNoticeKind.TRUNCATED_END),
            STORED_NOTE_NOTICES.map { it.kind }
        )
        val oversized = STORED_NOTE_NOTICES[0]
        val truncated = STORED_NOTE_NOTICES[1]
        assertEquals(NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER, oversized.marker)
        assertEquals(LEGACY_OVERSIZED_INLINE_IMAGES_HTML, oversized.legacyHtml)
        assertEquals(R.string.reader_note_oversized_inline_images_notice, oversized.textResId)
        assertEquals(NoteStoredNotice.TRUNCATED_END_MARKER, truncated.marker)
        assertEquals(LEGACY_NOTE_TRUNCATED_END_HTML, truncated.legacyHtml)
        assertEquals(R.string.reader_note_oversized_truncated_notice, truncated.textResId)
        for (notice in STORED_NOTE_NOTICES) {
            val expectedCopy = escapeHtml(en[notice.textResId])
            assertTrue(localizeNoteNotices(notice.marker, en).contains(expectedCopy))
            assertTrue(localizeNoteNotices(notice.legacyHtml, en).contains(expectedCopy))
        }
    }
}
