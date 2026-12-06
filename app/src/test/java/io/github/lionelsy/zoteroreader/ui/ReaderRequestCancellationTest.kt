package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression tests for the *cancelled* switch/open attempt.
 *
 * The failing sequence this pins: the user starts switching A->B, cancels, then starts A->C. B's
 * blocking download may still return later. That stale attempt must not
 * - clear C's overlay (`clearProgress`/`finish` of B must be rejected),
 * - publish B's own progress,
 * - commit B's session.
 *
 * The pure half uses [ReaderRequestCoordinator] (the production single-owner token). The source
 * half proves the ViewModel actually re-checks that token around the IO hop and before writing
 * `_pdfSession`, rather than relying on `Job.cancel()` alone.
 */
class ReaderRequestCancellationTest {

    // ------------------------------------------------------------------
    // Pure coordinator semantics
    // ------------------------------------------------------------------

    @Test
    fun cancelledSwitchCannotClearTheReplacementProgress() {
        val coordinator = ReaderRequestCoordinator()
        val b = coordinator.begin(Kind.SWITCH, "B")
        assertTrue(coordinator.publishProgress(b, "B"))

        // cancelPdfAttachmentSwitch(): invalidate first, then clear the overlay.
        assertEquals(b, coordinator.reset())
        assertNull(coordinator.snapshot().progressTargetKey)

        val c = coordinator.begin(Kind.SWITCH, "C")
        assertTrue(coordinator.publishProgress(c, "C"))

        assertFalse("cancelled B may not publish progress", coordinator.publishProgress(b, "B"))
        assertFalse("cancelled B may not clear C's progress", coordinator.clearProgress(b))
        assertFalse("cancelled B may not finish C's attempt", coordinator.finish(b))
        assertEquals("C", coordinator.snapshot().progressTargetKey)
        assertTrue(coordinator.isCurrent(c))
    }

    @Test
    fun cancelledOpenCannotCommitALateSession() {
        val coordinator = ReaderRequestCoordinator()
        val cancelledOpen = coordinator.begin(Kind.OPEN, "A")

        coordinator.reset()
        val nextOpen = coordinator.begin(Kind.OPEN, "B")

        assertFalse("closing the reader invalidates the old open", coordinator.isCurrent(cancelledOpen))
        assertTrue(coordinator.isCurrent(nextOpen))
        assertFalse(
            "a late return from the cancelled open must be discarded",
            coordinator.finish(cancelledOpen)
        )
        assertTrue("the replacement open must stay current", coordinator.isCurrent(nextOpen))
    }

    @Test
    fun cancelledSwitchCannotPublishProgressAfterTheReplacementBegan() {
        val coordinator = ReaderRequestCoordinator()
        val b = coordinator.begin(Kind.SWITCH, "B")
        coordinator.reset()
        coordinator.begin(Kind.SWITCH, "C")

        assertFalse(coordinator.publishProgress(b, "B"))
        assertNull("the cancelled attempt must not recreate an overlay", coordinator.snapshot().progressTargetKey)
    }

    @Test
    fun cancellationReturnsTheAttachmentKeyNeededToStopTheBlockingDownload() {
        val coordinator = ReaderRequestCoordinator()
        coordinator.begin(Kind.SWITCH, "TARGET_KEY")

        val cancelled = coordinator.reset()
        assertNotNull(cancelled)
        assertEquals("TARGET_KEY", cancelled?.attachmentKey)
        assertNull(coordinator.currentRequest())

        // Cancelling again (e.g. close after cancel) is safe and performs no download cancel.
        assertNull(coordinator.reset())
    }

    @Test
    fun cancelledAttemptCannotBeResurrectedByANewTokenOfTheSameTarget() {
        val coordinator = ReaderRequestCoordinator()
        val first = coordinator.begin(Kind.SWITCH, "B")
        coordinator.reset()

        val retry = coordinator.begin(Kind.SWITCH, "B")
        assertFalse(coordinator.isCurrent(first))
        assertTrue(coordinator.isCurrent(retry))
        assertTrue("a retry must be a distinct attempt", retry.id > first.id)
    }

    // ------------------------------------------------------------------
    // Production wiring
    // ------------------------------------------------------------------

