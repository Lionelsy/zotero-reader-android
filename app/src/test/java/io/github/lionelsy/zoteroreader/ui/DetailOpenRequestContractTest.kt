package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level wiring test for a repeated tap on the detail top bar's PDF action while that PDF is
 * still being opened (quality backlog `detail-settings-2`).
 *
 * The bug: `beginReaderRequest` always aborts the download of the request it supersedes, and a
 * second open of the *same* attachment superseded the first one. The in-flight download was
 * cancelled, its `.part` file removed, and the new request started from byte zero.
 *
 * The dedup itself is [ReaderRequestCoordinator.inFlightFor], tested in
 * `ReaderRequestCoordinatorTest`. What is left to pin:
 *
 *  - the private open answers a repeat request before `beginReaderRequest` can abort anything;
 *  - the top bar action and the matching picker row are not tappable while that PDF downloads,
 *    so the user sees why a tap does nothing instead of tapping again;
 *  - the progress is shown on the action itself, which is where the user looks.
 */
class DetailOpenRequestContractTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = source.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return source.substring(start, end)
    }

    private fun occurrences(haystack: String, needle: String): Int {
        var count = 0
        var index = haystack.indexOf(needle)
        while (index >= 0) {
            count++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return count
    }

    @Test
    fun aRepeatOpenOfTheAttachmentAlreadyInFlightNeverReachesBeginReaderRequest() {
        val viewModel = source("ui/MainViewModel.kt")
        val open = blockBetween(
            viewModel,
            "    private fun openAttachmentInReader(",
            "    /**\n     * Gate for every PDF action"
        )

        val guard = open.indexOf("readerCoordinator.inFlightFor(attachment.key)")
        val begin = open.indexOf("val request = beginReaderRequest(")
        assertTrue("the open must ask the coordinator for the request already in flight", guard >= 0)
        assertTrue(
            "a repeat request must be answered before it can abort the running download",
            guard in 0 until begin
        )
        // `beginReaderRequest` keeps its contract for every *other* target (see
        // ReaderRequestCancellationTest): the fix is the early return in front of it, not a change
        // to what a genuinely superseding request does.
        val beginFunction = blockBetween(
            viewModel,
            "    private fun beginReaderRequest(",
            "    /** Publishes the overlay only when [request] still owns the switch. */"
        )
        assertFalse(
            "a request for another attachment must not whole-key cancel the superseded download",
            beginFunction.contains("deps.oneDriveFiles.cancelDownload(previous.attachmentKey)")
        )
        assertTrue(
            "a request for another attachment must still stop the superseded owned operation",
            beginFunction.contains("cancelOwnedDownloadOperation(") &&
                beginFunction.contains("ownerJobForReaderRequest(")
        )
    }

    @Test
    fun theTopBarActionIsNotTappableWhileItsPdfDownloads_andShowsTheProgress() {
        val pane = source("ui/detail/ItemDetailPane.kt")
        val single = blockBetween(pane, "val onlyPdf = pdfAttachments.single()", "            } else {\n                // Multiple PDFs")

        assertEquals(
            "the single-PDF action must ignore taps while that PDF downloads, and only then",
            1,
            occurrences(single, ".clickable(enabled = onlyDownload == null) { onQuickReadPdf(onlyPdf) }")
        )
        assertTrue(
            "the action itself must say that it is downloading and how far",
            single.contains("R.string.reader_item_detail_downloading_percent")
        )
        assertTrue(
            "a determinate ring needs the live progress",
            single.contains("CircularProgressIndicator(")
        )

        val picker = pane.substring(pane.indexOf("pdfPickerEntries.forEach { entry ->"))
        assertEquals(
            "a picker row whose PDF is downloading must be disabled, exactly like its attachment card",
            1,
            occurrences(picker, "enabled = !entry.isDownloading,")
        )
    }

    @Test
    fun aCancelledOpenEndsTheRequestAtOnce() {
        val viewModel = source("ui/MainViewModel.kt")
        val cancel = blockBetween(
            viewModel,
            "    fun cancelAttachmentDownload(attachmentKey: String) {",
            "    fun openExternalUrl("
        )
        // Without this the guard above stays answered by a request whose coroutine is cancelled
        // but still busy: "阅读 PDF" is then swallowed without a word until that coroutine returns.
        assertTrue(
            "the cancel must end the open's request, not only its coroutine",
            cancel.contains("readerCoordinator.inFlightFor(attachmentKey)?.let { readerCoordinator.finish(it) }")
        )
        assertTrue(
            "and forget where that open was going to land",
            cancel.contains("activeOpenLandingPages.remove(attachmentKey)")
        )
        // The request is only ended for an open this ViewModel started; a switch in flight for the
        // same attachment key is somebody else's and is not touched.
        assertTrue(cancel.contains("if (job != null) {"))
    }

    @Test
    fun theUnconditionalSinglePdfClickIsGone() {
        val pane = source("ui/detail/ItemDetailPane.kt")
        assertEquals(
            "the top bar action must not be clickable regardless of the download state",
            0,
            occurrences(pane, ".clickable { onQuickReadPdf(onlyPdf) }")
        )
        assertTrue(
            "the attachment card keeps its own gate; the two must stay in step",
            pane.contains(".clickable(enabled = !isDownloading, onClick = onClick)")
        )
    }
}
