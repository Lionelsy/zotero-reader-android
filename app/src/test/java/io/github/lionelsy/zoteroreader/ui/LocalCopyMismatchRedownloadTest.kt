package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * Behavior tests for the source selection behind "改从 OneDrive 重新下载" on the local-copy
 * mismatch dialog: OneDrive first, a readable local folder as the fallback for a non-cancelled
 * failure, and never a fallback after a cancel.
 *
 * Publishing the session, reporting the failure and staying quiet when cancelled, superseded or
 * stale are the file task's rules now (`PdfFileTaskCoordinatorTest`); the dialog's answers start
 * such a task with their own resolver.
 */
class LocalCopyMismatchRedownloadTest {

    private val attachmentKey = "MISMATCH01"

    @Test
    fun oneDriveFirstAndCancelledNeverFallsBackToLocal() = runTest {
        val strings = ResourceFileAppStrings()
        val attachment = AttachmentEntity(
            key = attachmentKey,
            parentItemKey = "ITEM_MISMATCH",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        val remoteFile = File("/cache/remote/Paper.pdf")
        val localFile = File("/mirror/local/Paper.pdf")
        val remoteFailure = IOException("OneDrive unavailable")
        val localFailure = IOException("local mirror unreadable")
        val calls = mutableListOf<String>()

        // Both sources configured and OneDrive succeeds: the local mirror is never consulted.
        val oneDriveSuccess = redownloadAttachmentFromSources(
            attachment = attachment,
            oneDriveSource = true,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.success(remoteFile)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.success(localFile)
            },
            strings = strings
        )
        assertEquals(listOf("oneDrive"), calls)
        assertTrue(oneDriveSuccess.result.isSuccess)
        assertEquals(remoteFile, oneDriveSuccess.result.getOrThrow())
        assertEquals("OneDrive", oneDriveSuccess.sourceLabel)

        // A non-cancelled OneDrive failure falls back to the readable local mirror.
        calls.clear()
        val localFallback = redownloadAttachmentFromSources(
            attachment = attachment,
            oneDriveSource = true,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.failure(remoteFailure)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.success(localFile)
            },
            strings = strings
        )
        assertEquals(listOf("oneDrive", "local"), calls)
        assertTrue(localFallback.result.isSuccess)
        assertEquals(localFile, localFallback.result.getOrThrow())
        assertEquals(
            strings[R.string.viewmodel_attachment_source_local_folder],
            localFallback.sourceLabel
        )

        // When both fail the OneDrive error wins, as before.
        calls.clear()
        val bothFailed = redownloadAttachmentFromSources(
            attachment = attachment,
            oneDriveSource = true,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.failure(remoteFailure)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.failure(localFailure)
            },
            strings = strings
        )
        assertEquals(listOf("oneDrive", "local"), calls)
        assertTrue(bothFailed.result.isFailure)
        assertSame(remoteFailure, bothFailed.result.exceptionOrNull())
        assertEquals("OneDrive", bothFailed.sourceLabel)

        // A cancelled OneDrive download must not fall back to the local mirror.
        calls.clear()
        val cancelled = DownloadCancelledException(attachment.key)
        val cancelledOutcome = redownloadAttachmentFromSources(
            attachment = attachment,
            oneDriveSource = true,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.failure(cancelled)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.success(localFile)
            },
            strings = strings
        )
        assertEquals(listOf("oneDrive"), calls)
        assertTrue(cancelledOutcome.result.isFailure)
        assertSame(cancelled, cancelledOutcome.result.exceptionOrNull())
        assertEquals("OneDrive", cancelledOutcome.sourceLabel)

        // OneDrive-only setup: a failed download has no mirror to fall back to.
        calls.clear()
        val noMirror = redownloadAttachmentFromSources(
            attachment = attachment,
            oneDriveSource = true,
            localSource = false,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.failure(remoteFailure)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.success(localFile)
            },
            strings = strings
        )
        assertEquals(listOf("oneDrive"), calls)
        assertTrue(noMirror.result.isFailure)
        assertSame(remoteFailure, noMirror.result.exceptionOrNull())
        assertEquals("OneDrive", noMirror.sourceLabel)

        // Local-only setup: OneDrive is never called and the read is labelled as the mirror.
        calls.clear()
        val localOnly = redownloadAttachmentFromSources(
            attachment = attachment,
            oneDriveSource = false,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.success(remoteFile)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.success(localFile)
            },
            strings = strings
        )
        assertEquals(listOf("local"), calls)
        assertTrue(localOnly.result.isSuccess)
        assertEquals(localFile, localOnly.result.getOrThrow())
        assertEquals(
            strings[R.string.viewmodel_attachment_source_local_folder_mirror],
            localOnly.sourceLabel
        )
    }
}
