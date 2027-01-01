package io.github.lionelsy.zoteroreader.ui.transfer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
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
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationAttachmentTarget
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchExecutionRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchOptionSummary
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchPlan
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchPrefetchService
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchReport
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationItemProgress
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferPriority
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import io.github.lionelsy.zoteroreader.ui.DockedBottomBarsHost
import io.github.lionelsy.zoteroreader.ui.MainScreen
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.util.Locale
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Guards the docked transfer bars' full-width layout, MainScreen list inset, 48dp actions and
 * non-overlapping snackbar stacking.
 *
 * The first case drives the real [MainScreen] and [MainViewModel] so a docked card that keeps side
 * margins, floats over the last list row or is unwired from [DockedBottomBarsHost] fails the
 * bounds or dismissal assertions. The component cases render [DockedBottomBarsHost] directly, so
 * missing pill/button testTags, broken callbacks, a leftover cancel-all button or overlapping
 * bar slots fail too.
 */
@RunWith(AndroidJUnit4::class)
class DockedBottomBarUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class TranslationPlanningCache(
        private val plan: TranslationBatchPlan
    ) : PdfCacheService, TranslationBatchPrefetchService {
        override suspend fun getCacheStats(): CacheStats = CacheStats()
        override suspend fun evictIfNeeded(): Int = 0
        override suspend fun removeAttachmentCache(attachmentKey: String): Boolean = false
        override suspend fun clearAllCache(): Int = 0
        override suspend fun prefetchCollection(
            collectionKey: String,
            includeSubcollections: Boolean,
            onProgress: (completed: Int, total: Int) -> Unit
        ): Result<Int> = Result.success(0)

        override suspend fun planTranslationBatch(
            request: TranslationBatchRequest,
            localOnly: Boolean
        ): Result<TranslationBatchPlan> = Result.success(plan)

        override suspend fun prefetchTranslationBatch(
            request: TranslationBatchExecutionRequest,
            onProgress: (completed: Int, total: Int, itemKey: String) -> Unit,
            onItemState: (TranslationItemProgress) -> Unit
        ): Result<TranslationBatchReport> = Result.failure(UnsupportedOperationException())
    }

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val database: AppDatabase,
        override val prefs: AppPreferences,
        override val strings: ResourceAppStrings,
        override val pdfCache: PdfCacheService
    ) : AppDependencies by app

    private fun attachmentTarget(attachment: AttachmentEntity) = TranslationAttachmentTarget(
        itemKey = attachment.parentItemKey.orEmpty(),
        itemTitle = "Paper",
        attachment = attachment,
        evidence = TranslationEvidence.FILENAME_MARKER,
        format = TranslationFormat.MONO
    )

    private fun fullPlan(target: TranslationAttachmentTarget): TranslationBatchPlan =
        TranslationBatchPlan(
            selectedPaperCount = 1,
            papersWithTranslation = 1,
            papersWithoutTranslation = 0,
            papersAmbiguous = 0,
            papersAlreadyOffline = 0,
            targetFileCount = 1,
            filesToDownload = 1,
            alreadyOfflineFiles = 0,
            estimatedDownloadBytes = 100L,
            currentCacheBytes = 0L,
            cacheLimitBytes = 0L,
            availableCacheBytes = Long.MAX_VALUE,
            exceedsCacheLimit = false,
            downloadBudgetBytes = null,
            optionSummary = TranslationBatchOptionSummary(
                scope = TranslationDownloadScope.TRANSLATIONS_ONLY,
                formatPreference = TranslationFormatPreference.MONO_FIRST,
                formatChoiceRelevant = true,
                maxFilesPerPaper = 2
            ),
            preview = emptyList(),
            targets = listOf(target),
            downloadTargets = listOf(target)
        )

    private fun confirmState(target: TranslationAttachmentTarget) =
        BatchDownloadConfirmState(
            requestId = 1L,
            sourceLabel = "1 selected",
            plan = fullPlan(target),
            scope = TranslationDownloadScope.TRANSLATIONS_ONLY,
            formatPreference = TranslationFormatPreference.MONO_FIRST,
            updating = false,
            errorMessage = null
        )

    private fun queueSnapshot() = TransferQueueSnapshot(
        items = listOf(
            TransferItemSnapshot(
                id = "t1",
                attachmentKey = "ATT_1",
                displayName = "ATT_1.pdf",
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.USER_BATCH,
                state = TransferItemState.RUNNING
            )
        ),
        batches = listOf(
            TransferBatchSnapshot(
                id = "b1",
                label = "Translation batch",
                kind = TransferKind.TRANSLATION_BATCH,
                state = TransferBatchState.RUNNING,
                completedCount = 0,
                failedCount = 0,
                skippedCount = 0,
                totalCount = 1
            )
        ),
        activeCount = 1,
        queuedCount = 0,
        failedCount = 0
    )

    private fun isDisplayed(tag: String): Boolean =
        runCatching { composeRule.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess

    private fun exists(tag: String): Boolean =
        composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun translationAttachment() = AttachmentEntity(
        key = "PLAN_ATTACHMENT",
        parentItemKey = "PLAN_ITEM",
        filename = "Paper_zh-CN_mono.pdf",
        contentType = "application/pdf"
    )

    @Test
    fun mainScreenDockedConfirmCardKeepsLastListRowAboveItAndDismissesThroughViewModel() {
        val db = AppDatabase.createInMemory(app)
        val strings = ResourceAppStrings(app.resources)
        val prefs = AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        ).apply {
            oneDriveRefreshToken = "refresh-token-of-the-test"
        }
        val items = (1..11).map { index ->
            val day = String.format(Locale.US, "%02d", index)
            ItemEntity(
                key = "ITEM_$day",
                itemType = "journalArticle",
                title = "Paper $index",
                dateAdded = "2026-01-$day 00:00:00",
                dateModified = "2026-01-$day 00:00:00"
            )
        } + ItemEntity(
            key = LAST_ITEM_KEY,
            itemType = "journalArticle",
            title = "Last paper",
            // The default list order is dateAdded DESC, so the oldest date makes this item the
            // last row: the test has to scroll the list to its end and the bounds assertion
            // actually guards the list's bottom content inset.
            dateAdded = "2025-12-01 00:00:00",
            dateModified = "2025-12-01 00:00:00"
        )
        val lastAttachment = AttachmentEntity(
            key = LAST_ATTACHMENT_KEY,
            parentItemKey = LAST_ITEM_KEY,
            filename = "last-paper.pdf",
            contentType = "application/pdf"
        )
        val target = attachmentTarget(lastAttachment)
        val plan = fullPlan(target).copy(
            selectedPaperCount = 1,
            downloadTargets = listOf(target)
        )
        val viewModel = try {
            runBlocking {
                db.libraryDao().upsertItems(items)
                db.libraryDao().upsertAttachments(listOf(lastAttachment))
            }
            MainViewModel(
                Dependencies(
                    app = app,
                    database = db,
                    prefs = prefs,
                    strings = strings,
                    pdfCache = TranslationPlanningCache(plan)
                ),
                app
            )
        } catch (t: Throwable) {
            db.close()
            throw t
        }
        try {
            composeRule.setContent {
                ZoteroStudyTheme(darkTheme = false) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(density = 1f, fontScale = 1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .requiredWidth(360.dp)
                                // The docked confirm card's measured height becomes the list's
                                // bottom content inset. English wraps both pill rows, and at a
                                // 640dp host the card ends up taller than the list viewport, so
                                // the inset would scroll the last row out of the viewport at the
                                // list's end. 900dp leaves the row visible above the card in both
                                // locales while a missing inset still fails the bounds assertion.
                                .requiredHeight(900.dp)
                        ) {
                            MainScreen(
                                viewModel = viewModel,
                                windowWidthSizeClass = WindowWidthSizeClass.Compact,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.waitUntil(timeoutMillis = 10_000L) { isDisplayed("item_list") }

            composeRule.runOnIdle {
                viewModel.enterSelectionMode(LAST_ITEM_KEY)
                viewModel.openTranslationBatchForSelection()
            }
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                viewModel.batchConfirmState.value != null && isDisplayed("batch_confirm_card")
            }
            composeRule.waitForIdle()

            val cardBounds =
                composeRule.onNodeWithTag("batch_confirm_card").getUnclippedBoundsInRoot()
            assertEquals(
                "the docked confirm card must start at the pane edge",
                0f,
                cardBounds.left.value,
                1f
            )
            assertEquals(
                "the docked confirm card must span the full width",
                360f,
                (cardBounds.right - cardBounds.left).value,
                1f
            )
            composeRule.onNodeWithTag("batch_confirm_start").assertIsEnabled()

            composeRule.onNodeWithTag("item_list")
                .performScrollToNode(hasTestTag("item_card_$LAST_ITEM_KEY"))
            composeRule.waitForIdle()
            // performScrollToNode stops as soon as the row is inside the LazyColumn's own
            // viewport, and that viewport extends underneath the docked card. Scroll the list to
            // its end so the bottom content inset (the measured docked-bars height) is what
            // holds the last row clear of the card, where a user reaches by scrolling down.
            val itemList = composeRule.onNodeWithTag("item_list").fetchSemanticsNode()
            val scrollBy = requireNotNull(itemList.config[SemanticsActions.ScrollBy].action) {
                "the item list must expose ScrollBy so the test can reach the end of the list"
            }
            composeRule.runOnIdle { scrollBy(0f, 100_000f) }
            composeRule.waitUntil(timeoutMillis = 5_000L) {
                val range = composeRule.onNodeWithTag("item_list").fetchSemanticsNode()
                    .config[SemanticsProperties.VerticalScrollAxisRange]
                // A lazy list reports maxValue == value only once it cannot scroll forward.
                range.value() >= range.maxValue() - 1f
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("item_card_$LAST_ITEM_KEY").assertIsDisplayed()
            val rowBounds = composeRule.onNodeWithTag("item_card_$LAST_ITEM_KEY")
                .getUnclippedBoundsInRoot()
            val confirmBounds = composeRule.onNodeWithTag("batch_confirm_card")
                .getUnclippedBoundsInRoot()
            assertTrue(
                "the last list row must stay above the docked confirm card " +
                    "(rowBottom=${rowBounds.bottom.value}, cardTop=${confirmBounds.top.value})",
                rowBounds.bottom.value <= confirmBounds.top.value + 1f
            )

            composeRule.onNodeWithTag("batch_confirm_cancel").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                viewModel.batchConfirmState.value == null && !exists("batch_confirm_card")
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("batch_confirm_card").assertDoesNotExist()
        } finally {
            viewModel.viewModelScope.cancel()
            db.close()
        }
    }

    @Test
    fun confirmCardPoliciesAndActionsRespondWith48DpTargetsAndNeutralScopePills() {
        val state = confirmState(attachmentTarget(translationAttachment()))
        var selectedScope: TranslationDownloadScope? = null
        var selectedFormat: TranslationFormatPreference? = null
        var confirmClicks = 0
        var dismissClicks = 0
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 1f, fontScale = 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(360.dp)
                            .requiredHeight(900.dp)
                    ) {
                        DockedBottomBarsHost(
                            queue = TransferQueueSnapshot(),
                            confirmState = state,
                            snackbarHostState = remember { SnackbarHostState() },
                            onOpenQueue = {},
                            onSelectScope = { selectedScope = it },
                            onSelectFormatPreference = { selectedFormat = it },
                            onDismissConfirm = { dismissClicks++ },
                            onConfirm = { confirmClicks++ },
                            onBarsHeightChanged = {},
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("batch_confirm_card").assertIsDisplayed()
        val pillTags = listOf(
            "batch_confirm_scope_translations_only",
            "batch_confirm_scope_fallback_original",
            "batch_confirm_scope_all_pdfs",
            "batch_confirm_format_mono_first",
            "batch_confirm_format_dual_first",
            "batch_confirm_format_both"
        )
        for (tag in pillTags) {
            composeRule.onNodeWithTag(tag)
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                .assertHeightIsAtLeast(48.dp)
        }
        composeRule.onNodeWithTag("batch_confirm_scope_translations_only").assertIsSelected()
        composeRule.onNodeWithTag("batch_confirm_scope_fallback_original").assertIsNotSelected()
        composeRule.onNodeWithTag("batch_confirm_scope_all_pdfs").assertIsNotSelected()
        composeRule.onNodeWithTag("batch_confirm_format_mono_first").assertIsSelected()
        composeRule.onNodeWithTag("batch_confirm_format_dual_first").assertIsNotSelected()
        composeRule.onNodeWithTag("batch_confirm_format_both").assertIsNotSelected()

        composeRule.onNodeWithTag("batch_confirm_scope_fallback_original").performClick()
        composeRule.onNodeWithTag("batch_confirm_format_dual_first").performClick()
        composeRule.runOnIdle {
            assertEquals(TranslationDownloadScope.FALLBACK_TO_ORIGINAL, selectedScope)
            assertEquals(TranslationFormatPreference.DUAL_FIRST, selectedFormat)
        }

        for (tag in listOf("batch_confirm_start", "batch_confirm_cancel")) {
            composeRule.onNodeWithTag(tag)
                .assertIsDisplayed()
                .assertIsEnabled()
                .assertHeightIsAtLeast(48.dp)
        }
        composeRule.onNodeWithTag("batch_confirm_start").performClick()
        composeRule.onNodeWithTag("batch_confirm_cancel").performClick()
        composeRule.runOnIdle {
            assertEquals("the start button must reach onConfirm once", 1, confirmClicks)
            assertEquals("the cancel button must reach onDismiss once", 1, dismissClicks)
        }
    }

    @Test
    fun queueBarAndSnackbarStackBelowConfirmWithoutOverlapOnTheTestClock() {
        val confirm = confirmState(attachmentTarget(translationAttachment()))
        val queue = queueSnapshot()
        val queueState = mutableStateOf(TransferQueueSnapshot())
        val confirmStateHolder = mutableStateOf<BatchDownloadConfirmState?>(null)
        val showSnackbar = mutableStateOf(false)
        val snackbarHostState = SnackbarHostState()
        var openQueueClicks = 0
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 1f, fontScale = 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(360.dp)
                            .requiredHeight(640.dp)
                    ) {
                        LaunchedEffect(showSnackbar.value) {
                            if (showSnackbar.value) {
                                snackbarHostState.showSnackbar(
                                    message = "Queued transfer",
                                    duration = SnackbarDuration.Indefinite
                                )
                            }
                        }
                        DockedBottomBarsHost(
                            queue = queueState.value,
                            confirmState = confirmStateHolder.value,
                            snackbarHostState = snackbarHostState,
                            onOpenQueue = { openQueueClicks++ },
                            onSelectScope = {},
                            onSelectFormatPreference = {},
                            onDismissConfirm = {},
                            onConfirm = {},
                            onBarsHeightChanged = {},
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("transfer_queue_bar").assertDoesNotExist()
        composeRule.onNodeWithTag("batch_confirm_card").assertDoesNotExist()

        composeRule.runOnIdle {
            queueState.value = queue
            confirmStateHolder.value = confirm
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("transfer_queue_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("batch_confirm_card").assertIsDisplayed()
        val queueBounds =
            composeRule.onNodeWithTag("transfer_queue_bar").getUnclippedBoundsInRoot()
        val confirmBounds =
            composeRule.onNodeWithTag("batch_confirm_card").getUnclippedBoundsInRoot()
        assertEquals(
            "the docked queue bar must start at the pane edge",
            0f,
            queueBounds.left.value,
            1f
        )
        assertEquals(
            "the docked queue bar must span the full width",
            360f,
            (queueBounds.right - queueBounds.left).value,
            1f
        )
        assertTrue(
            "the confirm card must stack below the queue bar " +
                "(queueBottom=${queueBounds.bottom.value}, confirmTop=${confirmBounds.top.value})",
            confirmBounds.top.value >= queueBounds.bottom.value - 1f
        )

        val barClickables = composeRule.onAllNodes(
            hasClickAction() and hasAnyAncestor(hasTestTag("transfer_queue_bar"))
        )
        assertEquals(
            "the queue bar must expose only its summary click, never a cancel-all button",
            1,
            barClickables.fetchSemanticsNodes().size
        )
        barClickables[0].performClick()
        composeRule.runOnIdle {
            assertEquals("tapping the bar summary must open the queue", 1, openQueueClicks)
        }

        try {
            composeRule.mainClock.autoAdvance = false
            composeRule.runOnUiThread { showSnackbar.value = true }
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.mainClock.advanceTimeBy(1_000L)
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("docked_snackbar").assertIsDisplayed()
            val snackBounds =
                composeRule.onNodeWithTag("docked_snackbar").getUnclippedBoundsInRoot()
            val confirmBoundsAfter = composeRule.onNodeWithTag("batch_confirm_card")
                .getUnclippedBoundsInRoot()
            val queueBoundsAfter = composeRule.onNodeWithTag("transfer_queue_bar")
                .getUnclippedBoundsInRoot()
            assertTrue(
                "the snackbar must stack below the confirm card " +
                    "(confirmBottom=${confirmBoundsAfter.bottom.value}, " +
                    "snackTop=${snackBounds.top.value})",
                snackBounds.top.value >= confirmBoundsAfter.bottom.value - 1f
            )
            assertTrue(
                "the confirm card must stay below the queue bar with the snackbar shown " +
                    "(queueBottom=${queueBoundsAfter.bottom.value}, " +
                    "confirmTop=${confirmBoundsAfter.top.value})",
                confirmBoundsAfter.top.value >= queueBoundsAfter.bottom.value - 1f
            )
            composeRule.onNodeWithTag("transfer_queue_bar").assertIsDisplayed()
            composeRule.onNodeWithTag("batch_confirm_card").assertIsDisplayed()
        } finally {
            composeRule.mainClock.autoAdvance = true
            composeRule.waitForIdle()
        }
    }

    private companion object {
        const val LAST_ITEM_KEY = "ITEM_LAST"
        const val LAST_ATTACHMENT_KEY = "ITEM_LAST_ATT"
    }
}