    private val viewModel: String by lazy {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt")
        assertTrue(
            "MainViewModel.kt must be readable from the unit-test working dir: ${file.absolutePath}",
            file.exists()
        )
        file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(startMarker: String, endMarker: String): String {
        val start = viewModel.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = viewModel.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return viewModel.substring(start, end)
    }

    private fun indexOf(block: String, marker: String, from: Int = 0): Int {
        val index = block.indexOf(marker, from)
        assertTrue("missing marker: $marker", index >= 0)
        return index
    }

    @Test
    fun cancelInvalidatesTheAttemptBeforeClearingTheOverlayAndCancelsTheDownload() {
        val block = blockBetween(
            "    fun cancelPdfAttachmentSwitch() {",
            "    fun onPdfPageChanged("
        )

        val reset = indexOf(block, "val request = readerCoordinator.reset()")
        val jobCancel = indexOf(block, "activePdfSwitchJob?.cancel()")
        val downloadCancel =
            indexOf(block, "request?.let { deps.oneDriveFiles.cancelDownload(it.attachmentKey) }")
        val overlayClear = indexOf(block, "_pdfSwitchProgress.value = null")

        assertTrue("the token must be invalidated before the UI is cleared", reset < jobCancel)
        assertTrue("the abandoned blocking download must be cancelled", reset < downloadCancel)
        assertTrue("job cancellation alone is not enough", jobCancel < downloadCancel)
        assertTrue("the overlay is cleared last", downloadCancel < overlayClear)
    }

    @Test
    fun commitRechecksOwnershipBeforeDuringAndAfterTheIoHop() {
        val block = blockBetween(
            "    private suspend fun commitSwitchedPdfSession(",
            "    fun cancelPdfAttachmentSwitch() {"
        )

        val firstGuard = indexOf(block, "if (!readerCoordinator.isCurrent(request)) return false")
        val sourceGuard = indexOf(
            block,
            "if (beforeIo.activeAttachment.key != sourceSession.activeAttachment.key) return false"
        )
        val afterIoGuard = indexOf(
            block,
            "if (!readerCoordinator.isCurrent(request)) return false",
            from = sourceGuard + 1
        )
        val clearProgress = indexOf(block, "clearSwitchProgress(request)")
        val sessionWrite = indexOf(block, "_pdfSession.value = latestSession.copy(")

        assertTrue("the source attachment may not change during the download", firstGuard < sourceGuard)
        assertTrue("ownership must be re-checked after the IO hop", sourceGuard < afterIoGuard)
        assertTrue("old progress may only be cleared by the still-current owner", afterIoGuard < clearProgress)
        assertTrue("the session write must be the last step", clearProgress < sessionWrite)
    }

    @Test
    fun supersededSwitchCannotClearProgressBeforeCommitting() {
        val block = blockBetween(
            "    fun switchPdfAttachmentInReader(",
            "    /**\n     * Commits the switched session"
        )

        val downloadResult = indexOf(block, "val result = resolveAttachmentFile(latestTarget)")
        val guardAfterDownload = indexOf(
            block,
            "if (isStaleClearEpoch(startedEpoch) || !readerCoordinator.isCurrent(request))",
            from = downloadResult
        )
        val clearProgress = indexOf(block, "clearSwitchProgress(request)", from = downloadResult)
        val commit = indexOf(block, "commitSwitchedPdfSession(", from = clearProgress)

        assertTrue(
            "a stale switch returning from the download must not touch the new attempt",
            downloadResult < guardAfterDownload
        )
        assertTrue(
            "old progress may not be cleared before ownership is re-checked",
            guardAfterDownload < clearProgress
        )
        assertTrue(
            "only a still-current request may commit the target session",
            clearProgress < commit
        )
    }

    @Test
    fun beginningARequestAbortsThePreviousDownloadBeforeTakingOwnership() {
        val block = blockBetween(
            "    private fun beginReaderRequest(",
            "    /** Publishes the overlay only when [request] still owns the switch. */"
        )

        val abortOldDownload = indexOf(block, "deps.oneDriveFiles.cancelDownload(previous.attachmentKey)")
        val takeOwnership = indexOf(block, "return readerCoordinator.begin(kind, attachmentKey)")

        assertTrue(
            "a new open/switch must stop the superseded blocking download first",
            abortOldDownload < takeOwnership
        )
    }

    @Test
    fun cancelledOpenCannotClearProgressOrWriteASessionAfterTheDownload() {
        val block = blockBetween(
            "    private fun openAttachmentInReader(",
            "    /**\n     * Gate for every PDF action"
        )

        val guard = indexOf(
            block,
            "if (isStaleClearEpoch(startedEpoch) || !readerCoordinator.isCurrent(request))"
        )
        val progressClear = indexOf(block, "_pdfSwitchProgress.value = null")
        val sessionWrite = indexOf(block, "_pdfSession.value = PdfDocumentSession(")

        assertTrue("a stale open must return before clearing the overlay", guard < progressClear)
        assertTrue("a stale open must return before writing the session", progressClear < sessionWrite)
    }

    @Test
    fun closingTheReaderInvalidatesTheAttemptAndDropsTheSession() {
        val block = blockBetween(
            "    fun closePdfReader() {",
            "    fun openAttachmentExternally("
        )

        val reset = indexOf(block, "val request = readerCoordinator.reset()")
        val downloadCancel =
            indexOf(block, "request?.let { deps.oneDriveFiles.cancelDownload(it.attachmentKey) }")
        val sessionClear = indexOf(block, "_pdfSession.value = null")

        assertTrue(reset < downloadCancel)
        assertTrue("a late completion must not repopulate the closed reader", downloadCancel < sessionClear)
    }
}
