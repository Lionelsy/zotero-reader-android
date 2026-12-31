package io.github.lionelsy.zoteroreader.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.view.View
import androidx.annotation.StringRes
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error as semanticsError
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.lionelsy.zoteroreader.BuildConfig
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.backup.BackupPassphraseStrength
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupDocumentWriter
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPassphrasePolicy
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.domain.AppLanguage
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.OAuthConstants
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.ui.SystemPickerLaunchResult
import io.github.lionelsy.zoteroreader.ui.UpdateCheckUiState
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import io.github.lionelsy.zoteroreader.ui.horizontalSafeDrawingPadding
import io.github.lionelsy.zoteroreader.ui.launchSystemPicker
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.sidebar.FirstRunGuideCopy
import io.github.lionelsy.zoteroreader.ui.sidebar.SyncCopy
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import io.github.lionelsy.zoteroreader.ui.sidebar.UiTerms
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMastheadRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteSectionRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.LocalDarkTheme
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.appLanguage
import io.github.lionelsy.zoteroreader.util.setAppLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Which field the Settings screen should focus when opened. Defined next to the screen so the
 * settings surface compiles independently of the ViewModel; the host may pass
 * [SettingsFocus.ZOTERO_KEY] to jump straight into the API Key field from the first-run guide.
 */
enum class SettingsFocus { NONE, ZOTERO_KEY, ONEDRIVE }

private data class CacheLimitOption(
    val label: String? = null,
    @StringRes val labelRes: Int? = null,
    val bytes: Long
)

private val CACHE_LIMIT_OPTIONS = listOf(
    CacheLimitOption(label = "500MB", bytes = 500L * 1024L * 1024L),
    CacheLimitOption(label = "1GB", bytes = 1L * 1024L * 1024L * 1024L),
    CacheLimitOption(label = "2GB", bytes = 2L * 1024L * 1024L * 1024L),
    CacheLimitOption(label = "5GB", bytes = 5L * 1024L * 1024L * 1024L),
    CacheLimitOption(
        labelRes = R.string.settings_cache_limit_option_unlimited,
        bytes = MainViewModel.UNLIMITED_CACHE_BYTES
    )
)

// ---------------------------------------------------------------------------------------------
// Width models for the English layout fixes below.
//
// Compose measures text at runtime; these decisions take the measured widths as floats so the
// same rule can be exercised on the JVM (SettingsWidthDecisionTest). Each constant mirrors a
// composable's padding exactly; changing the composable means changing the constant.
// ---------------------------------------------------------------------------------------------

/** Gap between the two config-backup buttons (horizontal and, when stacked, vertical). */
internal const val BACKUP_ACTION_GAP_DP = 10f

/** Content padding on each side of a config-backup button. */
internal const val BACKUP_ACTION_HORIZONTAL_PADDING_DP = 12f

internal const val BACKUP_ACTION_ICON_DP = 16f
internal const val BACKUP_ACTION_ICON_GAP_DP = 6f

/**
 * True when the two backup buttons must stack: sharing one row would leave less width for the
 * label than it needs, which split "Export encrypted backup" over several lines inside a
 * 141dp button (360dp screen, values-en).
 */
internal fun backupActionsStack(availableWidthDp: Float, longestLabelWidthDp: Float): Boolean {
    val perButton = ((availableWidthDp - BACKUP_ACTION_GAP_DP) / 2f).coerceAtLeast(0f)
    val labelSpace = perButton - 2f * BACKUP_ACTION_HORIZONTAL_PADDING_DP -
        BACKUP_ACTION_ICON_DP - BACKUP_ACTION_ICON_GAP_DP
    return longestLabelWidthDp > labelSpace
}

/** Gap between cache-limit segments. */
internal const val CACHE_LIMIT_OPTION_GAP_DP = 2f

/** Space the label needs inside its segment besides its measured glyph width. */
internal const val CACHE_LIMIT_OPTION_LABEL_ROOM_DP = 4f

/** Minimum touch target width of one cache-limit segment. */
internal const val CACHE_LIMIT_OPTION_MIN_WIDTH_DP = 48f

/**
 * How many equal-width cache-limit segments fit one row. Five columns at 360dp leave ~55dp each;
 * "Unlimited" needs ~95dp at 200% text, so the row used to break the word across two lines and
 * clip it against the rounded corners. Each segment also keeps the 48dp minimum touch target
 * width, so a narrow 320dp phone drops to four columns instead of squeezing every option under
 * 48dp. The result is 5 for every Chinese layout at 360dp (1x and 2x) and for English at 1x, and
 * drops when the measured label or the minimum touch target no longer fits.
 */
internal fun cacheLimitColumnCount(availableWidthDp: Float, widestLabelWidthDp: Float): Int {
    val needed = maxOf(
        widestLabelWidthDp + CACHE_LIMIT_OPTION_LABEL_ROOM_DP,
        CACHE_LIMIT_OPTION_MIN_WIDTH_DP
    )
    for (columns in CACHE_LIMIT_OPTIONS.size downTo 1) {
        val width = cacheLimitOptionWidthDp(availableWidthDp, columns)
        if (width >= needed) return columns
    }
    return 1
}

/**
 * Equal width of one cache-limit segment when [columns] share [availableWidthDp]. The half-dp
 * safety margin keeps each segment's dp→px rounding from pushing the last segment of a full row
 * onto its own line.
 */
internal fun cacheLimitOptionWidthDp(availableWidthDp: Float, columns: Int): Float =
    (availableWidthDp - CACHE_LIMIT_OPTION_GAP_DP * (columns - 1)) / columns - 0.5f

/** Gap between a security-posture label and its value when they share one line. */
internal const val SECURITY_POSTURE_LABEL_GAP_DP = 8f

/**
 * True when the value cannot share a line with its label. The English write-scope value
 * "Has write access (a read-only key is recommended)" measured about 270dp at 1x; the inline
 * value column had ~200dp and ellipsized "read-only key is recommended" away.
 */
internal fun securityPostureValueStacks(
    availableWidthDp: Float,
    labelWidthDp: Float,
    valueWidthDp: Float
): Boolean = labelWidthDp + SECURITY_POSTURE_LABEL_GAP_DP + valueWidthDp > availableWidthDp

/** Fixed part of a status pill: 13dp icon, 4dp gap and 8dp padding on each side. */
internal const val STATUS_PILL_FIXED_WIDTH_DP = 33f

/** A TextButton never shrinks below 58dp and pads 12dp each side of its label. */
internal const val SIGN_OUT_BUTTON_MIN_WIDTH_DP = 58f
internal const val SIGN_OUT_BUTTON_HORIZONTAL_PADDING_DP = 12f

internal fun signOutButtonWidthDp(labelWidthDp: Float): Float =
    maxOf(SIGN_OUT_BUTTON_MIN_WIDTH_DP, labelWidthDp + 2f * SIGN_OUT_BUTTON_HORIZONTAL_PADDING_DP)

/**
 * True when the OneDrive scope badge needs its own row. In the shared row the badge was limited
 * to the width left by "Sign out" (~200dp) and wrapped into a tall block at 200% text.
 */
internal fun oneDriveBadgeNeedsOwnRow(
    availableWidthDp: Float,
    badgeWidthDp: Float,
    signOutWidthDp: Float
): Boolean = badgeWidthDp > availableWidthDp - signOutWidthDp

/** Below this width (or from 150% text) the re-fetch block moves under the sync counts. */
internal const val SYNC_FOOTER_SIDE_BY_SIDE_MIN_WIDTH_DP = 280f

/**
 * True when the sync counts and the re-fetch block cannot share a row. The block used to take
 * its intrinsic width; the two-line English hint measured the whole card width and left the
 * counts with no width at all.
 */
internal fun syncFooterStacks(availableWidthDp: Float, fontScale: Float): Boolean =
    availableWidthDp < SYNC_FOOTER_SIDE_BY_SIDE_MIN_WIDTH_DP || fontScale >= 1.5f

/** Packaged with the APK; read locally so the policy works with no network and no public URL. */
private const val PRIVACY_POLICY_ASSET = "privacy_policy.txt"

/**
 * License and notice texts copied from the repository root and `third_party/licenses/` into the
 * APK. The release workflow verifies every packaged copy against its source before upload, so the
 * in-app reader never needs a network request or an external URL.
 */
private const val LICENSES_ASSET_DIR = "licenses"

private data class LicenseDocument(
    val assetName: String,
    val title: String? = null,
    @StringRes val titleRes: Int? = null,
    @StringRes val subtitleRes: Int
)

private val LICENSE_DOCUMENTS = listOf(
    LicenseDocument(
        assetName = "LICENSE",
        title = "Apache License 2.0",
        subtitleRes = R.string.settings_license_subtitle_apache
    ),
    LicenseDocument(
        assetName = "NOTICE",
        titleRes = R.string.settings_license_title_notice,
        subtitleRes = R.string.settings_license_subtitle_notice
    ),
    LicenseDocument(
        assetName = "MPL-2.0.txt",
        title = "Mozilla Public License 2.0",
        subtitleRes = R.string.settings_license_subtitle_okhttp_public_suffix
    ),
    LicenseDocument(
        assetName = "okhttp-publicsuffix-NOTICE.txt",
        title = "Public Suffix List NOTICE",
        subtitleRes = R.string.settings_license_subtitle_mpl_notice
    ),
    LicenseDocument(
        assetName = "protobuf-BSD-3-Clause.txt",
        titleRes = R.string.settings_license_title_protobuf,
        subtitleRes = R.string.settings_license_subtitle_protobuf
    ),
    LicenseDocument(
        assetName = "INDEX.txt",
        titleRes = R.string.settings_license_title_index,
        subtitleRes = R.string.settings_license_subtitle_index
    )
)

/**
 * Azure "Application (client) ID" is always a GUID. Rejecting obvious paste mistakes (tenant ID,
 * secret value, extra prose) before the browser opens gives a fix the user can act on, instead of a
 * Microsoft error page.
 */
internal val AZURE_CLIENT_ID_PATTERN =
    Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

/**
 * Pure Kotlin rules behind the "Reader comfort" card of the Settings screen: which of the four
 * paper-tint tiles is selected, what the legacy night-invert switch shows beside them, and the
 * fixed tile order, tags and labels. Both the tiles and the legacy switch read the same single
 * resolved tint, so the two controls can never disagree. Kept free of Compose UI so JVM tests can
 * drive it directly.
 */
internal object SettingsReaderComfortPolicy {
    const val PAPER_TINT_TILE_COUNT = 4
    const val PAPER_TINT_TILE_GAP_DP = 8f

    fun effectiveTint(storedTint: PdfPaperTint?, legacyNightInvert: Boolean, appDarkTheme: Boolean): PdfPaperTint =
        PdfReadingComfort.resolvePaperTint(storedTint, legacyNightInvert, appDarkTheme)

    fun nightSwitchChecked(storedTint: PdfPaperTint?, legacyNightInvert: Boolean, appDarkTheme: Boolean): Boolean =
        effectiveTint(storedTint, legacyNightInvert, appDarkTheme).isNight

    fun paperTintTag(tint: PdfPaperTint): String = "settings_paper_tint_" + tint.name.lowercase()

    fun paperTintLabelRes(tint: PdfPaperTint): Int = when (tint) {
        PdfPaperTint.ORIGINAL_WHITE -> R.string.settings_reader_comfort_tint_original_white
        PdfPaperTint.WARM_PAPER -> R.string.settings_reader_comfort_tint_warm_paper
        PdfPaperTint.SOFT_GRAY -> R.string.settings_reader_comfort_tint_soft_gray
        PdfPaperTint.NIGHT -> R.string.settings_reader_comfort_tint_night
    }

    fun paperTintTileWidthDp(availableWidthDp: Float, gapDp: Float = PAPER_TINT_TILE_GAP_DP): Float =
        (availableWidthDp - gapDp * (PAPER_TINT_TILE_COUNT - 1)) / PAPER_TINT_TILE_COUNT

