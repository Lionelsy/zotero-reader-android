package io.github.lionelsy.zoteroreader.ui.theme

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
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

    @Test
    fun themeModeResolvesIntoLocalDarkTheme() {
        val mode = mutableStateOf(ThemeMode.LIGHT)
        val published = mutableStateOf<Boolean?>(null)
        val activity = composeRule.activity
        val systemDark = (activity.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        composeRule.setContent {
            ZoteroStudyTheme(themeMode = mode.value) {
                published.value = LocalDarkTheme.current
            }
        }
        composeRule.waitForIdle()
        assertEquals(false, published.value)

        composeRule.runOnIdle { mode.value = ThemeMode.DARK }
        composeRule.waitForIdle()
        assertEquals(true, published.value)

        composeRule.runOnIdle { mode.value = ThemeMode.SYSTEM }
        composeRule.waitForIdle()
        assertEquals(systemDark, published.value)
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
