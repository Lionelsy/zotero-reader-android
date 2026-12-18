package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.ui.assertTextNotClipped
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rendered check for the PDF error card's secondary actions at 200% text on a 360dp phone.
 *
 * The actions wrap through a FlowRow: each button keeps the full card width, so its label stays on
 * one line and buttons that do not fit share the line break instead of squeezing the last one.
 * At normal text both actions fit on one centred row. The callbacks keep their bindings in both
 * layouts.
 */
@RunWith(AndroidJUnit4::class)
class PdfErrorCardUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun bounds(matcher: SemanticsMatcher): DpRect =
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

    private fun buttonMatcher(label: String): SemanticsMatcher =
        hasText(label) and hasClickAction()

    private fun assertSingleLineUnclipped(label: String) {
        val layout = textLayout(label)
        assertEquals("\"$label\" must stay on one line", 1, layout.lineCount)
        assertTextNotClipped(layout, "\"$label\" must not be clipped or ellipsized")
    }

    private fun assertGroupCentered(
        root: DpRect,
        first: DpRect,
        second: DpRect,
        message: String
    ) {
        val rootCenter = (root.left.value + root.right.value) / 2f
        val groupLeft = minOf(first.left.value, second.left.value)
        val groupRight = maxOf(first.right.value, second.right.value)
        val groupCenter = (groupLeft + groupRight) / 2f
        assertTrue(
            "$message (group centre=$groupCenter, root centre=$rootCenter)",
            abs(groupCenter - rootCenter) <= 2f
        )
    }

    @Test
    fun errorCardSecondaryActionsWrapInsteadOfSqueezing() {
        val title = app.getString(R.string.reader_pdf_error_incomplete_title)
        val detail = app.getString(R.string.reader_pdf_error_incomplete_detail)
        val retryLabel = app.getString(R.string.reader_pdf_viewer_error_retry_open_secondary)
        val externalLabel = app.getString(R.string.reader_pdf_viewer_error_open_external_secondary)
        val fontScale = mutableStateOf(2f)
        var retryClicks = 0
        var externalClicks = 0

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 0.5f, fontScale = fontScale.value)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(360.dp)
                            .requiredHeight(800.dp)
                            .testTag(ROOT_TAG)
                    ) {
                        PdfErrorOverlay(
                            presentation = PdfErrorPresentation(
                                title = title,
                                detail = detail,
                                primaryAction = PdfErrorPrimaryAction.REDOWNLOAD,
                                showRetryOpen = true,
                                showRedownload = true,
                                showOpenExternal = true
                            ),
                            nightInvert = false,
                            onRetryOpen = { retryClicks++ },
                            onRedownload = {},
                            onOpenExternal = { externalClicks++ }
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val retryButton = buttonMatcher(retryLabel)
        val externalButton = buttonMatcher(externalLabel)
        val retryText = boundsOfText(retryLabel)
        val externalText = boundsOfText(externalLabel)

        // 200% text on 360dp: the two secondary actions must wrap onto their own lines.
        assertSingleLineUnclipped(retryLabel)
        assertSingleLineUnclipped(externalLabel)
        assertTrue(
            "the second action must move below the first at 200% text " +
                "(retry text=$retryText, external text=$externalText)",
            externalText.top.value >= retryText.bottom.value - 1f
        )
        val retryBounds = bounds(retryButton)
        val externalBounds = bounds(externalButton)
        val root = composeRule.onNodeWithTag(ROOT_TAG).getUnclippedBoundsInRoot()
        assertGroupCentered(root, retryBounds, externalBounds, "each wrapped line must be centred")
        assertTrue(
            "the wrapped first line must be centred in the card",
            abs(retryText.left.value + retryText.right.value - (root.left.value + root.right.value)) <= 4f
        )
        assertTrue(
            "the wrapped second line must be centred in the card",
            abs(externalText.left.value + externalText.right.value - (root.left.value + root.right.value)) <= 4f
        )

        composeRule.onNode(retryButton).performClick()
        composeRule.onNode(externalButton).performClick()
        composeRule.runOnIdle {
            assertEquals("retry open must reach its callback once", 1, retryClicks)
            assertEquals("open externally must reach its callback once", 1, externalClicks)
        }

        // Back at 100% text the same actions share one centred row.
        composeRule.runOnIdle { fontScale.value = 1f }
        composeRule.waitForIdle()

        val retryTextNormal = boundsOfText(retryLabel)
        val externalTextNormal = boundsOfText(externalLabel)
        assertSingleLineUnclipped(retryLabel)
        assertSingleLineUnclipped(externalLabel)
        assertTrue(
            "the two actions must share one row at 100% text " +
                "(retry=$retryTextNormal, external=$externalTextNormal)",
            externalTextNormal.top.value < retryTextNormal.bottom.value &&
                retryTextNormal.top.value < externalTextNormal.bottom.value
        )
        assertTrue(
            "the second action must sit to the right of the first",
            externalTextNormal.left.value >= retryTextNormal.right.value - 1f
        )
        val retryBoundsNormal = bounds(retryButton)
        val externalBoundsNormal = bounds(externalButton)
        assertGroupCentered(
            root,
            retryBoundsNormal,
            externalBoundsNormal,
            "the single row must be centred"
        )
    }

    private companion object {
        const val ROOT_TAG = "pdf_error_card_root"
    }
}