    val PAPER_TINT_ORDER: List<PdfPaperTint> = listOf(
        PdfPaperTint.ORIGINAL_WHITE,
        PdfPaperTint.WARM_PAPER,
        PdfPaperTint.SOFT_GRAY,
        PdfPaperTint.NIGHT
    )
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettingsSnapshot,
    syncProgress: SyncProgress,
    syncState: SyncStateEntity?,
    oneDriveAccount: OneDriveAccountInfo,
    cacheStats: CacheStats,
    keyValidationState: ZoteroKeyValidationUiState,
    onBack: () -> Unit,
    // Step 1 of a Key change. A Key that turns out to belong to another Zotero account is NOT
    // saved by it: the state becomes AwaitingAccountSwitchConfirmation and the two callbacks
    // below deliver the user's answer.
    onValidateAndSaveZoteroKey: (String) -> Unit,
    onConfirmZoteroAccountSwitch: () -> Unit = {},
    onCancelZoteroAccountSwitch: () -> Unit = {},
    onSyncIncremental: () -> Unit,
    onSyncFull: () -> Unit,
    onSaveOneDriveConfig: (clientId: String, basePath: String, localMirrorPath: String) -> Unit,
    onUpdateLocalMirrorPath: (String) -> Unit = {},
    onSignInOneDrive: (clientId: String) -> Unit,
    onSignOutOneDrive: () -> Unit,
    onToggleShowAutoTags: (Boolean) -> Unit,
    onTogglePdfNightInvert: (Boolean) -> Unit,
    onUpdateCacheLimit: (Long) -> Unit,
    onClearAllPdfCache: () -> Unit,
    onClearAllCredentials: () -> Unit,
    // Portable encrypted backup of credentials/settings. Null keeps the card hidden for previews
    // and hosts that do not wire it yet. The import is two steps: `onInspect` decrypts and decides
    // (nothing written); `onApply` only runs directly when no account switch is involved, and with
    // `confirmedAccountSwitch = true` after the user agreed to the confirmation dialog.
    // `onExport` gets the export passphrase and whether the local reading progress is included.
    onExportConfigBackup: (suspend (CharArray, Boolean) -> Result<ByteArray>)? = null,
    onInspectConfigBackup: (suspend (ByteArray, CharArray) -> Result<ConfigBackupImportPlan>)? = null,
    onApplyConfigBackup:
        (suspend (ConfigBackupImportPlan, confirmedAccountSwitch: Boolean) -> Result<String>)? = null,
    onCopyFeedback: (String) -> Unit,
    // Runs an export/import action outside the screen's composition scope, so an Activity rebuild
    // (the app language, dark mode or font size changing) cannot cancel it after a wipe. Null
    // keeps the composition scope for previews and hosts that do not wire it.
    onRunConfigBackupAction: ((suspend () -> Unit) -> Unit)? = null,
    // True while such an action is running. The card's own busy state is gone after the rebuild
    // that the action survived, so this is what keeps its buttons from starting a second one.
    configBackupBusy: Boolean = false,
    modifier: Modifier = Modifier,
    onToggleAutoSync: ((Boolean) -> Unit)? = null,
    onSelectThemeMode: (ThemeMode) -> Unit = {},
    onSelectTranslationFormatPreference: (TranslationFormatPreference) -> Unit = {},
    initialFocus: SettingsFocus = SettingsFocus.NONE,
    // Called after the requested focus has been applied once. A rebuilt screen receives the same
    // request from the ViewModel and would otherwise scroll and steal focus a second time.
    onSettingsFocusConsumed: () -> Unit = {},
    onOpenExternalUrl: ((String) -> Unit)? = null,
    onPasteOneDriveCallback: ((String) -> Unit)? = null,
    // Browser hand-back is asynchronous: while a PKCE session is waiting, a second "sign in" tap
    // would replace the verifier/state and invalidate the link already open in the browser.
    oneDriveSignInPending: Boolean = false,
    oneDriveAuthBrowserLabel: String? = null,
    onCancelOneDriveSignIn: (() -> Unit)? = null,
    onSwitchOneDriveBrowser: (() -> Unit)? = null,
    isSyncing: Boolean = false,
    // Dedicated "clear all in progress" flag. The current host (MainScreen) already folds the
    // clearing state into `isSyncing`; accepting it separately lets a host wire it directly
    // without changing this screen again, and makes the intent of every gate below explicit.
    isClearingAllData: Boolean = false,
    // The manual update check: only a button tap starts it, and a null `onCheckForUpdates` keeps
    // the card out (a preview, a host that does not wire it); otherwise the card shows
    // `updateCheck` and its second button opens `releasesPageUrl`, or the release a check found.
    // Nothing here can start a check by itself.
    updateCheck: UpdateCheckUiState = UpdateCheckUiState.Idle,
    releasesPageUrl: String? = null,
    onCheckForUpdates: (() -> Unit)? = null,
    // Reader comfort: paper tint, keep-screen-on and double-tap smart fit. Null keeps the
    // corresponding control disabled for previews and hosts that do not wire it.
    onSelectPaperTint: ((PdfPaperTint) -> Unit)? = null,
    onToggleKeepScreenOn: ((Boolean) -> Unit)? = null,
    onToggleSmartFit: ((Boolean) -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    // Every control that can write credentials, configuration, folder grants or cache state is
    // disabled while a sync, a clear-all or a config-backup action runs. A clear must not have new
    // writers starting after its "stop existing writers" phase.
    val busy = isSyncing || isClearingAllData || configBackupBusy
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val hostView = LocalView.current
    // The host may intercept links (e.g. for an allow-list); otherwise open the fixed HTTPS
    // Zotero key page directly so the first-run "get a key" link always works.
    val openExternalUrl: (String) -> Unit = { url ->
        val hostHandler = onOpenExternalUrl
        if (hostHandler != null) {
            hostHandler(url)
        } else {
            runCatching { uriHandler.openUri(url) }
        }
    }
    val coroutineScope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val zoteroKeyFocus = remember { FocusRequester() }
    val oneDriveFocusRequester = remember { BringIntoViewRequester() }
    val clientIdFocusRequester = remember { FocusRequester() }
    val clientIdBringIntoView = remember { BringIntoViewRequester() }
    val pasteCallbackFocusRequester = remember { FocusRequester() }
    val pasteCallbackBringIntoView = remember { BringIntoViewRequester() }
    val settingsListState = rememberLazyListState()

    // Defense-in-depth: exclude the entire Settings view hierarchy from Android Autofill services
    // so API keys and OAuth client identifiers are never captured by third-party autofill providers.
    DisposableEffect(hostView) {
        val previousAutofill = hostView.importantForAutofill
        hostView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        onDispose {
            hostView.importantForAutofill = previousAutofill
        }
    }

    // Non-secret drafts survive an Activity rebuild (dark-mode / font-size change): lifecycle-1
    // recorded that a plain remember cleared them. Secrets stay plain remembers on purpose: the
    // Zotero API Key and the pasted OAuth callback URL (which carries a one-time code), like the
    // backup passphrase below, must never enter the system-saved Activity instance state — that is
    // an ordinary Bundle, not encrypted storage, and the app's posture is that a key only lives in
    // encrypted storage (or in memory until it is submitted).
    var zoteroKeyInput by remember { mutableStateOf("") }
    // A submitted Key stays in the field until the validation it started reports Success: an
    // error, a pending account switch or a cancelled one leaves it there to be edited and retried.
    // The submission remembers the state it started from, so a Success that was already on screen
    // when this screen opened (returning from elsewhere) never wipes text being typed, while a
    // repeated submit of the same Key clears again although its Success object equals the previous
    // one. The decision itself is `zoteroKeySubmissionStep`; it does not need Compose to observe
    // the intermediate Validating state, so a validation that succeeds before a frame still clears.
    var keySubmissionPending by remember { mutableStateOf(false) }
    var keySubmissionStartedFrom by remember {
        mutableStateOf<ZoteroKeyValidationUiState?>(null)
    }
    LaunchedEffect(keyValidationState, keySubmissionPending, keySubmissionStartedFrom) {
        if (!keySubmissionPending) return@LaunchedEffect
        when (zoteroKeySubmissionStep(keySubmissionStartedFrom, keyValidationState)) {
            ZoteroKeySubmissionStep.KeepWaiting -> Unit
            ZoteroKeySubmissionStep.KeepInput -> {
                keySubmissionPending = false
                keySubmissionStartedFrom = null
            }
            ZoteroKeySubmissionStep.ClearInput -> {
                zoteroKeyInput = ""
                keySubmissionPending = false
                keySubmissionStartedFrom = null
            }
        }
    }
    var clientIdInput by rememberSaveable(settings.oneDriveClientId) {
        mutableStateOf(settings.oneDriveClientId.orEmpty())
    }
    var basePathInput by rememberSaveable(settings.oneDriveBasePath) {
        mutableStateOf(settings.oneDriveBasePath)
    }
    // Single source of truth: the persisted path. The picker result is not written here; the
    // ViewModel only publishes it after the SAF grant + real readability probe succeed, and a
    // rejected folder keeps the previous value visible instead of a "connected" path that is not.
    val localMirrorPath = settings.localStorageMirrorPath
    var advancedMirrorExpanded by remember {
        mutableStateOf(localMirrorRowStartsExpanded(settings.localStorageMirrorPath))
    }
    var showClearCacheDialog by remember { mutableStateOf(false) }
    val configBackupDialogController = remember { ConfigBackupDialogController() }
    var showClearCredentialsDialog by remember { mutableStateOf(false) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var showTranslationFormatDialog by remember { mutableStateOf(false) }
    var pendingSettingsConfirmation by rememberSaveable {
        mutableStateOf<SettingsConfirmationAction?>(null)
    }

    // The system owns this choice (Android 13+: LocaleManager.applicationLocales), so it is not
    // in AppPreferences and not in a config backup. Reading it from this Activity's context means
    // the recreation after a change recomputes the row's subtitle from the new configuration.
    val appLanguageSupported = AppLanguage.isSelectableOnSdk(Build.VERSION.SDK_INT)
    val selectedAppLanguage = remember(context) { context.appLanguage() }

    var lastCrashReport by remember { mutableStateOf<String?>(null) } // sanitized
    var crashReportLoaded by remember { mutableStateOf(false) } // first prepare finished or failed
    var crashReportExpanded by remember { mutableStateOf(false) }
    var displayNonFatals by remember { mutableStateOf(emptyList<String>()) } // sanitized
    var diagnosticsExportText by remember { mutableStateOf("") } // sanitized export text
    var diagnosticsGeneration by remember { mutableStateOf(0) } // bumped on clear to drop stale prepares
    var techDetailsExpanded by remember { mutableStateOf(false) }
    var pasteCallbackExpanded by remember { mutableStateOf(false) }
    var pastedCallbackUrl by remember { mutableStateOf("") }
    var clientIdTouched by remember { mutableStateOf(false) }
    var showClientIdRequired by remember { mutableStateOf(false) }
    var showPrivacyPolicy by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }

    // Expanding the paste-callback fallback should put the caret in the field and scroll it above
    // the IME; otherwise the keyboard covers the field on short screens.
    LaunchedEffect(pasteCallbackExpanded) {
        if (pasteCallbackExpanded) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { pasteCallbackBringIntoView.bringIntoView() }
            runCatching { pasteCallbackFocusRequester.requestFocus() }
        }
    }

    // The first-run guide can open Settings before the Zotero card has ever been composed (the
    // crash banner may sit above it in the LazyColumn). Scroll the card into view first, then
    // focus; if the requester is somehow still unattached, degrade silently instead of crashing.
    // Wait for the crash report: whether that banner exists decides the item indices. Apply the
    // request once and consume it, so a rebuilt screen (language, dark mode, font size) keeps its
    // scroll position instead of jumping to the card and stealing focus again.
    LaunchedEffect(initialFocus, lastCrashReport, crashReportLoaded) {
        val focusScroll = settingsFocusScroll(
            focus = initialFocus,
            crashReportLoaded = crashReportLoaded,
            hasCrashReport = !lastCrashReport.isNullOrBlank()
        ) ?: return@LaunchedEffect
        when (focusScroll.target) {
            SettingsFocusScrollTarget.ZOTERO_KEY -> {
                settingsListState.scrollToItem(focusScroll.scrollIndex)
                // `scrollToItem` only moves the viewport; the card's focus node is attached on
                // the next frame. Requesting focus before that frame would hit an unattached
                // requester and silently do nothing.
                withFrameNanos { }
                runCatching { zoteroKeyFocus.requestFocus() }
            }
            SettingsFocusScrollTarget.ONEDRIVE -> {
                // The OneDrive card sits below the fold. `bringIntoView` only works once the
                // LazyColumn item has been composed, so scroll to it first (crash banner is the
                // only optional item before the Zotero card), wait for that composition frame,
                // then reveal it.
                settingsListState.scrollToItem(focusScroll.scrollIndex)
                withFrameNanos { }
                runCatching { oneDriveFocusRequester.bringIntoView() }
            }
        }
        onSettingsFocusConsumed()
    }

