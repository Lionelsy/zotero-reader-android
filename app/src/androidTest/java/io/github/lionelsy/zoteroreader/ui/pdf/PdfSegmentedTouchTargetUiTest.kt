package io.github.lionelsy.zoteroreader.ui.pdf

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ViewColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented checks that the PDF reader's segmented controls keep a 48dp touch target even when
 * their labels are short: the Original/Bilingual capsule at the smallest system font scale, a
 * one-character note chip in the split pane, and an icon-only mode toggle without a label.
 *
 * The controls render directly with the reader's own colours and callbacks so the test pins the
 * measured bounds, the selected state and the click wiring without opening a PDF document.
 */
@RunWith(AndroidJUnit4::class)
class PdfSegmentedTouchTargetUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private val chineseContext: Context by lazy {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.SIMPLIFIED_CHINESE))
        }
        app.createConfigurationContext(configuration)
    }

    private val accentColor = Color(0xFF1F3A5F)
    private val inactiveTextColor = Color(0xFF3D3933)

    @Test
    fun theBilingualCapsuleSegmentsClearTheMinimumTouchTargetAtSmallFontScale() {
        val bilingualLabel = chineseContext.getString(R.string.reader_pdf_viewer_bilingual_capsule)
        var originalClicks = 0
        var bilingualClicks = 0

        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale = 0.85f)
            ) {
                ZoteroStudyTheme(darkTheme = false) {
                    Row {
                        CapsuleSegment(
                            label = "PDF",
                            selected = false,
                            isLoading = false,
                            activeBg = accentColor,
                            activeTextColor = Color.White,
                            inactiveTextColor = inactiveTextColor,
                            onClick = { originalClicks++ }
                        )
                        CapsuleSegment(
                            label = bilingualLabel,
                            selected = true,
                            isLoading = false,
                            activeBg = Color(0xFFB8860B),
                            activeTextColor = Color.Black,
                            inactiveTextColor = inactiveTextColor,
                            onClick = { bilingualClicks++ }
                        )
                    }
                }
            }
        }

        composeRule
            .onNodeWithText("PDF")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assertIsNotSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            .performClick()
        composeRule
            .onNodeWithText(bilingualLabel)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            .performClick()
        composeRule.runOnIdle {
            assertEquals("the original segment must keep its callback", 1, originalClicks)
            assertEquals("the bilingual segment must keep its callback", 1, bilingualClicks)
        }
    }

    @Test
    fun theShortSplitPaneNoteChipsClearTheMinimumTouchTarget() {
        val notesTabLabel = app.getString(R.string.reader_pdf_viewer_notes_tab_with_count, 3)
        var shortClicks = 0
        var notesClicks = 0

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                Row {
                    SplitPaneTabChip(
                        label = "A",
                        selected = true,
                        nightInvert = false,
                        accentColor = accentColor,
                        onClick = { shortClicks++ }
                    )
                    SplitPaneTabChip(
                        label = notesTabLabel,
                        selected = false,
                        nightInvert = false,
                        accentColor = accentColor,
                        onClick = { notesClicks++ }
                    )
                }
            }
        }

        composeRule
            .onNodeWithText("A")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            .performClick()
        composeRule
            .onNodeWithText(notesTabLabel)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assertIsNotSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            .performClick()
        composeRule.runOnIdle {
            assertEquals("the short note chip must keep its callback", 1, shortClicks)
            assertEquals("the notes tab must keep its callback", 1, notesClicks)
        }
    }

    @Test
    fun theIconOnlyModeTogglesClearTheMinimumTouchTarget() {
        val twoPageDescription = app.getString(R.string.reader_pdf_viewer_toggle_two_page)
        val splitNotesDescription = app.getString(R.string.reader_pdf_viewer_toggle_split_notes)
        var clicks = 0
        var activeClicks = 0

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                Row {
                    ToolbarModeToggleButton(
                        active = false,
                        icon = Icons.Rounded.ViewColumn,
                        label = null,
                        contentDescription = twoPageDescription,
                        nightInvert = false,
                        accentColor = accentColor,
                        onClick = { clicks++ }
                    )
                    ToolbarModeToggleButton(
                        active = true,
                        icon = Icons.Rounded.ViewColumn,
                        label = null,
                        contentDescription = splitNotesDescription,
                        nightInvert = false,
                        accentColor = accentColor,
                        onClick = { activeClicks++ }
                    )
                }
            }
        }

        composeRule
            .onNodeWithContentDescription(twoPageDescription)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assertIsNotSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        composeRule
            .onNodeWithContentDescription(splitNotesDescription)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .performClick()
        composeRule.runOnIdle {
            assertEquals("the icon-only toggle must keep its callback", 1, clicks)
            assertEquals("the active toggle must keep its callback", 1, activeClicks)
        }
    }
}
