package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * Pure policy tests for the attachment publish identity snapshot and decision (H1-04).
 *
 * The snapshot is captured when a download / SAF copy / cache-pointer write starts and is compared
 * against the latest row plus the clear epoch before a pointer may be published. No IO, no clock,
 * no global state: every assertion is a deterministic function of the inputs.
 */
class AttachmentPublishIdentityTest {

    private val md5Upper = "ABCDEF0123456789ABCDEF0123456789"
    private val md5Lower = "abcdef0123456789abcdef0123456789"
    private val otherMd5 = "11111111111111111111111111111111"

    private fun row(): AttachmentEntity = AttachmentEntity(
        key = "KEY00001",
        parentItemKey = "ITEM0001",
        filename = "Paper.pdf",
        md5 = md5Upper,
        version = 1L
    )

    @Test
    fun snapshotCapturesRowIdentityAndClearEpoch() {
        val row = row()
        val id = publishIdentityOf("KEY00001", row, 7L)

        assertEquals("KEY00001", id.attachmentKey)
        assertEquals(1L, id.expectedVersion)
        assertEquals("Paper.pdf", id.expectedFilename)
        assertEquals("abcdef0123456789abcdef0123456789", id.expectedMd5)
        assertFalse("expectedIsDeleted must be false", id.expectedIsDeleted)
        assertEquals(7L, id.clearEpoch)
        assertAccepted(decidePublish(id, row, 7L))

        // Repeated calls are pure: the same row and epoch produce the same snapshot and decision.
        val repeatedId = publishIdentityOf("KEY00001", row, 7L)
        assertEquals(id, repeatedId)
        assertAccepted(decidePublish(id, row, 7L))
        assertAccepted(decidePublish(repeatedId, row, 7L))
        assertEquals(md5Upper, row.md5)
    }

    @Test
    fun matchingRowIsAcceptedRegardlessOfMd5CaseAndNullBlank() {
        val row = row()

        val casePairs = listOf(
            md5Upper to md5Lower,
            md5Lower to md5Upper
        )
        for ((snapshotMd5, currentMd5) in casePairs) {
            val id = publishIdentityOf("KEY00001", row.copy(md5 = snapshotMd5), 7L)
            assertAccepted(
                decidePublish(id, row.copy(md5 = currentMd5), 7L),
                "md5 case pair '$snapshotMd5' -> '$currentMd5'"
            )
        }

        val nullBlankValues: List<String?> = listOf(null, "", "   ")
        for (snapshotMd5 in nullBlankValues) {
            for (currentMd5 in nullBlankValues) {
                val id = publishIdentityOf("KEY00001", row.copy(md5 = snapshotMd5), 7L)
                assertAccepted(
                    decidePublish(id, row.copy(md5 = currentMd5), 7L),
                    "md5 null/blank pair '$snapshotMd5' -> '$currentMd5'"
                )
            }
        }
    }

    @Test
    fun deletedSnapshotOrDeletedRowIsRejectedAsDeleted() {
        val row = row()

        // Snapshot captured from a tombstoned row is rejected even if the latest row is live.
        val deletedSnapshotId = publishIdentityOf("KEY00001", row.copy(isDeleted = true), 7L)
        assertRejected(PublishRejectionReason.DELETED, decidePublish(deletedSnapshotId, row, 7L))

        // A live snapshot is rejected when the latest row became a tombstone.
        val id = publishIdentityOf("KEY00001", row, 7L)
        assertRejected(PublishRejectionReason.DELETED, decidePublish(id, row.copy(isDeleted = true), 7L))
    }

    @Test
    fun missingRowIsRejectedAsMissingRow() {
        val row = row()
        val id = publishIdentityOf("KEY00001", row, 7L)

        assertRejected(PublishRejectionReason.MISSING_ROW, decidePublish(id, null, 7L))
    }

    @Test
    fun versionBumpIsRejectedAsVersionChanged() {
        val row = row()
        val id = publishIdentityOf("KEY00001", row, 7L)

        assertRejected(
            PublishRejectionReason.VERSION_CHANGED,
            decidePublish(id, row.copy(version = 2L), 7L)
        )
    }

    @Test
    fun renamedRowIsRejectedAsFilenameChanged() {
        val row = row()
        val id = publishIdentityOf("KEY00001", row, 7L)

        assertRejected(
            PublishRejectionReason.FILENAME_CHANGED,
            decidePublish(id, row.copy(filename = "Renamed.pdf"), 7L)
        )
        // Filename comparison is exact: case and surrounding whitespace are not folded.
        assertRejected(
            PublishRejectionReason.FILENAME_CHANGED,
            decidePublish(id, row.copy(filename = "paper.pdf"), 7L)
        )
        assertRejected(
            PublishRejectionReason.FILENAME_CHANGED,
            decidePublish(id, row.copy(filename = " Paper.pdf "), 7L)
        )
    }

    @Test
    fun md5ChangeIsRejectedAsMd5Changed() {
        val row = row()
        val id = publishIdentityOf("KEY00001", row, 7L)

        assertRejected(
            PublishRejectionReason.MD5_CHANGED,
            decidePublish(id, row.copy(md5 = otherMd5), 7L)
        )
    }

    @Test
    fun clearedCacheColumnsOnARecordedRowAreRejectedAsCleared() {
        val row = row()
        val recordedRow = row.copy(
            localCachePath = "/cache/Paper.pdf",
            remoteETag = "\"etag\"",
            cachedSizeBytes = 10L
        )
        val recordedId = publishIdentityOf("KEY00001", recordedRow, 7L)

        // The snapshot recorded cache columns and the current row has all three cleared.
        assertRejected(PublishRejectionReason.CLEARED, decidePublish(recordedId, row, 7L))

        // A row that never recorded cache columns is not misclassified as CLEARED.
        val neverRecordedId = publishIdentityOf("KEY00001", row, 7L)
        assertAccepted(decidePublish(neverRecordedId, row, 7L))
    }

