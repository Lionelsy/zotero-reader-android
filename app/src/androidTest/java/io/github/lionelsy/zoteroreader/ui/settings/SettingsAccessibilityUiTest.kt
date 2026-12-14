package io.github.lionelsy.zoteroreader.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.ui.UpdateCheckUiState
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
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
}
