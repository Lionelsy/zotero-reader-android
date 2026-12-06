package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source contracts for the three behaviours that cannot be exercised by a plain JVM test (they
 * need Compose/Android IO): switch-attempt ownership, real local-folder state, and cache truth.
 *
 * These assertions fail if the production guard is removed - they must never be "fixed" by
 * reverting the behaviour.
 */
class PdfSwitchLifecycleContractTest {

    private fun source(path: String): String {
        val file = File(path)
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private val viewModel = source("src/main/java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt")
    private val mainScreen = source("src/main/java/io/github/lionelsy/zoteroreader/ui/MainScreen.kt")
    private val settingsScreen = source("src/main/java/io/github/lionelsy/zoteroreader/ui/settings/SettingsScreen.kt")
    private val detailPane = source("src/main/java/io/github/lionelsy/zoteroreader/ui/detail/ItemDetailPane.kt")
    private val cacheManager = source("src/main/java/io/github/lionelsy/zoteroreader/data/onedrive/PdfCacheManager.kt")
    private val strings = ResourceFileAppStrings()

    @Test
    fun switchProgressIsOwnedByTheCurrentReaderRequest() {
        assertTrue(
            "only publishSwitchProgress may write _pdfSwitchProgress for a switch",
            viewModel.contains("if (readerCoordinator.publishProgress(request, target.key))")
        )
        assertTrue(
            "clearing progress must be gated by the owning request",
            viewModel.contains("if (readerCoordinator.clearProgress(request))")
        )
        assertTrue(
            "a superseded switch must not commit the session",
            viewModel.contains("if (!readerCoordinator.isCurrent(request)) return false")
        )
        assertTrue(
            "starting a new open/switch must abort the previous request's blocking download",
            viewModel.contains("deps.oneDriveFiles.cancelDownload(previous.attachmentKey)")
        )
        assertTrue(
            "cancel must invalidate the attempt before clearing progress",
            viewModel.contains("val request = readerCoordinator.reset()")
        )
        assertTrue(
            "cancel/close must cancel the target download by key, not only the coroutine",
            viewModel.contains("request?.let { deps.oneDriveFiles.cancelDownload(it.attachmentKey) }")
        )
        assertTrue(
            "committing a switch must re-check the live session's source attachment",
            viewModel.contains("latestSession.activeAttachment.key != sourceSession.activeAttachment.key")
        )
    }

    @Test
    fun plainSwitchUsesTargetLastReadPageWhilePairUsesPendingPageTransfer() {
        assertTrue(
            "an unrelated PDF must open at its own lastReadPage",
            viewModel.contains("val sourcePageIndex = prevAttachment.lastReadPage.coerceAtLeast(0)")
        )
        val viewer = source("src/main/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfViewerScreen.kt")
        assertTrue(
            "the viewer must only transfer a page for a proven bilingual/plain pair",
            viewer.contains("isProvenBilingualPairSwitch(")
        )
        assertTrue(
            "the proven-pair check must inspect the full candidate list",
            viewer.contains("candidates = pdfCandidates")
        )
        assertFalse(
            "the old 'different bilingualness' heuristic must stay deleted",
            viewer.contains("val isBilingualPair = isBilingualPdf(target) != isBilingualPdf(currentAttachment)")
        )
        assertTrue(
            "a non-paired target must restore its own lastReadPage",
            viewer.contains("target.lastReadPage.coerceAtLeast(0)")
        )
        assertTrue(
            "a paired switch must keep the pendingPageTransfer mapping",
            viewer.contains("pendingPageTransfer = PageTransferState(")
        )
    }

    @Test
    fun multiPdfEntryListsEveryRealFilenameInsteadOfGuessing() {
        val viewer = source("src/main/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfViewerScreen.kt")
        val detailPane = source("src/main/java/io/github/lionelsy/zoteroreader/ui/detail/ItemDetailPane.kt")

        assertTrue(
            "the reader menu must build rows from every candidate with its own state",
            viewer.contains("buildPdfPickerEntries(")
        )
        assertTrue(
            "the reader menu must show the real filename",
            viewer.contains("text = entry.displayName")
        )
        assertFalse(
            "the reader menu must not fall back to the Zotero title as a filename",
            viewer.contains("att.filename.ifBlank { att.title")
        )
        assertTrue(
            "the detail card must show the real filename",
            detailPane.contains("val displayName = pdfDisplayFilename(attachment, strings)")
        )
        assertTrue(
            "the detail entry must open an explicit picker when several PDFs exist",
            detailPane.contains("R.string.reader_item_detail_select_pdf") &&
                strings.format(R.string.reader_item_detail_select_pdf, 2) == "选择 PDF（2）"
        )
        assertTrue(
            "the detail picker must use the shared real-filename/state model",
            detailPane.contains("buildPdfPickerEntries(")
        )
        assertFalse(
            "the detail entry must not keep a first-PDF fallback",
            detailPane.contains("?: candidates.firstOrNull()")
        )
        assertTrue(
            "the attachment card must use the file-level bilingual rule and say 双语副本",
            detailPane.contains("isBilingualPdf(attachment)") &&
                detailPane.contains("R.string.reader_item_detail_bilingual_copy") &&
                strings[R.string.reader_item_detail_bilingual_copy] == "双语副本"
        )
        assertFalse(
            "the card must not rely on the DB-only flag",
            detailPane.contains("attachment.isBilingualDual")
        )
        assertFalse(
            "the old '阅读双语 PDF' label implied a proven pair",
            detailPane.contains("阅读\${UiTerms.PDF_BILINGUAL} PDF")
        )
    }

    @Test
    fun settingsProbesFolderPermissionOnIoAndShowsRealState() {
        assertFalse(
            "checkLocalMirrorStatus must not run inside composition/remember",
            settingsScreen.contains("remember(settings.localStorageMirrorPath, localMirrorInput)")
        )
        assertTrue(
            "the settings status must be produced asynchronously",
            settingsScreen.contains("val mirrorStatus by produceState<LocalMirrorStatus>(")
        )
        assertTrue(
            "the settings probe must run on Dispatchers.IO",
            settingsScreen.contains("withContext(Dispatchers.IO) {")
        )
        assertTrue(
            "the checking state must have dedicated copy",
            settingsScreen.contains("R.string.settings_local_folder_checking") &&
                strings[R.string.settings_local_folder_checking] == "正在检查文件夹权限…"
        )
        assertFalse(
            "a picked URI must not be written as connected before the ViewModel verifies it",
            settingsScreen.contains("if (!busy) localMirrorInput = uriStr")
        )
    }

    @Test
    fun pdfSourceReadinessUsesProbedStatusNotNonBlankPath() {
        assertTrue(
            "MainScreen must use the probed local folder status",
            mainScreen.contains("val localFolderReady = localFolderStatus.isAccessible")
        )
        assertTrue(
            "detail readiness must include the probed state",
            mainScreen.contains("settings.hasOneDriveToken ||\n                localFolderReady")
        )
        assertFalse(
            "a non-blank mirror path must no longer mark OneDrive as ready",
            mainScreen.contains("settings.localStorageMirrorPath.isNotBlank()")
        )
        assertTrue(
            "a revoked SAF grant must produce a recoverable local-folder message",
            viewModel.contains("deps.strings[R.string.viewmodel_local_folder_temporarily_unavailable]")
        )
    }

    @Test
    fun offlineBadgesRequireAProbedReadableFile() {
        assertTrue(
            "the detail card must trust only the IO-probed offline set",
            detailPane.contains("val isCached = isOffline")
        )
        assertFalse(
            "the detail card must not OR a Cached state into the offline badge",
            detailPane.contains("attachment.isCachedLocally() || downloadState is DownloadState.Cached")
        )
        assertTrue(
            "the list badge must be cleared when no attachment is really readable",
            mainScreen.contains("if (row.hasCachedPdf && row.key !in offlineItemKeys)")
        )
        assertTrue(
            "the marker source must be an IO probe",
            viewModel.contains("val (attachmentKeys, itemKeys) = withContext(Dispatchers.IO)")
        )
        assertTrue(
            "the probe predicate must check all four file properties",
            viewModel.contains(".filter { isOfflineTruth(it.localCachePath) }")
        )
    }

    @Test
    fun prefetchReportsFinalRetainedAndEvictedCounts() {
        assertTrue(
            "prefetch must run a final bounded eviction before reporting",
            cacheManager.contains("val eviction = PdfCacheEvictor.evictWithOutcome(")
        )
        assertTrue(
            "prefetch must report retained + mirrored, not the mid-loop success count",
            cacheManager.contains("retainedCache = retainedCache")
        )
        assertTrue(
            "prefetch must report evictions explicitly",
            cacheManager.contains("evicted = evicted")
        )
        assertTrue(
            "the ViewModel summary must use the report",
            viewModel.contains("emitSnackbar(prefetchSummary(collectionName, report, deps.strings))")
        )
        assertFalse(
            "the old success-count snackbar must be gone",
            viewModel.contains("已离线缓存 \$count 个 PDF")
        )
    }
}
