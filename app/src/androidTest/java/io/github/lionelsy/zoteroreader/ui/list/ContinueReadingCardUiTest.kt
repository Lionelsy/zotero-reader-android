package io.github.lionelsy.zoteroreader.ui.list

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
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
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingEdition
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.MainScreen
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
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
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Guards the list-top continue-reading card's visibility, callbacks, detail fallback, invalidation
 * and MainScreen/ViewModel persistence wiring.
 *
 * The first two cases render the real [ItemListPane]; the remaining three drive the real
 * [MainScreen] and [MainViewModel] over an in-memory database, so a missing card condition or tag,
 * a broken callback, a missing invalid-record cleanup, or a missing persistence write on open,
 * switch, page-change or dismiss fails the matching case.
 */
@RunWith(AndroidJUnit4::class)
class ContinueReadingCardUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()
    private val strings = ResourceAppStrings(app.resources)

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val database: AppDatabase,
        override val prefs: AppPreferences,
        override val strings: ResourceAppStrings
    ) : AppDependencies by app

    private class ReaderDependencies(
        private val app: ZoteroOdApplication,
        override val database: AppDatabase,
        override val prefs: AppPreferences,
        override val strings: ResourceAppStrings,
        override val oneDriveFiles: OneDriveFileService,
        override val pdfCache: PdfCacheService
    ) : AppDependencies by app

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

    private fun validContinueReadingState() = ContinueReadingUiState(
        itemKey = "ITEM_1",
        title = "Paper",
        attachmentKey = "ATT_1",
        pageIndex = 4,
        totalPages = 10,
        lastReadAtEpochMillis = 1_700_000_000_000L
    )

    private fun itemRow(key: String, title: String) = ItemListRow(
        key = key,
        itemType = "journalArticle",
        title = title,
        creatorsSummary = "Shin et al.",
        date = "2017",
        year = "2017",
        publicationTitle = "NeurIPS"
    )

    private fun isDisplayed(tag: String): Boolean =
        runCatching { composeRule.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess

    private fun exists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun renderExpandedMainScreen(viewModel: MainViewModel) {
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

    @Test
    fun continueReadingCardShowsAtTheTopOfTheListAndHidesWithoutARecordOrInSelectionMode() {
        val continueReading = mutableStateOf<ContinueReadingUiState?>(
            validContinueReadingState()
        )
        val selectionMode = mutableStateOf(false)
        val selectedKeys = mutableStateOf<Set<String>>(emptySet())
        composeRule.setContent {
            ListPane(
                items = listOf(
                    itemRow("ITEM_1", "Attention is all you need"),
                    itemRow("ITEM_2", "Deep residual learning")
                ),
                continueReading = continueReading.value,
                selectionMode = selectionMode.value,
                selectedItemKeys = selectedKeys.value
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).assertIsDisplayed()
        composeRule.onNodeWithTag(ContinueReadingCardTestTags.DISMISS).assertIsDisplayed()
        composeRule.onNodeWithTag("item_list").assertIsDisplayed()

        composeRule.runOnIdle { continueReading.value = null }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).assertDoesNotExist()
        composeRule.onNodeWithTag("item_list").assertIsDisplayed()

        composeRule.runOnIdle {
            continueReading.value = validContinueReadingState()
            selectionMode.value = true
            selectedKeys.value = setOf("ITEM_1")
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).assertDoesNotExist()
        composeRule.onNodeWithTag("item_list").assertIsDisplayed()
    }

    @Test
    fun clickingContinueReadingCardAndItsDismissButtonInvokesTheHostCallbacks() {
        var continueClicks = 0
        var dismissClicks = 0
        composeRule.setContent {
            ListPane(
                items = listOf(
                    itemRow("ITEM_1", "Attention is all you need"),
                    itemRow("ITEM_2", "Deep residual learning")
                ),
                continueReading = validContinueReadingState(),
                onContinueReading = { continueClicks++ },
                onDismissContinueReading = { dismissClicks++ }
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).performClick()
        composeRule.runOnIdle {
            assertEquals("tapping the card must reach onContinue once", 1, continueClicks)
            assertEquals("tapping the card must not dismiss it", 0, dismissClicks)
        }

        composeRule.onNodeWithTag(ContinueReadingCardTestTags.DISMISS)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.runOnIdle {
            assertEquals("the dismiss target must reach onDismiss once", 1, dismissClicks)
            assertEquals(1, continueClicks)
        }
        composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).assertIsDisplayed()
    }

    @Test
    fun clickingContinueReadingWithoutAnOpenablePdfSelectsTheItemInTheDetailPane() {
        val db = AppDatabase.createInMemory(app)
        val prefs = AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        )
        val item = ItemEntity(
            key = ITEM_KEY,
            itemType = "journalArticle",
            title = "Paper"
        )
        val attachment = AttachmentEntity(
            key = ATT_KEY,
            parentItemKey = ITEM_KEY,
            filename = "paper.pdf",
            contentType = "application/pdf",
            totalPages = 10,
            lastReadPage = 3
        )
        prefs.writeContinueReadingSession(
            ContinueReadingSession(
                itemKey = ITEM_KEY,
                attachmentKey = ATT_KEY,
                title = "Paper",
                pageIndex = 3,
                totalPages = 10,
                edition = ContinueReadingEdition.ORIGINAL,
                updatedAtEpochMillis = 1_700_000_000_000L
            )
        )
        val viewModel = try {
            runBlocking {
                db.libraryDao().upsertItems(listOf(item))
                db.libraryDao().upsertAttachments(listOf(attachment))
            }
            MainViewModel(
                Dependencies(app = app, database = db, prefs = prefs, strings = strings),
                app
            )
        } catch (t: Throwable) {
            db.close()
            throw t
        }
        try {
            renderExpandedMainScreen(viewModel)
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                isDisplayed(ContinueReadingCardTestTags.CARD)
            }
            composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                viewModel.selectedItemKey.value == ITEM_KEY && isDisplayed("detail_top_bar")
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("detail_top_bar").assertIsDisplayed()
            composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).assertIsDisplayed()
            assertNull(
                "a PDF without any usable source must not open the reader",
                viewModel.openPdfState.value
            )
        } finally {
            viewModel.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun continueReadingCardHidesWhenTheSelectedItemDisappearsFromTheLibrary() {
        val db = AppDatabase.createInMemory(app)
        val prefs = AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        )
        val item = ItemEntity(
            key = ITEM_KEY,
            itemType = "journalArticle",
            title = "Paper"
        )
        val attachment = AttachmentEntity(
            key = ATT_KEY,
            parentItemKey = ITEM_KEY,
            filename = "paper.pdf",
            contentType = "application/pdf",
            totalPages = 10,
            lastReadPage = 3
        )
        prefs.writeContinueReadingSession(
            ContinueReadingSession(
                itemKey = ITEM_KEY,
                attachmentKey = ATT_KEY,
                title = "Paper",
                pageIndex = 3,
                totalPages = 10,
                edition = ContinueReadingEdition.ORIGINAL,
                updatedAtEpochMillis = 1_700_000_000_000L
            )
        )
        val viewModel = try {
            runBlocking {
                db.libraryDao().upsertItems(listOf(item))
                db.libraryDao().upsertAttachments(listOf(attachment))
            }
            MainViewModel(
                Dependencies(app = app, database = db, prefs = prefs, strings = strings),
                app
            )
        } catch (t: Throwable) {
            db.close()
            throw t
        }
        try {
            renderExpandedMainScreen(viewModel)
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                isDisplayed(ContinueReadingCardTestTags.CARD)
            }

            runBlocking {
                db.libraryDao().upsertItems(listOf(item.copy(isTrashed = true)))
            }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                viewModel.continueReadingSession.value == null &&
                    prefs.readContinueReadingSession() == null
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).assertDoesNotExist()
        } finally {
            viewModel.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun openingAPdfTurningAPageAndDismissingDriveTheContinueReadingRecordThroughMainScreen() {
        val db = AppDatabase.createInMemory(app)
        val prefs = AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        ).apply {
            oneDriveRefreshToken = "refresh-token-of-the-test"
        }
        val pdfFile = File(app.cacheDir, "continue-reading-${System.nanoTime()}.pdf").apply {
            writeBytes(multiPagePdf(3))
        }
        val item = ItemEntity(
            key = ITEM_KEY,
            itemType = "journalArticle",
            title = "Continue reading"
        )
        val attachment = AttachmentEntity(
            key = ATT_KEY,
            parentItemKey = ITEM_KEY,
            filename = "Paper.pdf",
            contentType = "application/pdf",
            lastReadPage = 0,
            totalPages = 3
        )
        val attachmentB = AttachmentEntity(
            key = ATT_SWITCH_KEY,
            parentItemKey = ITEM_KEY,
            filename = "Paper_zh-CN_mono.pdf",
            contentType = "application/pdf",
            totalPages = 3
        )
        val files = FakePdfFileService(
            mapOf(
                ATT_KEY to Result.success(pdfFile),
                ATT_SWITCH_KEY to Result.success(pdfFile)
            )
        )
        val viewModel = try {
            runBlocking {
                db.libraryDao().upsertItems(listOf(item))
                db.libraryDao().upsertAttachments(listOf(attachment, attachmentB))
            }
            MainViewModel(
                ReaderDependencies(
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
            renderExpandedMainScreen(viewModel)

            composeRule.runOnIdle {
                viewModel.selectItem(ITEM_KEY)
                viewModel.openAttachmentInReader(item, attachment, listOf(attachment))
            }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                val stored = prefs.readContinueReadingSession()
                val live = viewModel.continueReadingSession.value
                stored != null && live != null &&
                    stored.itemKey == ITEM_KEY &&
                    stored.attachmentKey == ATT_KEY &&
                    stored.pageIndex == 0 &&
                    stored.totalPages == 3 &&
                    live.itemKey == ITEM_KEY &&
                    live.attachmentKey == ATT_KEY &&
                    live.pageIndex == 0 &&
                    live.totalPages == 3
            }

            composeRule.runOnIdle { viewModel.switchPdfAttachmentInReader(attachmentB, 0) }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                val stored = prefs.readContinueReadingSession()
                val live = viewModel.continueReadingSession.value
                stored != null && live != null &&
                    stored.attachmentKey == ATT_SWITCH_KEY &&
                    stored.edition == ContinueReadingEdition.SINGLE_COLUMN &&
                    live.attachmentKey == ATT_SWITCH_KEY &&
                    live.edition == ContinueReadingEdition.SINGLE_COLUMN
            }

            composeRule.runOnIdle { viewModel.switchPdfAttachmentInReader(attachment, 0) }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                val stored = prefs.readContinueReadingSession()
                val live = viewModel.continueReadingSession.value
                stored != null && live != null &&
                    stored.attachmentKey == ATT_KEY &&
                    stored.edition == ContinueReadingEdition.ORIGINAL &&
                    live.attachmentKey == ATT_KEY &&
                    live.edition == ContinueReadingEdition.ORIGINAL
            }

            composeRule.runOnIdle {
                viewModel.onPdfPageChanged(ATT_KEY, pageIndex = 1, totalPages = 3)
            }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.readContinueReadingSession()?.pageIndex == 1 &&
                    viewModel.continueReadingSession.value?.pageIndex == 1
            }

            composeRule.runOnIdle { viewModel.closePdfReader() }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                viewModel.openPdfState.value == null &&
                    isDisplayed(ContinueReadingCardTestTags.CARD)
            }
            composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                val session = viewModel.openPdfState.value?.session
                session?.activeAttachment?.key == ATT_KEY && session.initialPage == 1
            }

            composeRule.runOnIdle { viewModel.closePdfReader() }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                viewModel.openPdfState.value == null &&
                    isDisplayed(ContinueReadingCardTestTags.CARD)
            }
            composeRule.onNodeWithTag(ContinueReadingCardTestTags.DISMISS).performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                val storedDismissal = prefs.readContinueReadingDismissal()
                storedDismissal != null &&
                    viewModel.continueReadingDismissal.value?.itemKey == ITEM_KEY &&
                    !exists(ContinueReadingCardTestTags.CARD)
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag(ContinueReadingCardTestTags.CARD).assertDoesNotExist()
            assertEquals(
                "dismissing the card must keep the stored reading record",
                1,
                prefs.readContinueReadingSession()?.pageIndex
            )
        } finally {
            viewModel.viewModelScope.cancel()
            db.close()
            pdfFile.delete()
        }
    }

    private companion object {
        const val ITEM_KEY = "READ_ITEM"
        const val ATT_KEY = "READ_ATT"
        const val ATT_SWITCH_KEY = "READ_ATT_TRANS"
    }
}

