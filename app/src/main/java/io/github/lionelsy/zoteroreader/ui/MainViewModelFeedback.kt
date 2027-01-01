package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * User-facing feedback of the ViewModel: attachment failure and OneDrive-readiness snackbars, the
 * read-timestamp write outside the explicit toggle/open, and the actionable snackbar overload.
 * Every dependency is a value, flow or lambda resolved by the ViewModel; the constructor touches
 * no preference, database or string resource.
 */
internal class MainViewModelFeedback(
    private val strings: () -> AppStrings,
    private val snackbarQueue: SnackbarQueue,
    private val settings: StateFlow<AppSettingsSnapshot>,
    private val isClearingAllData: StateFlow<Boolean>,
    private val libraryDao: () -> LibraryDao,
    private val openSettingsFor: (SettingsFocus) -> Unit,
    private val emitSnackbar: (String) -> Unit
) {
    /** Enqueues a snackbar that carries an action button; the caller supplies its label and block. */
    fun emitActionable(message: String, actionLabel: String, action: () -> Unit) {
        snackbarQueue.enqueue(
            UiSnackbar(message = message, actionLabel = actionLabel, action = action)
        )
    }

    /**
     * Single write path for `items.lastReadAt` outside the explicit read toggle/open. Runs on IO
     * and is skipped while a clear-all wipe owns the database.
     */
    suspend fun persistItemLastReadAt(itemKey: String, timestamp: Long) {
        if (isClearingAllData.value) return
        withContext(Dispatchers.IO) {
            if (isClearingAllData.value) return@withContext
            libraryDao().markItemRead(itemKey, isRead = true, lastReadAt = timestamp)
        }
    }

    fun formatAttachmentError(error: Throwable): String =
        formatAttachmentErrorMessage(error, strings())

    /**
     * Guidance when a PDF source is not usable yet. Wording follows the shared UI vocabulary
     * ("PDF 来源"), and tells the user whether they still have to fill in the Client ID.
     */
    fun showOneDriveNotReady() {
        val hasClientId = !settings.value.oneDriveClientId.isNullOrBlank()
        // Every attachment entry point (including annotation "定位") used to emit a message that
        // told the user to go to Settings but offered no action. Keep the guidance actionable.
        emitActionable(
            message = MainViewModel.oneDriveNotReadyMessage(hasClientId, strings()),
            actionLabel = strings()[R.string.viewmodel_action_open_settings_onedrive],
            action = { openSettingsFor(SettingsFocus.ONEDRIVE) }
        )
    }

    /**
     * Central attachment failure reporting so every entry point gets the same
     * SecretRedactor-sanitized message (OneDriveAuthException keeps its "去「设置」" guidance).
     *
     * Whether the snackbar offers "去设置" is [attachmentFailureNeedsOneDriveSettings]: the type of
     * the failure decides, in either language. A local-folder failure offers the folder picker
     * instead, whatever its text says.
     */
    fun showAttachmentFailure(prefix: String?, error: Throwable) {
        val snackbar = attachmentFailureSnackbar(
            prefix = prefix,
            detail = formatAttachmentError(error),
            error = error,
            strings = strings()
        )
        when (snackbar.action) {
            // A local-folder problem offers the folder picker, never a generic OneDrive path.
            AttachmentFailureActionType.RESELECT_FOLDER,
            AttachmentFailureActionType.OPEN_SETTINGS -> {
                val labelRes = checkNotNull(snackbar.actionLabelRes) {
                    "Attachment failure action ${snackbar.action} must carry a label"
                }
                emitActionable(
                    message = snackbar.message,
                    actionLabel = strings()[labelRes],
                    action = { openSettingsFor(SettingsFocus.ONEDRIVE) }
                )
            }
            AttachmentFailureActionType.NONE -> emitSnackbar(snackbar.message)
        }
    }
}
