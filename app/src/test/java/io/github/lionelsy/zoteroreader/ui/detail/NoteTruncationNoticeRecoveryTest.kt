package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.data.zotero.StreamParseLimits
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroJsonParser
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader
import java.util.Locale

/**
 * H3-05 red-existing recovery tests for stored truncation notices swallowed by HTML sanitization
 * when a stored row was cut inside an unclosed structure.
 *
 * Only baseline symbols are referenced (`sanitizeNoteHtml`, `buildEditorialNoteHtml`,
 * `htmlToSafePlainTextFallback`, `escapeHtml`, `localizeNoteNotices` through the display paths,
 * `ZoteroJsonParser`, `StreamParseLimits`, `NoteStoredNotice` and the string fixtures): the seven
 * red methods fail on the baseline because the notice is lost, while the four [GREEN_GUARD]
 * methods already pass on the baseline and must stay green after the boundary framing fix.
 */
class NoteTruncationNoticeRecoveryTest {

    private val zh = ResourceFileAppStrings()
    private val en = EnglishTestStrings()

    private val markerTruncated = NoteStoredNotice.TRUNCATED_END_MARKER
    private val markerOversized = NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER

    // Older versions stored these Chinese sentences inside htmlContent; the test hardcodes them.
    private val legacyTruncatedLiteral =
        "<p><em>（笔记内容过大，已安全截断尾部以保障移动端稳定显示）</em></p>"
    private val legacyOversizedLiteral =
        "<p><em>（部分超大内嵌图片已省略以保障移动端稳定显示）</em></p>"

    private fun sanitize(raw: String, strings: AppStrings): String =
        sanitizeNoteHtml(raw, darkTheme = false, strings = strings)

    private fun editorialHtml(raw: String, strings: AppStrings, lang: String): String =
        buildEditorialNoteHtml(
            rawHtml = raw,
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = false,
            documentLanguage = lang,
            systemLocale = Locale.US,
            strings = strings
        )

    private fun plain(raw: String, strings: AppStrings): String =
        htmlToSafePlainTextFallback(raw, strings)

    private fun enTruncated(): String = en[R.string.reader_note_oversized_truncated_notice]

    private fun zhTruncated(): String = zh[R.string.reader_note_oversized_truncated_notice]

    private fun enOversized(): String = en[R.string.reader_note_oversized_inline_images_notice]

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

    private fun cutBody(structure: String): String =
        "a".repeat(999_950 - structure.length) + structure

    private fun truncatedByParser(raw: String) = ZoteroJsonParser.parseNote(
        "NOTE0001",
        1L,
        JsonObject(mapOf("note" to JsonPrimitive(raw))),
        { it }
    )

    private fun rowOfLength(target: Int, head: String, tail: String): String =
        head + "x".repeat(target - head.length - tail.length) + tail

    @Test
    fun parserTruncationInsideUnclosedStructuresStillShowsNotice() {
        val cases = listOf(
            "<span title=\"DQLEAK" to "DQLEAK",
            "<!-- CMTLEAK " to "CMTLEAK",
            "<span class=\"x\" data-x=\"TGLEAK\"" to "TGLEAK",
            "</span data-x=\"ETLEAK\"" to "ETLEAK",
            "<script>alert(1337)" to "alert(1337)",
            "<svg data-x=\"SVGLEAK\"><circle" to "SVGLEAK"
        )
        for ((structure, token) in cases) {
            val raw = cutBody(structure) + "z".repeat(120)
            val note = truncatedByParser(raw)
            assertTrue(
                "structure=$structure endsWith marker",
                note.htmlContent.endsWith(markerTruncated)
            )
            assertTrue(
                "structure=$structure length",
                note.htmlContent.length <= 1_000_000
            )
            assertTrue(
                "structure=$structure sanitized marker",
                sanitize(note.htmlContent, zh).contains(markerTruncated)
            )
            val doc = editorialHtml(note.htmlContent, en, "en")
            val fb = plain(note.htmlContent, en)
            assertEquals(
                "structure=$structure doc notice",
                1,
                occurrences(doc, escapeHtml(enTruncated()))
            )
            assertEquals(
                "structure=$structure fb notice",
                1,
                occurrences(fb, enTruncated())
            )
            assertFalse("structure=$structure doc attr", doc.contains("data-zoterood-note-notice"))
            assertFalse("structure=$structure fb attr", fb.contains("data-zoterood-note-notice"))
            assertTrue("structure=$structure doc body", doc.contains("a".repeat(32)))
            assertTrue("structure=$structure fb body", fb.contains("a".repeat(32)))
            assertFalse("structure=$structure doc token", doc.contains(token))
            assertFalse("structure=$structure fb token", fb.contains(token))
            assertFalse("structure=$structure fb tail", fb.endsWith("z".repeat(8)))
        }
    }