    // Android 10+ Scoped Storage compliant read-only folder picker (SAF).
    val mirrorTreePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            // The ViewModel takes the persistable grant, probes the folder on IO, and only then
            // persists; a rejection surfaces a recoverable snackbar and keeps the old value.
            onUpdateLocalMirrorPath(treeUri.toString())
        }
    }

    val appStrings = rememberAppStrings()
    LaunchedEffect(context, techDetailsExpanded) {
        // First open (crashReportLoaded=false) always prepares; expanding refreshes through the
        // same path; collapsing after a completed load does not read again.
        if (!techDetailsExpanded && crashReportLoaded) return@LaunchedEffect
        val requestGeneration = diagnosticsGeneration
        val prepared = try {
            withContext(Dispatchers.IO) {
                val rawNonFatals = SafeCrashRecorder.getRecentNonFatals()
                val rawCrash = SafeCrashRecorder.readLastCrashRaw(context)
                val secrets = SafeCrashRecorder.extraSecretsForDisplay() // exactly one resolution per prepare
                SettingsDiagnosticsCopy.prepare(rawNonFatals, rawCrash, appStrings, secrets)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (requestGeneration != diagnosticsGeneration) return@LaunchedEffect // cleared meanwhile: drop stale result
        if (prepared != null) {
            displayNonFatals = prepared.displayEntries
            lastCrashReport = prepared.crashReport
            diagnosticsExportText = prepared.exportText
        } else {
            displayNonFatals = emptyList()
            lastCrashReport = null
            diagnosticsExportText = ""
        }
        crashReportLoaded = true
    }

    // Real readability probe, never during composition: `checkLocalMirrorStatus` reads
    // ContentResolver grants and the filesystem, so it runs on IO and the screen renders the
    // resulting state (including "checking" and "revoked").
    // The producer below does assign `value`; lint's ProduceStateDoesNotAssignValue cannot resolve
    // the implicit ProduceStateScope receiver of that assignment (K2 UAST limitation) and reports
    // a false positive, so the check is suppressed for this one call instead of restructuring
    // working code.
    @Suppress("ProduceStateDoesNotAssignValue")
    val mirrorStatus by produceState<LocalMirrorStatus>(
        initialValue = localMirrorInitialStatus(settings.localStorageMirrorPath),
        settings.localStorageMirrorPath
    ) {
        val path = settings.localStorageMirrorPath
        value = loadLocalMirrorStatus(
            localMirrorPath = path,
            ioDispatcher = Dispatchers.IO,
            probe = { resolvedPath ->
                OneDriveFileManager.checkLocalMirrorStatus(context, resolvedPath, appStrings)
            }
        )
    }
    // The local folder is a PDF source of its own, not a sub-state of OneDrive. Show its probe
    // result in the collapsed row so a broken grant is visible without expanding the section.
    val localFolderPdfStatus = FirstRunGuideCopy.localFolderStatus(
        status = mirrorStatus,
        strings = appStrings
    )

    val trimmedClientId = clientIdInput.trim()
    val clientIdFormatInvalid =
        trimmedClientId.isNotEmpty() && !AZURE_CLIENT_ID_PATTERN.matches(trimmedClientId)
    val clientIdErrorText = when {
        showClientIdRequired && trimmedClientId.isEmpty() ->
            stringResource(R.string.settings_onedrive_client_id_required)
        (showClientIdRequired || clientIdTouched) && clientIdFormatInvalid ->
            stringResource(R.string.settings_onedrive_client_id_invalid)
        else -> null
    }
    val requestClientIdFocus: () -> Unit = {
        coroutineScope.launch { runCatching { clientIdBringIntoView.bringIntoView() } }
        runCatching { clientIdFocusRequester.requestFocus() }
    }
    // Saving paths does not need a Client ID; signing in does. Both trim paste whitespace and
    // surface a fixable message instead of sending an invalid value to Microsoft.
    val saveOneDriveConfig: (Boolean) -> Unit = { requireClientId ->
        when (val submission = resolveOneDriveSaveSubmission(
            clientIdInput = clientIdInput,
            basePathInput = basePathInput,
            localMirrorPath = localMirrorPath,
            requireClientId = requireClientId
        )) {
            OneDriveSaveSubmission.ClientIdRequired -> {
                showClientIdRequired = true
                requestClientIdFocus()
            }
            OneDriveSaveSubmission.ClientIdInvalid -> {
                clientIdTouched = true
                requestClientIdFocus()
            }
            is OneDriveSaveSubmission.Save -> {
                clientIdInput = submission.clientId
                showClientIdRequired = false
                clientIdTouched = false
                focusManager.clearFocus()
                onSaveOneDriveConfig(
                    submission.clientId,
                    submission.basePath,
                    submission.localMirrorPath
                )
            }
        }
    }
    val submitOneDriveSignIn: () -> Unit = {
        val trimmedId = clientIdInput.trim()
        if (trimmedId.isEmpty()) {
            showClientIdRequired = true
            requestClientIdFocus()
        } else if (!AZURE_CLIENT_ID_PATTERN.matches(trimmedId)) {
            clientIdTouched = true
            requestClientIdFocus()
        } else {
            clientIdInput = trimmedId
            showClientIdRequired = false
            clientIdTouched = false
            focusManager.clearFocus()
            // Persist the trimmed ID first: the auth flow reads the saved value, and the browser
            // hand-back may return after the process is recreated.
            onSaveOneDriveConfig(trimmedId, basePathInput.trim(), localMirrorPath)
            onSignInOneDrive(trimmedId)
        }
    }

    val pastedCallbackTrimmed = pastedCallbackUrl.trim()
    val pastedCallbackError = when {
        pastedCallbackTrimmed.isEmpty() -> null
        !pastedCallbackTrimmed.startsWith(OAuthConstants.REDIRECT_URI, ignoreCase = true) ->
            stringResource(
                R.string.settings_onedrive_callback_invalid_prefix,
                OAuthConstants.REDIRECT_URI
            )
        !pastedCallbackTrimmed.contains("code=", ignoreCase = true) ->
            stringResource(R.string.settings_onedrive_callback_missing_code)
        !pastedCallbackTrimmed.contains("state=", ignoreCase = true) ->
            stringResource(R.string.settings_onedrive_callback_missing_state)
        else -> null
    }
    val submitPastedCallback: () -> Unit = {
        val raw = pastedCallbackUrl.trim()
        val handler = onPasteOneDriveCallback
        if (raw.isNotEmpty() && pastedCallbackError == null && handler != null && !busy) {
            handler(raw)
            // The pasted redirect contains a one-time OAuth code; don't leave it on the clipboard.
            clearClipboardIfMatches(context, raw)
            pastedCallbackUrl = ""
            focusManager.clearFocus()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            // Keep the settings header and cards clear of landscape cutouts and side bars.
            .horizontalSafeDrawingPadding()
    ) {
        BoxWithConstraints(
            Modifier.align(Alignment.CenterHorizontally).widthIn(max = 720.dp).fillMaxWidth()
        ) {
            val titleStyle = if (maxWidth <= GazetteMetrics.narrowWidth) {
                GazetteType.narrowMasthead
            } else {
                GazetteType.masthead
            }
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 54.dp)
                        .padding(horizontal = GazetteMetrics.margin, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onBack, modifier = Modifier.size(GazetteMetrics.touch)) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.settings_back_content_description),
                            tint = colors.onBackground
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.settings_title),
                            style = titleStyle,
                            color = colors.onBackground,
                            modifier = Modifier.semantics { heading() }
                        )
                        Text(
                            text = stringResource(R.string.settings_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = extended.gazetteMeta
                        )
                    }
                }
                GazetteMastheadRule()
            }
        }

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                state = settingsListState,
                modifier = Modifier
                    .widthIn(max = 720.dp)
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .imePadding(),
                contentPadding = PaddingValues(
                    start = GazetteMetrics.margin, end = GazetteMetrics.margin,
                    top = 12.dp, bottom = 24.dp
                ),
                verticalArrangement = Arrangement.spacedBy(GazetteMetrics.sectionGap)
            ) {
                // =============================================================
                // Top Diagnostics Banner: Sanitized Last Crash Report (if any)
                // =============================================================
                val crashText = lastCrashReport
                if (!crashText.isNullOrBlank()) {
                    item(key = "section_crash_diagnostics") {
                        CrashDiagnosticsCard(
                            reportText = crashText,
                            expanded = crashReportExpanded,
                            onToggleExpand = { crashReportExpanded = !crashReportExpanded },
                            onCopyReport = {
                                clipboard.setText(AnnotatedString(crashText))
                                onCopyFeedback(appStrings[R.string.settings_crash_copy_feedback])
                            },
                            onClearReport = {
                                coroutineScope.launch {
                                    withContext(Dispatchers.IO) { SafeCrashRecorder.clearLastCrash(context) }
                                    diagnosticsGeneration += 1
                                    lastCrashReport = null
                                    crashReportExpanded = false
                                    diagnosticsExportText = SettingsDiagnosticsCopy.exportTextFromSanitized(
                                        displayNonFatals = displayNonFatals,
                                        crashOrNull = null,
                                        strings = appStrings
                                    )
                                    onCopyFeedback(appStrings[R.string.settings_crash_clear_feedback])
                                }
                            }
                        )
                    }
                }

                // =============================================================
                // Section 1: Zotero Personal Library (Read-Only Safe Mode)
                // =============================================================
                item(key = "section_zotero") {
                    SettingsCard(
                        icon = Icons.Rounded.Key,
                        title = stringResource(R.string.settings_zotero_card_title),
                        measuredForm = true,
                        firstSection = crashText.isNullOrBlank(),
                        subtitle = stringResource(R.string.settings_zotero_card_subtitle)
                    ) {
                        // Masked Saved Key Banner (NEVER shows plaintext)
                        if (settings.hasZoteroApiKey) {
                            Surface(
                                shape = RectangleShape,
                                color = colors.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = settings.zoteroUsername?.takeIf { it.isNotBlank() }
                                                    ?: stringResource(R.string.settings_zotero_account_fallback),
                                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                                color = colors.onSurface
                                            )
                                            val idAndMask = buildString {
                                                if (!settings.zoteroUserId.isNullOrBlank()) {
                                                    append("User ID: ${settings.zoteroUserId}  ·  ")
                                                }
                                                append("Key: ${settings.maskedZoteroApiKey}")
                                            }
                                            Text(
                                                text = idAndMask,
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                                color = colors.onSurfaceVariant
                                            )
                                        }

                                        if (settings.zoteroReadOnlyVerified) {
                                            StatusPillBadge(
                                                label = stringResource(R.string.settings_zotero_badge_read_only_verified),
                                                icon = Icons.Rounded.Shield,
                                                iconTint = extended.cachedBadgeIcon,
                                                bgColor = extended.cachedBadgeBg
                                            )
                                        }
                                    }

                                    // Gentle security advisory if key has write access
                                    val keyHasWriteWarning = !settings.zoteroReadOnlyVerified ||
                                        (keyValidationState is ZoteroKeyValidationUiState.Success &&
                                            keyValidationState.hasWriteAccess)

                                    if (keyHasWriteWarning) {
                                        Surface(
                                            shape = RectangleShape,
                                            color = extended.warningBg,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                                verticalAlignment = Alignment.Top,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.WarningAmber,
                                                    contentDescription = null,
                                                    tint = extended.warningText,
                                                    modifier = Modifier
                                                        .padding(top = 1.dp)
                                                        .size(16.dp)
                                                )
                                                Text(
                                                    text = stringResource(R.string.settings_zotero_key_write_warning),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = extended.warningText
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                        }

                        // Paste New API Key Input + Verify & Save Button
                        val isValidating = keyValidationState is ZoteroKeyValidationUiState.Validating
                        val canChangeApiKey = !isValidating && !syncProgress.isRunning && !busy

                        OutlinedTextField(
                            value = zoteroKeyInput,
                            onValueChange = { zoteroKeyInput = it },
                            enabled = canChangeApiKey,
                            label = {
                                Text(
                                    text = if (settings.hasZoteroApiKey) {
                                        stringResource(R.string.settings_zotero_key_label_change)
                                    } else {
                                        stringResource(R.string.settings_zotero_key_label_paste)
                                    },
                                    style = MaterialTheme.typography.labelMedium
                                )
                            },
                            placeholder = {
                                Text(
                                    text = stringResource(R.string.settings_zotero_key_placeholder),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done
                            ),
                            singleLine = true,
                            shape = RoundedCornerShape(GazetteMetrics.inputRadius),
                            colors = editorialTextFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(zoteroKeyFocus)
                                .semantics { password() }
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        // Direct link to where a read-only Key is created (first-run guide target).
                        Surface(
                            shape = RectangleShape,
                            color = colors.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(RectangleShape)
                                .clickable { openExternalUrl(UiTerms.ZOTERO_KEYS_URL) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_get_key_link),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.primary,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        SecurityNoticeBadge(
                            icon = Icons.Rounded.Shield,
                            text = stringResource(R.string.settings_zotero_key_storage_note)
                        )

                        if (syncProgress.isRunning && !isValidating) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = stringResource(R.string.settings_zotero_key_busy),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }

                        if (keyValidationState is ZoteroKeyValidationUiState.Error) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = keyValidationState.message,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.error
                            )
                        }

                        // A Key without note scope syncs an empty "全部笔记"; say so before the user
                        // spends a sync wondering where the notes went.
                        val missingNotesScope = keyValidationState is ZoteroKeyValidationUiState.Success &&
                            keyValidationState.canReadLibrary &&
                            !keyValidationState.canReadNotes
                        if (missingNotesScope) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Surface(
                                shape = RectangleShape,
                                color = extended.warningBg,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = extended.warningText,
                                        modifier = Modifier
                                            .padding(top = 1.dp)
                                            .size(16.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.settings_zotero_key_missing_notes_scope),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = extended.warningText
                                    )
                                }
                            }
                        }

                        if (syncProgress.isRunning) {
                            Spacer(modifier = Modifier.height(8.dp))
                            val fraction = SyncCopy.progressFraction(syncProgress)
                            if (fraction != null) {
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(2.dp),
                                    color = colors.primary,
                                    trackColor = colors.primaryContainer
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(2.dp),
                                    color = colors.primary,
                                    trackColor = colors.primaryContainer
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            SettingsSyncProgressLine(
                                text = SyncCopy.progressLine(
                                    progress = syncProgress,
                                    hasSyncedBefore = (syncState?.lastSyncTimestamp ?: 0L) > 0L,
                                    strings = appStrings
                                )
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Button(
                                onClick = {
                                    val candidate = zoteroKeyInput.trim()
                                    if (candidate.isNotEmpty()) {
                                        keySubmissionPending = true
                                        keySubmissionStartedFrom = keyValidationState
                                        onValidateAndSaveZoteroKey(candidate)
                                        // The Key stays in the field until the result comes back, so
                                        // a rejected one can be corrected; the clipboard copy is
                                        // still dropped now rather than when the field is cleared.
                                        clearClipboardIfMatches(context, candidate)
                                    } else {
                                        onValidateAndSaveZoteroKey("")
                                    }
                                },
                                enabled = canChangeApiKey,
                                shape = RoundedCornerShape(1.dp),
                                colors = settingsActionColors()
                            ) {
                                if (isValidating) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        color = if (canChangeApiKey) colors.background else colors.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                }
                                // The button says what is actually happening: verifying the Key, or
                                // storing it after the user confirmed an account switch.
                                val validatingLabel =
                                    (keyValidationState as? ZoteroKeyValidationUiState.Validating)?.label
                                Text(
                                    text = validatingLabel
                                        ?: stringResource(R.string.settings_zotero_key_verify_action),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }

                            if (settings.hasZoteroApiKey) {
                                OutlinedButton(
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = colors.onSurface,
                                        disabledContentColor = colors.onSurfaceVariant
                                    ),
                                    onClick = onSyncIncremental,
                                    enabled = !syncProgress.isRunning && !busy,
                                    shape = RoundedCornerShape(1.dp),
                                    border = BorderStroke(1.dp, extended.inputBorder)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Sync,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        stringResource(R.string.settings_zotero_sync_now),
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }

                        // After a successful validation, point at the one action that makes the
                        // library usable; the first run needs minutes, with a foreground service.
                        if (keyValidationState is ZoteroKeyValidationUiState.Success) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = stringResource(R.string.settings_key_verified_next),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                            if ((syncState?.lastSyncTimestamp ?: 0L) == 0L) {
                                Text(
                                    text = stringResource(R.string.settings_first_sync_hint),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant
                                )
                            }
                        }

                        // Sync Stats Footer
                        if (settings.hasZoteroApiKey) {
                            val hasEverSynced = (syncState?.lastSyncTimestamp ?: 0L) > 0L
                            Spacer(modifier = Modifier.height(14.dp))
                            HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
                            Spacer(modifier = Modifier.height(10.dp))

                            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                                // The re-fetch block used to take its intrinsic width: the
                                // two-line English hint measured the whole card and left the
                                // sync counts with no width. Stack the block below the counts
                                // when the row is narrow or the text is large; otherwise split
                                // the width explicitly so both sides always keep some.
                                val stack = syncFooterStacks(
                                    availableWidthDp = maxWidth.value,
                                    fontScale = LocalDensity.current.fontScale
                                )
                                if (stack) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        ZoteroSyncCounts(
                                            hasEverSynced = hasEverSynced,
                                            syncState = syncState,
                                            strings = appStrings,
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                        if (hasEverSynced) {
                                            ZoteroRefetchBlock(
                                                enabled = !syncProgress.isRunning && !busy,
                                                onRequestRefetchAll = {
                                                    pendingSettingsConfirmation =
                                                        SettingsConfirmationAction.REFETCH_ALL
                                                },
                                                hintMaxLines = 3,
                                                modifier = Modifier.fillMaxWidth()
                                            )
                                        }
                                    }
                                } else if (hasEverSynced) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.Top,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        ZoteroSyncCounts(
                                            hasEverSynced = true,
                                            syncState = syncState,
                                            strings = appStrings,
                                            modifier = Modifier.weight(0.55f)
                                        )
                                        ZoteroRefetchBlock(
                                            enabled = !syncProgress.isRunning && !busy,
                                            onRequestRefetchAll = {
                                                pendingSettingsConfirmation =
                                                    SettingsConfirmationAction.REFETCH_ALL
                                            },
                                            hintMaxLines = 2,
                                            modifier = Modifier.weight(0.45f),
                                            horizontalAlignment = Alignment.End
                                        )
                                    }
                                } else {
                                    ZoteroSyncCounts(
                                        hasEverSynced = false,
                                        syncState = syncState,
                                        strings = appStrings,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }
                }

                // =============================================================
                // Section 2: OneDrive Personal (Read-Only Files.Read OAuth PKCE)
                // =============================================================
                item(key = "section_onedrive") {
                    SettingsCard(
                        icon = if (oneDriveAccount.isSignedIn || settings.hasOneDriveToken) {
                            Icons.Rounded.CloudDone
                        } else {
                            Icons.Rounded.CloudOff
                        },
                        title = stringResource(R.string.settings_onedrive_card_title),
                        measuredForm = true,
                        subtitle = stringResource(R.string.settings_onedrive_card_subtitle),
                        modifier = Modifier.bringIntoViewRequester(oneDriveFocusRequester)
                    ) {
                        val isSignedIn = oneDriveAccount.isSignedIn || settings.hasOneDriveToken
                        val displayAccount = oneDriveAccount.email
                            ?: settings.oneDriveAccountEmail
                            ?: oneDriveAccount.displayName
                            ?: settings.oneDriveAccountDisplayName

                        // Account Status Box
                        if (isSignedIn) {
                            Surface(
                                shape = RectangleShape,
                                color = colors.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                // The badge and "Sign out" shared one row, so the badge only got
                                // the width Sign out left (~200dp) and a long English label
                                // wrapped into a tall block. Measure both: when they cannot share
                                // a row, "Sign out" stays next to the account name and the badge
                                // moves to its own full-width row.
                                BoxWithConstraints(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp)
                                ) {
                                    val badgeStyle = MaterialTheme.typography.labelSmall
                                        .copy(fontWeight = FontWeight.SemiBold)
                                    val signOutStyle = MaterialTheme.typography.labelMedium
                                    val scopeBadgeLabel = when (settings.oneDriveScopeStatus) {
                                        OneDriveScopeStatus.VERIFIED_READ_ONLY ->
                                            stringResource(R.string.settings_onedrive_badge_read_only_verified)
                                        OneDriveScopeStatus.WRITE_DETECTED ->
                                            stringResource(R.string.settings_onedrive_badge_write_detected)
                                        OneDriveScopeStatus.UNVERIFIED ->
                                            stringResource(R.string.settings_onedrive_badge_unverified)
                                    }
                                    val signOutLabel = stringResource(R.string.settings_onedrive_sign_out)
                                    val badgeWidthDp =
                                        rememberedTextWidthDp(scopeBadgeLabel, badgeStyle) + STATUS_PILL_FIXED_WIDTH_DP
                                    val signOutWidthDp =
                                        signOutButtonWidthDp(rememberedTextWidthDp(signOutLabel, signOutStyle))
                                    val badgeOwnRow = oneDriveBadgeNeedsOwnRow(
                                        availableWidthDp = maxWidth.value,
                                        badgeWidthDp = badgeWidthDp,
                                        signOutWidthDp = signOutWidthDp
                                    )
                                    val accountName = displayAccount?.takeIf { it.isNotBlank() }
                                        ?: stringResource(R.string.settings_onedrive_account_fallback)
                                    // The write-detected branch must stay rendered, not dropped,
                                    // whenever the stored grant reports write scope, even though
                                    // the app only reads.
                                    val scopeBadge: @Composable () -> Unit = {
                                        when (settings.oneDriveScopeStatus) {
                                            OneDriveScopeStatus.VERIFIED_READ_ONLY -> {
                                                StatusPillBadge(
                                                    label = stringResource(R.string.settings_onedrive_badge_read_only_verified),
                                                    icon = Icons.Rounded.CheckCircle,
                                                    iconTint = extended.cachedBadgeIcon,
                                                    bgColor = extended.cachedBadgeBg
                                                )
                                            }
                                            OneDriveScopeStatus.WRITE_DETECTED -> {
                                                StatusPillBadge(
                                                    label = stringResource(R.string.settings_onedrive_badge_write_detected),
                                                    icon = Icons.Rounded.WarningAmber,
                                                    iconTint = extended.warningText,
                                                    bgColor = extended.warningBg
                                                )
                                            }
                                            OneDriveScopeStatus.UNVERIFIED -> {
                                                StatusPillBadge(
                                                    label = stringResource(R.string.settings_onedrive_badge_unverified),
                                                    icon = Icons.Rounded.Shield,
                                                    iconTint = colors.onSurfaceVariant,
                                                    bgColor = colors.surfaceVariant
                                                )
                                            }
                                        }
                                    }
                                    if (badgeOwnRow) {
                                        Column(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Text(
                                                    text = accountName,
                                                    style = MaterialTheme.typography.titleSmall
                                                        .copy(fontWeight = FontWeight.SemiBold),
                                                    color = colors.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                TextButton(
                                                    colors = settingsTextActionColors(destructive = true),
                                                    onClick = {
                                                        pendingSettingsConfirmation =
                                                            SettingsConfirmationAction.SIGN_OUT_ONEDRIVE
                                                    },
                                                    enabled = !busy
                                                ) {
                                                    Text(
                                                        text = signOutLabel,
                                                        style = signOutStyle
                                                    )
                                                }
                                            }
                                            scopeBadge()
                                        }
                                    } else {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = accountName,
                                                    style = MaterialTheme.typography.titleSmall
                                                        .copy(fontWeight = FontWeight.SemiBold),
                                                    color = colors.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Spacer(modifier = Modifier.height(4.dp))
                                                scopeBadge()
                                            }

                                            TextButton(
                                                colors = settingsTextActionColors(destructive = true),
                                                onClick = {
                                                    pendingSettingsConfirmation =
                                                        SettingsConfirmationAction.SIGN_OUT_ONEDRIVE
                                                },
                                                enabled = !busy
                                            ) {
                                                Text(
                                                    text = signOutLabel,
                                                    style = signOutStyle
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                        }

                        val clientIdContentDescription =
                            stringResource(R.string.settings_onedrive_client_id_content_description)
                        OutlinedTextField(
                            value = clientIdInput,
                            onValueChange = { value ->
                                clientIdInput = value
                                clientIdTouched = false
                                if (value.isNotBlank()) showClientIdRequired = false
                            },
                            enabled = !busy,
                            label = {
                                Text(
                                    stringResource(R.string.settings_onedrive_client_id_label),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            },
                            placeholder = {
                                Text(
                                    stringResource(R.string.settings_onedrive_client_id_placeholder),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            },
                            isError = clientIdErrorText != null,
                            supportingText = {
                                val errorText = clientIdErrorText
                                if (errorText != null) {
                                    Text(
                                        text = errorText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.error
                                    )
                                } else {
                                    Text(
                                        text = stringResource(R.string.settings_onedrive_client_id_help),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant
                                    )
                                }
                            },
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Ascii,
                                imeAction = ImeAction.Done
                            ),
                            keyboardActions = KeyboardActions(onDone = { saveOneDriveConfig(false) }),
                            singleLine = true,
                            shape = RoundedCornerShape(GazetteMetrics.inputRadius),
                            colors = editorialTextFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(clientIdFocusRequester)
                                .bringIntoViewRequester(clientIdBringIntoView)
                                .semantics {
                                    contentDescription = clientIdContentDescription
                                    clientIdErrorText?.let { semanticsError(it) }
                                }
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        SecurityNoticeBadge(
                            icon = Icons.Rounded.Info,
                            text = stringResource(R.string.settings_onedrive_client_id_not_secret)
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        // Redirect URI helper with one-tap copy
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clip(RectangleShape)
                                .background(colors.surfaceContainerLow)
                                .clickable {
                                    clipboard.setText(AnnotatedString(OAuthConstants.REDIRECT_URI))
                                    onCopyFeedback(
                                        appStrings.format(
                                            R.string.settings_onedrive_callback_copied,
                                            OAuthConstants.REDIRECT_URI
                                        )
                                    )
                                }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.settings_onedrive_redirect_uri_label,
                                    OAuthConstants.REDIRECT_URI
                                ),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = stringResource(
                                    R.string.settings_onedrive_copy_callback_content_description
                                ),
                                tint = colors.primary,
                                modifier = Modifier.size(14.dp)
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedTextField(
                            value = basePathInput,
                            onValueChange = { basePathInput = it },
                            enabled = !busy,
                            label = {
                                Text(
                                    stringResource(R.string.settings_onedrive_base_path_label),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            },
                            placeholder = { Text("Zotero/storage", style = MaterialTheme.typography.bodySmall) },
                            singleLine = true,
                            shape = RoundedCornerShape(GazetteMetrics.inputRadius),
                            colors = editorialTextFieldColors(),
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        // A flow row, not a row: the English button texts do not fit side by side on a
                        // folded screen, and a Row would squeeze the second button into a sliver.
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = submitOneDriveSignIn,
                                enabled = !oneDriveSignInPending && !busy,
                                shape = RoundedCornerShape(1.dp),
                                colors = settingsActionColors()
                            ) {
                                Text(
                                    text = if (isSignedIn) {
                                        stringResource(R.string.settings_onedrive_sign_in_again)
                                    } else {
                                        stringResource(R.string.settings_onedrive_sign_in)
                                    },
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }

                            OutlinedButton(
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = colors.onSurface,
                                    disabledContentColor = colors.onSurfaceVariant
                                ),
                                onClick = { saveOneDriveConfig(false) },
                                enabled = !busy,
                                shape = RoundedCornerShape(1.dp),
                                border = BorderStroke(1.dp, extended.inputBorder)
                            ) {
                                Text(
                                    stringResource(R.string.settings_onedrive_save_path),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }

                        if (oneDriveSignInPending) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Surface(
                                shape = RectangleShape,
                                color = colors.surfaceContainerLow
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.settings_onedrive_waiting_browser),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.primary
                                    )
                                    val browser = oneDriveAuthBrowserLabel?.takeIf { it.isNotBlank() }
                                    Text(
                                        text = if (browser != null) {
                                            stringResource(R.string.settings_onedrive_browser_opened, browser)
                                        } else {
                                            stringResource(R.string.settings_onedrive_return_to_app_hint)
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant
                                    )
                                    val cancel = onCancelOneDriveSignIn
                                    val switchBrowser = onSwitchOneDriveBrowser
                                    if (cancel != null || switchBrowser != null) {
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            if (switchBrowser != null) {
                                                TextButton(onClick = switchBrowser) {
                                                    Text(
                                                        text = stringResource(R.string.settings_onedrive_switch_browser),
                                                        style = MaterialTheme.typography.labelMedium,
                                                        color = colors.primary
                                                    )
                                                }
                                            }
                                            if (cancel != null) {
                                                TextButton(onClick = cancel) {
                                                    Text(
                                                        text = stringResource(R.string.settings_onedrive_cancel_waiting),
                                                        style = MaterialTheme.typography.labelMedium,
                                                        color = colors.primary
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Fallback when the browser does not bounce back to the app after sign-in:
                        // the user pastes the redirect URL and the host re-validates state + TTL.
                        val pasteOneDriveCallback = onPasteOneDriveCallback
                        if (pasteOneDriveCallback != null) {
                            Spacer(modifier = Modifier.height(4.dp))
                            TextButton(onClick = { pasteCallbackExpanded = !pasteCallbackExpanded }) {
                                Text(
                                    text = stringResource(R.string.settings_paste_callback_toggle),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.primary
                                )
                                Icon(
                                    imageVector = if (pasteCallbackExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            val pasteCallbackSupportingText: @Composable (() -> Unit)? =
                                if (pastedCallbackError != null) {
                                    {
                                        Text(
                                            text = pastedCallbackError,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.error
                                        )
                                    }
                                } else {
                                    null
                                }
                            androidx.compose.animation.AnimatedVisibility(visible = pasteCallbackExpanded) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val callbackFieldContentDescription =
                                        stringResource(R.string.settings_onedrive_callback_content_description)
                                    OutlinedTextField(
                                        value = pastedCallbackUrl,
                                        onValueChange = { pastedCallbackUrl = it },
                                        enabled = !busy,
                                        label = {
                                            Text(
                                                text = stringResource(R.string.settings_paste_callback_field),
                                                style = MaterialTheme.typography.labelMedium
                                            )
                                        },
                                        isError = pastedCallbackError != null,
                                        supportingText = pasteCallbackSupportingText,
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = KeyboardOptions(
                                            capitalization = KeyboardCapitalization.None,
                                            autoCorrectEnabled = false,
                                            keyboardType = KeyboardType.Uri,
                                            imeAction = ImeAction.Done
                                        ),
                                        keyboardActions = KeyboardActions(onDone = { submitPastedCallback() }),
                                        singleLine = true,
                                        shape = RoundedCornerShape(GazetteMetrics.inputRadius),
                                        colors = editorialTextFieldColors(),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(pasteCallbackFocusRequester)
                                            .bringIntoViewRequester(pasteCallbackBringIntoView)
                                            .semantics {
                                                contentDescription = callbackFieldContentDescription
                                                // The URL carries a one-time OAuth code; keep it out
                                                // of accessibility announcements and autofill.
                                                password()
                                                pastedCallbackError?.let { semanticsError(it) }
                                            }
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Button(
                                            onClick = submitPastedCallback,
                                            enabled = pastedCallbackUrl.isNotBlank() &&
                                                pastedCallbackError == null && !busy,
                                            shape = RoundedCornerShape(1.dp),
                                            colors = settingsActionColors()
                                        ) {
                                            Text(
                                                text = stringResource(R.string.settings_paste_callback_action),
                                                style = MaterialTheme.typography.labelLarge
                                            )
                                        }
                                    }
                                    Text(
                                        text = stringResource(
                                            R.string.settings_onedrive_callback_help,
                                            OAuthConstants.REDIRECT_URI
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        // Collapsible Advanced Option: Optional Local Sync Mirror Path
                        Spacer(modifier = Modifier.height(12.dp))
                        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { advancedMirrorExpanded = !advancedMirrorExpanded }
                                .padding(top = 10.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = localFolderRowTitle(localFolderPdfStatus.badge, appStrings),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (localFolderPdfStatus.needsAttention) {
                                    extended.warningText
                                } else {
                                    colors.onSurfaceVariant
                                },
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = if (advancedMirrorExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                        }

                        // Fully-qualified top-level (non-extension) AnimatedVisibility. This content
                        // lambda is @Composable () -> Unit (no receiver of its own), so the implicit
                        // receivers in scope are the enclosing LazyItemScope/BoxScope/ColumnScope from
                        // LazyColumn > item > SettingsScreen's Column. Kotlin 2.1 refuses to bind
                        // ColumnScope.AnimatedVisibility to a non-innermost implicit receiver.
                        androidx.compose.animation.AnimatedVisibility(visible = advancedMirrorExpanded) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.settings_local_folder_intro),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colors.onSurfaceVariant
                                )

                                // Live accessibility status banner so Android 10+ scoped storage
                                // restrictions never fail silently.
                                when (val st = mirrorStatus) {
                                    LocalMirrorStatus.Disabled -> Unit
                                    else -> {
                                        val banner = localMirrorBanner(st)
                                        if (banner != null) {
                                            val bannerArg = banner.formatArg
                                            val bannerText = if (bannerArg != null) {
                                                stringResource(banner.messageResId, bannerArg)
                                            } else {
                                                stringResource(banner.messageResId)
                                            }
                                            when (banner.tone) {
                                                LocalMirrorBannerTone.SUCCESS -> {
                                                    Surface(
                                                        shape = RectangleShape,
                                                        color = extended.cachedBadgeBg,
                                                        modifier = Modifier.fillMaxWidth()
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.padding(
                                                                horizontal = 10.dp,
                                                                vertical = 8.dp
                                                            ),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Rounded.CheckCircle,
                                                                contentDescription = null,
                                                                tint = extended.cachedBadgeText,
                                                                modifier = Modifier.size(16.dp)
                                                            )
                                                            Text(
                                                                text = bannerText,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = extended.cachedBadgeText
                                                            )
                                                        }
                                                    }
                                                }
                                                LocalMirrorBannerTone.WARNING -> {
                                                    Surface(
                                                        shape = RectangleShape,
                                                        color = extended.warningBg,
                                                        modifier = Modifier.fillMaxWidth()
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.padding(
                                                                horizontal = 10.dp,
                                                                vertical = 8.dp
                                                            ),
                                                            verticalAlignment = Alignment.Top,
                                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Rounded.WarningAmber,
                                                                contentDescription = null,
                                                                tint = extended.warningText,
                                                                modifier = Modifier.size(16.dp)
                                                            )
                                                            Text(
                                                                text = bannerText,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = extended.warningText
                                                            )
                                                        }
                                                    }
                                                }
                                                LocalMirrorBannerTone.NEUTRAL -> {
                                                    Text(
                                                        text = stringResource(R.string.settings_local_folder_checking),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = colors.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }

                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    OutlinedButton(
                                        modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                                        colors = ButtonDefaults.outlinedButtonColors(
                                            contentColor = colors.onSurface,
                                            disabledContentColor = colors.onSurfaceVariant
                                        ),
                                        onClick = {
                                            when (launchSystemPicker { mirrorTreePickerLauncher.launch(null) }) {
                                                SystemPickerLaunchResult.Launched -> Unit
                                                SystemPickerLaunchResult.NoPickerAvailable ->
                                                    onCopyFeedback(appStrings[R.string.settings_file_picker_unavailable])
                                            }
                                        },
                                        enabled = !busy,
                                        shape = RoundedCornerShape(1.dp),
                                        border = BorderStroke(1.dp, extended.inputBorder)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.FolderOpen,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = if (localMirrorPath.isBlank()) {
                                                stringResource(R.string.settings_local_folder_choose)
                                            } else {
                                                stringResource(R.string.settings_local_folder_reselect)
                                            },
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    }

                                    if (localMirrorPath.isNotBlank()) {
                                        TextButton(
                                            modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                                            colors = settingsTextActionColors(destructive = true),
                                            enabled = !busy,
                                            onClick = {
                                                // The ViewModel releases the persistable grant and
                                                // clears the persisted path in one ordered step.
                                                onUpdateLocalMirrorPath("")
                                            }
                                        ) {
                                            Text(
                                                text = stringResource(R.string.settings_local_folder_clear),
                                                style = MaterialTheme.typography.labelMedium
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // =============================================================
                // Section 3.1: Reading preferences & appearance
                // =============================================================
                item(key = "section_reading_appearance") {
                    SettingsCard(
                        icon = Icons.Rounded.DarkMode,
                        title = stringResource(R.string.settings_reading_appearance_title),
                        subtitle = stringResource(R.string.settings_reading_appearance_subtitle)
                    ) {
                        // Reading Preference Toggles
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_pref_night_invert_title),
                            subtitle = stringResource(R.string.settings_pref_night_invert_subtitle),
                            checked = SettingsReaderComfortPolicy.nightSwitchChecked(
                                settings.pdfPaperTint,
                                settings.pdfNightInvert,
                                LocalDarkTheme.current
                            ),
                            onCheckedChange = onTogglePdfNightInvert,
                            enabled = !busy,
                            switchTag = "settings_night_invert"
                        )

                        SettingsRowDivider()

                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_pref_auto_tags_title),
                            subtitle = stringResource(R.string.settings_pref_auto_tags_subtitle),
                            checked = settings.showAutoTags,
                            onCheckedChange = onToggleShowAutoTags,
                            enabled = !busy
                        )

                        SettingsRowDivider()

                        SettingsLanguageRow(
                            title = stringResource(R.string.settings_language_title),
                            subtitle = if (appLanguageSupported) {
                                stringResource(appLanguageLabelRes(selectedAppLanguage))
                            } else {
                                stringResource(R.string.settings_language_unavailable)
                            },
                            enabled = appLanguageSupported,
                            onClick = { showLanguageDialog = true }
                        )

                        SettingsRowDivider()

                        SettingsThemeRow(
                            selected = settings.themeMode,
                            onSelect = onSelectThemeMode
                        )
                    }
                }

                // =============================================================
                // Section 3.2: Local cache usage & limit
                // =============================================================
                item(key = "section_local_cache") {
                    SettingsCard(
                        icon = Icons.Rounded.Storage,
                        title = stringResource(R.string.settings_local_cache_title),
                        measuredForm = true,
                        subtitle = stringResource(R.string.settings_local_cache_subtitle)
                    ) {
                        // Cache Usage Visualization
                        val isUnlimited = settings.cacheLimitBytes >= MainViewModel.UNLIMITED_CACHE_BYTES
                        val usedFraction = if (isUnlimited || settings.cacheLimitBytes <= 0L) {
                            0f
                        } else {
                            (cacheStats.totalBytes.toFloat() / settings.cacheLimitBytes.toFloat()).coerceIn(0f, 1f)
                        }

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.settings_cache_usage_title),
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.onSurface
                            )
                            val limitDisplay = if (isUnlimited) {
                                stringResource(R.string.settings_cache_limit_unlimited)
                            } else {
                                formatBytes(settings.cacheLimitBytes)
                            }
                            Text(
                                text = pluralStringResource(
                                    R.plurals.settings_cache_usage_value,
                                    cacheStats.fileCount,
                                    formatBytes(cacheStats.totalBytes),
                                    limitDisplay,
                                    cacheStats.fileCount
                                ),
                                style = MaterialTheme.typography.labelMedium.tabular(),
                                color = colors.secondary
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        LinearProgressIndicator(
                            progress = { if (isUnlimited) 0.08f.takeIf { cacheStats.totalBytes > 0L } ?: 0f else usedFraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RectangleShape),
                            color = if (usedFraction > 0.88f) colors.tertiary else colors.secondary,
                            trackColor = colors.surfaceVariant
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        Text(
                            text = stringResource(R.string.settings_cache_limit_title),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(6.dp))

                        // Segmented Cache Limit Picker. Five fixed equal columns left "Unlimited"
                        // ~55dp at 360dp and split/overflowed it at 200% text, so the column count
                        // now comes from the measured widest label and the options flow into as
                        // many equal-width rows as that needs.
                        Surface(
                            shape = RoundedCornerShape(GazetteMetrics.chipRadius),
                            color = colors.surfaceVariant,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            BoxWithConstraints(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(3.dp)
                            ) {
                                val optionStyle = MaterialTheme.typography.labelSmall.tabular()
                                val optionLabels = CACHE_LIMIT_OPTIONS.map { option ->
                                    if (option.labelRes != null) {
                                        stringResource(option.labelRes!!)
                                    } else {
                                        option.label.orEmpty()
                                    }
                                }
                                // Measured in SemiBold, the weight the selected option is painted
                                // in: it is a little wider than the Normal weight of the others, and
                                // a column count taken from the narrower one could still wrap.
                                val measureStyle = optionStyle.copy(fontWeight = FontWeight.SemiBold)
                                val widestLabelWidthDp =
                                    rememberedWidestTextWidthDp(optionLabels, measureStyle)
                                val columns = cacheLimitColumnCount(maxWidth.value, widestLabelWidthDp)
                                val optionWidth = cacheLimitOptionWidthDp(maxWidth.value, columns).dp
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                                    horizontalArrangement = Arrangement.spacedBy(CACHE_LIMIT_OPTION_GAP_DP.dp),
                                    verticalArrangement = Arrangement.spacedBy(CACHE_LIMIT_OPTION_GAP_DP.dp)
                                ) {
                                    CACHE_LIMIT_OPTIONS.forEachIndexed { index, option ->
                                        val selected = isCacheLimitOptionSelected(settings.cacheLimitBytes, option)
                                        Box(
                                            modifier = Modifier
                                                .width(optionWidth)
                                                // 48dp: a segmented option is a real control, and
                                                // `selectable` exposes the checked state to TalkBack
                                                // (the old background/weight-only cue was silent).
                                                .heightIn(min = 48.dp)
                                                .clip(RoundedCornerShape(1.dp))
                                                .background(if (selected) colors.onSurface else Color.Transparent)
                                                .selectable(
                                                    selected = selected,
                                                    enabled = !busy,
                                                    role = Role.RadioButton,
                                                    onClick = { onUpdateCacheLimit(option.bytes) }
                                                )
                                                .padding(vertical = 7.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = optionLabels[index],
                                                style = optionStyle.copy(
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                                                ),
                                                color = if (selected) colors.background else colors.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        OutlinedButton(
                            onClick = { showClearCacheDialog = true },
                            enabled = !busy,
                            shape = RoundedCornerShape(1.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = colors.error,
                                disabledContentColor = colors.onSurfaceVariant
                            ),
                            border = BorderStroke(1.dp, colors.error),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteOutline,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                stringResource(R.string.settings_clear_cache_action),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }

                // =============================================================
                // Section 3.3: Security status & maintenance actions
                // =============================================================
                item(key = "section_security_status") {
                    SettingsCard(
                        icon = Icons.Rounded.Shield,
                        title = stringResource(R.string.settings_security_status_title),
                        measuredForm = true,
                        subtitle = stringResource(R.string.settings_security_status_subtitle)
                    ) {
                        // Security Overview & Keystore Encryption Status Box
                        Surface(
                            shape = RectangleShape,
                            color = if (settings.isSecureStorageAvailable) {
                                extended.cachedBadgeBg
                            } else {
                                extended.warningBg
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        imageVector = if (settings.isSecureStorageAvailable) Icons.Rounded.Lock else Icons.Rounded.WarningAmber,
                                        contentDescription = null,
                                        tint = if (settings.isSecureStorageAvailable) extended.cachedBadgeText else extended.warningText,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = when {
                                                settings.isSecureStorageAvailable && settings.isStrongBoxBackedKeystore ->
                                                    stringResource(R.string.settings_security_strongbox_enabled)
                                                settings.isSecureStorageAvailable && settings.isHardwareBackedKeystore ->
                                                    stringResource(R.string.settings_security_hardware_enabled)
                                                settings.isSecureStorageAvailable ->
                                                    stringResource(R.string.settings_security_software_enabled)
                                                else ->
                                                    stringResource(R.string.settings_security_unavailable)
                                            },
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (settings.isSecureStorageAvailable) extended.cachedBadgeText else extended.warningText
                                        )
                                        Text(
                                            text = when {
                                                settings.isSecureStorageAvailable && settings.isStrongBoxBackedKeystore ->
                                                    stringResource(R.string.settings_security_strongbox_detail)
                                                settings.isSecureStorageAvailable && settings.isHardwareBackedKeystore ->
                                                    stringResource(R.string.settings_security_hardware_detail)
                                                settings.isSecureStorageAvailable ->
                                                    stringResource(R.string.settings_security_software_detail)
                                                else ->
                                                    stringResource(R.string.settings_security_initialization_failed)
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant
                                        )
                                    }
                                }

                                HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

                                val zoteroPosture = when {
                                    !settings.hasZoteroApiKey ->
                                        stringResource(R.string.settings_posture_zotero_unconfigured)
                                    settings.zoteroReadOnlyVerified ->
                                        stringResource(R.string.settings_posture_zotero_read_only_verified)
                                    else ->
                                        stringResource(R.string.settings_posture_zotero_write_access)
                                }
                                val oneDrivePosture = when {
                                    !settings.hasOneDriveToken ->
                                        stringResource(R.string.settings_posture_onedrive_disconnected)
                                    settings.oneDriveScopeStatus == OneDriveScopeStatus.VERIFIED_READ_ONLY ->
                                        stringResource(R.string.settings_posture_onedrive_read_only_verified)
                                    settings.oneDriveScopeStatus == OneDriveScopeStatus.WRITE_DETECTED ->
                                        stringResource(R.string.settings_posture_onedrive_write_detected)
                                    else ->
                                        stringResource(R.string.settings_posture_onedrive_unverified)
                                }

                                SecurityPostureRow(label = "Zotero Key", value = zoteroPosture)
                                SecurityPostureRow(
                                    label = stringResource(R.string.settings_posture_onedrive_label),
                                    value = oneDrivePosture
                                )
                                SecurityPostureRow(
                                    label = stringResource(R.string.settings_posture_note_isolation_label),
                                    value = stringResource(R.string.settings_posture_note_isolation_value)
                                )
                                SecurityPostureRow(
                                    label = stringResource(R.string.settings_posture_network_label),
                                    value = stringResource(R.string.settings_posture_network_value)
                                )

                                // Raw sync version and storage diagnostics are maintenance details;
                                // keep them behind a disclosure so the panel stays readable.
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(GazetteMetrics.chipRadius))
                                        .clickable { techDetailsExpanded = !techDetailsExpanded }
                                        .padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = stringResource(R.string.settings_tech_details),
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = colors.onSurfaceVariant,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Icon(
                                        imageVector = if (techDetailsExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                androidx.compose.animation.AnimatedVisibility(visible = techDetailsExpanded) {
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        SecurityPostureRow(
                                            label = stringResource(R.string.settings_sync_version_label),
                                            value = "v${syncState?.libraryVersion ?: 0L}"
                                        )
                                        SecurityPostureRow(
                                            label = stringResource(R.string.settings_storage_diagnostics),
                                            value = settings.secureStorageError
                                                ?: stringResource(
                                                    if (settings.isSecureStorageAvailable) {
                                                        R.string.settings_security_storage_ok
                                                    } else {
                                                        R.string.settings_security_storage_memory_only
                                                    }
                                                )
                                        )
                                        SecurityPostureRow(
                                            label = stringResource(R.string.settings_diagnostics_non_fatal_title),
                                            value = SettingsDiagnosticsCopy.nonFatalSummary(
                                                displayNonFatals,
                                                appStrings
                                            )
                                        )
                                        if (displayNonFatals.isNotEmpty()) {
                                            Surface(
                                                shape = RectangleShape,
                                                color = colors.surfaceContainerLow,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                SelectionContainer {
                                                    Text(
                                                        text = displayNonFatals.joinToString("\n"),
                                                        style = MaterialTheme.typography.labelSmall.copy(
                                                            fontFamily = FontFamily.Monospace
                                                        ),
                                                        color = colors.onSurfaceVariant,
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .padding(10.dp)
                                                    )
                                                }
                                            }
                                        }
                                        if (displayNonFatals.isNotEmpty() || !lastCrashReport.isNullOrBlank()) {
                                            TextButton(
                                                onClick = {
                                                    if (diagnosticsExportText.isNotEmpty()) {
                                                        clipboard.setText(AnnotatedString(diagnosticsExportText))
                                                        onCopyFeedback(
                                                            appStrings[R.string.settings_diagnostics_copy_feedback]
                                                        )
                                                    }
                                                }
                                            ) {
                                                Text(stringResource(R.string.settings_diagnostics_copy_action))
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        OutlinedButton(
                            onClick = { showClearCredentialsDialog = true },
                            enabled = !busy,
                            shape = RoundedCornerShape(1.dp),
                            border = BorderStroke(1.dp, colors.error),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = colors.error,
                                disabledContentColor = colors.onSurfaceVariant
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Lock,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                stringResource(R.string.settings_clear_all_action),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    }
                }

                // =============================================================
                // Section 3.4: Reader comfort (paper tint, keep screen on, smart fit)
                // =============================================================
                item(key = "section_reader_comfort") {
                    val effectivePaperTint = SettingsReaderComfortPolicy.effectiveTint(
                        storedTint = settings.pdfPaperTint,
                        legacyNightInvert = settings.pdfNightInvert,
                        appDarkTheme = LocalDarkTheme.current
                    )
                    SettingsCard(
                        icon = Icons.Rounded.DarkMode,
                        title = stringResource(R.string.settings_reader_comfort_card_title),
                        subtitle = stringResource(R.string.settings_reader_comfort_card_subtitle)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_reader_comfort_paper_tint_title),
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = colors.onSurface
                        )
                        Text(
                            text = stringResource(R.string.settings_reader_comfort_paper_tint_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        SettingsPaperTintTiles(
                            selected = effectivePaperTint,
                            enabled = !busy && onSelectPaperTint != null,
                            onSelect = { tint -> onSelectPaperTint?.invoke(tint) }
                        )

                        SettingsRowDivider()

                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_reader_comfort_keep_screen_on_title),
                            subtitle = stringResource(R.string.settings_reader_comfort_keep_screen_on_subtitle),
                            checked = settings.pdfKeepScreenOn,
                            onCheckedChange = { enabled -> onToggleKeepScreenOn?.invoke(enabled) },
                            enabled = !busy && onToggleKeepScreenOn != null,
                            switchTag = "settings_keep_screen_on"
                        )

                        SettingsRowDivider()

                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_reader_comfort_smart_fit_title),
                            subtitle = stringResource(R.string.settings_reader_comfort_smart_fit_subtitle),
                            checked = settings.pdfSmartFitEnabled,
                            onCheckedChange = { enabled -> onToggleSmartFit?.invoke(enabled) },
                            enabled = !busy && onToggleSmartFit != null,
                            switchTag = "settings_smart_fit"
                        )
                    }
                }

                // =============================================================
                // Section 3.5: Portable encrypted configuration backup
                // =============================================================
                if (onExportConfigBackup != null && onInspectConfigBackup != null &&
                    onApplyConfigBackup != null
                ) {
                    item(key = "section_config_backup") {
                        ConfigBackupCard(
                            enabled = !busy,
                            actions = configBackupDialogController
                        )
                    }
                }

                // =============================================================
                // Section 3.6: Download queue and automatic incremental sync
                // =============================================================
                item(key = "section_download_sync") {
                    SettingsCard(
                        icon = Icons.Rounded.Sync,
                        title = stringResource(R.string.settings_download_sync_card_title),
                        subtitle = stringResource(R.string.settings_download_sync_card_subtitle)
                    ) {
                        SettingsSwitchRow(
                            title = stringResource(R.string.settings_auto_sync_title),
                            subtitle = stringResource(R.string.settings_auto_sync_description),
                            checked = settings.autoSyncEnabled,
                            onCheckedChange = { enabled ->
                                onToggleAutoSync?.invoke(enabled)
                            },
                            enabled = !busy
                        )

                        SettingsRowDivider()

                        SettingsChoiceRow(
                            title = stringResource(R.string.settings_translation_format_title),
                            subtitle = stringResource(
                                when (settings.translationPdfFormatPreference) {
                                    TranslationFormatPreference.MONO_FIRST ->
                                        R.string.settings_translation_format_mono_first
                                    TranslationFormatPreference.DUAL_FIRST ->
                                        R.string.settings_translation_format_dual_first
                                    TranslationFormatPreference.BOTH ->
                                        R.string.settings_translation_format_both
                                }
                            ),
                            enabled = !busy,
                            onClick = { showTranslationFormatDialog = true }
                        )

                        SettingsRowDivider()

                        Column(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = stringResource(R.string.settings_notification_settings_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                TextButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                                    .putExtra(
                                                        android.provider.Settings.EXTRA_APP_PACKAGE,
                                                        context.packageName
                                                    )
                                            )
                                        }
                                    }
                                ) {
                                    Text(text = stringResource(R.string.settings_notification_settings_entry))
                                }
                            }
                        }
                    }
                }

                // =============================================================
                // Section 4: Privacy policy & unofficial-client disclosure
                // =============================================================
                item(key = "section_privacy") {
                    SettingsCard(
                        icon = Icons.Rounded.Shield,
                        title = stringResource(R.string.settings_privacy_card_title),
                        subtitle = stringResource(R.string.settings_privacy_card_subtitle)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_privacy_policy_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(10.dp))

                        OutlinedButton(
                            onClick = { showPrivacyPolicy = true },
                            shape = RoundedCornerShape(1.dp),
                            border = BorderStroke(1.dp, extended.inputBorder)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.settings_privacy_policy_open),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }

                        Spacer(modifier = Modifier.height(6.dp))

                        Text(
                            text = stringResource(R.string.settings_privacy_body_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(12.dp))
                        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = stringResource(R.string.settings_licenses_title),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.onSurface
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.settings_licenses_summary),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                showLicenses = true
                            },
                            shape = RoundedCornerShape(1.dp),
                            border = BorderStroke(1.dp, extended.inputBorder)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Info,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.settings_licenses_open),
                                style = MaterialTheme.typography.labelMedium
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)
                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = stringResource(R.string.settings_unofficial_title),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.onSurface
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.first_run_unofficial_notice),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }

                // =============================================================
                // Section 5: Version & update check. Manual only: the card exists
                // when the host wires the action, and only its button starts a check.
                // =============================================================
                if (onCheckForUpdates != null) {
                    item(key = "section_update_check") {
                        SettingsCard(
                            icon = Icons.Rounded.SystemUpdate,
                            title = stringResource(R.string.settings_update_card_title),
                            subtitle = stringResource(
                                R.string.settings_update_card_subtitle,
                                BuildConfig.VERSION_NAME,
                                BuildConfig.VERSION_CODE.toString()
                            )
                        ) {
                            AppUpdateCardContent(
                                state = updateCheck,
                                releasesPageUrl = releasesPageUrl.orEmpty(),
                                onCheck = onCheckForUpdates,
                                onOpenUrl = openExternalUrl
                            )
                        }
                    }
                }

                item(key = "settings_bottom_space") {
                    Spacer(modifier = Modifier.height(24.dp))
                }
            }
        }
    }

    // The backup card is a lazy item that the soft keyboard's viewport can dispose; its dialog
    // state and dialogs live here, outside the list, so an open dialog and its passphrase stay.
    if (onExportConfigBackup != null && onInspectConfigBackup != null &&
        onApplyConfigBackup != null
    ) {
        ConfigBackupDialogHost(
            enabled = !busy,
            onExport = onExportConfigBackup,
            onInspect = onInspectConfigBackup,
            onApply = onApplyConfigBackup,
            onFeedback = onCopyFeedback,
            launchAction = onRunConfigBackupAction,
            controller = configBackupDialogController
        )
    }

    // Confirmation Dialog: Clear PDF Cache
    if (showClearCacheDialog) {
        AlertDialog(
            onDismissRequest = { showClearCacheDialog = false },
            title = {
                Text(
                    stringResource(R.string.settings_clear_cache_dialog_title),
                    style = GazetteType.confirmTitle
                )
            },
            text = {
                Text(
                    text = pluralStringResource(
                        R.plurals.settings_clear_cache_dialog_body,
                        cacheStats.fileCount,
                        cacheStats.fileCount,
                        formatBytes(cacheStats.totalBytes)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearCacheDialog = false
                        onClearAllPdfCache()
                    },
                    enabled = !busy,
                    shape = RoundedCornerShape(1.dp),
                    colors = settingsActionColors(destructive = true)
                ) {
                    Text(stringResource(R.string.settings_clear_cache_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearCacheDialog = false }) {
                    Text(stringResource(R.string.settings_clear_cache_cancel))
                }
            }
        )
    }

    // Confirmation Dialog: Clear All Secrets
    if (showClearCredentialsDialog) {
        AlertDialog(
            onDismissRequest = { showClearCredentialsDialog = false },
            title = {
                Text(
                    stringResource(R.string.settings_clear_all_dialog_title),
                    style = GazetteType.confirmTitle
                )
            },
            text = {
                // At 200% font the long disclosure no longer fits a fixed dialog body, so it must
                // scroll instead of clipping the confirm button off screen.
                Box(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = stringResource(R.string.settings_clear_all_dialog_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showClearCredentialsDialog = false
                        onClearAllCredentials()
                    },
                    enabled = !busy,
                    shape = RoundedCornerShape(1.dp),
                    colors = settingsActionColors(destructive = true)
                ) {
                    Text(stringResource(R.string.settings_clear_all_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearCredentialsDialog = false }) {
                    Text(stringResource(R.string.settings_clear_all_cancel))
                }
            }
        )
    }

    // The system stores the per-app language and recreates the Activity, so each option applies
    // on tap: the dialog closes first and there is nothing left to confirm.
    if (showTranslationFormatDialog) {
        AlertDialog(
            onDismissRequest = { showTranslationFormatDialog = false },
            title = { Text(stringResource(R.string.settings_translation_format_title)) },
            text = {
                Column {
                    TranslationFormatPreference.entries.forEach { preference ->
                        val label = when (preference) {
                            TranslationFormatPreference.MONO_FIRST ->
                                stringResource(R.string.settings_translation_format_mono_first)
                            TranslationFormatPreference.DUAL_FIRST ->
                                stringResource(R.string.settings_translation_format_dual_first)
                            TranslationFormatPreference.BOTH ->
                                stringResource(R.string.settings_translation_format_both)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .selectable(
                                    selected = settings.translationPdfFormatPreference == preference,
                                    enabled = !busy,
                                    role = Role.RadioButton,
                                    onClick = {
                                        onSelectTranslationFormatPreference(preference)
                                        showTranslationFormatDialog = false
                                    }
                                )
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = settings.translationPdfFormatPreference == preference,
                                onClick = null,
                                enabled = !busy,
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = colors.primary,
                                    unselectedColor = colors.onSurfaceVariant,
                                    disabledSelectedColor = colors.onSurfaceVariant,
                                    disabledUnselectedColor = colors.onSurfaceVariant
                                )
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Text(text = label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTranslationFormatDialog = false }) {
                    Text(text = stringResource(R.string.settings_language_cancel))
                }
            }
        )
    }

    if (showLanguageDialog) {
        AppLanguageDialog(
            selected = selectedAppLanguage,
            onSelect = { language ->
                showLanguageDialog = false
                context.setAppLanguage(language)
            },
            onDismiss = { showLanguageDialog = false }
        )
    }

    // Confirmation Dialog: a Key from another Zotero account. Nothing has been saved when this is
    // shown — verifying writes nothing — so backing out (button, back or tapping outside) keeps
    // the configured Key, its account and all local data exactly as they were.
    //
    // The account being replaced is read from the pending state, not from the live settings: the
    // text stays on the pair of accounts the user is being asked about, and the consent is only
    // honoured while that is still the configured account.
    val keySwitchDialog = zoteroKeySwitchDialogState(keyValidationState, busy, appStrings)
    if (keySwitchDialog != null) {
        val keySwitchActions = zoteroKeySwitchDialogActions(
            onConfirm = onConfirmZoteroAccountSwitch,
            onCancel = onCancelZoteroAccountSwitch
        )
        ZoteroAccountSwitchDialog(
            title = stringResource(R.string.data_zotero_account_switch_key_confirm_title),
            message = keySwitchDialog.message,
            confirmLabel = stringResource(R.string.data_zotero_account_switch_key_confirm_action),
            enabled = keySwitchDialog.confirmEnabled,
            onConfirm = keySwitchActions.onConfirm,
            onCancel = keySwitchActions.onCancel
        )
    }

    // Confirmation for "Re-fetch all" and "Sign out of OneDrive": the button only opens this
    // dialog, and the action runs once the user confirms. Cancelling or backing out changes
    // nothing; a sync/clear starting while it is open disables only the confirm button.
    val settingsConfirmation = SettingsConfirmationState(pending = pendingSettingsConfirmation)
    settingsConfirmation.pending?.let { action ->
        SettingsConfirmationDialog(
            action = action,
            busy = busy,
            onDismiss = {
                pendingSettingsConfirmation = settingsConfirmation.cancel().pending
            },
            onConfirm = {
                pendingSettingsConfirmation = settingsConfirmation.confirmAndRun(
                    enabled = !busy,
                    onRefetchAll = onSyncFull,
                    onSignOutOneDrive = onSignOutOneDrive
                ).pending
            }
        )
    }

    // Offline privacy policy. The body comes from a packaged asset; the summary is only a fallback
    // if packaging ever drops the file, so the entry never opens an empty screen or a web URL.
    if (showPrivacyPolicy) {
        SettingsPrivacyPolicyDialog(onClose = { showPrivacyPolicy = false })
    }

    // Offline open-source licenses. Every document is a packaged asset under assets/licenses/;
    // this dialog never opens a browser and never performs a network request.
    if (showLicenses) {
        SettingsLicensesDialog(onClose = { showLicenses = false })
    }
}

@Composable
private fun SettingsPrivacyPolicyDialog(onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val context = LocalContext.current
    var privacyPolicyText by remember { mutableStateOf<String?>(null) }
    var privacyPolicyError by remember { mutableStateOf<String?>(null) }
    var privacyReloadToken by remember { mutableStateOf(0) }

    LaunchedEffect(privacyReloadToken) {
        if (privacyPolicyText != null) return@LaunchedEffect
        privacyPolicyError = null
        val loaded = readPackagedAsset(context, PRIVACY_POLICY_ASSET)
        loaded.onSuccess { privacyPolicyText = it }
        loaded.onFailure {
            privacyPolicyError = it.message?.takeIf { message -> message.isNotBlank() }
                ?: it.javaClass.simpleName
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colors.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    // The dialog is its own window, outside the Settings root insets.
                    .horizontalSafeDrawingPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.privacy_policy_close),
                            tint = colors.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.privacy_policy_title),
                            style = GazetteType.masthead,
                            color = colors.onBackground
                        )
                        Text(
                            text = stringResource(R.string.settings_privacy_dialog_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

                val policyError = privacyPolicyError
                when {
                    policyError != null -> Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            shape = RectangleShape,
                            color = extended.warningBg,
                            border = BorderStroke(1.dp, extended.warningBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = null,
                                    tint = extended.warningText,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(
                                        R.string.settings_privacy_load_failed,
                                        policyError
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extended.warningText
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.settings_privacy_policy_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurface
                        )
                        Text(
                            text = stringResource(R.string.settings_privacy_repo_note),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = {
                                privacyPolicyText = null
                                privacyPolicyError = null
                                privacyReloadToken += 1
                            },
                            shape = RoundedCornerShape(1.dp)
                        ) {
                            Text(stringResource(R.string.settings_privacy_retry))
                        }
                    }
                    privacyPolicyText == null -> Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.settings_privacy_loading),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                    else -> Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 16.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = privacyPolicyText.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsLicensesDialog(onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val context = LocalContext.current
    var selectedLicenseDocument by remember { mutableStateOf<LicenseDocument?>(null) }
    var licenseText by remember { mutableStateOf<String?>(null) }
    var licenseError by remember { mutableStateOf<String?>(null) }
    var licenseReloadToken by remember { mutableStateOf(0) }

    LaunchedEffect(selectedLicenseDocument, licenseReloadToken) {
        val document = selectedLicenseDocument ?: return@LaunchedEffect
        licenseError = null
        val loaded = readPackagedAsset(context, "$LICENSES_ASSET_DIR/${document.assetName}")
        loaded.onSuccess { licenseText = it }
        loaded.onFailure {
            licenseText = null
            licenseError = it.message?.takeIf { message -> message.isNotBlank() }
                ?: it.javaClass.simpleName
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = colors.background
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    // The dialog is its own window, outside the Settings root insets.
                    .horizontalSafeDrawingPadding()
            ) {
                val openDocument = selectedLicenseDocument
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            if (openDocument == null) {
                                onClose()
                            } else {
                                selectedLicenseDocument = null
                                licenseText = null
                                licenseError = null
                            }
                        }
                    ) {
                        Icon(
                            imageVector = if (openDocument == null) {
                                Icons.Rounded.Close
                            } else {
                                Icons.AutoMirrored.Rounded.ArrowBack
                            },
                            contentDescription = if (openDocument == null) {
                                stringResource(R.string.settings_licenses_close_content_description)
                            } else {
                                stringResource(R.string.settings_licenses_back_content_description)
                            },
                            tint = colors.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = when {
                                openDocument == null ->
                                    stringResource(R.string.settings_licenses_dialog_title)
                                openDocument.titleRes != null ->
                                    stringResource(openDocument.titleRes!!)
                                else ->
                                    openDocument.title.orEmpty()
                            },
                            style = GazetteType.masthead,
                            color = colors.onBackground
                        )
                        Text(
                            text = openDocument?.let { "assets/licenses/${it.assetName}" }
                                ?: stringResource(R.string.settings_licenses_dialog_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant
                        )
                    }
                }

                HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

                when {
                    openDocument == null -> Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_licenses_intro),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )
                        LICENSE_DOCUMENTS.forEach { document ->
                            Surface(
                                shape = RectangleShape,
                                color = colors.surface,
                                border = BorderStroke(1.dp, extended.inputBorder),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selectedLicenseDocument = document
                                        licenseText = null
                                        licenseError = null
                                    }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Info,
                                        contentDescription = null,
                                        tint = colors.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = when {
                                                document.titleRes != null ->
                                                    stringResource(document.titleRes!!)
                                                else ->
                                                    document.title.orEmpty()
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.onSurface
                                        )
                                        Text(
                                            text = stringResource(document.subtitleRes),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSurfaceVariant
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = null,
                                        tint = colors.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                    licenseError != null -> Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            shape = RectangleShape,
                            color = extended.warningBg,
                            border = BorderStroke(1.dp, extended.warningBorder),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.WarningAmber,
                                    contentDescription = null,
                                    tint = extended.warningText,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(
                                        R.string.settings_license_load_failed,
                                        licenseError ?: "null",
                                        openDocument.assetName
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extended.warningText
                                )
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                licenseText = null
                                licenseError = null
                                licenseReloadToken += 1
                            },
                            shape = RoundedCornerShape(1.dp)
                        ) {
                            Text(stringResource(R.string.settings_license_retry))
                        }
                    }
                    licenseText == null -> Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(modifier = Modifier.size(28.dp))
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.settings_license_loading),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }
                    else -> Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 16.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = licenseText.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Reads a packaged asset on the IO dispatcher; callers decide how to present a failure. */
private suspend fun readPackagedAsset(context: Context, assetPath: String): Result<String> =
    withContext(Dispatchers.IO) {
        runCatching {
            context.assets.open(assetPath)
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
        }
    }

@Composable
private fun SettingsConfirmationDialog(
    action: SettingsConfirmationAction,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val isSignOut = action == SettingsConfirmationAction.SIGN_OUT_ONEDRIVE
    val title = stringResource(
        if (isSignOut) R.string.settings_sign_out_confirm_title
        else R.string.settings_refetch_all_confirm_title
    )
    val message = stringResource(
        if (isSignOut) R.string.settings_sign_out_confirm_message
        else R.string.settings_refetch_all_confirm_message
    )
    val confirmLabel = stringResource(
        if (isSignOut) R.string.settings_sign_out_confirm_action
        else R.string.settings_refetch_all_confirm_action
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = GazetteType.confirmTitle) },
        text = {
            // The message must stay scrollable at 200% font instead of clipping the buttons.
            Box(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = !busy,
                shape = RoundedCornerShape(1.dp),
                colors = settingsActionColors(destructive = isSignOut)
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_confirmation_cancel))
            }
        }
    )
}

@Composable
internal fun SettingsCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    firstSection: Boolean = false,
    measuredForm: Boolean = false,
    content: @Composable () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors

    // Preserve the existing 34dp per-side budget for the measured forms. In particular
    // a 360dp pane still has 292dp for backup actions, the sync footer and badge layout.
    val inset = if (measuredForm) 34.dp - GazetteMetrics.margin else 4.dp
    Column(modifier = modifier.fillMaxWidth().background(colors.background)) {
        if (!firstSection) GazetteSectionRule()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = if (firstSection) 0.dp else 9.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = GazetteType.section,
                    color = colors.onBackground,
                    modifier = Modifier.semantics { heading() }
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = extended.gazetteMeta
                )
            }
            Icon(icon, contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
        }
        SettingsRowDivider()
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = inset).padding(top = 8.dp)) {
            content()
        }
    }
}

@Composable
private fun SettingsRowDivider() {
    HorizontalDivider(thickness = GazetteMetrics.hairline, color = ZoteroStudyTheme.extendedColors.hairlineDivider)
}

@Composable
private fun SettingsPaperTintTiles(
    selected: PdfPaperTint,
    enabled: Boolean,
    onSelect: (PdfPaperTint) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tileShape = RoundedCornerShape(GazetteMetrics.chipRadius)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // Equal tile heights even when one label wraps to two lines at 360dp English.
            .height(IntrinsicSize.Min)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(
            SettingsReaderComfortPolicy.PAPER_TINT_TILE_GAP_DP.dp
        )
    ) {
        SettingsReaderComfortPolicy.PAPER_TINT_ORDER.forEach { tint ->
            val isSelected = tint == selected
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    // Four tiles must stay real touch targets (>= 48dp) on the narrowest phones.
                    .heightIn(min = 48.dp)
                    .widthIn(min = 48.dp)
                    .clip(tileShape)
                    .background(
                        color = if (isSelected) colors.primaryContainer else colors.surfaceVariant,
                        shape = tileShape
                    )
                    .border(
                        width = if (isSelected) 2.dp else 1.dp,
                        color = if (isSelected) colors.primary else colors.outline,
                        shape = tileShape
                    )
                    .selectable(
                        selected = isSelected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onSelect(tint) }
                    )
                    .testTag(SettingsReaderComfortPolicy.paperTintTag(tint))
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(Color(tint.pageSheetSurfaceArgb))
                        .border(1.dp, colors.outline, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(Color(tint.inkArgb))
                    )
                }
                Text(
                    text = stringResource(SettingsReaderComfortPolicy.paperTintLabelRes(tint)),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isSelected) colors.onPrimaryContainer else colors.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    switchTag: String? = null
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(enabled = enabled) { onCheckedChange(!checked) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier.then(
                if (switchTag != null) Modifier.testTag(switchTag) else Modifier
            ),
            colors = SwitchDefaults.colors(
                checkedThumbColor = colors.onPrimary,
                checkedTrackColor = colors.primary,
                uncheckedTrackColor = colors.surfaceVariant,
                uncheckedThumbColor = colors.onSurfaceVariant,
                uncheckedBorderColor = colors.outline,
                disabledCheckedTrackColor = colors.onSurfaceVariant,
                disabledCheckedThumbColor = colors.background,
                disabledUncheckedTrackColor = colors.surfaceVariant,
                disabledUncheckedThumbColor = colors.onSurfaceVariant,
                disabledUncheckedBorderColor = colors.outline
            )
        )
    }
}

/**
 * The "App language" row. It is a navigation row rather than a switch because the choice lives
 * in the system ([io.github.lionelsy.zoteroreader.util.appLanguage]); on Android 12 and below it
 * is not clickable, but the subtitle still explains why and that the app follows the system.
 */
@Composable
private fun SettingsLanguageRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    SettingsChoiceRow(
        title = title,
        subtitle = subtitle,
        enabled = enabled,
        onClick = onClick
    )
}

/**
 * The shared navigation row used by the appearance rows (language, theme): a 48dp target with
 * a title, the current value as subtitle and a trailing chevron while clickable.
 */
@Composable
private fun SettingsChoiceRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val keyStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
    val valueStyle = MaterialTheme.typography.labelLarge.tabular()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = GazetteMetrics.touch)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        BoxWithConstraints(Modifier.weight(1f)) {
            val stack = securityPostureValueStacks(
                availableWidthDp = maxWidth.value,
                labelWidthDp = rememberedTextWidthDp(title, keyStyle),
                valueWidthDp = rememberedTextWidthDp(subtitle, valueStyle)
            )
            if (stack) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, style = keyStyle, color = colors.onBackground)
                    Text(subtitle, style = valueStyle, color = colors.onSurfaceVariant)
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = keyStyle, color = colors.onBackground)
                    Spacer(Modifier.weight(1f))
                    Text(subtitle, style = valueStyle, color = colors.onSurfaceVariant)
                }
            }
        }
        if (enabled) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

