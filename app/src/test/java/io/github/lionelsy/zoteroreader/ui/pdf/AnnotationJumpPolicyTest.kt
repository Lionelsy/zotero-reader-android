package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM regression tests for the annotation jump target policy extracted into `PdfReaderLogic.kt`.
 *
 * Both the split-pane card and the detail-pane card now ask this policy where a tapped
 * annotation lives. The invariants pinned here:
 * - the annotation's own PDF is the only possible target,
 * - a sibling PDF must be opened first (the page is never handed to the active renderer),
 * - a deleted/missing/non-PDF parent is unavailable - never "the first other PDF",
 * - the page is the annotation's absolute physical page (no ratio mapping).
 */
class AnnotationJumpPolicyTest {

    private fun pdfAttachment(
        key: String,
        filename: String = "$key.pdf",
        contentType: String = "application/pdf",
        deleted: Boolean = false
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        filename = filename,
        contentType = contentType,
        isDeleted = deleted
    )

    @Test
    fun sameAttachmentJumpsInsideTheCurrentDocument() {
        val current = pdfAttachment("CURRENT")

        val target = resolveAnnotationJumpTarget(
            parentAttachmentKey = "CURRENT",
            pageIndex = 12,
            currentAttachmentKey = "CURRENT",
            candidates = listOf(current)
        )

        assertEquals(AnnotationJumpTarget.SameAttachment(12), target)
    }

    @Test
    fun pageZeroIsAValidJumpTarget() {
        val current = pdfAttachment("CURRENT")

        val target = resolveAnnotationJumpTarget("CURRENT", 0, "CURRENT", listOf(current))

        assertEquals(AnnotationJumpTarget.SameAttachment(0), target)
    }

    @Test
    fun siblingAttachmentIsOpenedFirstWithTheExactAnnotationPage() {
        val current = pdfAttachment("CURRENT")
        val supplement = pdfAttachment("SUPP", filename = "paper_supplement.pdf")

        val target = resolveAnnotationJumpTarget(
            parentAttachmentKey = "SUPP",
            pageIndex = 37,
            currentAttachmentKey = "CURRENT",
            candidates = listOf(current, supplement)
        )

        assertEquals(AnnotationJumpTarget.OtherAttachment("SUPP", 37), target)
    }

    @Test
    fun missingParentIsUnavailableAndNeverFallsBackToAnotherPdf() {
        val current = pdfAttachment("CURRENT")
        val sibling = pdfAttachment("SIBLING")

        val target = resolveAnnotationJumpTarget(
            parentAttachmentKey = "GONE",
            pageIndex = 3,
            currentAttachmentKey = "CURRENT",
            candidates = listOf(current, sibling)
        )

        assertEquals(AnnotationJumpTarget.Unavailable, target)
        assertNull(resolveAnnotationAttachment("GONE", listOf(current, sibling)))
    }

    @Test
    fun nonPdfParentIsUnavailable() {
        val current = pdfAttachment("CURRENT")
        val htmlNote = AttachmentEntity(
            key = "NOTE",
            filename = "notes.html",
            contentType = "text/html"
        )

        val target = resolveAnnotationJumpTarget(
            parentAttachmentKey = "NOTE",
            pageIndex = 1,
            currentAttachmentKey = "CURRENT",
            candidates = listOf(current, htmlNote)
        )

        assertEquals(AnnotationJumpTarget.Unavailable, target)
    }

    @Test
    fun deletedParentIsUnavailable() {
        val current = pdfAttachment("CURRENT")
        val deleted = pdfAttachment("DELETED", deleted = true)

        val target = resolveAnnotationJumpTarget(
            parentAttachmentKey = "DELETED",
            pageIndex = 2,
            currentAttachmentKey = "CURRENT",
            candidates = listOf(current, deleted)
        )

        assertEquals(AnnotationJumpTarget.Unavailable, target)
    }

    @Test
    fun blankParentIsUnavailable() {
        val current = pdfAttachment("CURRENT")

        assertEquals(
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("   ", 4, "CURRENT", listOf(current))
        )
    }

    @Test
    fun unresolvedPageIsUnavailable() {
        val current = pdfAttachment("CURRENT")

        assertEquals(
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("CURRENT", null, "CURRENT", listOf(current))
        )
        assertEquals(
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("CURRENT", -1, "CURRENT", listOf(current))
        )
    }

    @Test
    fun parentKeyIsTrimmedBeforeMatching() {
        val current = pdfAttachment("CURRENT")
        val supplement = pdfAttachment("SUPP")

        val target = resolveAnnotationJumpTarget(
            parentAttachmentKey = " SUPP ",
            pageIndex = 8,
            currentAttachmentKey = "CURRENT",
            candidates = listOf(current, supplement)
        )

        assertEquals(AnnotationJumpTarget.OtherAttachment("SUPP", 8), target)
    }

    @Test
    fun resolveAnnotationAttachmentReturnsOnlyTheExactLivePdf() {
        val current = pdfAttachment("CURRENT")
        val supplement = pdfAttachment("SUPP")
        val deleted = pdfAttachment("DELETED", deleted = true)

        assertEquals("SUPP", resolveAnnotationAttachment("SUPP", listOf(current, supplement))?.key)
        assertNull(resolveAnnotationAttachment("DELETED", listOf(deleted, supplement)))
        assertNull(resolveAnnotationAttachment(null, listOf(current)))
    }
}