    @Test
    fun storedRowsCorruptedInsideUnclosedHtmlRevealNotice() {
        val cases = listOf(
            "<span title='ABCLEAK" to "ABCLEAK",
            "<span title=\"ABCLEAK" to "ABCLEAK",
            "<!-- SECRETXYZ " to "SECRETXYZ",
            "<!DOCTYPE DOCTYPLEAK " to "DOCTYPLEAK",
            "<?xml XMLPLEAK " to "XMLPLEAK",
            "<sp data-x=\"SPLEAK\"" to "SPLEAK",
            "<div data-x=\"DIVLEAK\"" to "DIVLEAK",
            "<span class=\"x\" data-x=\"SPANLEAK\"" to "SPANLEAK",
            "</span data-x=\"ETLEAK\"" to "ETLEAK",
            "<script>alert(1337)" to "alert(1337)",
            "<style>.x{color:STYLELEAK}" to "STYLELEAK",
            "<svg><circle data-x=\"CIRCLELEAK\"" to "CIRCLELEAK",
            "<template><div data-x=\"TEMPLEAK\"" to "TEMPLEAK",
            "<plaintext>PLAINLEAK" to "PLAINLEAK",
            "<span title=UNQLEAK" to "UNQLEAK",
            "<span data-zoterood-note-noti" to ""
        )
        for ((structure, token) in cases) {
            val stored = "<p>hello</p>" + structure + "\n" + markerTruncated
            val sanitized = sanitize(stored, zh)
            assertTrue(
                "structure=$structure sanitized marker",
                sanitized.contains(markerTruncated)
            )
            val doc = editorialHtml(stored, en, "en")
            assertEquals(
                "structure=$structure doc notice",
                1,
                occurrences(doc, escapeHtml(enTruncated()))
            )
            assertFalse("structure=$structure doc attr", doc.contains("data-zoterood-note-notice"))
            assertTrue("structure=$structure doc body", doc.contains("<p>hello</p>"))
            val fb = plain(stored, en)
            assertEquals(
                "structure=$structure fb notice",
                1,
                occurrences(fb, enTruncated())
            )
            assertFalse("structure=$structure fb attr", fb.contains("data-zoterood-note-notice"))
            if (token.isNotEmpty()) {
                assertFalse("structure=$structure sanitized token", sanitized.contains(token))
                assertFalse("structure=$structure doc token", doc.contains(token))
                assertFalse("structure=$structure fb token", fb.contains(token))
            }
        }
    }

    @Test
    fun legacyChineseRowsCorruptedInsideUnclosedHtmlAreLocalized() {
        val structures = listOf(
            "<span title='ABCLEAK",
            "<span title=\"ABCLEAK",
            "<!-- SECRETXYZ ",
            "<!DOCTYPE DOCTYPLEAK ",
            "<?xml XMLPLEAK ",
            "<sp data-x=\"SPLEAK\"",
            "<div data-x=\"DIVLEAK\"",
            "<span class=\"x\" data-x=\"SPANLEAK\"",
            "</span data-x=\"ETLEAK\"",
            "<script>alert(1337)",
            "<style>.x{color:STYLELEAK}",
            "<svg><circle data-x=\"CIRCLELEAK\"",
            "<template><div data-x=\"TEMPLEAK\"",
            "<plaintext>PLAINLEAK",
            "<span title=UNQLEAK",
            "<span data-zoterood-note-noti"
        )
        for (structure in structures) {
            val stored = "<p>hello</p>" + structure + "\n" + legacyTruncatedLiteral
            val enDoc = editorialHtml(stored, en, "en")
            assertEquals(
                "structure=$structure enDoc notice",
                1,
                occurrences(enDoc, escapeHtml(enTruncated()))
            )
            assertFalse(
                "structure=$structure enDoc chinese",
                enDoc.contains("笔记内容过大")
            )
            assertFalse(
                "structure=$structure enDoc attr",
                enDoc.contains("data-zoterood-note-notice")
            )
            val enFb = plain(stored, en)
            assertEquals(
                "structure=$structure enFb notice",
                1,
                occurrences(enFb, enTruncated())
            )
            assertFalse(
                "structure=$structure enFb chinese",
                enFb.contains("笔记内容过大")
            )
            val zhDoc = editorialHtml(stored, zh, "zh-CN")
            assertEquals(
                "structure=$structure zhDoc notice",
                1,
                occurrences(zhDoc, escapeHtml(zhTruncated()))
            )
            assertFalse(
                "structure=$structure zhDoc attr",
                zhDoc.contains("data-zoterood-note-notice")
            )
        }
    }

