package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Additional JVM coverage for the annotation -> owning-PDF policy in `PdfReaderLogic.kt`.
 *
 * [AnnotationJumpPolicyTest] covers the main happy paths. This class pins the negative space that
 * matters when the split pane is showing one PDF while the tapped annotation belongs to another
 * (or to a PDF that no longer exists):
 *
 * - a sibling owner is chosen even when the reader has no active key yet,
 * - the annotation's key, never its file name or a "first PDF", decides ownership,
 * - a deleted/non-PDF/missing owner is terminal, even when a live PDF is available,
 * - an unusable page number can never be turned into a cross-document switch.
 */
class AnnotationJumpOwnershipRegressionTest {

    private fun pdf(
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
    fun siblingOwnerIsChosenEvenWithoutAnActiveAttachmentKey() {
        val target = resolveAnnotationJumpTarget(
            parentAttachmentKey = "SUPP",
            pageIndex = 5,
            currentAttachmentKey = null,
            candidates = listOf(pdf("CURRENT"), pdf("SUPP"))
        )

        assertEquals(AnnotationJumpTarget.OtherAttachment("SUPP", 5), target)
    }

    @Test
    fun blankActiveKeyStillResolvesTheOwningSibling() {
        val target = resolveAnnotationJumpTarget(
            parentAttachmentKey = "SUPP",
            pageIndex = 2,
            currentAttachmentKey = "   ",
            candidates = listOf(pdf("SUPP"))
        )

        assertEquals(AnnotationJumpTarget.OtherAttachment("SUPP", 2), target)
    }

    @Test
    fun sameKeyStaysLocalEvenWhenTheCandidateListIsStale() {
        // The reader may hold a session whose attachment is no longer in the freshly queried list.
        // A tap on that same document is still a local page jump, never an "unavailable" answer.
        assertEquals(
            AnnotationJumpTarget.SameAttachment(4),
            resolveAnnotationJumpTarget("CURRENT", 4, "CURRENT", emptyList())
        )
        assertEquals(
            AnnotationJumpTarget.SameAttachment(7),
            resolveAnnotationJumpTarget(" CURRENT ", 7, "CURRENT", emptyList())
        )
    }

    @Test
    fun unusablePageNeverBecomesASiblingSwitch() {
        val candidates = listOf(pdf("SUPP"))

        assertEquals(
            "a null page must not open another PDF",
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("SUPP", null, "CURRENT", candidates)
        )
        assertEquals(
            "a negative page must not open another PDF",
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("SUPP", -3, "CURRENT", candidates)
        )
    }

    @Test
    fun nonPdfOwnerIsUnavailableDespiteALivePdfSibling() {
        val html = AttachmentEntity(
            key = "NOTE",
            filename = "annotations.html",
            contentType = "text/html"
        )

        assertEquals(
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("NOTE", 3, "CURRENT", listOf(html, pdf("SIBLING")))
        )
        assertNull(resolveAnnotationAttachment("NOTE", listOf(html, pdf("SIBLING"))))
    }

    @Test
    fun deletedOwnerIsUnavailableDespiteALivePdfSibling() {
        val deleted = pdf("DELETED", deleted = true)
        val liveSibling = pdf("SIBLING")

        assertEquals(
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("DELETED", 3, "CURRENT", listOf(deleted, liveSibling))
        )
        assertNull(resolveAnnotationAttachment("DELETED", listOf(deleted, liveSibling)))
    }

    @Test
    fun ownershipUsesTheExactKeyNotTheFilename() {
        // A different attachment named GONE.pdf must not satisfy an annotation whose parent key is
        // GONE: jumping there would show a page number from the wrong document.
        val misleadingName = pdf("OTHER", filename = "GONE.pdf")

        assertNull(resolveAnnotationAttachment("GONE", listOf(misleadingName)))
        assertEquals(
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("GONE", 1, "CURRENT", listOf(misleadingName))
        )
    }

    @Test
    fun attachmentKeyMatchingIsCaseSensitive() {
        assertEquals(
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("supp", 1, "CURRENT", listOf(pdf("SUPP")))
        )
    }

    @Test
    fun pageZeroOnASiblingIsPreserved() {
        assertEquals(
            AnnotationJumpTarget.OtherAttachment("SUPP", 0),
            resolveAnnotationJumpTarget("SUPP", 0, "CURRENT", listOf(pdf("SUPP")))
        )
    }

    @Test
    fun missingOwnerWithNoCandidatesIsUnavailable() {
        assertEquals(
            AnnotationJumpTarget.Unavailable,
            resolveAnnotationJumpTarget("GONE", 0, "CURRENT", emptyList())
        )
    }
}
