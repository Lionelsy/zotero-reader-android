package io.github.lionelsy.zoteroreader.ui.settings

import androidx.annotation.StringRes
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Visual tone of the Settings local-folder status banner. */
internal enum class LocalMirrorBannerTone { SUCCESS, WARNING, NEUTRAL }

/** What the Settings local-folder banner shows for a probed [LocalMirrorStatus]. */
internal data class LocalMirrorBannerSpec(
    @StringRes val messageResId: Int,
    val formatArg: String? = null,
    val tone: LocalMirrorBannerTone
)

/**
 * Chooses the banner copy and tone for a mirror status. A revoked grant is a warning with its
 * own permission-failure wording, never the authorized/connected copy.
 */
internal fun localMirrorBanner(status: LocalMirrorStatus): LocalMirrorBannerSpec? = when (status) {
    is LocalMirrorStatus.SafAccessible -> LocalMirrorBannerSpec(
        messageResId = R.string.settings_local_folder_authorized,
        formatArg = status.displayLabel,
        tone = LocalMirrorBannerTone.SUCCESS
    )
    is LocalMirrorStatus.SafPermissionRevoked -> LocalMirrorBannerSpec(
        messageResId = R.string.settings_local_folder_permission_revoked,
        formatArg = status.displayLabel,
        tone = LocalMirrorBannerTone.WARNING
    )
    is LocalMirrorStatus.SafUnavailable -> LocalMirrorBannerSpec(
        messageResId = R.string.settings_local_folder_unavailable,
        formatArg = status.displayLabel,
        tone = LocalMirrorBannerTone.WARNING
    )
    is LocalMirrorStatus.DirectAccessible -> LocalMirrorBannerSpec(
        messageResId = R.string.settings_local_folder_direct_accessible,
        formatArg = status.path,
        tone = LocalMirrorBannerTone.SUCCESS
    )
    is LocalMirrorStatus.DirectUnreadable -> LocalMirrorBannerSpec(
        messageResId = R.string.settings_local_folder_direct_unreadable,
        formatArg = status.path,
        tone = LocalMirrorBannerTone.WARNING
    )
    LocalMirrorStatus.Checking -> LocalMirrorBannerSpec(
        messageResId = R.string.settings_local_folder_checking,
        formatArg = null,
        tone = LocalMirrorBannerTone.NEUTRAL
    )
    LocalMirrorStatus.Disabled -> null
}

/** Title of the collapsible local-folder row in the OneDrive card. */
internal fun localFolderRowTitle(badge: String, strings: AppStrings): String =
    strings.format(R.string.settings_local_folder_row_title, badge)

/** The row starts expanded only when a folder is already configured. */
internal fun localMirrorRowStartsExpanded(localMirrorPath: String): Boolean =
    localMirrorPath.isNotBlank()

/** Status shown before the readability probe has run. */
internal fun localMirrorInitialStatus(localMirrorPath: String): LocalMirrorStatus =
    if (localMirrorPath.isBlank()) {
        LocalMirrorStatus.Disabled
    } else {
        LocalMirrorStatus.Checking
    }

/**
 * Probes the configured local folder on [ioDispatcher]. A blank path is disabled without touching
 * the filesystem; a configured path runs the real readability probe off the main thread.
 */
internal suspend fun loadLocalMirrorStatus(
    localMirrorPath: String,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    probe: suspend (String) -> LocalMirrorStatus
): LocalMirrorStatus = if (localMirrorPath.isBlank()) {
    LocalMirrorStatus.Disabled
} else {
    withContext(ioDispatcher) { probe(localMirrorPath) }
}

/** What the folder-picker result does: apply a picked tree, hint at Settings, or keep the old one. */
internal sealed interface LocalFolderPickerResult {
    data class ApplyPath(val path: String) : LocalFolderPickerResult
    data class SetupHint(@StringRes val messageRes: Int, val focus: SettingsFocus) : LocalFolderPickerResult
    data class Snackbar(@StringRes val messageRes: Int) : LocalFolderPickerResult
}

internal fun resolveLocalFolderPickerResult(
    treeUri: String?,
    hasConfiguredPath: Boolean,
    status: LocalMirrorStatus
): LocalFolderPickerResult = when {
    treeUri != null -> LocalFolderPickerResult.ApplyPath(treeUri)
    !hasConfiguredPath -> LocalFolderPickerResult.SetupHint(
        messageRes = R.string.viewmodel_local_folder_not_selected,
        focus = SettingsFocus.ONEDRIVE
    )
    // Cancelling a re-selection keeps the existing configuration. A revoked/unreadable folder
    // must not be described as a usable local folder.
    status is LocalMirrorStatus.SafPermissionRevoked ||
        status is LocalMirrorStatus.SafUnavailable ||
        status is LocalMirrorStatus.DirectUnreadable -> LocalFolderPickerResult.SetupHint(
        messageRes = R.string.viewmodel_local_folder_unreadable,
        focus = SettingsFocus.ONEDRIVE
    )
    else -> LocalFolderPickerResult.Snackbar(
        messageRes = R.string.viewmodel_local_folder_kept
    )
}