/**
 * The three language choices. Selecting one is the whole action: the system stores it and the
 * Activity is recreated, so the dialog closes before the change and shows no confirm button.
 */
@Composable
private fun AppLanguageDialog(
    selected: AppLanguage,
    onSelect: (AppLanguage) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.settings_language_title),
                style = GazetteType.confirmTitle
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                AppLanguage.entries.forEach { language ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(if (language == selected) colors.onSurface else Color.Transparent)
                            .selectable(
                                selected = language == selected,
                                role = Role.RadioButton,
                                onClick = { onSelect(language) }
                            )
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = language == selected,
                            colors = RadioButtonDefaults.colors(
                                selectedColor = colors.background,
                                unselectedColor = colors.onSurfaceVariant
                            ),
                            onClick = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(appLanguageLabelRes(language)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (language == selected) colors.background else colors.onSurface
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_language_cancel))
            }
        }
    )
}

@StringRes
private fun appLanguageLabelRes(language: AppLanguage): Int = when (language) {
    AppLanguage.SYSTEM -> R.string.settings_language_follow_system
    AppLanguage.SIMPLIFIED_CHINESE -> R.string.settings_language_chinese_simplified
    AppLanguage.ENGLISH -> R.string.settings_language_english
}

/**
 * The "Theme" row and its dialog. The choice is a local appearance preference, so it applies on
 * tap without confirmation; the dialog state stays inside this row to keep the screen's own
 * composition unchanged apart from the single callback.
 */
