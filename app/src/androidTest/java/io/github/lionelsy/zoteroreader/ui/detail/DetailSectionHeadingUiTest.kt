package io.github.lionelsy.zoteroreader.ui.detail

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentWithAnnotations
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.ui.DetailLookup
import io.github.lionelsy.zoteroreader.ui.ItemDetailsState
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.util.Locale
import org.junit.Assert.assertFalse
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

    private val englishContext: Context by lazy {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
        }
        app.createConfigurationContext(configuration)
    }

    private val chineseContext: Context by lazy {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.SIMPLIFIED_CHINESE))
        }
        app.createConfigurationContext(configuration)
    }

    @Test
    fun theHeadersStackAndInlineByRealMeasuredWidthAndFontScale() {
        val pdf = AttachmentEntity(
            key = "LAYOUT_PDF",
            parentItemKey = "LAYOUT_ITEM",
            title = "Paper",
            filename = "paper.pdf",
            contentType = "application/pdf"
        )
        val annotation = AnnotationEntity(
            key = "LAYOUT_ANN",
            parentAttachmentKey = pdf.key,
            type = "highlight",
            text = "Highlighted sentence",
            sortIndex = "00001"
        )
        val notes = listOf(
            NoteSummaryRow(
                key = "LAYOUT_NOTE_1",
                parentItemKey = "LAYOUT_ITEM",
                title = "First note",
                previewText = "First preview",
                dateModified = "2026-01-01 00:00:00"
            ),
            NoteSummaryRow(
                key = "LAYOUT_NOTE_2",
                parentItemKey = "LAYOUT_ITEM",
                title = "Second note",
                previewText = "Second preview",
                dateModified = "2026-01-02 00:00:00"
            ),
            NoteSummaryRow(
                key = "LAYOUT_NOTE_3",
                parentItemKey = "LAYOUT_ITEM",
                title = "Third note",
                previewText = "Third preview",
                dateModified = "2026-01-03 00:00:00"
            )
        )
        val core = ItemCoreDetails(
            item = ItemEntity(
                key = "LAYOUT_ITEM",
                itemType = "journalArticle",
                title = "Layout probe"
            ),
            attachments = listOf(
                AttachmentWithAnnotations(attachment = pdf, annotations = listOf(annotation))
            ),
            tags = emptyList(),
            collections = emptyList()
        )
        val paneWidth = mutableStateOf(400.dp)
        val fontScale = mutableStateOf(2f)
        val isEnglish = mutableStateOf(true)

        composeRule.setContent {
            val context = if (isEnglish.value) englishContext else chineseContext
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalContext provides context,
                    LocalDensity provides Density(density = 0.5f, fontScale = fontScale.value)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(paneWidth.value)
                            .requiredHeight(800.dp)
                    ) {
                        ItemDetailPane(
                            itemDetails = ItemDetailsState(core = core, noteSummaries = notes),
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
                            selectedItemKey = "LAYOUT_ITEM",
                            detailLookup = DetailLookup.Ready("LAYOUT_ITEM", core, notes),
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // 360dp content (400dp pane) at 200% text: the English Notes subtitle stacks under its
        // title and is shown in full (no two-line cap, no overflow).
        openSection(
            jumpLabel = englishContext.getString(R.string.detail_jump_notes, 3),
            title = englishContext.getString(R.string.reader_item_detail_notes_title)
        )
        assertStacked(
            englishContext.getString(R.string.reader_item_detail_notes_title),
            englishContext.getString(R.string.reader_item_detail_notes_subtitle)
        )
        val fullSubtitle = englishContext.getString(R.string.reader_item_detail_notes_subtitle)
        val wideLayout = subtitleLayout(fullSubtitle)
        assertTrue(
            "the stacked English Notes subtitle must wrap at 200% text",
            wideLayout.lineCount >= 2
        )
        assertFalse(
            "the stacked English Notes subtitle must not be clipped",
            wideLayout.hasVisualOverflow
        )
        composeRule.onNodeWithText(fullSubtitle, useUnmergedTree = true).assertExists()

        // 320dp content (360dp pane) at 200% text: the same 69-character sentence needs at least
        // three lines, proving it is not capped at two.
        composeRule.runOnIdle { paneWidth.value = 360.dp }
        composeRule.waitForIdle()
        openSection(
            jumpLabel = englishContext.getString(R.string.detail_jump_notes, 3),
            title = englishContext.getString(R.string.reader_item_detail_notes_title)
        )
        assertStacked(
            englishContext.getString(R.string.reader_item_detail_notes_title),
            fullSubtitle
        )
        val narrowLayout = subtitleLayout(fullSubtitle)
        assertTrue(
            "the stacked subtitle must show all lines at 320dp + 200% text, got " +
                narrowLayout.lineCount,
            narrowLayout.lineCount >= 3
        )
        assertFalse(
            "the stacked subtitle must stay uncapped and unclipped",
            narrowLayout.hasVisualOverflow
        )
        openSection(
            jumpLabel = englishContext.getString(R.string.detail_jump_annotations, 1),
            title = englishContext.getString(R.string.reader_item_detail_annotations_title)
        )
        assertStacked(
            englishContext.getString(R.string.reader_item_detail_annotations_title),
            englishContext.getString(R.string.reader_item_detail_annotations_subtitle)
        )

        // 438dp content (478dp pane): the long English PDF header stacks at 200% text; at 100%
        // the short headers share the row again, so the decision measures the current font scale
        // instead of a fixed width.
        composeRule.runOnIdle { paneWidth.value = 478.dp }
        composeRule.waitForIdle()
        openSection(
            jumpLabel = englishContext.getString(R.string.detail_jump_pdf, 1),
            title = "PDF"
        )
        assertStacked("PDF", englishContext.getString(R.string.reader_item_detail_pdf_single_subtitle))

        composeRule.runOnIdle { fontScale.value = 1f }
        composeRule.waitForIdle()
        openSection(
            jumpLabel = englishContext.getString(R.string.detail_jump_pdf, 1),
            title = "PDF"
        )
        assertInline("PDF", englishContext.getString(R.string.reader_item_detail_pdf_single_subtitle))
        openSection(
            jumpLabel = englishContext.getString(R.string.detail_jump_annotations, 1),
            title = englishContext.getString(R.string.reader_item_detail_annotations_title)
        )
        assertInline(
            englishContext.getString(R.string.reader_item_detail_annotations_title),
            englishContext.getString(R.string.reader_item_detail_annotations_subtitle)
        )

        // 700dp content (740dp pane) at 100%: the long English Notes header shares one row.
        composeRule.runOnIdle { paneWidth.value = 740.dp }
        composeRule.waitForIdle()
        openSection(
            jumpLabel = englishContext.getString(R.string.detail_jump_notes, 3),
            title = englishContext.getString(R.string.reader_item_detail_notes_title)
        )
        assertInline(
            englishContext.getString(R.string.reader_item_detail_notes_title),
            fullSubtitle
        )

        // Chinese at 340dp content (380dp pane) at 100%: every header stays inline.
        composeRule.runOnIdle {
            isEnglish.value = false
            paneWidth.value = 380.dp
        }
        composeRule.waitForIdle()
        for (section in chineseSections()) {
            openSection(jumpLabel = section.jumpLabel, title = section.title)
            assertInline(section.title, section.subtitle)
        }

        // Chinese at 300dp content (340dp pane) at 100%: below the 340dp floor every header stacks.
        composeRule.runOnIdle { paneWidth.value = 340.dp }
        composeRule.waitForIdle()
        for (section in chineseSections()) {
            openSection(jumpLabel = section.jumpLabel, title = section.title)
            assertStacked(section.title, section.subtitle)
        }
    }

    private data class SectionCopy(
        val jumpLabel: String,
        val title: String,
        val subtitle: String
    )

    private fun chineseSections(): List<SectionCopy> = listOf(
        SectionCopy(
            jumpLabel = chineseContext.getString(R.string.detail_jump_notes, 3),
            title = chineseContext.getString(R.string.reader_item_detail_notes_title),
            subtitle = chineseContext.getString(R.string.reader_item_detail_notes_subtitle)
        ),
        SectionCopy(
            jumpLabel = chineseContext.getString(R.string.detail_jump_pdf, 1),
            title = "PDF",
            subtitle = chineseContext.getString(R.string.reader_item_detail_pdf_single_subtitle)
        ),
        SectionCopy(
            jumpLabel = chineseContext.getString(R.string.detail_jump_annotations, 1),
            title = chineseContext.getString(R.string.reader_item_detail_annotations_title),
            subtitle = chineseContext.getString(R.string.reader_item_detail_annotations_subtitle)
        )
    )

    private fun openSection(jumpLabel: String, title: String) {
        composeRule.onNode(hasScrollToNodeAction())
            .performScrollToNode(hasText(jumpLabel))
        composeRule.waitForIdle()
        composeRule.onNodeWithText(jumpLabel).performClick()
        composeRule.waitForIdle()
        val heading = headingMatcher(title)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(heading).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun headingMatcher(title: String): SemanticsMatcher =
        hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    private fun headingBounds(title: String): DpRect =
        composeRule.onNode(headingMatcher(title)).getUnclippedBoundsInRoot()

    private fun subtitleBounds(subtitle: String): DpRect =
        composeRule.onNodeWithText(subtitle, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun assertStacked(title: String, subtitle: String) {
        val heading = headingBounds(title)
        val sub = subtitleBounds(subtitle)
        assertTrue(
            "$title subtitle must stack below the title " +
                "(title bottom=${heading.bottom}, subtitle top=${sub.top})",
            sub.top.value >= heading.bottom.value - 1f
        )
    }

    private fun assertInline(title: String, subtitle: String) {
        val heading = headingBounds(title)
        val sub = subtitleBounds(subtitle)
        assertTrue(
            "$title subtitle must share the title's row " +
                "(title=$heading, subtitle=$sub)",
            sub.top.value < heading.bottom.value && sub.bottom.value > heading.top.value
        )
        assertTrue(
            "$title subtitle must sit right of the title",
            sub.left.value > heading.right.value - 1f
        )
    }

    private fun subtitleLayout(subtitle: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(subtitle, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        assertTrue("no text layout exposed for \"$subtitle\"", layouts.isNotEmpty())
        return layouts.first()
    }
}
