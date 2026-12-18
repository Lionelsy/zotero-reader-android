package io.github.lionelsy.zoteroreader.ui.settings

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.PreferencesConfigBackup
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import io.github.lionelsy.zoteroreader.ui.theme.DarkStudyExtendedColors
import io.github.lionelsy.zoteroreader.ui.theme.LightStudyExtendedColors
import io.github.lionelsy.zoteroreader.ui.theme.StudyExtendedColors
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Drives the real [SettingsScreen] configuration-backup dialogs to check that the disclosure
 * and export choices are wired into the rendered dialogs:
 *
 * - both dialogs open with the shared credential warning (title, facts, advice) above the body
 *   text and the passphrase field, rendered with the theme's warning surface, border, title
 *   colour and WarningAmber icon, with the export and import wording each quoting their own
 *   action;
 * - the warning composable draws that palette and icon in both the light and dark themes;
 * - the export dialog's progress row starts checked (and starts checked again when reopened),
 *   toggles off from the whole row and the captured choice is what the export callback receives
 *   after the document picker returns.
 *
 * The clauses of the copy itself and the elided helper rules are covered on the JVM by
 * `ConfigBackupDisclosureContractTest`; the write gate by `ConfigBackupActionGateTest`,
 * `ConfigBackupWriteGateInstrumentedTest` and `SettingsConfigBackupGateUiTest`.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ConfigBackupDisclosureUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class FakeActivityResultRegistry : ActivityResultRegistry() {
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

    private fun colorDistance(first: Color, second: Color): Float = maxOf(
        abs(first.red - second.red),
        abs(first.green - second.green),
        abs(first.blue - second.blue),
        abs(first.alpha - second.alpha)
    )

    private fun assertColorEquals(message: String, expected: Color, actual: Color) {
        assertTrue(
            "$message (expected $expected, actual $actual)",
            colorDistance(expected, actual) <= 0.01f
        )
    }

    private fun assertContainsColor(
        image: ImageBitmap,
        expected: Color,
        tolerance: Float,
        message: String
    ) {
        val pixels = image.toPixelMap()
        var closest = Float.MAX_VALUE
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val distance = colorDistance(pixels[x, y], expected)
                if (distance < closest) closest = distance
            }
        }
        assertTrue("$message (closest colour distance $closest)", closest <= tolerance)
    }

    private data class IconMask(
        val width: Int,
        val height: Int,
        val pixels: BooleanArray
    )

    private fun iconMask(image: ImageBitmap, background: Color): IconMask {
        val pixels = image.toPixelMap()
        var minX = pixels.width
        var minY = pixels.height
        var maxX = -1
        var maxY = -1
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                if (colorDistance(pixels[x, y], background) > 0.2f) {
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                }
            }
        }
        assertTrue("the icon must draw visible pixels", maxX >= minX && maxY >= minY)
        val width = maxX - minX + 1
        val height = maxY - minY + 1
        val mask = BooleanArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (colorDistance(pixels[minX + x, minY + y], background) > 0.2f) {
                    mask[y * width + x] = true
                }
            }
        }
        return IconMask(width, height, mask)
    }

    private fun occupancyGrid(mask: IconMask, cells: Int): BooleanArray {
        val grid = BooleanArray(cells * cells)
        for (cellY in 0 until cells) {
            val y0 = cellY * mask.height / cells
            val y1 = ((cellY + 1) * mask.height + cells - 1) / cells
            for (cellX in 0 until cells) {
                val x0 = cellX * mask.width / cells
                val x1 = ((cellX + 1) * mask.width + cells - 1) / cells
                var on = 0
                var total = 0
                for (y in y0 until y1.coerceAtMost(mask.height)) {
                    for (x in x0 until x1.coerceAtMost(mask.width)) {
                        total++
                        if (mask.pixels[y * mask.width + x]) on++
                    }
                }
                grid[cellY * cells + cellX] = total > 0 && on * 2 >= total
            }
        }
        return grid
    }

    private fun assertSameIconShape(
        actual: ImageBitmap,
        reference: ImageBitmap,
        background: Color,
        message: String
    ) {
        val actualMask = iconMask(actual, background)
        val referenceMask = iconMask(reference, background)
        assertTrue(
            "$message (actual ${actualMask.width}x${actualMask.height}, " +
                "reference ${referenceMask.width}x${referenceMask.height})",
            abs(actualMask.width - referenceMask.width) <= 2 &&
                abs(actualMask.height - referenceMask.height) <= 2
        )
        val cells = 8
        val actualGrid = occupancyGrid(actualMask, cells)
        val referenceGrid = occupancyGrid(referenceMask, cells)
        val differingCells = actualGrid.indices.count { actualGrid[it] != referenceGrid[it] }
        assertTrue(
            "$message (differing cells: $differingCells of ${cells * cells})",
            differingCells <= 6
        )
    }

    private fun assertWarningSurfaceColors(
        label: String,
        warning: ImageBitmap,
        title: ImageBitmap,
        icon: ImageBitmap,
        extended: StudyExtendedColors,
        referenceIcon: ImageBitmap? = null
    ) {
        val density = app.resources.displayMetrics.density
        val pixels = warning.toPixelMap()
        val width = pixels.width
        val height = pixels.height
        val fourDp = (4f * density).roundToInt().coerceAtLeast(1)
        val rightX = (width - fourDp).coerceIn(0, width - 1)
        val leftX = fourDp.coerceIn(0, width - 1)
        assertColorEquals(
            "$label warning surface background",
            extended.warningBg,
            pixels[rightX, height / 2]
        )
        assertColorEquals(
            "$label warning surface background on the left padding",
            extended.warningBg,
            pixels[leftX, height / 2]
        )
        val borderRows = (2f * density).roundToInt().coerceAtLeast(2).coerceAtMost(height)
        val borderMatches = (0 until borderRows).any { y ->
            colorDistance(pixels[width / 2, y], extended.warningBorder) <= 0.06f
        }
        assertTrue(
            "$label warning surface must draw a border in warningBorder",
            borderMatches
        )
        assertContainsColor(
            title,
            extended.warningText,
            tolerance = 0.18f,
            message = "$label warning title must be drawn in warningText"
        )
        assertContainsColor(
            icon,
            extended.warningText,
            tolerance = 0.18f,
            message = "$label warning icon must be tinted warningText"
        )
        if (referenceIcon != null) {
            assertSameIconShape(
                actual = icon,
                reference = referenceIcon,
                background = extended.warningBg,
                message = "$label warning icon must match Icons.Rounded.WarningAmber"
            )
        }
    }

    @Test
    fun bothDialogsLeadWithTheWarningAndTheExportProgressChoiceReachesTheExport() {
        val strings = ResourceAppStrings(app.resources)
        val registry = FakeActivityResultRegistry()
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val pdfCacheDir = File(app.filesDir, "pdf_cache").apply { mkdirs() }
        val exportFile = File(pdfCacheDir, "backup-test-${System.nanoTime()}.zoterood")
            .apply { createNewFile() }
        val importFile = File(pdfCacheDir, "backup-import-${System.nanoTime()}.zoterood")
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

        val exports = mutableListOf<Pair<String, Boolean>>()
        val feedback = mutableListOf<String>()
        val pass = "Correct-Horse-Battery-9!"
        val exportBytes = ConfigBackupManager.encode(
            ConfigBackupPayload(
                exportedAtEpochMillis = 1_700_000_000_000L,
                preferences = PreferencesConfigBackup(showAutoTags = true)
            ),
            pass.toCharArray(),
            strings
        )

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
                                Result.success(exportBytes)
                            },
                            onInspectConfigBackup = { _, _ ->
                                Result.failure<ConfigBackupImportPlan>(
                                    IllegalStateException("unused")
                                )
                            },
                            onApplyConfigBackup = { _, _ ->
                                Result.failure<String>(IllegalStateException("unused"))
                            },
                            onCopyFeedback = { feedback += it },
                            onRunConfigBackupAction = { block -> runBlocking { block() } },
                            modifier = Modifier.fillMaxSize(),
                            onToggleSecureScreen = {}
                        )
                    }
                }
            }
            composeRule.waitForIdle()

            val exportLabel = app.getString(R.string.settings_backup_export_action)
            val exportButton = hasText(exportLabel) and hasClickAction()
            reveal(exportButton)
            composeRule.onNode(exportButton).performClick()
            composeRule.waitForIdle()

            val exportWarning = configBackupDialogCopy(isExport = true, strings = strings)
            composeRule.onNode(
                dialogNode(hasText(app.getString(R.string.settings_backup_export_dialog_title)))
            ).assertIsDisplayed()
            listOf(exportWarning.title, exportWarning.facts, exportWarning.advice, exportWarning.body)
                .forEach { section ->
                    composeRule.onNode(dialogNode(hasText(section))).assertExists()
                }
            composeRule.onNodeWithTag(CONFIG_BACKUP_WARNING_TAG, useUnmergedTree = true)
                .assertExists()
            composeRule.onNodeWithTag(CONFIG_BACKUP_WARNING_ICON_TAG, useUnmergedTree = true)
                .assertExists()
            val exportWarningBounds = composeRule
                .onNodeWithTag(CONFIG_BACKUP_WARNING_TAG, useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
            val exportBodyBounds = composeRule
                .onNode(dialogNode(hasText(exportWarning.body)))
                .getUnclippedBoundsInRoot()
            val minLength = ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            val passphraseLabel = app.getString(
                R.string.settings_backup_passphrase_label,
                minLength
            )
            val passphraseField = dialogNode(hasSetTextAction() and hasText(passphraseLabel))
            val passphraseFieldBounds = composeRule.onNode(passphraseField).getUnclippedBoundsInRoot()
            assertTrue(
                "the credential warning must be rendered above the dialog body " +
                    "(warning bottom=${exportWarningBounds.bottom}, body top=${exportBodyBounds.top})",
                exportWarningBounds.bottom.value <= exportBodyBounds.top.value + 1f
            )
            assertTrue(
                "the credential warning must be rendered above the passphrase field " +
                    "(warning bottom=${exportWarningBounds.bottom}, field top=${passphraseFieldBounds.top})",
                exportWarningBounds.bottom.value <= passphraseFieldBounds.top.value + 1f
            )
            assertWarningSurfaceColors(
                label = "export dialog",
                warning = composeRule
                    .onNodeWithTag(CONFIG_BACKUP_WARNING_TAG, useUnmergedTree = true)
                    .captureToImage(),
                title = composeRule
                    .onNode(dialogNode(hasText(exportWarning.title)))
                    .captureToImage(),
                icon = composeRule
                    .onNodeWithTag(CONFIG_BACKUP_WARNING_ICON_TAG, useUnmergedTree = true)
                    .captureToImage(),
                extended = LightStudyExtendedColors
            )

            val includeLabel = app.getString(R.string.settings_backup_export_include_progress)
            val includeRow = hasText(includeLabel) and hasAnyAncestor(isDialog()) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState)
            composeRule.onNode(includeRow)
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ToggleableState,
                        ToggleableState.On
                    )
                )
            composeRule.onNode(includeRow).performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNode(includeRow)
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ToggleableState,
                        ToggleableState.Off
                    )
                )

            composeRule.onNode(passphraseField).performScrollTo().performTextReplacement(pass)
            val confirmField = dialogNode(
                hasSetTextAction() and hasText(
                    app.getString(R.string.settings_backup_passphrase_confirm_label)
                )
            )
            composeRule.onNode(confirmField).performScrollTo().performTextReplacement(pass)
            composeRule.waitForIdle()

            val chooseLocation = dialogNode(
                hasText(app.getString(R.string.settings_backup_choose_location)) and
                    hasClickAction()
            )
            composeRule.onNode(chooseLocation).performClick()
            composeRule.waitForIdle()

            composeRule.runOnIdle { registry.deliverDocument(exportUri) }
            composeRule.waitUntil(5_000) { exports.isNotEmpty() }
            composeRule.waitForIdle()

            assertEquals(
                "the export receives the passphrase and the unchecked progress choice captured at confirm",
                listOf(pass to false),
                exports
            )
            assertTrue(
                "the export bytes must be written to the chosen document",
                exportFile.readBytes().contentEquals(exportBytes)
            )
            assertTrue(
                "the export feedback must be reported",
                feedback.contains(app.getString(R.string.settings_backup_exported))
            )

            // Reopening the export dialog starts with progress included again.
            reveal(exportButton)
            composeRule.onNode(exportButton).performClick()
            composeRule.waitForIdle()
            composeRule.onNode(hasText(includeLabel) and hasAnyAncestor(isDialog()) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ToggleableState))
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ToggleableState,
                        ToggleableState.On
                    )
                )
            val cancel = dialogNode(
                hasText(app.getString(R.string.settings_backup_cancel)) and hasClickAction()
            )
            composeRule.onNode(cancel).performClick()
            composeRule.waitForIdle()

            // Import opens its own dialog after the picked document is read, with the same
            // warning first and the import-specific words.
            val importLabel = app.getString(R.string.settings_backup_import_action)
            val importButton = hasText(importLabel) and hasClickAction()
            reveal(importButton)
            composeRule.onNode(importButton).performClick()
            composeRule.waitForIdle()
            composeRule.runOnIdle { registry.deliverDocument(importUri) }
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()

            val importWarning = configBackupDialogCopy(isExport = false, strings = strings)
            composeRule.onNode(
                dialogNode(hasText(app.getString(R.string.settings_backup_import_dialog_title)))
            ).assertIsDisplayed()
            listOf(importWarning.title, importWarning.facts, importWarning.advice, importWarning.body)
                .forEach { section ->
                    composeRule.onNode(dialogNode(hasText(section))).assertExists()
                }
            composeRule.onNodeWithTag(CONFIG_BACKUP_WARNING_TAG, useUnmergedTree = true)
                .assertExists()
            composeRule.onNodeWithTag(CONFIG_BACKUP_WARNING_ICON_TAG, useUnmergedTree = true)
                .assertExists()
            val importWarningBounds = composeRule
                .onNodeWithTag(CONFIG_BACKUP_WARNING_TAG, useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
            val importBodyBounds = composeRule
                .onNode(dialogNode(hasText(importWarning.body)))
                .getUnclippedBoundsInRoot()
            assertTrue(
                "the import warning must be rendered above the dialog body " +
                    "(warning bottom=${importWarningBounds.bottom}, body top=${importBodyBounds.top})",
                importWarningBounds.bottom.value <= importBodyBounds.top.value + 1f
            )
            assertWarningSurfaceColors(
                label = "import dialog",
                warning = composeRule
                    .onNodeWithTag(CONFIG_BACKUP_WARNING_TAG, useUnmergedTree = true)
                    .captureToImage(),
                title = composeRule
                    .onNode(dialogNode(hasText(importWarning.title)))
                    .captureToImage(),
                icon = composeRule
                    .onNodeWithTag(CONFIG_BACKUP_WARNING_ICON_TAG, useUnmergedTree = true)
                    .captureToImage(),
                extended = LightStudyExtendedColors
            )
            val importPassphraseLabel = app.getString(
                R.string.settings_backup_passphrase_label,
                ConfigBackupManager.IMPORT_MIN_PASSPHRASE_LENGTH
            )
            val importPassphraseField = dialogNode(
                hasSetTextAction() and hasText(importPassphraseLabel)
            )
            val importPassphraseBounds = composeRule
                .onNode(importPassphraseField)
                .getUnclippedBoundsInRoot()
            assertTrue(
                "the import warning must be rendered above the passphrase field " +
                    "(warning bottom=${importWarningBounds.bottom}, field top=${importPassphraseBounds.top})",
                importWarningBounds.bottom.value <= importPassphraseBounds.top.value + 1f
            )
            composeRule.onNode(cancel).performClick()
            composeRule.waitForIdle()
        } finally {
            exportFile.delete()
            importFile.delete()
        }
    }

    @Test
    fun theSecretWarningUsesTheWarningPaletteAndWarningAmberIconInBothThemes() {
        var darkTheme by mutableStateOf(false)
        val title = "Credential warning title"
        composeRule.setContent {
            val extended = if (darkTheme) DarkStudyExtendedColors else LightStudyExtendedColors
            ZoteroStudyTheme(darkTheme = darkTheme) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    ConfigBackupSecretWarning(
                        title = title,
                        facts = "Credential warning facts",
                        advice = "Credential warning advice"
                    )
                    Box(
                        modifier = Modifier
                            .size(18.dp)
                            .background(extended.warningBg)
                            .testTag(WARNING_ICON_REFERENCE_TAG)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = extended.warningText,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        fun assertTheme(label: String, extended: StudyExtendedColors) {
            val warningImage = composeRule
                .onNodeWithTag(CONFIG_BACKUP_WARNING_TAG, useUnmergedTree = true)
                .captureToImage()
            val titleImage = composeRule
                .onNodeWithText(title, useUnmergedTree = true)
                .captureToImage()
            val iconImage = composeRule
                .onNodeWithTag(CONFIG_BACKUP_WARNING_ICON_TAG, useUnmergedTree = true)
                .captureToImage()
            val referenceImage = composeRule
                .onNodeWithTag(WARNING_ICON_REFERENCE_TAG, useUnmergedTree = true)
                .captureToImage()
            assertWarningSurfaceColors(
                label = label,
                warning = warningImage,
                title = titleImage,
                icon = iconImage,
                extended = extended,
                referenceIcon = referenceImage
            )
        }

        assertTheme("light theme", LightStudyExtendedColors)
        composeRule.runOnIdle { darkTheme = true }
        composeRule.waitForIdle()
        assertTheme("dark theme", DarkStudyExtendedColors)
    }

    private companion object {
        const val WARNING_ICON_REFERENCE_TAG = "config_backup_secret_warning_icon_reference"
    }
}
