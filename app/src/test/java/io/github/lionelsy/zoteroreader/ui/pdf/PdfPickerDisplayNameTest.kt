package io.github.lionelsy.zoteroreader.ui.pdf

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
}
