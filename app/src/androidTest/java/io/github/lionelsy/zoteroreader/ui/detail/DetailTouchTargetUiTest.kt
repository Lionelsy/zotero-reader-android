package io.github.lionelsy.zoteroreader.ui.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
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
        var cancelDownloadKey: String? = null
        var externalAttachment: AttachmentEntity? = null
        var externalChooser: Boolean? = null
        var overlayCancelClicks = 0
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
                        onOpenAttachmentExternal = { attachment, useChooser ->
                            externalAttachment = attachment
                            externalChooser = useChooser
                        },
                        onRedownloadAttachment = {},
                        onRemoveAttachmentCache = {},
                        onCancelDownload = { key -> cancelDownloadKey = key },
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
                        onCancel = { overlayCancelClicks++ },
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

        // The reader's switch overlay resolves its own attachment key from the same map and
        // announces its status through a polite live region; its cancel keeps 48dp and a button role.
        val overlayWait = waitLabel(R.string.data_onedrive_file_wait_reason_transient, 2)
        composeRule.onNodeWithText(overlayWait)
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.LiveRegion,
                    LiveRegionMode.Polite
                )
            )
        val overlayCancelDescription = app.getString(R.string.viewmodel_pdf_switch_cancel)
        composeRule
            .onNodeWithContentDescription(overlayCancelDescription)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        composeRule.runOnIdle {
            assertEquals("cancelling the switch overlay must reach its callback", 1, overlayCancelClicks)
        }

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

        // The inline download cancel keeps 48dp, announces itself and reaches the callback.
        val cancelDownloadDescription = app.getString(R.string.reader_item_detail_cancel_download)
        composeRule
            .onNode(hasScrollToNodeAction())
            .performScrollToNode(hasContentDescription(cancelDownloadDescription))
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(cancelDownloadDescription)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        composeRule.runOnIdle {
            assertEquals("the download cancel must report its attachment", "ATT_1", cancelDownloadKey)
        }

        // The attachment overflow menu's external-reader entry reaches its callback.
        val moreActions = app.getString(R.string.reader_item_detail_attachment_more_actions)
        composeRule
            .onNode(hasScrollToNodeAction())
            .performScrollToNode(hasContentDescription(moreActions))
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(moreActions).performClick()
        composeRule.waitForIdle()
        val openExternal = app.getString(R.string.reader_item_detail_open_external)
        val externalItem = hasText(openExternal) and hasAnyAncestor(isPopup())
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(externalItem).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(externalItem).performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals("ATT_1", externalAttachment?.key)
            assertEquals(false, externalChooser)
        }
    }

    @Test
    fun detailCancelNoteJumpPickerAndTargetsExposeSemantics() {
        val downloading = AttachmentEntity(
            key = "ATT_DL",
            parentItemKey = "ITEM_1",
            title = "Downloading",
            filename = "a-download.pdf",
            contentType = "application/pdf"
        )
        val ready = AttachmentEntity(
            key = "ATT_READY",
            parentItemKey = "ITEM_1",
            title = "Ready",
            filename = "b-ready.pdf",
            contentType = "application/pdf",
            lastReadPage = 1,
            totalPages = 10
        )
        val core = ItemCoreDetails(
            item = ItemEntity(
                key = "ITEM_1",
                itemType = "journalArticle",
                title = "Semantics probe"
            ),
            attachments = listOf(
                AttachmentWithAnnotations(attachment = downloading, annotations = emptyList()),
                AttachmentWithAnnotations(attachment = ready, annotations = emptyList())
            ),
            tags = emptyList(),
            collections = emptyList()
        )
        val notes = listOf(
            NoteSummaryRow(
                key = "NOTE_1",
                parentItemKey = "ITEM_1",
                title = "First note",
                previewText = "A note preview body",
                dateModified = "2026-01-01 00:00:00"
            )
        )
        val downloadStates = mapOf(
            "ATT_DL" to DownloadState.Downloading("ATT_DL", 0L, -1L)
        )
        var cancelKey: String? = null
        var openedItem: ItemEntity? = null
        var openedAttachment: AttachmentEntity? = null
        var openedAllPdfs: List<AttachmentEntity>? = null
        var externalAttachment: AttachmentEntity? = null
        var externalChooser: Boolean? = null

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 0.5f, fontScale = 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(600.dp)
                            .requiredHeight(1000.dp)
                    ) {
                        ItemDetailPane(
                            itemDetails = ItemDetailsState(core = core, noteSummaries = notes),
                            downloadStates = downloadStates,
                            downloadWaitNotices = emptyMap(),
                            showAutoTags = false,
                            showBackButton = true,
                            onBack = {},
                            onToggleReadStatus = {},
                            onSelectCollection = {},
                            onSelectTag = {},
                            onOpenUrl = {},
                            onOpenAttachmentInReader = { item, attachment, allPdfs ->
                                openedItem = item
                                openedAttachment = attachment
                                openedAllPdfs = allPdfs
                            },
                            onOpenAttachmentExternal = { attachment, useChooser ->
                                externalAttachment = attachment
                                externalChooser = useChooser
                            },
                            onRedownloadAttachment = {},
                            onRemoveAttachmentCache = {},
                            onCancelDownload = { key -> cancelKey = key },
                            onOpenNoteFullScreen = { _, _ -> },
                            onLoadNoteContent = { null },
                            modifier = Modifier.fillMaxSize(),
                            selectedItemKey = "ITEM_1",
                            detailLookup = DetailLookup.Ready("ITEM_1", core, notes)
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Cancel download: labelled, button role, 48dp, callback.
        val cancelDescription = app.getString(R.string.reader_item_detail_cancel_download)
        composeRule
            .onNode(hasScrollToNodeAction())
            .performScrollToNode(hasContentDescription(cancelDescription))
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(cancelDescription)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        composeRule.runOnIdle {
            assertEquals("ATT_DL", cancelKey)
        }

        // The notes jump chip is a 48dp button and scrolls the notes section into view.
        val jumpNotes = app.getString(R.string.detail_jump_notes, 1)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(jumpNotes))
        composeRule.waitForIdle()
        composeRule
            .onNodeWithText(jumpNotes)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        val notesTitle = app.getString(R.string.reader_item_detail_notes_title)
        composeRule.waitUntil(10_000) {
            runCatching {
                composeRule.onNodeWithText(notesTitle).assertIsDisplayed()
            }.isSuccess
        }
        composeRule.waitForIdle()

        // Note card actions: expand preview, full-screen button and expanded footer all reach 48dp
        // and expose the button role.
        val expandPreview = app.getString(R.string.reader_item_detail_expand_preview)
        composeRule
            .onNode(hasScrollToNodeAction())
            .performScrollToNode(hasText(expandPreview))
        composeRule.waitForIdle()
        composeRule
            .onNodeWithText(expandPreview)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        composeRule.waitForIdle()
        val fullscreen = app.getString(R.string.reader_item_detail_fullscreen)
        composeRule
            .onNodeWithText(fullscreen)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        val openFullNote = app.getString(R.string.reader_item_detail_open_full_note)
        composeRule
            .onNode(hasScrollToNodeAction())
            .performScrollToNode(hasText(openFullNote))
        composeRule.waitForIdle()
        composeRule
            .onNodeWithText(openFullNote)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))

        // The detail PDF picker exposes Selected state on every row and opens the chosen PDF.
        val selectPdf = app.getString(R.string.reader_item_detail_select_pdf, 2)
        composeRule.onNodeWithText(selectPdf).performClick()
        val downloadingRow = hasText("a-download.pdf") and hasAnyAncestor(isPopup())
        val readyRow = hasText("b-ready.pdf") and hasAnyAncestor(isPopup())
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(readyRow).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNode(downloadingRow).assertIsNotSelected()
        composeRule.onNode(readyRow).assertIsNotSelected()
        composeRule.onNode(readyRow).performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals("ITEM_1", openedItem?.key)
            assertEquals("ATT_READY", openedAttachment?.key)
            assertEquals(
                listOf("ATT_DL", "ATT_READY"),
                openedAllPdfs?.map { it.key }
            )
        }

        // The attachment overflow menu keeps the external-reader path. Scroll back to the PDF
        // section by its unique filename before reading both attachment rows' overflow buttons.
        val moreActions = app.getString(R.string.reader_item_detail_attachment_more_actions)
        composeRule
            .onNode(hasScrollToNodeAction())
            .performScrollToNode(hasText("a-download.pdf"))
        composeRule.waitForIdle()
        val moreActionNodes = composeRule.onAllNodesWithContentDescription(moreActions)
        composeRule.waitUntil(5_000) {
            moreActionNodes.fetchSemanticsNodes().size == 2
        }
        moreActionNodes[0].performClick()
        composeRule.waitForIdle()
        val openExternal = app.getString(R.string.reader_item_detail_open_external)
        val externalItem = hasText(openExternal) and hasAnyAncestor(isPopup())
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(externalItem).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNode(externalItem).performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals("ATT_DL", externalAttachment?.key)
            assertEquals(false, externalChooser)
        }
    }
}
