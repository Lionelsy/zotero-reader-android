package io.github.lionelsy.zoteroreader.ui

import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferPriority
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Drives the real [MainViewModel], the in-memory database and the real [MainScreen] for the
 * PDF reader wiring that the old source checks only read from text:
 *
 * - a page change persists the attachment's page progress and leaves `items.lastReadAt` alone, so
 *   flipping pages never rewrites the list-level timestamp;
 * - a failed in-reader attachment switch publishes the target key in `failedPdfSwitchKeys`, and
 *   MainScreen forwards that set to the reader so the PDF picker marks the failed row;
 * - a download the user looked away from keeps running, and when its file arrives it only
 *   refreshes the cache: the reader stays on the PDF that was asked for last.
 */
@RunWith(AndroidJUnit4::class)
class PdfReaderWiringInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class FakePdfFileService(
        private val results: Map<String, Result<File>>,
        /** Downloads the test lets go by hand; a key without a gate answers at once. */
        private val gates: Map<String, CompletableDeferred<Unit>> = emptyMap()
    ) : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        /** Every attachment asked for, in order. */
        val asked = CopyOnWriteArrayList<String>()

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
            asked += attachment.key
            gates[attachment.key]?.await()
            return results[attachment.key] ?: Result.failure(
                IOException("no fake file for ${attachment.key}")
            )
        }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) = Unit
    }

    private class EmptyPdfCache : PdfCacheService {
        /** How often the cache was asked for its size; the ViewModel asks after every cache change. */
        @Volatile
        var statsReads = 0L

        override suspend fun getCacheStats(): CacheStats = CacheStats(totalBytes = ++statsReads)
        override suspend fun evictIfNeeded(): Int = 0
        override suspend fun removeAttachmentCache(attachmentKey: String): Boolean = false
        override suspend fun clearAllCache(): Int = 0
        override suspend fun prefetchCollection(
            collectionKey: String,
            includeSubcollections: Boolean,
            onProgress: (completed: Int, total: Int) -> Unit
        ): Result<Int> = Result.success(0)
    }

    private class TestDependencies(
        private val app: ZoteroOdApplication,
        override val database: AppDatabase,
        override val prefs: AppPreferences,
        override val strings: ResourceAppStrings,
        override val oneDriveFiles: OneDriveFileService,
        override val pdfCache: PdfCacheService
    ) : AppDependencies by app

    private class IsolatedRuntime(
        val gate: MaintenanceGate,
        val coordinator: PdfTransferCoordinator,
        val services: MainViewModelRuntimeServices,
        val scope: CoroutineScope
    )

    private fun isolatedRuntime(files: OneDriveFileService): IsolatedRuntime {
        val gate = MaintenanceGate()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val coordinator = PdfTransferCoordinator(
            scope = scope,
            fileServiceProvider = { files },
            maintenanceGate = gate,
            workTracker = ForegroundWorkTracker(),
            ioDispatcher = Dispatchers.IO
        )
        return IsolatedRuntime(
            gate,
            coordinator,
            MainViewModelRuntimeServices(transferCoordinator = coordinator, maintenanceGate = gate),
            scope
        )
    }

    private fun onePagePdf(label: String): ByteArray {
        val content = "BT /F1 12 Tf 20 100 Td ($label) Tj ET"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] " +
                "/Resources << /Font << /F1 5 0 R >> >> /Contents 4 0 R >>",
            "<< /Length ${content.length} >>\nstream\n$content\nendstream",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
        )
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
        val offsets = IntArray(objects.size)
        objects.forEachIndexed { index, body ->
            offsets[index] = out.size()
            out.write("${index + 1} 0 obj\n$body\nendobj\n".toByteArray(Charsets.US_ASCII))
        }
        val xrefOffset = out.size()
        out.write("xref\n0 ${objects.size + 1}\n".toByteArray(Charsets.US_ASCII))
        out.write("0000000000 65535 f \n".toByteArray(Charsets.US_ASCII))
        offsets.forEach { offset ->
            out.write(
                String.format(Locale.US, "%010d 00000 n \n", offset)
                    .toByteArray(Charsets.US_ASCII)
            )
        }
        val trailer = "trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\n" +
            "startxref\n$xrefOffset\n%%EOF\n"
        out.write(trailer.toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    private fun testPrefs(strings: ResourceAppStrings): AppPreferences =
        AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        ).apply {
            oneDriveRefreshToken = "refresh-token-of-the-test"
        }

    @Test
    fun pageChangesPersistAttachmentProgressWithoutRewritingTheItemLastReadTimestamp() =
        runBlocking {
            val db = AppDatabase.createInMemory(app)
            val strings = ResourceAppStrings(app.resources)
            val prefs = testPrefs(strings)
            val pdfFile = File(app.cacheDir, "page-progress-${System.nanoTime()}.pdf").apply {
                writeBytes(onePagePdf("Page progress"))
            }
            val itemKey = "PAGE_ITEM"
            val attachmentKey = "PAGE_ATT"
            val freshKey = "PAGE_FRESH"
            val item = ItemEntity(
                key = itemKey,
                itemType = "journalArticle",
                title = "Page progress"
            )
            val attachment = AttachmentEntity(
                key = attachmentKey,
                parentItemKey = itemKey,
                filename = "Paper.pdf",
                contentType = "application/pdf",
                lastReadPage = 2,
                totalPages = 10
            )
            val dao = db.libraryDao()
            dao.upsertItems(listOf(item))
            dao.upsertAttachments(listOf(attachment))
            val files = FakePdfFileService(
                mapOf(
                    attachmentKey to Result.success(pdfFile),
                    freshKey to Result.success(pdfFile)
                )
            )
            val runtime = isolatedRuntime(files)
            val coordinator = runtime.coordinator
            val gate = runtime.gate
            val viewModel = MainViewModel(
                TestDependencies(
                    app = app,
                    database = db,
                    prefs = prefs,
                    strings = strings,
                    oneDriveFiles = files,
                    pdfCache = EmptyPdfCache()
                ),
                app,
                runtimeServices = runtime.services
            )
            try {
                viewModel.selectItem(itemKey)
                viewModel.openAttachmentInReader(item, attachment, listOf(attachment))
                withTimeout(10_000L) { viewModel.openPdfState.filterNotNull().first() }
                val opened = dao.getItemsByKeys(listOf(itemKey)).single()
                assertTrue("opening the PDF records the read mark", opened.isRead)
                assertTrue("opening stamps items.lastReadAt", opened.lastReadAt > 0L)
                val openedLastReadAt = opened.lastReadAt

                delay(50L)
                viewModel.onPdfPageChanged(attachmentKey, pageIndex = 7, totalPages = 20)
                withTimeout(10_000L) {
                    while (true) {
                        val row = dao.getAttachmentByKey(attachmentKey)
                        if (row?.lastReadPage == 7 && row.totalPages == 20) break
                        delay(10L)
                    }
                }
                // Give any stray write from the page-change path time to land before asserting.
                delay(250L)

                val afterPage = requireNotNull(dao.getAttachmentByKey(attachmentKey))
                assertEquals(7, afterPage.lastReadPage)
                assertEquals(20, afterPage.totalPages)
                val afterItem = dao.getItemsByKeys(listOf(itemKey)).single()
                assertEquals(
                    "a page change must persist only attachment progress, never items.lastReadAt",
                    openedLastReadAt,
                    afterItem.lastReadAt
                )
                assertEquals(opened.isRead, afterItem.isRead)

                // The open must run through the injected coordinator as an interactive reader claim.
                val openEntry = withTimeout(10_000L) {
                    coordinator.queue.first { q ->
                        q.items.any {
                            it.attachmentKey == attachmentKey && it.state == TransferItemState.SUCCEEDED
                        }
                    }
                }.items.first { it.attachmentKey == attachmentKey }
                assertEquals(TransferKind.READER_OPEN, openEntry.kind)
                assertEquals(TransferPriority.INTERACTIVE, openEntry.priority)
                withTimeout(10_000L) {
                    while (gate.activeSharedCount != 0) delay(10L)
                }

                // With an exclusive maintenance lease held elsewhere, an open is refused before it
                // reaches the file service and the current session stays in the reader.
                val fresh = AttachmentEntity(
                    key = freshKey,
                    parentItemKey = itemKey,
                    filename = "Fresh.pdf",
                    contentType = "application/pdf",
                    lastReadPage = 0,
                    totalPages = 1
                )
                val exclusive = requireNotNull(gate.tryAcquireExclusive()) {
                    "the idle maintenance gate must grant an exclusive lease"
                }
                try {
                    viewModel.openAttachmentInReader(item, fresh, listOf(fresh))
                    val queued = withTimeout(10_000L) {
                        viewModel.currentSnackbar.filterNotNull().first()
                    }
                    viewModel.onSnackbarShown(queued.id)
                    assertTrue("a refused open must report a failure", queued.snackbar.message.isNotBlank())
                    assertFalse(
                        "an exclusive maintenance lease must stop the open before the file service",
                        freshKey in files.asked
                    )
                    assertNull(
                        "an exclusive maintenance lease must refuse the transfer before it is queued",
                        coordinator.queue.value.items.firstOrNull { it.attachmentKey == freshKey }
                    )
                    assertEquals(
                        "a refused open must leave the current PDF in the reader",
                        attachmentKey,
                        viewModel.openPdfState.value?.session?.activeAttachment?.key
                    )
                } finally {
                    exclusive.close()
                }

                // Releasing the maintenance lease lets the same open through: the proof is not vacuous.
                viewModel.openAttachmentInReader(item, fresh, listOf(fresh))
                withTimeout(10_000L) {
                    coordinator.queue.first { q ->
                        q.items.any {
                            it.attachmentKey == freshKey && it.state == TransferItemState.SUCCEEDED
                        }
                    }
                }
                assertTrue(
                    "the released open must reach the file service",
                    freshKey in files.asked
                )
            } finally {
                viewModel.viewModelScope.cancel()
                runtime.scope.cancel()
                db.close()
                pdfFile.delete()
            }
        }

    @Test
    fun aDownloadLeftInBackgroundSettlesQuietlyAndAFailedSwitchReachesThePdfPicker() {
        val db = AppDatabase.createInMemory(app)
        val strings = ResourceAppStrings(app.resources)
        val prefs = testPrefs(strings)
        val pdfFile = File(app.cacheDir, "switch-wiring-${System.nanoTime()}.pdf").apply {
            writeBytes(onePagePdf("Switch wiring"))
        }
        val itemKey = "SWITCH_ITEM"
        val sourceKey = "SWITCH_SOURCE"
        val targetKey = "SWITCH_TARGET"
        val backgroundKey = "SWITCH_BGND"
        val item = ItemEntity(
            key = itemKey,
            itemType = "journalArticle",
            title = "Switch wiring"
        )
        fun pdf(key: String, filename: String) = AttachmentEntity(
            key = key,
            parentItemKey = itemKey,
            filename = filename,
            contentType = "application/pdf",
            lastReadPage = 0,
            totalPages = 1
        )
        val source = pdf(sourceKey, "Original.pdf")
        val target = pdf(targetKey, "Supplement.pdf")
        val background = pdf(backgroundKey, "Slow.pdf")
        val everyCandidate = listOf(source, target, background)
        // Slow.pdf is still downloading until the test lets it go.
        val letTheDownloadFinish = CompletableDeferred<Unit>()
        val files = FakePdfFileService(
            mapOf(
                sourceKey to Result.success(pdfFile),
                targetKey to Result.failure(IOException("target download failed")),
                backgroundKey to Result.success(pdfFile)
            ),
            gates = mapOf(backgroundKey to letTheDownloadFinish)
        )
        val cache = EmptyPdfCache()
        val runtime = isolatedRuntime(files)
        val coordinator = runtime.coordinator
        val viewModel = MainViewModel(
            TestDependencies(
                app = app,
                database = db,
                prefs = prefs,
                strings = strings,
                oneDriveFiles = files,
                pdfCache = cache
            ),
            app,
            runtimeServices = runtime.services
        )
        try {
            runBlocking {
                db.libraryDao().upsertItems(listOf(item))
                db.libraryDao().upsertAttachments(everyCandidate)
            }
            composeRule.setContent {
                ZoteroStudyTheme(darkTheme = false) {
                    MainScreen(
                        viewModel = viewModel,
                        windowWidthSizeClass = WindowWidthSizeClass.Compact
                    )
                }
            }
            composeRule.waitForIdle()

            // The user asks for a PDF that is still downloading, then reads another one.
            composeRule.runOnIdle {
                viewModel.selectItem(itemKey)
                viewModel.openAttachmentInReader(item, background, everyCandidate)
            }
            composeRule.waitUntil(10_000) { backgroundKey in files.asked }
            composeRule.waitUntil(10_000) {
                coordinator.queue.value.items.any {
                    it.attachmentKey == backgroundKey && it.state == TransferItemState.RUNNING
                }
            }
            composeRule.runOnIdle { viewModel.openAttachmentInReader(item, source, everyCandidate) }
            composeRule.waitUntil(10_000) {
                viewModel.openPdfState.value?.session?.activeAttachment?.key == sourceKey
            }
            composeRule.waitForIdle()
            composeRule.waitUntil(10_000) {
                coordinator.queue.value.items.any {
                    it.attachmentKey == sourceKey && it.state == TransferItemState.SUCCEEDED
                }
            }
            val readsBeforeTheDownloadFinished = cache.statsReads

            composeRule.runOnIdle { letTheDownloadFinish.complete(Unit) }
            composeRule.waitUntil(10_000) {
                coordinator.queue.value.items.any {
                    it.attachmentKey == backgroundKey && it.state == TransferItemState.SUCCEEDED
                }
            }

            // The download was not cancelled with the move to another PDF, and its file only
            // brings the cache numbers up to date: the reader stays on the PDF asked for last.
            composeRule.waitUntil(10_000) { cache.statsReads > readsBeforeTheDownloadFinished }
            composeRule.waitForIdle()
            composeRule.runOnIdle {
                assertEquals(
                    "a download that finishes late must not replace the PDF being read",
                    sourceKey,
                    viewModel.openPdfState.value?.session?.activeAttachment?.key
                )
                assertEquals(2, files.asked.size)
            }

            val moreActions = app.getString(R.string.reader_pdf_viewer_more_actions)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithContentDescription(moreActions)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }

            composeRule.runOnIdle { viewModel.switchPdfAttachmentInReader(target, 0) }
            composeRule.waitUntil(10_000) {
                viewModel.failedPdfSwitchKeys.value.contains(targetKey)
            }
            composeRule.waitForIdle()
            composeRule.waitUntil(10_000) {
                coordinator.queue.value.items.any {
                    it.attachmentKey == targetKey &&
                        it.state == TransferItemState.FAILED &&
                        it.failureMessage != null
                }
            }

            composeRule.onNodeWithContentDescription(moreActions).performClick()
            composeRule.waitForIdle()
            val failedStatus = app.getString(R.string.reader_pdf_picker_status_failed)
            composeRule.onNode(hasText(target.filename) and hasAnyAncestor(isPopup()))
                .assertIsDisplayed()
            composeRule.onNode(hasText(failedStatus) and hasAnyAncestor(isPopup()))
                .assertIsDisplayed()
        } finally {
            viewModel.viewModelScope.cancel()
            runtime.scope.cancel()
            db.close()
            pdfFile.delete()
        }
    }
}
