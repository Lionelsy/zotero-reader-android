package io.github.lionelsy.zoteroreader.ui.settings

import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.ui.MainScreen
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Guards the real Settings reader-comfort card's tint tiles, defaults, persistence and
 * bidirectional night-switch linkage through MainScreen and MainViewModel.
 *
 * Every case drives the real [MainScreen] and [MainViewModel] with in-memory preferences, so a
 * missing tile, switch tag, 48dp target or selected/radio semantics, a missing MainScreen
 * callback wiring, or a preference setter that does not persist or emit a snapshot fails the
 * matching assertion or times out.
 */
@RunWith(AndroidJUnit4::class)
class SettingsReaderComfortUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()
    private val strings = ResourceAppStrings(app.resources)

    /** The app's dependency graph with only the preferences replaced. */
    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val prefs: AppPreferences
    ) : AppDependencies by app

    private fun reveal(tag: String) {
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(tag))
        composeRule.waitForIdle()
        composeRule.onNodeWithTag(tag).performScrollTo()
        composeRule.waitForIdle()
    }

    private fun renderAndOpenSettings(viewModel: MainViewModel, darkTheme: Boolean) {
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = darkTheme) {
                MainScreen(
                    viewModel = viewModel,
                    windowWidthSizeClass = WindowWidthSizeClass.Compact
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle { viewModel.openSettings() }
        composeRule.waitForIdle()
        val settingsPaneTitle = app.getString(R.string.viewmodel_pane_title_settings)
        val boundaryMatcher =
            SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, settingsPaneTitle)
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            composeRule.onAllNodes(boundaryMatcher).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
    }

    private fun newPrefs(store: InMemoryGeneralPrefsStore): AppPreferences =
        AppPreferences.createForTesting(generalStore = store, strings = strings)

    /**
     * Material3's Switch draws a 52x32dp track, so the tagged node's layout bounds are 32dp high
     * even though the Switch reserves the 48dp minimum interactive target. Assert the touch target
     * that users and accessibility services get rather than the track's layout bounds.
     */
    private fun SemanticsNodeInteraction.assertTouchTargetAtLeast48Dp(): SemanticsNodeInteraction {
        val node = fetchSemanticsNode("Failed to read the touch target of $this")
        val density = node.layoutInfo.density
        val bounds = node.touchBoundsInRoot
        val widthDp = with(density) { (bounds.right - bounds.left).toDp().value }
        val heightDp = with(density) { (bounds.bottom - bounds.top).toDp().value }
        assertTrue(
            "Touch target must be at least 48dp x 48dp but was ${widthDp}dp x ${heightDp}dp",
            widthDp >= 47.5f && heightDp >= 47.5f
        )
        return this
    }

    @Test
    fun paperTintTilesExposeRadioSelection48DpTargetsAndPersistThroughMainScreen() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)
        prefs.pdfPaperTint = PdfPaperTint.WARM_PAPER
        prefs.pdfNightInvert = false
        val viewModel = MainViewModel(Dependencies(app, prefs), app)
        try {
            renderAndOpenSettings(viewModel, darkTheme = false)

            val tags = listOf(
                "settings_paper_tint_original_white",
                "settings_paper_tint_warm_paper",
                "settings_paper_tint_soft_gray",
                "settings_paper_tint_night"
            )
            for (tag in tags) {
                reveal(tag)
                composeRule.onNodeWithTag(tag)
                    .assertIsDisplayed()
                    .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
                    .assertWidthIsAtLeast(48.dp)
                    .assertHeightIsAtLeast(48.dp)
            }
            composeRule.onNodeWithTag("settings_paper_tint_warm_paper").assertIsSelected()
            composeRule.onNodeWithTag("settings_paper_tint_original_white").assertIsNotSelected()
            composeRule.onNodeWithTag("settings_paper_tint_soft_gray").assertIsNotSelected()
            composeRule.onNodeWithTag("settings_paper_tint_night").assertIsNotSelected()

            reveal("settings_paper_tint_original_white")
            composeRule.onNodeWithTag("settings_paper_tint_original_white").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfPaperTint == PdfPaperTint.ORIGINAL_WHITE &&
                    viewModel.settings.value.pdfPaperTint == PdfPaperTint.ORIGINAL_WHITE &&
                    prefs.pdfNightInvert == false
            }
            reveal("settings_paper_tint_original_white")
            composeRule.onNodeWithTag("settings_paper_tint_original_white").assertIsSelected()
            composeRule.onNodeWithTag("settings_paper_tint_warm_paper").assertIsNotSelected()

            reveal("settings_paper_tint_night")
            composeRule.onNodeWithTag("settings_paper_tint_night").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfPaperTint == PdfPaperTint.NIGHT &&
                    viewModel.settings.value.pdfPaperTint == PdfPaperTint.NIGHT &&
                    prefs.pdfNightInvert == true
            }
            reveal("settings_paper_tint_night")
            composeRule.onNodeWithTag("settings_paper_tint_night").assertIsSelected()
            composeRule.onNodeWithTag("settings_paper_tint_warm_paper").assertIsNotSelected()

            val restored = newPrefs(store)
            assertEquals(PdfPaperTint.NIGHT, restored.pdfPaperTint)
            assertEquals(PdfPaperTint.NIGHT, restored.settingsFlow.value.pdfPaperTint)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun nightSwitchAndPaperTintsStayInSyncFromAMismatchedInitialStateThroughMainScreen() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)
        // Raw and effective state differ on a fresh dark-theme install: no tint is stored and the
        // legacy flag is false, while the effective paper is night. Do not call the setters here.
        assertNull(prefs.pdfPaperTint)
        assertFalse(prefs.pdfNightInvert)
        val viewModel = MainViewModel(Dependencies(app, prefs), app)
        try {
            renderAndOpenSettings(viewModel, darkTheme = true)

            reveal("settings_paper_tint_night")
            composeRule.onNodeWithTag("settings_paper_tint_night").assertIsSelected()

            reveal("settings_night_invert")
            composeRule.onNodeWithTag("settings_night_invert")
                .assertIsDisplayed()
                .assertIsOn()
                .assertTouchTargetAtLeast48Dp()
            composeRule.runOnIdle {
                assertFalse(prefs.pdfNightInvert)
                assertFalse(viewModel.settings.value.pdfNightInvert)
            }

            // Turning the legacy night switch off on a fresh dark-theme install restores the
            // default light paper and keeps both stored fields coherent.
            reveal("settings_night_invert")
            composeRule.onNodeWithTag("settings_night_invert").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfNightInvert == false && prefs.pdfPaperTint == PdfPaperTint.WARM_PAPER
            }
            reveal("settings_paper_tint_warm_paper")
            composeRule.onNodeWithTag("settings_paper_tint_warm_paper").assertIsSelected()
            reveal("settings_night_invert")
            composeRule.onNodeWithTag("settings_night_invert").assertIsOff()

            reveal("settings_paper_tint_soft_gray")
            composeRule.onNodeWithTag("settings_paper_tint_soft_gray").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfPaperTint == PdfPaperTint.SOFT_GRAY && prefs.pdfNightInvert == false
            }
            reveal("settings_night_invert")
            composeRule.onNodeWithTag("settings_night_invert").assertIsOff()

            reveal("settings_paper_tint_night")
            composeRule.onNodeWithTag("settings_paper_tint_night").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfPaperTint == PdfPaperTint.NIGHT && prefs.pdfNightInvert == true
            }
            reveal("settings_night_invert")
            composeRule.onNodeWithTag("settings_night_invert")
                .assertIsOn()
                .assertTouchTargetAtLeast48Dp()
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun keepScreenOnAndSmartFitSwitchesStartInTheirDefaultsAndPersistThroughMainScreen() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)
        assertFalse(prefs.pdfKeepScreenOn)
        assertTrue(prefs.pdfSmartFitEnabled)
        val viewModel = MainViewModel(Dependencies(app, prefs), app)
        try {
            renderAndOpenSettings(viewModel, darkTheme = false)

            reveal("settings_keep_screen_on")
            composeRule.onNodeWithTag("settings_keep_screen_on")
                .assertIsDisplayed()
                .assertIsOff()
                .assertTouchTargetAtLeast48Dp()

            reveal("settings_smart_fit")
            composeRule.onNodeWithTag("settings_smart_fit")
                .assertIsDisplayed()
                .assertIsOn()
                .assertTouchTargetAtLeast48Dp()

            reveal("settings_smart_fit")
            composeRule.onNodeWithTag("settings_smart_fit").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfSmartFitEnabled == false &&
                    viewModel.settings.value.pdfSmartFitEnabled == false
            }
            reveal("settings_smart_fit")
            composeRule.onNodeWithTag("settings_smart_fit").assertIsOff()

            reveal("settings_keep_screen_on")
            composeRule.onNodeWithTag("settings_keep_screen_on").performClick()
            composeRule.waitUntil(timeoutMillis = 10_000L) {
                prefs.pdfKeepScreenOn == true &&
                    viewModel.settings.value.pdfKeepScreenOn == true
            }
            reveal("settings_keep_screen_on")
            composeRule.onNodeWithTag("settings_keep_screen_on").assertIsOn()

            val restored = newPrefs(store)
            assertTrue(restored.pdfKeepScreenOn)
            assertFalse(restored.pdfSmartFitEnabled)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
