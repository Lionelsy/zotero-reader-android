package io.github.lionelsy.zoteroreader.ui.settings

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The reading-preference switches are writable configuration: while a configuration backup action
 * (including an account-switching import) is busy they must not be clickable in Settings.
 */
@RunWith(AndroidJUnit4::class)
class SettingsConfigBackupGateUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    @Test
    fun readingPreferenceSwitchesAreDisabledWhileAConfigBackupIsBusy() {
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                SettingsScreen(
                    settings = AppSettingsSnapshot(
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
                        secureStorageError = null
                    ),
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
                    configBackupBusy = true,
                    onToggleSecureScreen = {}
                )
            }
        }

        listOf(
            app.getString(R.string.settings_pref_night_invert_title),
            app.getString(R.string.settings_pref_auto_tags_title),
            app.getString(R.string.settings_pref_secure_screen_title)
        ).forEach { title ->
            val switch = hasText(title) and hasClickAction()
            composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(switch)
            composeRule.onNode(switch).assertIsNotEnabled()
        }
    }
}
