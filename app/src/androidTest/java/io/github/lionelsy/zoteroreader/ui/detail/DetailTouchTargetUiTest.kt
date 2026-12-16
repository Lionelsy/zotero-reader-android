package io.github.lionelsy.zoteroreader.ui.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentWithAnnotations
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitReason
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.ui.DetailLookup
import io.github.lionelsy.zoteroreader.ui.ItemDetailsState
import io.github.lionelsy.zoteroreader.ui.PdfSwitchDownloadOverlay
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented check for the touch targets of the detail pane's actions, which were 44dp before.
 *
 * Renders the pane for one item with a PDF attachment and measures the merged nodes of the two
 * actions that are present as soon as the pane is: the back button in the top bar and the menu of
 * the attachment card. A second case renders the pane shown when the lookup ended without an
 * item; it carries a back button of its own.
 */
@RunWith(AndroidJUnit4::class)
class DetailTouchTargetUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    @Test
    fun theBackActionOfTheUnavailablePaneClearsTheMinimumTouchTarget() {
        val lookup = mutableStateOf<DetailLookup<*, *>>(DetailLookup.Loading("ITEM_1"))
        var retryClicks = 0
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                ItemDetailPane(
                    itemDetails = null,
                    downloadStates = emptyMap(),
                    downloadWaitNotices = emptyMap(),
                    showAutoTags = false,
                    showBackButton = true,
                    onBack = {},
                    onToggleReadStatus = {},
                    onSelectCollection = {},
                    onSelectTag = {},
                    onOpenUrl = {},
                    onOpenAttachmentInReader = { _, _, _ -> },
                    onOpenAttachmentExternal = { _, _ -> },
                    onRedownloadAttachment = {},
                    onRemoveAttachmentCache = {},
                    onCancelDownload = {},
                    onOpenNoteFullScreen = { _, _ -> },
                    onLoadNoteContent = { null },
                    selectedItemKey = "ITEM_1",
                    detailLookup = lookup.value,
                    onRetryDetails = { retryClicks++ }
                )
            }
        }

        val loadingTitle = app.getString(R.string.reader_item_detail_loading_title)
        val loadingSubtitle = app.getString(R.string.reader_item_detail_loading_subtitle)
        val missingTitle = app.getString(R.string.reader_item_detail_missing_title)
        val missingSubtitle = app.getString(R.string.reader_item_detail_missing_subtitle)
        val failedTitle = app.getString(R.string.reader_item_detail_failed_title)
        val failedSubtitle = app.getString(R.string.reader_item_detail_failed_subtitle)
        val retryLabel = app.getString(R.string.reader_item_detail_retry)
        val backDescription = app.getString(R.string.reader_item_detail_back_to_list)

        // LOADING: the targeted loading pane stays until the lookup ends for this key.
        composeRule.onNodeWithText(loadingTitle).assertIsDisplayed()
        composeRule.onNodeWithText(loadingSubtitle).assertIsDisplayed()
        composeRule.onNodeWithText(missingTitle).assertDoesNotExist()
        composeRule.onNodeWithText(failedTitle).assertDoesNotExist()
        composeRule.onNodeWithText(retryLabel).assertDoesNotExist()

        // MISSING: terminal explanation without a retry action; the back action keeps 48dp.
        composeRule.runOnIdle { lookup.value = DetailLookup.Missing("ITEM_1") }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(missingTitle).assertIsDisplayed()
        composeRule.onNodeWithText(missingSubtitle).assertIsDisplayed()
        composeRule.onNodeWithText(loadingTitle).assertDoesNotExist()
        composeRule.onNodeWithText(failedTitle).assertDoesNotExist()
        composeRule.onNodeWithText(retryLabel).assertDoesNotExist()
        composeRule
            .onNodeWithContentDescription(backDescription)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        // FAILED: terminal explanation with a retry action that reaches the host callback.
        composeRule.runOnIdle { lookup.value = DetailLookup.Failed("ITEM_1") }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(failedTitle).assertIsDisplayed()
        composeRule.onNodeWithText(failedSubtitle).assertIsDisplayed()
        composeRule.onNodeWithText(loadingTitle).assertDoesNotExist()
        composeRule.onNodeWithText(missingTitle).assertDoesNotExist()
        composeRule.onNodeWithText(retryLabel).performClick()
        composeRule.runOnIdle {
            assertEquals("retry must invoke the host callback once", 1, retryClicks)
        }
        composeRule
            .onNodeWithContentDescription(backDescription)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun theBackAndAttachmentMenuActionsClearTheMinimumTouchTarget() {
        fun waitNotice(
            key: String,
            reason: DownloadWaitReason,
            remainingMillis: Long
        ) = DownloadWaitNotice(
            attachmentKey = key,
            reason = reason,
            attempt = 1,
            totalMillis = remainingMillis,
            remainingMillis = remainingMillis
        )

        fun waitLabel(reasonRes: Int, seconds: Int): String = app.resources.getQuantityString(
            R.plurals.data_onedrive_file_wait_label,
            seconds,
            app.getString(reasonRes),
            seconds.toString()
        )

        val core = ItemCoreDetails(
            item = ItemEntity(
                key = "ITEM_1",
                itemType = "journalArticle",
                title = "Attention is all you need"
            ),
            attachments = listOf(
                AttachmentWithAnnotations(
                    attachment = AttachmentEntity(
                        key = "ATT_1",
                        parentItemKey = "ITEM_1",
                        title = "Paper",
                        filename = "paper.pdf",
                        contentType = "application/pdf"
                    ),
                    annotations = emptyList()
                )
            ),
            tags = emptyList(),
            collections = emptyList()
        )
        val downloadStates = mutableStateOf<Map<String, DownloadState>>(
            mapOf("ATT_1" to DownloadState.Downloading("ATT_1", 0L, -1L))
        )
        val waitNotices = mutableStateOf<Map<String, DownloadWaitNotice>>(
            mapOf(
                "ATT_1" to waitNotice("ATT_1", DownloadWaitReason.THROTTLED, 3_000L),
                "ATT_2" to waitNotice("ATT_2", DownloadWaitReason.TRANSIENT, 2_000L)
            )
        )
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                Box(modifier = Modifier.fillMaxSize()) {
                    ItemDetailPane(
                        itemDetails = ItemDetailsState(core = core, noteSummaries = emptyList()),
                        downloadStates = downloadStates.value,
                        downloadWaitNotices = waitNotices.value,
                        showAutoTags = false,
                        showBackButton = true,
                        onBack = {},
                        onToggleReadStatus = {},
                        onSelectCollection = {},
                        onSelectTag = {},
                        onOpenUrl = {},
                        onOpenAttachmentInReader = { _, _, _ -> },
                        onOpenAttachmentExternal = { _, _ -> },
                        onRedownloadAttachment = {},
                        onRemoveAttachmentCache = {},
                        onCancelDownload = {},
                        onOpenNoteFullScreen = { _, _ -> },
                        onLoadNoteContent = { null },
                        modifier = Modifier.fillMaxSize(),
                        selectedItemKey = "ITEM_1",
                        detailLookup = DetailLookup.Ready("ITEM_1", core, emptyList<NoteSummaryRow>())
                    )
                    PdfSwitchDownloadOverlay(
                        targetLabel = "PDF 2",
                        targetAttachmentKey = "ATT_2",
                        downloadState = DownloadState.Downloading("ATT_2", 0L, -1L),
                        downloadWaitNotices = waitNotices.value,
                        fromLocalFolder = false,
                        onCancel = {},
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                }
            }
        }

        val described = listOf(
            R.string.reader_item_detail_back_to_list,
            R.string.reader_item_detail_attachment_more_actions
        ).map(app::getString)
        for (description in described) {
            val nodes = composeRule.onAllNodesWithContentDescription(description)
            val count = nodes.fetchSemanticsNodes().size
            assertTrue("no action described as \"$description\" was composed", count > 0)
            repeat(count) { index ->
                nodes[index]
                    .assertWidthIsAtLeast(48.dp)
                    .assertHeightIsAtLeast(48.dp)
            }
        }

        // The detail row shows the wait reason and countdown from the wait-notice map.
        val detailWait = waitLabel(R.string.data_onedrive_file_wait_reason_throttled, 3)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(detailWait))
        composeRule.onNodeWithText(detailWait).assertIsDisplayed()

        // The reader's switch overlay resolves its own attachment key from the same map.
        val overlayWait = waitLabel(R.string.data_onedrive_file_wait_reason_transient, 2)
        composeRule.onNodeWithText(overlayWait).assertIsDisplayed()

        // A new notice emission counts down without leaving the old label behind.
        composeRule.runOnIdle {
            waitNotices.value = waitNotices.value + (
                "ATT_1" to waitNotice("ATT_1", DownloadWaitReason.THROTTLED, 1_000L)
            )
        }
        composeRule.waitForIdle()
        val countedDown = waitLabel(R.string.data_onedrive_file_wait_reason_throttled, 1)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(countedDown))
        composeRule.onNodeWithText(countedDown).assertIsDisplayed()
        composeRule.onNodeWithText(detailWait).assertDoesNotExist()
    }
}
