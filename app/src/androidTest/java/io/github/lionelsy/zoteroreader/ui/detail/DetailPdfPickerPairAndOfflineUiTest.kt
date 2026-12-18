package io.github.lionelsy.zoteroreader.ui.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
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
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.ui.DetailLookup
import io.github.lionelsy.zoteroreader.ui.ItemDetailsState
import io.github.lionelsy.zoteroreader.ui.pdf.BilingualPairSide
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented check for the detail pane's multi-PDF picker, manual bilingual pair roles and
 * offline badge truth:
 *
 * - several PDFs open an explicit list showing every real filename (a blank filename keeps the
 *   missing-filename placeholder, never the Zotero title) with the pair's original/translation
 *   roles and the clicked row's attachment;
 * - each card's overflow menu offers the pair roles and clear action through their callbacks;
 * - "已离线" is shown only for keys in the probed offline set, never for a leftover Cached state;
 * - a single bilingual PDF keeps the bilingual read label.
 */
@RunWith(AndroidJUnit4::class)
class DetailPdfPickerPairAndOfflineUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun attachment(
        key: String,
        filename: String,
        title: String,
        bilingual: Boolean = false
    ) = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_1",
        title = title,
        filename = filename,
        contentType = "application/pdf",
        isBilingualDual = bilingual
    )

    private fun coreWith(attachments: List<AttachmentEntity>): ItemCoreDetails =
        ItemCoreDetails(
            item = ItemEntity(
                key = "ITEM_1",
                itemType = "journalArticle",
                title = "Attention is all you need"
            ),
            attachments = attachments.map {
                AttachmentWithAnnotations(attachment = it, annotations = emptyList())
            },
            tags = emptyList(),
            collections = emptyList()
        )

    @Test
    fun multiPdfPickerPairRolesOfflineBadgesAndCardMenusDriveTheRealPane() {
        val original = attachment(
            key = "ATT_ORIG",
            filename = "paper.pdf",
            title = "Zotero Title Alpha"
        )
        val blankName = attachment(
            key = "ATT_BLANK",
            filename = "   ",
            title = "Zotero Title Must Not Replace Filename"
        )
        val translation = attachment(
            key = "ATT_TRANS",
            filename = "paper_zh-CN_dual.pdf",
            title = "Zotero Title Beta",
            bilingual = false
        )
        val manualPair = BilingualPairEntity(
            itemKey = "ITEM_1",
            originalAttachmentKey = original.key,
            bilingualAttachmentKey = translation.key
        )
        val details = mutableStateOf(
            ItemDetailsState(
                core = coreWith(listOf(original, blankName, translation)),
                noteSummaries = emptyList()
            )
        )
        val opened = mutableListOf<Pair<String, List<String>>>()
        val pairAssignments = mutableListOf<Pair<String, BilingualPairSide>>()
        var clearedPairs = 0

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 0.5f, fontScale = 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(600.dp)
                            .requiredHeight(1800.dp)
                    ) {
                        val current = details.value
                        ItemDetailPane(
                            itemDetails = current,
                            downloadStates = mapOf(
                                "ATT_ORIG" to DownloadState.Cached(
                                    attachmentKey = "ATT_ORIG",
                                    localFile = File("/tmp/orig.pdf"),
                                    sizeBytes = 0L
                                ),
                                "ATT_TRANS" to DownloadState.Cached(
                                    attachmentKey = "ATT_TRANS",
                                    localFile = File("/tmp/trans.pdf"),
                                    sizeBytes = 0L
                                )
                            ),
                            downloadWaitNotices = emptyMap(),
                            showAutoTags = false,
                            showBackButton = true,
                            onBack = {},
                            onToggleReadStatus = {},
                            onSelectCollection = {},
                            onSelectTag = {},
                            onOpenUrl = {},
                            onOpenAttachmentInReader = { _, attachment, allPdfs ->
                                opened += attachment.key to allPdfs.map { it.key }
                            },
                            onOpenAttachmentExternal = { _, _ -> },
                            onRedownloadAttachment = {},
                            onRemoveAttachmentCache = {},
                            onCancelDownload = {},
                            onOpenNoteFullScreen = { _, _ -> },
                            onLoadNoteContent = { null },
                            bilingualPair = manualPair,
                            onAssignBilingualPairSide = { attachment, side ->
                                pairAssignments += attachment.key to side
                            },
                            onClearBilingualPair = { clearedPairs++ },
                            offlineAttachmentKeys = setOf("ATT_ORIG"),
                            modifier = Modifier.fillMaxSize(),
                            selectedItemKey = "ITEM_1",
                            detailLookup = DetailLookup.Ready(
                                "ITEM_1",
                                current.core,
                                emptyList<NoteSummaryRow>()
                            )
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val missingName = app.getString(R.string.reader_pdf_picker_missing_filename, "ATT_BLANK")
        val pickerLabel = app.getString(R.string.reader_item_detail_select_pdf, 3)
        composeRule.onNodeWithText(pickerLabel).assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        val popupOriginalRole = app.getString(R.string.reader_pdf_picker_pair_original)
        val popupTranslationRole = app.getString(R.string.reader_pdf_picker_pair_translation)
        composeRule.onNode(hasText("paper.pdf") and hasAnyAncestor(isPopup())).assertIsDisplayed()
        composeRule.onNode(hasText("paper_zh-CN_dual.pdf") and hasAnyAncestor(isPopup()))
            .assertIsDisplayed()
        composeRule.onNode(hasText(missingName) and hasAnyAncestor(isPopup())).assertIsDisplayed()
        composeRule.onNode(hasText(popupOriginalRole) and hasAnyAncestor(isPopup()))
            .assertIsDisplayed()
        composeRule.onNode(hasText(popupTranslationRole) and hasAnyAncestor(isPopup()))
            .assertIsDisplayed()
        composeRule.onNodeWithText(blankName.title).assertDoesNotExist()
        composeRule.onNodeWithText(original.title).assertDoesNotExist()

        composeRule
            .onNode(hasText("paper_zh-CN_dual.pdf") and hasAnyAncestor(isPopup()))
            .performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(
                "the clicked picker row opens its own attachment with the full PDF list",
                listOf("ATT_TRANS" to listOf("ATT_BLANK", "ATT_ORIG", "ATT_TRANS")),
                opened
            )
        }

        // Scroll the PDF section into view so every card is composed before checking badges/menus.
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(missingName))
        composeRule.waitForIdle()

        val cachedLabel = app.getString(R.string.reader_item_detail_cached)
        val notCachedLabel = app.getString(R.string.reader_item_detail_not_cached_download_on_open)
        val bilingualBadge = app.getString(R.string.reader_item_detail_bilingual_copy)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(cachedLabel).fetchSemanticsNodes().size == 1
        }
        assertEquals(
            "only the IO-probed offline attachment shows the offline badge",
            1,
            composeRule.onAllNodesWithText(cachedLabel).fetchSemanticsNodes().size
        )
        assertEquals(
            "a leftover Cached state without a probed readable file is shown as not cached",
            2,
            composeRule.onAllNodesWithText(notCachedLabel).fetchSemanticsNodes().size
        )
        assertEquals(
            "only the filename-marked bilingual PDF shows the file-level bilingual badge",
            1,
            composeRule.onAllNodesWithText(bilingualBadge).fetchSemanticsNodes().size
        )
        composeRule.onNodeWithText(missingName).assertIsDisplayed()
        composeRule.onNodeWithText(blankName.title).assertDoesNotExist()

        val moreActions = app.getString(R.string.reader_item_detail_attachment_more_actions)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithContentDescription(moreActions).fetchSemanticsNodes().size == 3
        }
        val moreNodes = composeRule.onAllNodesWithContentDescription(moreActions)

        // Cards are ordered by filename: blank-name placeholder, paper.pdf, translation.
        val setOriginal = app.getString(R.string.reader_bilingual_pair_set_original)
        moreNodes[1].performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText(setOriginal) and hasAnyAncestor(isPopup())).performClick()
        composeRule.waitForIdle()

        val setTranslation = app.getString(R.string.reader_bilingual_pair_set_translation)
        moreNodes[2].performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText(setTranslation) and hasAnyAncestor(isPopup())).performClick()
        composeRule.waitForIdle()

        val clearPair = app.getString(R.string.reader_bilingual_pair_clear)
        moreNodes[2].performClick()
        composeRule.waitForIdle()
        composeRule.onNode(hasText(clearPair) and hasAnyAncestor(isPopup())).performClick()
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertEquals(
                listOf(
                    "ATT_ORIG" to BilingualPairSide.ORIGINAL,
                    "ATT_TRANS" to BilingualPairSide.BILINGUAL
                ),
                pairAssignments
            )
            assertEquals("the clear menu entry reaches the clear callback", 1, clearedPairs)
        }

        composeRule.runOnIdle {
            details.value = ItemDetailsState(
                core = coreWith(listOf(translation)),
                noteSummaries = emptyList()
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(app.getString(R.string.reader_item_detail_read_bilingual_pdf))
            .assertIsDisplayed()
    }
}
