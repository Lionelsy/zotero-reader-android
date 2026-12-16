package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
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
 *
 * The copy-mismatch dialog's wiring is checked here for the same reason: recognising
 * `LocalMirrorCopyMismatchException` happens inside the ViewModel's open coroutine (it needs an
 * Application for the manager and the clear-epoch/request ownership), and the dialog itself is
 * Compose. Which entry point surfaces the mismatch is decided in those same coroutines: the
 * primary reader open must ask for it, while external open and the in-reader switch must keep the
 * cache-or-Graph fallback, so that split is pinned here. The decisions beneath it run for real:
 * - `LocalCopyMismatchActionTest` pins which buttons a folder-only or OneDrive setup sees;
 * - `UnverifiedLocalCopyTest` pins the "仍打开" copy's location, bytes and the absence of any
 *   cache metadata on the manager.
 *
 * The production `OneDriveFileManager` constructor takes an Android `Context`, so where the
 * still-open copy is staged in production is pinned here as well.
 *
 * The orphan-`.part` sweep is pinned here for its startup half: `ZoteroOdApp`'s services are
 * `by lazy` singletons built from a real `Context`, Keystore-backed preferences and the Room
 * database, and the warm-up runs in an application-owned `CoroutineScope`, so a plain JVM test
 * cannot construct the path that launches the sweep. The sweep itself and the
 * `PdfCacheManager.getCacheStats` call that runs it before measuring are exercised on real
 * temporary directories by `OrphanPartSweepTest`.
 *
 * The crash recorder's provider is pinned for the same reason: it reads the Application's
 * Keystore-backed preferences, which cannot be built here. `SafeCrashRecorderTest` exercises the
 * resolver and the redaction of two values; this file only checks that both stored credentials are
 * supplied and that the provider does not force the lazy during its own failure path.
 */
class AttachmentSourceWiringTest {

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
        val helper = blockAfter(
            viewModel,
            "private suspend fun redownloadAttachmentFromConfiguredSources(",
            maxChars = 2_000
        )
        val rule = blockAfter(
            viewModel,
            "internal suspend fun redownloadAttachmentFromSources(",
            maxChars = 2_500
        )

        assertTrue(
            "an explicit 重新下载 must resolve its source through the shared configured-source helper",
            block.contains("redownloadAttachmentFromConfiguredSources(")
        )
        assertTrue(
            "the configured-source helper must try the OneDrive copy first when configured",
            helper.contains("deps.oneDriveFiles.redownloadAttachment(target)") &&
                helper.contains("redownloadAttachmentFromSources(")
        )
        assertTrue(
            "a folder-only setup must still re-read the local folder",
            helper.contains("ensureLocalMirrorAttachment(target)")
        )
        assertTrue(
            "the shared source rule must keep the folder-only mirror label",
            rule.contains("strings[R.string.viewmodel_attachment_source_local_folder_mirror]")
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
        val downloadWaitUi = source("ui/DownloadWaitUi.kt")

        assertTrue(
            "the progress carries whether a local source may serve the switch",
            viewModel.contains("fromLocalFolder = hasLocalFolderSource()")
        )
        assertTrue(
            "the overlay must route its status through the shared wait/local lookup",
            mainScreen.contains("pdfSwitchDownloadWaitStatus(") &&
                mainScreen.contains("fromLocalFolder = fromLocalFolder")
        )
        assertTrue(
            "the overlay must name the local read",
            downloadWaitUi.contains("R.string.viewmodel_pdf_switch_reading_local") &&
                strings.format(R.string.viewmodel_pdf_switch_reading_local, "paper.pdf")
                    .contains("正在读取本地副本")
        )
        assertTrue(
            "the overlay must only say OneDrive when no local source is configured",
            downloadWaitUi.contains(
                "fromLocalFolder -> strings.format(R.string.viewmodel_pdf_switch_reading_local, targetLabel)"
            ) &&
                downloadWaitUi.contains(
                    "else -> strings.format(R.string.viewmodel_pdf_switch_fetching_onedrive, targetLabel)"
                )
        )
    }