@Composable
private fun SettingsThemeRow(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit
) {
    var showDialog by remember { mutableStateOf(false) }
    SettingsChoiceRow(
        title = stringResource(R.string.settings_theme_title),
        subtitle = stringResource(SettingsThemeSelection.labelRes(selected)),
        enabled = true,
        onClick = { showDialog = true }
    )
    if (showDialog) {
        ThemeModeDialog(
            selected = selected,
            onSelect = { mode ->
                showDialog = false
                onSelect(mode)
            },
            onDismiss = { showDialog = false }
        )
    }
}

/**
 * The three theme choices. Selecting one applies immediately, so the dialog closes before the
 * change and has no confirm button; cancelling or dismissing keeps the current mode.
 */
@Composable
private fun ThemeModeDialog(
    selected: ThemeMode,
    onSelect: (ThemeMode) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.settings_theme_title),
                style = GazetteType.confirmTitle
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                SettingsThemeSelection.options().forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(if (mode == selected) colors.onSurface else Color.Transparent)
                            .selectable(
                                selected = mode == selected,
                                role = Role.RadioButton,
                                onClick = { onSelect(mode) }
                            )
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = mode == selected,
                            colors = RadioButtonDefaults.colors(
                                selectedColor = colors.background,
                                unselectedColor = colors.onSurfaceVariant
                            ),
                            onClick = null
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(SettingsThemeSelection.labelRes(mode)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (mode == selected) colors.background else colors.onSurface
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_theme_cancel))
            }
        }
    )
}

