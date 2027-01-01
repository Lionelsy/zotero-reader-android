package io.github.lionelsy.zoteroreader.ui.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationAttachmentTarget
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchOptionSummary
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchPlan
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferPriority
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockedBottomBarPolicyTest {

    private val targetAttachment = AttachmentEntity(
        key = "TRAN0001",
        parentItemKey = "ITEM0001",
        filename = "Paper_zh-CN_mono.pdf",
        contentType = "application/pdf"
    )
    private val target = TranslationAttachmentTarget(
        itemKey = "ITEM0001",
        itemTitle = "Paper",
        attachment = targetAttachment,
        evidence = TranslationEvidence.FILENAME_MARKER,
        format = TranslationFormat.MONO
    )
    private val fullPlan = TranslationBatchPlan(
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
    private val confirmState = BatchDownloadConfirmState(
        requestId = 1L,
        sourceLabel = "1 selected",
        plan = fullPlan,
        scope = TranslationDownloadScope.TRANSLATIONS_ONLY,
        formatPreference = TranslationFormatPreference.MONO_FIRST,
        updating = false,
        errorMessage = null
    )
    private val runningItem = TransferItemSnapshot(
        id = "t1",
        attachmentKey = "ATT_1",
        displayName = "ATT_1.pdf",
        kind = TransferKind.TRANSLATION_BATCH,
        priority = TransferPriority.USER_BATCH,
        state = TransferItemState.RUNNING
    )
    private val queueSnapshot = TransferQueueSnapshot(
        items = listOf(runningItem),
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

    @Test
    fun queueBarVisibilityFollowsTheSnapshotEntryRule() {
        assertFalse(DockedBottomBarPolicy.queueBarVisible(TransferQueueSnapshot()))
        assertTrue(
            DockedBottomBarPolicy.queueBarVisible(
                TransferQueueSnapshot(
                    items = listOf(runningItem.copy(state = TransferItemState.FAILED)),
                    failedCount = 1
                )
            )
        )
        assertTrue(DockedBottomBarPolicy.queueBarVisible(TransferQueueSnapshot(failedCount = 1)))
        assertTrue(DockedBottomBarPolicy.queueBarVisible(queueSnapshot))
    }

    @Test
    fun confirmCardShowsOnlyWithAState() {
        assertFalse(DockedBottomBarPolicy.confirmCardVisible(null))
        assertTrue(DockedBottomBarPolicy.confirmCardVisible(confirmState))
    }

    @Test
    fun visibleBarsStackQueueAboveConfirmAboveSnackbar() {
        assertEquals(
            listOf(
                DockedBarSlot.QUEUE_BAR,
                DockedBarSlot.CONFIRM_CARD,
                DockedBarSlot.SNACKBAR
            ),
            DockedBottomBarPolicy.orderedSlots(
                queueVisible = true,
                confirmVisible = true,
                snackbarVisible = true
            )
        )
        val cases = listOf(
            Triple(false, false, false) to emptyList<DockedBarSlot>(),
            Triple(true, false, false) to listOf(DockedBarSlot.QUEUE_BAR),
            Triple(false, true, false) to listOf(DockedBarSlot.CONFIRM_CARD),
            Triple(false, false, true) to listOf(DockedBarSlot.SNACKBAR),
            Triple(true, true, false) to listOf(DockedBarSlot.QUEUE_BAR, DockedBarSlot.CONFIRM_CARD),
            Triple(true, false, true) to listOf(DockedBarSlot.QUEUE_BAR, DockedBarSlot.SNACKBAR),
            Triple(false, true, true) to listOf(DockedBarSlot.CONFIRM_CARD, DockedBarSlot.SNACKBAR),
            Triple(true, true, true) to listOf(
                DockedBarSlot.QUEUE_BAR,
                DockedBarSlot.CONFIRM_CARD,
                DockedBarSlot.SNACKBAR
            )
        )
        cases.forEach { (flags, expected) ->
            val (queueVisible, confirmVisible, snackbarVisible) = flags
            assertEquals(
                expected,
                DockedBottomBarPolicy.orderedSlots(
                    queueVisible = queueVisible,
                    confirmVisible = confirmVisible,
                    snackbarVisible = snackbarVisible
                )
            )
        }
    }

    @Test
    fun listBottomInsetIsTheMeasuredBarHeightAndZeroWithoutBars() {
        assertEquals(0f, DockedBottomBarPolicy.listBottomInsetDp(0, 2.5f), 0f)
        assertEquals(0f, DockedBottomBarPolicy.listBottomInsetDp(-24, 2.5f), 0f)
        assertEquals(0f, DockedBottomBarPolicy.listBottomInsetDp(120, 0f), 0f)
        assertEquals(0f, DockedBottomBarPolicy.listBottomInsetDp(120, -1f), 0f)
        assertEquals(100f, DockedBottomBarPolicy.listBottomInsetDp(300, 3f), 0f)
        assertEquals(80f, DockedBottomBarPolicy.listBottomInsetDp(120, 1.5f), 0f)
    }

    @Test
    fun dockedBarConstantsKeepFullWidthDividerAndNoFloatingShadow() {
        assertEquals(0f, DockedBottomBarPolicy.SIDE_MARGIN_DP, 0f)
        assertEquals(0f, DockedBottomBarPolicy.SHADOW_ELEVATION_DP, 0f)
        assertEquals(1f, DockedBottomBarPolicy.TOP_DIVIDER_DP, 0f)
        assertEquals(3, DockedBarSlot.entries.size)
        assertEquals(
            listOf("QUEUE_BAR", "CONFIRM_CARD", "SNACKBAR"),
            DockedBarSlot.entries.map { it.name }
        )
    }

    @Test
    fun transferStackUsesTheListViewportNotTheWindowHeight() {
        with(DockedBottomBarPolicy) {
            // 640dp and 900dp devices after measured headers and insets, at two densities.
            assertEquals(368f, stackMaxHeightDp(1320, 3f))
            assertEquals(628f, stackMaxHeightDp(1400, 2f))
            assertEquals(120f, stackMaxHeightDp(360, 2f))
            assertEquals(64f, stackMaxHeightDp(192, 2f))
            assertEquals(48f, stackMaxHeightDp(120, 2f))
        }
    }

    @Test
    fun firstLayoutKeepsNaturalHeightAndOnlyMeasuredDockContributesAnInset() {
        with(DockedBottomBarPolicy) {
            assertEquals(null, stackMaxHeightDp(0, 2f))
            assertEquals(null, stackMaxHeightDp(900, 0f))
            assertEquals(null, stackMaxHeightDp(900, Float.NaN))
            assertEquals(220f, listBottomInsetDp(550, 2.5f), 0.001f)
        }
    }
}
