package io.github.lionelsy.zoteroreader.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Settings screen's tech-details disclosure must surface the sanitized recent non-fatal
 * diagnostics (warmup and Keystore failures), and its copy action must copy the same redacted
 * text without putting credentials or device paths on the clipboard.
 */
@RunWith(AndroidJUnit4::class)
class SettingsDiagnosticsUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    @Test
    fun recentNonFatalsAreShownRedactedInTechDetailsAndCopiedWithoutCredentials() {
        val tag = "warmup_prefs_ui_red"
        val fakeBearer = "ui_red_bearer_token_987654"
        val fakePath = "/storage/emulated/0/Zotero/ui_red_private.pdf"

        SafeCrashRecorder.recordNonFatal(
            tag = tag,
            throwable = IllegalStateException(
                "warmup failed with Authorization: Bearer $fakeBearer at $fakePath"
            )
        )

        var feedback = ""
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
                    onCopyFeedback = { feedback = it }
                )
            }
        }

        val techDetails = app.getString(R.string.settings_tech_details)
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(techDetails))
        composeRule.onNode(hasText(techDetails) and hasClickAction()).performClick()
        composeRule.waitUntil(5_000) {
            runCatching {
                composeRule.onNodeWithText(tag, substring = true).assertExists()
            }.isSuccess
        }

        val tagNode = composeRule.onNodeWithText(tag, substring = true)
        tagNode.assertExists()
        tagNode.performScrollTo()
        tagNode.assertIsDisplayed()
        composeRule.onNodeWithText(fakeBearer, substring = true).assertDoesNotExist()
        composeRule.onNodeWithText(fakePath, substring = true).assertDoesNotExist()

        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("initial", "before-copy"))
        val copyLabel = app.getString(R.string.settings_diagnostics_copy_action)
        val copyButton = composeRule.onNode(hasText(copyLabel) and hasClickAction())
        copyButton.performScrollTo()
        copyButton.assertIsDisplayed()
        copyButton.performClick()
        composeRule.waitForIdle()

        assertEquals(app.getString(R.string.settings_diagnostics_copy_feedback), feedback)
        val clipboardText = clipboard.primaryClip
            ?.getItemAt(0)
            ?.coerceToText(app)
            ?.toString()
            .orEmpty()
        assertTrue(
            "clipboard must contain the redacted non-fatal entry: $clipboardText",
            clipboardText.contains(tag)
        )
        assertFalse(
            "clipboard must not contain the fake bearer token: $clipboardText",
            clipboardText.contains(fakeBearer)
        )
        assertFalse(
            "clipboard must not contain the fake device path: $clipboardText",
            clipboardText.contains(fakePath)
        )
    }
}
