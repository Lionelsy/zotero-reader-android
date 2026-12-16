package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source contracts for the behaviours that cannot be exercised by a plain JVM test (they need
 * Compose/Android IO): switch-attempt ownership, real local-folder state, cache truth, and the
 * manual original <-> translation pairing.
 *
 * The manual pairing is checked here for the same reason: reading it is a Room `Flow` observed by
 * a [io.github.lionelsy.zoteroreader.ui.MainViewModel] that needs a real `Application`, writing it
 * goes through that ViewModel's clear-aware coroutine scope, and the menu that triggers a write is
 * a Compose `DropdownMenu`. A JVM test cannot construct any of those, so these assertions guard
 * the wiring (read/write/clear through the one stored row, and the reader/list consuming the same
 * row) until a device run can exercise the taps.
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
    private val libraryDao = source("src/main/java/io/github/lionelsy/zoteroreader/data/db/LibraryDao.kt")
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
        assertFalse(
            "starting a new open/switch must not whole-key cancel the previous request's download",
            viewModel.contains("deps.oneDriveFiles.cancelDownload(previous.attachmentKey)")
        )
        assertTrue(
            "starting a new open/switch must abort only the previous request's owned operation",
            viewModel.contains("cancelOwnedDownloadOperation(") &&
                viewModel.contains("ownerJobForReaderRequest(")
        )
        assertTrue(
            "cancel must invalidate the attempt before clearing progress",
            viewModel.contains("val request = readerCoordinator.reset()")
        )
        assertFalse(
            "cancel/close must not whole-key cancel the target download",
            viewModel.contains("request?.let { deps.oneDriveFiles.cancelDownload(it.attachmentKey) }")
        )
        assertTrue(
            "cancel/close must cancel only the target request's owned operation",
            viewModel.contains("cancelOwnedDownloadOperation(") &&
                viewModel.contains("ownerJobForReaderRequest(")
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
    fun manualBilingualPairIsStoredAndReadByTheCapsuleSwitchAndLists() {
        assertTrue(
            "the detail pane must observe the stored pair for the selected item",
            viewModel.contains("libraryDao.observeBilingualPair(itemKey)")
        )
        assertTrue(
            "the reader must observe the pair of the session's item, not only the selection",
            viewModel.contains("activePdfBilingualPair")
        )
        assertTrue(
            "writing a side must read the current row first so the other side survives",
            viewModel.contains("current = libraryDao.getBilingualPair(item.key)")
        )
        assertTrue(
            "the accepted assignment must be persisted only while the files are still live",
            viewModel.contains("libraryDao.upsertBilingualPairIfAttachmentsLive(pair)")
        )
        assertTrue(
            "the DAO liveness check must run in the same transaction as the upsert",
            libraryDao.contains(
                "open suspend fun upsertBilingualPairIfAttachmentsLive(pair: BilingualPairEntity): Boolean"
            )
        )
        assertTrue(
            "the pair write must be registered with the clear-aware writer registry",
            viewModel.contains("launchClearableWriter(name = \"bilingual-pair:\${item.key}\")")
        )
        assertTrue(
            "the pair write must re-check the clear generation before it stores",
            viewModel.contains("if (isStaleClearEpoch(startedEpoch)) return@withContext null")
        )
        assertTrue(
            "clear must remove the row so automatic detection applies again",
            viewModel.contains("libraryDao.deleteBilingualPair(item.key)")
        )
        assertTrue(
            "the reader state must carry the same stored row",
            viewModel.contains("bilingualPair = bilingualPair")
        )
        assertTrue(
            "the detail pane must receive the pair and both menu callbacks",
            mainScreen.contains("bilingualPair = selectedBilingualPair") &&
                mainScreen.contains("viewModel.assignBilingualPairSide(") &&
                mainScreen.contains("viewModel::clearBilingualPair")
        )
        assertTrue(
            "the reader bridge must forward the stored pair",
            mainScreen.contains("bilingualPair = pdfState.bilingualPair")
        )

        val viewer = source("src/main/java/io/github/lionelsy/zoteroreader/ui/pdf/PdfViewerScreen.kt")
        assertTrue(
            "the capsule pair must use the manual choice",
            viewer.contains("resolveBilingualTargets(currentAttachment, pdfCandidates, manualBilingualPair)")
        )
        assertTrue(
            "page transfer must use the same manual pair",
            viewer.contains("manualPair = manualBilingualPair")
        )
        assertTrue(
            "the PDF list must label the same effective pair",
            viewer.contains("bilingualPair = pdfListPair")
        )
        assertTrue(
            "the detail PDF list must label the effective pair too",
            detailPane.contains("resolveBilingualPair(pdfAttachments, bilingualPair)") &&
                detailPane.contains("bilingualPair = effectivePair")
        )
        assertTrue(
            "the detail PDF cards must mark the pair's original / translation sides",
            detailPane.contains("pairSide: PdfPairSide?") &&
                detailPane.contains("R.string.reader_pdf_picker_pair_original") &&
                detailPane.contains("R.string.reader_pdf_picker_pair_translation")
        )

        assertTrue(
            "each PDF card menu must offer both roles and the clear action",
            detailPane.contains("R.string.reader_bilingual_pair_set_original") &&
                detailPane.contains("R.string.reader_bilingual_pair_set_translation") &&
                detailPane.contains("R.string.reader_bilingual_pair_clear") &&
                detailPane.contains("BilingualPairSide.ORIGINAL") &&
                detailPane.contains("BilingualPairSide.BILINGUAL")
        )
        assertTrue(
            "the menu feedback must come from string resources",
            strings[R.string.reader_bilingual_pair_set_original] == "设为双语配对的原版" &&
                strings[R.string.reader_bilingual_pair_set_translation] == "设为双语配对的译文" &&
                strings[R.string.reader_bilingual_pair_clear] == "清除双语配对"
        )
        val clearAllBlock = libraryDao
            .substringAfter("open suspend fun clearAllLibraryData()")
            .substringBefore("}")
        assertTrue(
            "clear-all must wipe the pair table together with the library",
            clearAllBlock.contains("deleteAllBilingualPairs()")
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
            "the ViewModel summary must use the report",
            viewModel.contains("emitSnackbar(prefetchSummary(collectionName, report, deps.strings))")
        )
        assertFalse(
            "the old success-count snackbar must be gone",
            viewModel.contains("已离线缓存 \$count 个 PDF")
        )
    }
}
