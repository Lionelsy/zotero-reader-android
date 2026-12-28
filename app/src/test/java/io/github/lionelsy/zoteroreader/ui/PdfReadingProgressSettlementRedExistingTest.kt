package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H3-02 red-existing coverage for planning a reader page report before anything is persisted:
 * a report without an owned session must stop the whole plan instead of half-applying a Room
 * progress write, while a report for the owned session, a report for another attachment and a
 * report during clear-all keep their baseline behaviour.
 *
 * Only baseline symbols are used (the baseline [PdfDocumentSession] constructor has no
 * generation or open-verification fields), so this file compiles against the baseline and
 * only the `GREEN_GUARD` methods pass before the fix.
 */
class PdfReadingProgressSettlementRedExistingTest {

    private fun attachment(key: String, lastReadPage: Int, totalPages: Int): AttachmentEntity =
        AttachmentEntity(
            key = key,
            filename = "$key.pdf",
            contentType = "application/pdf",
            lastReadPage = lastReadPage,
            totalPages = totalPages
        )

    /**
     * RED (red-existing, kills M3-02-1): an orphan page report without an owned session must not
     * return `proceed = true` or plan a Room progress write/card pause. The baseline only checks
     * `clearingAllData`, so it returns `proceed = true` with a `PdfPageProgressWrite` for
     * "ATT_A" while `updatedSession` is null.
     */
    @Test
    fun orphanPageReportWithoutOwnedSessionNeitherWritesRoomNorPretendsToUpdateTheCard() {
        val plan = planPdfPageChange(
            session = null,
            attachmentKey = "ATT_A",
            pageIndex = 8,
            totalPages = 20,
            clearingAllData = false
        )

        assertFalse("an orphan page report must not proceed", plan.proceed)
        assertNull("an orphan page report must not update a session", plan.updatedSession)
        assertNull("an orphan page report must not pause an item", plan.pauseItemKey)
        assertNull("an orphan page report must not plan a Room progress write", plan.progressWrite)
    }

    /**
     * [GREEN_GUARD] Baseline-green regression guard (not red evidence): a report for the owned
     * active attachment still updates the session (page/total/hasLanded), pauses the item and
     * plans the Room progress write; a report for another attachment only plans that
     * attachment's own Room progress write.
     */
    @Test
    fun activeSessionReportStillPlansSessionUpdateAndProgress() {
        val ownedSession = PdfDocumentSession(
            itemKey = "ITEM_A",
            itemTitle = "Paper A",
            activeAttachment = attachment("ATT_A", lastReadPage = 4, totalPages = 20),
            filePath = "/cache/ATT_A.pdf"
        )

        val matching = planPdfPageChange(
            session = ownedSession,
            attachmentKey = "ATT_A",
            pageIndex = 7,
            totalPages = 20,
            clearingAllData = false
        )
        assertTrue(matching.proceed)
        val updated = requireNotNull(matching.updatedSession)
        assertEquals(7, updated.activeAttachment.lastReadPage)
        assertEquals(20, updated.activeAttachment.totalPages)
        assertTrue(updated.hasLanded)
        assertEquals("ITEM_A", matching.pauseItemKey)
        assertEquals(PdfPageProgressWrite("ATT_A", 7, 20), matching.progressWrite)

        val otherAttachment = planPdfPageChange(
            session = ownedSession,
            attachmentKey = "ATT_B",
            pageIndex = 9,
            totalPages = 30,
            clearingAllData = false
        )
        assertTrue(otherAttachment.proceed)
        assertNull(
            "a report for another attachment must not update this session",
            otherAttachment.updatedSession
        )
        assertNull(
            "a report for another attachment must not pause this item",
            otherAttachment.pauseItemKey
        )
        assertEquals(
            PdfPageProgressWrite("ATT_B", 9, 30),
            otherAttachment.progressWrite
        )
    }

    /**
     * [GREEN_GUARD] Baseline-green regression guard (not red evidence): clearing all data still
     * stops the plan with all three side-effect slots null, even for an owned session.
     */
    @Test
    fun clearingAllDataReportStillStopsThePlan() {
        val ownedSession = PdfDocumentSession(
            itemKey = "ITEM_A",
            itemTitle = "Paper A",
            activeAttachment = attachment("ATT_A", lastReadPage = 4, totalPages = 20),
            filePath = "/cache/ATT_A.pdf"
        )

        val plan = planPdfPageChange(
            session = ownedSession,
            attachmentKey = "ATT_A",
            pageIndex = 7,
            totalPages = 20,
            clearingAllData = true
        )

        assertFalse(plan.proceed)
        assertNull(plan.updatedSession)
        assertNull(plan.pauseItemKey)
        assertNull(plan.progressWrite)
    }
}
