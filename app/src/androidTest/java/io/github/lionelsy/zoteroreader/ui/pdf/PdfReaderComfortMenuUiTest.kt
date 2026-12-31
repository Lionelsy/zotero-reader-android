package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import io.github.lionelsy.zoteroreader.ui.MainScreen
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Guards the real reader overflow menu's paper-tint, keep-screen and smart-fit controls through
 * MainScreen, EmbeddedPdfReaderScreen and MainViewModel persistence.
 *
 * The real reader is opened from the real [MainScreen] over an in-memory database, so a missing
 * overflow testTag, a dropped comfort parameter on the MainScreen/EmbeddedPdfReaderScreen bridge,
 * an unwired ViewModel callback or a missing selected/radio/48dp semantics fails the matching
 * assertion or times out.
 */
@RunWith(AndroidJUnit4::class)
class PdfReaderComfortMenuUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class FakePdfFileService(
        private val results: Map<String, Result<File>>
    ) : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            results[attachment.key] ?: Result.failure(
                IOException("no fake file for ${attachment.key}")
            )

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

    private class TestDependencies(
        private val app: ZoteroOdApplication,
        override val database: AppDatabase,
        override val prefs: AppPreferences,
        override val strings: ResourceAppStrings,
        override val oneDriveFiles: OneDriveFileService,
        override val pdfCache: PdfCacheService
    ) : AppDependencies by app

    private fun testPrefs(strings: ResourceAppStrings): AppPreferences =
        AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        ).apply {
            oneDriveRefreshToken = "refresh-token-of-the-test"
        }

    private fun multiPagePdf(pageCount: Int): ByteArray {
        val objects = mutableListOf<String>()
        objects += "<< /Type /Catalog /Pages 2 0 R >>"
        val pageObjects = (0 until pageCount).map { 3 + it * 2 }
        val contentObjects = (0 until pageCount).map { 4 + it * 2 }
        val fontObject = 3 + pageCount * 2
        objects += "<< /Type /Pages /Kids [${pageObjects.joinToString(" ") { "$it 0 R" }}] " +
            "/Count $pageCount >>"
        for (index in 0 until pageCount) {
            val content = "BT /F1 12 Tf 20 100 Td (Page ${index + 1}) Tj ET"
            objects += "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 300] " +
                "/Resources << /Font << /F1 $fontObject 0 R >> >> " +
                "/Contents ${contentObjects[index]} 0 R >>"
            objects += "<< /Length ${content.length} >>\nstream\n$content\nendstream"
        }
        objects += "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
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

    private fun isDisplayed(tag: String): Boolean =
        runCatching { composeRule.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess

    private fun exists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun realReaderOverflowMenuDrivesPaperTintKeepScreenAndSmartFitThroughMainScreen() {
        val db = AppDatabase.createInMemory(app)
        val strings = ResourceAppStrings(app.resources)
        val prefs = testPrefs(strings).apply {
            pdfPaperTint = PdfPaperTint.WARM_PAPER
            pdfNightInvert = false
            pdfKeepScreenOn = false
            pdfSmartFitEnabled = true
        }
        val pdfFile = File(app.cacheDir, "comfort-${System.nanoTime()}.pdf").apply {
            writeBytes(multiPagePdf(2))
        }
        val item = ItemEntity(
            key = ITEM_KEY,
            itemType = "journalArticle",
            title = "Comfort"
        )
        val attachment = AttachmentEntity(
            key = COMFORT_A,
            parentItemKey = ITEM_KEY,
            filename = "paper.pdf",
            contentType = "application/pdf",
            totalPages = 2
        )
        val files = FakePdfFileService(mapOf(COMFORT_A to Result.success(pdfFile)))
        val viewModel = try {
            runBlocking {
                db.libraryDao().upsertItems(listOf(item))
                db.libraryDao().upsertAttachments(listOf(attachment))
            }
            MainViewModel(
                TestDependencies(
                    app = app,
                    database = db,
                    prefs = prefs,
                    strings = strings,
                    oneDriveFiles = files,
                    pdfCache = EmptyPdfCache()
                ),
                app
            )
        } catch (t: Throwable) {
            db.close()
            pdfFile.delete()
            throw t
        }
        try {
            composeRule.setContent {
                ZoteroStudyTheme(darkTheme = false) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(density = 0.5f, fontScale = 1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .requiredWidth(1002.dp)
                                .requiredHeight(800.dp)
                        ) {
                            MainScreen(
                                viewModel = viewModel,
                                windowWidthSizeClass = WindowWidthSizeClass.Expanded,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
            composeRule.waitForIdle()

            composeRule.runOnIdle {
                viewModel.selectItem(ITEM_KEY)
                viewModel.openAttachmentInReader(item, attachment, listOf(attachment))
            }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                viewModel.openPdfState.value?.session?.activeAttachment?.key == COMFORT_A
            }
            composeRule.waitUntil(timeoutMillis = 10_000L) { isDisplayed("pdf_more_actions") }
            composeRule.onNodeWithTag("pdf_more_actions")
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
                .performClick()

            composeRule.waitUntil(timeoutMillis = 10_000L) {
                exists("pdf_paper_tint_warm_paper")
            }
            composeRule.waitForIdle()

            val tintTags = listOf(
                "pdf_paper_tint_original_white",
                "pdf_paper_tint_warm_paper",
                "pdf_paper_tint_soft_gray",
                "pdf_paper_tint_night"
            )
            for (tag in tintTags) {
                composeRule.onNodeWithTag(tag)
                    .assertIsDisplayed()
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                    .assertHeightIsAtLeast(48.dp)
            }
            composeRule.onNodeWithTag("pdf_paper_tint_warm_paper").assertIsSelected()
            composeRule.onNodeWithTag("pdf_paper_tint_original_white").assertIsNotSelected()
            composeRule.onNodeWithTag("pdf_paper_tint_soft_gray").assertIsNotSelected()
            composeRule.onNodeWithTag("pdf_paper_tint_night").assertIsNotSelected()
            composeRule.onNodeWithTag("pdf_smart_fit").assertIsSelected()
            composeRule.onNodeWithTag("pdf_keep_screen_on").assertIsNotSelected()

            composeRule.onNodeWithTag("pdf_paper_tint_night").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfPaperTint == PdfPaperTint.NIGHT &&
                    prefs.pdfNightInvert == true &&
                    viewModel.settings.value.pdfPaperTint == PdfPaperTint.NIGHT
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("pdf_paper_tint_night").assertIsSelected()
            composeRule.onNodeWithTag("pdf_paper_tint_warm_paper").assertIsNotSelected()

            composeRule.onNodeWithTag("pdf_keep_screen_on").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfKeepScreenOn == true &&
                    viewModel.settings.value.pdfKeepScreenOn == true
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("pdf_keep_screen_on").assertIsSelected()

            composeRule.onNodeWithTag("pdf_smart_fit").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfSmartFitEnabled == false &&
                    viewModel.settings.value.pdfSmartFitEnabled == false
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("pdf_smart_fit").assertIsNotSelected()

            composeRule.onNodeWithTag("pdf_paper_tint_warm_paper").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfPaperTint == PdfPaperTint.WARM_PAPER &&
                    prefs.pdfNightInvert == false &&
                    viewModel.settings.value.pdfPaperTint == PdfPaperTint.WARM_PAPER
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("pdf_paper_tint_warm_paper").assertIsSelected()
            composeRule.onNodeWithTag("pdf_paper_tint_night").assertIsNotSelected()
        } finally {
            viewModel.viewModelScope.cancel()
            db.close()
            pdfFile.delete()
        }
    }

    private companion object {
        const val ITEM_KEY = "COMFORT_ITEM"
        const val COMFORT_A = "COMFORT_A"
    }
}