    @Test
    fun epochChangeIsRejectedAsEpochChanged() {
        val row = row()
        val id = publishIdentityOf("KEY00001", row, 7L)

        assertRejected(PublishRejectionReason.EPOCH_CHANGED, decidePublish(id, row, 8L))
    }

    @Test
    fun normalizePublishMd5TrimsAndLowercases() {
        assertEquals("", normalizePublishMd5(null))
        assertEquals("", normalizePublishMd5(""))
        assertEquals("", normalizePublishMd5("  "))
        assertEquals("", normalizePublishMd5("\t"))
        assertEquals("abcdef", normalizePublishMd5(" ABCDEF "))
        assertEquals("abcdef", normalizePublishMd5("AbCdEf"))
        // The policy does not validate hex; callers are responsible for firstValidMd5Hex.
        assertEquals("abc-xyz", normalizePublishMd5("  AbC-xYz  "))
    }

    @Test
    fun snapshotNormalizesMd5TrimCaseAndNull() {
        val row = row()

        val spacedId = publishIdentityOf("KEY00001", row.copy(md5 = " ABCDEF0123456789 "), 7L)
        assertEquals("abcdef0123456789", spacedId.expectedMd5)
        assertAccepted(decidePublish(spacedId, row.copy(md5 = "ABCDEF0123456789"), 7L))

        val nullId = publishIdentityOf("KEY00001", row.copy(md5 = null), 7L)
        assertEquals("", nullId.expectedMd5)
        assertAccepted(decidePublish(nullId, row.copy(md5 = null), 7L))

        val blankId = publishIdentityOf("KEY00001", row.copy(md5 = "   "), 7L)
        assertEquals("", blankId.expectedMd5)
        assertAccepted(decidePublish(blankId, row.copy(md5 = null), 7L))
    }

    @Test
    fun decisionOrderPrefersDeleteOverEpochAndVersion() {
        val row = row()
        val id = publishIdentityOf("KEY00001", row, 7L)
        val recordedRow = row.copy(
            localCachePath = "/cache/Paper.pdf",
            remoteETag = "\"etag\"",
            cachedSizeBytes = 10L
        )
        val recordedId = publishIdentityOf("KEY00001", recordedRow, 7L)
        val deletedSnapshotId = publishIdentityOf("KEY00001", row.copy(isDeleted = true), 7L)

        // DELETED beats epoch, version, a missing row and every other violation.
        assertRejected(
            PublishRejectionReason.DELETED,
            decidePublish(id, row.copy(isDeleted = true, version = 2L), 8L)
        )
        assertRejected(
            PublishRejectionReason.DELETED,
            decidePublish(deletedSnapshotId, null, 8L)
        )

        // MISSING_ROW beats the epoch check.
        assertRejected(PublishRejectionReason.MISSING_ROW, decidePublish(id, null, 8L))

        // EPOCH_CHANGED beats version and filename.
        assertRejected(
            PublishRejectionReason.EPOCH_CHANGED,
            decidePublish(id, row.copy(version = 2L, filename = "Renamed.pdf"), 8L)
        )

        // VERSION_CHANGED beats filename and md5.
        assertRejected(
            PublishRejectionReason.VERSION_CHANGED,
            decidePublish(id, row.copy(version = 2L, filename = "Renamed.pdf", md5 = otherMd5), 7L)
        )

        // FILENAME_CHANGED beats md5.
        assertRejected(
            PublishRejectionReason.FILENAME_CHANGED,
            decidePublish(id, row.copy(filename = "Renamed.pdf", md5 = otherMd5), 7L)
        )

        // MD5_CHANGED beats the cleared-cache-columns check.
        assertRejected(
            PublishRejectionReason.MD5_CHANGED,
            decidePublish(
                recordedId,
                recordedRow.copy(md5 = otherMd5, localCachePath = null, remoteETag = null, cachedSizeBytes = 0L),
                7L
            )
        )
    }

    @Test
    fun identityChangedExceptionCarriesOnlyTheStableReason() {
        for (reason in PublishRejectionReason.entries) {
            val exception = AttachmentIdentityChangedException(reason)
            val failure: Throwable = exception
            val expectedMessage = "Attachment publish identity changed: $reason"

            assertEquals(expectedMessage, exception.message)
            assertEquals(reason, exception.reason)
            assertTrue("exception must be an IOException", failure is IOException)
            assertFalse("exception must not be a SafeDownloadException", failure is SafeDownloadException)

            val message = exception.message.orEmpty()
            assertFalse("message must not contain the attachment key", message.contains("KEY00001"))
            assertFalse("message must not contain a filename", message.contains("Paper.pdf"))
            assertFalse("message must not contain a URL", message.contains("http"))
        }
    }

    private fun assertAccepted(decision: AttachmentPublishDecision, context: String = "") {
        val suffix = if (context.isEmpty()) "" else ": $context"
        when (decision) {
            AttachmentPublishDecision.Accepted -> Unit
            is AttachmentPublishDecision.Rejected -> fail("expected Accepted but was $decision$suffix")
        }
    }

    private fun assertRejected(
        expectedReason: PublishRejectionReason,
        decision: AttachmentPublishDecision,
        context: String = ""
    ) {
        val suffix = if (context.isEmpty()) "" else ": $context"
        when (decision) {
            AttachmentPublishDecision.Accepted -> fail("expected Rejected($expectedReason) but was Accepted$suffix")
            is AttachmentPublishDecision.Rejected -> {
                assertEquals("reason mismatch$suffix", expectedReason, decision.reason)
            }
        }
    }
}
