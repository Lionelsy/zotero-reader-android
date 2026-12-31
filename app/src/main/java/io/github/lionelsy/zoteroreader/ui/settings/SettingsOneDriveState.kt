package io.github.lionelsy.zoteroreader.ui.settings

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class)
@Stable
internal class SettingsOneDriveState internal constructor(
    private val clientIdState: MutableState<String>,
    private val basePathState: MutableState<String>,
    private val localMirrorPathState: State<String>,
    private val busyState: State<Boolean>,
    private val onSaveConfigState: State<(String, String, String) -> Unit>,
    private val onSignInState: State<(String) -> Unit>,
    private val onPasteCallbackState: State<((String) -> Unit)?>,
    private val advancedMirrorExpandedState: MutableState<Boolean>,
    private val pasteCallbackExpandedState: MutableState<Boolean>,
    private val pastedCallbackUrlState: MutableState<String>,
    private val clientIdTouchedState: MutableState<Boolean>,
    private val showClientIdRequiredState: MutableState<Boolean>,
    private val focusManager: FocusManager,
    private val coroutineScope: CoroutineScope,
    private val clientIdFocusRequester: FocusRequester,
    private val clientIdBringIntoView: BringIntoViewRequester,
    private val context: Context,
    private val mirrorStatusState: State<LocalMirrorStatus>,
    val mirrorTreePickerLauncher: ManagedActivityResultLauncher<Uri?, Uri?>
) {
    var clientIdInput: String
        get() = clientIdState.value
        set(value) {
            clientIdState.value = value
        }

    var basePathInput: String
        get() = basePathState.value
        set(value) {
            basePathState.value = value
        }

    var advancedMirrorExpanded: Boolean
        get() = advancedMirrorExpandedState.value
        set(value) {
            advancedMirrorExpandedState.value = value
        }

    var pasteCallbackExpanded: Boolean
        get() = pasteCallbackExpandedState.value
        set(value) {
            pasteCallbackExpandedState.value = value
        }

    var pastedCallbackUrl: String
        get() = pastedCallbackUrlState.value
        set(value) {
            pastedCallbackUrlState.value = value
        }

    var clientIdTouched: Boolean
        get() = clientIdTouchedState.value
        set(value) {
            clientIdTouchedState.value = value
        }

    var showClientIdRequired: Boolean
        get() = showClientIdRequiredState.value
        set(value) {
            showClientIdRequiredState.value = value
        }

    val localMirrorPath: String
        get() = localMirrorPathState.value

    val mirrorStatus: LocalMirrorStatus
        get() = mirrorStatusState.value

    fun onClientIdChanged(value: String) {
        clientIdInput = value
        clientIdTouched = false
        if (value.isNotBlank()) showClientIdRequired = false
    }

    fun toggleAdvancedMirrorExpanded() {
        advancedMirrorExpanded = !advancedMirrorExpanded
    }

    fun togglePasteCallbackExpanded() {
        pasteCallbackExpanded = !pasteCallbackExpanded
    }

    fun requestClientIdFocus() {
        coroutineScope.launch { runCatching { clientIdBringIntoView.bringIntoView() } }
        runCatching { clientIdFocusRequester.requestFocus() }
    }

    // Saving paths does not need a Client ID; signing in does. Both trim paste whitespace and
    // surface a fixable message instead of sending an invalid value to Microsoft.
    fun saveOneDriveConfig(requireClientId: Boolean) {
        when (val submission = resolveOneDriveSaveSubmission(
            clientIdInput = clientIdInput,
            basePathInput = basePathInput,
            localMirrorPath = localMirrorPathState.value,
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
                onSaveConfigState.value(
                    submission.clientId,
                    submission.basePath,
                    submission.localMirrorPath
                )
            }
        }
    }

    fun submitOneDriveSignIn() {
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
            onSaveConfigState.value(trimmedId, basePathInput.trim(), localMirrorPathState.value)
            onSignInState.value(trimmedId)
        }
    }

    fun submitPastedCallback(errorText: String?) {
        val raw = pastedCallbackUrl.trim()
        val handler = onPasteCallbackState.value
        if (raw.isNotEmpty() && errorText == null && handler != null && !busyState.value) {
            handler(raw)
            // The pasted redirect contains a one-time OAuth code; don't leave it on the clipboard.
            clearClipboardIfMatches(context, raw)
            pastedCallbackUrl = ""
            focusManager.clearFocus()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun rememberSettingsOneDriveState(
    clientIdState: MutableState<String>,
    basePathState: MutableState<String>,
    localMirrorPath: String,
    busy: Boolean,
    onSaveOneDriveConfig: (String, String, String) -> Unit,
    onSignInOneDrive: (String) -> Unit,
    onPasteOneDriveCallback: ((String) -> Unit)?,
    onUpdateLocalMirrorPath: (String) -> Unit,
    appStrings: AppStrings,
    context: Context,
    coroutineScope: CoroutineScope,
    focusManager: FocusManager,
    clientIdFocusRequester: FocusRequester,
    clientIdBringIntoView: BringIntoViewRequester,
    pasteCallbackFocusRequester: FocusRequester,
    pasteCallbackBringIntoView: BringIntoViewRequester
): SettingsOneDriveState {
    val localMirrorPathState = rememberUpdatedState(localMirrorPath)
    val busyState = rememberUpdatedState(busy)
    val onSaveConfigState = rememberUpdatedState(onSaveOneDriveConfig)
    val onSignInState = rememberUpdatedState(onSignInOneDrive)
    val onPasteCallbackState = rememberUpdatedState(onPasteOneDriveCallback)
    val latestOnUpdateLocalMirrorPath = rememberUpdatedState(onUpdateLocalMirrorPath)
    val advancedMirrorExpandedState = remember {
        mutableStateOf(localMirrorRowStartsExpanded(localMirrorPath))
    }
    val pasteCallbackExpandedState = remember { mutableStateOf(false) }
    val pastedCallbackUrlState = remember { mutableStateOf("") }
    val clientIdTouchedState = remember { mutableStateOf(false) }
    val showClientIdRequiredState = remember { mutableStateOf(false) }

    // Expanding the paste-callback fallback should put the caret in the field and scroll it above
    // the IME; otherwise the keyboard covers the field on short screens.
    LaunchedEffect(pasteCallbackExpandedState.value) {
        if (pasteCallbackExpandedState.value) {
            withFrameNanos { }
            withFrameNanos { }
            runCatching { pasteCallbackBringIntoView.bringIntoView() }
            runCatching { pasteCallbackFocusRequester.requestFocus() }
        }
    }

    // Android 10+ Scoped Storage compliant read-only folder picker (SAF).
    val mirrorTreePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            // The ViewModel takes the persistable grant, probes the folder on IO, and only then
            // persists; a rejection surfaces a recoverable snackbar and keeps the old value.
            latestOnUpdateLocalMirrorPath.value(treeUri.toString())
        }
    }

    // Real readability probe, never during composition: `checkLocalMirrorStatus` reads
    // ContentResolver grants and the filesystem, so it runs on IO and the screen renders the
    // resulting state (including "checking" and "revoked").
    // The producer below does assign `value`; lint's ProduceStateDoesNotAssignValue cannot resolve
    // the implicit ProduceStateScope receiver of that assignment (K2 UAST limitation) and reports
    // a false positive, so the check is suppressed for this one call instead of restructuring
    // working code.
    @Suppress("ProduceStateDoesNotAssignValue")
    val mirrorStatusState = produceState<LocalMirrorStatus>(
        initialValue = localMirrorInitialStatus(localMirrorPath),
        localMirrorPath
    ) {
        val path = localMirrorPath
        value = loadLocalMirrorStatus(
            localMirrorPath = path,
            ioDispatcher = Dispatchers.IO,
            probe = { resolvedPath ->
                OneDriveFileManager.checkLocalMirrorStatus(context, resolvedPath, appStrings)
            }
        )
    }

    return remember(clientIdState, basePathState, mirrorStatusState) {
        SettingsOneDriveState(
            clientIdState = clientIdState,
            basePathState = basePathState,
            localMirrorPathState = localMirrorPathState,
            busyState = busyState,
            onSaveConfigState = onSaveConfigState,
            onSignInState = onSignInState,
            onPasteCallbackState = onPasteCallbackState,
            advancedMirrorExpandedState = advancedMirrorExpandedState,
            pasteCallbackExpandedState = pasteCallbackExpandedState,
            pastedCallbackUrlState = pastedCallbackUrlState,
            clientIdTouchedState = clientIdTouchedState,
            showClientIdRequiredState = showClientIdRequiredState,
            focusManager = focusManager,
            coroutineScope = coroutineScope,
            clientIdFocusRequester = clientIdFocusRequester,
            clientIdBringIntoView = clientIdBringIntoView,
            context = context,
            mirrorStatusState = mirrorStatusState,
            mirrorTreePickerLauncher = mirrorTreePickerLauncher
        )
    }
}
