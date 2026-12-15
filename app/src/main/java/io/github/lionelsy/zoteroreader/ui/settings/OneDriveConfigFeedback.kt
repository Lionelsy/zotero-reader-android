package io.github.lionelsy.zoteroreader.ui.settings

import androidx.annotation.StringRes
import io.github.lionelsy.zoteroreader.R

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
