package io.github.lionelsy.zoteroreader.ui.detail

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.ui.DetailLookup
import io.github.lionelsy.zoteroreader.ui.ItemDetailsState
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The detail pane is a long scroll of sections (abstract, metadata, PDF, notes, annotations). Each
 * section title was plain text, so TalkBack's "navigate by heading" had nothing to find. The
 * stacked and inline headers render their title through [SectionTitleWithCount]; the abstract card
 * draws its own title and is checked on the rendered pane below, because composing the header
 * alone would not prove that every section of the page is reachable as a heading.
 */
@RunWith(AndroidJUnit4::class)
class DetailSectionHeadingUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    @Test
    fun aDetailSectionTitleIsAHeading() {
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                SectionTitleWithCount(title = "Notes", count = 3)
            }
        }

        composeRule
            .onNodeWithText("Notes")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }

    @Test
    fun theAbstractTitleOfTheRenderedPaneIsAHeading() {
        val item = ItemEntity(
            key = "ITEM_1",
            itemType = "journalArticle",
            title = "Attention is all you need",
            abstractNote = "We propose a new simple network architecture."
        )
        val core = ItemCoreDetails(
            item = item,
            attachments = emptyList(),
            tags = emptyList(),
            collections = emptyList()
        )

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                ItemDetailPane(
                    itemDetails = ItemDetailsState(core = core, noteSummaries = emptyList()),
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
                    detailLookup = DetailLookup.Ready("ITEM_1", core, emptyList<NoteSummaryRow>())
                )
            }
        }

        // The jump chip at the top carries the same word; tapping it scrolls the abstract card into
        // view on any viewport height, so the card's own title is composed when it is asserted on.
        val label = app.getString(R.string.reader_item_detail_abstract)
        composeRule.onAllNodesWithText(label)[0].performClick()
        composeRule.waitForIdle()

        val titles = composeRule
            .onAllNodesWithText(label)
            .fetchSemanticsNodes()
        assertTrue(
            "the abstract title is not a heading",
            titles.any { it.config.getOrNull(SemanticsProperties.Heading) != null }
        )
    }
}