    @Test
    fun corruptedRowsWithStoredPrefixAndSuffixShowBothNoticesOnce() {
        val prefixes = listOf(markerOversized + "\n", legacyOversizedLiteral + "\n")
        val suffixes = listOf("\n" + markerTruncated, "\n" + legacyTruncatedLiteral)
        for (prefix in prefixes) {
            for (suffix in suffixes) {
                val raw = prefix + "<p>Body</p><span title='abc" + suffix
                assertTrue(
                    "prefix=${prefix.length} sanitized body",
                    sanitize(raw, zh).contains("<p>Body</p>")
                )
                val doc = editorialHtml(raw, en, "en")
                assertEquals(
                    "prefix=${prefix.length} doc oversized",
                    1,
                    occurrences(doc, escapeHtml(enOversized()))
                )
                assertEquals(
                    "prefix=${prefix.length} doc truncated",
                    1,
                    occurrences(doc, escapeHtml(enTruncated()))
                )
                assertFalse(
                    "prefix=${prefix.length} doc chinese oversized",
                    doc.contains("部分超大内嵌图片")
                )
                assertFalse(
                    "prefix=${prefix.length} doc chinese truncated",
                    doc.contains("笔记内容过大")
                )
                assertFalse(
                    "prefix=${prefix.length} doc attr",
                    doc.contains("data-zoterood-note-notice")
                )
                val fb = plain(raw, en)
                assertEquals(
                    "prefix=${prefix.length} fb oversized",
                    1,
                    occurrences(fb, enOversized())
                )
                assertEquals(
                    "prefix=${prefix.length} fb truncated",
                    1,
                    occurrences(fb, enTruncated())
                )
            }
        }
    }

    @Test
    fun fallbackAppendsStoredSuffixOnceWhenPrefixSwallowedNoticeInsideQuote() {
        val stored = "<p>hi</p><span title='" + markerTruncated + "y".repeat(200_000) +
            "</span>\n" + markerTruncated

        val fb = plain(stored, en)
        assertTrue(fb.contains("hi"))
        assertTrue(fb.startsWith("hi\n\n"))
        assertEquals(1, occurrences(fb, enTruncated()))
        assertFalse(fb.contains("data-zoterood-note-notice"))

        val doc = editorialHtml(stored, en, "en")
        assertEquals(1, occurrences(doc, escapeHtml(enTruncated())))
        assertTrue(doc.contains("hi"))
        assertTrue(doc.contains("<p>hi</p>"))
        assertFalse(doc.contains("data-zoterood-note-notice"))

        assertTrue(sanitize(stored, zh).contains(markerTruncated))
    }

    @Test
    fun streamedAndWholeTreeParserRowsMatchAndShowNotice() {
        val raw = "a".repeat(999934) + "<span title='abc'>" + "b".repeat(70) + "</span>"
        val json = "[{\"key\":\"STREAM01\",\"version\":1,\"meta\":[],\"data\":{\"key\":\"STREAM01\",\"version\":1,\"itemType\":\"note\",\"parentItem\":\"ITEM0001\",\"note\":" +
            ZoteroJsonParser.json.encodeToString(String.serializer(), raw) + "}}]"
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        val streamed = ZoteroJsonParser.parseItemsBatchStreaming(
            StringReader(json),
            StreamParseLimits(fullBufferThresholdChars = 0)
        )
        val legacyNote = legacy.notes.single()
        val streamedNote = streamed.notes.single()
        assertEquals(legacyNote.htmlContent, streamedNote.htmlContent)
        assertTrue(streamedNote.htmlContent.endsWith(markerTruncated))
        assertTrue(sanitize(streamedNote.htmlContent, zh).contains(markerTruncated))
        val doc = editorialHtml(streamedNote.htmlContent, en, "en")
        assertEquals(1, occurrences(doc, escapeHtml(enTruncated())))
        assertFalse(doc.contains("data-zoterood-note-notice"))
    }

