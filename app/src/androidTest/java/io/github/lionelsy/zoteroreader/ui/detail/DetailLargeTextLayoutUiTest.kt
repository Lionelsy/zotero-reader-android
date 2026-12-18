package io.github.lionelsy.zoteroreader.ui.detail

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.util.DisplayMetrics
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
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
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.ui.DetailLookup
import io.github.lionelsy.zoteroreader.ui.ItemDetailsState
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.util.Locale
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rendered large-text checks for the detail pane: the attachment status labels must cap at two
 * lines and ellipsize rather than clipping, while the failure detail, source-prompt dialog, top bar
 * and empty pane must stay complete and usable at 200% text.
 */
@RunWith(AndroidJUnit4::class)
class DetailLargeTextLayoutUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private val englishContext: Context by lazy {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
        }
        app.createConfigurationContext(configuration)
    }

    private fun englishText(resId: Int, vararg args: Any): String =
        englishContext.getString(resId, *args)

    @Test
    fun theAttachmentCardsStatusFailureAndSourcePromptSurviveTwoHundredPercentText() =
        withActivityResources(fontScaleValue = 2f, densityScale = 5f) {
            val cached = AttachmentEntity(
                key = "LARGE_CACHED",
                parentItemKey = "LARGE_ITEM",
                title = "Cached paper",
                filename = "cached.pdf",
                contentType = "application/pdf",
                cachedSizeBytes = 1_200_000L
            )
            val failed = AttachmentEntity(
                key = "LARGE_FAILED",
                parentItemKey = "LARGE_ITEM",
                title = "Failed paper",
                filename = "failed.pdf",
                contentType = "application/pdf"
            )
            val core = ItemCoreDetails(
                item = ItemEntity(
                    key = "LARGE_ITEM",
                    itemType = "journalArticle",
                    title = "Large text probe"
                ),
                attachments = listOf(
                    AttachmentWithAnnotations(attachment = cached, annotations = emptyList()),
                    AttachmentWithAnnotations(attachment = failed, annotations = emptyList())
                ),
                tags = emptyList(),
                collections = emptyList()
            )
            val longFailure = englishText(R.string.data_onedrive_auth_scope_too_broad)
            val downloadStates = mapOf(
                failed.key to DownloadState.Failed(failed.key, longFailure)
            )
            val isOneDriveReady = mutableStateOf(false)
            val fontScale = mutableStateOf(2f)
            var settingsClicks = 0

            composeRule.setContent {
                ZoteroStudyTheme(darkTheme = false) {
                    CompositionLocalProvider(
                        LocalContext provides englishContext,
                        LocalDensity provides Density(density = 0.5f, fontScale = fontScale.value)
                    ) {
                        Box(
                            modifier = Modifier
                                .requiredWidth(360.dp)
                                .requiredHeight(900.dp)
                                .testTag(ROOT_TAG)
                        ) {
                            ItemDetailPane(
                                itemDetails = ItemDetailsState(core = core, noteSummaries = emptyList()),
                                downloadStates = downloadStates,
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
                                isOneDriveReady = isOneDriveReady.value,
                                offlineAttachmentKeys = setOf(cached.key),
                                onOpenSettings = { settingsClicks++ },
                                selectedItemKey = "LARGE_ITEM",
                                detailLookup = DetailLookup.Ready(
                                    "LARGE_ITEM",
                                    core,
                                    emptyList<NoteSummaryRow>()
                                ),
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
            composeRule.waitForIdle()

            val cachedCard = hasText("cached.pdf") and hasClickAction()
            val failedCard = hasText("failed.pdf") and hasClickAction()

            // Cached and failed cards at 200%: the cached badge stays complete within two lines.
            reveal(cachedCard)
            val cachedText = englishText(
                R.string.reader_item_detail_cached_with_size,
                formatBytes(1_200_000L)
            )
            composeRule.onNodeWithText(cachedText, useUnmergedTree = true).assertExists()
            val cachedLayout = textLayout(cachedText)
            assertTrue(
                "the cached badge must stay within two lines, got ${cachedLayout.lineCount}",
                cachedLayout.lineCount in 1..2
            )
            assertTrue(
                "the cached badge must not overflow at 200% text",
                !cachedLayout.hasVisualOverflow
            )
            assertInside(
                "cached status",
                boundsOfText(cachedText),
                boundsOf(cachedCard)
            )

            reveal(failedCard)
            val sourceRequired = englishText(R.string.reader_item_detail_pdf_source_required)
            composeRule.onNodeWithText(sourceRequired, useUnmergedTree = true).assertExists()
            val sourceLayout = textLayout(sourceRequired)
            // At 360dp and 200% text the label needs three lines in the card. The production
            // contract caps it at two lines and ellipsizes the rest instead of clipping mid-glyph.
            assertEquals(
                "the source-required label caps at two lines at 200% text",
                2,
                sourceLayout.lineCount
            )
            assertTrue(
                "the source-required label must ellipsize instead of clipping " +
                    "(overflow=${sourceLayout.hasVisualOverflow}, " +
                    "ellipsized=${sourceLayout.isLineEllipsized(1)})",
                sourceLayout.hasVisualOverflow && sourceLayout.isLineEllipsized(1)
            )
            assertInside(
                "source-required label",
                boundsOfText(sourceRequired),
                boundsOf(failedCard)
            )

            val failureDetail = englishText(R.string.reader_item_detail_failure_detail, longFailure)
            composeRule.onNodeWithText(failureDetail, useUnmergedTree = true).assertExists()
            val failureLayout = textLayout(failureDetail)
            assertTrue(
                "the full failure detail must be uncapped, got ${failureLayout.lineCount} lines",
                failureLayout.lineCount > 2
            )
            assertTrue(
                "the full failure detail must not overflow at 200% text",
                !failureLayout.hasVisualOverflow
            )
            assertInside(
                "failure detail",
                boundsOfText(failureDetail),
                boundsOf(failedCard)
            )

            // With OneDrive ready the card switches to the not-cached label, which also caps at
            // two lines and ellipsizes under 200% text in the 360dp pane.
            composeRule.runOnIdle { isOneDriveReady.value = true }
            composeRule.waitForIdle()
            reveal(failedCard)
            composeRule.onNodeWithText(sourceRequired, useUnmergedTree = true).assertDoesNotExist()
            val notCached = englishText(R.string.reader_item_detail_not_cached_download_on_open)
            composeRule.onNodeWithText(notCached, useUnmergedTree = true).assertExists()
            val notCachedLayout = textLayout(notCached)
            assertEquals(
                "the not-cached label caps at two lines at 200% text",
                2,
                notCachedLayout.lineCount
            )
            assertTrue(
                "the not-cached label must ellipsize instead of clipping " +
                    "(overflow=${notCachedLayout.hasVisualOverflow}, " +
                    "ellipsized=${notCachedLayout.isLineEllipsized(1)})",
                notCachedLayout.hasVisualOverflow && notCachedLayout.isLineEllipsized(1)
            )
            assertInside(
                "not-cached label",
                boundsOfText(notCached),
                boundsOf(failedCard)
            )

            // With no source, opening the failed card shows the scrollable source prompt.
            composeRule.runOnIdle { isOneDriveReady.value = false }
            composeRule.waitForIdle()
            reveal(failedCard)
            composeRule.onNode(failedCard).performClick()
            composeRule.waitForIdle()

            val promptText = englishText(R.string.pdf_source_prompt_text)
            val promptTitle = englishText(R.string.pdf_source_prompt_title)
            val dialogPrompt = hasText(promptText) and hasAnyAncestor(isDialog())
            composeRule.onNode(dialogPrompt).assertExists()
            composeRule.onNode(
                hasText(promptTitle) and hasAnyAncestor(isDialog())
            ).assertIsDisplayed()

            val dialogScroll = hasScrollAction() and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                hasAnyAncestor(isDialog())
            val scrollNode = composeRule.onNode(dialogScroll).fetchSemanticsNode()
            val scrollRange = scrollNode.config[SemanticsProperties.VerticalScrollAxisRange]
            val maxScroll = scrollRange.maxValue()
            assertTrue(
                "the source prompt body must overflow at 200% text so it can scroll, got $maxScroll",
                maxScroll > 0f
            )
            val scrollBy = requireNotNull(scrollNode.config[SemanticsActions.ScrollBy].action) {
                "the source prompt body must expose ScrollBy"
            }
            composeRule.runOnIdle { scrollBy(0f, maxScroll) }
            composeRule.waitForIdle()
            val scrolled = composeRule.onNode(dialogScroll).fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
            assertTrue(
                "the source prompt body must reach its end, got ${scrolled.value()} of $maxScroll",
                scrolled.value() >= maxScroll - 1f
            )

            val goToSettings = hasText(englishText(R.string.action_go_to_settings)) and
                hasClickAction() and hasAnyAncestor(isDialog())
            val notNow = hasText(englishText(R.string.action_not_now)) and
                hasClickAction() and hasAnyAncestor(isDialog())
            composeRule.onNode(goToSettings).assertIsDisplayed()
            composeRule.onNode(notNow).assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            assertTrue(
                "Not now must dismiss the source prompt",
                composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
            )
            assertEquals("Not now must not open settings", 0, settingsClicks)

            reveal(failedCard)
            composeRule.onNode(failedCard).performClick()
            composeRule.waitForIdle()
            composeRule.onNode(goToSettings).assertIsDisplayed().performClick()
            composeRule.waitForIdle()
            assertTrue(
                "Go to Settings must dismiss the source prompt",
                composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
            )
            composeRule.runOnIdle {
                assertEquals("Go to Settings must invoke the host callback once", 1, settingsClicks)
            }

            // Top bar at 360dp and 200% text grows past the 58dp row and keeps labels on screen.
            val rootBounds = boundsOf(hasTestTag(ROOT_TAG))
            val topBarBounds = boundsOf(hasTestTag(DETAIL_TOP_BAR_TEST_TAG))
            val topBarHeight = (topBarBounds.bottom - topBarBounds.top).value
            assertTrue(
                "the 360dp top bar must grow past 58dp at 200% text, got ${topBarHeight}dp",
                topBarHeight > 59f
            )
            assertInside("top bar", topBarBounds, rootBounds)

            val backLabel = englishText(R.string.reader_item_detail_back_to_list)
            val readLabel = englishText(R.string.reader_item_detail_mark_read)
            val pdfActionLabel = englishText(R.string.reader_item_detail_select_pdf, 2)
            composeRule.onNodeWithContentDescription(backLabel).assertIsDisplayed()
            val readToggle = hasText(readLabel) and hasClickAction()
            val pdfAction = hasText(pdfActionLabel) and hasClickAction()
            composeRule.onNode(readToggle).assertIsDisplayed()
            composeRule.onNode(pdfAction).assertIsDisplayed()
            assertInside("back action", boundsOf(hasContentDescription(backLabel)), rootBounds)
            assertInside("read toggle", boundsOf(readToggle), rootBounds)
            assertInside("PDF action", boundsOf(pdfAction), rootBounds)

            composeRule.runOnIdle { fontScale.value = 1f }
            composeRule.waitForIdle()
            val normalBarHeight = boundsOf(hasTestTag(DETAIL_TOP_BAR_TEST_TAG))
                .let { (it.bottom - it.top).value }
            assertTrue(
                "the top bar must keep at least the 58dp row at 100% text, got ${normalBarHeight}dp",
                normalBarHeight >= 57f
            )
        }

    @Test
    fun theEmptyDetailPaneScrollsAtTwoHundredPercentTextAndCentresAtOneHundredPercentText() {
        val fontScale = mutableStateOf(2f)
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalContext provides englishContext,
                    LocalDensity provides Density(density = 0.5f, fontScale = fontScale.value)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(360.dp)
                            .requiredHeight(240.dp)
                            .testTag(EMPTY_PANE_TEST_TAG)
                    ) {
                        EmptyDetailPane(modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val scrollMatcher = hasScrollAction() and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        fun scrollRange() = composeRule.onNode(scrollMatcher).fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]

        val title = englishText(R.string.reader_item_detail_empty_title)
        val subtitle = englishText(R.string.reader_item_detail_empty_subtitle)

        val largeRange = scrollRange()
        assertTrue(
            "the empty pane must scroll at 200% text in a 240dp-high pane, got ${largeRange.maxValue()}",
            largeRange.maxValue() > 0f
        )
        composeRule.onNodeWithText(subtitle, useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(title, useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
        val scrollBounds = boundsOf(scrollMatcher)
        val scrollHeight = (scrollBounds.bottom - scrollBounds.top).value
        assertTrue(
            "the scroll viewport must keep the 240dp pane height, got ${scrollHeight}dp",
            scrollHeight in 150f..241f
        )

        composeRule.runOnIdle { fontScale.value = 1f }
        composeRule.waitForIdle()
        val normalRange = scrollRange()
        assertTrue(
            "the empty pane must fit without scrolling at 100% text, got ${normalRange.maxValue()}",
            normalRange.maxValue() <= 0.5f
        )
        assertTrue(
            "the empty pane must start at the top when it fits, got ${normalRange.value()}",
            normalRange.value() <= 0.5f
        )
        composeRule.onNodeWithText(title, useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(subtitle, useUnmergedTree = true).assertIsDisplayed()

        // Measure against the fixed 360x240dp pane rather than the scroll node: without the
        // production heightIn(min = maxHeight) the scroll node shrinks to its content and would
        // still look centred. The content block spans from the icon surface's top edge to the
        // subtitle's bottom edge.
        val paneBounds = boundsOf(hasTestTag(EMPTY_PANE_TEST_TAG))
        val contentTop = composeRule
            .onNodeWithTag(DETAIL_EMPTY_PANE_CONTENT_TEST_TAG, useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
            .top
        val contentBottom = boundsOfText(subtitle).bottom
        val topGap = contentTop - paneBounds.top
        val bottomGap = paneBounds.bottom - contentBottom
        val gapMessage = "pane=$paneBounds, contentTop=$contentTop, " +
            "contentBottom=$contentBottom, topGap=${topGap.value}, " +
            "bottomGap=${bottomGap.value}"
        assertTrue(
            "at 100% text the empty pane content must stay inside the pane ($gapMessage)",
            topGap.value >= 0f && bottomGap.value >= 0f
        )
        // Centre vs top alignment differs by the free vertical space (~28-45dp at this size), so
        // a 2dp gap tolerance covers only the 1px rounding at density 0.5 (1px = 2dp).
        assertTrue(
            "at 100% text the empty pane content must be vertically centred in the pane " +
                "($gapMessage)",
            abs((topGap - bottomGap).value) <= 2f
        )
    }

    @Suppress("DEPRECATION")
    private fun withActivityResources(
        fontScaleValue: Float,
        densityScale: Float?,
        block: () -> Unit
    ) {
        val resources = composeRule.activity.resources
        val originalConfiguration = Configuration(resources.configuration)
        val originalMetrics = DisplayMetrics().apply { setTo(resources.displayMetrics) }
        val overrideConfiguration = Configuration(originalConfiguration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
            fontScale = fontScaleValue
            if (densityScale != null) {
                densityDpi = (densityScale * 160f).toInt()
                val widthDp = (originalMetrics.widthPixels / densityScale).toInt()
                val heightDp = (originalMetrics.heightPixels / densityScale).toInt()
                screenWidthDp = widthDp
                screenHeightDp = heightDp
                smallestScreenWidthDp = minOf(widthDp, heightDp)
            }
        }
        val overrideMetrics = DisplayMetrics().apply {
            setTo(originalMetrics)
            if (densityScale != null) {
                densityDpi = (densityScale * 160f).toInt()
                density = densityScale
            }
            scaledDensity = density * fontScaleValue
        }
        resources.updateConfiguration(overrideConfiguration, overrideMetrics)
        try {
            block()
        } finally {
            resources.updateConfiguration(originalConfiguration, originalMetrics)
        }
    }

    private fun reveal(matcher: SemanticsMatcher) {
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(matcher)
        composeRule.waitForIdle()
    }

    private fun boundsOf(matcher: SemanticsMatcher): DpRect =
        composeRule.onNode(matcher).getUnclippedBoundsInRoot()

    private fun boundsOfText(text: String): DpRect =
        composeRule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun textLayout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        assertTrue("no text layout exposed for \"$text\"", layouts.isNotEmpty())
        return layouts.first()
    }

    private fun assertInside(label: String, inner: DpRect, outer: DpRect) {
        assertTrue(
            "$label must stay inside its container (inner=$inner, outer=$outer)",
            inner.left.value >= outer.left.value - 1f &&
                inner.right.value <= outer.right.value + 1f &&
                inner.top.value >= outer.top.value - 1f &&
                inner.bottom.value <= outer.bottom.value + 1f
        )
    }

    private companion object {
        const val ROOT_TAG = "detail_large_text_root"
        const val EMPTY_PANE_TEST_TAG = "detail_empty_pane_root"
    }
}