@Composable
private fun StatusPillBadge(
    label: String,
    icon: ImageVector,
    iconTint: Color,
    bgColor: Color
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(GazetteMetrics.chipRadius),
        color = bgColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(13.dp)
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurface
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CrashDiagnosticsCard(
    reportText: String,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
    onCopyReport: () -> Unit,
    onClearReport: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors

    Surface(
        shape = RectangleShape,
        color = extended.warningBg,
        border = BorderStroke(1.dp, extended.warningBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RectangleShape,
                    color = colors.surface,
                    modifier = Modifier.size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.BugReport,
                            contentDescription = null,
                            tint = extended.warningText,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.settings_crash_title),
                        style = GazetteType.section,
                        modifier = Modifier.semantics { heading() },
                        color = extended.warningText
                    )
                    Text(
                        text = stringResource(R.string.settings_crash_subtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    onClick = onToggleExpand,
                    shape = RoundedCornerShape(1.dp),
                    border = BorderStroke(1.dp, extended.warningBorder),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        tint = extended.warningText,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (expanded) {
                            stringResource(R.string.settings_crash_collapse)
                        } else {
                            stringResource(R.string.settings_crash_expand)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = extended.warningText
                    )
                }

                Button(
                    onClick = onCopyReport,
                    shape = RoundedCornerShape(1.dp),
                    colors = settingsActionColors(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        stringResource(R.string.settings_crash_copy),
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                TextButton(onClick = onClearReport) {
                    Text(
                        text = stringResource(R.string.settings_crash_clear),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.error
                    )
                }
            }

            androidx.compose.animation.AnimatedVisibility(visible = expanded) {
                Surface(
                    shape = RectangleShape,
                    color = colors.surface,
                    border = BorderStroke(1.dp, extended.inputBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                text = reportText,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace
                                ),
                                color = colors.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SecurityNoticeBadge(
    icon: ImageVector,
    text: String
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RectangleShape,
        color = colors.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier
                    .padding(top = 1.dp)
                    .size(14.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
        }
    }
}

/** Left half of the sync footer: what was synced and when, plus the last error. */
@Composable
private fun ZoteroSyncCounts(
    hasEverSynced: Boolean,
    syncState: SyncStateEntity?,
    strings: AppStrings,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = modifier) {
        Text(
            text = if (hasEverSynced) {
                pluralStringResource(
                    R.plurals.settings_zotero_sync_count,
                    syncState?.totalItemsSynced ?: 0,
                    UiCopy.formatCount(syncState?.totalItemsSynced ?: 0)
                )
            } else {
                stringResource(R.string.settings_zotero_never_synced)
            },
            style = MaterialTheme.typography.labelMedium.tabular(),
            color = colors.onSurface
        )
        if (hasEverSynced) {
            Text(
                text = stringResource(
                    R.string.settings_sync_last_synced,
                    UiCopy.relativeTimeLabel(
                        syncState!!.lastSyncTimestamp,
                        strings = strings
                    )
                ),
                style = MaterialTheme.typography.labelSmall.tabular(),
                color = colors.onSurfaceVariant
            )
        }
        val lastError = syncState?.lastError
        if (!lastError.isNullOrBlank()) {
            Text(
                text = lastError,
                style = MaterialTheme.typography.labelSmall,
                color = colors.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Right half of the sync footer: the full re-fetch action and its hint. The button only asks for
 * confirmation; the screen runs [onSyncFull] after the user confirms the dialog.
 */
@Composable
private fun ZoteroRefetchBlock(
    enabled: Boolean,
    onRequestRefetchAll: () -> Unit,
    hintMaxLines: Int,
    modifier: Modifier = Modifier,
    horizontalAlignment: Alignment.Horizontal = Alignment.Start
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier = modifier, horizontalAlignment = horizontalAlignment) {
        TextButton(
            onClick = onRequestRefetchAll,
            colors = settingsTextActionColors(),
            enabled = enabled
        ) {
            Text(
                text = stringResource(R.string.settings_sync_full_again),
                style = MaterialTheme.typography.labelMedium
            )
        }
        Text(
            text = stringResource(R.string.settings_sync_full_hint),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            maxLines = hintMaxLines,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Measures [text] as a single unwrapped line and remembers the result until the text, its style,
 * the density/font scale, the layout direction or the measurer changes. Callers still decide how
 * to lay out the label from the live available width.
 */
@Composable
private fun rememberedTextWidthDp(text: String, style: TextStyle): Float {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val textMeasurer = rememberTextMeasurer()
    return remember(text, style, density, layoutDirection, textMeasurer) {
        with(density) {
            textMeasurer.measure(
                text = AnnotatedString(text),
                style = style,
                softWrap = false,
                maxLines = 1
            ).size.width.toDp().value
        }
    }
}

/**
 * Widest single-line label among [labels], measured together inside one [remember] block so a
 * recomposition with unchanged inputs reuses the result.
 */
@Composable
private fun rememberedWidestTextWidthDp(labels: List<String>, style: TextStyle): Float {
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val textMeasurer = rememberTextMeasurer()
    return remember(labels, style, density, layoutDirection, textMeasurer) {
        with(density) {
            labels.maxOf { label ->
                textMeasurer.measure(
                    text = AnnotatedString(label),
                    style = style,
                    softWrap = false,
                    maxLines = 1
                ).size.width.toDp().value
            }
        }
    }
}

@Composable
private fun SecurityPostureRow(
    label: String,
    value: String
) {
    val colors = MaterialTheme.colorScheme
    val labelStyle = MaterialTheme.typography.labelSmall
    val valueStyle = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium)
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        // The English write-scope value needs ~270dp and used to be capped to one line inside the
        // ~200dp that "Sign out" and the sharing row left for it, so the recommendation was
        // ellipsized away. Give the value its own line when it cannot share one with the label.
        val stack = securityPostureValueStacks(
            availableWidthDp = maxWidth.value,
            labelWidthDp = rememberedTextWidthDp(label, labelStyle),
            valueWidthDp = rememberedTextWidthDp(value, valueStyle)
        )
        if (stack) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = label,
                    style = labelStyle,
                    color = colors.onSurfaceVariant
                )
                Text(
                    text = value,
                    style = valueStyle,
                    color = colors.onSurface
                )
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = label,
                    style = labelStyle,
                    color = colors.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(SECURITY_POSTURE_LABEL_GAP_DP.dp))
                Text(
                    text = value,
                    style = valueStyle,
                    color = colors.onSurface
                )
            }
        }
    }
}

@Composable
private fun settingsActionColors(destructive: Boolean = false) = with(MaterialTheme.colorScheme) {
    ButtonDefaults.buttonColors(
        containerColor = if (destructive) error else onSurface,
        contentColor = if (destructive) onError else background,
        disabledContainerColor = surfaceVariant,
        disabledContentColor = onSurfaceVariant
    )
}

@Composable
private fun settingsTextActionColors(destructive: Boolean = false) = with(MaterialTheme.colorScheme) {
    ButtonDefaults.textButtonColors(
        contentColor = if (destructive) error else primary,
        disabledContentColor = onSurfaceVariant
    )
}

@Composable
private fun editorialTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = MaterialTheme.colorScheme.primary,
    unfocusedBorderColor = ZoteroStudyTheme.extendedColors.inputBorder,
    unfocusedLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    focusedLabelColor = MaterialTheme.colorScheme.primary,
    focusedContainerColor = MaterialTheme.colorScheme.surface,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
    disabledBorderColor = ZoteroStudyTheme.extendedColors.inputBorder,
    disabledLabelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
    disabledPlaceholderColor = MaterialTheme.colorScheme.onSurfaceVariant
)

/**
 * Bridge between the config-backup card (a lazy list item that can leave composition) and its
 * dialog host (composed outside the list), so an open export/import dialog and its passphrase
 * survive the card's item being disposed while the soft keyboard shrinks the list viewport.
 */
private class ConfigBackupDialogController {
    var openExport: () -> Unit = {}
    var openImport: () -> Unit = {}
}

/**
 * Portable encrypted backup for the credentials that a normal app update preserves but an
 * uninstall, a signature change or "clear all data" destroys. The library is not included: it is
 * re-synced from Zotero, and PDFs are re-downloaded.
 *
 * The import is two steps. `onInspect` decrypts and decides (nothing is written). A backup from the
 * same Zotero account, or from a device without a Key, is applied right away; a backup from another
 * account first shows the confirmation carried by `ConfigBackupImportPlan.accountSwitchConfirmation`,
 * because applying it clears the previous account's local library, read marks, reading positions and
 * PDFs. Only the agreeing tap calls `onApply` with `confirmedAccountSwitch = true`.
 *
 * The card itself only renders the card and its two buttons; the dialog state, passphrase and file
 * launchers live in [ConfigBackupDialogHost] outside the lazy list, because a list item can be
 * disposed (for example when the IME shrinks the viewport) and would otherwise take an open dialog
 * and the text typed into it with it.
 */
@Composable
private fun ConfigBackupCard(
    enabled: Boolean,
    actions: ConfigBackupDialogController
) {
    val colors = MaterialTheme.colorScheme
    SettingsCard(
        icon = Icons.Rounded.Save,
        title = stringResource(R.string.settings_backup_card_title),
        measuredForm = true,
        subtitle = stringResource(R.string.settings_backup_card_subtitle)
    ) {
        Text(
            text = stringResource(R.string.settings_backup_card_hint),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(10.dp))

        // Two half-width buttons leave ~95dp for a label. "Export encrypted backup" needs ~144dp
        // in values-en, which split it into a very tall multi-line block at 360dp; measure the
        // labels and stack the buttons when the row cannot show them on one line.
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val actionStyle = MaterialTheme.typography.labelMedium
            val exportLabel = stringResource(R.string.settings_backup_export_action)
            val importLabel = stringResource(R.string.settings_backup_import_action)
            val longestLabelWidthDp =
                rememberedWidestTextWidthDp(listOf(exportLabel, importLabel), actionStyle)
            val stack = backupActionsStack(maxWidth.value, longestLabelWidthDp)

            if (stack) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(BACKUP_ACTION_GAP_DP.dp)
                ) {
                    BackupActionButton(
                        icon = Icons.Rounded.Save,
                        label = exportLabel,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { actions.openExport() }
                    )
                    BackupActionButton(
                        icon = Icons.Rounded.UploadFile,
                        label = importLabel,
                        enabled = enabled,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { actions.openImport() }
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(BACKUP_ACTION_GAP_DP.dp)
                ) {
                    BackupActionButton(
                        icon = Icons.Rounded.Save,
                        label = exportLabel,
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                        onClick = { actions.openExport() }
                    )
                    BackupActionButton(
                        icon = Icons.Rounded.UploadFile,
                        label = importLabel,
                        enabled = enabled,
                        modifier = Modifier.weight(1f),
                        onClick = { actions.openImport() }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = stringResource(
                R.string.settings_backup_passphrase_hint,
                ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
            ),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant
        )
    }
}

/**
 * State and dialogs of the config-backup card. Composed once by SettingsScreen outside the
 * LazyColumn so the export/import dialog and the passphrases typed into it outlive the card's
 * list item.
 */
@Composable
private fun ConfigBackupDialogHost(
    enabled: Boolean,
    onExport: suspend (CharArray, Boolean) -> Result<ByteArray>,
    onInspect: suspend (ByteArray, CharArray) -> Result<ConfigBackupImportPlan>,
    onApply: suspend (ConfigBackupImportPlan, confirmedAccountSwitch: Boolean) -> Result<String>,
    onFeedback: (String) -> Unit,
    launchAction: ((suspend () -> Unit) -> Unit)? = null,
    controller: ConfigBackupDialogController
) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // An export/import keeps writing the file or the library after the dialog's composition goes
    // away (the activity rebuilds for a language, dark-mode or font-size change). The host's
    // launcher runs those actions in the ViewModel scope; without one, the composition scope is
    // still the fallback for previews.
    val runAction: ((suspend () -> Unit) -> Unit) =
        launchAction ?: { block -> scope.launch { block() } }
    val strings = rememberAppStrings()

    var backupUiState by remember { mutableStateOf(ConfigBackupImportUiState()) }
    var passphrase by remember { mutableStateOf("") }
    var confirmPassphrase by remember { mutableStateOf("") }
    // Whether the export carries the local reading progress. Not persisted: every export dialog
    // opens with the choice on again, and only the pending export carries it to the file picker.
    val exportChoice = remember { ConfigBackupExportChoice() }
    val includeProgress by exportChoice.includedFlow.collectAsState()
    var backupError by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var workingLabel by remember { mutableStateOf(strings[R.string.settings_backup_working_checking]) }
    var pendingExportPassphrase by remember { mutableStateOf<CharArray?>(null) }
    var pendingImportBytes by remember { mutableStateOf<ByteArray?>(null) }

    val createDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ConfigBackupManager.MIME_TYPE)
    ) { uri ->
        val pass = pendingExportPassphrase
        val withProgress = exportChoice.consumePending()
        pendingExportPassphrase = null
        when (backupExportPickerAction(hasUri = uri != null, hasPassphrase = pass != null)) {
            BackupExportPickerAction.Ignore -> {
                pass?.fill('\u0000')
                return@rememberLauncherForActivityResult
            }
            BackupExportPickerAction.CleanupInterrupted -> {
                val targetUri = uri
                if (targetUri != null) {
                    handleInterruptedBackupExport(
                        runAction = runAction,
                        onFeedback = { onFeedback(strings[R.string.settings_backup_export_interrupted]) },
                        deleteDocument = { deleteCreatedEmptyBackupDocument(context, targetUri) }
                    )
                }
                return@rememberLauncherForActivityResult
            }
            BackupExportPickerAction.Export -> Unit
        }
        // Export 分支保证 uri 与 pass 均非空；保留原守卫给出编译期非空并防御意外状态。
        if (uri == null || pass == null) {
            pass?.fill('\u0000')
            return@rememberLauncherForActivityResult
        }
        runAction {
            working = true
            val encrypted = onExport(pass, withProgress)
            pass.fill('\u0000')
            val message = encrypted.fold(
                onSuccess = { bytes ->
                    runCatching {
                        withContext(Dispatchers.IO) {
                            ConfigBackupDocumentWriter(
                                ContentResolverBackupDocumentIo(context.contentResolver, uri),
                                strings
                            ).write(bytes)
                        }
                    }.fold(
                        onSuccess = { strings[R.string.settings_backup_exported] },
                        onFailure = {
                            it.message ?: strings.format(
                                R.string.settings_backup_export_failed,
                                strings[R.string.settings_backup_write_failed_fallback]
                            )
                        }
                    )
                },
                onFailure = {
                    strings.format(
                        R.string.settings_backup_export_encrypt_failed,
                        it.message ?: strings[R.string.settings_backup_encrypt_failed_fallback]
                    )
                }
            )
            working = false
            onFeedback(message)
        }
    }

    val openDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runAction {
            working = true
            val read = runCatching {
                withContext(Dispatchers.IO) {
                    val limit = ConfigBackupManager.MAX_BACKUP_BYTES
                    val size = context.contentResolver.openFileDescriptor(uri, "r")
                        ?.use { it.statSize } ?: -1L
                    if (size > limit) {
                        error(strings[R.string.settings_backup_file_too_large_open])
                    }
                    // statSize is -1 for many providers and can be wrong. Enforce the cap while
                    // reading so a huge or lying file is never pulled into memory in full.
                    val input = context.contentResolver.openInputStream(uri)
                        ?: error(strings[R.string.settings_backup_read_selected_failed])
                    val buffer = ByteArrayOutputStream()
                    input.use { stream ->
                        val chunk = ByteArray(64 * 1024)
                        while (true) {
                            val readCount = stream.read(chunk)
                            if (readCount < 0) break
                            if (buffer.size().toLong() + readCount > limit) {
                                error(strings[R.string.settings_backup_file_too_large_read])
                            }
                            buffer.write(chunk, 0, readCount)
                        }
                    }
                    buffer.toByteArray()
                }
            }
            working = false
            read.onSuccess { bytes ->
                pendingImportBytes = bytes
                passphrase = ""
                confirmPassphrase = ""
                backupError = null
                backupUiState = backupUiState.openMode(ConfigBackupMode.IMPORT)
            }.onFailure {
                onFeedback(
                    strings.format(
                        R.string.settings_backup_read_failed,
                        it.message ?: strings[R.string.settings_backup_read_failed_fallback]
                    )
                )
            }
        }
    }

    fun closeDialog() {
        if (working) return
        backupUiState = backupUiState.closeDialog()
        passphrase = ""
        confirmPassphrase = ""
        backupError = null
        pendingImportBytes = null
    }

    /** Step 2. Replaces both dialogs with the progress row while it runs and reports the result. */
    suspend fun applyImport(plan: ConfigBackupImportPlan, confirmedAccountSwitch: Boolean) {
        backupUiState = backupUiState.beginApply()
        working = true
        workingLabel = strings[R.string.settings_backup_restoring]
        backupError = null
        val result = onApply(plan, confirmedAccountSwitch)
        working = false
        result.onSuccess { message ->
            backupUiState = backupUiState.applySucceeded()
            pendingImportBytes = null
            passphrase = ""
            confirmPassphrase = ""
            onFeedback(message)
        }.onFailure {
            backupError = it.message ?: strings[R.string.settings_backup_import_failed]
        }
    }

    controller.openExport = {
        passphrase = ""
        confirmPassphrase = ""
        exportChoice.resetOnOpen()
        backupError = null
        backupUiState = backupUiState.openMode(ConfigBackupMode.EXPORT)
    }
    controller.openImport = {
        when (launchSystemPicker { openDocument.launch(arrayOf("*/*")) }) {
            SystemPickerLaunchResult.Launched -> Unit
            SystemPickerLaunchResult.NoPickerAvailable ->
                onFeedback(strings[R.string.settings_file_picker_unavailable])
        }
    }

    // A backup from another Zotero account takes the place of the import dialog until the user
    // decides. Nothing has been written at this point, so cancelling really changes nothing.
    val mode = backupUiState.mode
    val accountSwitch = backupUiState.pendingAccountSwitch
    val backupPrompt = backupUiState.prompt
    if (backupPrompt is ConfigBackupDialogPrompt.AccountSwitchConfirmation) {
        ZoteroAccountSwitchDialog(
            title = stringResource(R.string.data_zotero_account_switch_import_confirm_title),
            message = backupPrompt.message,
            confirmLabel = stringResource(R.string.data_zotero_account_switch_import_confirm_action),
            enabled = enabled,
            onConfirm = {
                val confirmed = backupUiState.confirmAccountSwitch()
                backupUiState = confirmed.state
                val apply = confirmed.decision as? ConfigBackupImportDecision.Apply
                if (apply != null) {
                    runAction {
                        applyImport(apply.plan, confirmedAccountSwitch = apply.confirmedAccountSwitch)
                    }
                }
            },
            onCancel = {
                backupUiState = backupUiState.cancelAccountSwitch().state
                closeDialog()
                onFeedback(strings[R.string.data_zotero_account_switch_import_cancelled])
            }
        )
    }

    // The confirmation replaces the import dialog rather than stacking a second dialog on it.
    mode?.takeIf { accountSwitch == null }?.let { currentMode ->
        val isExport = currentMode == ConfigBackupMode.EXPORT
        val minPassphraseLength = if (isExport) {
            ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
        } else {
            ConfigBackupManager.IMPORT_MIN_PASSPHRASE_LENGTH
        }
        AlertDialog(
            onDismissRequest = { closeDialog() },
            title = {
                Text(
                    text = if (isExport) {
                        stringResource(R.string.settings_backup_export_dialog_title)
                    } else {
                        stringResource(R.string.settings_backup_import_dialog_title)
                    },
                    style = GazetteType.confirmTitle
                )
            },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    // Leads both dialogs: the file is a credential file, and what a leaked one
                    // allows. Same facts and same words in export and import (see the copy object).
                    val dialogCopy = configBackupDialogCopy(isExport, strings)
                    ConfigBackupSecretWarning(
                        title = dialogCopy.title,
                        facts = dialogCopy.facts,
                        advice = dialogCopy.advice
                    )

                    Text(
                        text = dialogCopy.body,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = passphrase,
                        onValueChange = {
                            passphrase = it
                            backupError = null
                        },
                        enabled = !working,
                        label = {
                            Text(
                                stringResource(
                                    R.string.settings_backup_passphrase_label,
                                    minPassphraseLength
                                )
                            )
                        },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                            imeAction = if (isExport) ImeAction.Next else ImeAction.Done
                        ),
                        singleLine = true,
                        shape = RoundedCornerShape(GazetteMetrics.inputRadius),
                        colors = editorialTextFieldColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { password() }
                    )

                    if (isExport) {
                        val strength = ConfigBackupPassphrasePolicy.strength(passphrase)
                        Text(
                            text = ConfigBackupPassphraseCopy.strengthHint(strength, strings),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (strength == BackupPassphraseStrength.WEAK) {
                                colors.error
                            } else {
                                colors.onSurfaceVariant
                            }
                        )
                        OutlinedTextField(
                            value = confirmPassphrase,
                            onValueChange = {
                                confirmPassphrase = it
                                backupError = null
                            },
                            enabled = !working,
                            label = { Text(stringResource(R.string.settings_backup_passphrase_confirm_label)) },
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                                keyboardType = KeyboardType.Password,
                                imeAction = ImeAction.Done
                            ),
                            singleLine = true,
                            shape = RoundedCornerShape(GazetteMetrics.inputRadius),
                            colors = editorialTextFieldColors(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { password() }
                        )

                        // Optional since schema version 2. The state is dialog-only: reopening the
                        // dialog starts checked again, and nothing here reaches the preferences.
                        // The whole row toggles: the label runs over several lines, and a target
                        // that is only the small box is easy to miss at 200% text.
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = includeProgress,
                                    enabled = !working,
                                    role = Role.Checkbox,
                                    onValueChange = {
                                        exportChoice.setIncluded(it)
                                        backupError = null
                                    }
                                ),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = includeProgress,
                                onCheckedChange = null,
                                enabled = !working,
                                colors = CheckboxDefaults.colors(
                                    checkedColor = colors.primary,
                                    uncheckedColor = colors.onSurfaceVariant,
                                    checkmarkColor = if (working) colors.background else colors.onPrimary,
                                    disabledCheckedColor = colors.onSurfaceVariant,
                                    disabledUncheckedColor = colors.onSurfaceVariant
                                ),
                                modifier = Modifier.padding(horizontal = 12.dp)
                            )
                            Text(
                                text = stringResource(R.string.settings_backup_export_include_progress),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    if (working) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Text(
                                text = if (isExport) {
                                    stringResource(R.string.settings_backup_encrypting)
                                } else {
                                    workingLabel
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant
                            )
                        }
                    }

                    backupError?.let {
                        BackupErrorText(it)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val pass = passphrase
                        if (pass.length < minPassphraseLength) {
                            backupError = strings.format(
                                R.string.settings_backup_passphrase_too_short_dialog,
                                minPassphraseLength
                            )
                            return@Button
                        }
                        if (isExport) {
                            if (pass != confirmPassphrase) {
                                backupError = strings[R.string.settings_backup_passphrase_mismatch]
                                return@Button
                            }
                            if (ConfigBackupPassphrasePolicy.isDegenerate(pass)) {
                                backupError = strings[R.string.settings_backup_passphrase_too_weak]
                                return@Button
                            }
                            pendingExportPassphrase = pass.toCharArray()
                            exportChoice.capturePending()
                            backupUiState = backupUiState.hideMode()
                            passphrase = ""
                            confirmPassphrase = ""
                            backupError = null
                            if (launchSystemPicker { createDocument.launch(defaultBackupFileName()) } ==
                                SystemPickerLaunchResult.NoPickerAvailable
                            ) {
                                pendingExportPassphrase = discardPendingExportPassphrase(pendingExportPassphrase)
                                exportChoice.clearPending()
                                onFeedback(strings[R.string.settings_file_picker_unavailable])
                            }
                        } else {
                            val bytes = pendingImportBytes
                            if (bytes == null) {
                                backupError = strings[R.string.settings_backup_select_file_required]
                                return@Button
                            }
                            val chars = pass.toCharArray()
                            runAction {
                                working = true
                                workingLabel = strings[R.string.settings_backup_working_checking_import]
                                backupError = null
                                // Step 1 writes nothing. A backup from another Zotero account only
                                // gets its confirmation shown here; the wipe happens in step 2.
                                val inspected = onInspect(bytes, chars)
                                chars.fill('\u0000')
                                inspected.onSuccess { plan ->
                                    val transition = backupUiState.afterInspection(plan)
                                    backupUiState = transition.state
                                    when (val decision = transition.decision) {
                                        ConfigBackupImportDecision.AwaitingConfirmation -> {
                                            working = false
                                            // The passphrase is no longer needed: step 2 works on
                                            // the decrypted plan.
                                            passphrase = ""
                                        }
                                        is ConfigBackupImportDecision.Apply ->
                                            applyImport(decision.plan, decision.confirmedAccountSwitch)
                                        ConfigBackupImportDecision.Cancelled -> Unit
                                        null -> Unit
                                    }
                                }.onFailure {
                                    working = false
                                    backupError = it.message
                                        ?: strings[R.string.settings_backup_import_failed_inspect]
                                }
                            }
                        }
                    },
                    enabled = !working &&
                        passphrase.length >= minPassphraseLength &&
                        (!isExport || passphrase == confirmPassphrase),
                    shape = RoundedCornerShape(1.dp),
                    colors = settingsActionColors()
                ) {
                    Text(
                        if (isExport) {
                            stringResource(R.string.settings_backup_choose_location)
                        } else {
                            stringResource(R.string.settings_backup_decrypt_and_import)
                        }
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { closeDialog() },
                    enabled = !working,
                    colors = settingsTextActionColors()
                ) {
                    Text(stringResource(R.string.settings_backup_cancel))
                }
            }
        )
    }
}