    @Test
    fun hostilePayloadsEndingInStoredSuffixStaySanitized() {
        val storedRows = listOf(
            "<p>safe</p><img src=\"x\" onerror=\"alert(1337)\"><span title='abc\n" + markerTruncated,
            "<p>safe</p><a href=\"javascript:alert(1337)\"><span title='abc\n" + markerTruncated,
            "<p>safe</p><svg onload=\"alert(1337)\"><circle\n" + markerTruncated,
            "<p>safe</p><!-- <script>alert(1337)</script>\n" + markerTruncated,
            "<p>safe</p><style>body{background:url(javascript:alert(1337))}</style><span title=\"abc\n" + markerTruncated
        )
        val forbidden = listOf(
            "alert(1337)",
            "onerror",
            "onload",
            "javascript:",
            "<script",
            "<svg",
            "<style"
        )
        for ((index, stored) in storedRows.withIndex()) {
            val sanitized = sanitize(stored, zh)
            assertTrue("group $index sanitized marker", sanitized.contains(markerTruncated))
            for (token in forbidden) {
                assertFalse("group $index sanitized $token", sanitized.contains(token))
            }

            val doc = editorialHtml(stored, en, "en")
            assertEquals(
                "group $index doc notice",
                1,
                occurrences(doc, escapeHtml(enTruncated()))
            )
            assertFalse("group $index doc attr", doc.contains("data-zoterood-note-notice"))
            // The editorial document head always carries its own single <style> block, so the
            // dangerous-token scan covers the rendered note body (everything after <body>).
            val docBody = doc.substringAfter("<body>")
            for (token in forbidden) {
                assertFalse("group $index doc $token", docBody.contains(token))
            }

            val fb = plain(stored, en)
            assertEquals("group $index fb notice", 1, occurrences(fb, enTruncated()))
            assertFalse("group $index fb attr", fb.contains("data-zoterood-note-notice"))
            for (token in forbidden) {
                assertFalse("group $index fb $token", fb.contains(token))
            }
        }
    }

