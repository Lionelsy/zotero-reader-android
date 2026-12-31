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
    val zoteroKeyState = rememberSettingsZoteroKeyState(keyValidationState)
    val appStrings = rememberAppStrings()
    val clientIdInput = rememberSaveable(settings.oneDriveClientId) {
        mutableStateOf(settings.oneDriveClientId.orEmpty())
    }
    val basePathInput = rememberSaveable(settings.oneDriveBasePath) {
        mutableStateOf(settings.oneDriveBasePath)
    }
    // Single source of truth: the persisted path. The picker result is not written here; the
    // ViewModel only publishes it after the SAF grant + real readability probe succeed, and a
    // rejected folder keeps the previous value visible instead of a "connected" path that is not.
    val localMirrorPath = settings.localStorageMirrorPath
    val oneDriveState = rememberSettingsOneDriveState(
        clientIdState = clientIdInput,
        basePathState = basePathInput,
        localMirrorPath = localMirrorPath,
        busy = busy,
        onSaveOneDriveConfig = onSaveOneDriveConfig,
        onSignInOneDrive = onSignInOneDrive,
        onPasteOneDriveCallback = onPasteOneDriveCallback,
        onUpdateLocalMirrorPath = onUpdateLocalMirrorPath,
        appStrings = appStrings,
        context = context,
        coroutineScope = coroutineScope,
        focusManager = focusManager,
        clientIdFocusRequester = clientIdFocusRequester,
        clientIdBringIntoView = clientIdBringIntoView,
        pasteCallbackFocusRequester = pasteCallbackFocusRequester,
        pasteCallbackBringIntoView = pasteCallbackBringIntoView
    )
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

    val diagnosticsState = rememberSettingsDiagnosticsState(
        context = context,
        appStrings = appStrings,
        clipboard = clipboard,
        coroutineScope = coroutineScope
    )
    var showPrivacyPolicy by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }

    // The first-run guide can open Settings before the Zotero card has ever been composed (the
    // crash banner may sit above it in the LazyColumn). Scroll the card into view first, then
    // focus; if the requester is somehow still unattached, degrade silently instead of crashing.
    // Wait for the crash report: whether that banner exists decides the item indices. Apply the
    // request once and consume it, so a rebuilt screen (language, dark mode, font size) keeps its
    // scroll position instead of jumping to the card and stealing focus again.
    LaunchedEffect(initialFocus, diagnosticsState.lastCrashReport, diagnosticsState.crashReportLoaded) {
        val focusScroll = settingsFocusScroll(
            focus = initialFocus,
            crashReportLoaded = diagnosticsState.crashReportLoaded,
            hasCrashReport = !diagnosticsState.lastCrashReport.isNullOrBlank()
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
                val crashText = diagnosticsState.lastCrashReport
                if (!crashText.isNullOrBlank()) {
                    item(key = "section_crash_diagnostics") {
                        SettingsCrashDiagnosticsBanner(
                            crashText = crashText,
                            state = diagnosticsState,
                            appStrings = appStrings,
                            onCopyFeedback = onCopyFeedback
                        )
                    }
                }

                // =============================================================
                // Section 1: Zotero Personal Library (Read-Only Safe Mode)
                // =============================================================
                item(key = "section_zotero") {
                    SettingsZoteroSection(
                        settings = settings,
                        syncProgress = syncProgress,
                        syncState = syncState,
                        keyValidationState = keyValidationState,
                        busy = busy,
                        firstSection = crashText.isNullOrBlank(),
                        appStrings = appStrings,
                        keyState = zoteroKeyState,
                        zoteroKeyFocus = zoteroKeyFocus,
                        context = context,
                        openExternalUrl = openExternalUrl,
                        onValidateAndSaveZoteroKey = onValidateAndSaveZoteroKey,
                        onSyncIncremental = onSyncIncremental,
                        onRequestRefetchAll = {
                            pendingSettingsConfirmation =
                                SettingsConfirmationAction.REFETCH_ALL
                        }
                    )
                }

                // =============================================================
                // Section 2: OneDrive Personal (Read-Only Files.Read OAuth PKCE)
                // =============================================================
                item(key = "section_onedrive") {
                    SettingsOneDriveSection(
                        settings = settings,
                        oneDriveAccount = oneDriveAccount,
                        appStrings = appStrings,
                        busy = busy,
                        state = oneDriveState,
                        clipboard = clipboard,
                        oneDriveFocusRequester = oneDriveFocusRequester,
                        clientIdFocusRequester = clientIdFocusRequester,
                        clientIdBringIntoView = clientIdBringIntoView,
                        pasteCallbackFocusRequester = pasteCallbackFocusRequester,
                        pasteCallbackBringIntoView = pasteCallbackBringIntoView,
                        onPasteOneDriveCallback = onPasteOneDriveCallback,
                        onCopyFeedback = onCopyFeedback,
                        onUpdateLocalMirrorPath = onUpdateLocalMirrorPath,
                        oneDriveSignInPending = oneDriveSignInPending,
                        oneDriveAuthBrowserLabel = oneDriveAuthBrowserLabel,
                        onCancelOneDriveSignIn = onCancelOneDriveSignIn,
                        onSwitchOneDriveBrowser = onSwitchOneDriveBrowser,
                        onRequestSignOut = {
                            pendingSettingsConfirmation =
                                SettingsConfirmationAction.SIGN_OUT_ONEDRIVE
                        }
                    )
                }

                // =============================================================
                // Section 3.1: Reading preferences & appearance
                // =============================================================
                item(key = "section_reading_appearance") {
                    SettingsReadingAppearanceSection(
                        settings = settings,
                        appLanguageSupported = appLanguageSupported,
                        selectedAppLanguage = selectedAppLanguage,
                        busy = busy,
                        onTogglePdfNightInvert = onTogglePdfNightInvert,
                        onToggleShowAutoTags = onToggleShowAutoTags,
                        onSelectThemeMode = onSelectThemeMode,
                        onOpenLanguageDialog = { showLanguageDialog = true }
                    )
                }

                // =============================================================
                // Section 3.2: Local cache usage & limit
                // =============================================================
                item(key = "section_local_cache") {
                    SettingsLocalCacheSection(
                        settings = settings,
                        cacheStats = cacheStats,
                        busy = busy,
                        onUpdateCacheLimit = onUpdateCacheLimit,
                        onRequestClearCache = { showClearCacheDialog = true }
                    )
                }

                // =============================================================
                // Section 3.3: Security status & maintenance actions
                // =============================================================
                item(key = "section_security_status") {
                    SettingsSecurityStatusSection(
                        settings = settings,
                        syncState = syncState,
                        appStrings = appStrings,
                        busy = busy,
                        diagnosticsState = diagnosticsState,
                        onCopyFeedback = onCopyFeedback,
                        onRequestClearCredentials = { showClearCredentialsDialog = true }
                    )
                }

                // =============================================================
                // Section 3.4: Reader comfort (paper tint, keep screen on, smart fit)
                // =============================================================
                item(key = "section_reader_comfort") {
                    SettingsReaderComfortSection(
                        settings = settings,
                        busy = busy,
                        onSelectPaperTint = onSelectPaperTint,
                        onToggleKeepScreenOn = onToggleKeepScreenOn,
                        onToggleSmartFit = onToggleSmartFit
                    )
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
                    SettingsDownloadSyncSection(
                        settings = settings,
                        busy = busy,
                        context = context,
                        onToggleAutoSync = onToggleAutoSync,
                        onOpenTranslationFormatDialog = { showTranslationFormatDialog = true }
                    )
                }

                // =============================================================
                // Section 4: Privacy policy & unofficial-client disclosure
                // =============================================================
                item(key = "section_privacy") {
                    SettingsPrivacySection(
                        onOpenPrivacyPolicy = { showPrivacyPolicy = true },
                        onOpenLicenses = { showLicenses = true }
                    )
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

    if (showClearCacheDialog) {
        SettingsClearCacheDialog(
            cacheStats = cacheStats,
            busy = busy,
            onDismiss = { showClearCacheDialog = false },
            onConfirm = {
                showClearCacheDialog = false
                onClearAllPdfCache()
            }
        )
    }

    if (showClearCredentialsDialog) {
        SettingsClearCredentialsDialog(
            busy = busy,
            onDismiss = { showClearCredentialsDialog = false },
            onConfirm = {
                showClearCredentialsDialog = false
                onClearAllCredentials()
            }
        )
    }

    if (showTranslationFormatDialog) {
        TranslationFormatDialog(
            current = settings.translationPdfFormatPreference,
            busy = busy,
            onSelect = onSelectTranslationFormatPreference,
            onDismiss = { showTranslationFormatDialog = false }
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
