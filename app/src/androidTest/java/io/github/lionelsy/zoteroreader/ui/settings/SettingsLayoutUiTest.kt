package io.github.lionelsy.zoteroreader.ui.settings

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.util.DisplayMetrics
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import io.github.lionelsy.zoteroreader.ui.assertTextNotClipped
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.util.Locale
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented checks for the settings layout decisions, rendered through the real
 * [SettingsScreen] at the phone widths and font scales the fixes target.
 *
 * Compose measures the labels at runtime, so these tests assert rendered geometry rather than
 * copying padding arithmetic into the test: the config-backup buttons stack or share a row, the
 * cache-limit segments flow into equal-width columns, the security-posture value moves to its own
 * line, the OneDrive write-detected badge avoids the sign-out button, the sync footer keeps both
 * columns visible, and the paste-callback label fits its field.
 */
@RunWith(AndroidJUnit4::class)
class SettingsLayoutUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private val baseConfiguration = Configuration(app.resources.configuration)

    private val englishContext: Context by lazy {
        val configuration = Configuration(baseConfiguration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
        }
        app.createConfigurationContext(configuration)
    }

    private val chineseContext: Context by lazy {
        val configuration = Configuration(baseConfiguration).apply {
            setLocales(LocaleList(Locale.SIMPLIFIED_CHINESE))
        }
        app.createConfigurationContext(configuration)
    }

    private fun englishText(resId: Int, vararg args: Any): String =
        englishContext.getString(resId, *args)

    private fun settingsSnapshot(
        hasZoteroApiKey: Boolean = true,
        oneDriveScopeStatus: OneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED,
        oneDriveClientId: String? = null,
        oneDriveBasePath: String = "ZoteroOneDrive",
        cacheLimitBytes: Long = 500L * 1024L * 1024L
    ) = AppSettingsSnapshot(
        zoteroUserId = "1000000",
        zoteroUsername = "sample-user",
        hasZoteroApiKey = hasZoteroApiKey,
        maskedZoteroApiKey = if (hasZoteroApiKey) "******sample" else "",
        zoteroReadOnlyVerified = false,
        oneDriveClientId = oneDriveClientId,
        oneDriveBasePath = oneDriveBasePath,
        localStorageMirrorPath = "",
        oneDriveAccountEmail = "sample@example.com",
        oneDriveAccountDisplayName = null,
        hasOneDriveToken = true,
        cacheLimitBytes = cacheLimitBytes,
        showAutoTags = false,
        pdfNightInvert = false,
        isSecureStorageAvailable = true,
        secureStorageError = null,
        oneDriveScopeStatus = oneDriveScopeStatus
    )

    private fun syncedState(): SyncStateEntity = SyncStateEntity(
        lastSyncTimestamp = System.currentTimeMillis() - 60_000L,
        totalItemsSynced = 42
    )

    private fun syncCountText(context: Context, count: Int = 42): String =
        context.resources.getQuantityString(
            R.plurals.settings_zotero_sync_count,
            count,
            UiCopy.formatCount(count)
        )

    // ------------------------------------------------------------------
    // Geometry helpers
    // ------------------------------------------------------------------

    private fun reveal(matcher: SemanticsMatcher) {
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(matcher)
        composeRule.waitForIdle()
        // A LazyColumn item taller than the viewport lets performScrollToNode stop once the
        // item is on screen; scroll the actual target into the viewport too.
        composeRule.onNode(matcher).performScrollTo()
        composeRule.waitForIdle()
    }

    private fun boundsOf(matcher: SemanticsMatcher): DpRect =
        composeRule.onNode(matcher).getUnclippedBoundsInRoot()

    private fun boundsOfText(text: String): DpRect =
        composeRule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun widthDp(bounds: DpRect): Float = (bounds.right - bounds.left).value

    private fun heightDp(bounds: DpRect): Float = (bounds.bottom - bounds.top).value

    private fun textLayout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        assertTrue("no text layout exposed for \"$text\"", layouts.isNotEmpty())
        return layouts.first()
    }

    private fun buttonMatcher(label: String): SemanticsMatcher =
        hasText(label) and hasClickAction()

    private fun dialogNodeMatcher(matcher: SemanticsMatcher): SemanticsMatcher =
        matcher and hasAnyAncestor(isDialog())

    private fun cacheOptionMatcher(label: String): SemanticsMatcher =
        hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)

    private fun cacheOptionLabels(context: Context): List<String> = listOf(
        "500MB",
        "1GB",
        "2GB",
        "5GB",
        context.getString(R.string.settings_cache_limit_option_unlimited)
    )

    private fun assertBackupButtonsStacked(
        context: Context,
        expectSingleLine: Boolean
    ) {
        val exportLabel = context.getString(R.string.settings_backup_export_action)
        val importLabel = context.getString(R.string.settings_backup_import_action)
        reveal(buttonMatcher(exportLabel))
        val export = boundsOf(buttonMatcher(exportLabel))
        val import = boundsOf(buttonMatcher(importLabel))
        assertTrue(
            "the export button must sit above the import button " +
                "(export=${export.top.value}, import=${import.top.value})",
            export.top.value < import.top.value
        )
        assertTrue(
            "the stacked import button must start below the export button " +
                "(export bottom=${export.bottom.value}, import top=${import.top.value})",
            import.top.value >= export.bottom.value - 1f
        )
        for (label in listOf(exportLabel, importLabel)) {
            val layout = textLayout(label)
            assertTextNotClipped(layout, "\"$label\" must not be clipped in the stacked button")
            if (expectSingleLine) {
                assertEquals("\"$label\" must stay on one line", 1, layout.lineCount)
            }
        }
    }

    private fun assertBackupButtonsShareRow(
        context: Context,
        expectedButtonWidthDp: Float
    ) {
        val exportLabel = context.getString(R.string.settings_backup_export_action)
        val importLabel = context.getString(R.string.settings_backup_import_action)
        reveal(buttonMatcher(exportLabel))
        val export = boundsOf(buttonMatcher(exportLabel))
        val import = boundsOf(buttonMatcher(importLabel))
        assertTrue(
            "the two backup buttons must share one row " +
                "(export top=${export.top.value}, import top=${import.top.value})",
            abs(export.top.value - import.top.value) <= 1f
        )
        assertTrue(
            "the import button must sit right of the export button",
            import.left.value > export.left.value
        )
        assertEquals(
            "the export button spans its half of the row",
            expectedButtonWidthDp,
            widthDp(export),
            2f
        )
        assertEquals(
            "the import button spans its half of the row",
            expectedButtonWidthDp,
            widthDp(import),
            2f
        )
        for (label in listOf(exportLabel, importLabel)) {
            val layout = textLayout(label)
            assertTextNotClipped(layout, "\"$label\" must not be clipped")
            assertEquals("\"$label\" must stay on one line", 1, layout.lineCount)
        }
    }

    private fun assertCacheOptionsInOneRow(context: Context) {
        val labels = cacheOptionLabels(context)
        reveal(cacheOptionMatcher(labels.last()))
        val bounds = labels.map { boundsOf(cacheOptionMatcher(it)) }
        val firstTop = bounds.first().top.value
        for ((index, option) in bounds.withIndex()) {
            assertTrue(
                "cache option ${labels[index]} must stay on the same row",
                abs(option.top.value - firstTop) <= 1f
            )
            assertTrue(
                "cache option ${labels[index]} must keep a positive width",
                widthDp(option) > 0f
            )
        }
        for (label in labels) {
            val layout = textLayout(label)
            assertTextNotClipped(layout, "\"$label\" must not be clipped")
            assertEquals("\"$label\" must stay on one line", 1, layout.lineCount)
        }
    }

    private fun assertCacheOptionsFlowIntoRows(context: Context) {
        val labels = cacheOptionLabels(context)
        reveal(cacheOptionMatcher(labels.last()))
        val bounds = labels.map { boundsOf(cacheOptionMatcher(it)) }
        val widths = bounds.map(::widthDp)
        assertTrue("every cache option must keep a positive width", widths.all { it > 0f })
        assertTrue(
            "every cache option in a row must have the same width, got $widths",
            widths.max() - widths.min() <= 1f
        )
        val rows = mutableListOf<MutableList<DpRect>>()
        for (option in bounds) {
            val row = rows.firstOrNull {
                abs(it.first().top.value - option.top.value) <= 1f
            }
            if (row == null) {
                rows.add(mutableListOf(option))
            } else {
                row.add(option)
            }
        }
        assertEquals("all five cache options must be rendered", 5, bounds.size)
        assertTrue(
            "at 200% text the cache options must flow into rows of fewer than five, got " +
                rows.map { it.size },
            rows.all { it.size < 5 }
        )
        for (label in labels) {
            val layout = textLayout(label)
            assertTextNotClipped(
                layout,
                "\"$label\" must not be clipped or ellipsized at 200% text"
            )
            assertEquals("\"$label\" must stay on one line at 200% text", 1, layout.lineCount)
        }
    }

    private fun assertPostureValueStacks(context: Context, valueRes: Int): TextLayoutResult {
        val label = "Zotero Key"
        val value = context.getString(valueRes)
        reveal(hasText(value))
        val labelBounds = boundsOfText(label)
        val valueBounds = boundsOfText(value)
        val layout = textLayout(value)
        assertTrue(
            "the posture value must move below its label " +
                "(label bottom=${labelBounds.bottom.value}, value top=${valueBounds.top.value})",
            valueBounds.top.value >= labelBounds.bottom.value - 1f
        )
        assertTextNotClipped(layout, "the posture value must not be clipped")
        return layout
    }

    private fun assertPostureValueInline(context: Context, valueRes: Int) {
        val label = "Zotero Key"
        val value = context.getString(valueRes)
        reveal(hasText(value))
        val labelBounds = boundsOfText(label)
        val valueBounds = boundsOfText(value)
        val layout = textLayout(value)
        assertTrue(
            "the posture value must share a row with its label " +
                "(label=$labelBounds, value=$valueBounds)",
            valueBounds.top.value < labelBounds.bottom.value &&
                labelBounds.top.value < valueBounds.bottom.value
        )
        assertEquals("the inline posture value must stay on one line", 1, layout.lineCount)
        assertTextNotClipped(layout, "the posture value must not be clipped")
    }

    private fun assertWriteDetectedBadgeOwnRow(
        context: Context,
        expectSingleLine: Boolean
    ) {
        val badgeLabel = context.getString(R.string.settings_onedrive_badge_write_detected)
        val signOutLabel = context.getString(R.string.settings_onedrive_sign_out)
        reveal(hasText(badgeLabel))
        val badge = boundsOfText(badgeLabel)
        val signOut = boundsOf(buttonMatcher(signOutLabel))
        val layout = textLayout(badgeLabel)
        assertTextNotClipped(layout, "the write-detected badge must stay complete")
        assertTrue(
            "the write-detected badge must move below the Sign out row " +
                "(sign out bottom=${signOut.bottom.value}, badge top=${badge.top.value})",
            badge.top.value >= signOut.bottom.value - 1f
        )
        if (expectSingleLine) {
            assertEquals("the write-detected badge must stay on one line", 1, layout.lineCount)
        }
    }

    private fun assertWriteDetectedBadgeSharesRow(context: Context) {
        val badgeLabel = context.getString(R.string.settings_onedrive_badge_write_detected)
        val signOutLabel = context.getString(R.string.settings_onedrive_sign_out)
        reveal(hasText(badgeLabel))
        val badge = boundsOfText(badgeLabel)
        val signOut = boundsOf(buttonMatcher(signOutLabel))
        val layout = textLayout(badgeLabel)
        assertTextNotClipped(layout, "the write-detected badge must stay complete")
        assertEquals("the shared-row badge must stay on one line", 1, layout.lineCount)
        assertTrue(
            "the write-detected badge must share the Sign out row " +
                "(badge=$badge, sign out=$signOut)",
            badge.top.value < signOut.bottom.value && signOut.top.value < badge.bottom.value
        )
        assertTrue(
            "sharing the row must keep the badge clear of Sign out " +
                "(badge right=${badge.right.value}, sign out left=${signOut.left.value})",
            badge.right.value <= signOut.left.value + 1f
        )
    }

    /**
     * At 360dp + normal text with Chinese labels the real font widths sit near the shared-row
     * boundary, so the rule verified here is that the badge is complete and never overlaps Sign
     * out: either it shares the row with a clear gap or moves to its own row below the button.
     * The forced own-row case is covered at 200% text, and the shared row at 411dp.
     */
    private fun assertWriteDetectedBadgeCompleteAtNarrowChineseWidth(context: Context) {
        val badgeLabel = context.getString(R.string.settings_onedrive_badge_write_detected)
        val signOutLabel = context.getString(R.string.settings_onedrive_sign_out)
        reveal(hasText(badgeLabel))
        val badge = boundsOfText(badgeLabel)
        val signOut = boundsOf(buttonMatcher(signOutLabel))
        val layout = textLayout(badgeLabel)
        assertTextNotClipped(layout, "the write-detected badge must stay complete")
        assertEquals("the write-detected badge must stay on one line", 1, layout.lineCount)
        val sharesRow = badge.top.value < signOut.bottom.value &&
            signOut.top.value < badge.bottom.value
        if (sharesRow) {
            assertTrue(
                "a shared-row badge must stay clear of Sign out " +
                    "(badge right=${badge.right.value}, sign out left=${signOut.left.value})",
                badge.right.value <= signOut.left.value + 1f
            )
        } else {
            assertTrue(
                "an own-row badge must sit below Sign out " +
                    "(sign out bottom=${signOut.bottom.value}, badge top=${badge.top.value})",
                badge.top.value >= signOut.bottom.value - 1f
            )
        }
    }

    private fun assertFooterStacked(context: Context, countText: String) {
        val refetchLabel = context.getString(R.string.settings_sync_full_again)
        val hint = context.getString(R.string.settings_sync_full_hint)
        reveal(hasText(countText))
        val counts = boundsOfText(countText)
        val refetch = boundsOf(buttonMatcher(refetchLabel))
        assertTrue(
            "at 200% text the re-fetch block must move below the sync counts " +
                "(counts bottom=${counts.bottom.value}, refetch top=${refetch.top.value})",
            refetch.top.value >= counts.bottom.value - 1f
        )
        val layout = textLayout(hint)
        assertTextNotClipped(layout, "the stacked re-fetch hint must not be clipped")
    }

    private fun assertFooterSharesRow(context: Context, countText: String) {
        val refetchLabel = context.getString(R.string.settings_sync_full_again)
        reveal(hasText(countText))
        val counts = boundsOfText(countText)
        val refetch = boundsOf(buttonMatcher(refetchLabel))
        assertTrue(
            "the sync counts must keep a positive width",
            widthDp(counts) > 0f
        )
        assertTrue(
            "the re-fetch control must keep a positive width",
            widthDp(refetch) > 0f
        )
        assertTrue(
            "at normal text the sync counts and re-fetch block must share a row " +
                "(counts=$counts, refetch=$refetch)",
            counts.top.value < refetch.bottom.value && refetch.top.value < counts.bottom.value
        )
        assertTrue(
            "the re-fetch control must sit to the right of the sync counts",
            refetch.left.value > counts.left.value
        )
    }

    private fun assertPasteCallbackLabelFits(context: Context) {
        val toggle = context.getString(R.string.settings_paste_callback_toggle)
        reveal(buttonMatcher(toggle))
        composeRule.onNode(buttonMatcher(toggle)).performClick()
        composeRule.waitForIdle()
        val fieldLabel = context.getString(R.string.settings_paste_callback_field)
        val layout = textLayout(fieldLabel)
        assertTextNotClipped(
            layout,
            "\"$fieldLabel\" must not be clipped in its field at 200% text"
        )
    }

    private fun editableText(node: SemanticsNodeInteraction): String =
        node.fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun dialogScrollNode(): SemanticsNode =
        composeRule.onNode(
            hasScrollAction() and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                hasAnyAncestor(isDialog())
        ).fetchSemanticsNode()

    private fun assertDialogBodyScrolls() {
        val scroll = dialogScrollNode()
        val range = scroll.config[SemanticsProperties.VerticalScrollAxisRange]
        assertTrue(
            "the long dialog body must overflow its viewport so it can scroll, got " +
                range.maxValue(),
            range.maxValue() > 0f
        )
    }

    private fun assertNoDialogIsOpen() {
        assertTrue(
            "the dialog must be gone",
            composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty()
        )
    }

    /**
     * Runs [block] with the Activity's resources configuration switched to English and a chosen
     * density / font scale, restoring the original configuration afterwards.
     *
     * AlertDialogs open in their own window and re-provide LocalContext, LocalConfiguration and
     * LocalDensity from the Activity's resources, so dialog content ignores the composition
     * locals that render the settings pane. Replacing the Activity configuration lets the real
     * dialogs be tested at the phone width and 200% text, and keeps their labels English on both
     * emulator locales.
     */
    @Suppress("DEPRECATION")
    private fun withActivityResources(
        fontScaleValue: Float,
        densityScale: Float?,
        block: () -> Unit
    ) {
        val resources = composeRule.activity.resources
        val originalConfiguration = Configuration(resources.configuration)
        val originalMetrics = DisplayMetrics().apply { setTo(resources.displayMetrics) }
        val overrideConfiguration = Configuration(originalConfiguration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
            fontScale = fontScaleValue
            if (densityScale != null) {
                densityDpi = (densityScale * 160f).toInt()
                val widthDp = (originalMetrics.widthPixels / densityScale).toInt()
                val heightDp = (originalMetrics.heightPixels / densityScale).toInt()
                screenWidthDp = widthDp
                screenHeightDp = heightDp
                smallestScreenWidthDp = minOf(widthDp, heightDp)
            }
        }
        val overrideMetrics = DisplayMetrics().apply {
            setTo(originalMetrics)
            if (densityScale != null) {
                densityDpi = (densityScale * 160f).toInt()
                density = densityScale
            }
            scaledDensity = density * fontScaleValue
        }
        resources.updateConfiguration(overrideConfiguration, overrideMetrics)
        try {
            block()
        } finally {
            resources.updateConfiguration(originalConfiguration, originalMetrics)
        }
    }

    // ------------------------------------------------------------------
    // Width decisions (SettingsWidthModelTest -> rendered settings)
    // ------------------------------------------------------------------

    @Test
    fun englishSettingsWidthDecisionsAt360dpNormalText() {
        composeRule.setContent {
            SettingsContent(
                context = englishContext,
                width = 360.dp,
                fontScale = 1f,
                densityScale = 1f,
                settings = settingsSnapshot(oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED),
                syncState = syncedState()
            )
        }
        composeRule.waitForIdle()

        val exportLabel = englishText(R.string.settings_backup_export_action)
        val importLabel = englishText(R.string.settings_backup_import_action)
        assertBackupButtonsStacked(englishContext, expectSingleLine = true)
        reveal(buttonMatcher(exportLabel))
        assertEquals(
            "an English backup button spans the card content width",
            292f,
            widthDp(boundsOf(buttonMatcher(exportLabel))),
            2f
        )
        assertEquals(
            "the import button also spans the card content width",
            292f,
            widthDp(boundsOf(buttonMatcher(importLabel))),
            2f
        )

        assertCacheOptionsInOneRow(englishContext)

        assertPostureValueStacks(
            englishContext,
            R.string.settings_posture_zotero_write_access
        )

        assertWriteDetectedBadgeOwnRow(englishContext, expectSingleLine = false)

        assertFooterSharesRow(englishContext, syncCountText(englishContext))
    }

    @Test
    fun chineseSettingsWidthDecisionsAt360dpNormalText() {
        composeRule.setContent {
            SettingsContent(
                context = chineseContext,
                width = 360.dp,
                fontScale = 1f,
                densityScale = 1f,
                settings = settingsSnapshot(oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED),
                syncState = syncedState()
            )
        }
        composeRule.waitForIdle()

        assertBackupButtonsShareRow(chineseContext, expectedButtonWidthDp = 141f)
        assertCacheOptionsInOneRow(chineseContext)
        assertPostureValueInline(chineseContext, R.string.settings_posture_zotero_write_access)
        assertWriteDetectedBadgeCompleteAtNarrowChineseWidth(chineseContext)
        assertFooterSharesRow(chineseContext, syncCountText(chineseContext))
    }

    @Test
    fun englishSettingsWidthDecisionsAt360dpTwoHundredPercentText() {
        composeRule.setContent {
            SettingsContent(
                context = englishContext,
                width = 360.dp,
                fontScale = 2f,
                densityScale = 1f,
                settings = settingsSnapshot(oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED),
                syncState = syncedState()
            )
        }
        composeRule.waitForIdle()

        assertBackupButtonsStacked(englishContext, expectSingleLine = false)
        assertCacheOptionsFlowIntoRows(englishContext)
        assertPostureValueStacks(englishContext, R.string.settings_posture_zotero_write_access)
        assertWriteDetectedBadgeOwnRow(englishContext, expectSingleLine = false)
        assertFooterStacked(englishContext, syncCountText(englishContext))
        assertPasteCallbackLabelFits(englishContext)
    }

    @Test
    fun chineseSettingsWidthDecisionsAt360dpTwoHundredPercentText() {
        composeRule.setContent {
            SettingsContent(
                context = chineseContext,
                width = 360.dp,
                fontScale = 2f,
                densityScale = 1f,
                settings = settingsSnapshot(oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED),
                syncState = syncedState()
            )
        }
        composeRule.waitForIdle()

        assertBackupButtonsStacked(chineseContext, expectSingleLine = true)
        assertCacheOptionsFlowIntoRows(chineseContext)
        assertPostureValueStacks(chineseContext, R.string.settings_posture_zotero_write_access)
        assertWriteDetectedBadgeOwnRow(chineseContext, expectSingleLine = false)
        assertFooterStacked(chineseContext, syncCountText(chineseContext))
    }

    @Test
    fun chineseWriteDetectedBadgeSharesTheRowAtFourElevenDp() {
        composeRule.setContent {
            SettingsContent(
                context = chineseContext,
                width = 411.dp,
                fontScale = 1f,
                densityScale = 1f,
                settings = settingsSnapshot(oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED),
                syncState = syncedState()
            )
        }
        composeRule.waitForIdle()

        assertWriteDetectedBadgeSharesRow(chineseContext)
        assertBackupButtonsShareRow(chineseContext, expectedButtonWidthDp = 166.5f)
        assertCacheOptionsInOneRow(chineseContext)
    }

    // ------------------------------------------------------------------
    // English layout risks at 360dp + 200% text (SettingsEnglishLayoutContractTest)
    // ------------------------------------------------------------------

    @Test
    fun settingsEnglishLabelsFitA360dpScreenAtTwoHundredPercentText() {
        composeRule.setContent {
            SettingsContent(
                context = englishContext,
                width = 360.dp,
                fontScale = 2f,
                densityScale = 1f,
                settings = settingsSnapshot(oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED),
                syncState = syncedState()
            )
        }
        composeRule.waitForIdle()

        // Stacked backup buttons fill the 292dp card content and keep the production gap.
        val exportLabel = englishText(R.string.settings_backup_export_action)
        val importLabel = englishText(R.string.settings_backup_import_action)
        assertBackupButtonsStacked(englishContext, expectSingleLine = false)
        reveal(buttonMatcher(exportLabel))
        val export = boundsOf(buttonMatcher(exportLabel))
        val import = boundsOf(buttonMatcher(importLabel))
        assertEquals(
            "the stacked export button must span the card content width",
            292f,
            widthDp(export),
            2f
        )
        assertEquals(
            "the stacked import button must span the card content width",
            292f,
            widthDp(import),
            2f
        )
        assertEquals(
            "the stacked buttons keep the production gap",
            BACKUP_ACTION_GAP_DP,
            import.top.value - export.bottom.value,
            1.5f
        )

        // Cache options flow into fewer than five columns with equal widths.
        assertCacheOptionsFlowIntoRows(englishContext)

        // The write-scope value gets its own line and the whole sentence stays visible.
        assertPostureValueStacks(englishContext, R.string.settings_posture_zotero_write_access)

        // The WRITE_DETECTED badge is rendered and leaves the Sign out row.
        assertWriteDetectedBadgeOwnRow(englishContext, expectSingleLine = false)

        // The re-fetch block stacks below the counts and its hint stays within three lines.
        assertFooterStacked(englishContext, syncCountText(englishContext))

        // The expanded paste-callback label fits the outlined field.
        assertPasteCallbackLabelFits(englishContext)
    }

    @Test
    fun onlyNonSecretSettingsDraftsSurviveStateRestoration() =
        withActivityResources(fontScaleValue = 1f, densityScale = null) {
        val restorationTester = StateRestorationTester(composeRule)
        val snapshot = settingsSnapshot(oneDriveClientId = null)
        restorationTester.setContent {
            SettingsContent(
                context = englishContext,
                width = 360.dp,
                fontScale = 1f,
                densityScale = 1f,
                settings = snapshot,
                syncState = null,
                onPasteOneDriveCallback = {}
            )
        }
        composeRule.waitForIdle()

        val passwordMatcher = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
        val zoteroKey = "synthetic-zotero-key"
        reveal(passwordMatcher)
        composeRule.onNode(passwordMatcher).performTextInput(zoteroKey)
        composeRule.waitForIdle()
        assertEquals(
            "the Key field must hold the typed secret before restoration",
            zoteroKey.length,
            editableText(composeRule.onNode(passwordMatcher)).length
        )

        val clientId = "12345678-abcd-1234-abcd-1234567890ab"
        val clientIdMatcher = hasContentDescription(
            englishText(R.string.settings_onedrive_client_id_content_description)
        ) and hasSetTextAction()
        reveal(clientIdMatcher)
        composeRule.onNode(clientIdMatcher).performTextReplacement(clientId)
        composeRule.waitForIdle()
        assertEquals(clientId, editableText(composeRule.onNode(clientIdMatcher)))

        val basePath = "MyFolder"
        val basePathMatcher = hasSetTextAction() and hasText(
            englishText(R.string.settings_onedrive_base_path_label)
        )
        reveal(basePathMatcher)
        composeRule.onNode(basePathMatcher).performTextReplacement(basePath)
        composeRule.waitForIdle()
        assertEquals(basePath, editableText(composeRule.onNode(basePathMatcher)))

        val toggleLabel = englishText(R.string.settings_paste_callback_toggle)
        reveal(buttonMatcher(toggleLabel))
        composeRule.onNode(buttonMatcher(toggleLabel)).performClick()
        composeRule.waitForIdle()
        val callbackUrl = "zoterood://oauth/callback?code=secret&state=synthetic"
        val callbackLabel = englishText(R.string.settings_paste_callback_field)
        val callbackMatcher = hasSetTextAction() and hasText(callbackLabel)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodes(callbackMatcher).fetchSemanticsNodes().isNotEmpty()
        }
        reveal(callbackMatcher)
        composeRule.onNode(callbackMatcher).performTextInput(callbackUrl)
        composeRule.waitForIdle()
        assertEquals(
            "the callback field must hold the pasted URL before restoration",
            callbackUrl.length,
            editableText(composeRule.onNode(callbackMatcher)).length
        )

        val exportLabel = englishText(R.string.settings_backup_export_action)
        reveal(buttonMatcher(exportLabel))
        composeRule.onNode(buttonMatcher(exportLabel)).performClick()
        composeRule.waitForIdle()
        assertTrue(
            "the export dialog must open",
            composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty()
        )
        val minPassphraseLength = ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
        val passphraseLabel = englishText(
            R.string.settings_backup_passphrase_label,
            minPassphraseLength
        )
        val confirmPassphraseLabel = englishText(R.string.settings_backup_passphrase_confirm_label)
        val passphraseMatcher = hasSetTextAction() and hasText(passphraseLabel) and
            hasAnyAncestor(isDialog())
        val confirmPassphraseMatcher = hasSetTextAction() and hasText(confirmPassphraseLabel) and
            hasAnyAncestor(isDialog())
        val backupPassphrase = "correct-horse-battery"
        composeRule.onNode(passphraseMatcher)
            .performScrollTo()
            .performTextReplacement(backupPassphrase)
        composeRule.onNode(confirmPassphraseMatcher)
            .performScrollTo()
            .performTextReplacement(backupPassphrase)
        composeRule.waitForIdle()
        assertEquals(
            "the passphrase field must hold the typed secret before restoration",
            backupPassphrase.length,
            editableText(composeRule.onNode(passphraseMatcher)).length
        )

        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitForIdle()
        assertNoDialogIsOpen()

        // Non-secret configuration drafts survive.
        reveal(clientIdMatcher)
        assertEquals(
            "the Azure client ID is configuration and must survive restoration",
            clientId,
            editableText(composeRule.onNode(clientIdMatcher))
        )
        reveal(basePathMatcher)
        assertEquals(
            "the base path is configuration and must survive restoration",
            basePath,
            editableText(composeRule.onNode(basePathMatcher))
        )

        // The Zotero API Key stays out of the saved state.
        reveal(passwordMatcher)
        assertEquals(
            "the Zotero API Key must not survive state restoration",
            "",
            editableText(composeRule.onNode(passwordMatcher))
        )

        // The callback URL and its expanded field are plain remembers.
        assertTrue(
            "the pasted-callback field must be collapsed again after restoration",
            composeRule.onAllNodes(callbackMatcher).fetchSemanticsNodes().isEmpty()
        )
        reveal(buttonMatcher(toggleLabel))
        composeRule.onNode(buttonMatcher(toggleLabel)).performClick()
        composeRule.waitForIdle()
        reveal(callbackMatcher)
        assertEquals(
            "the pasted callback URL must not survive state restoration",
            "",
            editableText(composeRule.onNode(callbackMatcher))
        )

        // Re-opening the export dialog shows empty passphrase fields again.
        reveal(buttonMatcher(exportLabel))
        composeRule.onNode(buttonMatcher(exportLabel)).performClick()
        composeRule.waitForIdle()
        assertTrue(
            "the export dialog must open again after restoration",
            composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().isNotEmpty()
        )
        composeRule.onNode(passphraseMatcher).performScrollTo()
        assertEquals(
            "the backup passphrase must not survive state restoration",
            "",
            editableText(composeRule.onNode(passphraseMatcher))
        )
        composeRule.onNode(confirmPassphraseMatcher).performScrollTo()
        assertEquals(
            "the backup confirmation passphrase must not survive state restoration",
            "",
            editableText(composeRule.onNode(confirmPassphraseMatcher))
        )
        composeRule.onNode(
            dialogNodeMatcher(buttonMatcher(englishText(R.string.settings_backup_cancel)))
        ).performClick()
        composeRule.waitForIdle()
        assertNoDialogIsOpen()
        }

    @Test
    fun longSettingsDialogBodiesScrollAtTwoHundredPercentText() =
        withActivityResources(fontScaleValue = 2f, densityScale = 4f) {
            val keyValidation = mutableStateOf<ZoteroKeyValidationUiState>(
                ZoteroKeyValidationUiState.Idle
            )
            var accountSwitchCancelled = false
            composeRule.setContent {
                ZoteroStudyTheme(darkTheme = false) {
                    SettingsScreen(
                        settings = settingsSnapshot(),
                        syncProgress = SyncProgress(),
                        syncState = null,
                        oneDriveAccount = OneDriveAccountInfo(),
                        cacheStats = CacheStats(),
                        keyValidationState = keyValidation.value,
                        onBack = {},
                        onValidateAndSaveZoteroKey = {},
                        onCancelZoteroAccountSwitch = {
                            accountSwitchCancelled = true
                            keyValidation.value = ZoteroKeyValidationUiState.Idle
                        },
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
                        onExportConfigBackup = { _, _ ->
                            Result.success<ByteArray>(ByteArray(0))
                        },
                        onInspectConfigBackup = { _, _ ->
                            Result.failure<ConfigBackupImportPlan>(IllegalStateException("unused"))
                        },
                        onApplyConfigBackup = { _, _ ->
                            Result.failure<String>(IllegalStateException("unused"))
                        },
                        onCopyFeedback = {},
                        onPasteOneDriveCallback = {},
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            composeRule.waitForIdle()

            // 1. Clear-all confirmation: long body scrolls inside the 320dp cap, confirm stays put.
            val clearAllLabel = englishText(R.string.settings_clear_all_action)
            reveal(buttonMatcher(clearAllLabel))
            composeRule.onNode(buttonMatcher(clearAllLabel)).performClick()
            composeRule.waitForIdle()
            composeRule.onNode(
                dialogNodeMatcher(hasText(englishText(R.string.settings_clear_all_dialog_title)))
            ).assertIsDisplayed()
            val clearAllBody = englishText(R.string.settings_clear_all_dialog_body)
            composeRule.onNode(dialogNodeMatcher(hasText(clearAllBody))).assertExists()
            val clearAllScroll = dialogScrollNode()
            assertTrue(
                "the clear-all dialog body must scroll at 200% text",
                clearAllScroll.config[SemanticsProperties.VerticalScrollAxisRange].maxValue() > 0f
            )
            val clearAllScrollHeight = heightDp(
                composeRule.onNode(
                    hasScrollAction() and
                        SemanticsMatcher.keyIsDefined(
                            SemanticsProperties.VerticalScrollAxisRange
                        ) and hasAnyAncestor(isDialog())
                ).getUnclippedBoundsInRoot()
            )
            assertTrue(
                "the clear-all dialog body must stay within the 320dp cap, got " +
                    "${clearAllScrollHeight}dp",
                clearAllScrollHeight <= 320f + 1f
            )
            composeRule.onNode(
                dialogNodeMatcher(
                    buttonMatcher(englishText(R.string.settings_clear_all_confirm))
                )
            ).assertIsDisplayed()
            composeRule.onNode(
                dialogNodeMatcher(buttonMatcher(englishText(R.string.settings_clear_all_cancel)))
            ).performClick()
            composeRule.waitForIdle()
            assertNoDialogIsOpen()

            // 2. Account-switch confirmation: long disclosure scrolls, confirm stays outside.
            composeRule.runOnIdle {
                keyValidation.value = ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
                    keyInfo = ZoteroKeyInfo(
                        userId = "222",
                        username = "bob",
                        key = "synthetic-key",
                        canReadLibrary = true
                    ),
                    currentUserId = "111",
                    currentUsername = "alice"
                )
            }
            composeRule.waitForIdle()
            composeRule.onNode(
                dialogNodeMatcher(
                    hasText(englishText(R.string.data_zotero_account_switch_key_confirm_title))
                )
            ).assertIsDisplayed()
            composeRule.onNode(
                dialogNodeMatcher(
                    buttonMatcher(
                        englishText(R.string.data_zotero_account_switch_key_confirm_action)
                    )
                )
            ).assertIsDisplayed()
            assertDialogBodyScrolls()
            val accountSwitchScrollHeight = heightDp(
                composeRule.onNode(
                    hasScrollAction() and
                        SemanticsMatcher.keyIsDefined(
                            SemanticsProperties.VerticalScrollAxisRange
                        ) and hasAnyAncestor(isDialog())
                ).getUnclippedBoundsInRoot()
            )
            assertTrue(
                "the account-switch dialog body must stay within the 320dp cap, got " +
                    "${accountSwitchScrollHeight}dp",
                accountSwitchScrollHeight <= 320f + 1f
            )
            composeRule.onNode(
                dialogNodeMatcher(
                    buttonMatcher(englishText(R.string.settings_account_switch_cancel))
                )
            ).performClick()
            composeRule.waitForIdle()
            assertTrue("the account-switch cancel callback must run", accountSwitchCancelled)
            assertNoDialogIsOpen()

            // 3. Config-backup export dialog: scrolling body, passphrase field reachable, confirm
            //    button stays on screen.
            val exportLabel = englishText(R.string.settings_backup_export_action)
            reveal(buttonMatcher(exportLabel))
            composeRule.onNode(buttonMatcher(exportLabel)).performClick()
            composeRule.waitForIdle()
            composeRule.onNode(
                dialogNodeMatcher(
                    hasText(englishText(R.string.settings_backup_export_dialog_title))
                )
            ).assertIsDisplayed()
            assertDialogBodyScrolls()
            val minPassphraseLength = ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            val passphraseLabel = englishText(
                R.string.settings_backup_passphrase_label,
                minPassphraseLength
            )
            composeRule.onNode(
                dialogNodeMatcher(hasSetTextAction() and hasText(passphraseLabel))
            ).performScrollTo().assertIsDisplayed()
            composeRule.onNode(
                dialogNodeMatcher(
                    buttonMatcher(englishText(R.string.settings_backup_choose_location))
                )
            ).assertIsDisplayed()
        }
}

@Composable
private fun SettingsContent(
    context: Context,
    width: Dp,
    fontScale: Float,
    densityScale: Float,
    settings: AppSettingsSnapshot,
    syncState: SyncStateEntity?,
    keyValidationState: ZoteroKeyValidationUiState = ZoteroKeyValidationUiState.Idle,
    onPasteOneDriveCallback: ((String) -> Unit)? = {},
    onCancelZoteroAccountSwitch: () -> Unit = {}
) {
    val activityResultRegistryOwner = requireNotNull(LocalActivityResultRegistryOwner.current)
    ZoteroStudyTheme(darkTheme = false) {
        CompositionLocalProvider(
            LocalContext provides context,
            LocalActivityResultRegistryOwner provides activityResultRegistryOwner,
            LocalDensity provides Density(density = densityScale, fontScale = fontScale)
        ) {
            Box(
                modifier = Modifier
                    .requiredWidth(width)
                    .requiredHeight(1000.dp)
                    // The host is sized in pixels at the composition's density, so the soft
                    // keyboard's raw pixel inset would reach the settings list through its
                    // imePadding() and shrink the viewport to a sliver while text is typed,
                    // on platform frames the test clock does not control. The keyboard is not
                    // what this file measures, so the host consumes that inset and the list
                    // keeps the host's own height for every test.
                    .consumeWindowInsets(WindowInsets.ime)
            ) {
                SettingsScreen(
                    settings = settings,
                    syncProgress = SyncProgress(),
                    syncState = syncState,
                    oneDriveAccount = OneDriveAccountInfo(),
                    cacheStats = CacheStats(),
                    keyValidationState = keyValidationState,
                    onBack = {},
                    onValidateAndSaveZoteroKey = {},
                    onCancelZoteroAccountSwitch = onCancelZoteroAccountSwitch,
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
                    onExportConfigBackup = { _, _ ->
                        Result.success<ByteArray>(ByteArray(0))
                    },
                    onInspectConfigBackup = { _, _ ->
                        Result.failure<ConfigBackupImportPlan>(IllegalStateException("unused"))
                    },
                    onApplyConfigBackup = { _, _ ->
                        Result.failure<String>(IllegalStateException("unused"))
                    },
                    onCopyFeedback = {},
                    onPasteOneDriveCallback = onPasteOneDriveCallback,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}
