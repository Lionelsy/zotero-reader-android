package io.github.lionelsy.zoteroreader.ui.theme

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.ui.pdf.PdfSystemBarAppearanceEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented checks that [ZoteroStudyTheme] is the single source of the app's light/dark flag
 * and that the PDF reader restores the system-bar icons from that flag, not from the system.
 */
@RunWith(AndroidJUnit4::class)
class LocalDarkThemeUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun zoteroStudyThemePublishesItsDarkThemeThroughLocalDarkTheme() {
        val darkTheme = mutableStateOf(false)
        val published = mutableStateOf<Boolean?>(null)

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = darkTheme.value) {
                published.value = LocalDarkTheme.current
            }
        }
        composeRule.waitForIdle()
        assertEquals(false, published.value)

        composeRule.runOnIdle { darkTheme.value = true }
        composeRule.waitForIdle()
        assertEquals(true, published.value)

        composeRule.runOnIdle { darkTheme.value = false }
        composeRule.waitForIdle()
        assertEquals(false, published.value)
    }

    private fun configurationWithNight(night: Boolean): Configuration =
        Configuration(composeRule.activity.resources.configuration).apply {
            val nightMode = if (night) {
                Configuration.UI_MODE_NIGHT_YES
            } else {
                Configuration.UI_MODE_NIGHT_NO
            }
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
        }

    @Test
    fun themeModeResolvesIntoLocalDarkTheme() {
        val mode = mutableStateOf(ThemeMode.LIGHT)
        val configuration = mutableStateOf(configurationWithNight(night = true))
        val published = mutableStateOf<Boolean?>(null)
        val background = mutableStateOf<Color?>(null)
        val extended = mutableStateOf<StudyExtendedColors?>(null)
        val activity = composeRule.activity

        composeRule.setContent {
            CompositionLocalProvider(LocalConfiguration provides configuration.value) {
                ZoteroStudyTheme(themeMode = mode.value) {
                    AppSystemBarAppearanceEffect()
                    published.value = LocalDarkTheme.current
                    background.value = MaterialTheme.colorScheme.background
                    extended.value = ZoteroStudyTheme.extendedColors
                }
            }
        }
        composeRule.waitForIdle()
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)

        // LIGHT stays light even when the device configuration is dark.
        assertEquals(false, published.value)
        assertEquals(PaperBackground, background.value)
        assertEquals(LightStudyExtendedColors, extended.value)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        // DARK stays dark even when the device configuration is light.
        composeRule.runOnIdle {
            configuration.value = configurationWithNight(night = false)
            mode.value = ThemeMode.DARK
        }
        composeRule.waitForIdle()
        assertEquals(true, published.value)
        assertEquals(GraphiteBackground, background.value)
        assertEquals(DarkStudyExtendedColors, extended.value)
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // SYSTEM follows configuration updates while the composition stays alive.
        composeRule.runOnIdle { mode.value = ThemeMode.SYSTEM }
        composeRule.waitForIdle()
        assertEquals(false, published.value)
        assertEquals(PaperBackground, background.value)
        assertEquals(LightStudyExtendedColors, extended.value)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        composeRule.runOnIdle { configuration.value = configurationWithNight(night = true) }
        composeRule.waitForIdle()
        assertEquals(true, published.value)
        assertEquals(GraphiteBackground, background.value)
        assertEquals(DarkStudyExtendedColors, extended.value)
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        composeRule.runOnIdle { configuration.value = configurationWithNight(night = false) }
        composeRule.waitForIdle()
        assertEquals(false, published.value)
        assertEquals(PaperBackground, background.value)
        assertEquals(LightStudyExtendedColors, extended.value)
        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)
    }

    @Test
    fun pdfReaderRestoresSystemBarsFromLocalDarkThemeInsteadOfSystemTheme() {
        val activity = composeRule.activity
        val systemDark = (activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val appDark = !systemDark
        val nightInvert = mutableStateOf(false)
        val effectVisible = mutableStateOf(true)

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = appDark) {
                if (effectVisible.value) {
                    PdfSystemBarAppearanceEffect(nightInvert = nightInvert.value)
                }
            }
        }
        composeRule.waitForIdle()
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)

        assertTrue(controller.isAppearanceLightStatusBars)
        assertTrue(controller.isAppearanceLightNavigationBars)

        composeRule.runOnIdle { nightInvert.value = true }
        composeRule.waitForIdle()
        assertFalse(controller.isAppearanceLightStatusBars)
        assertFalse(controller.isAppearanceLightNavigationBars)

        // Make the visible-reader appearance match what restoring from the system would set,
        // while the LocalDarkTheme restore value is its opposite. This keeps the final assertion
        // able to catch a regression back to `!isSystemInDarkTheme()`.
        val oldSystemRestore = !systemDark
        composeRule.runOnIdle { nightInvert.value = systemDark }
        composeRule.waitForIdle()
        assertEquals(oldSystemRestore, controller.isAppearanceLightStatusBars)
        assertEquals(oldSystemRestore, controller.isAppearanceLightNavigationBars)

        composeRule.runOnIdle { effectVisible.value = false }
        composeRule.waitForIdle()
        val expectedRestore = !appDark
        assertEquals(systemDark, expectedRestore)
        assertEquals(expectedRestore, controller.isAppearanceLightStatusBars)
        assertEquals(expectedRestore, controller.isAppearanceLightNavigationBars)
    }
}
