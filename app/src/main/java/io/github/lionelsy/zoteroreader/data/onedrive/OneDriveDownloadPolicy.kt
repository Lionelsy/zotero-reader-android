package io.github.lionelsy.zoteroreader.data.onedrive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest

private const val TAG = "OneDriveFileManager"
private val MD5_HEX_REGEX = Regex("^[0-9a-fA-F]{32}$")

/**
 * Resolves the wait for one Graph 429/503 answer.
 *
 * Returns the server's `Retry-After` in milliseconds (default
 * [OneDriveFileManager.DEFAULT_THROTTLE_WAIT_SECONDS] when the header is absent/unparseable, floored at 1s), or
 * **null when the server asks for more than [maxWaitSeconds]**. Null means "do not retry":
 * waiting less than the server asked would re-send too early, which only prolongs the
 * throttle, so the caller surfaces the throttled failure instead.
 */
internal fun computeThrottleWaitMillis(
    retryAfterSeconds: Long?,
    maxWaitSeconds: Long
): Long? {
    val requestedSeconds = (retryAfterSeconds ?: OneDriveFileManager.DEFAULT_THROTTLE_WAIT_SECONDS)
        .coerceAtLeast(1L)
    if (requestedSeconds > maxWaitSeconds.coerceAtLeast(1L)) return null
    // Saturate instead of wrapping negative on an absurd Retry-After header.
    return requestedSeconds.coerceAtMost(Long.MAX_VALUE / 1000L) * 1000L
}

/**
 * Classifies a download failure into a bounded replay delay, or null when the failure is
 * terminal and must surface to the user unchanged.
 *
 * - Graph throttle (429/503): the full `Retry-After` (default 5s, floored at 1s) as long as
 *   it fits within [maxThrottleWaitSeconds]; a longer server wait is terminal, never a
 *   shortened early re-send.
 * - Other explicit HTTP statuses, auth/expired-URL errors, path errors and not-found: terminal.
 * - Plain transport [IOException] (timeout, reset, truncated body): fixed 1s.
 * - Anything else (including [DownloadCancelledException], a [CancellationException]): terminal.
 */
internal fun classifyTransientDownloadRetryDelay(
    t: Throwable,
    maxThrottleWaitSeconds: Long = OneDriveFileManager.DEFAULT_MAX_THROTTLE_WAIT_SECONDS
): Long? = when {
    t is GraphDownloadHttpException &&
        t.httpCode in OneDriveGraphClient.THROTTLE_HTTP_CODES ->
        computeThrottleWaitMillis(t.retryAfterSeconds, maxThrottleWaitSeconds)
    t is GraphDownloadHttpException -> null
    t is GraphThrottleCooldownException -> null
    t is PreSignedUrlExpiredException ||
        t is GraphUnauthorizedException ||
        t is OneDriveAuthException ||
        t is SafeDownloadException ||
        t is FileNotFoundException -> null
    isStorageFullFailure(t) -> null
    t is IOException -> OneDriveFileManager.DEFAULT_TRANSIENT_RETRY_DELAY_MS
    else -> null
}

internal fun isValidMd5HexValue(value: String?): Boolean =
    !value.isNullOrBlank() && MD5_HEX_REGEX.matches(value.trim())

internal fun firstValidMd5Hex(vararg candidates: String?): String? =
    candidates.firstNotNullOfOrNull { value ->
        value?.trim()?.takeIf { isValidMd5HexValue(it) }
    }

/**
 * The only definition of "this file is really offline-usable": a regular file that exists,
 * is readable and is not zero-length. Every `DownloadState.Cached` publication and every
 * "已离线" badge is derived from this check (on an IO dispatcher, never during composition).
 */
internal fun isReadableCachedFile(file: File?): Boolean {
    if (file == null) return false
    return runCatching {
        file.exists() && file.isFile && file.canRead() && file.length() > 0L
    }.getOrDefault(false)
}

/**
 * Contract §6.2 cache-name check: the cached basename must have R1/R2/R3/R4 name evidence
 * against the sanitized expected local name. This deliberately keeps the legacy R4
 * (stem-containment) relation: an already downloaded `Paper_v2.pdf` from an older build stays
 * usable offline even though new automatic selection refuses similar-only names.
 * `<KEY>.pdf` fallback names never count as evidence for a named attachment. Callers must
 * return no cached file at all when `attachment.filename` is blank (no name basis).
 */
internal fun isCacheNameCompatibleValue(
    expectedLocalName: String,
    cachedName: String,
    safeKey: String
): Boolean {
    if (isKeyFallbackName(cachedName, safeKey)) return false
    return AttachmentNameMatcher.rankForCache(expectedLocalName, cachedName) != NameMatchRank.NONE
}

internal fun computeMd5Hex(file: File): String {
    val digest = MessageDigest.getInstance("MD5")
    val buffer = ByteArray(16 * 1024)
    FileInputStream(file).use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            if (read > 0) digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
}

internal fun checkLocalMirrorStatusProbe(
    context: Context,
    mirrorPath: String,
    strings: AppStrings
): LocalMirrorStatus {
    val trimmed = mirrorPath.trim()
    if (trimmed.isEmpty()) return classifyLocalMirrorStatus(trimmed)

    if (trimmed.startsWith("content://", ignoreCase = true)) {
        val uri = runCatching { Uri.parse(trimmed) }.getOrNull()
            ?: return classifyLocalMirrorStatus(trimmed, safUriParseOk = false)
        val displayLabel = formatSafTreeLabelText(uri, strings)
        val hasPermission = runCatching {
            context.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission
            }
        }.getOrDefault(false)
        // A persisted grant is not proof the tree is still usable: the provider may have
        // been removed/disabled, the volume unmounted, or the folder deleted. Query the
        // tree root document (on the caller's IO dispatcher) before claiming access.
        val reachable = if (!hasPermission) {
            false
        } else {
            runCatching {
                val rootDocId = DocumentsContract.getTreeDocumentId(uri)
                val rootUri = DocumentsContract.buildDocumentUriUsingTree(uri, rootDocId)
                context.contentResolver.query(
                    rootUri,
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_MIME_TYPE
                    ),
                    null,
                    null,
                    null
                )?.use { cursor -> cursor.moveToFirst() } ?: false
            }.getOrDefault(false)
        }
        val status = classifyLocalMirrorStatus(
            mirrorPath = trimmed,
            safUriParseOk = true,
            safDisplayLabel = displayLabel,
            hasPersistedReadGrant = hasPermission,
            treeRootQueryable = reachable
        )
        if (status is LocalMirrorStatus.SafUnavailable) {
            Log.w(TAG, "SAF local mirror grant exists but the tree root is not queryable")
        }
        return status
    }

    val dir = File(trimmed)
    return classifyLocalMirrorStatus(
        mirrorPath = trimmed,
        directExists = dir.exists(),
        directIsDirectory = dir.isDirectory,
        directCanRead = dir.canRead()
    )
}

internal fun formatSafTreeLabelText(uri: Uri, strings: AppStrings): String {
    val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
        ?: uri.lastPathSegment
        ?: uri.toString()
    return if (docId.startsWith("primary:", ignoreCase = true)) {
        strings.format(R.string.data_onedrive_file_internal_storage_path, docId.substringAfter(':'))
    } else {
        docId
    }
}
