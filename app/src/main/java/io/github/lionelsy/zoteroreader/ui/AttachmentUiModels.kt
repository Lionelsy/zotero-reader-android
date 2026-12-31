package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.onedrive.GraphUnauthorizedException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorAttachmentMissingException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorCopyMismatchException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorPermissionRevokedException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUnavailableException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.SafeDownloadException
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.util.SecretRedactor

/**
 * Pure, so it is unit-tested: whether the only remedy for an attachment failure is on the
 * Settings → OneDrive card, which is what puts "去设置" on the snackbar.
 *
 * Decided by the type of the failure and its typed state, never by its wording. The user-facing
 * text used to be searched for three keywords, which made the action depend on how a message is
 * spelled in each language.
 *
 *  - [OneDriveAuthException]: the sign-in has to be done again ([OneDriveAuthException.requiresReauth]),
 *    or OneDrive is not configured at all. A network or server failure while a token is refreshed
 *    has neither, and Settings cannot fix it.
 *  - [SafeDownloadException]: a download failure reduced to allowlisted text. A Graph 401 that
 *    survived a token refresh, or a failure that tells the user to correct the OneDrive base path,
 *    is a case only Settings can fix; the flags say so.
 *  - [GraphUnauthorizedException]: that same refusal before it was sanitized.
 *
 * A local-folder failure is not decided here: it always routes to the folder picker instead.
 */
internal fun attachmentFailureNeedsOneDriveSettings(error: Throwable?): Boolean = when (error) {
    is OneDriveAuthException -> error.requiresReauth || error.oauthError == "not_configured"
    is SafeDownloadException -> error.requiresOneDriveSignIn || error.requiresOneDrivePathSettings
    is GraphUnauthorizedException -> true
    else -> false
}

/**
 * Whether [error] says the configured local folder is the problem. Such a failure always routes
 * to the folder picker ("重新选择文件夹"), never to the OneDrive settings card, whatever its text
 * says. [LocalMirrorCopyMismatchException] belongs here too: the folder holds the attachment but
 * contradicts Zotero's checksum, and only the user can replace that copy.
 *
 * The reader's primary open handles that one type before this decision, to offer "仍打开" /
 * "改从 OneDrive 重新下载". External open and in-reader switch never let it reach this decision:
 * their resolver ignores an unverified mirror copy and falls back to the verified cache or
 * Graph, so this branch is left to the folder-only path, which has no fallback.
 */
internal fun attachmentFailureIsLocalFolderProblem(error: Throwable?): Boolean = when (error) {
    is LocalMirrorPermissionRevokedException,
    is LocalMirrorUnavailableException,
    is LocalMirrorAttachmentMissingException,
    is LocalMirrorCopyMismatchException -> true
    else -> false
}

/** Which actionable snackbar [showAttachmentFailure] shows, decided only by the failure type. */
internal enum class AttachmentFailureActionType { NONE, RESELECT_FOLDER, OPEN_SETTINGS }

internal data class AttachmentFailureSnackbar(
    val message: String,
    val action: AttachmentFailureActionType,
    val actionLabelRes: Int? = null
)

internal fun formatAttachmentErrorMessage(error: Throwable, strings: AppStrings): String =
    SecretRedactor.userFacing(
        t = error,
        fallback = strings[R.string.viewmodel_attachment_load_failed]
    )

/**
 * The full snackbar description for an attachment failure: SecretRedactor-sanitized message plus
 * the action chosen by type. A local-folder problem always offers the folder picker, ahead of the
 * OneDrive settings card, whatever the wording says.
 */
internal fun attachmentFailureSnackbar(
    prefix: String?,
    error: Throwable,
    strings: AppStrings
): AttachmentFailureSnackbar = attachmentFailureSnackbar(
    prefix = prefix,
    detail = formatAttachmentErrorMessage(error, strings),
    error = error,
    strings = strings
)