/**
 * The failure line of the config-backup dialog. It changes while the dialog stays open (a wrong
 * passphrase, an unreadable file), so it is a polite live region: TalkBack re-reads it without the
 * user having to swipe back to the line.
 */
@Composable
internal fun BackupErrorText(message: String) {
    Text(
        text = message,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    )
}

/**
 * The progress sentence of the Zotero card while a sync runs. It is the same sentence as the list's
 * sync strip, but the strip is not on screen while Settings is, so this copy is a polite live
 * region of its own: TalkBack re-reads each new stage without the user finding the line again.
 */
@Composable
internal fun SettingsSyncProgressLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.tabular(),
        color = MaterialTheme.colorScheme.primary,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    )
}

/**
 * One config-backup action button. The content padding, icon size and icon gap are mirrored by
 * [BACKUP_ACTION_HORIZONTAL_PADDING_DP] / [BACKUP_ACTION_ICON_DP] / [BACKUP_ACTION_ICON_GAP_DP],
 * which [backupActionsStack] uses to decide whether two buttons fit one row.
 */
@Composable
private fun BackupActionButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(1.dp),
        colors = ButtonDefaults.filledTonalButtonColors(
            containerColor = colors.onSurface,
            contentColor = colors.background,
            disabledContainerColor = colors.surfaceVariant,
            disabledContentColor = colors.onSurfaceVariant
        ),
        contentPadding = PaddingValues(
            horizontal = BACKUP_ACTION_HORIZONTAL_PADDING_DP.dp,
            vertical = 8.dp
        ),
        modifier = modifier.heightIn(min = 48.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(BACKUP_ACTION_ICON_DP.dp)
        )
        Spacer(modifier = Modifier.width(BACKUP_ACTION_ICON_GAP_DP.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium
        )
    }
}

