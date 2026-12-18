package io.github.lionelsy.zoteroreader.ui.settings

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Drives the real [SettingsScreen] through every configuration-backup action it owns and asserts
 * that each one is started through the host-injected `onRunConfigBackupAction` launcher rather
 * than the screen's own composition scope:
 *
 * 1. exporting after the system create-document picker returns a URI;
 * 2. reading the picked file after the system open-document picker returns a URI;
 * 3. inspecting/decrypting the backup when the import dialog is confirmed;
 * 4. applying the plan after the account-switch confirmation is accepted.
 *
 * An Activity rebuild (language, dark mode, font size) cancels the composition scope but not the
 * ViewModel scope the production host supplies, so a regression to the fallback would cancel an
 * import that has already started clearing the previous account's data.
 */
@RunWith(AndroidJUnit4::class)
class ConfigBackupActionScopeUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class FakeActivityResultRegistry : ActivityResultRegistry() {
        @Volatile
        var launched: Pair<Int, ActivityResultContract<*, *>>? = null

        override fun <I : Any?, O : Any?> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?
        ) {
            launched = requestCode to contract
        }

        fun deliverDocument(uri: Uri?) {
            val pending = launched
                ?: error("no system document picker was launched")
            launched = null
            if (uri == null) {
                dispatchResult(pending.first, Activity.RESULT_CANCELED, null)
            } else {
                dispatchResult(pending.first, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
    }

    private fun settingsSnapshot() = AppSettingsSnapshot(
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
    )

    private fun dialogNode(matcher: SemanticsMatcher): SemanticsMatcher =
        matcher and hasAnyAncestor(isDialog())

    private fun reveal(matcher: SemanticsMatcher) {
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(matcher)
        composeRule.waitForIdle()
    }

    @Test
    fun allFourBackupActionsRunThroughTheInjectedLauncher() {
        val registry = FakeActivityResultRegistry()
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val cacheDir = File(app.filesDir, "pdf_cache").apply { mkdirs() }
        val exportFile = File(cacheDir, "backup-scope-${System.nanoTime()}.zoterood")
            .apply { createNewFile() }
        val importFile = File(cacheDir, "backup-scope-import-${System.nanoTime()}.zoterood")
            .apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val exportUri = FileProvider.getUriForFile(
            app,
            "${app.packageName}.fileprovider",
            exportFile
        )
        val importUri = FileProvider.getUriForFile(
            app,
            "${app.packageName}.fileprovider",
            importFile
        )

        val pass = "Correct-Horse-Battery-9!"
        val plan = ConfigBackupImportPlan(
            payload = ConfigBackupPayload(),
            restoresZotero = true,
            restoresOneDrive = false,
            restoresPreferences = false,
            switchesZoteroAccount = true,
            decidedAgainstUserId = "1000000",
            accountSwitchConfirmation = "The backup belongs to another account"
        )
        var launcherCalls = 0
        val exports = mutableListOf<Pair<String, Boolean>>()
        val inspectedByteCounts = mutableListOf<Int>()
        val applied = mutableListOf<Pair<ConfigBackupImportPlan, Boolean>>()
        val feedback = mutableListOf<String>()

        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner) {
                    ZoteroStudyTheme(darkTheme = false) {
                        SettingsScreen(
                            settings = settingsSnapshot(),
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
                            onExportConfigBackup = { passphrase, includeProgress ->
                                exports += passphrase.concatToString() to includeProgress
                                Result.success(byteArrayOf(1, 2, 3))
                            },
                            onInspectConfigBackup = { bytes, _ ->
                                inspectedByteCounts += bytes.size
                                Result.success(plan)
                            },
                            onApplyConfigBackup = { appliedPlan, confirmed ->
                                applied += appliedPlan to confirmed
                                Result.success("restored")
                            },
                            onCopyFeedback = { feedback += it },
                            onRunConfigBackupAction = { block ->
                                launcherCalls++
                                runBlocking { block() }
                            },
                            modifier = Modifier.fillMaxSize(),
                            onToggleSecureScreen = {}
                        )
                    }
                }
            }
            composeRule.waitForIdle()

            // 1. Export: choose location -> picker returns -> export action.
            val exportLabel = app.getString(R.string.settings_backup_export_action)
            val exportButton = hasText(exportLabel) and hasClickAction()
            reveal(exportButton)
            composeRule.onNode(exportButton).performClick()
            composeRule.waitForIdle()
            val exportPassphraseField = dialogNode(
                hasSetTextAction() and hasText(
                    app.getString(
                        R.string.settings_backup_passphrase_label,
                        ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
                    )
                )
            )
            composeRule.onNode(exportPassphraseField).performScrollTo().performTextReplacement(pass)
            val confirmField = dialogNode(
                hasSetTextAction() and hasText(
                    app.getString(R.string.settings_backup_passphrase_confirm_label)
                )
            )
            composeRule.onNode(confirmField).performScrollTo().performTextReplacement(pass)
            composeRule.waitForIdle()
            val chooseLocation = dialogNode(
                hasText(app.getString(R.string.settings_backup_choose_location)) and hasClickAction()
            )
            composeRule.onNode(chooseLocation).performClick()
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000L) { registry.launched != null }
            composeRule.runOnIdle { registry.deliverDocument(exportUri) }
            composeRule.waitUntil(5_000L) { exports.isNotEmpty() }
            composeRule.waitForIdle()
            assertEquals("the export action must start through the host launcher", 1, launcherCalls)
            assertEquals(listOf(pass to true), exports)

            // 2. Import file read: picker returns -> read action.
            val importLabel = app.getString(R.string.settings_backup_import_action)
            val importButton = hasText(importLabel) and hasClickAction()
            reveal(importButton)
            composeRule.onNode(importButton).performClick()
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000L) { registry.launched != null }
            composeRule.runOnIdle { registry.deliverDocument(importUri) }
            composeRule.waitUntil(5_000L) {
                launcherCalls >= 2 &&
                    composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertEquals("reading the picked file must start through the host launcher", 2, launcherCalls)

            // 3. Import inspect: confirm the passphrase -> inspection action.
            val importPassphraseField = dialogNode(
                hasSetTextAction() and hasText(
                    app.getString(
                        R.string.settings_backup_passphrase_label,
                        ConfigBackupManager.IMPORT_MIN_PASSPHRASE_LENGTH
                    )
                )
            )
            composeRule.onNode(importPassphraseField).performScrollTo().performTextReplacement(pass)
            composeRule.waitForIdle()
            val decryptImport = dialogNode(
                hasText(app.getString(R.string.settings_backup_decrypt_and_import)) and hasClickAction()
            )
            composeRule.onNode(decryptImport).performClick()
            val accountSwitchTitle = app.getString(R.string.data_zotero_account_switch_import_confirm_title)
            composeRule.waitUntil(5_000L) {
                launcherCalls >= 3 &&
                    inspectedByteCounts.isNotEmpty() &&
                    composeRule.onAllNodesWithText(accountSwitchTitle)
                        .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertEquals("inspecting the backup must start through the host launcher", 3, launcherCalls)
            assertEquals("the file read through the launcher must reach the inspector", listOf(3), inspectedByteCounts)

            // 4. Account-switch confirmation: agreeing applies the plan through the launcher.
            val confirmSwitch = dialogNode(
                hasText(app.getString(R.string.data_zotero_account_switch_import_confirm_action)) and
                    hasClickAction()
            )
            composeRule.onNode(confirmSwitch).performClick()
            composeRule.waitUntil(5_000L) {
                launcherCalls >= 4 && applied.isNotEmpty()
            }
            composeRule.waitForIdle()
            assertEquals("applying after the switch confirmation must start through the host launcher", 4, launcherCalls)
            assertEquals(1, applied.size)
            assertSame("the inspected plan must be the one applied", plan, applied.single().first)
            assertTrue(
                "the confirmation must apply with confirmedAccountSwitch = true",
                applied.single().second
            )
            assertEquals(
                "the account-switch apply result must be reported",
                "restored",
                feedback.lastOrNull()
            )
        } finally {
            exportFile.delete()
            importFile.delete()
        }
    }
}
