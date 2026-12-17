package io.github.lionelsy.zoteroreader.ui.settings

import android.content.res.Configuration
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import io.github.lionelsy.zoteroreader.ui.theme.LocalDarkTheme
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Settings theme row: a 48dp button showing the current mode, opening a radio dialog with the
 * three supported modes. Choosing a mode applies immediately through the callback and the theme
 * (so [LocalDarkTheme] changes on the same frame); cancelling keeps the current mode.
 */
@RunWith(AndroidJUnit4::class)
class SettingsThemeUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun text(resId: Int): String = app.getString(resId)

    private fun snapshot(themeMode: ThemeMode) = AppSettingsSnapshot(
        zoteroUserId = "1000000",
        zoteroUsername = "sample-user",
        hasZoteroApiKey = false,
        maskedZoteroApiKey = "",
        zoteroReadOnlyVerified = false,
        oneDriveClientId = null,
        oneDriveBasePath = "ZoteroOneDrive",
        localStorageMirrorPath = "",
        oneDriveAccountEmail = null,
        oneDriveAccountDisplayName = null,
        hasOneDriveToken = false,
        cacheLimitBytes = 512L * 1024L * 1024L,
        showAutoTags = false,
        pdfNightInvert = false,
        isSecureStorageAvailable = true,
        secureStorageError = null,
        themeMode = themeMode
    )

    private fun rowMatcher(title: String) = hasText(title) and hasClickAction()

    private fun optionMatcher(label: String) =
        hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)

    @Test
    fun themeRowShowsTheCurrentModeAndSelectingAnOptionAppliesImmediately() {
        val title = text(R.string.settings_theme_title)
        val followSystem = text(R.string.settings_theme_follow_system)
        val light = text(R.string.settings_theme_light)
        val dark = text(R.string.settings_theme_dark)

        val snapshotState = mutableStateOf(snapshot(ThemeMode.SYSTEM))
        val publishedDark = mutableStateOf<Boolean?>(null)
        val configuredSystemDark = mutableStateOf<Boolean?>(null)

        composeRule.setContent {
            ZoteroStudyTheme(themeMode = snapshotState.value.themeMode) {
                val configuration = LocalConfiguration.current
                configuredSystemDark.value =
                    (configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                        Configuration.UI_MODE_NIGHT_YES
                publishedDark.value = LocalDarkTheme.current
                SettingsScreen(
                    settings = snapshotState.value,
                    syncProgress = SyncProgress(),
                    syncState = null,
                    oneDriveAccount = OneDriveAccountInfo(),
                    cacheStats = CacheStats(),
                    keyValidationState = ZoteroKeyValidationUiState.Idle,
                    onBack = {},
                    onValidateAndSaveZoteroKey = {},
                    onSyncIncremental = {},
                    onSyncFull = {},
                    onSaveOneDriveConfig = { _, _, _ -> },
                    onSignInOneDrive = {},
                    onSignOutOneDrive = {},
                    onToggleShowAutoTags = {},
                    onTogglePdfNightInvert = {},
                    onUpdateCacheLimit = {},
                    onClearAllPdfCache = {},
                    onClearAllCredentials = {},
                    onCopyFeedback = {},
                    onSelectThemeMode = { mode ->
                        snapshotState.value = snapshotState.value.copy(themeMode = mode)
                    }
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(ThemeMode.SYSTEM, snapshotState.value.themeMode)

        val row = rowMatcher(title)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(row)
        composeRule.onNode(row)
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assert(hasText(followSystem))
        assertEquals(configuredSystemDark.value, publishedDark.value)

        composeRule.onNode(row).performClick()
        composeRule.waitForIdle()

        listOf(followSystem, light, dark).forEach { label ->
            composeRule.onNode(optionMatcher(label))
                .assertIsDisplayed()
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        }
        composeRule.onNode(optionMatcher(followSystem)).assertIsSelected()
        composeRule.onNode(optionMatcher(light)).assertIsNotSelected()
        composeRule.onNode(optionMatcher(dark)).assertIsNotSelected()

        composeRule.onNode(optionMatcher(light)).performClick()
        composeRule.waitForIdle()
        assertEquals(ThemeMode.LIGHT, snapshotState.value.themeMode)
        assertEquals(
            "Light must apply immediately, regardless of the system",
            false,
            publishedDark.value
        )
        listOf(followSystem, light, dark).forEach { label ->
            composeRule.onNode(optionMatcher(label)).assertDoesNotExist()
        }
        composeRule.onNode(hasText(title) and hasText(light) and hasClickAction())
            .assertIsDisplayed()

        composeRule.onNode(hasText(title) and hasText(light) and hasClickAction()).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(optionMatcher(dark)).performClick()
        composeRule.waitForIdle()
        assertEquals(ThemeMode.DARK, snapshotState.value.themeMode)
        assertEquals(
            "Dark must apply immediately, regardless of the system",
            true,
            publishedDark.value
        )
        listOf(followSystem, light, dark).forEach { label ->
            composeRule.onNode(optionMatcher(label)).assertDoesNotExist()
        }
        composeRule.onNode(hasText(title) and hasText(dark) and hasClickAction())
            .assertIsDisplayed()

        composeRule.onNode(hasText(title) and hasText(dark) and hasClickAction()).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(optionMatcher(followSystem)).performClick()
        composeRule.waitForIdle()
        assertEquals(ThemeMode.SYSTEM, snapshotState.value.themeMode)
        val systemDark = configuredSystemDark.value
        assertEquals(
            "Follow system must resolve from the configuration's night flag",
            systemDark,
            publishedDark.value
        )
        listOf(followSystem, light, dark).forEach { label ->
            composeRule.onNode(optionMatcher(label)).assertDoesNotExist()
        }
        composeRule.onNode(hasText(title) and hasText(followSystem) and hasClickAction())
            .assertIsDisplayed()
    }

    @Test
    fun themeDialogMarksTheCurrentModeAndCancelKeepsIt() {
        val title = text(R.string.settings_theme_title)
        val followSystem = text(R.string.settings_theme_follow_system)
        val light = text(R.string.settings_theme_light)
        val dark = text(R.string.settings_theme_dark)
        val cancel = text(R.string.settings_theme_cancel)

        val snapshotState = mutableStateOf(snapshot(ThemeMode.DARK))
        val selectedMode = mutableStateOf<ThemeMode?>(null)

        composeRule.setContent {
            ZoteroStudyTheme(themeMode = snapshotState.value.themeMode) {
                SettingsScreen(
                    settings = snapshotState.value,
                    syncProgress = SyncProgress(),
                    syncState = null,
                    oneDriveAccount = OneDriveAccountInfo(),
                    cacheStats = CacheStats(),
                    keyValidationState = ZoteroKeyValidationUiState.Idle,
                    onBack = {},
                    onValidateAndSaveZoteroKey = {},
                    onSyncIncremental = {},
                    onSyncFull = {},
                    onSaveOneDriveConfig = { _, _, _ -> },
                    onSignInOneDrive = {},
                    onSignOutOneDrive = {},
                    onToggleShowAutoTags = {},
                    onTogglePdfNightInvert = {},
                    onUpdateCacheLimit = {},
                    onClearAllPdfCache = {},
                    onClearAllCredentials = {},
                    onCopyFeedback = {},
                    onSelectThemeMode = { mode ->
                        selectedMode.value = mode
                        snapshotState.value = snapshotState.value.copy(themeMode = mode)
                    }
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(ThemeMode.DARK, snapshotState.value.themeMode)

        val row = rowMatcher(title)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(row)
        composeRule.onNode(row)
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .assert(hasText(dark))
        composeRule.onNode(row).performClick()
        composeRule.waitForIdle()

        listOf(followSystem, light, dark).forEach { label ->
            composeRule.onNode(optionMatcher(label))
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        }
        composeRule.onNode(optionMatcher(followSystem)).assertIsNotSelected()
        composeRule.onNode(optionMatcher(light)).assertIsNotSelected()
        composeRule.onNode(optionMatcher(dark)).assertIsSelected()

        composeRule.onNode(hasText(cancel) and hasClickAction()).performClick()
        composeRule.waitForIdle()

        assertNull("Cancel must not select a theme", selectedMode.value)
        assertEquals(ThemeMode.DARK, snapshotState.value.themeMode)
        listOf(followSystem, light, dark).forEach { label ->
            composeRule.onNode(optionMatcher(label)).assertDoesNotExist()
        }
        composeRule.onNode(hasText(title) and hasText(dark) and hasClickAction())
            .assertIsDisplayed()
    }
}
