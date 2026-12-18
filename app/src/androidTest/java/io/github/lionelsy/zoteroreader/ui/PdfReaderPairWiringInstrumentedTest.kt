package io.github.lionelsy.zoteroreader.ui

import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onAllNodes
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives the real [MainViewModel], in-memory Room database and [MainScreen] through the manual
 * original <-> translation pairing:
 *
 * - the selected item and the open reader both read the stored pair row;
 * - MainScreen forwards it to the detail cards and the embedded reader, where the Original /
 *   Bilingual capsule appears from the manual pair even though no filename proves one;
 * - tapping the capsule switches the real session, the overflow list shows all real filenames and
 *   marks only the paired two with their roles, and switching to a third PDF drops the capsule;
 * - clearing the pair from a card menu removes the stored row.
 */
@RunWith(AndroidJUnit4::class)
class PdfReaderPairWiringInstrumentedTest {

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
                java.io.IOException("no fake file for ${attachment.key}")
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
    fun storedManualPairDrivesTheReaderCapsulePickerAndClear() {
        val db = AppDatabase.createInMemory(app)
        val strings = ResourceAppStrings(app.resources)
        val prefs = testPrefs(strings)
        val pdfFile = File(app.cacheDir, "pair-wiring-${System.nanoTime()}.pdf").apply {
            writeBytes(onePagePdf("Pair wiring"))
        }
        val itemKey = "PAIR_ITEM"
        val originalKey = "PAIR_ORIG"
        val translationKey = "PAIR_TRANS"
        val thirdKey = "PAIR_THIRD"
        val item = ItemEntity(
            key = itemKey,
            itemType = "journalArticle",
            title = "Pair wiring"
        )
        // Ordinary filenames: automatic detection cannot pair them; only the stored row can.
        val original = AttachmentEntity(
            key = originalKey,
            parentItemKey = itemKey,
            filename = "alpha.pdf",
            contentType = "application/pdf",
            lastReadPage = 0,
            totalPages = 1
        )
        val translation = AttachmentEntity(
            key = translationKey,
            parentItemKey = itemKey,
            filename = "beta.pdf",
            contentType = "application/pdf",
            lastReadPage = 0,
            totalPages = 1
        )
        val third = AttachmentEntity(
            key = thirdKey,
            parentItemKey = itemKey,
            filename = "gamma.pdf",
            contentType = "application/pdf",
            lastReadPage = 0,
            totalPages = 1
        )
        val pair = BilingualPairEntity(
            itemKey = itemKey,
            originalAttachmentKey = originalKey,
            bilingualAttachmentKey = translationKey
        )
        val files = FakePdfFileService(
            mapOf(
                originalKey to Result.success(pdfFile),
                translationKey to Result.success(pdfFile),
                thirdKey to Result.success(pdfFile)
            )
        )
        val viewModel = MainViewModel(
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
        try {
            runBlocking {
                val dao = db.libraryDao()
                dao.upsertItems(listOf(item))
                dao.upsertAttachments(listOf(original, translation, third))
                dao.upsertBilingualPair(pair)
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
            composeRule.runOnIdle { viewModel.selectItem(itemKey) }
            composeRule.waitUntil(10_000) {
                viewModel.selectedBilingualPair.value == pair
            }
            composeRule.waitForIdle()

            val originalRole = app.getString(R.string.reader_pdf_picker_pair_original)
            val translationRole = app.getString(R.string.reader_pdf_picker_pair_translation)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(hasScrollToNodeAction()).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodes(hasScrollToNodeAction())[0]
                .performScrollToNode(hasText("alpha.pdf"))
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText(originalRole).fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithText(translationRole).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(originalRole).assertIsDisplayed()
            composeRule.onNodeWithText(translationRole).assertIsDisplayed()

            composeRule.runOnIdle {
                viewModel.openAttachmentInReader(item, original, listOf(original, translation, third))
            }
            composeRule.waitUntil(10_000) {
                viewModel.openPdfState.value?.bilingualPair == pair
            }
            composeRule.waitForIdle()

            val bilingualLabel = app.getString(R.string.reader_pdf_viewer_bilingual_capsule)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText(bilingualLabel).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(bilingualLabel).assertIsDisplayed().performClick()
            composeRule.waitUntil(10_000) {
                viewModel.openPdfState.value?.session?.activeAttachment?.key == translationKey
            }
            composeRule.waitForIdle()

            val moreActions = app.getString(R.string.reader_pdf_viewer_more_actions)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithContentDescription(moreActions)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.onNodeWithContentDescription(moreActions).performClick()
            composeRule.waitForIdle()

            val popupItem: (String) -> androidx.compose.ui.test.SemanticsMatcher = { label ->
                hasText(label) and hasAnyAncestor(isPopup())
            }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodes(popupItem("gamma.pdf")).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(popupItem("alpha.pdf")).assertIsDisplayed()
            composeRule.onNode(popupItem("beta.pdf")).assertIsDisplayed()
            composeRule.onNode(popupItem("gamma.pdf")).assertIsDisplayed()
            assertEquals(
                "only the paired original carries the original role",
                1,
                composeRule.onAllNodes(popupItem(originalRole)).fetchSemanticsNodes().size
            )
            assertEquals(
                "only the paired translation carries the translation role",
                1,
                composeRule.onAllNodes(popupItem(translationRole)).fetchSemanticsNodes().size
            )

            composeRule.onNode(popupItem("gamma.pdf")).performClick()
            composeRule.waitUntil(10_000) {
                viewModel.openPdfState.value?.session?.activeAttachment?.key == thirdKey
            }
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithText(bilingualLabel).fetchSemanticsNodes().isEmpty()
            }

            val back = app.getString(R.string.reader_pdf_viewer_back)
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithContentDescription(back).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onAllNodesWithContentDescription(back)[0].performClick()
            composeRule.waitUntil(10_000) { viewModel.openPdfState.value == null }
            composeRule.waitForIdle()

            val selectPdf = app.getString(R.string.reader_item_detail_select_pdf, 3)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText(selectPdf).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            composeRule.onAllNodes(hasScrollToNodeAction())[0]
                .performScrollToNode(hasText("alpha.pdf"))
            composeRule.waitForIdle()

            val attachmentMore = app.getString(R.string.reader_item_detail_attachment_more_actions)
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithContentDescription(attachmentMore)
                    .fetchSemanticsNodes().size == 3
            }
            val moreNodes = composeRule.onAllNodesWithContentDescription(attachmentMore)
            moreNodes[1].performClick()
            composeRule.waitForIdle()
            val clearPair = app.getString(R.string.reader_bilingual_pair_clear)
            composeRule.onNode(hasText(clearPair) and hasAnyAncestor(isPopup())).performClick()
            composeRule.waitUntil(10_000) {
                viewModel.selectedBilingualPair.value == null
            }
            composeRule.waitForIdle()
            assertNull(runBlocking { db.libraryDao().getBilingualPair(itemKey) })
        } finally {
            viewModel.viewModelScope.cancel()
            db.close()
            pdfFile.delete()
        }
    }
}