internal fun attachmentFailureSnackbar(
    prefix: String?,
    detail: String,
    error: Throwable,
    strings: AppStrings
): AttachmentFailureSnackbar {
    val message = if (prefix.isNullOrBlank()) {
        detail
    } else {
        strings.format(R.string.viewmodel_attachment_failure_with_prefix, prefix, detail)
    }
    return when {
        attachmentFailureIsLocalFolderProblem(error) -> AttachmentFailureSnackbar(
            message = message,
            action = AttachmentFailureActionType.RESELECT_FOLDER,
            actionLabelRes = R.string.viewmodel_action_reselect_folder_attachment
        )
        attachmentFailureNeedsOneDriveSettings(error) -> AttachmentFailureSnackbar(
            message = message,
            action = AttachmentFailureActionType.OPEN_SETTINGS,
            actionLabelRes = R.string.viewmodel_action_open_settings_attachment
        )
        else -> AttachmentFailureSnackbar(
            message = message,
            action = AttachmentFailureActionType.NONE
        )
    }
}

/**
 * Whether the active PDF sources are folder-only: no OneDrive source is configured and the
 * probed local folder is accessible. Shared by the reader open and the collection prefetch.
 */
internal fun prefetchLocalOnly(hasOneDriveSource: Boolean, hasLocalFolderSource: Boolean): Boolean =
    !hasOneDriveSource && hasLocalFolderSource

/** One action the copy-mismatch dialog can offer. */
internal enum class LocalCopyMismatchAction {
    OPEN_ANYWAY,

    /** Only offered when OneDrive is configured; it bypasses the local folder. */
    REDOWNLOAD_FROM_ONEDRIVE,
    CANCEL
}

/**
 * The buttons of the copy-mismatch dialog. "仍打开" and "取消" always exist; "改从 OneDrive
 * 重新下载" only makes sense when that source is configured, so a folder-only setup never sees
 * a button that cannot work.
 */
internal fun localCopyMismatchActions(hasOneDriveSource: Boolean): List<LocalCopyMismatchAction> =
    if (hasOneDriveSource) {
        listOf(
            LocalCopyMismatchAction.OPEN_ANYWAY,
            LocalCopyMismatchAction.REDOWNLOAD_FROM_ONEDRIVE,
            LocalCopyMismatchAction.CANCEL
        )
    } else {
        listOf(LocalCopyMismatchAction.OPEN_ANYWAY, LocalCopyMismatchAction.CANCEL)
    }

/**
 * A reader open that failed because the local folder holds a copy contradicting Zotero's
 * checksum, waiting for the user's decision. It carries everything the retry needs, so "仍打开"
 * can publish the same reader session an ordinary open would have.
 */
data class LocalCopyMismatchPrompt(
    val attachment: AttachmentEntity,
    val item: ItemEntity,
    val allPdfAttachments: List<AttachmentEntity>,
    val initialPageOverride: Int?,
    /** Captured when the failure is reported: decides whether "改从 OneDrive 重新下载" is shown. */
    val hasOneDriveSource: Boolean
)

data class PdfSwitchProgress(
    val targetAttachment: AttachmentEntity,
    val targetPageIndex: Int,
    /**
     * True when a readable local folder is configured, so the switch may be served by the mirror
     * or the app cache. The overlay must not describe that as a OneDrive download.
     */
    val fromLocalFolder: Boolean = false
)

data class OpenPdfReaderState(
    val session: PdfDocumentSession,
    /**
     * CursorWindow-safe note summaries (`key` / `title` / `dateModified` plus a bounded
     * preview), never full `htmlContent` / `plainText`. The PDF split pane reads a single body
     * on demand via [MainViewModel.loadNoteSafely] when the user expands that note.
     */
    val noteSummaries: List<NoteSummaryRow>,
    val annotations: List<AnnotationEntity>,
    val switchingProgress: PdfSwitchProgress? = null,
    /**
     * The user's stored manual original <-> translation pair for the session's item. Null means
     * automatic detection, so a reader opened before this feature (or after "清除双语配对")
     * behaves exactly as it always did.
     */
    val bilingualPair: BilingualPairEntity? = null
)

data class CollectionPrefetchState(
    val collectionKey: String,
    val collectionName: String,
    val completed: Int,
    val total: Int
)
