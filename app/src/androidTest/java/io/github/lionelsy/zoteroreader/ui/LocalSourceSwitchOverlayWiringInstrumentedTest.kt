package io.github.lionelsy.zoteroreader.ui

import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Drives the real [MainViewModel] and [MainScreen] through an in-reader attachment switch while
 * the target's download is still in flight:
 *
 * - with a readable local folder configured, the switch overlay says it is reading the local copy
 *   and never claims a OneDrive download;
 * - with no readable local folder (blank or missing path), the same overlay names the OneDrive
 *   fetch.
 *
 * This covers the whole wiring from the local-folder probe through the published switch progress
 * into the rendered overlay, instead of calling the label helper with a literal flag.
 */
@RunWith(AndroidJUnit4::class)
class LocalSourceSwitchOverlayWiringInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class SuspendingPdfFileService(
        private val sourceKey: String,
        private val sourceFile: File,
        private val targetKey: String
    ) : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        @Volatile
        var targetRequested = false
        private val releaseTarget = CompletableDeferred<Unit>()

        fun releaseTarget() {
            releaseTarget.complete(Unit)
        }

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            when (attachment.key) {
                targetKey -> {
                    targetRequested = true
                    releaseTarget.await()
                    Result.failure(IOException("target download still running"))
                }
                sourceKey -> Result.success(sourceFile)
                else -> Result.failure(IOException("unexpected attachment ${attachment.key}"))
            }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) = Unit
    }

    private class EmptyPdfCache : PdfCacheService {
        override suspend fun getCacheStats(): CacheStats = CacheStats()
        override suspend fun evictIfNeeded(): Int = 0
        override suspend fun removeAttachmentCache(attachmentKey: String): Boolean = false
        override suspend fun clearAllCache(): Int = 0
        override suspend fun prefetchCollection(
            collectionKey: String,
            includeSubcollections: Boolean,
            onProgress: (completed: Int, total: Int) -> Unit
        ): Result<Int> = Result.success(0)
    }

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val database: AppDatabase,
        override val prefs: AppPreferences,
        override val strings: ResourceAppStrings,
        override val oneDriveFiles: OneDriveFileService,
        override val pdfCache: PdfCacheService
    ) : AppDependencies by app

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

    private fun assertOverlayStatus(
        localFolder: File?,
        expectedRes: Int,
        oppositeRes: Int
    ) {
        val db = AppDatabase.createInMemory(app)
        val strings = ResourceAppStrings(app.resources)
        val prefs = AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        ).apply {
            oneDriveRefreshToken = "refresh-token-of-the-test"
            localStorageMirrorPath = localFolder?.absolutePath.orEmpty()
        }
        val pdfFile = File(app.cacheDir, "local-switch-${System.nanoTime()}.pdf").apply {
            writeBytes(onePagePdf("Local switch overlay"))
        }
        val itemKey = "LOCAL_SWITCH_ITEM"
        val sourceKey = "LOCAL_SWITCH_SRC"
        val targetKey = "LOCAL_SWITCH_TGT"
        val item = ItemEntity(
            key = itemKey,
            itemType = "journalArticle",
            title = "Local switch overlay"
        )
        val source = AttachmentEntity(
            key = sourceKey,
            parentItemKey = itemKey,
            filename = "Original.pdf",
            contentType = "application/pdf",
            lastReadPage = 0,
            totalPages = 1
        )
        val target = AttachmentEntity(
            key = targetKey,
            parentItemKey = itemKey,
            filename = "Supplement.pdf",
            contentType = "application/pdf",
            lastReadPage = 0,
            totalPages = 1
        )
        val service = SuspendingPdfFileService(sourceKey, pdfFile, targetKey)
        val viewModel = MainViewModel(
            Dependencies(
                app = app,
                database = db,
                prefs = prefs,
                strings = strings,
                oneDriveFiles = service,
                pdfCache = EmptyPdfCache()
            ),
            app
        )
        try {
            runBlocking {
                db.libraryDao().upsertItems(listOf(item))
                db.libraryDao().upsertAttachments(listOf(source, target))
            }
            runBlocking {
                withTimeout(5_000L) {
                    viewModel.settings.first { it.hasOneDriveToken }
                }
            }
            runBlocking {
                withTimeout(5_000L) {
                    when {
                        localFolder == null ->
                            viewModel.localFolderStatus.first { it == LocalMirrorStatus.Disabled }
                        localFolder.exists() ->
                            viewModel.localFolderStatus.first { it.isAccessible }
                        else ->
                            viewModel.localFolderStatus.first {
                                it != LocalMirrorStatus.Checking && !it.isAccessible
                            }
                    }
                }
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
            composeRule.runOnIdle {
                viewModel.selectItem(itemKey)
                viewModel.openAttachmentInReader(item, source, listOf(source, target))
            }
            composeRule.waitUntil(10_000L) {
                viewModel.openPdfState.value?.session?.activeAttachment?.key == sourceKey
            }
            composeRule.waitForIdle()

            composeRule.runOnIdle { viewModel.switchPdfAttachmentInReader(target, 0) }
            composeRule.waitUntil(10_000L) { service.targetRequested }

            val expected = app.getString(expectedRes, target.filename)
            val opposite = app.getString(oppositeRes, target.filename)
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(
                "the switch overlay must not show \"$opposite\" while the expected status is \"$expected\"",
                composeRule.onAllNodesWithText(opposite).fetchSemanticsNodes().isEmpty()
            )
        } finally {
            service.releaseTarget()
            viewModel.viewModelScope.cancel()
            db.close()
            pdfFile.delete()
            localFolder?.deleteRecursively()
        }
    }

    @Test
    fun aReadableLocalFolderShowsTheLocalReadingStatusInTheSwitchOverlay() {
        val localFolder = File(app.cacheDir, "local-mirror-${System.nanoTime()}").apply { mkdirs() }
        assertOverlayStatus(
            localFolder = localFolder,
            expectedRes = R.string.viewmodel_pdf_switch_reading_local,
            oppositeRes = R.string.viewmodel_pdf_switch_fetching_onedrive
        )
    }

    @Test
    fun withoutALocalFolderTheSwitchOverlayNamesTheOneDriveFetch() {
        assertOverlayStatus(
            localFolder = null,
            expectedRes = R.string.viewmodel_pdf_switch_fetching_onedrive,
            oppositeRes = R.string.viewmodel_pdf_switch_reading_local
        )
    }

    @Test
    fun aMissingLocalFolderPathDoesNotClaimLocalReading() {
        val missing = File(app.cacheDir, "missing-local-mirror-${System.nanoTime()}")
        assertOverlayStatus(
            localFolder = missing,
            expectedRes = R.string.viewmodel_pdf_switch_fetching_onedrive,
            oppositeRes = R.string.viewmodel_pdf_switch_reading_local
        )
    }
}
