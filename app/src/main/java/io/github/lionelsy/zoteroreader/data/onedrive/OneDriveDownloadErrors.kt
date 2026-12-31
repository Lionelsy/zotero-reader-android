package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.SafeUserMessageException
import io.github.lionelsy.zoteroreader.util.SecretRedactor
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * `stem(s)` from the contract: the name without its last suffix, or the whole name.
 * Ranking itself lives in [AttachmentNameMatcher] so cache/SAF/Graph share one implementation.
 */
private fun attachmentStem(name: String): String {
    val lastDot = name.lastIndexOf('.')
    if (lastDot <= 0 || lastDot == name.lastIndex) return name
    return name.substring(0, lastDot)
}

/**
 * `<KEY>.pdf` is only a storage fallback for attachments without a filename; it is never name
 * evidence for a named attachment (contract §6.2, "key 回退名不是名称依据").
 */
internal fun isKeyFallbackName(candidateName: String, safeKey: String): Boolean {
    if (safeKey.isBlank()) return false
    return attachmentStem(candidateName).equals(safeKey, ignoreCase = true)
}

/**
 * Sanitized download failure exception whose [message] is strictly allowlisted static text
 * (never retaining raw pre-signed URLs, SAS tokens, or third-party exception causes).
 *
 * [requiresOneDriveSignIn] is the one fact the message used to be searched for: Graph refused the
 * request although the token had just been refreshed (HTTP 401), which only a new sign-in on the
 * Settings card fixes. [requiresOneDrivePathSettings] carries the other: the failure tells the
 * user to correct the OneDrive base path in Settings. They travel as types so neither language's
 * wording has to be matched.
 */
class SafeDownloadException(
    message: String,
    val requiresOneDriveSignIn: Boolean = false,
    val requiresOneDrivePathSettings: Boolean = false
) : IOException(message), SafeUserMessageException

/**
 * The failure a caller receives for [t] when [t] itself must not travel: allowlisted text only
 * ([message]), plus whether the Microsoft sign-in or the OneDrive base path in Settings was the
 * reason, copied over from the type of [t] and never read from its text.
 */
internal fun safeDownloadException(t: Throwable, message: String): SafeDownloadException =
    SafeDownloadException(
        message,
        requiresOneDriveSignIn = t is GraphUnauthorizedException,
        requiresOneDrivePathSettings = t is InvalidOneDrivePathException &&
            t.reason.isOneDriveBasePathProblem
    )

/**
 * Not-found / name-mismatch outcome whose [message] is already user-safe (contract §5.3).
 *
 * Extends [FileNotFoundException] so the retry classifier keeps treating it as terminal, while
 * [SafeUserMessageException] lets [SecretRedactor.userFacing] preserve the reason-specific text
 * (including the actual WRONG_NAME_ONLY candidate names) in snackbars.
 */
class SafeAttachmentNotFoundException(
    message: String
) : FileNotFoundException(message), SafeUserMessageException

/** A Graph 429/503 answer: the wait is the server's Retry-After, not a generic transport replay. */
internal fun isThrottleFailure(t: Throwable): Boolean =
    t is GraphDownloadHttpException && t.httpCode in OneDriveGraphClient.THROTTLE_HTTP_CODES

/**
 * True when [t] (or any wrapped cause) reports a full disk or exceeded quota. Android wraps the
 * kernel error in an `IOException` (`write failed: ENOSPC (No space left on device)`), so the
 * check walks the cause chain instead of looking only at the outer exception class.
 */
internal fun isStorageFullFailure(t: Throwable): Boolean {
    val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = t
    var depth = 0
    while (current != null && depth < MAX_CAUSE_CHAIN_DEPTH) {
        val cause: Throwable = current
        if (!seen.add(cause)) break
        val message = cause.message
        if (message != null) {
            val lower = message.lowercase(java.util.Locale.ROOT)
            if (lower.contains("enospc") ||
                lower.contains("no space left on device") ||
                lower.contains("edquot") ||
                lower.contains("disk quota exceeded")
            ) {
                return true
            }
        }
        current = cause.cause
        depth++
    }
    return false
}

private const val MAX_CAUSE_CHAIN_DEPTH = 8

internal fun safeDownloadFailureMessage(t: Throwable, strings: AppStrings): String {
    if (isStorageFullFailure(t)) {
        return strings[R.string.data_onedrive_file_storage_insufficient]
    }
    return when (t) {
        is LocalMirrorPermissionRevokedException ->
            strings.format(R.string.data_onedrive_file_local_folder_permission_revoked, t.displayLabel)
        is LocalMirrorUnavailableException ->
            strings.format(R.string.data_onedrive_file_local_folder_not_readable, t.path)
        is LocalMirrorAttachmentMissingException ->
            strings[R.string.data_onedrive_file_local_folder_attachment_missing]
        is LocalMirrorCopyMismatchException ->
            strings[R.string.data_onedrive_file_local_folder_copy_mismatch]
        is LocalMirrorMatchException ->
            OneDriveGraphClient.matchFailureMessage(
                reason = t.reason,
                isPdf = t.isPdf,
                candidateNames = t.candidateNames,
                strings = strings
            )
        is OneDriveAuthException ->
            SecretRedactor.userFacing(t, strings[R.string.data_onedrive_file_auth_failed_sign_in_again])
        is SafeDownloadException ->
            SecretRedactor.userFacing(t, strings[R.string.data_onedrive_file_download_failed_retry])
        is SafeAttachmentNotFoundException ->
            t.message?.takeIf { it.isNotBlank() } ?: strings[R.string.data_onedrive_file_attachment_not_found]
        is PreSignedUrlExpiredException -> strings[R.string.data_onedrive_file_download_link_expired]
        is GraphUnauthorizedException -> strings[R.string.data_onedrive_file_auth_failed_sign_in_again_unauthorized]
        is GraphThrottleCooldownException -> strings[R.string.data_onedrive_file_download_throttled]
        is GraphDownloadHttpException -> if (t.httpCode in OneDriveGraphClient.THROTTLE_HTTP_CODES) {
            strings[R.string.data_onedrive_file_download_throttled]
        } else {
            strings[R.string.data_onedrive_file_download_failed_retry_http]
        }
        is FileNotFoundException -> strings[R.string.data_onedrive_file_attachment_not_found_file]
        is UnknownHostException,
        is SocketTimeoutException,
        is SSLException,
        is ConnectException -> strings[R.string.data_onedrive_file_network_failed]
        is InvalidOneDrivePathException -> t.userMessage(strings)
        is IllegalArgumentException -> strings[R.string.data_onedrive_file_invalid_attachment_path]
        else -> strings[R.string.data_onedrive_file_download_failed_retry_unknown]
    }
}
