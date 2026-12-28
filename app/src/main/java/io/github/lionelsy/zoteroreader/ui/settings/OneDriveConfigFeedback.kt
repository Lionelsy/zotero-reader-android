package io.github.lionelsy.zoteroreader.ui.settings

import androidx.annotation.StringRes
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveClientIdUpdate
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun oneDriveConfigSavedMessage(clientIdBlank: Boolean): Int =
    if (clientIdBlank) R.string.settings_onedrive_path_saved_needs_client_id else R.string.settings_onedrive_config_saved

/**
 * What saving the OneDrive form does: a changed folder goes through the validated local-mirror
 * path first, and the save always emits its own single configuration line afterwards.
 */
internal data class OneDriveConfigSavePlan(
    val folderHandOff: String?,
    @StringRes val ownFeedbackRes: Int
)

internal fun planOneDriveConfigSave(
    clientId: String,
    localMirrorPath: String,
    previousPath: String
): OneDriveConfigSavePlan {
    val trimmedMirror = localMirrorPath.trim()
    return OneDriveConfigSavePlan(
        folderHandOff = trimmedMirror.takeIf { it != previousPath },
        ownFeedbackRes = oneDriveConfigSavedMessage(clientId.isBlank())
    )
}

/** Result of resolving the OneDrive config form's save button before touching the UI state. */
internal sealed interface OneDriveSaveSubmission {
    data object ClientIdRequired : OneDriveSaveSubmission
    data object ClientIdInvalid : OneDriveSaveSubmission
    data class Save(
        val clientId: String,
        val basePath: String,
        val localMirrorPath: String
    ) : OneDriveSaveSubmission
}

/**
 * Trims and validates the save form exactly as the Settings save button does: a blank client id
 * is only an error when sign-in will follow, otherwise the path can be saved alone.
 */
internal fun resolveOneDriveSaveSubmission(
    clientIdInput: String,
    basePathInput: String,
    localMirrorPath: String,
    requireClientId: Boolean
): OneDriveSaveSubmission {
    val trimmedId = clientIdInput.trim()
    return when {
        trimmedId.isEmpty() && requireClientId -> OneDriveSaveSubmission.ClientIdRequired
        trimmedId.isNotEmpty() && !AZURE_CLIENT_ID_PATTERN.matches(trimmedId) ->
            OneDriveSaveSubmission.ClientIdInvalid
        else -> OneDriveSaveSubmission.Save(
            clientId = trimmedId,
            basePath = basePathInput.trim(),
            localMirrorPath = localMirrorPath
        )
    }
}

private val oneDriveConfigSaveMutex = Mutex()

internal sealed interface OneDriveConfigSaveResult {
    data class Saved(val plan: OneDriveConfigSavePlan) : OneDriveConfigSaveResult
    data class Failed(val outcome: OneDriveClientIdUpdate) : OneDriveConfigSaveResult
}

internal suspend fun applyOneDriveConfigSave(
    auth: OneDriveAuthService, prefs: AppPreferences, clientId: String,
    basePath: String, localMirrorPath: String
): OneDriveConfigSaveResult = oneDriveConfigSaveMutex.withLock {
    val outcome = try {
        auth.applyConfiguredClientId(clientId)
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        SafeCrashRecorder.recordNonFatal("onedrive_config_save", t)
        return@withLock OneDriveConfigSaveResult.Failed(OneDriveClientIdUpdate.FAILED_SESSION_CLEAR)
    }
    when (outcome) {
        OneDriveClientIdUpdate.UNCHANGED, OneDriveClientIdUpdate.SAVED_NO_SESSION,
        OneDriveClientIdUpdate.SAVED_SESSION_KEPT, OneDriveClientIdUpdate.SAVED_SESSION_ENDED,
        OneDriveClientIdUpdate.SAVED_SIGN_IN_REQUIRED -> {
            prefs.oneDriveBasePath = basePath
            OneDriveConfigSaveResult.Saved(
                planOneDriveConfigSave(clientId, localMirrorPath, prefs.localStorageMirrorPath)
            )
        }
        OneDriveClientIdUpdate.FAILED_SESSION_CLEAR, OneDriveClientIdUpdate.NOT_SUPPORTED ->
            OneDriveConfigSaveResult.Failed(outcome)
    }
}