    @Test
    fun copyMismatchPromptIsWiredFromTheOpenFailureToTheReaderAndDialog() {
        val viewModel = source("ui/MainViewModel.kt")
        val openBlock = blockAfter(viewModel, "private fun openAttachmentInReader(", maxChars = 8_000)

        assertTrue(
            "the reader entry must recognise the checksum mismatch instead of only showing a snackbar",
            openBlock.contains("if (error is LocalMirrorCopyMismatchException)")
        )
        assertTrue(
            "the prompt must carry what the reader needs to open the same request",
            openBlock.contains("_localCopyMismatchPrompt.value = LocalCopyMismatchPrompt(") &&
                openBlock.contains("hasOneDriveSource = hasOneDriveSource()")
        )

        val openAnywayBlock = blockAfter(viewModel, "fun openUnverifiedLocalCopyAnyway(", maxChars = 4_000)
        assertTrue(
            "仍打开 must ask the manager for the temporary local copy",
            openAnywayBlock.contains("manager.openUnverifiedLocalCopy(prompt.attachment)")
        )
        assertTrue(
            "仍打开 must publish the temporary file through the ordinary session gates",
            openAnywayBlock.contains("publishOpenedPdfSession(")
        )

        val redownloadBlock = blockAfter(viewModel, "fun redownloadLocalCopyMismatch(", maxChars = 3_700)
        assertTrue(
            "改从 OneDrive 重新下载 must use the shared configured-source redownload",
            redownloadBlock.contains("redownloadAttachmentFromConfiguredSources(")
        )
        assertTrue(
            "a successful redownload must publish the target PDF through a reader open request",
            redownloadBlock.contains("completeMismatchRedownload(") &&
                redownloadBlock.contains("publishOpenedPdfSession(") &&
                redownloadBlock.contains("openedPdfSessionAfterMismatchRedownload(")
        )
        assertTrue(
            "the redownload open must use the reader request and clear-epoch gates",
            redownloadBlock.contains("beginReaderRequest(") &&
                redownloadBlock.contains("isStaleClearEpoch(startedEpoch)")
        )
        assertTrue(
            "the redownload open must be tracked and cancellable like an ordinary open",
            redownloadBlock.contains("launchClearableWriter(") &&
                redownloadBlock.contains("activeOpenAttachmentJobs[prompt.attachment.key] = job")
        )
        assertTrue(
            "a failed redownload must keep the reload-failure report",
            redownloadBlock.contains("R.string.viewmodel_attachment_reload_failed")
        )
        assertFalse(
            "the mismatch action must not stop at the reloaded hint",
            redownloadBlock.contains("viewmodel_attachment_reloaded")
        )
        assertTrue(
            "取消/返回 must clear the prompt",
            blockAfter(viewModel, "fun dismissLocalCopyMismatch(", maxChars = 200)
                .contains("_localCopyMismatchPrompt.value = null")
        )

        val mainScreen = source("ui/MainScreen.kt")
        assertTrue(
            "MainScreen must observe the prompt",
            mainScreen.contains("viewModel.localCopyMismatchPrompt.collectAsStateWithLifecycle()")
        )
        val dialogBlock = blockAfter(mainScreen, "private fun LocalCopyMismatchDialog(", maxChars = 3_000)
        assertTrue(
            "the dialog's buttons must come from the pure action list",
            dialogBlock.contains("val actions = localCopyMismatchActions(prompt.hasOneDriveSource)") &&
                dialogBlock.contains("if (LocalCopyMismatchAction.REDOWNLOAD_FROM_ONEDRIVE in actions)")
        )
        assertTrue(
            "still-open, redownload and cancel must reach their ViewModel actions",
            dialogBlock.contains("onClick = onOpenAnyway") &&
                dialogBlock.contains("onClick = onRedownload") &&
                dialogBlock.contains("onClick = onDismiss")
        )
        assertEquals(
            "each of the three actions needs a 48dp touch target",
            3,
            dialogBlock.split("heightIn(min = 48.dp)").size - 1
        )
    }

    @Test
    fun onlyTheReadersPrimaryOpenAsksAboutAChecksumMismatch() {
        // The dialog decision lives in the ViewModel's open coroutines, which need an Application
        // and the clear-epoch/request ownership; the resolver and manager behavior below it are
        // covered by the other tests in this class and `UnverifiedLocalCopyTest`.
        val viewModel = source("ui/MainViewModel.kt")
        val openBlock = blockAfter(viewModel, "private fun openAttachmentInReader(", maxChars = 8_000)
        assertTrue(
            "the primary reader open must request the mismatch to be surfaced",
            openBlock.contains("resolveAttachmentFile(attachment, reportLocalCopyMismatch = true)")
        )

        val externalBlock = blockAfter(viewModel, "fun openAttachmentExternally(", maxChars = 3_000)
        assertTrue(
            "external open must keep the cache-or-Graph fallback instead of failing on a mismatch",
            externalBlock.contains("val result = resolveAttachmentFile(attachment)")
        )
        val switchBlock = blockAfter(viewModel, "fun switchPdfAttachmentInReader(", maxChars = 9_000)
        assertTrue(
            "the in-reader switch must keep the cache-or-Graph fallback too",
            switchBlock.contains("val result = resolveAttachmentFile(latestTarget)")
        )

        val manager = source("data/onedrive/OneDriveFileManager.kt")
        assertTrue(
            "the generic service entry must swallow the mismatch and fall back",
            manager.contains("surfaceLocalCopyMismatch = false")
        )
        assertTrue(
            "the primary open needs its own entry point that surfaces the mismatch",
            manager.contains("suspend fun ensureCachedAttachmentForReader(")
        )
    }

