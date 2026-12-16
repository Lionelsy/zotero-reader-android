package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * Behavior tests for "改从 OneDrive 重新下载" on the local-copy mismatch dialog.
 *
 * A successful redownload must publish the opened reader session directly instead of only
 * showing the "reloaded" hint that leaves the user to open the PDF again. Failures keep the
 * existing reload-failure report, and cancelled downloads (whether returned as a result or
 * thrown) neither open the document nor report a failure. The source-selection helper keeps the
 * existing OneDrive-first / local-fallback / cancelled-never-falls-back rules, and the session
 * helper keeps the mismatch open's target page while following the downloaded file path.
 */
class LocalCopyMismatchRedownloadTest {

    private val attachmentKey = "MISMATCH01"

    private data class CompletionResult(
        val published: List<File>,
        val failures: List<Pair<String, Throwable>>
    )

    private fun outcome(
        result: Result<File>,
        sourceLabel: String = "OneDrive"
    ): RedownloadSourceOutcome = RedownloadSourceOutcome(
        result = result,
        sourceLabel = sourceLabel
    )

    private suspend fun runCompletion(
        outcome: RedownloadSourceOutcome,
        staleEpoch: Boolean = false,
        supersedingKey: String? = null
    ): CompletionResult {
        val coordinator = ReaderRequestCoordinator()
        val request = coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, attachmentKey)
        if (supersedingKey != null) {
            coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, supersedingKey)
        }
        val published = mutableListOf<File>()
        val failures = mutableListOf<Pair<String, Throwable>>()
        completeMismatchRedownload(
            redownload = { outcome },
            isStaleEpoch = { staleEpoch },
            readerCoordinator = coordinator,
            request = request,
            publishOpened = { file -> published += file },
            reportFailure = { sourceLabel, error -> failures += sourceLabel to error }
        )
        return CompletionResult(published.toList(), failures.toList())
    }

    @Test
    fun successfulRedownloadPublishesOpenedSession() = runTest {
        val downloaded = File("/cache/$attachmentKey/Paper.pdf")

        val completion = runCompletion(outcome(Result.success(downloaded)))

        assertEquals("a successful redownload opens the document once", 1, completion.published.size)
        assertEquals(downloaded, completion.published.single())
        assertTrue("a successful redownload reports no failure", completion.failures.isEmpty())
    }

    @Test
    fun failedRedownloadReportsReloadFailureWithoutOpening() = runTest {
        val error = IOException("OneDrive download failed")

        val completion = runCompletion(outcome(Result.failure<File>(error)))

        assertTrue("a failed redownload must not open a session", completion.published.isEmpty())
        assertEquals("a failed redownload reports exactly one failure", 1, completion.failures.size)
        assertEquals("OneDrive", completion.failures.single().first)
        assertSame(error, completion.failures.single().second)
    }

    @Test
    fun cancelledDownloadResultNeitherOpensNorReports() = runTest {
        val cancelled = DownloadCancelledException(attachmentKey)

        val completion = runCompletion(outcome(Result.failure<File>(cancelled)))

        assertTrue("a cancelled download result opens no session", completion.published.isEmpty())
        assertTrue("a cancelled download result reports no failure", completion.failures.isEmpty())
    }

    @Test
    fun downloadThrowingCancellationPropagatesWithoutCallbacks() = runTest {
        val coordinator = ReaderRequestCoordinator()
        val request = coordinator.begin(ReaderRequestCoordinator.Kind.OPEN, attachmentKey)
        val cancellation = CancellationException("download cancelled")
        val published = mutableListOf<File>()
        val failures = mutableListOf<Pair<String, Throwable>>()
        var propagated: CancellationException? = null

        try {
            completeMismatchRedownload(
                redownload = { throw cancellation },
                isStaleEpoch = { false },
                readerCoordinator = coordinator,
                request = request,
                publishOpened = { file -> published += file },
                reportFailure = { sourceLabel, error -> failures += sourceLabel to error }
            )
        } catch (e: CancellationException) {
            propagated = e
        }

        assertSame("the cancellation must keep propagating", cancellation, propagated)
        assertTrue("a throwing cancellation opens no session", published.isEmpty())
        assertTrue("a throwing cancellation reports no failure", failures.isEmpty())
    }

    @Test
    fun staleEpochOrSupersededRequestCannotOpenOrReport() = runTest {
        val downloaded = File("/cache/$attachmentKey/Paper.pdf")
        val error = IOException("OneDrive download failed")
        val success = outcome(Result.success(downloaded))
        val failure = outcome(Result.failure<File>(error))

        val cases = listOf(
            "stale epoch success" to runCompletion(success, staleEpoch = true),
            "stale epoch failure" to runCompletion(failure, staleEpoch = true),
            "superseded success" to runCompletion(success, supersedingKey = "OTHER"),
            "superseded failure" to runCompletion(failure, supersedingKey = "OTHER")
        )
        for ((name, completion) in cases) {
            assertTrue("$name must not open a session", completion.published.isEmpty())
            assertTrue("$name must not report a failure", completion.failures.isEmpty())
        }
    }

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

    @Test
    fun openedSessionKeepsMismatchOpenTargetPageAndDownloadedPath() {
        val item = ItemEntity(
            key = "ITEM_MISMATCH",
            itemType = "journalArticle",
            title = "Paper Title"
        )
        val staleAttachment = AttachmentEntity(
            key = attachmentKey,
            parentItemKey = item.key,
            filename = "Paper.pdf",
            contentType = "application/pdf",
            lastReadPage = 12,
            totalPages = 40
        )
        val downloadedPath = "/cache/$attachmentKey/Paper_renamed.pdf"
        val freshAttachment = staleAttachment.copy(
            localCachePath = downloadedPath,
            lastReadPage = 17,
            totalPages = 40
        )
        val alternate = AttachmentEntity(
            key = "ATT_ALT",
            parentItemKey = item.key,
            filename = "Supplement.pdf",
            contentType = "application/pdf",
            lastReadPage = 2
        )
        val alternates = listOf(freshAttachment, alternate)
        val prompt = LocalCopyMismatchPrompt(
            attachment = staleAttachment,
            item = item,
            allPdfAttachments = listOf(staleAttachment, alternate),
            initialPageOverride = 39,
            hasOneDriveSource = true
        )

        val session = openedPdfSessionAfterMismatchRedownload(
            prompt = prompt,
            freshAttachment = freshAttachment,
            filePath = downloadedPath,
            alternateAttachments = alternates,
            showTwoPageSpread = true
        )

        assertEquals(freshAttachment, session.activeAttachment)
        assertEquals(item.key, session.itemKey)
        assertEquals(item.title, session.itemTitle)
        assertEquals(downloadedPath, session.filePath)
        assertEquals("the mismatch open's target page must be kept", 39, session.initialPage)
        assertFalse("a redownload open is a fresh, unlanded session", session.hasLanded)
        assertEquals(0L, session.reloadToken)
        assertTrue("the two-page-spread preference must be kept", session.showTwoPageSpread)
        assertEquals(alternates, session.alternateAttachments)

        val withoutOverride = openedPdfSessionAfterMismatchRedownload(
            prompt = prompt.copy(initialPageOverride = null),
            freshAttachment = freshAttachment,
            filePath = downloadedPath,
            alternateAttachments = alternates,
            showTwoPageSpread = false
        )
        assertEquals(
            "without a page override the session lands on the attachment's last read page",
            freshAttachment.lastReadPage,
            withoutOverride.initialPage
        )
        assertEquals(freshAttachment, withoutOverride.activeAttachment)
        assertEquals(downloadedPath, withoutOverride.filePath)
        assertFalse(withoutOverride.hasLanded)
        assertEquals(0L, withoutOverride.reloadToken)
        assertFalse(withoutOverride.showTwoPageSpread)
    }
}
