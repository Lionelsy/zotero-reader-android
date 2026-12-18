package io.github.lionelsy.zoteroreader.ui.settings

import android.content.res.Configuration
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.ui.MainScreen
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.ui.theme.LocalDarkTheme
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Settings theme selector is wired through the real [MainScreen] to
 * [MainViewModel.setThemeMode], which updates the settings snapshot immediately, changes
 * [LocalDarkTheme] on the same frame and persists the choice in ordinary preferences so a new
 * process reads it back. The app's preferences are replaced with an in-memory store so the test
 * never touches the real device preferences.
 */
@RunWith(AndroidJUnit4::class)
class SettingsThemeWiringInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    /** The app's dependency graph with only the preferences replaced. */
    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val prefs: AppPreferences
    ) : AppDependencies by app

    private fun labelRes(mode: ThemeMode): Int = when (mode) {
        ThemeMode.SYSTEM -> R.string.settings_theme_follow_system
        ThemeMode.LIGHT -> R.string.settings_theme_light
        ThemeMode.DARK -> R.string.settings_theme_dark
    }

    private fun optionMatcher(label: String) =
        hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)

    @Test
    fun selectingAThemeUpdatesTheAppThemeAndPersistsInGeneralPreferences() {
        val store = InMemoryGeneralPrefsStore()
        val strings = ResourceAppStrings(app.resources)
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)
        prefs.pdfNightInvert = true
        val viewModel = MainViewModel(Dependencies(app, prefs), app)
        val publishedDark = mutableStateOf<Boolean?>(null)
        val configuredSystemDark = mutableStateOf<Boolean?>(null)
        try {
            composeRule.setContent {
                val settings by viewModel.settings.collectAsStateWithLifecycle()
                ZoteroStudyTheme(themeMode = settings.themeMode) {
                    val configuration = LocalConfiguration.current
                    configuredSystemDark.value =
                        (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                            Configuration.UI_MODE_NIGHT_YES
                    publishedDark.value = LocalDarkTheme.current
                    MainScreen(
                        viewModel = viewModel,
                        windowWidthSizeClass = WindowWidthSizeClass.Compact
                    )
                }
            }
            composeRule.waitForIdle()
            assertEquals(ThemeMode.SYSTEM, viewModel.settings.value.themeMode)
            assertTrue(prefs.pdfNightInvert)
            assertTrue(viewModel.settings.value.pdfNightInvert)

            composeRule.runOnIdle { viewModel.openSettings() }
            composeRule.waitForIdle()

            val settingsPaneTitle = app.getString(R.string.viewmodel_pane_title_settings)
            val boundaryMatcher =
                SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, settingsPaneTitle)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(boundaryMatcher).fetchSemanticsNodes().isNotEmpty()
            }
            val boundaryConfig = composeRule.onNode(boundaryMatcher).fetchSemanticsNode().config
            assertEquals(settingsPaneTitle, boundaryConfig[SemanticsProperties.PaneTitle])
            assertEquals(true, boundaryConfig[SemanticsProperties.IsTraversalGroup])
            val listSearchDescriptions = listOf(
                app.getString(R.string.sidebar_list_search_accessibility_items),
                app.getString(R.string.sidebar_list_search_accessibility_notes)
            )
            for (description in listSearchDescriptions) {
                assertTrue(
                    "the workspace list search must leave the semantics tree while Settings is open",
                    composeRule.onAllNodesWithContentDescription(description)
                        .fetchSemanticsNodes()
                        .isEmpty()
                )
            }

            val title = app.getString(R.string.settings_theme_title)
            listOf(ThemeMode.LIGHT, ThemeMode.DARK, ThemeMode.SYSTEM, ThemeMode.LIGHT)
                .forEach { expected ->
                    val label = app.getString(labelRes(expected))
                    val row = hasText(title) and hasClickAction()
                    composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(row)
                    composeRule.onNode(row).performClick()
                    composeRule.waitForIdle()
                    composeRule.onNode(optionMatcher(label)).performClick()
                    composeRule.waitForIdle()

                    assertEquals(expected, viewModel.settings.value.themeMode)
                    assertEquals(expected, prefs.themeMode)
                    assertEquals(expected.name, store.getString("theme_mode"))
                    assertTrue(
                        "PDF night invert stays independent of ${expected.name}",
                        prefs.pdfNightInvert
                    )
                    assertTrue(viewModel.settings.value.pdfNightInvert)
                    when (expected) {
                        ThemeMode.LIGHT -> assertEquals(
                            "Light must apply immediately, regardless of the system",
                            false,
                            publishedDark.value
                        )
                        ThemeMode.DARK -> assertEquals(
                            "Dark must apply immediately, regardless of the system",
                            true,
                            publishedDark.value
                        )
                        ThemeMode.SYSTEM -> assertEquals(
                            "Follow system must resolve from the configuration's night flag",
                            configuredSystemDark.value,
                            publishedDark.value
                        )
                    }

                    val restored = AppPreferences.createForTesting(
                        generalStore = store,
                        strings = strings
                    )
                    assertEquals(
                        "the selected theme must be read back on the next launch",
                        expected,
                        restored.themeMode
                    )
                    assertEquals(expected, restored.settingsFlow.value.themeMode)
                    assertTrue(restored.pdfNightInvert)
                    assertTrue(restored.settingsFlow.value.pdfNightInvert)
                }
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
