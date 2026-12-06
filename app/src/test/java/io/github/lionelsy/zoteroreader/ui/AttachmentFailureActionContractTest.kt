package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level wiring test for the "去设置" action on an attachment failure
 * (`MainViewModel.showAttachmentFailure`, quality backlog `typed-failure`).
 *
 * The decision itself is [attachmentFailureNeedsOneDriveSettings], tested in
 * `AttachmentFailureActionTest`. What is left to pin is that the ViewModel really asks the type and
 * no longer searches the failure text, that the three keyword resources are deleted rather than
 * left behind, and that a Graph 401 keeps that fact as a type instead of only as wording.
 */
class AttachmentFailureActionContractTest {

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
    fun theSettingsActionIsDecidedByTheFailureType_neverByItsWording() {
        val viewModel = source("ui/MainViewModel.kt")
        val failure = blockBetween(viewModel, "    private fun showAttachmentFailure(", "    class Factory(")

        assertTrue(
            "the action must come from the typed decision",
            failure.contains("val needsOneDriveSettings = attachmentFailureNeedsOneDriveSettings(error)")
        )
        assertFalse(
            "no failure text may be searched for a keyword any more",
            failure.contains("detail.contains(")
        )
        assertFalse(
            "the keyword resources must not be read anywhere",
            viewModel.contains("viewmodel_attachment_message_")
        )
    }

    @Test
    fun theKeywordResourcesNoCodeReadsAnyMoreAreDeleted() {
        val leftovers = R.string::class.java.fields
            .map { it.name }
            .filter { it.startsWith("viewmodel_attachment_message_") }
        assertTrue("delete resources nothing references (UnusedResources): $leftovers", leftovers.isEmpty())
    }

    @Test
    fun aGraph401IsKeptAsATypeWhenItsTextIsMadeSafe() {
        val manager = source("data/onedrive/OneDriveFileManager.kt")
        assertTrue(
            "the sanitized download failure must carry whether only a new sign-in fixes it",
            manager.contains("val requiresOneDriveSignIn: Boolean = false")
        )
        // Every place that used to build the sanitized failure from a message alone goes through the
        // factory that copies the "unauthorized" fact over from the original throwable.
        assertEquals(
            "the download's catch chain must not build a text-only failure any more",
            0,
            occurrences(manager, "else SafeDownloadException(msg)")
        )
        assertEquals(
            "the catch-all must not build a text-only failure any more",
            0,
            occurrences(manager, "Result.failure(SafeDownloadException(msg))")
        )
        assertTrue(manager.contains("internal fun safeDownloadException(t: Throwable, message: String): SafeDownloadException"))

        val cacheManager = source("data/onedrive/PdfCacheManager.kt")
        assertEquals(
            "the prefetch batch must not build a text-only failure any more",
            0,
            occurrences(cacheManager, "SafeDownloadException(safeDownloadFailureMessage(")
        )
    }
}
