package io.github.lionelsy.zoteroreader.ui

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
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
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives the real [MainScreen], [MainViewModel] and in-memory database through the full-screen
 * reader focus/accessibility contract:
 *
 * - opening the note reader from the All-Notes list, the detail note card or the PDF reader from
 *   the detail top bar clears the workspace focus (`clearFocus(force = true)`), removes the
 *   workspace (search field and sidebar) from the semantics tree and announces the top overlay
 *   with its pane title as a traversal group;
 * - closing each reader returns real input focus to the exact row/card that opened it, not to the
 *   search field, proving the list/detail trigger-surface routing and the focus-return request.
 *
 * The pure decision precedence and the pane fallback are covered on the JVM by
 * `ReaderOverlayFocusPolicyTest`.
 */
@RunWith(AndroidJUnit4::class)
class ReaderOverlayFocusUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class RecordingFocusManager(
        private val delegate: FocusManager
    ) : FocusManager by delegate {
        val clearedWithForce = mutableListOf<Boolean>()

        override fun clearFocus(force: Boolean) {
            clearedWithForce += force
            delegate.clearFocus(force)
        }
    }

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

    private fun seed(db: AppDatabase) = runBlocking {
        db.libraryDao().upsertItems(
            listOf(
                ItemEntity(
                    key = ITEM_KEY,
                    itemType = "journalArticle",
                    title = ITEM_TITLE,
                    dateAdded = "2026-01-01 00:00:00",
                    dateModified = "2026-01-01 00:00:00"
                )
            )
        )
        db.libraryDao().upsertAttachments(
            listOf(
                AttachmentEntity(
                    key = PDF_KEY,
                    parentItemKey = ITEM_KEY,
                    title = "Paper",
                    filename = "paper.pdf",
                    contentType = "application/pdf"
                )
            )
        )
        db.libraryDao().upsertNotes(
            listOf(
                NoteEntity(
                    key = NOTE_KEY,
                    parentItemKey = ITEM_KEY,
                    title = NOTE_TITLE,
                    htmlContent = "<p>note body</p>",
                    plainText = "note body",
                    dateAdded = "2026-01-01 00:00:00",
                    dateModified = "2026-01-01 00:00:00"
                )
            )
        )
    }

    private fun listSearchField(label: String): SemanticsMatcher =
        hasSetTextAction() and hasContentDescription(label)

    /** Hide the IME, whose raw inset is taller than this density-compressed test host. */
    private fun hideSoftKeyboard() {
        val root = composeRule.onRoot().fetchSemanticsNode().root as? ViewRootForTest
            ?: return
        val view = root.view
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE)
            as InputMethodManager
        composeRule.runOnIdle { imm.hideSoftInputFromWindow(view.windowToken, 0) }
        composeRule.waitUntil(3_000) {
            composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().any {
                it.boundsInRoot.height > 0f
            }
        }
    }

    private fun focusSearchField(label: String) {
        val field = composeRule.onNode(listSearchField(label))
        field.performTouchInput { click() }
        composeRule.waitForIdle()
        field.assertIsFocused()
        hideSoftKeyboard()
    }

    private fun assertWorkspaceInputsNotFocused(label: String) {
        composeRule.onNode(listSearchField(label)).assertIsNotFocused()
        val inputs = composeRule.onAllNodes(hasSetTextAction())
        val nodes = inputs.fetchSemanticsNodes()
        assertEquals(
            "the expanded three-pane workspace must expose both the sidebar tag filter " +
                "and the list search field",
            2,
            nodes.size
        )
        for (index in nodes.indices) {
            inputs[index].assertIsNotFocused()
        }
    }

    private fun waitUntilFocused(matcher: SemanticsMatcher) {
        composeRule.waitUntil(5_000) {
            runCatching { composeRule.onNode(matcher).assertIsFocused() }.isSuccess
        }
        composeRule.waitForIdle()
    }

    private fun assertOverlayBoundary(paneTitle: String) {
        val matcher = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, paneTitle)
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }
        val config = composeRule.onNode(matcher).fetchSemanticsNode().config
        assertEquals(paneTitle, config[SemanticsProperties.PaneTitle])
        assertEquals(true, config[SemanticsProperties.IsTraversalGroup])
    }

    private fun assertWorkspaceHidden(sidebarLabel: String) {
        assertTrue(
            "the workspace search field must leave the semantics tree",
            composeRule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty()
        )
        assertTrue(
            "the workspace sidebar must leave the semantics tree",
            composeRule.onAllNodesWithText(sidebarLabel).fetchSemanticsNodes().isEmpty()
        )
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun readersTakeOverTheSemanticsTreeAndRestoreFocusToTheirTriggers() {
        val db = AppDatabase.createInMemory(app)
        val strings = ResourceAppStrings(app.resources)
        val prefs = AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        ).apply {
            oneDriveRefreshToken = "refresh-token-of-the-test"
        }
        val pdfFile = File(app.cacheDir, "overlay-focus-${System.nanoTime()}.pdf").apply {
            writeBytes(onePagePdf("Overlay focus"))
        }
        val files = FakePdfFileService(mapOf(PDF_KEY to Result.success(pdfFile)))
        val viewModel = try {
            seed(db)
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
            var recordingManager: RecordingFocusManager? = null
            composeRule.setContent {
                val realFocusManager = LocalFocusManager.current
                val recording = remember { RecordingFocusManager(realFocusManager) }
                recordingManager = recording
                // Clickable cards are intentionally focusable only outside touch mode; this
                // contract exercises keyboard/D-pad focus restoration to the reader trigger.
                val keyboardInputMode = remember {
                    object : InputModeManager {
                        override val inputMode: InputMode = InputMode.Keyboard

                        override fun requestInputMode(inputMode: InputMode): Boolean = false
                    }
                }
                ZoteroStudyTheme(darkTheme = false) {
                    CompositionLocalProvider(
                        LocalFocusManager provides recording,
                        LocalInputModeManager provides keyboardInputMode,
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
            val recorder = requireNotNull(recordingManager)

            val allNotesLabel = app.getString(R.string.sidebar_library_nav_all_notes)
            val allItemsLabel = app.getString(R.string.sidebar_library_nav_all_items)
            val notesSearchLabel =
                app.getString(R.string.sidebar_list_search_accessibility_notes)
            val itemsSearchLabel =
                app.getString(R.string.sidebar_list_search_accessibility_items)
            val notePaneTitle = app.getString(R.string.viewmodel_reader_pane_title_note)
            val pdfPaneTitle = app.getString(R.string.viewmodel_reader_pane_title_pdf)
            val noteBack = app.getString(R.string.reader_note_web_view_back)
            val pdfBack = app.getString(R.string.reader_pdf_viewer_back)
            val fullscreenDesc = app.getString(R.string.reader_item_detail_fullscreen_note_a11y)
            val readPdfLabel = app.getString(R.string.reader_item_detail_read_pdf)

            // ------------------------------------------------------------------
            // 1. Note opened from the All-Notes list: list surface return.
            // ------------------------------------------------------------------
            composeRule.onNodeWithText(allNotesLabel).performClick()
            composeRule.waitUntil(5_000) {
                viewModel.navigationFilter.value == NavigationFilter.AllNotes
            }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText(NOTE_TITLE).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            focusSearchField(notesSearchLabel)

            recorder.clearedWithForce.clear()
            composeRule.onNodeWithText(NOTE_TITLE).performClick()
            composeRule.waitUntil(10_000) {
                viewModel.openNoteTarget.value != null &&
                    viewModel.openNoteLoading.value == null
            }
            composeRule.waitForIdle()
            assertTrue(
                "opening the note reader must clear focus with force = true",
                recorder.clearedWithForce.contains(true)
            )
            assertOverlayBoundary(notePaneTitle)
            assertWorkspaceHidden(allItemsLabel)

            composeRule.onNodeWithContentDescription(noteBack).performClick()
            composeRule.waitUntil(10_000) {
                viewModel.openNoteTarget.value == null &&
                    viewModel.openNoteLoading.value == null
            }
            waitUntilFocused(hasText(NOTE_TITLE))
            composeRule.onNodeWithText(NOTE_TITLE).assertIsFocused()
            assertWorkspaceInputsNotFocused(notesSearchLabel)

            // ------------------------------------------------------------------
            // 2. Note opened from the detail note card: detail surface return.
            // ------------------------------------------------------------------
            composeRule.onNodeWithText(allItemsLabel).performClick()
            composeRule.waitUntil(5_000) {
                viewModel.navigationFilter.value == NavigationFilter.AllItems
            }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText(ITEM_TITLE).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(ITEM_TITLE).performClick()
            composeRule.waitUntil(10_000) {
                viewModel.selectedItemKey.value == ITEM_KEY &&
                    (viewModel.selectedDetailLookup.value as? DetailLookup.Ready<*, *>)?.itemKey == ITEM_KEY
            }
            composeRule.waitForIdle()

            val notesJump = app.getString(R.string.detail_jump_notes, 1)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText(notesJump).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText(notesJump).performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithContentDescription(fullscreenDesc)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.waitForIdle()
            val fullscreenTrigger = hasContentDescription(fullscreenDesc) and hasClickAction()
            composeRule.onNode(fullscreenTrigger).performScrollTo()
            focusSearchField(itemsSearchLabel)

            recorder.clearedWithForce.clear()
            composeRule.onNode(fullscreenTrigger).performClick()
            composeRule.waitUntil(10_000) {
                viewModel.openNoteTarget.value != null &&
                    viewModel.openNoteLoading.value == null
            }
            composeRule.waitForIdle()
            assertTrue(
                "opening the note reader from detail must clear focus with force = true",
                recorder.clearedWithForce.contains(true)
            )
            assertOverlayBoundary(notePaneTitle)
            assertWorkspaceHidden(allItemsLabel)

            composeRule.onNodeWithContentDescription(noteBack).performClick()
            composeRule.waitUntil(10_000) {
                viewModel.openNoteTarget.value == null &&
                    viewModel.openNoteLoading.value == null
            }
            waitUntilFocused(fullscreenTrigger)
            composeRule.onNode(fullscreenTrigger).assertIsFocused()
            assertWorkspaceInputsNotFocused(itemsSearchLabel)

            // ------------------------------------------------------------------
            // 3. PDF opened from the detail top bar: the PDF card is the return row.
            // ------------------------------------------------------------------
            focusSearchField(itemsSearchLabel)
            recorder.clearedWithForce.clear()
            composeRule.onNodeWithText(readPdfLabel).performClick()
            composeRule.waitUntil(10_000) { viewModel.openPdfState.value != null }
            composeRule.waitForIdle()
            assertTrue(
                "opening the PDF reader must clear focus with force = true",
                recorder.clearedWithForce.contains(true)
            )
            assertOverlayBoundary(pdfPaneTitle)
            assertWorkspaceHidden(allItemsLabel)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithContentDescription(pdfBack)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.onNodeWithContentDescription(pdfBack).performClick()
            composeRule.waitUntil(10_000) { viewModel.openPdfState.value == null }
            val pdfCard = hasText("paper.pdf") and hasClickAction()
            waitUntilFocused(pdfCard)
            composeRule.onNode(pdfCard).assertIsFocused()
            assertWorkspaceInputsNotFocused(itemsSearchLabel)
        } finally {
            viewModel.viewModelScope.cancel()
            db.close()
            pdfFile.delete()
        }
    }

    private companion object {
        const val ITEM_KEY = "OVERLAY_ITEM"
        const val ITEM_TITLE = "Attention is all you need"
        const val NOTE_KEY = "OVERLAY_NOTE"
        const val NOTE_TITLE = "Attention reading notes"
        const val PDF_KEY = "OVERLAY_PDF"
    }
}