    @Test
    fun orphanPartSweepRunsAtStartupAndBeforeCacheStats() {
        val application = source("ZoteroOdApp.kt")
        // The function, not the next 8000 characters: a slice that ran past its closing brace kept
        // passing even when the launch was moved out of the warm-up into a function nothing calls.
        val warmUpStart = application.indexOf("private fun warmUpCriticalDependencies() {")
        val warmUpEnd = application.indexOf("private suspend fun rebuildCreatorsFtsOnce(", warmUpStart)
        assertTrue("the warm-up function must exist", warmUpStart >= 0)
        assertTrue("the warm-up must end before the next function", warmUpEnd > warmUpStart)
        val warmUp = application.substring(warmUpStart, warmUpEnd)
        val sweep = warmUp.indexOf("(oneDriveFiles as? OrphanPartSweeper)?.sweepOrphanPartFiles()")
        val launch = warmUp.lastIndexOf("startupScope.launch {", sweep)
        assertTrue(
            "a process killed mid-download leaves .part files that no other path reclaims",
            sweep >= 0
        )
        assertTrue("the sweep must stay inside the warm-up's own launch", launch >= 0 && launch < sweep)
        assertTrue(
            "a failed sweep must be recorded, not escape the startup scope",
            warmUp.contains("SafeCrashRecorder.recordNonFatal(\"warmup_part_sweep\", it)")
        )

        val cacheManager = source("data/onedrive/PdfCacheManager.kt")
        val stats = blockAfter(cacheManager, "override suspend fun getCacheStats(): CacheStats")
        val sweepInStats = stats.indexOf("(fileService as? OrphanPartSweeper)?.sweepOrphanPartFiles()")
        val scan = stats.indexOf("PdfCacheEvictor.scanCachedFiles(cacheRootDir)")
        assertTrue("cache statistics must sweep the leftovers", sweepInStats >= 0)
        assertTrue("the sweep must come before the disk scan", scan > sweepInStats)
    }

    @Test
    fun theCrashRecorderGetsBothStoredSecretsWithoutForcingPreferences() {
        // AppPreferences can only be built from a real Application context, and its Keystore failure
        // path records a non-fatal exception while it is constructing. The resolver rule and the
        // two-secret redaction run for real in SafeCrashRecorderTest; what is pinned here is the
        // Application wiring that supplies both stored credentials and does not re-enter the lazy.
        val application = source("ZoteroOdApp.kt")
        val start = application.indexOf("SafeCrashRecorder.install(this) {")
        val end = application.indexOf("SafeCrashRecorder.leaveBreadcrumb", start)
        assertTrue("the crash recorder must be installed at startup", start >= 0)
        assertTrue("the install block must end before the next startup step", end > start)
        val provider = application.substring(start, end)
        assertTrue(
            "the install must register the late-bound credential provider",
            provider.contains("currentCrashSanitizerSecrets(prefsDelegate)")
        )

        val resolver = blockAfter(
            application,
            "internal fun currentCrashSanitizerSecrets(",
            maxChars = 1_000
        )
        assertTrue(
            "the provider must supply every stored credential",
            resolver.contains("diagnosticsSecretValues()")
        )
        assertTrue(
            "the provider must not force a preferences init that is recording its own failure",
            resolver.contains("prefsDelegate.isInitialized()")
        )

        val prefs = source("data/prefs/AppPreferences.kt")
        val stored = blockAfter(prefs, "internal fun diagnosticsSecretValues()", maxChars = 1_000)
        assertTrue(
            "the Zotero API Key must be redacted from diagnostics",
            stored.contains("zoteroApiKey")
        )
        assertTrue(
            "the OneDrive refresh token must be redacted from diagnostics too",
            stored.contains("oneDriveRefreshToken")
        )
    }

    @Test
    fun theProductionManagerStagesTheStillOpenCopyInCacheDir_notInThePdfCache() {
        val manager = source("data/onedrive/OneDriveFileManager.kt")
        val productionConstructor = blockAfter(
            manager,
            "    constructor(\n        context: Context,",
            maxChars = 1_500
        )

        assertTrue(
            "the still-open copy is temporary app cache, so it must live under cacheDir",
            productionConstructor.contains("(context.applicationContext ?: context).cacheDir")
        )
        assertTrue(
            "the dedicated subdirectory keeps it out of files/pdf_cache and its statistics",
            productionConstructor.contains("UNVERIFIED_LOCAL_COPY_DIR_NAME")
        )
        assertTrue(
            "the production constructor must pass the override explicitly instead of using the fallback",
            productionConstructor.contains("unverifiedCopyDirOverride = File(")
        )
    }
}
