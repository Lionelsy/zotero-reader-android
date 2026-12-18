package io.github.lionelsy.zoteroreader.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.UpdateCheckUiState
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented checks for the settings screen's heading and live-region semantics.
 *
 * The screen is one long list of cards; without headings a TalkBack user can only swipe through
 * every control to reach the card they want. Two results also change while the screen is open —
 * the update check and a failed config-backup step — and both must be re-read without the user
 * having to find the line again.
 */
@RunWith(AndroidJUnit4::class)
class SettingsAccessibilityUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun text(resId: Int, vararg args: Any): String = app.getString(resId, *args)

    @Test
    fun aSettingsCardTitleIsAHeading() {
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                SettingsCard(
                    icon = Icons.Rounded.Settings,
                    title = "Zotero",
                    subtitle = "Account and sync"
                ) {}
            }
        }

        composeRule
            .onNodeWithText("Zotero")
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }

    @Test
    fun theUpdateCheckResultIsAPoliteLiveRegion() {
        val status = text(R.string.settings_update_state_up_to_date, "1.2.3")

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                AppUpdateCardContent(
                    state = UpdateCheckUiState.UpToDate("1.2.3"),
                    releasesPageUrl = "https://example.com/releases",
                    onCheck = {},
                    onOpenUrl = {}
                )
            }
        }

        composeRule
            .onNodeWithText(status)
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.LiveRegion,
                    LiveRegionMode.Polite
                )
            )
    }

    @Test
    fun theBackupDialogErrorIsAPoliteLiveRegion() {
        val message = "The backup could not be read."

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                BackupErrorText(message = message)
            }
        }

        composeRule
            .onNodeWithText(message)
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.LiveRegion,
                    LiveRegionMode.Polite
                )
            )
    }

    @Test
    fun theRunningSyncLineIsAPoliteLiveRegion() {
        // The list's sync strip is off screen while Settings is open, so this copy of the same
        // sentence has to announce the stage changes the user started from this screen.
        val line = text(R.string.sidebar_sync_copy_rebuilding_index)

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                SettingsSyncProgressLine(text = line)
            }
        }

        composeRule
            .onNodeWithText(line)
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.LiveRegion,
                    LiveRegionMode.Polite
                )
            )
    }

    @Test
    fun cacheLimitSegmentsExposeSelectionRoleAnd48Dp() {
        val snapshot = AppSettingsSnapshot(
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
            cacheLimitBytes = 500L * 1024L * 1024L,
            showAutoTags = false,
            pdfNightInvert = false,
            isSecureStorageAvailable = true,
            secureStorageError = null
        )
        var selectedLimit: Long? = null
        var backClicks = 0

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 0.5f, fontScale = 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(360.dp)
                            .requiredHeight(1000.dp)
                    ) {
                        SettingsScreen(
                            settings = snapshot,
                            syncProgress = SyncProgress(),
                            syncState = null,
                            oneDriveAccount = OneDriveAccountInfo(),
                            cacheStats = CacheStats(),
                            keyValidationState = ZoteroKeyValidationUiState.Idle,
                            onBack = { backClicks++ },
                            onValidateAndSaveZoteroKey = {},
                            onSyncIncremental = {},
                            onSyncFull = {},
                            onSaveOneDriveConfig = { _, _, _ -> },
                            onSignInOneDrive = {},
                            onSignOutOneDrive = {},
                            onToggleShowAutoTags = {},
                            onTogglePdfNightInvert = {},
                            onUpdateCacheLimit = { limit -> selectedLimit = limit },
                            onClearAllPdfCache = {},
                            onClearAllCredentials = {},
                            onCopyFeedback = {}
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val backDescription = text(R.string.settings_back_content_description)
        composeRule
            .onNodeWithContentDescription(backDescription)
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.runOnIdle {
            assertEquals("the settings back action must reach its callback", 1, backClicks)
        }

        val labels = listOf(
            "500MB",
            "1GB",
            "2GB",
            "5GB",
            text(R.string.settings_cache_limit_option_unlimited)
        )
        val optionMatcher: (String) -> SemanticsMatcher = { label ->
            hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
        }
        composeRule
            .onNode(hasScrollToNodeAction())
            .performScrollToNode(optionMatcher(labels.last()))
        composeRule.waitForIdle()
        for (label in labels) {
            composeRule
                .onNode(optionMatcher(label))
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        }
        composeRule.onNode(optionMatcher("500MB")).assertIsSelected()
        for (label in labels.drop(1)) {
            composeRule.onNode(optionMatcher(label)).assertIsNotSelected()
        }
        composeRule.onNode(optionMatcher("1GB")).performClick()
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertEquals(
                "selecting a cache limit must report its byte value",
                1L * 1024L * 1024L * 1024L,
                selectedLimit
            )
        }
    }
}