/**
 * Destructive confirmation for moving to another Zotero account (Key change or backup import).
 * [message] comes from `ZoteroAccountSwitchCopy`, so it always names what is deleted and that read
 * marks and reading positions cannot be recovered. Every way of leaving without [onConfirm] is a
 * cancel: the caller has written nothing when this is shown. Cancelling is therefore never
 * disabled — only the destructive [onConfirm] waits for [enabled] (no sync, no clear-all running).
 */
@Composable
private fun ZoteroAccountSwitchDialog(
    title: String,
    message: String,
    confirmLabel: String,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title, style = GazetteType.confirmTitle) },
        text = {
            // The disclosure is long; at 200% font it must scroll instead of clipping the buttons.
            Box(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                enabled = enabled,
                shape = RoundedCornerShape(1.dp),
                colors = settingsActionColors(destructive = true)
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text(stringResource(R.string.settings_account_switch_cancel))
            }
        }
    )
}

private fun defaultBackupFileName(): String {
    val stamp = java.time.LocalDateTime.now().format(
        java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm", Locale.US)
    )
    return "zoterood-backup-$stamp.${ConfigBackupManager.FILE_EXTENSION}"
}

private fun clearClipboardIfMatches(context: Context, submittedSecret: String) {
    if (submittedSecret.isBlank()) return
    runCatching {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = manager.primaryClip ?: return
        if (clip.itemCount <= 0) return
        val clipText = clip.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        if (clipText == submittedSecret) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                manager.clearPrimaryClip()
            } else {
                manager.setPrimaryClip(ClipData.newPlainText("", ""))
            }
        }
    }
}

private fun isCacheLimitOptionSelected(currentBytes: Long, option: CacheLimitOption): Boolean {
    return if (option.bytes >= MainViewModel.UNLIMITED_CACHE_BYTES) {
        currentBytes >= MainViewModel.UNLIMITED_CACHE_BYTES
    } else {
        currentBytes == option.bytes
    }
}