    /**
     * [GREEN_GUARD] Baseline passes this control; it must stay green after the fix.
     */
    @Test
    fun plainTextTruncationAndTagNameCoincidenceControls() {
        val raws = listOf(
            "p".repeat(1_000_100),
            "a".repeat(999_948) + "<p" + "z".repeat(200)
        )
        for ((index, raw) in raws.withIndex()) {
            val note = truncatedByParser(raw)
            assertTrue(
                "group $index endsWith marker",
                note.htmlContent.endsWith(markerTruncated)
            )
            assertTrue(
                "group $index sanitized marker",
                sanitize(note.htmlContent, zh).contains(markerTruncated)
            )
            val doc = editorialHtml(note.htmlContent, en, "en")
            assertEquals(
                "group $index doc notice",
                1,
                occurrences(doc, escapeHtml(enTruncated()))
            )
            assertFalse("group $index doc attr", doc.contains("data-zoterood-note-notice"))
            val fb = plain(note.htmlContent, en)
            assertEquals("group $index fb notice", 1, occurrences(fb, enTruncated()))
            if (index == 0) {
                assertTrue("group $index fb body", fb.contains("p".repeat(32)))
            }
        }
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     */
    @Test
    fun midBodyMarkersExtraAttributesAndMarkerOnlyKeepExistingSemantics() {
        val midOversized = "<p>before</p>" + markerOversized + "<p>after</p>"
        val midTruncated = "<p>before</p>\n" + markerTruncated + "<p>after</p>"
        val extraAttributes =
            "<p data-zoterood-note-notice=\"truncated-end\" class=\"notice\"></p>"
        val trailingOversized = "<p>Body</p>" + markerOversized
        val bareTruncatedControl = "<p>hello</p><span title='abc"

        assertEquals(midOversized, sanitize(midOversized, en))
        assertEquals(midTruncated, sanitize(midTruncated, en))
        assertEquals(extraAttributes, sanitize(extraAttributes, en))

        for (raw in listOf(midOversized, trailingOversized)) {
            val doc = editorialHtml(raw, en, "en")
            assertEquals(1, occurrences(doc, escapeHtml(enOversized())))
            assertFalse(doc.contains("data-zoterood-note-notice"))
        }

        val midTruncatedDoc = editorialHtml(midTruncated, en, "en")
        assertEquals(1, occurrences(midTruncatedDoc, escapeHtml(enTruncated())))

        val extraAttributesDoc = editorialHtml(extraAttributes, en, "en")
        assertFalse(extraAttributesDoc.contains(enTruncated()))
        assertTrue(
            extraAttributesDoc.contains("data-zoterood-note-notice=\"truncated-end\"")
        )
        assertTrue(extraAttributesDoc.contains("class=\"notice\""))

        val emptyNoteHtml = en[R.string.reader_note_web_view_empty_note_html]
        for (raw in listOf(markerTruncated, "\n" + markerTruncated, "   " + markerTruncated)) {
            val doc = editorialHtml(raw, en, "en")
            assertFalse(doc.contains(emptyNoteHtml))
            assertEquals(1, occurrences(doc, escapeHtml(enTruncated())))
        }

        assertEquals("<p>hello</p>", sanitize(bareTruncatedControl, en))
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     */
    @Test
    fun intactPrefixSuffixRowsKeepByteIdenticalSanitizedOutput() {
        val prefixes = listOf(markerOversized + "\n", legacyOversizedLiteral + "\n")
        val suffixes = listOf("\n" + markerTruncated, "\n" + legacyTruncatedLiteral)
        val raws = ArrayList<String>()
        for (prefix in prefixes) {
            for (suffix in suffixes) {
                raws.add(prefix + "<p>Body</p>" + suffix)
            }
        }
        raws.add(markerOversized + "\n" + "<p>Body</p>\n" + markerTruncated)
        raws.add(legacyOversizedLiteral + "\n" + "<p>Body</p>\n" + legacyTruncatedLiteral)

        for (raw in raws) {
            assertEquals(raw, sanitize(raw, zh))
            val doc = editorialHtml(raw, en, "en")
            assertEquals(1, occurrences(doc, escapeHtml(enOversized())))
            assertEquals(1, occurrences(doc, escapeHtml(enTruncated())))
            assertFalse(doc.contains("部分超大内嵌图片"))
            assertFalse(doc.contains("笔记内容过大"))
            assertFalse(doc.contains("data-zoterood-note-notice"))
            val fb = plain(raw, en)
            assertEquals(1, occurrences(fb, enOversized()))
            assertEquals(1, occurrences(fb, enTruncated()))
        }
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     */
    @Test
    fun fallbackBoundaryAt200kShowsNoticeOnceWithoutDuplicates() {
        val row = rowOfLength(200_000, "<p>", "</p>\n" + markerTruncated)
        val raws = listOf(
            row,
            rowOfLength(200_001, "<p>", "</p>\n" + markerTruncated),
            "<p>" + "x".repeat(200_000) + "</p>" + markerTruncated,
            row + "<p>tail</p>\n" + markerTruncated,
            "<p>a</p>" + markerOversized + "\n" + "x".repeat(200_100) + "\n" + markerTruncated
        )
        for ((index, raw) in raws.withIndex()) {
            val fb = plain(raw, en)
            assertFalse("group $index attr", fb.contains("data-zoterood-note-notice"))
            if (index == 4) {
                assertEquals("group $index fb oversized", 1, occurrences(fb, enOversized()))
                assertEquals("group $index fb truncated", 1, occurrences(fb, enTruncated()))
            } else {
                assertEquals("group $index fb truncated", 1, occurrences(fb, enTruncated()))
            }
            if (index == 0 || index == 1) {
                assertFalse("group $index leaked </p>", fb.contains("</p>"))
            }
            if (index == 3) {
                assertFalse("group $index fb oversized", fb.contains(enOversized()))
                assertFalse("group $index leaked tail", fb.contains("tail"))
            }
        }
    }
}