/** The production list pane with inert host callbacks; each test varies only its continue card. */
@Composable
private fun ListPane(
    items: List<ItemListRow>,
    continueReading: ContinueReadingUiState? = null,
    selectionMode: Boolean = false,
    selectedItemKeys: Set<String> = emptySet(),
    onContinueReading: () -> Unit = {},
    onDismissContinueReading: () -> Unit = {}
) {
    ZoteroStudyTheme(darkTheme = false) {
        ItemListPane(
            activeFilter = NavigationFilter.AllItems,
            searchQuery = "",
            sortOrder = ItemSortOrder.DATE_ADDED_DESC,
            items = items,
            notes = emptyList(),
            selectedItemKey = null,
            manualTagsByItem = emptyMap(),
            noteCountsByItem = emptyMap(),
            syncProgress = SyncProgress(),
            prefetchState = null,
            hasZoteroConfigured = true,
            showDrawerMenuButton = false,
            showExpandSidebarButton = false,
            showSelectionIndicator = false,
            onOpenDrawerOrSidebar = {},
            onSearchQueryChange = {},
            onSortOrderChange = {},
            onSyncClick = {},
            onRetrySync = {},
            onCancelSync = {},
            onAbandonSync = null,
            onOpenSettings = {},
            onClearFilterToAll = {},
            onSearchWholeLibrary = {},
            onItemClick = {},
            onNoteClick = {},
            onCancelPrefetch = {},
            appliedSearchQuery = "",
            searchMatchedAuthors = emptyMap(),
            contentLoaded = true,
            syncState = null,
            syncStateLoaded = true,
            isOneDriveReady = false,
            selectionMode = selectionMode,
            selectedItemKeys = selectedItemKeys,
            onToggleItemSelection = {},
            onExitSelectionMode = {},
            onToggleSelectAllVisible = {},
            onDownloadSelected = {},
            continueReading = continueReading,
            onContinueReading = onContinueReading,
            onDismissContinueReading = onDismissContinueReading
        )
    }
}
