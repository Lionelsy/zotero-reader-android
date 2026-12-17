package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The PDF picker has to tell two PDFs with the same filename apart without changing the layout:
 * the key prefix sits at the start of the row so a single-line ellipsis cannot cut it off.
 */
class PdfPickerDisplayNameTest {

    private val strings = ResourceFileAppStrings()

    private fun pdfAttachment(key: String, filename: String): AttachmentEntity =
        AttachmentEntity(
            key = key,
            filename = filename,
            contentType = "application/pdf"
        )

    @Test
    fun sameNamedAttachmentsGetDistinctKeyPrefixedDisplayNames() {
        val entries = buildPdfPickerEntries(
            currentAttachment = null,
            candidates = listOf(
                pdfAttachment("ABCD1234", "Paper.pdf"),
                pdfAttachment("WXYZ5678", "Paper.pdf")
            ),
            strings = strings
        )

        assertEquals(
            setOf("1234 · Paper.pdf", "5678 · Paper.pdf"),
            entries.map { it.displayName }.toSet()
        )
    }

    @Test
    fun englishSameNamedAttachmentsKeepTheKeyPrefixAndFilenameOrder() {
        val english = EnglishTestStrings()
        val candidates = listOf(
            pdfAttachment("ABCD1234", "Paper.pdf"),
            pdfAttachment("WXYZ5678", "Paper.pdf")
        )

        assertEquals(
            mapOf(
                "ABCD1234" to "1234 · Paper.pdf",
                "WXYZ5678" to "5678 · Paper.pdf"
            ),
            pdfDisplayNames(candidates, english)
        )
        assertEquals(
            listOf("1234 · Paper.pdf", "5678 · Paper.pdf"),
            buildPdfPickerEntries(null, candidates, strings = english).map { it.displayName }
        )
    }

    @Test
    fun sameNamedLongFilenamesKeepTheKeyPrefixBeforeFirstLineTruncation() {
        val longName = "A-Very-Long-Research-Paper-Title-With-Many-Words-2026.pdf"
        val entries = buildPdfPickerEntries(
            currentAttachment = null,
            candidates = listOf(
                pdfAttachment("ABCD1234", longName),
                pdfAttachment("WXYZ5678", longName)
            ),
            strings = strings
        ).associateBy { it.attachment.key }

        assertEquals(2, entries.size)
        val first = entries.getValue("ABCD1234").displayName
        val second = entries.getValue("WXYZ5678").displayName
        assertTrue("expected key prefix, got: $first", first.startsWith("1234 · "))
        assertTrue("expected key prefix, got: $second", second.startsWith("5678 · "))
        assertTrue("expected filename after prefix, got: $first", first.endsWith(longName))
        assertTrue("expected filename after prefix, got: $second", second.endsWith(longName))
    }

    @Test
    fun reversingCandidateOrderKeepsTheSameDisplayNameMappingAndOrder() {
        val candidates = listOf(
            pdfAttachment("ABCD1234", "Paper.pdf"),
            pdfAttachment("WXYZ5678", "Paper.pdf")
        )
        val expected = listOf(
            "ABCD1234" to "1234 · Paper.pdf",
            "WXYZ5678" to "5678 · Paper.pdf"
        )

        val forward = buildPdfPickerEntries(
            currentAttachment = null,
            candidates = candidates,
            strings = strings
        )
        val reversed = buildPdfPickerEntries(
            currentAttachment = null,
            candidates = candidates.reversed(),
            strings = strings
        )

        assertEquals(expected, forward.map { it.attachment.key to it.displayName })
        assertEquals(expected, reversed.map { it.attachment.key to it.displayName })
    }

    @Test
    fun uniqueFilenamesBlankPlaceholdersAndFilteredRowsKeepTheExistingNames() {
        val unique = pdfAttachment("UNIQ1234", "Unique.pdf")
        val contentTypePdf = AttachmentEntity(
            key = "CONTENT1",
            filename = "Paper",
            contentType = "application/pdf"
        )
        val blankTrim = pdfAttachment("BLANK1111", "   ")
        val blankEmpty = pdfAttachment("BLANK2222", "")
        val deletedSameName = pdfAttachment("DEAD0000", "Unique.pdf").copy(isDeleted = true)
        val nonPdfSameName = AttachmentEntity(
            key = "TEXT0000",
            filename = "Paper",
            contentType = "text/plain"
        )

        val entries = buildPdfPickerEntries(
            currentAttachment = null,
            candidates = listOf(
                unique,
                contentTypePdf,
                blankTrim,
                blankEmpty,
                deletedSameName,
                nonPdfSameName
            ),
            strings = strings
        )

        assertEquals(4, entries.size)
        val names = entries.associate { it.attachment.key to it.displayName }
        assertEquals("Unique.pdf", names["UNIQ1234"])
        assertEquals(
            "a non-PDF attachment with the same filename must not trigger disambiguation",
            "Paper",
            names["CONTENT1"]
        )
        assertEquals(
            strings.format(R.string.reader_pdf_picker_missing_filename, "BLANK1111"),
            names["BLANK1111"]
        )
        assertEquals(
            strings.format(R.string.reader_pdf_picker_missing_filename, "BLANK2222"),
            names["BLANK2222"]
        )
    }

    @Test
    fun filenamesDifferingOnlyByCaseOrWhitespaceCountAsTheSameName() {
        val entries = buildPdfPickerEntries(
            currentAttachment = null,
            candidates = listOf(
                pdfAttachment("AAAA1111", "Paper.pdf"),
                pdfAttachment("BBBB2222", "  paper.PDF ")
            ),
            strings = strings
        ).associateBy { it.attachment.key }

        assertEquals("1111 · Paper.pdf", entries.getValue("AAAA1111").displayName)
        assertEquals("2222 · paper.PDF", entries.getValue("BBBB2222").displayName)
    }

    @Test
    fun collidingShortKeySuffixesGrowUntilUniqueInKeyOrder() {
        val entries = buildPdfPickerEntries(
            currentAttachment = null,
            candidates = listOf(
                pdfAttachment("BBBB1234", "Paper.pdf"),
                pdfAttachment("AAAA1234", "Paper.pdf")
            ),
            strings = strings
        )

        assertEquals(
            listOf("A1234 · Paper.pdf", "B1234 · Paper.pdf"),
            entries.map { it.displayName }
        )
        assertEquals(
            listOf("AAAA1234", "BBBB1234"),
            entries.map { it.attachment.key }
        )
    }

    @Test
    fun pdfDisplayNamesIsTheSameMappingPickerAndDetailRowsUse() {
        val candidates = listOf(
            pdfAttachment("ABCD1234", "Paper.pdf"),
            pdfAttachment("WXYZ5678", "Paper.pdf"),
            pdfAttachment("UNIQ9999", "Unique.pdf")
        )

        val entries = buildPdfPickerEntries(null, candidates, strings = strings)
        val names = pdfDisplayNames(candidates, strings)

        assertEquals(names, entries.associate { it.attachment.key to it.displayName })
        assertEquals(names, pdfDisplayNames(candidates.reversed(), strings))
        assertEquals("1234 · Paper.pdf", names["ABCD1234"])
        assertEquals("5678 · Paper.pdf", names["WXYZ5678"])
        assertEquals("Unique.pdf", names["UNIQ9999"])
    }
}
