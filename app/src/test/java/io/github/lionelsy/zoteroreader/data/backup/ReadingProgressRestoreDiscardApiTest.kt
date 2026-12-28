package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.domain.CleanupFailureReason
import io.github.lionelsy.zoteroreader.domain.CleanupStepOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * T9: discarding the staged reading progress reports a failed delete instead of swallowing it;
 * a retry that can delete the directory succeeds, and a stale temporary file is removed even when
 * the main staging file is already gone.
 */
class ReadingProgressRestoreDiscardApiTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var pendingFile: File
    private lateinit var restore: ReadingProgressRestore

    @Before
    fun setUp() {
        pendingFile = File(tempFolder.root, ReadingProgressRestore.PENDING_FILE_NAME)
        restore = ReadingProgressRestore(
            pendingFile = pendingFile,
            currentUserId = { "111" },
            library = NoOpProgressStore(),
            groups = ReadingProgressGroups(
                collapsed = { emptySet() },
                pinned = { emptySet() },
                save = { _, _ -> }
            )
        )
    }

    @Test
    fun discardPending_reportsDeleteFailure_andRetrySucceeds() {
        pendingFile.delete()
        pendingFile.mkdirs()
        File(pendingFile, "busy").writeText("x")

        val first = restore.discardPending()

        assertEquals(CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED), first)
        assertTrue("a failed delete keeps the staging directory", pendingFile.exists())

        File(pendingFile, "busy").delete()

        val retry = restore.discardPending()

        assertEquals(CleanupStepOutcome.Completed, retry)
        assertFalse("the retry removes the staging directory", pendingFile.exists())

        val staleTemp = File(tempFolder.root, "imported-reading-progress.json.tmp")
            .apply { writeText("half a write") }

        assertEquals(CleanupStepOutcome.Completed, restore.discardPending())
        assertFalse("a stale temporary file goes with the staging", staleTemp.exists())
    }

    private class NoOpProgressStore : ReadingProgressStore {
        override suspend fun itemRows(keys: List<String>): Map<String, ReadingProgressItemRow> = emptyMap()

        override suspend fun attachmentRows(keys: List<String>): Map<String, ReadingProgressAttachmentRow> = emptyMap()

        override suspend fun writeItem(item: ReadingProgressItem) = Unit

        override suspend fun writeAttachment(attachment: ReadingProgressAttachment) = Unit
    }
}
