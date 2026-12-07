package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level wiring tests for the attachment-matching, offline-truth and mirror-connection
 * rules that cannot be exercised on a plain JVM (they depend on Compose state, Android SAF
 * providers or the ViewModel's coroutine ownership).
 *
 * The pure/behavioral halves are covered by:
 * - `OneDriveFileManagerAttachmentMatchTest.readerSwitchFastPath_neverReusesAWrongNameDbPointer`
 * - `OfflineCacheTruthRegressionTest.strictOfflineTruthRejectsPartHiddenCrossKeyAndWrongNamePointers`
 * - `CacheStateInvalidationTest.removeStaleCachePathsInvalidatesTheDeletedKeys`
 * - `AttachmentNameMatcherStrictTest.graphWrongNameFailureMessageSurvivesTheSnackbarSanitizer`
 * - `LocalMirrorConnectionTruthRegressionTest.aGrantWhoseTreeRootIsNotQueryableIsRejectedInsteadOfConnected`
 */
class P02RegressionContractTest {

    private val strings = ResourceFileAppStrings()

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockAfter(source: String, marker: String, maxChars: Int = 8_000): String {
        val start = source.indexOf(marker)
        assertTrue("missing source marker: $marker", start >= 0)
        return source.substring(start, minOf(source.length, start + maxChars))
    }

    @Test
    fun readerSwitchFastPathUsesTheSharedCacheReuseContract() {
        val viewModel = source("ui/MainViewModel.kt")
        val switchBlock = blockAfter(viewModel, "fun switchPdfAttachmentInReader(", maxChars = 9_000)

        assertTrue(
            "switch must reuse only files that passed resolveExistingCachedFile",
            switchBlock.contains("?.resolveReusableCachedFile(latestTarget)")
        )
        assertFalse(
            "the old exists/canRead-only fast path must be gone",
            switchBlock.contains("val cachedPath = latestTarget.localCachePath")
        )
        assertFalse(
            "the switch must not hash a bare DB path itself",
            switchBlock.contains("OneDriveFileManager.computeFileMd5Hex(candidate)")
        )
    }

    @Test
    fun sourcePageWriteIsOwnedByTheSwitchRequestAndTrackedForClearAll() {
        val viewModel = source("ui/MainViewModel.kt")
        val switchBlock = blockAfter(viewModel, "fun switchPdfAttachmentInReader(", maxChars = 9_000)

        val begin = switchBlock.indexOf("val request = beginReaderRequest(")
        val write = switchBlock.indexOf("name = \"pdf-switch-progress:")
        assertTrue("the switch request must exist before persisting the source page", begin >= 0)
        assertTrue(
            "the source-page write must run after beginReaderRequest",
            write > begin
        )
        assertTrue(
            "the write must be a tracked clearable writer",
            switchBlock.contains("launchClearableWriter(\n            name = \"pdf-switch-progress:")
        )
        assertTrue(
            "a superseded/cancelled switch must not write its stale page",
            switchBlock.substring(write).contains("!readerCoordinator.isCurrent(request)")
        )
        assertTrue(
            "a newer live page must win over the captured switch-start page",
            switchBlock.contains("liveAttachment.lastReadPage.coerceAtLeast(0) != sourcePageIndex")
        )
    }

    @Test
    fun redownloadReachesOneDriveWhenBothSourcesAreConfigured() {
        val viewModel = source("ui/MainViewModel.kt")
        val block = blockAfter(viewModel, "fun redownloadAttachment(", maxChars = 5_000)

        assertTrue(
            "an explicit 重新下载 must try the OneDrive copy first when configured",
            block.contains("val remoteResult = deps.oneDriveFiles.redownloadAttachment(attachment)")
        )
        assertTrue(
            "a folder-only setup must still re-read the local folder",
            block.contains("sourceLabel = deps.strings[R.string.viewmodel_attachment_source_local_folder_mirror]")
        )
    }

    @Test
    fun failedSwitchClearsTheOptimisticReaderSpinnerAndShowsFailure() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")

        assertTrue(
            "a failed target must leave the pending state immediately",
            viewer.contains("if (requestedKey in failedSwitchKeys)")
        )
        assertTrue(
            "a published progress overlay disappearing without a session change must clear pending",
            viewer.contains("if (previous != null && pendingSwitchKey == previous)")
        )
        assertTrue(
            "the picker must receive failed keys",
            viewer.contains("failedKeys = failedSwitchKeys")
        )
        assertTrue(
            "the picker must receive offline keys",
            viewer.contains("offlineKeys = offlineAttachmentKeys")
        )

        val viewModel = source("ui/MainViewModel.kt")
        assertTrue(
            "the ViewModel must publish the failed target",
            viewModel.contains("_failedPdfSwitchKeys.value = _failedPdfSwitchKeys.value + latestTarget.key")
        )
        val mainScreen = source("ui/MainScreen.kt")
        assertTrue(
            "MainScreen must forward failed switch keys to the reader",
            mainScreen.contains("failedSwitchKeys = failedPdfSwitchKeys")
        )
    }

    @Test
    fun offlineFilterAndProbeCannotListAStalePointer() {
        val viewModel = source("ui/MainViewModel.kt")
        val mainScreen = source("ui/MainScreen.kt")

        assertTrue(
            "offline truth probes must be generation-guarded",
            viewModel.contains("private val offlineTruthProbe = AtomicLong(0L)")
        )
        assertTrue(
            "only the newest probe may publish its key sets",
            viewModel.contains("if (offlineTruthProbe.get() != probeId) return@launch")
        )
        assertTrue(
            "a pointer that fails the cache contract must be cleared",
            viewModel.contains("libraryDao.clearAttachmentCacheIfPathMatches(row.key, stalePath)")
        )
        assertTrue(
            "the cached-offline filter must intersect with the probed item keys",
            mainScreen.contains("displayedItems.filter { it.key in offlineItemKeys }")
        )
        val cacheManager = source("data/onedrive/PdfCacheManager.kt")
        assertTrue(
            "the production probe must apply the cache-root/key/name truth check",
            cacheManager.contains("isOfflineTruth(attachment, cacheRootDir)")
        )
        assertTrue(
            "the probe must be exposed to the ViewModel through the optional interface",
            cacheManager.contains("override fun isCachedFileUsable(attachment: AttachmentEntity): Boolean")
        )
    }

    @Test
    fun localSourceSwitchOverlayDoesNotClaimAOneDriveDownload() {
        val mainScreen = source("ui/MainScreen.kt")
        val viewModel = source("ui/MainViewModel.kt")

        assertTrue(
            "the progress carries whether a local source may serve the switch",
            viewModel.contains("fromLocalFolder = hasLocalFolderSource()")
        )
        assertTrue(
            "the overlay must name the local read",
            mainScreen.contains("R.string.viewmodel_pdf_switch_reading_local") &&
                strings.format(R.string.viewmodel_pdf_switch_reading_local, "paper.pdf")
                    .contains("正在读取本地副本")
        )
        assertTrue(
            "the overlay must only say OneDrive when no local source is configured",
            mainScreen.contains("} else if (fromLocalFolder) {")
        )
    }

    @Test
    fun staleCachePathRemovalInvalidatesDownloadStates() {
        val cacheManager = source("data/onedrive/PdfCacheManager.kt")
        val block = blockAfter(cacheManager, "override suspend fun removeStaleCachePaths(", maxChars = 3_000)

        assertTrue(
            "removeStaleCachePaths must invalidate the affected download states",
            block.contains("invalidateDownloadStates(affectedKeys)")
        )
        assertTrue(
            "the affected key comes from the attachment row that owned the path",
            block.contains("val mappedKey = keyByPath[target.path]")
        )
    }
}
