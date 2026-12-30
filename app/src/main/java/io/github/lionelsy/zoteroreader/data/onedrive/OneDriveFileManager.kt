package io.github.lionelsy.zoteroreader.data.onedrive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheNotice
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalFileSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceFailure
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import io.github.lionelsy.zoteroreader.domain.OAuthConstants
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearIncompleteException
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import io.github.lionelsy.zoteroreader.domain.isValidNoteImageAttachmentKey
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.SafeUserMessageException
import io.github.lionelsy.zoteroreader.util.SecretRedactor
import io.github.lionelsy.zoteroreader.util.perfTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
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
private fun isKeyFallbackName(candidateName: String, safeKey: String): Boolean {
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

sealed interface LocalMirrorStatus {
    data object Disabled : LocalMirrorStatus

    /** A persisted path exists but its real readability has not been probed yet (IO in flight). */
    data object Checking : LocalMirrorStatus
    data class SafAccessible(val displayLabel: String) : LocalMirrorStatus
    data class SafPermissionRevoked(val displayLabel: String) : LocalMirrorStatus

    /**
     * The persisted read grant still exists, but the tree root cannot be queried: the provider
     * was uninstalled/disabled, the volume was removed, or the folder itself is gone. Treating
     * this as connected would persist a folder whose child queries all fail.
     */
    data class SafUnavailable(val displayLabel: String) : LocalMirrorStatus
    data class DirectAccessible(val path: String) : LocalMirrorStatus
    data class DirectUnreadable(val path: String) : LocalMirrorStatus

    /** True only for statuses backed by a probed, readable folder. */
    val isAccessible: Boolean
        get() = this is SafAccessible || this is DirectAccessible
}

/**
 * Outcome of a user folder selection. Only [Connected] may be persisted and shown as "已连接";
 * every [Rejected] keeps the previous configuration and carries a recoverable explanation.
 */
sealed interface LocalMirrorUpdateOutcome {
    data class Connected(val displayLabel: String) : LocalMirrorUpdateOutcome
    data object Disabled : LocalMirrorUpdateOutcome
    data class Rejected(val message: String, val status: LocalMirrorStatus) : LocalMirrorUpdateOutcome
}

/**
 * Pure decision for [OneDriveFileManager.checkLocalMirrorStatus]'s result.
 *
 * A folder is "connected" only when the real probe (persisted SAF grant for `content://`, or a
 * readable directory for a direct path) succeeded. A failed `takePersistableUriPermission` shows up
 * here as [LocalMirrorStatus.SafPermissionRevoked] because the probe reads OS state, never the
 * intent of the picker.
 */
internal fun decideLocalMirrorUpdate(
    requestedPath: String,
    resolvedStatus: LocalMirrorStatus,
    strings: AppStrings
): LocalMirrorUpdateOutcome {
    val requested = requestedPath.trim()
    if (requested.isEmpty()) return LocalMirrorUpdateOutcome.Disabled
    return when (resolvedStatus) {
        is LocalMirrorStatus.SafAccessible ->
            LocalMirrorUpdateOutcome.Connected(resolvedStatus.displayLabel)
        is LocalMirrorStatus.DirectAccessible ->
            LocalMirrorUpdateOutcome.Connected(resolvedStatus.path)
        is LocalMirrorStatus.SafPermissionRevoked -> LocalMirrorUpdateOutcome.Rejected(
            message = strings.format(
                R.string.data_onedrive_file_mirror_grant_missing,
                resolvedStatus.displayLabel
            ),
            status = resolvedStatus
        )
        is LocalMirrorStatus.SafUnavailable -> LocalMirrorUpdateOutcome.Rejected(
            message = strings.format(
                R.string.data_onedrive_file_mirror_unavailable,
                resolvedStatus.displayLabel
            ),
            status = resolvedStatus
        )
        is LocalMirrorStatus.DirectUnreadable -> LocalMirrorUpdateOutcome.Rejected(
            message = strings.format(
                R.string.data_onedrive_file_mirror_direct_unreadable,
                resolvedStatus.path
            ),
            status = resolvedStatus
        )
        LocalMirrorStatus.Checking -> LocalMirrorUpdateOutcome.Rejected(
            message = strings[R.string.data_onedrive_file_mirror_checking],
            status = resolvedStatus
        )
        LocalMirrorStatus.Disabled -> LocalMirrorUpdateOutcome.Rejected(
            message = strings[R.string.data_onedrive_file_mirror_disabled],
            status = resolvedStatus
        )
    }
}

/**
 * The local folder is configured but its permission/directory is not usable right now. Typed so
 * callers can show a "重新选择文件夹" action instead of a generic "not configured" hint and can
 * guarantee no Graph request is made on behalf of a revoked local source.
 */
class LocalMirrorPermissionRevokedException(
    val displayLabel: String,
    strings: AppStrings
) : IOException(strings[R.string.data_onedrive_file_mirror_permission_revoked_exception]), SafeUserMessageException

/** The configured local folder exists but this device cannot read it (unmounted/denied). */
class LocalMirrorUnavailableException(
    val path: String,
    strings: AppStrings
) : IOException(strings[R.string.data_onedrive_file_mirror_unavailable_exception]), SafeUserMessageException

/** The local folder is readable but does not contain a matching file for this attachment. */
class LocalMirrorAttachmentMissingException(
    val path: String,
    strings: AppStrings
) : IOException(strings[R.string.data_onedrive_file_mirror_attachment_missing_exception]), SafeUserMessageException

/**
 * The local folder holds a copy of this attachment, but its checksum is not the one Zotero
 * recorded for it (typically an old version or a damaged file). Such a copy is never staged into
 * the app cache: it must neither replace a sound cached copy nor become the cached copy itself.
 */
class LocalMirrorCopyMismatchException(
    strings: AppStrings
) : IOException(strings[R.string.data_onedrive_file_mirror_copy_mismatch_exception]), SafeUserMessageException

/**
 * A non-PDF attachment reached a PDF-only cache, mirror or download entry point. Note image
 * attachments stay local-only and must never be downloaded or staged into `pdf_cache`.
 */
class UnsupportedAttachmentTypeException(
    val attachmentKey: String
) : IllegalArgumentException("Unsupported attachment type")

/** Prefix this file writes into `attachments.remoteETag` for a copy staged from the local folder. */
internal const val SAF_ETAG_PREFIX = "saf:"

/**
 * True when the recorded copy of an attachment was downloaded from OneDrive rather than staged
 * from the local folder: a non-blank `remoteETag` that is not a [SAF_ETAG_PREFIX] stamp.
 */
internal fun isRemoteDownloadStamp(remoteETag: String?): Boolean =
    !remoteETag.isNullOrBlank() && !remoteETag.startsWith(SAF_ETAG_PREFIX)

/**
 * Prefix this file writes into `attachments.remoteETag` for a OneDrive copy that was downloaded
 * although its MD5 differs from the one Zotero recorded, and is used as it is:
 * `odmm:<zoteroMd5>:<fileMd5>`, both lowercase hex. It is not a Graph eTag (those are quoted, e.g.
 * `"{GUID},3"`), and it still counts as a OneDrive download for [isRemoteDownloadStamp].
 */
internal const val MD5_MISMATCH_ETAG_PREFIX = "odmm:"

/** The two digests recorded when a mismatching OneDrive copy was accepted. */
internal data class AcceptedMd5Mismatch(val zoteroMd5: String, val fileMd5: String)

internal fun encodeAcceptedMd5Mismatch(zoteroMd5: String, fileMd5: String): String =
    "$MD5_MISMATCH_ETAG_PREFIX${zoteroMd5.lowercase()}:${fileMd5.lowercase()}"

/** The recorded acceptance in [remoteETag], or `null` for any other (or a malformed) value. */
internal fun parseAcceptedMd5Mismatch(remoteETag: String?): AcceptedMd5Mismatch? {
    if (remoteETag == null || !remoteETag.startsWith(MD5_MISMATCH_ETAG_PREFIX)) return null
    val parts = remoteETag.removePrefix(MD5_MISMATCH_ETAG_PREFIX).split(':')
    if (parts.size != 2) return null
    if (!OneDriveFileManager.isValidMd5Hex(parts[0]) || !OneDriveFileManager.isValidMd5Hex(parts[1])) return null
    return AcceptedMd5Mismatch(parts[0].lowercase(), parts[1].lowercase())
}

/** The downloaded byte count contradicts the size Graph announced for the file. */
internal class IncompleteDownloadException(expectedBytes: Long, actualBytes: Long) :
    IOException("Downloaded $actualBytes bytes but OneDrive announced $expectedBytes")

/** Result of looking for a reusable app-private copy of an attachment. */
internal sealed interface CachedResolution {
    /** A copy that may be opened as is. */
    data class Hit(val file: File, val identity: AttachmentPublishIdentity) : CachedResolution

    /**
     * A well-formed copy that contradicts Zotero's MD5 and has no valid acceptance. It is left
     * untouched on disk; the caller refreshes it and falls back to it only when that fails.
     */
    data class Stale(val file: File, val identity: AttachmentPublishIdentity) : CachedResolution

    data object Miss : CachedResolution
}

/** Whether a local-folder file may be staged over the app-private copy of an attachment at all. */
internal enum class MirrorStageDecision {
    /** Copy it into a `.part` file and let [judgeStagedMirrorCopy] decide. */
    STAGE_AND_VERIFY,

    /** Leave the cached copy alone; the caller resolves the attachment from the cache instead. */
    KEEP_EXISTING_COPY
}

/**
 * A copy that was downloaded from OneDrive (for example the one "重新下载" repaired) is only ever
 * replaced by a local file that can be compared with Zotero's checksum. Without a checksum the
 * local file can be proven neither equal nor newer, so it must stay where it is: the user's
 * explicit choice of the OneDrive copy outlives the ordinary open that follows it.
 *
 * A copy that was itself staged from the local folder is not protected: the folder is that
 * copy's source, so a changed local file is staged and verified as before.
 */
internal fun decideMirrorStage(
    expectedMd5: String?,
    existingCopyIsRemoteDownload: Boolean
): MirrorStageDecision =
    if (expectedMd5 == null && existingCopyIsRemoteDownload) {
        MirrorStageDecision.KEEP_EXISTING_COPY
    } else {
        MirrorStageDecision.STAGE_AND_VERIFY
    }

/** What [OneDriveFileManager.resolveSafMirrorFile] does after [OneDriveFileManager.stageMirrorCopy]. */
internal enum class SafMirrorStageAction {
    /** The staged copy replaced the app-private copy; publish its cache pointer. */
    COMMIT,

    /** Nothing was staged; fall back to the app cache and, if configured, OneDrive. */
    SKIP,

    /** The copy contradicts Zotero's checksum; surface the typed local-folder failure. */
    THROW_COPY_MISMATCH
}

internal fun safMirrorStageOutcomeAction(outcome: MirrorStageOutcome): SafMirrorStageAction = when (outcome) {
    MirrorStageOutcome.REPLACED -> SafMirrorStageAction.COMMIT
    MirrorStageOutcome.CHECKSUM_MISMATCH -> SafMirrorStageAction.THROW_COPY_MISMATCH
    MirrorStageOutcome.COPY_FAILED,
    MirrorStageOutcome.KEPT_EXISTING_COPY -> SafMirrorStageAction.SKIP
}

/**
 * One SAF document selected for an attachment, with exactly the fields staging and the reader's
 * "仍打开" copy need. [docId] is the document id inside the granted tree; the content URI stays
 * with [SafMirrorDocumentAccess], so plain JVM tests can supply a fake document without Android's
 * `Uri`.
 */
internal data class SafMirrorDocument(
    val docId: String,
    val displayName: String,
    val sizeBytes: Long,
    val lastModified: Long
)

/**
 * SAF operations the local-mirror path needs: selecting the document for an attachment and
 * opening its bytes. The default implementation reads the configured tree through
 * `ContentResolver`; tests inject a fake to drive the full staging/eviction path on the JVM.
 */
internal interface SafMirrorDocumentAccess {
    /** Whether the backing SAF API is available (the default is unavailable without a context). */
    val isAvailable: Boolean get() = true

    suspend fun selectDocument(
        safeKey: String,
        attachment: AttachmentEntity,
        treeUriString: String,
        operation: ActiveOperation?
    ): SafMirrorDocument?

    /** Lightweight single-document revalidation before bytes are staged or opened. */
    suspend fun revalidateDocument(
        safeKey: String, attachment: AttachmentEntity, treeUriString: String,
        document: SafMirrorDocument, operation: ActiveOperation?
    ): SafMirrorDocument? = document

    fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream
}

/** What [OneDriveFileManager.stageMirrorCopy] did with a freshly copied local-folder file. */
internal enum class MirrorStageOutcome {
    /** The copy is sound and replaced the app-private copy. */
    REPLACED,

    /** Nothing was staged: the stream failed or was empty, or an uncached copy could not be hashed. */
    COPY_FAILED,

    /** The copy contradicts Zotero's checksum and was discarded; the existing copy is untouched. */
    CHECKSUM_MISMATCH,

    /** The existing copy was kept because the new copy could not be shown to be as good as it. */
    KEPT_EXISTING_COPY
}

/**
 * Judges a local-folder copy that was just staged into a `.part` file.
 *
 * With a Zotero checksum the checksum alone decides: a matching copy is complete whatever the
 * provider announced, a differing one is refused even when no cached copy exists (it would only
 * produce a file the reader cannot open), and one that could not be hashed is not trusted.
 *
 * Without a checksum the announced byte count is the only evidence, and it is weak: a provider may
 * report it loosely, and a file that is truncated on disk reports its truncated length. So a
 * mismatch only protects a cached copy that already exists; when there is nothing to protect the
 * copy is staged exactly as before.
 */
internal fun judgeStagedMirrorCopy(
    stagedBytes: Long,
    announcedBytes: Long,
    expectedMd5: String?,
    stagedMd5: String?,
    hasExistingCopy: Boolean
): MirrorStageOutcome {
    if (expectedMd5 != null) {
        val actual = stagedMd5
            ?: return if (hasExistingCopy) MirrorStageOutcome.KEPT_EXISTING_COPY else MirrorStageOutcome.COPY_FAILED
        return if (actual.equals(expectedMd5, ignoreCase = true)) {
            MirrorStageOutcome.REPLACED
        } else {
            MirrorStageOutcome.CHECKSUM_MISMATCH
        }
    }
    return if (announcedBytes > 0L && stagedBytes != announcedBytes && hasExistingCopy) {
        MirrorStageOutcome.KEPT_EXISTING_COPY
    } else {
        MirrorStageOutcome.REPLACED
    }
}

/**
 * The local (SAF) folder contains candidates, but none is provably the expected attachment.
 * Carries the same structured reason/candidate names as the Graph selector so a local-only setup
 * can show "只找到文件名不匹配的 PDF：<actual names>" instead of a generic "not found".
 */
internal class LocalMirrorMatchException(
    val reason: AttachmentMatchFailureReason,
    val candidateNames: List<String>,
    val isPdf: Boolean,
    strings: AppStrings
) : IOException(
    OneDriveGraphClient.matchFailureMessage(
        reason = reason,
        isPdf = isPdf,
        candidateNames = candidateNames,
        strings = strings
    )
), SafeUserMessageException

/**
 * Provenance of the last successful resolution for an attachment. Used by prefetch accounting so
 * "镜像命中" is reported separately from an app-private cache hit.
 */
enum class AttachmentResolutionSource { MIRROR, CACHE, DOWNLOAD }

/**
 * Optional channel implemented by [OneDriveFileManager]. `PdfCacheService` implementations and test
 * doubles may ignore it; callers must treat a missing implementation as "unknown provenance".
 */
interface AttachmentResolutionProvenance {
    fun lastResolutionSource(attachmentKey: String): AttachmentResolutionSource?
}

/**
 * Optional prefetch entry implemented by [OneDriveFileManager].
 *
 * A collection prefetch is not a read. Through this entry a cache hit or a fresh download leaves
 * `lastOpenedAt` untouched, so a never-opened prefetched copy stays at `lastOpenedAt == 0` and is
 * the first thing LRU eviction takes, ahead of every paper the user really opened.
 * [protectedAttachmentKeys] is handed to every post-commit eviction pass the resolution triggers:
 * the batch fills the cache, and the pass must not delete the PDF the reader is showing.
 *
 * Callers that only hold a plain [OneDriveFileService] (test doubles) fall back to
 * `ensureCachedAttachment`, whose short-circuit on a OneDrive auth failure is unchanged.
 */
interface PrefetchFileResolver {
    /** Local folder, then app cache, then OneDrive; never records a read. */
    suspend fun ensureCachedForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: Long? = null
    ): Result<File>

    /**
     * Local folder, then app cache. Never contacts OneDrive and never records a read.
     * [protectedAttachmentKeys] is handed to every post-commit eviction pass this resolution
     * triggers, exactly as [ensureCachedForPrefetch]: a staging commit inside the loop must not
     * delete the PDF the reader is showing.
     */
    suspend fun ensureLocalMirrorForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>
    ): Result<File>
}

/**
 * Optional read-only availability probe for folder-only translation planning. Direct folders are
 * probed on disk and SAF trees use document metadata selection without staging any bytes.
 */
interface LocalMirrorAvailabilityProbe {
    suspend fun hasLocalMirrorCopyForPrefetch(attachment: AttachmentEntity): Boolean
}

/**
 * Thread-safe byte budget for one prefetch batch. Only bytes actually written into the app
 * cache consume it; cache hits and directly read local-mirror files cost nothing. Streaming
 * prefetch operations reserve each chunk before writing and commit only when the cached copy is
 * retained; failed, cancelled or wiped operations release their outstanding reservation.
 */
class PrefetchDownloadBudget(maxBytes: Long) {
    private val capacity: Long = maxBytes.coerceAtLeast(0L)
    private val accountingLock = Any()
    private var committedTotal: Long = 0L
    private var reservedTotal: Long = 0L

    /** Remaining bytes: capacity minus committed bytes and outstanding chunk reservations. */
    val remainingBytes: Long
        get() = synchronized(accountingLock) {
            (capacity - committedTotal - reservedTotal).coerceAtLeast(0L)
        }

    /** True when [bytes] (unknown/zero sizes always pass) fits the remaining budget. */
    fun canFit(bytes: Long): Boolean =
        bytes <= 0L || bytes <= remainingBytes

    /** Deducts [bytes] actually committed to the app cache, never going below zero. */
    fun consume(bytes: Long) {
        if (bytes <= 0L) return
        synchronized(accountingLock) {
            committedTotal = (committedTotal + bytes).coerceAtMost(capacity)
        }
    }

    /** Creates one operation-scoped reservation sharing this budget's atomic accounting. */
    internal fun newReservation(): PrefetchBudgetReservation =
        PrefetchBudgetReservation(this)

    internal fun reserveBytes(reservation: PrefetchBudgetReservation, bytes: Long): Boolean {
        if (bytes <= 0L) return true
        synchronized(accountingLock) {
            val available = capacity - committedTotal - reservedTotal
            if (bytes > available) return false
            reservedTotal += bytes
            reservation.pendingBytes += bytes
            return true
        }
    }

    internal fun commitReservation(reservation: PrefetchBudgetReservation) {
        synchronized(accountingLock) {
            val committed = reservation.pendingBytes
            if (committed <= 0L) return
            reservedTotal -= committed
            reservation.pendingBytes = 0L
            committedTotal = (committedTotal + committed).coerceAtMost(capacity)
            reservation.settledBytes += committed
        }
    }

    internal fun releaseReservation(reservation: PrefetchBudgetReservation) {
        synchronized(accountingLock) {
            val released = reservation.pendingBytes
            if (released <= 0L) return
            reservedTotal -= released
            reservation.pendingBytes = 0L
        }
    }

    internal fun reservationPendingBytes(reservation: PrefetchBudgetReservation): Long =
        synchronized(accountingLock) { reservation.pendingBytes }

    internal fun reservationSettledBytes(reservation: PrefetchBudgetReservation): Long =
        synchronized(accountingLock) { reservation.settledBytes }
}

/** Operation-scoped view over one [PrefetchDownloadBudget]; all methods are thread-safe. */
internal class PrefetchBudgetReservation internal constructor(
    private val budget: PrefetchDownloadBudget
) {
    internal var pendingBytes: Long = 0L
    internal var settledBytes: Long = 0L

    /** Uncommitted bytes currently held by this reservation (released back to the budget). */
    val reservedBytes: Long get() = budget.reservationPendingBytes(this)

    /** Bytes this reservation has moved into the budget's committed total. */
    val committedBytes: Long get() = budget.reservationSettledBytes(this)

    /** Atomically reserves [bytes] of actual streamed bytes; false leaves the balance unchanged. */
    fun reserve(bytes: Long): Boolean = budget.reserveBytes(this, bytes)

    /** Moves all currently reserved bytes into the budget's committed total; idempotent. */
    fun commit() = budget.commitReservation(this)

    /** Releases all uncommitted bytes; idempotent and never closes the budget for retries. */
    fun releaseAll() = budget.releaseReservation(this)
}

/** Internal control-flow failure: [attachmentKey] does not fit the remaining prefetch budget. */
internal class PrefetchBudgetExceededException(val attachmentKey: String) : Exception()

/**
 * Optional budgeted prefetch entry implemented by [OneDriveFileManager]. A shared
 * [PrefetchDownloadBudget] spans the whole batch; the plain [PrefetchFileResolver] entry stays
 * available for callers that only pass a single per-call ceiling.
 */
interface BudgetedPrefetchFileResolver : PrefetchFileResolver {
    suspend fun ensureCachedForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget
    ): Result<File>

    suspend fun ensureLocalMirrorForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget
    ): Result<File>
}

/**
 * Optional wipe hook for the reader's "仍打开" copies, which deliberately live outside
 * `files/pdf_cache/` (`cacheDir/unverified_local_copies/`). [PdfCacheManager] calls it as part of
 * `clearAllCache`, so "清除全部数据" and every other cache wipe do not leave unverified PDF bytes
 * behind.
 */
interface UnverifiedLocalCopyWiper {
    /** Deletes every staged "仍打开" copy and returns the number of files removed. */
    suspend fun clearUnverifiedLocalCopies(): Int
    suspend fun clearUnverifiedLocalCopiesWithReport(): PdfCacheClearReport = PdfCacheClearReport(deletedFileCount = clearUnverifiedLocalCopies())
}

/**
 * Optional sweep hook for `.part` staging files that a process killed mid-download/mid-copy left
 * inside `files/pdf_cache/`. The cache scan deliberately ignores `.part` files, so without this
 * sweep those bytes are neither reported as cache usage nor bounded by the cache limit.
 * [PdfCacheManager] runs it before measuring, and app startup runs it to reclaim them early.
 */
interface OrphanPartSweeper {
    /** Deletes every orphan `.part` file under the cache root and returns the number removed. */
    suspend fun sweepOrphanPartFiles(): Int
}

/** Keeps [OneDriveFileService.downloadStates] honest after a file disappears or a cache operation
 * removes it: a `Cached` entry may only survive while its file is still a readable regular file. */
interface DownloadStateSynchronizer {
    /** Drops `Cached` states for [attachmentKeys] whose file no longer exists/reads. */
    fun invalidateCachedStates(attachmentKeys: Collection<String>)
    /** Re-probes every `Cached` state and drops the ones whose file is gone/unreadable. */
    fun dropUnreadableCachedStates()
    /** Drops exactly the `Cached` states the latest offline-truth scan found unreadable, without
     * probing again; a newer `Cached` for the same key survives. Default falls back to re-probe. */
    fun dropCachedStates(unreadableStates: Collection<DownloadState.Cached>) {
        if (unreadableStates.isNotEmpty()) dropUnreadableCachedStates()
    }
}
/** Pure state-map update for [DownloadStateSynchronizer.dropCachedStates]: removes exactly the
 * [DownloadState.Cached] instances found unreadable; a newer `Cached` for the same key (different
 * file or size) is not equal to any probed state and stays. */
internal fun dropCachedStatesFrom(
    current: Map<String, DownloadState>, unreadableStates: Collection<DownloadState.Cached>
): Map<String, DownloadState> {
    if (unreadableStates.isEmpty()) return current
    val unreadable = unreadableStates.toSet()
    val staleKeys = current.filter { (_, state) -> state is DownloadState.Cached && state in unreadable }.keys
    if (staleKeys.isEmpty()) return current
    return current - staleKeys
}

/** Small LRU size for [Md5VerificationMemo]; a performance aid, never the source of truth. */
internal const val DEFAULT_MD5_MEMO_ENTRIES = 8

/** Minimum delay between two `Downloading` state copies for the same attachment. */
internal const val DEFAULT_PROGRESS_STATE_INTERVAL_MS = 100L

/** Minimum delay between two post-commit full LRU passes over `pdf_cache/`. */
internal const val POST_COMMIT_EVICT_MIN_INTERVAL_MS = 2_000L

/** How many OneDrive transfers run at the same time by default; the rest wait for a free slot. */
internal const val DEFAULT_MAX_CONCURRENT_DOWNLOADS = 3

/**
 * Longest a queued download waits before it looks again for a free slot or for a cancel that only
 * flipped the operation's flag (a release wakes it at once).
 */
internal const val DOWNLOAD_SLOT_WAIT_SLICE_MS = 250L

/** Hard cap on deferred post-commit evictions; a scan is forced once it is reached. */
internal const val POST_COMMIT_EVICT_MAX_DEFERRED_COMMITS = 8

/** Lower/upper bound for the deferred-bytes budget of a post-commit eviction. */
internal const val POST_COMMIT_EVICT_MIN_DEFERRED_BYTES = 4L * 1024 * 1024
internal const val POST_COMMIT_EVICT_MAX_DEFERRED_BYTES = 64L * 1024 * 1024

/**
 * Time-window coalescing for `Downloading` state copies.
 *
 * Every byte-progress callback copies the whole `downloadStates` map and re-renders each observer;
 * a fast transfer produces a burst of them even though the Graph client already coalesces to a
 * 512 KiB / 200 ms step. Events inside [minIntervalMillis] are merged into the next published copy.
 * Milestone events are never deferred or dropped: the first event of a transfer, a change of
 * `totalBytes` (unknown -> known), a restart (`bytesRead` moving backwards) and the final 100%
 * event are always published. Terminal states bypass this gate entirely.
 */
internal class DownloadProgressGate(
    private val minIntervalMillis: Long = DEFAULT_PROGRESS_STATE_INTERVAL_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private var lastPublishedAtMs: Long? = null

    /** Last byte offset seen, published or merged: a restart is judged against real progress. */
    private var lastObservedBytesRead: Long = -1L
    private var lastTotalBytes: Long = Long.MIN_VALUE

    @Synchronized
    fun shouldPublish(bytesRead: Long, totalBytes: Long): Boolean {
        val nowMs = clock()
        val previousAtMs = lastPublishedAtMs
        val firstEvent = previousAtMs == null
        val totalChanged = totalBytes != lastTotalBytes
        val restarted = bytesRead < lastObservedBytesRead
        val completed = totalBytes > 0L && bytesRead >= totalBytes && bytesRead != lastObservedBytesRead
        val windowElapsed = previousAtMs == null || nowMs - previousAtMs >= minIntervalMillis
        // Track every observed offset even when this event is merged away, so a later lower offset
        // is still recognised as a restart.
        lastObservedBytesRead = bytesRead
        lastTotalBytes = totalBytes
        if (!firstEvent && !totalChanged && !restarted && !completed && !windowElapsed) {
            return false
        }
        lastPublishedAtMs = nowMs
        return true
    }

    @Synchronized
    fun reset() {
        lastPublishedAtMs = null
        lastObservedBytesRead = -1L
        lastTotalBytes = Long.MIN_VALUE
    }
}

/** Why a download is waiting before its next attempt, shown instead of a bare 0/-1 progress. */
enum class DownloadWaitReason {
    /** Graph answered 429/503; the wait honours the server's Retry-After. */
    THROTTLED,

    /** A transport failure (timeout/reset/truncated body) is being replayed. */
    TRANSIENT,

    /** Every transfer slot is taken by other downloads; this one starts as soon as one frees. */
    QUEUED;

    fun label(strings: AppStrings): String = when (this) {
        THROTTLED -> strings[R.string.data_onedrive_file_wait_reason_throttled]
        TRANSIENT -> strings[R.string.data_onedrive_file_wait_reason_transient]
        QUEUED -> strings[R.string.data_onedrive_file_wait_reason_queued]
    }
}

/** Rounds a millisecond remainder up to the whole seconds a human would count. */
internal fun waitRemainingSeconds(remainingMillis: Long): Long =
    ((remainingMillis.coerceAtLeast(0L) + 999L) / 1000L).coerceAtLeast(1L)

/** "OneDrive 请求过于频繁，约 5 秒后自动重试" — reason plus the remaining wait. */
internal fun formatDownloadWaitLabel(
    reason: DownloadWaitReason,
    remainingMillis: Long,
    strings: AppStrings
): String {
    val seconds = waitRemainingSeconds(remainingMillis)
    return strings.plural(
        R.plurals.data_onedrive_file_wait_label,
        seconds.toInt(),
        reason.label(strings),
        seconds
    )
}

/**
 * Observable "why is this download not moving" state, published while [OneDriveFileManager] waits
 * out a Retry-After/backoff. Exposes the reason and the remaining wait, so the UI no longer has to
 * render only `Downloading(0, -1)` (which means "no byte progress and no known total").
 */
data class DownloadWaitNotice(
    val attachmentKey: String,
    val reason: DownloadWaitReason,
    val attempt: Int,
    val totalMillis: Long,
    val remainingMillis: Long
) {
    /** A queued download has no countdown, so it is described by its reason alone. */
    fun label(strings: AppStrings): String =
        if (reason == DownloadWaitReason.QUEUED) {
            reason.label(strings)
        } else {
            formatDownloadWaitLabel(reason, remainingMillis, strings)
        }
}

/**
 * Optional hook implemented by [OneDriveFileManager]: exposes the current download wait notices,
 * i.e. why a download is paused and how long remains. Services that do not publish waits simply do
 * not implement it; callers cast and fall back to no notices.
 */
interface DownloadWaitNoticeSource {
    val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>>
}

/**
 * Optional hook implemented by [OneDriveFileManager]: deleting a cached file must drop its
 * memoized MD5 verification, so a later re-download is never validated against a stale digest.
 * Services that do not verify digests simply do not implement it; callers cast and skip.
 */
interface CachedDigestMemoInvalidator {
    fun invalidateCachedDigest(path: String)
    fun invalidateCachedDigestsUnder(directory: File)
    fun invalidateAllCachedDigests()
}

/**
 * Remembers a full-file MD5 read per unchanged file, keyed by canonical path plus the
 * `(size, lastModified)` fingerprint it was computed for.
 *
 * Reader switches reopen the same PDF repeatedly; without this every open re-reads the whole file
 * (potentially hundreds of MB) just to confirm a cache hit. A file rewritten in place gets a new
 * mtime and is re-hashed; [hashCount] is the observable tests use to prove repeat hits do not
 * re-read. Entries are only kept for files with a positive size and a real mtime.
 */
internal class Md5VerificationMemo(
    private val maxEntries: Int = DEFAULT_MD5_MEMO_ENTRIES
) {
    private data class Entry(
        val sizeBytes: Long,
        val lastModified: Long,
        val md5: String
    )

    /** Insertion-ordered; a hit re-inserts its key so the oldest verification is evicted first. */
    private val entries = LinkedHashMap<String, Entry>()

    /**
     * Full-file digest verifications recorded so far, i.e. one per file actually read. Tests use
     * this counter to prove that repeat hits on an unchanged file do not re-read it.
     */
    var hashCount: Int = 0
        private set

    @Synchronized
    fun cachedMd5(canonicalPath: String, sizeBytes: Long, lastModified: Long): String? {
        if (sizeBytes <= 0L || lastModified <= 0L) return null
        val entry = entries.remove(canonicalPath) ?: return null
        if (entry.sizeBytes != sizeBytes || entry.lastModified != lastModified) return null
        entries[canonicalPath] = entry
        return entry.md5
    }

    @Synchronized
    fun recordVerification(
        canonicalPath: String,
        sizeBytes: Long,
        lastModified: Long,
        md5: String
    ) {
        hashCount++
        if (sizeBytes <= 0L || lastModified <= 0L) return
        entries.remove(canonicalPath)
        entries[canonicalPath] = Entry(sizeBytes, lastModified, md5)
        while (entries.size > maxEntries) {
            val eldest = entries.keys.firstOrNull() ?: break
            entries.remove(eldest)
        }
    }

    @Synchronized
    fun invalidate(canonicalPath: String) {
        entries.remove(canonicalPath)
    }

    @Synchronized
    fun invalidateUnder(directory: File) {
        val root = runCatching { directory.canonicalPath }.getOrDefault(directory.absolutePath)
        val prefix = root.trimEnd(File.separatorChar) + File.separator
        for (key in entries.keys.toList()) {
            if (key.startsWith(prefix)) entries.remove(key)
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    @Synchronized
    fun entryCount(): Int = entries.size
}

/** Upper bound for waiting on cooperative download/SAF-copy cancellation before a cache wipe. */
const val DEFAULT_DOWNLOAD_QUIESCE_TIMEOUT_MS = 10_000L

/**
 * Quiescing contract implemented by [OneDriveFileManager] for cache wipes and "clear all".
 *
 * Deliberately not part of the public [OneDriveFileService] contract: callers that hold only that
 * interface (including test fakes) simply skip the cast in [PdfCacheManager]. A download or SAF
 * mirror copy cannot always be interrupted inside a blocking OkHttp/`InputStream.read` call, so
 * [cancelAllDownloadsAndAwait] combines a cooperative cancel flag with a bounded wait for the
 * coroutine to leave its file/DB write section.
 */
interface DownloadQuiescer {
    /** Rejects new resolve/download work so a wipe cannot race a newly started download. */
    fun beginClear()

    /** Re-allows work after the wipe. Idempotent. */
    fun endClear()

    /** Signals every in-flight download / SAF copy to stop. */
    fun cancelAllDownloads()

    /** Cancels every in-flight download / SAF copy, then waits (bounded) for them to exit. */
    suspend fun cancelAllDownloadsAndAwait(
        timeoutMillis: Long = DEFAULT_DOWNLOAD_QUIESCE_TIMEOUT_MS
    ): Boolean

    /** Waits (bounded) until no operation for [attachmentKey] is running. */
    suspend fun awaitDownloadIdle(
        attachmentKey: String,
        timeoutMillis: Long = DEFAULT_DOWNLOAD_QUIESCE_TIMEOUT_MS
    ): Boolean

    /** Keys with an operation still running, for the cache-wipe diagnostic log. */
    fun activeOperationKeys(): List<String>
}

/**
 * Per-attachment cache-removal gate implemented by [OneDriveFileManager]. It is checked inside
 * the same `operationLock` as operation registration, so a direct resolve/download call cannot
 * slip in between "cancel this key" and the deletion of its cache directory.
 */
interface KeyDownloadQuiescer {
    /** Rejects new work for [attachmentKey] and marks in-flight work as a cache-wipe cancel. */
    fun beginKeyClear(attachmentKey: String)

    /** Re-allows work for [attachmentKey] after a removal. Idempotent. */
    fun endKeyClear(attachmentKey: String)

    /** Marks in-flight work for [attachmentKey] as a cache-wipe cancel without closing the gate. */
    fun cancelKeyDownloadsForCacheWipe(attachmentKey: String)
}

/**
 * Tells every download handle the registry holds to stop.
 *
 * Downloads remove themselves from the registry as they finish, and the caller has just told the
 * running ones to stop, so an entry can disappear while the registry is being read: the registry
 * is only ever iterated, never counted first. `toList()` is not safe here. For a one-element
 * collection it reads `size` and then the first element, and the last download finishing between
 * the two made "clear all data" throw `NoSuchElementException`.
 */
internal fun cancelRegisteredDownloads(handles: Collection<ActiveDownloadHandle>) {
    handles.forEach { it.cancel() }
}

/**
 * Failure reporting for a download nobody is waiting for. A PDF that downloads in the background
 * (its open intent moved to another PDF, or the reader was closed) must not raise a dialog or a
 * snackbar over what the user is reading now; its outcome belongs on its own attachment card.
 *
 * The manager already publishes `DownloadState.Failed` for every transfer failure itself. Only a
 * local-folder copy that contradicts Zotero's checksum is reported as a typed exception instead
 * (the reader open turns it into a dialog), so that one is published here.
 */
interface DetachedDownloadFailurePublisher {
    /**
     * Records [error] as the published state of [attachmentKey]. A running download is not touched,
     * and neither is a copy that is downloading or already cached: the card keeps whichever state
     * is newer than this late result.
     */
    fun publishDetachedFailure(attachmentKey: String, error: Throwable)
}

/**
 * Scoped cancellation contract implemented by [OneDriveFileManager]. Unlike
 * [OneDriveFileService.cancelDownload], which cancels every operation for a key, these methods
 * stop only the operation identified by its owning coroutine job or the current transfer handle.
 */
interface ScopedDownloadCanceller {
    /** Cancels only the operation for [attachmentKey] registered by [ownerJob], queued included. */
    fun cancelOperation(attachmentKey: String, ownerJob: Job): Boolean

    /** Cancels only the transfer currently holding the download handle for [attachmentKey]. */
    fun cancelActiveDownload(attachmentKey: String): Boolean

    /** Cancels every operation owned by [ownerJob] (or its coroutine children) across keys. */
    fun cancelOperationsOwnedBy(ownerJob: Job): Int
}

/** Points in the download commit where tests may pause the operation (see `onDownloadCommitCheckpoint`). */
internal enum class DownloadCommitCheckpoint {
    /** The staged file has atomically replaced the cached target; the metadata row is not written yet. */
    FILE_REPLACED,

    /** The metadata row now points at the committed target. */
    CACHE_POINTER_WRITTEN
}

/**
 * One in-flight [OneDriveFileManager.ensureCachedAttachment] / [redownloadAttachment] call,
 * including its wait for the per-key mutex. A cancelled operation must not write cache metadata or
 * leave a `.part` file behind; [done] lets the clear path wait for the coroutine to exit even when
 * it is blocked inside an OkHttp call or a SAF stream read.
 */
internal class ActiveOperation(
    val attachmentKey: String,
    val ownerJob: Job? = null
) {
    val done = CompletableDeferred<Unit>()

    @Volatile
    var isCancelled: Boolean = false
        private set

    /** Whether a cancel discards a file that this operation already committed to the cache. */
    @Volatile
    var discardsCommittedFileOnCancel: Boolean = false
        private set

    @Volatile
    private var downloadHandle: ActiveDownloadHandle? = null

    @Volatile
    var partFile: File? = null

    fun attachHandle(handle: ActiveDownloadHandle) {
        downloadHandle = handle
        // Cancellation may have arrived before the handle existed; propagate it now.
        if (isCancelled) handle.cancel()
    }

    /** The transfer handle currently attached to this operation, if it reached the download step. */
    fun currentDownloadHandle(): ActiveDownloadHandle? = downloadHandle

    fun cancel() {
        isCancelled = true
        downloadHandle?.cancel()
        partFile?.let { file ->
            runCatching { if (file.exists()) file.delete() }
        }
    }

    /** Cancels for a cache wipe or clear-all, which must remove an already committed file too. */
    fun cancelForCacheWipe() {
        discardsCommittedFileOnCancel = true
        cancel()
    }

    fun finish() {
        done.complete(Unit)
    }
}

/**
 * What one attachment's latest row says about a canonical cache path. Shared by the orphan
 * recheck in [PdfCacheEvictor.evictWithOutcome] and by [PdfCacheManager.removeStaleCachePaths]:
 * both ask the same question — does the key's latest row still vouch for this file? — and must
 * answer it the same way.
 */
internal sealed interface LiveCachePointer {
    /** Row missing, tombstoned or without a pointer: nothing to protect. */
    object None : LiveCachePointer

    /** A live, non-blank pointer that cannot be canonicalized: cannot prove the path is safe. */
    object Unresolvable : LiveCachePointer

    /** A live pointer resolved to [canonicalPath]. */
    data class Resolved(val canonicalPath: String) : LiveCachePointer

    /** Whether the pointer may still reference [canonicalTargetPath] (conservative for [Unresolvable]). */
    fun mayReference(canonicalTargetPath: String): Boolean = when (this) {
        None -> false
        Unresolvable -> true
        is Resolved -> canonicalPath == canonicalTargetPath
    }
}

/** Result of one best-effort row lookup: [Failed] is an ordinary read error, not "no row". */
internal sealed interface RowRead {
    data class Found(val row: AttachmentEntity?) : RowRead
    object Failed : RowRead
}

/** Canonical path or null when the file system refuses to resolve it (symlink loop, etc.). */
internal fun canonicalPathOrNull(file: File): String? =
    try {
        file.canonicalFile.path
    } catch (_: Exception) {
        null
    }

/** Maps a latest row through [LiveCachePointer]; tombstoned rows and blank pointers are [None]. */
internal fun liveCachePointerOf(row: AttachmentEntity?): LiveCachePointer {
    val live = row?.takeIf { !it.isDeleted } ?: return LiveCachePointer.None
    val path = live.localCachePath
    if (path.isNullOrBlank()) return LiveCachePointer.None
    val canonical = canonicalPathOrNull(File(path)) ?: return LiveCachePointer.Unresolvable
    return LiveCachePointer.Resolved(canonical)
}

/**
 * Reads one attachment row for a deletion decision. Cancellation and `Error` propagate unchanged;
 * any other failure becomes [RowRead.Failed] so the caller skips the deletion conservatively
 * instead of mistaking the failure for "no row".
 */
internal suspend fun readRowSafely(
    metadataStore: AttachmentCacheMetadataStore,
    attachmentKey: String
): RowRead = try {
    RowRead.Found(metadataStore.getAttachmentByKey(attachmentKey))
} catch (ce: CancellationException) {
    throw ce
} catch (e: Error) {
    throw e
} catch (_: Exception) {
    RowRead.Failed
}

/**
 * Minimal persistence facade used by [OneDriveFileManager] and [PdfCacheManager].
 * Production delegates directly to Room's [LibraryDao]; pure JVM unit tests can plug in
 * a lightweight in-memory implementation without Robolectric.
 */
internal interface AttachmentCacheMetadataStore {
    suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity?
    suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity>
    suspend fun updateAttachmentCache(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long
    )
    suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long)
    suspend fun clearAttachmentCache(attachmentKey: String)

    /**
     * Clears the cache pointer columns only while the row still records exactly [expectedPath]
     * (raw string equality, matching the SQL conditional UPDATE). Returns the number of rows
     * affected (0 or 1).
     *
     * In-memory stores inherit this default: read the row with [getAttachmentByKey], compare
     * [AttachmentEntity.localCachePath] with [expectedPath], then call [clearAttachmentCache].
     * Room delegates to `LibraryDao.clearAttachmentCacheIfPathMatches` in one conditional UPDATE,
     * so a pointer another writer changed after the caller's read is never wiped.
     */
    suspend fun clearAttachmentCacheIfPathMatches(attachmentKey: String, expectedPath: String): Int {
        val row = getAttachmentByKey(attachmentKey) ?: return 0
        if (row.localCachePath != expectedPath) return 0
        clearAttachmentCache(attachmentKey)
        return 1
    }

    /**
     * Updates the cache pointer only while the row still has the identity the download captured:
     * live, same version, same filename and the same MD5 normalised to lowercase (null/blank
     * collapse to ""). Returns the number of rows affected (0 or 1). In-memory stores inherit this
     * default; Room and the shared test fake override it with an atomic compare-and-write.
     */
    suspend fun updateAttachmentCacheIfIdentityMatches(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long,
        expectedVersion: Long,
        expectedFilename: String,
        expectedMd5: String?
    ): Int {
        val row = getAttachmentByKey(attachmentKey) ?: return 0
        if (row.isDeleted) return 0
        if (row.version != expectedVersion) return 0
        if (row.filename != expectedFilename) return 0
        if (normalizePublishMd5(row.md5) != normalizePublishMd5(expectedMd5)) return 0
        updateAttachmentCache(attachmentKey, localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt)
        return 1
    }

    suspend fun clearAllAttachmentCaches()
    suspend fun refreshItemAttachmentFlags(itemKey: String)
    suspend fun refreshAllItemAttachmentFlags()
    suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String>
    suspend fun getPdfAttachmentsInCollections(collectionKeys: List<String>): List<AttachmentEntity>
}

internal class RoomAttachmentCacheMetadataStore(
    private val dao: LibraryDao
) : AttachmentCacheMetadataStore {
    override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? =
        dao.getAttachmentByKey(attachmentKey)

    override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> =
        dao.getCachedAttachmentsOrderByLru()

    override suspend fun updateAttachmentCache(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long
    ) = dao.updateAttachmentCache(attachmentKey, localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt)

    override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) =
        dao.updateAttachmentLastOpened(attachmentKey, lastOpenedAt)

    override suspend fun clearAttachmentCache(attachmentKey: String) =
        dao.clearAttachmentCache(attachmentKey)

    override suspend fun clearAttachmentCacheIfPathMatches(
        attachmentKey: String,
        expectedPath: String
    ): Int = dao.clearAttachmentCacheIfPathMatches(attachmentKey, expectedPath)

    override suspend fun updateAttachmentCacheIfIdentityMatches(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long,
        expectedVersion: Long,
        expectedFilename: String,
        expectedMd5: String?
    ): Int = dao.updateAttachmentCacheIfIdentityMatches(
        attachmentKey = attachmentKey,
        localCachePath = localCachePath,
        remoteETag = remoteETag,
        cachedSizeBytes = cachedSizeBytes,
        lastOpenedAt = lastOpenedAt,
        expectedVersion = expectedVersion,
        expectedFilename = expectedFilename,
        expectedMd5 = normalizePublishMd5(expectedMd5)
    )

    override suspend fun clearAllAttachmentCaches() = dao.clearAllAttachmentCaches()

    override suspend fun refreshItemAttachmentFlags(itemKey: String) =
        dao.refreshItemAttachmentFlags(itemKey)

    override suspend fun refreshAllItemAttachmentFlags() = dao.refreshAllItemAttachmentFlags()

    override suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String> =
        dao.getCollectionTreeKeys(rootCollectionKey)

    override suspend fun getPdfAttachmentsInCollections(collectionKeys: List<String>): List<AttachmentEntity> =
        dao.getPdfAttachmentsInCollections(collectionKeys)
}

/**
 * Decides whether a successful cache commit warrants a fresh full-directory LRU pass.
 *
 * Coalescing is bounded, never unbounded: the first commit in a process, a commit after
 * [minIntervalMillis], the [maxDeferredCommits]-th deferred commit, and a commit whose deferred
 * bytes reach a quarter of the cache limit all force a scan. Explicit evictions bypass this class
 * entirely. Thread-safe; one instance per cache root.
 */
internal class PostCommitEvictionGate(
    private val minIntervalMillis: Long = POST_COMMIT_EVICT_MIN_INTERVAL_MS,
    private val maxDeferredCommits: Int = POST_COMMIT_EVICT_MAX_DEFERRED_COMMITS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private var lastScanAtMs: Long? = null
    private var commitsSinceScan = 0
    private var bytesSinceScan = 0L
    private var scanInFlight = false

    /** @return true when a scan is due now; also marks it in flight so peers do not duplicate it. */
    @Synchronized
    fun onCommit(committedBytes: Long, limitBytes: Long): Boolean {
        if (scanInFlight) return false
        val addedBytes = committedBytes.coerceAtLeast(0L)
        val pendingCommits = commitsSinceScan + 1
        val pendingBytes = bytesSinceScan + addedBytes
        val lastScan = lastScanAtMs
        val due = lastScan == null ||
            pendingCommits >= maxDeferredCommits ||
            pendingBytes >= deferredByteBudget(limitBytes) ||
            clock() - lastScan >= minIntervalMillis
        if (due) {
            scanInFlight = true
        } else {
            commitsSinceScan = pendingCommits
            bytesSinceScan = pendingBytes
        }
        return due
    }

    @Synchronized
    fun recordScan() {
        scanInFlight = false
        lastScanAtMs = clock()
        commitsSinceScan = 0
        bytesSinceScan = 0L
    }

    /** A cancelled/failed pass must not count as a scan; force the next commit to retry. */
    @Synchronized
    fun recordFailedScan() {
        scanInFlight = false
        lastScanAtMs = null
        commitsSinceScan = 0
        bytesSinceScan = 0L
    }

    private fun deferredByteBudget(limitBytes: Long): Long {
        val quarter = if (limitBytes > 0L) limitBytes / 4L else 0L
        return quarter.coerceIn(
            POST_COMMIT_EVICT_MIN_DEFERRED_BYTES,
            POST_COMMIT_EVICT_MAX_DEFERRED_BYTES
        )
    }
}

/**
 * Shared thread-safe LRU eviction & directory inspection engine used by both
 * [OneDriveFileManager] (after completed downloads, coalesced by [PostCommitEvictionGate]) and
 * [PdfCacheManager] (explicit, never coalesced).
 */
internal object PdfCacheEvictor {
    private const val TAG = "PdfCacheEvictor"
    val evictionMutex = Mutex()

    data class DiskScanResult(
        val files: List<File>,
        val totalBytes: Long
    )

    /**
     * What one eviction pass actually did. [evictedKeys] is the set of tracked attachments whose
     * cache file was deleted; [clearedMissingKeys] had its cache pointer reconciled because the
     * file it named no longer exists — either a row that already pointed at a missing file when
     * the pass read the rows, or a row that a concurrent commit wrote for an orphan file the pass
     * deleted just before noticing it. Both sets must have their in-memory
     * [DownloadState.Cached] entries invalidated, otherwise a list/detail badge could keep
     * claiming "已离线" for a file that is gone.
     */
    data class EvictionOutcome(
        val evictedCount: Int,
        val evictedKeys: Set<String>,
        val clearedMissingKeys: Set<String>
    )

    fun scanCachedFiles(cacheRootDir: File): DiskScanResult {
        if (!cacheRootDir.exists() || !cacheRootDir.isDirectory) {
            return DiskScanResult(emptyList(), 0L)
        }
        val files = ArrayList<File>()
        var totalBytes = 0L
        collectCachedFilesRecursive(cacheRootDir, files)
        for (file in files) {
            totalBytes += file.length()
        }
        return DiskScanResult(files, totalBytes)
    }

    private fun collectCachedFilesRecursive(dir: File, out: MutableList<File>) {
        val entries = dir.listFiles() ?: return
        for (entry in entries) {
            // Skip hidden metadata files/dirs (e.g. .DS_Store) and active .part downloads.
            // Note: external preview copies live in non-hidden `external_preview/` so they ARE
            // accounted for in cache stats and evicted first by LRU.
            if (entry.name.startsWith(".")) continue
            // A symlink can point at another key's directory or outside the cache root; never
            // follow it while scanning or evicting.
            if (Files.isSymbolicLink(entry.toPath())) continue
            if (entry.isDirectory) {
                collectCachedFilesRecursive(entry, out)
            } else if (entry.isFile && !entry.name.endsWith(".part", ignoreCase = true)) {
                out.add(entry)
            }
        }
    }

    suspend fun evictIfNeeded(
        cacheRootDir: File,
        metadataStore: AttachmentCacheMetadataStore,
        limitBytes: Long,
        protectedAttachmentKey: String? = null,
        activeAttachmentKeys: () -> Set<String> = { emptySet() }
    ): Int = evictWithOutcome(
        cacheRootDir = cacheRootDir,
        metadataStore = metadataStore,
        limitBytes = limitBytes,
        protectedAttachmentKey = protectedAttachmentKey,
        activeAttachmentKeys = activeAttachmentKeys
    ).evictedCount

    /**
     * Post-commit eviction: the same full LRU pass as [evictWithOutcome], but coalesced with the
     * commits around it. A batch prefetch (or several quick downloads) would otherwise walk all of
     * `pdf_cache/` and re-query every cached row after each single file. Returns `null` when the
     * pass was merged into a recent one.
     *
     * The gate forces a pass on the first commit after process start, after
     * [POST_COMMIT_EVICT_MIN_INTERVAL_MS], once [POST_COMMIT_EVICT_MAX_DEFERRED_COMMITS] commits
     * were deferred, or when the deferred bytes reach a quarter of the cache limit (bounded to
     * [POST_COMMIT_EVICT_MIN_DEFERRED_BYTES]..[POST_COMMIT_EVICT_MAX_DEFERRED_BYTES]). Explicit
     * [evictIfNeeded]/[evictWithOutcome]/`PdfCacheManager.evictIfNeeded` calls are never skipped.
     *
     * [additionalProtectedAttachmentKeys] are protected besides the key that was just committed;
     * a collection prefetch passes the PDF the reader is showing, so a batch that fills the cache
     * cannot delete it from under the reader.
     */
    suspend fun evictAfterCommit(
        cacheRootDir: File,
        metadataStore: AttachmentCacheMetadataStore,
        limitBytes: Long,
        protectedAttachmentKey: String? = null,
        committedBytes: Long = 0L,
        additionalProtectedAttachmentKeys: Set<String> = emptySet(),
        activeAttachmentKeys: () -> Set<String> = { emptySet() }
    ): EvictionOutcome? {
        val gate = gateFor(cacheRootDir)
        if (!gate.onCommit(committedBytes, limitBytes)) return null
        return try {
            evictWithOutcome(
                cacheRootDir = cacheRootDir,
                metadataStore = metadataStore,
                limitBytes = limitBytes,
                protectedAttachmentKey = protectedAttachmentKey,
                additionalProtectedAttachmentKeys = additionalProtectedAttachmentKeys,
                activeAttachmentKeys = activeAttachmentKeys
            )
        } catch (t: Throwable) {
            // Never leave the gate "in flight": the next commit must be able to retry the pass.
            gate.recordFailedScan()
            throw t
        }
    }

    private val postCommitGates = ConcurrentHashMap<String, PostCommitEvictionGate>()

    private fun gateFor(cacheRootDir: File): PostCommitEvictionGate {
        val key = runCatching { cacheRootDir.canonicalPath }
            .getOrDefault(cacheRootDir.absolutePath)
        return postCommitGates.computeIfAbsent(key) {
            PostCommitEvictionGate(
                minIntervalMillis = POST_COMMIT_EVICT_MIN_INTERVAL_MS,
                maxDeferredCommits = POST_COMMIT_EVICT_MAX_DEFERRED_COMMITS
            )
        }
    }

    /** Test seam: forget every coalescing window (each new temp cache root gets a fresh gate too). */
    internal fun resetPostCommitCoalescingForTests() {
        postCommitGates.clear()
    }

    /**
     * One bounded LRU pass. The walk follows [AttachmentCacheMetadataStore.getCachedAttachmentsOrderByLru]:
     * never-opened copies (`lastOpenedAt == 0`, i.e. everything a collection prefetch brought in)
     * first, then the least recently opened ones. [protectedAttachmentKey] and
     * [additionalProtectedAttachmentKeys] are skipped, so a pass can end above [limitBytes] rather
     * than delete the PDF the reader is showing.
     *
     * Nothing inside the key directory of an [activeAttachmentKeys] entry is deleted either,
     * tracked or not. A download that just moved its file into place but has not written the cache
     * pointer yet looks exactly like an orphan to this scan, and with several downloads running
     * at once another one's commit can trigger a pass right inside that window. Their bytes still
     * count towards the total, so the pass evicts other files to get under [limitBytes].
     *
     * [activeAttachmentKeys] is asked rather than handed a set: once for the tracked rows, again
     * after the disk scan (a pass can wait a long while for [evictionMutex], and the metadata
     * reads inside it queue behind sync transactions), and once more before every deletion. A
     * download that registers in that time would otherwise be scanned as, or deleted as, an
     * orphan it never got to protect. When a pass has to delete, the rows are read once more as
     * well: a download that committed while the pass was reading and scanning is over by then, so
     * the active keys cannot vouch for its file any more, only its row can.
     *
     * Orphan deletion repeats that idea per file. After the rows have been read once more into
     * [committedMeanwhile], every orphan candidate is checked against its own key's latest row
     * (one primary-key lookup) and the active keys are refreshed only after that read. A live row
     * whose pointer still canonicalizes to the file protects it; a row that cannot be
     * canonicalized, or a lookup that fails, cannot prove the file is safe and leaves it alone
     * too. If the row was written between that check and the delete, the file is gone by then:
     * the delete is reconciled by reading the row once more and clearing it only while it still
     * names the deleted path and no new file has appeared there, reporting the key in
     * [EvictionOutcome.clearedMissingKeys] when the path-conditioned clear affected a row.
     */
    suspend fun evictWithOutcome(
        cacheRootDir: File,
        metadataStore: AttachmentCacheMetadataStore,
        limitBytes: Long,
        protectedAttachmentKey: String? = null,
        additionalProtectedAttachmentKeys: Set<String> = emptySet(),
        activeAttachmentKeys: () -> Set<String> = { emptySet() }
    ): EvictionOutcome {
        val gate = gateFor(cacheRootDir)
        var completed = false
        try {
            val outcome = evictionMutex.withLock {
        if (!cacheRootDir.exists()) return@withLock EvictionOutcome(0, emptySet(), emptySet())

        // Clean up any legacy hidden `.external_preview` directory from older builds.
        val legacyHiddenPreview = File(cacheRootDir, ".external_preview")
        if (legacyHiddenPreview.exists() && !Files.isSymbolicLink(legacyHiddenPreview.toPath())) {
            runCatching { legacyHiddenPreview.deleteRecursively() }
        }

        val lruAttachments = metadataStore.getCachedAttachmentsOrderByLru()
        val trackedCanonicalPaths = HashSet<String>()
        val existingEntries = ArrayList<Pair<AttachmentEntity, File>>()
        val clearedMissingKeys = LinkedHashSet<String>()

        val trackedActiveKeys = activeAttachmentKeys()

        for (att in lruAttachments) {
            if (att.key in trackedActiveKeys) continue
            val path = att.localCachePath
            if (path.isNullOrBlank()) continue
            val file = File(path)
            val canonical = runCatching { file.canonicalFile }.getOrNull() ?: continue
            val isInsideCache = runCatching {
                OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, file)
            }.isSuccess

            if (!isInsideCache) {
                // Never delete files outside app-private pdf_cache directory.
                continue
            }

            if (file.exists() && file.isFile) {
                val safeKey = runCatching {
                    OneDrivePathEncoder.validateAttachmentKey(att.key)
                }.getOrNull()
                val insideOwnKeyDir = safeKey != null &&
                    !Files.isSymbolicLink(file.toPath()) &&
                    isInsideRealKeyDirectory(cacheRootDir, safeKey, canonical)
                if (!insideOwnKeyDir) {
                    // A symlinked key directory or file must never make another attachment's
                    // (or an outside) file look evictable through this attachment's row.
                    continue
                }
                trackedCanonicalPaths.add(canonical.path)
                existingEntries.add(att to canonical)
            } else {
                // Reconcile stale DB metadata pointing to a missing file.
                metadataStore.clearAttachmentCache(att.key)
                att.parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
                clearedMissingKeys.add(att.key)
            }
        }

        val diskScan = scanCachedFiles(cacheRootDir)

        // Key directories an operation still owns, read after the scan: a download registers
        // long before it moves its file into place, so every file the scan saw without a cache
        // pointer belongs to a key that is in this set. Asked again before each deletion, since a
        // pass has room for a download to register while it runs.
        var activeKeys = activeAttachmentKeys()

        fun refreshActiveKeys() {
            val now = activeAttachmentKeys()
            if (now != activeKeys) activeKeys = now
        }

        // Resolved against the canonical root; a key that cannot name a directory protects
        // nothing (and names no file either).
        fun ownedByAnOperation(file: File): Boolean {
            val parentPath = file.parentFile?.path ?: return false
            return activeKeys.any { key ->
                val dir = runCatching {
                    OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, key).path
                }.getOrNull()
                dir != null && (parentPath == dir || parentPath.startsWith(dir + File.separator))
            }
        }

        val orphanFiles = diskScan.files
            .map { it.canonicalFile }
            .filter { it.path !in trackedCanonicalPaths }
            .sortedBy { it.lastModified() }

        var totalBytes = existingEntries.sumOf { it.second.length() } +
            orphanFiles.sumOf { it.length() }

        if (totalBytes <= limitBytes) {
            return@withLock EvictionOutcome(0, emptySet(), clearedMissingKeys)
        }

        var evictedCount = 0
        val evictedKeys = LinkedHashSet<String>()

        // The rows as they are now. A download that committed while this pass was reading and
        // scanning is over by the time the deletions start, so the active keys cannot vouch for
        // its file any more; its row can. Such a file is left alone this once (it is not in
        // [existingEntries] either) and counts as tracked from the next pass on.
        val committedMeanwhile = metadataStore.getCachedAttachmentsOrderByLru()
            .mapNotNull { att -> att.localCachePath?.takeIf { it.isNotBlank() } }
            .mapNotNull { path -> runCatching { File(path).canonicalFile }.getOrNull()?.path }
            .toSet()

        // Evict unreferenced orphan files first, skipping what sits in a key directory an
        // operation in flight owns (the file may be its next tracked copy). Each orphan is
        // rechecked against its own key's latest row right before deletion: a download that
        // committed while this pass was reading and scanning has already unregistered its
        // operation, so only its row can still vouch for the file. The active-key snapshot is
        // refreshed after that read, and a file deleted just before its row appeared is
        // reconciled below instead of leaving a dangling pointer behind.
        for (orphan in orphanFiles) {
            if (totalBytes <= limitBytes) break
            if (orphan.path in committedMeanwhile) continue
            val orphanKey = orphan.parentFile?.name ?: continue
            val read = readRowSafely(metadataStore, orphanKey)
            if (read !is RowRead.Found) continue
            if (liveCachePointerOf(read.row).mayReference(orphan.path)) continue
            refreshActiveKeys()
            if (ownedByAnOperation(orphan)) continue
            if (!orphan.exists() || !orphan.isFile) continue
            val size = orphan.length()
            if (orphan.delete()) {
                totalBytes = (totalBytes - size).coerceAtLeast(0L)
                evictedCount++
                pruneEmptyParentDir(cacheRootDir, orphan.parentFile)
                reconcileOrphanDeletedWhileReferenced(metadataStore, orphanKey, orphan, clearedMissingKeys)
            }
        }

        // Evict tracked cached PDFs in strict lastOpenedAt ASC (LRU) order.
        val protectedKeys = additionalProtectedAttachmentKeys + setOfNotNull(protectedAttachmentKey)
        for ((att, file) in existingEntries) {
            if (totalBytes <= limitBytes) break
            if (att.key in protectedKeys) continue
            refreshActiveKeys()
            if (att.key in activeKeys) continue

            val size = file.length()
            val deleted = !file.exists() || file.delete()
            if (deleted) {
                totalBytes = (totalBytes - size).coerceAtLeast(0L)
                evictedCount++
                pruneEmptyParentDir(cacheRootDir, file.parentFile)
                metadataStore.clearAttachmentCache(att.key)
                att.parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
                evictedKeys.add(att.key)
            }
        }

        if (evictedCount > 0) {
            Log.i(TAG, "LRU evicted $evictedCount cached file(s); remaining=$totalBytes bytes")
        }
        EvictionOutcome(evictedCount, evictedKeys, clearedMissingKeys)
            }
            completed = true
            return outcome
        } finally {
            // A finished pass satisfies the gate; a cancelled/failed one must not look like a scan.
            if (completed) gate.recordScan() else gate.recordFailedScan()
        }
    }

    /**
     * A row that was written for [orphanKey] between its pre-delete recheck and the delete can
     * still point at the file that was just removed. Clear it only while it still targets that
     * exact canonical path, the path-conditioned clear reports an affected row, and no new file
     * has appeared at the same path (a concurrent re-commit would own that file). The key is
     * reported in [clearedMissingKeys] only when a row was actually cleared, so the caller can
     * drop its `Cached` state without guessing.
     *
     * A failed lookup or an ordinary failure of the conditional clear is contained here: the
     * next eviction pass or the offline-truth probe reconciles the pointer instead. Cancellation
     * and `Error` propagate unchanged.
     */
    private suspend fun reconcileOrphanDeletedWhileReferenced(
        metadataStore: AttachmentCacheMetadataStore,
        orphanKey: String,
        orphan: File,
        clearedMissingKeys: MutableSet<String>
    ) {
        val read = readRowSafely(metadataStore, orphanKey)
        if (read !is RowRead.Found) return
        val row = read.row ?: return
        val rawPath = row.localCachePath
        if (row.isDeleted || rawPath.isNullOrBlank()) return
        if (canonicalPathOrNull(File(rawPath)) != orphan.path) return
        if (orphan.exists()) return
        val cleared = try {
            metadataStore.clearAttachmentCacheIfPathMatches(orphanKey, rawPath)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Error) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (cleared != null && cleared > 0) {
            clearedMissingKeys.add(orphanKey)
        }
    }

    private fun isInsideRealKeyDirectory(cacheRootDir: File, safeKey: String, file: File): Boolean {
        val keyDir = runCatching {
            OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, safeKey)
        }.getOrNull() ?: return false
        return file.path == keyDir.path || file.path.startsWith(keyDir.path + File.separator)
    }

    fun pruneEmptyParentDir(cacheRootDir: File, parentDir: File?) {
        if (parentDir == null) return
        val canonicalRoot = runCatching { cacheRootDir.canonicalFile }.getOrNull() ?: return
        var current: File? = runCatching { parentDir.canonicalFile }.getOrNull()
        while (current != null && current != canonicalRoot) {
            val isChild = current.path.startsWith(canonicalRoot.path + File.separator)
            if (!isChild) break
            val children = current.listFiles()
            if (children != null && children.all { CacheOwnership.isOwnershipMarker(it) }) {
                if (!children.all { it.delete() }) break
                if (current.delete()) current = current.parentFile else break
            } else break
        }
    }
}

/** Age before a cached `.part` file is treated as an orphan from a dead process. */
internal const val ORPHAN_PART_MIN_AGE_MS = 10 * 60 * 1000L

/**
 * Whether a cache file is a `.part` staging file no live operation can own: old enough that any
 * operation of this process would have finished or been reaped, and not reported as live.
 */
internal fun isOrphanPartFile(name: String, ageMillis: Long, live: Boolean): Boolean =
    !live && ageMillis >= ORPHAN_PART_MIN_AGE_MS && name.endsWith(".part", ignoreCase = true)

/**
 * Finds the readable local-folder copy for [attachment] under `<mirrorRoot>/<safeKey>/` in a
 * directly readable folder (not SAF). The caller has already verified that [mirrorRoot] is a
 * readable directory. Shared by reader resolution and prefetch preflight so both agree on which
 * attachments a prefetch reads in place, without writing the app cache or consuming its budget.
 */
internal fun locateDirectMirrorFile(
    mirrorRoot: File,
    safeKey: String,
    attachment: AttachmentEntity
): File? {
    val keyDir = runCatching {
        OneDrivePathEncoder.canonicalKeyDirectory(mirrorRoot, safeKey)
    }.getOrNull() ?: return null
    if (!keyDir.isDirectory || !keyDir.canRead()) return null

    val filename = attachment.filename.trim()
    if (filename.isNotEmpty()) {
        val direct = runCatching {
            val safeName = OneDrivePathEncoder.validateRemoteFilename(filename)
            OneDrivePathEncoder.ensureWithinDirectory(keyDir, File(keyDir, safeName))
        }.getOrNull()
        if (direct != null && direct.exists() && direct.isFile && direct.canRead() && direct.length() > 0L) {
            return direct
        }

        // Contract E1: after the exact name, only a UNIQUE NFC/case-insensitive match may be
        // returned. Multiple candidates are ambiguous and the mirror is skipped (the app
        // cache / Graph is consulted instead); never take "the first" or the largest mirror
        // file. Mirror files belong to the user and are only ever read, never deleted here.
        val uniqueNameMatches = keyDir.listFiles()
            ?.filter { entry ->
                !entry.name.startsWith(".") &&
                    entry.isFile &&
                    entry.canRead() &&
                    entry.length() > 0L &&
                    AttachmentNameMatcher.rankForSelection(filename, entry.name).let { rank ->
                        rank == NameMatchRank.R1 || rank == NameMatchRank.R2
                    }
            }
            .orEmpty()
        if (uniqueNameMatches.size > 1) {
            Log.w("OneDriveFileManager", "Local mirror has multiple case/NFC-equivalent candidates; skipping mirror")
            return null
        }
        uniqueNameMatches.singleOrNull()?.let { match ->
            return runCatching {
                OneDrivePathEncoder.ensureWithinDirectory(keyDir, match)
            }.getOrNull()
        }
    }
    return null
}

/**
 * Dual-mode OneDrive attachment resolver & streaming downloader implementing [OneDriveFileService].
 *
 * Resolution order for [ensureCachedAttachment]:
 * 1. Optional read-only local storage mirror (`prefs.localStorageMirrorPath/<KEY>/<filename>`).
 *    A SAF copy is staged into the cache only after [judgeStagedMirrorCopy] finds it sound, and
 *    a local file never displaces a copy that was downloaded from OneDrive unless Zotero's
 *    checksum proves the two equal ([decideMirrorStage]).
 * 2. Existing validated cached PDF inside `files/pdf_cache/<KEY>/<safeFilename>`.
 * 3. Microsoft Graph API two-stage O(1) lookup (`root:/{basePath}/{KEY}/{encodedFilename}`,
 *    with automatic 404 fallback to `:/children` filtering `.zotero-*` / `.DS_Store`),
 *    streaming into a `.part` temp file with live [downloadStates] progress, atomic rename,
 *    DB cache metadata update, and automatic LRU eviction.
 *
 * [PrefetchFileResolver] is the same order for a collection prefetch, minus the `lastOpenedAt`
 * stamp: a prefetched copy is never-opened until the reader really opens it.
 */
class OneDriveFileManager internal constructor(
    private val cacheRootDir: File,
    private val metadataStore: AttachmentCacheMetadataStore,
    private val prefs: AppPreferences,
    private val authService: OneDriveAuthService,
    okHttpClient: OkHttpClient = OkHttpClient(),
    graphBaseUrl: String = OneDriveGraphClient.DEFAULT_GRAPH_BASE_URL,
    private val appContext: Context? = null,
    private val strings: AppStrings,
    /**
     * Where "仍打开" stages a local-folder copy that Zotero's checksum rejects. Deliberately
     * outside `files/pdf_cache/`: such a copy is not cache state and must be invisible to the
     * cache statistics, the LRU order and the "已缓存离线" truth. Tests pass a temporary folder.
     */
    unverifiedCopyDirOverride: File? = null,
    maxConcurrentDownloads: Int = DEFAULT_MAX_CONCURRENT_DOWNLOADS
) : OneDriveFileService, DownloadQuiescer, ScopedDownloadCanceller, AttachmentResolutionProvenance,
    BudgetedPrefetchFileResolver, LocalMirrorAvailabilityProbe, DownloadStateSynchronizer,
    CachedDigestMemoInvalidator, UnverifiedLocalCopyWiper, OrphanPartSweeper, CacheNoticeSource,
    DownloadWaitNoticeSource, NoteImageLocalFileSource, NoteImageInvalidationSource,
    DetachedDownloadFailurePublisher, KeyDownloadQuiescer {

    constructor(
        context: Context,
        database: AppDatabase,
        prefs: AppPreferences,
        authService: OneDriveAuthService,
        okHttpClient: OkHttpClient = OkHttpClient(),
        graphBaseUrl: String = OneDriveGraphClient.DEFAULT_GRAPH_BASE_URL,
        strings: AppStrings
    ) : this(
        cacheRootDir = File((context.applicationContext ?: context).filesDir, OAuthConstants.PDF_CACHE_DIR_NAME),
        metadataStore = RoomAttachmentCacheMetadataStore(database.libraryDao()),
        prefs = prefs,
        authService = authService,
        okHttpClient = okHttpClient,
        graphBaseUrl = graphBaseUrl,
        appContext = context.applicationContext ?: context,
        strings = strings,
        unverifiedCopyDirOverride = OneDriveFileManager.defaultUnverifiedCopyDir(
            (context.applicationContext ?: context).cacheDir
        )
    )

    /** Temporary-copy directory, resolved next to the app cache and never inside `files/pdf_cache/`. */
    private val unverifiedCopyDir: File =
        unverifiedCopyDirOverride
            ?: appContext?.let { defaultUnverifiedCopyDir(it.cacheDir) }
            ?: File(
                cacheRootDir.absoluteFile.parentFile ?: cacheRootDir.absoluteFile,
                UNVERIFIED_LOCAL_COPY_DIR_NAME
            )

    internal val graphClient: OneDriveGraphClient = OneDriveGraphClient(okHttpClient, graphBaseUrl, strings)
    internal var clock: () -> Long = { System.currentTimeMillis() }
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    /** Monotonic clock for the shared gate; tests inject `{ testScheduler.currentTime }`.
     * Separate from [clock] (epoch wall clock for `lastOpenedAt`/mtime only). */
    internal var throttleClock: () -> Long = { System.nanoTime() / 1_000_000L }
    /** Shared 429/503 gate for every Graph metadata/content call of this manager (per instance,
     * never a companion object); the lambda reads [throttleClock] on every check. */
    internal val throttleGate: OneDriveThrottleGate = OneDriveThrottleGate(clock = { throttleClock() })
    internal var cacheLimitProvider: () -> Long = { prefs.cacheLimitBytes }
    internal var unverifiedCopyLister: (File) -> Array<File>? = { it.listFiles() }
    internal var unverifiedCopyDeleter: (File) -> Boolean = { it.delete() }

    /**
     * Test seam for free space on the cache volume, in bytes. `null` leaves the real volume's
     * usable space in charge; a non-null provider lets the download path be tested before the
     * body request without filling a disk.
     */
    internal var availableDiskSpaceProvider: (() -> Long)? = null

    /** SAF access seam; plain JVM tests inject a fake document source. */
    internal var safDocumentAccess: SafMirrorDocumentAccess = DefaultSafMirrorDocumentAccess()

    /** SAF tree seam; non-null replaces ContentResolver provider and is JVM-injectable. */
    internal var safTreeQueryOverride: SafTreeQuery? = null
    private val defaultSafTreeQuery: SafTreeQuery? by lazy { appContext?.let { ContentResolverSafTreeQuery(it) } }
    internal fun activeSafTreeQuery(): SafTreeQuery? = safTreeQueryOverride ?: defaultSafTreeQuery
    internal fun currentSafMirrorScopeIdentity(): SafMirrorScopeIdentity = SafMirrorScopeIdentity(
        prefs.localStorageMirrorPath, prefs.zoteroUserId?.trim().orEmpty(), prefs.cacheGeneration, clearEpoch.get()
    )
    internal fun openSafMirrorScanScope(targetKeys: Collection<String>): SafMirrorScanScopeHandle =
        SafMirrorScanScopeImpl(this, safDocumentAccess, targetKeys.toSet(), strings) { operation, key ->
            ensureOperationActive(operation, key)
        }

    /** Coalescing window for `Downloading` state copies; tests may widen it. */
    internal var progressStateIntervalMs: Long = DEFAULT_PROGRESS_STATE_INTERVAL_MS

    /** Memoized full-file MD5 verifications; exposed for tests to assert repeat hits do not re-read. */
    internal val md5Memo: Md5VerificationMemo = Md5VerificationMemo()

    /** Test hook: invoked on the IO dispatcher right before a full-file digest read starts. */
    internal var onDigestReadStarted: ((File) -> Unit)? = null

    /** Test hook: invoked at the commit points of a completed download, inside the IO section. */
    internal var onDownloadCommitCheckpoint: ((DownloadCommitCheckpoint) -> Unit)? = null

    /**
     * Upper bound for a single `Retry-After` wait on a Graph 429/503 answer. A server-requested
     * wait longer than this is never shortened: the retry is abandoned and the throttled failure
     * surfaces to the user, because re-sending before the server's own deadline only deepens the
     * throttle (see [throttleWaitMillis]). Tests may lower it.
     */
    internal var maxThrottleWaitSeconds: Long = DEFAULT_MAX_THROTTLE_WAIT_SECONDS
        set(value) {
            field = value.coerceAtLeast(1L)
        }

    private val _downloadStates = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
    override val downloadStates: StateFlow<Map<String, DownloadState>> = _downloadStates.asStateFlow()

    private val _noteImageRevision = MutableStateFlow(0L)
    override val noteImageRevision: StateFlow<Long> = _noteImageRevision.asStateFlow()

    /**
     * Signals that local note image bytes or attachment metadata may have changed (cache wipe,
     * eviction, sync, account switch, foreground resume). Only bumps an in-memory revision; it
     * never downloads, syncs or writes anything.
     */
    override fun invalidateNoteImageState() {
        _noteImageRevision.update { it + 1L }
    }

    /**
     * Why a download is currently waiting (Retry-After/backoff) plus the remaining time. This is
     * the additive channel behind "不要只显示 Downloading(0,-1)": the UI can render
     * [DownloadWaitNotice.label] without parsing a `Downloading` state whose numbers mean "unknown".
     * Entries are cleared as soon as the download publishes a terminal state or the wait ends.
     */
    private val _downloadWaitNotices = MutableStateFlow<Map<String, DownloadWaitNotice>>(emptyMap())
    override val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>> =
        _downloadWaitNotices.asStateFlow()

    private val _cacheNotices = MutableStateFlow<List<CacheNotice>>(emptyList())
    override val cacheNotices: StateFlow<List<CacheNotice>> = _cacheNotices.asStateFlow()
    private val nextNoticeId = AtomicLong(1L)

    override fun consumeNotice(id: Long) {
        _cacheNotices.update { current -> current.filterNot { it.id == id } }
    }

    private fun postNotice(attachmentKey: String, kind: CacheNoticeKind) {
        _cacheNotices.update { current ->
            // The same attachment + kind is one pending notice: repeated offline opens of the
            // same stale copy must not stack copies in the queue. Once consumed, a later open may
            // post it again.
            if (current.any { it.attachmentKey == attachmentKey && it.kind == kind }) {
                current
            } else {
                current + CacheNotice(nextNoticeId.getAndIncrement(), attachmentKey, kind)
            }
        }
    }

    /** Last successful resolution per attachment, for prefetch accounting only. */
    private val resolutionSources = ConcurrentHashMap<String, AttachmentResolutionSource>()

    override fun lastResolutionSource(attachmentKey: String): AttachmentResolutionSource? =
        resolutionSources[attachmentKey]

    private val activeDownloads = ConcurrentHashMap<String, ActiveDownloadHandle>()
    private val perKeyLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * Bounded concurrency for OneDrive transfers. Several PDFs may download at once, but not all
     * of them on one connection pool: a download that finds no slot waits for the next release
     * ([awaitDownloadSlot]) instead of a second mutex, so the per-key lock above stays the only
     * serialization point for one attachment.
     */
    private val downloadSlots = Semaphore(maxConcurrentDownloads.coerceAtLeast(1))

    /** Bumped on every released slot; a queued download waits for the next value or a slice. */
    private val slotReleased = MutableStateFlow(0L)

    /**
     * How long a queued download sleeps before it looks at its cancel flags again when no slot was
     * released. Tests stretch it, so that only a release can wake the download.
     */
    internal var downloadSlotWaitSliceMillis: Long = DOWNLOAD_SLOT_WAIT_SLICE_MS

    /**
     * Every resolve/download/SAF-copy call currently running, guarded by [operationLock] together
     * with [clearingAll]. Registration and [beginClear] are serialized so a wipe either sees an
     * operation and cancels it, or rejects it before it can touch `pdf_cache/`.
     */
    private val operationLock = Any()
    private val activeOperations = LinkedHashSet<ActiveOperation>()
    private var clearingAll = false

    /** Monotonic cache-wipe generation; bumped by every wipe/clear entry point. */
    private val clearEpoch = AtomicLong(0L)

    /** Attachment keys currently withheld for per-key cache removal (nesting counts). */
    private val clearingKeys = HashMap<String, Int>()

    /**
     * Registration generation per attachment key, guarded by [operationLock] and advanced inside
     * [registerOperation]. A scoped cancel snapshots the key's generation and only publishes
     * `Idle` while it still matches, so a newer operation that registered and published its own
     * state while the cancel was running is never wiped by the stale cancel.
     */
    private var nextOperationRegistration = 0L

    // Entries are never removed: a missing key must not look like a newer registration to an
    // in-flight scoped cancel. Growth is bounded by the distinct keys touched in a session.
    private val keyRegistrationEpochs = HashMap<String, Long>()

    override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
        resolveCachedAttachment(
            attachment = attachment,
            recordOpen = true,
            protectedAttachmentKeys = emptySet(),
            // Any other entry point (external reader, in-reader switch) keeps the pre-dialog
            // behavior: a copy that contradicts Zotero's checksum is treated as no usable mirror
            // file, and the already-verified app cache or Graph decides.
            surfaceLocalCopyMismatch = false
        )

    /**
     * The reader's primary open. Identical to [ensureCachedAttachment] except that a local-folder
     * copy whose checksum contradicts Zotero's is surfaced as [LocalMirrorCopyMismatchException],
     * so the UI can offer "仍打开" / "改从 OneDrive 重新下载" instead of quietly downloading over
     * the user's chosen local source. A readable app-private copy still wins, because it is
     * already verified local data.
     */
    suspend fun ensureCachedAttachmentForReader(attachment: AttachmentEntity): Result<File> =
        resolveCachedAttachment(
            attachment = attachment,
            recordOpen = true,
            protectedAttachmentKeys = emptySet(),
            surfaceLocalCopyMismatch = true
        )

    override suspend fun ensureCachedForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: Long?
    ): Result<File> = resolveCachedAttachment(
        attachment = attachment,
        recordOpen = false,
        protectedAttachmentKeys = protectedAttachmentKeys,
        // A prefetch has no user in front of it: it keeps falling through to the app cache and
        // Graph exactly as before, and never opens the mismatch dialog.
        surfaceLocalCopyMismatch = false,
        prefetchBudget = prefetchBudget?.let(::PrefetchDownloadBudget)
    )

    override suspend fun ensureCachedForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget
    ): Result<File> = resolveCachedAttachment(
        attachment = attachment,
        recordOpen = false,
        protectedAttachmentKeys = protectedAttachmentKeys,
        // A prefetch has no user in front of it: it keeps falling through to the app cache and
        // Graph exactly as before, and never opens the mismatch dialog.
        surfaceLocalCopyMismatch = false,
        prefetchBudget = prefetchBudget
    )

    /**
     * The reader entry: a resolved file counts as opened, so [recordOpen] stamps `lastOpenedAt`
     * on a mirror hit, a cache hit and a fresh commit. A prefetch passes `false`: it must not look
     * like a read, or its never-opened files would outrank the papers the user really read in the
     * LRU order and in the "已缓存离线" list.
     *
     * [surfaceLocalCopyMismatch] keeps the reader's typed `LocalMirrorCopyMismatchException` from
     * being swallowed: the caller can offer "仍打开" / "改从 OneDrive 重新下载" instead of quietly
     * downloading over the user's chosen local source. With a readable app-private copy the copy
     * still wins, because it is already verified local data.
     */
    private suspend fun resolveCachedAttachment(
        attachment: AttachmentEntity,
        recordOpen: Boolean,
        protectedAttachmentKeys: Set<String>,
        surfaceLocalCopyMismatch: Boolean,
        prefetchBudget: PrefetchDownloadBudget? = null
    ): Result<File> {
        val safeKey = try {
            OneDrivePathEncoder.validateAttachmentKey(attachment.key)
        } catch (e: IllegalArgumentException) {
            val msg = safeDownloadFailureMessage(e, strings)
            updateState(attachment.key, DownloadState.Failed(attachment.key, msg, isNotFound = false))
            return Result.failure(safeDownloadException(e, msg))
        }
        if (!attachment.isPdf()) {
            return Result.failure(UnsupportedAttachmentTypeException(attachment.key))
        }

        // Rejected while a cache wipe / account switch is running: its file or DB pointer could be
        // deleted right after this call returned it to the reader.
        // The caller's Job is linked to the operation: a replaced/cancelled switch coroutine must
        // cancel the blocking Call/read instead of leaving the transfer running.
        val operation = registerOperation(safeKey, currentCoroutineContext()[Job])
            ?: return Result.failure(DownloadCancelledException(safeKey))

        try {
            val keyMutex = perKeyLocks.computeIfAbsent(safeKey) { Mutex() }
            return keyMutex.withLock {
                ensureOperationActive(operation, safeKey)
                withContext(ioDispatcher) {
                    // Mode 1: Optional read-only local storage mirror (e.g. FolderSync / Syncthing)
                    var localMirrorFailure: Throwable? = null
                    var localMirrorMatchFailure: LocalMirrorMatchException? = null
                    val mirrorFile = try {
                        resolveLocalMirrorFile(
                            safeKey = safeKey,
                            attachment = attachment,
                            operation = operation,
                            recordOpen = recordOpen,
                            protectedAttachmentKeys = protectedAttachmentKeys,
                            prefetchBudget = prefetchBudget
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (localFailure: LocalMirrorPermissionRevokedException) {
                        // The configured local source is unusable. An app-private cached copy is
                        // still valid local data, so try it next; Graph is never contacted.
                        localMirrorFailure = localFailure
                        null
                    } catch (localFailure: LocalMirrorUnavailableException) {
                        localMirrorFailure = localFailure
                        null
                    } catch (localFailure: PrefetchBudgetExceededException) {
                        // A staging copy that does not fit the budget is skipped; an existing
                        // app-cache hit may still be reused below.
                        localMirrorFailure = localFailure
                        null
                    } catch (localFailure: LocalMirrorCopyMismatchException) {
                        // The folder holds the attachment, but not the copy Zotero recorded. The
                        // reader entry lets the user decide; a prefetch treats it as "no usable
                        // mirror file" and keeps the old cache-or-Graph fallback.
                        if (surfaceLocalCopyMismatch) localMirrorFailure = localFailure
                        null
                    } catch (localFailure: AttachmentIdentityChangedException) {
                        localMirrorFailure = localFailure
                        null
                    } catch (localFailure: SafeDownloadException) {
                        localMirrorFailure = localFailure
                        null
                    } catch (localMatchFailure: LocalMirrorMatchException) {
                        // The folder refused the match (wrong name, ambiguous, ...). Keep falling
                        // back to the app cache and OneDrive, but remember the refusal so a failed
                        // OneDrive attempt reports the local reason and candidates to the user.
                        localMirrorMatchFailure = localMatchFailure
                        null
                    } catch (_: Throwable) {
                        // No usable mirror file for this attachment (absent or unprovable): the
                        // app cache and Graph decide.
                        null
                    }
                    if (mirrorFile != null && isReadableLocalFile(mirrorFile)) {
                        ensureOperationActive(operation, safeKey)
                        if (recordOpen) {
                            runCatching { metadataStore.updateAttachmentLastOpened(safeKey, clock()) }
                        }
                        ensureOperationActive(operation, safeKey)
                        resolutionSources[safeKey] = AttachmentResolutionSource.MIRROR
                        updateState(
                            safeKey,
                            DownloadState.Cached(safeKey, mirrorFile, mirrorFile.length())
                        )
                        return@withContext Result.success(mirrorFile)
                    }

                    // Mode 2: Existing local app-private cache in files/pdf_cache/
                    val resolution = try {
                        resolveCachedResolution(safeKey, attachment, operation)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        CachedResolution.Miss
                    }

                    // Publishes a cache file as the resolved copy: open time, DB pointer, state.
                    suspend fun openCachedFile(
                        cachedFile: File,
                        resolutionIdentity: AttachmentPublishIdentity
                    ): Result<File> {
                        ensureOperationActive(operation, safeKey)
                        // `0L` tells the store to keep the recorded open time (a prefetch is not a read).
                        val now = if (recordOpen) clock() else 0L
                        val size = cachedFile.length()
                        val currentRead = readRowSafely(metadataStore, safeKey)
                        if (clearEpoch.get() != resolutionIdentity.clearEpoch) {
                            return Result.failure(
                                AttachmentIdentityChangedException(PublishRejectionReason.EPOCH_CHANGED)
                            )
                        }
                        val currentRow = (currentRead as? RowRead.Found)?.row
                        val decision = decidePublish(resolutionIdentity, currentRow, clearEpoch.get())
                        if (decision is AttachmentPublishDecision.Rejected) {
                            return Result.failure(AttachmentIdentityChangedException(decision.reason))
                        }
                        var pointerWritten = false
                        if (resolutionIdentity.expectedLocalCachePath == cachedFile.absolutePath) {
                            if (recordOpen) {
                                runCatching { metadataStore.updateAttachmentLastOpened(safeKey, now) }
                            }
                        } else {
                            val pointerRows = metadataStore.updateAttachmentCacheIfIdentityMatches(
                                attachmentKey = safeKey,
                                localCachePath = cachedFile.absolutePath,
                                remoteETag = resolutionIdentity.expectedRemoteETag,
                                cachedSizeBytes = size,
                                lastOpenedAt = now,
                                expectedVersion = resolutionIdentity.expectedVersion,
                                expectedFilename = resolutionIdentity.expectedFilename,
                                expectedMd5 = resolutionIdentity.expectedMd5
                            )
                            if (pointerRows != 1) {
                                val reason = if (pointerRows > 1) {
                                    PublishRejectionReason.UNEXPECTED_ROW_COUNT
                                } else {
                                    rejectionReasonAfterFailedUpdate(safeKey, resolutionIdentity)
                                }
                                return Result.failure(AttachmentIdentityChangedException(reason))
                            }
                            pointerWritten = true
                            runCatching {
                                attachment.parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
                            }
                        }
                        if (operation.isCancelled) {
                            if (pointerWritten) {
                                withContext(NonCancellable) {
                                    rollbackCommittedCachePointer(
                                        safeKey = safeKey,
                                        committedPath = cachedFile.absolutePath,
                                        parentItemKey = attachment.parentItemKey
                                    )
                                }
                            }
                            throw DownloadCancelledException(safeKey)
                        }
                        if (clearEpoch.get() != resolutionIdentity.clearEpoch) {
                            if (pointerWritten) {
                                withContext(NonCancellable) {
                                    rollbackCommittedCachePointer(
                                        safeKey = safeKey,
                                        committedPath = cachedFile.absolutePath,
                                        parentItemKey = attachment.parentItemKey
                                    )
                                }
                            }
                            return Result.failure(
                                AttachmentIdentityChangedException(PublishRejectionReason.EPOCH_CHANGED)
                            )
                        }
                        updateState(safeKey, DownloadState.Cached(safeKey, cachedFile, size))
                        resolutionSources[safeKey] = AttachmentResolutionSource.CACHE
                        return Result.success(cachedFile)
                    }

                    if (resolution is CachedResolution.Hit) {
                        return@withContext openCachedFile(resolution.file, resolution.identity)
                    }

                    // Mode 2 produced no usable file. If the configured local folder was the
                    // unusable source, surface that recoverable error instead of silently
                    // downloading from Graph (invariant: revoked local permission => 0 Graph calls).
                    localMirrorFailure?.let { failure ->
                        updateState(safeKey, DownloadState.Idle)
                        return@withContext Result.failure(failure)
                    }

                    // Mode 3: On-demand download from OneDrive Graph API. A copy that contradicts
                    // Zotero's MD5 was not deleted above: the download replaces it atomically on
                    // success, and when the download fails that copy is opened instead.
                    val downloaded = downloadFromOneDriveLocked(
                        safeKey = safeKey,
                        attachment = attachment,
                        operation = operation,
                        recordOpen = recordOpen,
                        protectedAttachmentKeys = protectedAttachmentKeys,
                        prefetchBudget = prefetchBudget
                    )
                    val stale = resolution as? CachedResolution.Stale
                    val failure = downloaded.exceptionOrNull()
                    if (stale != null && failure != null &&
                        failure !is DownloadCancelledException && failure !is CancellationException &&
                        failure !is PrefetchBudgetExceededException &&
                        failure !is AttachmentIdentityChangedException &&
                        !operation.isCancelled && isReadableLocalFile(stale.file)
                    ) {
                        val opened = openCachedFile(stale.file, stale.identity)
                        // A prefetch opens nothing, so it has nobody to tell.
                        if (opened.isSuccess && recordOpen) {
                            postNotice(safeKey, CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY)
                        }
                        opened
                    } else {
                        val localMatchFailure = localMirrorMatchFailure
                        if (localMatchFailure != null &&
                            failure != null &&
                            failure !is DownloadCancelledException &&
                            failure !is CancellationException &&
                            failure !is PrefetchBudgetExceededException &&
                            failure !is AttachmentIdentityChangedException &&
                            !operation.isCancelled
                        ) {
                            // OneDrive failed after the local folder refused the match: return
                            // the typed local refusal with its candidates and keep the OneDrive
                            // failure for diagnostics.
                            localMatchFailure.addSuppressed(failure)
                            val message = SecretRedactor.redactText(
                                OneDriveGraphClient.matchFailureMessage(
                                    reason = localMatchFailure.reason,
                                    isPdf = localMatchFailure.isPdf,
                                    candidateNames = localMatchFailure.candidateNames,
                                    strings = strings
                                )
                            )
                            val isNotFound =
                                (downloadStates.value[safeKey] as? DownloadState.Failed)?.isNotFound
                                    ?: false
                            updateState(
                                safeKey,
                                DownloadState.Failed(safeKey, message, isNotFound = isNotFound)
                            )
                            Result.failure(localMatchFailure)
                        } else {
                            downloaded
                        }
                    }
                }
            }
        } finally {
            unregisterOperation(operation)
        }
    }

    /**
     * Resolves [attachment] from the configured local folder only. Never contacts Graph.
     *
     * Used when no OneDrive source exists (folder-only setups) and for "重新读取" on a local
     * source. A missing/revoked folder is reported as a typed failure so the caller can route the
     * user back to the folder picker instead of the OneDrive sign-in flow.
     */
    suspend fun ensureLocalMirrorAttachment(attachment: AttachmentEntity): Result<File> =
        resolveLocalMirrorAttachment(
            attachment = attachment,
            recordOpen = true,
            // The staging commit protects its own key; a reader open has no other PDF to protect.
            protectedAttachmentKeys = emptySet()
        )

    override suspend fun ensureLocalMirrorForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>
    ): Result<File> = resolveLocalMirrorAttachment(
        attachment = attachment,
        recordOpen = false,
        protectedAttachmentKeys = protectedAttachmentKeys
    )

    override suspend fun ensureLocalMirrorForPrefetch(
        attachment: AttachmentEntity,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget
    ): Result<File> = resolveLocalMirrorAttachment(
        attachment = attachment,
        recordOpen = false,
        protectedAttachmentKeys = protectedAttachmentKeys,
        prefetchBudget = prefetchBudget
    )

    override suspend fun hasLocalMirrorCopyForPrefetch(attachment: AttachmentEntity): Boolean {
        val safeKey = runCatching {
            OneDrivePathEncoder.validateAttachmentKey(attachment.key)
        }.getOrNull() ?: return false
        if (!attachment.isPdf()) return false
        val mirrorPath = prefs.localStorageMirrorPath.trim()
        if (mirrorPath.isEmpty()) return false
        if (!mirrorPath.startsWith("content://", ignoreCase = true)) {
            val root = File(mirrorPath)
            if (!root.exists() || !root.isDirectory || !root.canRead()) {
                throw LocalMirrorUnavailableException(mirrorPath, strings)
            }
            return locateDirectMirrorFile(root, safeKey, attachment) != null
        }
        if (!safDocumentAccess.isAvailable) return false
        return try {
            safDocumentAccess.selectDocument(
                safeKey = safeKey,
                attachment = attachment,
                treeUriString = mirrorPath,
                operation = null
            ) != null
        } catch (_: LocalMirrorPermissionRevokedException) {
            false
        } catch (_: LocalMirrorUnavailableException) {
            false
        }
    }

    /**
     * Resolves [attachment] from the configured local folder only. Never contacts Graph.
     *
     * Used when no OneDrive source exists (folder-only setups) and for "重新读取" on a local
     * source. A missing/revoked folder is reported as a typed failure so the caller can route the
     * user back to the folder picker instead of the OneDrive sign-in flow.
     */
    private suspend fun resolveLocalMirrorAttachment(
        attachment: AttachmentEntity,
        recordOpen: Boolean,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget? = null
    ): Result<File> {
        val safeKey = try {
            OneDrivePathEncoder.validateAttachmentKey(attachment.key)
        } catch (e: IllegalArgumentException) {
            val msg = safeDownloadFailureMessage(e, strings)
            updateState(attachment.key, DownloadState.Idle)
            return Result.failure(safeDownloadException(e, msg))
        }
        if (!attachment.isPdf()) {
            return Result.failure(UnsupportedAttachmentTypeException(attachment.key))
        }
        // The caller's Job is linked to the operation: a replaced/cancelled switch coroutine must
        // cancel the blocking Call/read instead of leaving the transfer running.
        val operation = registerOperation(safeKey, currentCoroutineContext()[Job])
            ?: return Result.failure(DownloadCancelledException(safeKey))
        try {
            val keyMutex = perKeyLocks.computeIfAbsent(safeKey) { Mutex() }
            return keyMutex.withLock {
                ensureOperationActive(operation, safeKey)
                withContext(ioDispatcher) {
                    var localFailure: Throwable? = null
                    val mirrorFile = try {
                        resolveLocalMirrorFile(
                            safeKey = safeKey,
                            attachment = attachment,
                            operation = operation,
                            recordOpen = recordOpen,
                            protectedAttachmentKeys = protectedAttachmentKeys,
                            prefetchBudget = prefetchBudget
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (localFailureCaught: LocalMirrorPermissionRevokedException) {
                        localFailure = localFailureCaught
                        null
                    } catch (localFailureCaught: LocalMirrorUnavailableException) {
                        localFailure = localFailureCaught
                        null
                    } catch (localFailureCaught: PrefetchBudgetExceededException) {
                        // An existing app-cache hit is reused below; otherwise the skip surfaces.
                        localFailure = localFailureCaught
                        null
                    } catch (localFailureCaught: LocalMirrorMatchException) {
                        // Local-only mode has no Graph fallback: surface the exact refusal and the
                        // actual candidate names instead of "no file found".
                        localFailure = localFailureCaught
                        null
                    } catch (localFailureCaught: LocalMirrorCopyMismatchException) {
                        // Likewise: the file is there but contradicts Zotero's checksum. Saying
                        // "not found" would send the user looking for a file that exists.
                        localFailure = localFailureCaught
                        null
                    } catch (localFailureCaught: AttachmentIdentityChangedException) {
                        localFailure = localFailureCaught
                        null
                    } catch (localFailureCaught: SafeDownloadException) {
                        localFailure = localFailureCaught
                        null
                    } catch (_: Throwable) {
                        null
                    }
                    if (mirrorFile != null && isReadableLocalFile(mirrorFile)) {
                        ensureOperationActive(operation, safeKey)
                        resolutionSources[safeKey] = AttachmentResolutionSource.MIRROR
                        updateState(
                            safeKey,
                            DownloadState.Cached(safeKey, mirrorFile, mirrorFile.length())
                        )
                        return@withContext Result.success(mirrorFile)
                    }

                    // A previously staged app-private copy is still local data. Reuse it before
                    // reporting a folder problem; this path never reaches Graph.
                    val cachedResolution = try {
                        resolveCachedResolution(safeKey, attachment, operation)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        CachedResolution.Miss
                    }
                    val cachedHit = cachedResolution as? CachedResolution.Hit
                    if (cachedHit != null && isReadableLocalFile(cachedHit.file)) {
                        ensureOperationActive(operation, safeKey)
                        val cachedFile = cachedHit.file
                        val mirrorIdentity = cachedHit.identity
                        // B-04-2 / W1E-C2-N2: quick reject on the latest row BEFORE any reuse/skip decision
                        // (including the "pointer already equals cachedFile" branch). Once identity or epoch
                        // moved on, cached bytes are never returned; RowRead.Failed counts as MISSING_ROW.
                        val freshRead = readRowSafely(metadataStore, safeKey)
                        val freshRow = (freshRead as? RowRead.Found)?.row
                        val mirrorDecision = decidePublish(mirrorIdentity, freshRow, clearEpoch.get())
                        if (mirrorDecision is AttachmentPublishDecision.Rejected) {
                            updateState(safeKey, DownloadState.Idle)
                            return@withContext Result.failure(
                                AttachmentIdentityChangedException(mirrorDecision.reason)
                            )
                        }
                        val now = if (recordOpen) clock() else 0L
                        var mirrorPointerWritten = false
                        if (mirrorIdentity.expectedLocalCachePath != cachedFile.absolutePath) {
                            val mirrorRows = metadataStore.updateAttachmentCacheIfIdentityMatches(
                                attachmentKey = safeKey,
                                localCachePath = cachedFile.absolutePath,
                                remoteETag = mirrorIdentity.expectedRemoteETag,
                                cachedSizeBytes = cachedFile.length(),
                                lastOpenedAt = now,
                                expectedVersion = mirrorIdentity.expectedVersion,
                                expectedFilename = mirrorIdentity.expectedFilename,
                                expectedMd5 = mirrorIdentity.expectedMd5
                            )
                            if (mirrorRows != 1) {
                                val reason = if (mirrorRows > 1) {
                                    PublishRejectionReason.UNEXPECTED_ROW_COUNT
                                } else {
                                    rejectionReasonAfterFailedUpdate(safeKey, mirrorIdentity)
                                }
                                updateState(safeKey, DownloadState.Idle)
                                return@withContext Result.failure(AttachmentIdentityChangedException(reason))
                            }
                            mirrorPointerWritten = true
                            runCatching {
                                attachment.parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
                            }
                        } else if (recordOpen) {
                            runCatching { metadataStore.updateAttachmentLastOpened(safeKey, now) }
                        }
                        if (operation.isCancelled) {
                            if (mirrorPointerWritten) {
                                withContext(NonCancellable) {
                                    rollbackCommittedCachePointer(safeKey, cachedFile.absolutePath, attachment.parentItemKey)
                                }
                            }
                            throw DownloadCancelledException(safeKey)
                        }
                        if (clearEpoch.get() != mirrorIdentity.clearEpoch) {
                            if (mirrorPointerWritten) {
                                withContext(NonCancellable) {
                                    rollbackCommittedCachePointer(safeKey, cachedFile.absolutePath, attachment.parentItemKey)
                                }
                            }
                            updateState(safeKey, DownloadState.Idle)
                            return@withContext Result.failure(
                                AttachmentIdentityChangedException(PublishRejectionReason.EPOCH_CHANGED)
                            )
                        }
                        resolutionSources[safeKey] = AttachmentResolutionSource.CACHE
                        updateState(safeKey, DownloadState.Cached(safeKey, cachedFile, cachedFile.length()))
                        return@withContext Result.success(cachedFile)
                    }

                    updateState(safeKey, DownloadState.Idle)
                    Result.failure(
                        localFailure ?: LocalMirrorAttachmentMissingException(
                            prefs.localStorageMirrorPath,
                            strings
                        )
                    )
                }
            }
        } finally {
            unregisterOperation(operation)
        }
    }

    /**
     * Serves the local-folder copy of [attachment] for the reader's "仍打开", even though Zotero's
     * checksum says it is not the recorded copy.
     *
     * A SAF document is copied into [unverifiedCopyDir], outside `files/pdf_cache/`. A directly
     * readable folder is read where it is; copying it would only duplicate the user's own file.
     * The copy is never cache state: no metadata path/eTag is written, no LRU eviction or cache
     * statistics see it, and the ordinary open path never looks here, so the next open verifies
     * the folder again. Every call re-copies the document, so an older "仍打开" copy cannot be
     * served in place of a file the user just changed.
     */
    suspend fun openUnverifiedLocalCopy(attachment: AttachmentEntity): Result<File> {
        val safeKey = try {
            OneDrivePathEncoder.validateAttachmentKey(attachment.key)
        } catch (e: IllegalArgumentException) {
            val msg = safeDownloadFailureMessage(e, strings)
            return Result.failure(safeDownloadException(e, msg))
        }
        val mirrorPath = prefs.localStorageMirrorPath
        if (mirrorPath.isBlank()) {
            return Result.failure(LocalMirrorAttachmentMissingException(mirrorPath, strings))
        }
        if (!mirrorPath.startsWith("content://", ignoreCase = true)) {
            return try {
                withContext(ioDispatcher) {
                    resolveDirectMirrorFile(
                        mirrorPath = mirrorPath,
                        safeKey = safeKey,
                        attachment = attachment
                    )?.let { Result.success(it) }
                        ?: Result.failure(LocalMirrorAttachmentMissingException(mirrorPath, strings))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

        if (!safDocumentAccess.isAvailable) {
            return Result.failure(LocalMirrorUnavailableException(mirrorPath, strings))
        }
        return try {
            withContext(ioDispatcher) {
                currentCoroutineContext().ensureActive()
                val selected = safDocumentAccess.selectDocument(
                    safeKey = safeKey,
                    attachment = attachment,
                    treeUriString = mirrorPath,
                    // No cache operation is registered for this copy: it writes nothing that a
                    // cache wipe must roll back, and the reader request's Job cancels it.
                    operation = null
                ) ?: return@withContext Result.failure(
                    LocalMirrorAttachmentMissingException(mirrorPath, strings)
                )
                val document = safDocumentAccess.revalidateDocument(safeKey, attachment, mirrorPath, selected, null)
                    ?: return@withContext Result.failure(LocalMirrorAttachmentMissingException(mirrorPath, strings))
                stageUnverifiedLocalCopy(
                    safeKey = safeKey,
                    filename = document.displayName.ifBlank { attachment.filename },
                    isPdf = attachment.isPdf(),
                    openStream = {
                        safDocumentAccess.openStream(mirrorPath, document)
                    }
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * Deletes the "仍打开" copies under [unverifiedCopyDir]. Called by [PdfCacheManager] during a
     * cache wipe, so these files do not outlive "清除全部数据" just because they are not cache
     * state. The directory itself is removed too; the next "仍打开" recreates it.
     */
    override suspend fun clearUnverifiedLocalCopies(): Int {
        val report = clearUnverifiedLocalCopiesWithReport()
        if (!report.isComplete) throw PdfCacheClearIncompleteException(report)
        return report.deletedFileCount
    }
    override suspend fun clearUnverifiedLocalCopiesWithReport(): PdfCacheClearReport = withContext(ioDispatcher) {
        val root = unverifiedCopyDir
        if (!root.exists() && !Files.isSymbolicLink(root.toPath())) return@withContext PdfCacheClearReport()
        deleteRecursivelyCountingRegularFiles(root, unverifiedCopyLister, unverifiedCopyDeleter, countsAsCachedFile = { true })
    }

    override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> {
        val safeKey = try {
            OneDrivePathEncoder.validateAttachmentKey(attachment.key)
        } catch (e: IllegalArgumentException) {
            val msg = safeDownloadFailureMessage(e, strings)
            updateState(attachment.key, DownloadState.Failed(attachment.key, msg, isNotFound = false))
            return Result.failure(safeDownloadException(e, msg))
        }
        if (!attachment.isPdf()) {
            return Result.failure(UnsupportedAttachmentTypeException(attachment.key))
        }

        // Cancel anything still running for this key before joining the per-key mutex. Registration
        // happens afterwards so this call does not cancel itself.
        cancelDownload(safeKey)
        // The caller's Job is linked to the operation: a replaced/cancelled switch coroutine must
        // cancel the blocking Call/read instead of leaving the transfer running.
        val operation = registerOperation(safeKey, currentCoroutineContext()[Job])
            ?: return Result.failure(DownloadCancelledException(safeKey))

        try {
            val keyMutex = perKeyLocks.computeIfAbsent(safeKey) { Mutex() }
            return keyMutex.withLock {
                ensureOperationActive(operation, safeKey)
                withContext(ioDispatcher) {
                    downloadFromOneDriveLocked(
                        safeKey = safeKey,
                        attachment = attachment,
                        operation = operation,
                        recordOpen = true,
                        protectedAttachmentKeys = emptySet()
                    ).onSuccess { resolutionSources[safeKey] = AttachmentResolutionSource.DOWNLOAD }
                }
            }
        } finally {
            unregisterOperation(operation)
        }
    }

    override fun cancelDownload(attachmentKey: String) {
        val safeKey = normalizeCancelKey(attachmentKey)

        val handle = activeDownloads.remove(safeKey)
        handle?.cancel()

        val operations = synchronized(operationLock) {
            activeOperations.filter { it.attachmentKey == safeKey }
        }
        operations.forEach { it.cancel() }

        // Always reset the published state. When no operation is running this also removes a stale
        // `Cached` entry whose file was deleted outside the app; when one was running it hides the
        // aborted progress. `ensureCachedAttachment` republishes `Cached` after re-probing the file.
        updateState(safeKey, DownloadState.Idle)
        if (handle != null || operations.isNotEmpty()) {
            Log.d(TAG, "Cancelled OneDrive download")
        }
    }

    override fun cancelOperation(attachmentKey: String, ownerJob: Job): Boolean {
        val safeKey = normalizeCancelKey(attachmentKey)
        val snapshot = synchronized(operationLock) {
            val keyOperations = activeOperations.filter { it.attachmentKey == safeKey }
            val matching = keyOperations.filter { it.ownerJob === ownerJob }
            scopedCancelSnapshot(safeKey, keyOperations, matching)
        }
        if (snapshot.targets.isEmpty()) return false
        cancelScopedOperations(safeKey, snapshot)
        publishScopedIdleIfStillOwned(safeKey, snapshot)
        return true
    }

    override fun cancelActiveDownload(attachmentKey: String): Boolean {
        val safeKey = normalizeCancelKey(attachmentKey)
        val handle = activeDownloads[safeKey]
        val snapshot = synchronized(operationLock) {
            val keyOperations = activeOperations.filter { it.attachmentKey == safeKey }
            val matching = if (handle == null) {
                emptyList()
            } else {
                keyOperations.filter { it.currentDownloadHandle() === handle }
            }
            scopedCancelSnapshot(safeKey, keyOperations, matching)
        }
        if (snapshot.targets.isNotEmpty()) {
            cancelScopedOperations(safeKey, snapshot)
            publishScopedIdleIfStillOwned(safeKey, snapshot)
            return true
        }
        if (handle == null) return false
        // The handle was published just before the operation attached it; stopping the handle still
        // aborts the transfer without touching other queued operations for the key.
        activeDownloads.remove(safeKey, handle)
        handle.cancel()
        publishScopedIdleIfStillOwned(safeKey, snapshot)
        Log.d(TAG, "Cancelled active OneDrive transfer")
        return true
    }

    override fun cancelOperationsOwnedBy(ownerJob: Job): Int {
        val snapshots = synchronized(operationLock) {
            activeOperations.toList().groupBy { it.attachmentKey }.mapNotNull { (safeKey, keyOperations) ->
                val targets = keyOperations.filter { operationOwnedBy(it.ownerJob, ownerJob) }
                if (targets.isEmpty()) {
                    null
                } else {
                    safeKey to scopedCancelSnapshot(safeKey, keyOperations, targets)
                }
            }
        }
        var cancelledCount = 0
        snapshots.forEach { (safeKey, snapshot) ->
            cancelScopedOperations(safeKey, snapshot)
            publishScopedIdleIfStillOwned(safeKey, snapshot)
            cancelledCount += snapshot.targets.size
        }
        return cancelledCount
    }

    private fun normalizeCancelKey(attachmentKey: String): String = runCatching {
        OneDrivePathEncoder.validateAttachmentKey(attachmentKey)
    }.getOrDefault(attachmentKey.trim())

    /** True when [operationJob] is [ownerJob] itself or a structured coroutine child of it. */
    private fun operationOwnedBy(operationJob: Job?, ownerJob: Job): Boolean {
        if (operationJob == null) return false
        if (operationJob === ownerJob) return true
        val pending = ArrayDeque<Job>()
        pending.addLast(ownerJob)
        while (pending.isNotEmpty()) {
            val current = pending.removeLast()
            if (current === operationJob) return true
            current.children.forEach { child -> pending.addLast(child) }
        }
        return false
    }

    /** What a scoped cancel needs to remember from its single registry snapshot. */
    private data class ScopedCancelSnapshot(
        val targets: List<ActiveOperation>,
        val hasOtherOperations: Boolean,
        val registrationEpoch: Long
    )

    /** Caller must hold [operationLock]. */
    private fun scopedCancelSnapshot(
        safeKey: String,
        keyOperations: List<ActiveOperation>,
        targets: List<ActiveOperation>
    ): ScopedCancelSnapshot = ScopedCancelSnapshot(
        targets = targets,
        hasOtherOperations = keyOperations.any { it !in targets },
        registrationEpoch = keyRegistrationEpochs[safeKey] ?: 0L
    )

    /**
     * Cancels only [ScopedCancelSnapshot.targets] for [safeKey]. The transfer handle is dropped
     * only when it belongs to a cancelled target. `Idle` is published afterwards by
     * [publishScopedIdleIfStillOwned] so cancellation callbacks cannot race it back to Idle.
     */
    private fun cancelScopedOperations(
        safeKey: String,
        snapshot: ScopedCancelSnapshot
    ) {
        val targetHandles = snapshot.targets.mapNotNull { it.currentDownloadHandle() }.distinct()
        snapshot.targets.forEach { it.cancel() }
        targetHandles.forEach { handle -> activeDownloads.remove(safeKey, handle) }
        Log.d(TAG, "Cancelled scoped OneDrive download")
    }

    /**
     * Publishes `Idle` for the scoped cancel that took [snapshot], unless another operation still
     * owned the key at snapshot time or a newer operation registered for the key since. The epoch
     * check and the state write share [operationLock] with [registerOperation], so a registration
     * either advances the epoch before this check (and this cancel skips `Idle`) or publishes its
     * state after it.
     */
    private fun publishScopedIdleIfStillOwned(safeKey: String, snapshot: ScopedCancelSnapshot) {
        if (snapshot.hasOtherOperations) return
        synchronized(operationLock) {
            if ((keyRegistrationEpochs[safeKey] ?: 0L) != snapshot.registrationEpoch) return
            updateState(safeKey, DownloadState.Idle)
        }
    }

    // -------------------------------------------------------------------------
    // DownloadStateSynchronizer (cache truthfulness)
    // -------------------------------------------------------------------------

    /**
     * Drops `Cached` states for files that no longer exist. [attachmentKeys] comes from a cache
     * operation that just deleted files; a key whose file still reads (e.g. re-downloaded
     * concurrently) keeps its state.
     */
    override fun invalidateCachedStates(attachmentKeys: Collection<String>) {
        if (attachmentKeys.isEmpty()) return
        val keys = attachmentKeys.toSet()
        _downloadStates.update { current ->
            val stale = current.filter { (key, state) ->
                key in keys && state is DownloadState.Cached && !isReadableLocalFile(state.localFile)
            }.keys
            if (stale.isEmpty()) current else current - stale
        }
    }

    /** Re-probes every `Cached` entry; called from an IO context by the ViewModel. */
    override fun dropUnreadableCachedStates() {
        val stale = _downloadStates.value.filter { (_, state) ->
            state is DownloadState.Cached && !isReadableLocalFile(state.localFile)
        }.keys
        if (stale.isNotEmpty()) {
            _downloadStates.update { current -> current - stale }
        }
    }

    /** Applies an offline-truth scan result without re-probing files. */
    override fun dropCachedStates(unreadableStates: Collection<DownloadState.Cached>) {
        if (unreadableStates.isEmpty()) return
        _downloadStates.update { current -> dropCachedStatesFrom(current, unreadableStates) }
    }

    /**
     * Only an idle key takes the failure. An operation still running for it (a prefetch, an
     * external open, a re-download) owns its card until it finishes, and a copy that is
     * downloading or already cached is not overwritten by a result that arrived late. The check
     * and the write share [operationLock] with [registerOperation], so an operation that
     * registers afterwards publishes its own state after this one.
     */
    override fun publishDetachedFailure(attachmentKey: String, error: Throwable) {
        val safeKey = normalizeCancelKey(attachmentKey)
        val message = SecretRedactor.redactText(safeDownloadFailureMessage(error, strings))
        synchronized(operationLock) {
            if (activeOperations.any { it.attachmentKey == safeKey }) return
            when (_downloadStates.value[safeKey]) {
                is DownloadState.Downloading, is DownloadState.Cached -> return
                else -> Unit
            }
            updateState(
                safeKey,
                DownloadState.Failed(
                    safeKey,
                    message,
                    isNotFound = error is SafeAttachmentNotFoundException
                )
            )
        }
    }

    // -------------------------------------------------------------------------
    // DownloadQuiescer (clear-all / cache wipe coordination)
    // -------------------------------------------------------------------------

    override fun beginClear() {
        synchronized(operationLock) {
            clearingAll = true
        }
        clearEpoch.incrementAndGet()
        // Cancel outside the registry lock: handle.cancel() takes its own lock and touches files.
        cancelAllDownloads()
    }

    override fun endClear() {
        synchronized(operationLock) {
            clearingAll = false
        }
    }

    override fun cancelAllDownloads() {
        clearEpoch.incrementAndGet()
        activeOperationsSnapshot().forEach { it.cancelForCacheWipe() }
        cancelRegisteredDownloads(activeDownloads.values)
    }

    override fun beginKeyClear(attachmentKey: String) {
        val safeKey = normalizeCancelKey(attachmentKey)
        synchronized(operationLock) {
            clearingKeys[safeKey] = (clearingKeys[safeKey] ?: 0) + 1
        }
        clearEpoch.incrementAndGet()
        cancelKeyDownloadsForCacheWipe(safeKey)
    }

    override fun endKeyClear(attachmentKey: String) {
        val safeKey = normalizeCancelKey(attachmentKey)
        synchronized(operationLock) {
            val depth = (clearingKeys[safeKey] ?: 1) - 1
            if (depth <= 0) clearingKeys.remove(safeKey) else clearingKeys[safeKey] = depth
        }
    }

    override fun cancelKeyDownloadsForCacheWipe(attachmentKey: String) {
        clearEpoch.incrementAndGet()
        val safeKey = normalizeCancelKey(attachmentKey)
        val operations = synchronized(operationLock) {
            activeOperations.filter { it.attachmentKey == safeKey }
        }
        operations.forEach { it.cancelForCacheWipe() }
        val handle = activeDownloads[safeKey]
        handle?.cancel()
        if (handle != null || operations.isNotEmpty()) {
            updateState(safeKey, DownloadState.Idle)
            Log.d(TAG, "Cancelled OneDrive download for cache removal")
        }
    }

    override suspend fun cancelAllDownloadsAndAwait(timeoutMillis: Long): Boolean {
        cancelAllDownloads()
        return awaitDownloadsIdle(timeoutMillis)
    }

    override suspend fun awaitDownloadIdle(attachmentKey: String, timeoutMillis: Long): Boolean {
        val safeKey = runCatching {
            OneDrivePathEncoder.validateAttachmentKey(attachmentKey)
        }.getOrDefault(attachmentKey.trim())
        return withTimeoutOrNull(timeoutMillis) {
            while (true) {
                val pending = synchronized(operationLock) {
                    activeOperations.filter { it.attachmentKey == safeKey }
                }
                if (pending.isEmpty()) break
                // done completes even when the coroutine exits through cancellation.
                pending.forEach { it.done.await() }
            }
            true
        } ?: false
    }

    /**
     * Waits until no download or SAF copy is running. Returns `false` on timeout so the caller can
     * still wipe, log the residual keys and rely on each operation's own cancellation checks before
     * it writes cache metadata.
     */
    suspend fun awaitDownloadsIdle(timeoutMillis: Long = DEFAULT_DOWNLOAD_QUIESCE_TIMEOUT_MS): Boolean =
        withTimeoutOrNull(timeoutMillis) {
            while (true) {
                val pending = activeOperationsSnapshot()
                if (pending.isEmpty()) break
                pending.forEach { it.done.await() }
            }
            true
        } ?: false

    override fun activeOperationKeys(): List<String> =
        activeOperationsSnapshot().map { it.attachmentKey }.distinct()

    /**
     * Registers one resolve/download call. When [job] is cancelled, the operation is cancelled too:
     * a replaced reader-switch coroutine cannot interrupt `Call.execute()` or a blocking SAF read
     * by itself, so without this the abandoned transfer keeps holding its HTTP connection and file
     * handle until the server finishes a payload nobody will read. [ActiveOperation.cancel] cancels
     * the attached OkHttp [Call] and removes the `.part` file.
     *
     * The watcher must observe the *cancellation*, not the job's completion: a completion handler
     * only runs after the blocked body returned, i.e. exactly too late.
     */
    private fun registerOperation(attachmentKey: String, job: Job?): ActiveOperation? =
        synchronized(operationLock) {
            if (clearingAll || clearingKeys.containsKey(attachmentKey)) {
                null
            } else {
                ActiveOperation(attachmentKey, job).also { operation ->
                    activeOperations.add(operation)
                    keyRegistrationEpochs[attachmentKey] = ++nextOperationRegistration
                    job?.let { watchJobCancellation(it, operation) }
                }
            }
        }

    private fun watchJobCancellation(job: Job, operation: ActiveOperation) {
        if (!job.isActive) {
            operation.cancel()
            return
        }
        // A coroutine child of the caller's job: cancellation resumes `await()` with a
        // CancellationException, whose catch cancels the blocking Call. `Dispatchers.Default`
        // keeps the watcher off the caller's (possibly blocked) dispatcher thread.
        CoroutineScope(job + Dispatchers.Default).launch {
            try {
                operation.done.await()
            } catch (ce: CancellationException) {
                operation.cancel()
                throw ce
            }
        }
    }

    private fun unregisterOperation(operation: ActiveOperation) {
        synchronized(operationLock) { activeOperations.remove(operation) }
        operation.finish()
    }

    private fun activeOperationsSnapshot(): List<ActiveOperation> =
        synchronized(operationLock) { activeOperations.toList() }

    private fun ensureOperationActive(operation: ActiveOperation?, safeKey: String) {
        if (operation?.isCancelled == true ||
            operation?.currentDownloadHandle()?.isCancelled == true
        ) {
            throw DownloadCancelledException(safeKey)
        }
    }

    /**
     * Deletes stale `.part` files inside this attachment's own cache directory only. User mirror
     * files live outside `files/pdf_cache/` and are never touched; [livePartFiles] protects a
     * staging file that belongs to an operation still unwinding.
     */
    private fun cleanupOrphanPartFiles(safeKey: String, livePartFiles: Set<File>) {
        val keyDir = runCatching {
            OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, safeKey)
        }.getOrNull() ?: return
        val livePaths = livePartFiles.mapTo(HashSet()) { it.absolutePath }
        val now = clock()
        keyDir.listFiles()?.forEach { file ->
            if (Files.isSymbolicLink(file.toPath()) || !file.isFile) return@forEach
            val live = file.absolutePath in livePaths
            // A freshly created staging file may belong to a download that started after our
            // snapshot; only reap leftovers old enough to be from a dead process.
            if (!isOrphanPartFile(file.name, now - file.lastModified(), live)) return@forEach
            cleanupFileQuietly(file)
        }
    }

    /**
     * Reaps every `.part` leftover of a dead process under [cacheRootDir], across all attachment
     * directories. An attachment with an operation still running is skipped whole: its staging file
     * is live whatever its age. Anything outside `files/pdf_cache/` is never touched, and a failure
     * on one directory or file only skips that entry.
     */
    override suspend fun sweepOrphanPartFiles(): Int = withContext(ioDispatcher) {
        val liveKeys = activeOperationsSnapshot().mapTo(HashSet()) { it.attachmentKey }
        val now = clock()
        var deleted = 0
        val entries = runCatching { cacheRootDir.listFiles() }.getOrNull().orEmpty()
        for (entry in entries) {
            if (entry.name in liveKeys) continue
            runCatching {
                val attachmentDir = OneDrivePathEncoder.canonicalKeyDirectory(
                    cacheRootDir,
                    entry.name
                )
                for (candidate in attachmentDir.listFiles().orEmpty()) {
                    runCatching {
                        if (Files.isSymbolicLink(candidate.toPath())) return@runCatching
                        val file = OneDrivePathEncoder.ensureWithinDirectory(attachmentDir, candidate)
                        if (!file.isFile) return@runCatching
                        if (!isOrphanPartFile(file.name, now - file.lastModified(), live = false)) {
                            return@runCatching
                        }
                        if (file.delete()) deleted++
                    }
                }
            }
        }
        deleted
    }

    /**
     * Undo a cache-pointer write that raced a clear/cancel. Only clears the row when it still points
     * at the file this operation committed, so a newer download's metadata is never clobbered.
     */
    private suspend fun rollbackCommittedCachePointer(
        safeKey: String,
        committedPath: String,
        parentItemKey: String?
    ) {
        try {
            val cleared = metadataStore.clearAttachmentCacheIfPathMatches(safeKey, committedPath)
            if (cleared == 1) {
                val parent = parentItemKey ?: metadataStore.getAttachmentByKey(safeKey)?.parentItemKey
                parent?.let { metadataStore.refreshItemAttachmentFlags(it) }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Rollback of committed cache pointer failed: ${t.javaClass.simpleName}")
        }
    }

    /** Deletes this operation's moved target only when the latest row does not reference it. */
    private suspend fun cleanupCommittedTargetIfUnreferenced(safeKey: String, targetFile: File?) {
        if (targetFile == null) return
        val canonicalTarget = canonicalPathOrNull(targetFile) ?: return
        val rowRead = readRowSafely(metadataStore, safeKey)
        if (rowRead is RowRead.Failed) return
        val row = (rowRead as RowRead.Found).row
        if (liveCachePointerOf(row).mayReference(canonicalTarget)) return
        cleanupFileQuietly(targetFile)
    }

    /**
     * Re-reads the latest row after a conditional pointer UPDATE returned 0 and reports why the
     * row no longer matches the snapshot; an unchanged row (or an unreadable one) means the store
     * refused the write without an identity reason.
     */
    private suspend fun rejectionReasonAfterFailedUpdate(
        safeKey: String,
        identity: AttachmentPublishIdentity,
        epoch: Long = clearEpoch.get()
    ): PublishRejectionReason {
        val rowRead = readRowSafely(metadataStore, safeKey)
        if (rowRead is RowRead.Failed) return PublishRejectionReason.CONDITIONAL_UPDATE_REJECTED
        val row = (rowRead as RowRead.Found).row
        return when (val decision = decidePublish(identity, row, epoch)) {
            is AttachmentPublishDecision.Rejected -> decision.reason
            AttachmentPublishDecision.Accepted -> PublishRejectionReason.CONDITIONAL_UPDATE_REJECTED
        }
    }

    /**
     * After this operation's conditional pointer UPDATE succeeded (`rows == 1`), deletes the
     * previous cached copy and stale siblings inside this attachment's key directory only. The
     * freshly committed target, the latest row's pointer, `.part` staging files and paths of
     * active operations are never touched; failures are swallowed so the committed cache entry
     * stays valid. Rejection/wipe paths never call this.
     */
    private suspend fun sweepStaleCacheFilesAfterCommit(
        safeKey: String,
        attachmentDir: File,
        targetFile: File,
        previousPath: String?
    ) {
        try {
            val canonicalAttachmentDir = canonicalPathOrNull(attachmentDir) ?: return
            val canonicalTarget = canonicalPathOrNull(targetFile) ?: return
            val latestRowFound = readRowSafely(metadataStore, safeKey) as? RowRead.Found
            val latestPointer = latestRowFound?.let { liveCachePointerOf(it.row) }
            val canonicalLatestPointer = (latestPointer as? LiveCachePointer.Resolved)?.canonicalPath
            val protectedPaths = activeOperationProtectedPaths()

            val previousCanonical = previousPath
                ?.takeIf { it.isNotBlank() }
                ?.let { path ->
                    runCatching {
                        OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, File(path))
                    }.getOrNull()
                }
                ?.let { canonicalPathOrNull(it) }
            if (previousCanonical != null &&
                previousCanonical != canonicalTarget &&
                previousCanonical != canonicalLatestPointer &&
                previousCanonical !in protectedPaths &&
                !previousCanonical.endsWith(".part", ignoreCase = true)
            ) {
                val previousFile = File(previousCanonical)
                if (isInsideAttachmentKeyDir(safeKey, previousFile) &&
                    previousFile.parentFile?.path == canonicalAttachmentDir &&
                    previousFile.isFile &&
                    latestPointer != null &&
                    !latestPointer.mayReference(previousCanonical)
                ) {
                    runCatching { previousFile.delete() }
                }
            }

            // A failed row read is conservative: the previous path was already skipped above and
            // no sibling is deleted on a guess.
            if (latestRowFound == null) return
            val siblings = runCatching { attachmentDir.listFiles() }.getOrNull() ?: return
            for (sibling in siblings) {
                try {
                    if (!sibling.isFile || Files.isSymbolicLink(sibling.toPath())) continue
                    if (CacheOwnership.isOwnershipMarker(sibling)) continue
                    val canonicalSibling = canonicalPathOrNull(sibling) ?: continue
                    if (File(canonicalSibling).parentFile?.path != canonicalAttachmentDir) continue
                    if (canonicalSibling.endsWith(".part", ignoreCase = true)) continue
                    if (canonicalSibling == canonicalTarget) continue
                    if (canonicalSibling == canonicalLatestPointer) continue
                    if (canonicalSibling in protectedPaths) continue
                    if (canonicalSibling == previousCanonical) continue
                    runCatching { sibling.delete() }
                } catch (_: Exception) {
                    // One unreadable sibling must not abort the rest of the sweep.
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort cleanup: the cache pointer is already committed.
        }
    }

    /** Canonical paths of the staging files owned by every operation still registered as active. */
    private fun activeOperationProtectedPaths(): Set<String> {
        val operations = activeOperationsSnapshot()
        val paths = HashSet<String>(operations.size)
        for (operation in operations) {
            val partFile = operation.partFile ?: continue
            canonicalPathOrNull(partFile)?.let { paths.add(it) }
        }
        return paths
    }

    private suspend fun resolveLocalMirrorFile(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation,
        recordOpen: Boolean,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget? = null
    ): File? {
        ensureOperationActive(operation, safeKey)
        val mirrorPath = prefs.localStorageMirrorPath
        if (mirrorPath.isBlank()) return null

        // Android 10+ Scoped Storage: SAF tree URI granted via OpenDocumentTree.
        if (mirrorPath.startsWith("content://", ignoreCase = true)) {
            return resolveSafMirrorFile(
                safeKey = safeKey,
                attachment = attachment,
                treeUriString = mirrorPath,
                operation = operation,
                recordOpen = recordOpen,
                protectedAttachmentKeys = protectedAttachmentKeys,
                prefetchBudget = prefetchBudget
            )
        }

        return resolveDirectMirrorFile(
            mirrorPath = mirrorPath,
            safeKey = safeKey,
            attachment = attachment
        )
    }

    /**
     * Resolves [attachment] inside a directly readable local folder (a plain filesystem path such
     * as a FolderSync/Syncthing target, not a SAF tree). The file itself is the answer: there is
     * no staging copy and no checksum comparison, so a caller that deliberately opens an
     * unverified copy gets this same file.
     */
    private fun resolveDirectMirrorFile(
        mirrorPath: String,
        safeKey: String,
        attachment: AttachmentEntity
    ): File? {
        val mirrorRoot = File(mirrorPath)
        if (!mirrorRoot.exists() || !mirrorRoot.isDirectory || !mirrorRoot.canRead()) {
            // The configured folder is gone/unreadable. Do not silently download from Graph: the
            // user picked a local source and must be told to re-select it (or remove it).
            Log.w(TAG, "Configured local mirror path is inaccessible")
            throw LocalMirrorUnavailableException(mirrorPath, strings)
        }
        return locateDirectMirrorFile(mirrorRoot, safeKey, attachment)
    }

    /**
     * Default [SafMirrorDocumentAccess] over the Android `ContentResolver`. Selection is the SAF
     * document the configured folder holds for [attachment] after the shared name and eligibility
     * selection; both the ordinary staging path and the reader's "仍打开" copy use it, so an
     * unverified copy is the same document the verified path picked.
     *
     * Returns `null` when the folder holds no usable candidate for this attachment (or no Android
     * context exists). An unreadable or revoked tree, and a folder whose candidates cannot be told
     * apart, stay typed failures as before.
     */
    private inner class DefaultSafMirrorDocumentAccess : SafMirrorDocumentAccess {
        override val isAvailable: Boolean get() = safTreeQueryOverride != null || appContext != null
        override suspend fun selectDocument(
            safeKey: String, attachment: AttachmentEntity, treeUriString: String, operation: ActiveOperation?
        ): SafMirrorDocument? = perfTrace("onedrive.saf_select") {
            ensureOperationActive(operation, safeKey)
            val query = activeSafTreeQuery() ?: return@perfTrace null
            val scoped = currentCoroutineContext()[SafMirrorScanScopeImpl]?.selectDocument(this, query, safeKey, attachment, treeUriString, operation)
            if (scoped is SafScopedSelectResult.Resolved) return@perfTrace scoped.document
            selectDocumentInTree(query, safeKey, attachment, treeUriString, operation)
        }
        override suspend fun revalidateDocument(
            safeKey: String, attachment: AttachmentEntity, treeUriString: String, document: SafMirrorDocument, operation: ActiveOperation?
        ): SafMirrorDocument? {
            ensureOperationActive(operation, safeKey)
            val query = activeSafTreeQuery() ?: return document
            val scoped = currentCoroutineContext()[SafMirrorScanScopeImpl]?.revalidateDocument(this, query, safeKey, attachment, treeUriString, document, operation)
            if (scoped is SafScopedSelectResult.Resolved) return scoped.document
            return revalidateDocumentUnscoped(query, safeKey, attachment, treeUriString, document, operation)
        }
        override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream {
            return activeSafTreeQuery()?.openDocumentStream(treeUriString, document.docId)
                ?: throw IOException("SAF mirror document stream is unavailable")
        }
    }

    private suspend fun selectDocumentInTree(
        query: SafTreeQuery, safeKey: String, attachment: AttachmentEntity, treeUriString: String, operation: ActiveOperation?
    ): SafMirrorDocument? {
        ensureOperationActive(operation, safeKey)
        if (!query.isTreeUriParsable(treeUriString)) return null
        val rootDocId = query.treeRootDocumentId(treeUriString)
        val label = formatSafTreeLabelForTree(treeUriString, rootDocId, strings)
        if (!query.hasPersistedRead(treeUriString)) { Log.w(TAG, "SAF read permission for local mirror tree is missing or revoked"); throw LocalMirrorPermissionRevokedException(label, strings) }
        if (rootDocId == null) throw LocalMirrorUnavailableException(label, strings)
        if (!query.isRootReachable(treeUriString, rootDocId)) { Log.w(TAG, "SAF local mirror tree root is not queryable while resolving an attachment"); throw LocalMirrorUnavailableException(label, strings) }
        val keyDirDoc = query.children(treeUriString, rootDocId).firstOrNull { it.mimeType == DocumentsContract.Document.MIME_TYPE_DIR && it.displayName == safeKey } ?: return null
        val children = query.children(treeUriString, keyDirDoc.docId)
        if (children.isEmpty()) return null
        val matchedDoc = when (val selection = selectBestSafChildOutcome(children, attachment)) {
            is SafeChildSelection.Selected -> selection.child
            is SafeChildSelection.NoMatch -> throw LocalMirrorMatchException(selection.reason, selection.candidateNames, attachment.isPdf(), strings)
        }
        return matchedDoc.toSafMirrorDocument()
    }

    private suspend fun revalidateDocumentUnscoped(
        query: SafTreeQuery, safeKey: String, attachment: AttachmentEntity, treeUriString: String,
        document: SafMirrorDocument, operation: ActiveOperation?
    ): SafMirrorDocument? {
        ensureOperationActive(operation, safeKey)
        if (!query.isTreeUriParsable(treeUriString)) return null
        val rootDocId = query.treeRootDocumentId(treeUriString)
        val label = formatSafTreeLabelForTree(treeUriString, rootDocId, strings)
        if (!query.hasPersistedRead(treeUriString)) { Log.w(TAG, "SAF read permission for local mirror tree is missing or revoked"); throw LocalMirrorPermissionRevokedException(label, strings) }
        val meta = query.documentMetadata(treeUriString, document.docId)
        if (meta != null && meta.isConsistentWith(document)) {
            ensureOperationActive(operation, safeKey)
            return meta.mergeWithSelected(document)
        }
        return try { selectDocumentInTree(query, safeKey, attachment, treeUriString, operation) } catch (_: LocalMirrorMatchException) { null }
    }

    /**
     * Resolves an attachment inside a user-authorized SAF document tree (`content://...`) on
     * Android 10+ (scoped storage compliant, strictly read-only) and stages a validated local copy
     * under `files/pdf_cache/{KEY}/` so [android.graphics.pdf.PdfRenderer] and [FileProvider] can
     * read it with zero network traffic while LRU cache eviction keeps disk bounded.
     *
     * Returns `null` when the folder holds no usable copy of the attachment, including when the
     * local file is not allowed to displace the cached copy; the caller then resolves from the
     * app cache and, if configured, OneDrive.
     */
    private suspend fun resolveSafMirrorFile(
        safeKey: String,
        attachment: AttachmentEntity,
        treeUriString: String,
        operation: ActiveOperation,
        recordOpen: Boolean,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget? = null
    ): File? {
        val startRowRead = readRowSafely(metadataStore, safeKey)
        val dbRow = (startRowRead as? RowRead.Found)?.row
        if (dbRow == null || dbRow.isDeleted) {
            throw AttachmentIdentityChangedException(
                if (dbRow?.isDeleted == true) PublishRejectionReason.DELETED else PublishRejectionReason.MISSING_ROW
            )
        }
        val identity = publishIdentityOf(safeKey, dbRow, clearEpoch.get())
        val selectedDoc = safDocumentAccess.selectDocument(safeKey, dbRow, treeUriString, operation) ?: return null
        // Lightweight revalidation BEFORE filename, alreadyFresh, budget or `saf:` ETag decisions.
        val matchedDoc = safDocumentAccess.revalidateDocument(safeKey, dbRow, treeUriString, selectedDoc, operation)
            ?: return null

        if (!cacheRootDir.exists()) {
            cacheRootDir.mkdirs()
        }
        val attachmentDir = runCatching {
            OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, File(cacheRootDir, safeKey))
        }.getOrNull() ?: return null
        if (!attachmentDir.exists() && !attachmentDir.mkdirs()) return null

        val safeLocalFilename = OneDrivePathEncoder.sanitizeLocalFilename(
            filename = matchedDoc.displayName.ifBlank { dbRow.filename },
            fallbackKey = safeKey,
            isPdf = dbRow.isPdf()
        )
        val targetFile = runCatching {
            OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, File(attachmentDir, safeLocalFilename))
        }.getOrNull() ?: return null

        val expectedMd5 = firstValidMd5Hex(dbRow.md5)
        val ownership = CacheOwnership.rule(prefs)

        // The app-private copy a stage would displace. Only a readable file inside this
        // attachment's own key directory counts; anything else is not this attachment's to protect.
        val existingCopy = dbRow.localCachePath
            ?.takeIf { it.isNotBlank() }
            ?.let { path ->
                runCatching { OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, File(path)) }.getOrNull()
            }
            ?.takeIf { isInsideAttachmentKeyDir(safeKey, it) && isReadableLocalFile(it) && ownership.allows(it, attachmentDir, dbRow.localCachePath) }
        val existingIsRemoteDownload = existingCopy != null && isRemoteDownloadStamp(dbRow.remoteETag)

        if (decideMirrorStage(
                expectedMd5 = expectedMd5,
                existingCopyIsRemoteDownload = existingIsRemoteDownload
            ) == MirrorStageDecision.KEEP_EXISTING_COPY
        ) {
            // Typically the copy "重新下载" just repaired. Without a Zotero checksum the local file
            // can never be proven its equal, so it must not displace it on the next ordinary open.
            Log.w(TAG, "Keeping the OneDrive copy; the local file cannot be verified against it")
            runCatching { SafeCrashRecorder.leaveBreadcrumb("onedrive_saf_kept_remote_copy") }
            return null
        }

        // Reuse existing staged file if size & mtime (and MD5 if present) already match. The MD5
        // check shares the cache-hit digest memo and is cancellable off the main thread.
        val alreadyFresh = targetFile.exists() &&
            targetFile.isFile &&
            targetFile.canRead() &&
            ownership.allows(targetFile, attachmentDir, dbRow.localCachePath) &&
            targetFile.length() == matchedDoc.sizeBytes &&
            (matchedDoc.lastModified <= 0L || targetFile.lastModified() >= matchedDoc.lastModified) &&
            (expectedMd5 == null ||
                cachedFileMatchesExpectedMd5(targetFile, expectedMd5, operation, safeKey) == true)

        val prefetchReservation = if (!alreadyFresh) prefetchBudget?.newReservation() else null
        // `var safCommittedTarget: File? = null` is declared BEFORE `if (!alreadyFresh)` (same scope as
        // `prefetchReservation`), set only by the stage `COMMIT` branch; alreadyFresh never sets it.
        var safCommittedTarget: File? = null
        try {
            if (!alreadyFresh) {
                if (prefetchBudget != null &&
                    matchedDoc.sizeBytes > 0L &&
                    !prefetchBudget.canFit(matchedDoc.sizeBytes)
                ) {
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    throw PrefetchBudgetExceededException(safeKey)
                }
                if (prefetchBudget != null && matchedDoc.sizeBytes <= 0L && prefetchBudget.remainingBytes <= 0L) {
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    throw PrefetchBudgetExceededException(safeKey)
                }
                // Pre-stage identity recheck before any `.part` file exists or the stream is opened.
                val safPreStageRead = readRowSafely(metadataStore, safeKey)
                val safPreStageRow = (safPreStageRead as? RowRead.Found)?.row
                val safPreStageDecision = decidePublish(identity, safPreStageRow, clearEpoch.get())
                if (safPreStageDecision is AttachmentPublishDecision.Rejected) {
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    throw AttachmentIdentityChangedException(safPreStageDecision.reason)
                }
                val partFile = runCatching {
                    OneDrivePathEncoder.ensureWithinDirectory(
                        cacheRootDir,
                        File(attachmentDir, "$safeLocalFilename.${UUID.randomUUID().toString().take(8)}.part")
                    )
                }.getOrNull() ?: return null

                operation.partFile = partFile
                // The copy is judged before it replaces anything: see [stageMirrorCopy].
                val stage = try {
                    stageMirrorCopy(
                        openStream = {
                            safDocumentAccess.openStream(treeUriString, matchedDoc)
                        },
                        partFile = partFile,
                        targetFile = targetFile,
                        announcedBytes = matchedDoc.sizeBytes,
                        documentLastModified = matchedDoc.lastModified,
                        expectedMd5 = expectedMd5,
                        hasExistingCopy = existingCopy != null,
                        operation = operation,
                        safeKey = safeKey,
                        prefetchReservation = prefetchReservation
                    )
                } finally {
                    if (operation.partFile === partFile) operation.partFile = null
                }
                when (safMirrorStageOutcomeAction(stage)) {
                    SafMirrorStageAction.COMMIT -> {
                        safCommittedTarget = targetFile
                        CacheOwnership.ensureMarker(attachmentDir, prefs)
                    }
                    SafMirrorStageAction.THROW_COPY_MISMATCH -> {
                        Log.w(TAG, "Local mirror copy contradicts Zotero's checksum; not staging it")
                        runCatching { SafeCrashRecorder.leaveBreadcrumb("onedrive_saf_copy_checksum_mismatch") }
                        throw LocalMirrorCopyMismatchException(strings)
                    }
                    // Nothing was staged: the stream failed, or the copy could not be verified while a
                    // sound cached copy exists (which the caller reuses next).
                    SafMirrorStageAction.SKIP -> return null
                }
            }

            ensureOperationActive(operation, safeKey)
            val safPreCommitRead = readRowSafely(metadataStore, safeKey)
            val safPreCommitRow = (safPreCommitRead as? RowRead.Found)?.row
            // B-04-3 / W1E-C2-N7: alreadyFresh ignores the global epoch (an unrelated key clear must
            // not turn a valid fresh hit into EPOCH_CHANGED); row identity checks still apply.
            val safEpochForDecision = if (alreadyFresh) identity.clearEpoch else clearEpoch.get()
            val safPreCommitDecision = decidePublish(identity, safPreCommitRow, safEpochForDecision)
            if (safPreCommitDecision is AttachmentPublishDecision.Rejected) {
                throw AttachmentIdentityChangedException(safPreCommitDecision.reason)
            }
            val now = if (recordOpen) clock() else 0L
            val safRemoteETag = "$SAF_ETAG_PREFIX${matchedDoc.lastModified}:${matchedDoc.sizeBytes}"
            val safUpdatedRows = metadataStore.updateAttachmentCacheIfIdentityMatches(
                attachmentKey = safeKey,
                localCachePath = targetFile.absolutePath,
                remoteETag = safRemoteETag,
                cachedSizeBytes = targetFile.length(),
                lastOpenedAt = now,
                expectedVersion = identity.expectedVersion,
                expectedFilename = identity.expectedFilename,
                expectedMd5 = identity.expectedMd5
            )
            if (safUpdatedRows != 1) {
                val reason = try {
                    withContext(NonCancellable) {
                        val computed = if (safUpdatedRows > 1) {
                            if (!alreadyFresh) {
                                rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, dbRow.parentItemKey)
                            }
                            PublishRejectionReason.UNEXPECTED_ROW_COUNT
                        } else {
                            rejectionReasonAfterFailedUpdate(safeKey, identity, epoch = safEpochForDecision)
                        }
                        if (!alreadyFresh) {
                            cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                            PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                        }
                        updateState(safeKey, DownloadState.Idle)
                        computed
                    }
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        if (!alreadyFresh) {
                            cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                            PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                        }
                        updateState(safeKey, DownloadState.Idle)
                        safCommittedTarget = null
                    }
                    throw t
                }
                safCommittedTarget = null
                throw AttachmentIdentityChangedException(reason)
            }
            safCommittedTarget = null
            onDownloadCommitCheckpoint?.invoke(DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN)

            if (operation.isCancelled || !currentCoroutineContext().isActive) {
                if (!alreadyFresh) {
                    if (operation.discardsCommittedFileOnCancel || clearEpoch.get() != identity.clearEpoch) {
                        withContext(NonCancellable) {
                            rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, dbRow.parentItemKey)
                            cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                            PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                            updateState(safeKey, DownloadState.Idle)
                        }
                    } else {
                        prefetchReservation?.commit()
                    }
                }
                throw DownloadCancelledException(safeKey)
            }
            if (!alreadyFresh && clearEpoch.get() != identity.clearEpoch) {
                withContext(NonCancellable) {
                    rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, dbRow.parentItemKey)
                    cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    updateState(safeKey, DownloadState.Idle)
                }
                throw AttachmentIdentityChangedException(PublishRejectionReason.EPOCH_CHANGED)
            }
            if (!alreadyFresh && !isReadableLocalFile(targetFile)) {
                withContext(NonCancellable) {
                    rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, dbRow.parentItemKey)
                    cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    updateState(safeKey, DownloadState.Idle)
                }
                throw SafeDownloadException(strings[R.string.data_onedrive_file_cached_file_unreadable])
            }
            prefetchReservation?.commit()
            withContext(NonCancellable) {
                try {
                    dbRow.parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Post-commit flag refresh failed: ${t.javaClass.simpleName}")
                }
                try {
                    val outcome = PdfCacheEvictor.evictAfterCommit(
                        cacheRootDir = cacheRootDir,
                        metadataStore = metadataStore,
                        limitBytes = cacheLimitProvider(),
                        protectedAttachmentKey = safeKey,
                        committedBytes = targetFile.length(),
                        additionalProtectedAttachmentKeys = protectedAttachmentKeys,
                        activeAttachmentKeys = { activeOperationKeys().toSet() }
                    )
                    outcome?.let {
                        invalidateCachedStates(it.evictedKeys + it.clearedMissingKeys)
                        if (it.evictedCount > 0 || it.clearedMissingKeys.isNotEmpty()) {
                            invalidateNoteImageState()
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Post-commit LRU eviction failed: ${t.javaClass.simpleName}")
                }
            }
            return targetFile
        } catch (t: Throwable) {
            updateState(safeKey, DownloadState.Idle)
            withContext(NonCancellable) {
                cleanupCommittedTargetIfUnreferenced(safeKey, safCommittedTarget)
                safCommittedTarget = null
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
            }
            throw t
        } finally {
            prefetchReservation?.releaseAll()
        }
    }

    /**
     * Copies one local-folder document into [partFile], judges the copy with
     * [judgeStagedMirrorCopy], and only then moves it over [targetFile]. Nothing is replaced by a
     * copy that was not judged sound, so a stale or truncated local file can no longer overwrite
     * the app-private copy of the same attachment.
     *
     * The caller supplies the stream, so the SAF `ContentResolver` stays outside and this runs on
     * the plain JVM (see `SafMirrorStagingTest`). Logging the outcome is the caller's job.
     */
    internal suspend fun stageMirrorCopy(
        openStream: () -> InputStream,
        partFile: File,
        targetFile: File,
        announcedBytes: Long,
        documentLastModified: Long,
        expectedMd5: String?,
        hasExistingCopy: Boolean,
        operation: ActiveOperation,
        safeKey: String,
        prefetchReservation: PrefetchBudgetReservation? = null
    ): MirrorStageOutcome {
        val handle = ActiveDownloadHandle(safeKey)
        activeDownloads[safeKey] = handle
        operation.attachHandle(handle)
        handle.partFile = partFile
        val progressGate = DownloadProgressGate(progressStateIntervalMs)
        val totalBytes = if (announcedBytes > 0L) announcedBytes else -1L

        // Publish a terminal state only while this staging handle still owns the key, so a newer
        // operation for the same attachment is never hidden by this copy settling.
        fun settleOwnedState(state: DownloadState) {
            val owned = activeDownloads.remove(safeKey, handle)
            if (owned || activeDownloads[safeKey] == null) {
                updateState(safeKey, state)
            }
        }

        try {
            currentCoroutineContext().ensureActive()
            ensureOperationActive(operation, safeKey)
            if (progressGate.shouldPublish(0L, totalBytes)) {
                updateState(
                    safeKey,
                    DownloadState.Downloading(
                        attachmentKey = safeKey,
                        bytesRead = 0L,
                        totalBytes = totalBytes,
                        isLocalCopy = true
                    )
                )
            }
            val copied = try {
                openStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var bytesRead = 0L
                        while (true) {
                            // A SAF provider read can block for a long time; check between chunks
                            // so "clear all" / "cancel" stops the copy instead of letting it write
                            // into pdf_cache/ after the wipe.
                            currentCoroutineContext().ensureActive()
                            ensureOperationActive(operation, safeKey)
                            val read = input.read(buffer)
                            currentCoroutineContext().ensureActive()
                            ensureOperationActive(operation, safeKey)
                            if (read == -1) break
                            if (read > 0) {
                                if (prefetchReservation != null && !prefetchReservation.reserve(read.toLong())) {
                                    throw PrefetchBudgetExceededException(safeKey)
                                }
                                output.write(buffer, 0, read)
                                bytesRead += read
                                if (!handle.isCancelled && !operation.isCancelled &&
                                    progressGate.shouldPublish(bytesRead, totalBytes)
                                ) {
                                    updateState(
                                        safeKey,
                                        DownloadState.Downloading(
                                            attachmentKey = safeKey,
                                            bytesRead = bytesRead,
                                            totalBytes = totalBytes,
                                            isLocalCopy = true
                                        )
                                    )
                                }
                            }
                        }
                        output.flush()
                    }
                }
                if (partFile.length() <= 0L) {
                    cleanupFileQuietly(partFile)
                    false
                } else {
                    true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (budget: PrefetchBudgetExceededException) {
                cleanupFileQuietly(partFile)
                throw budget
            } catch (_: Throwable) {
                cleanupFileQuietly(partFile)
                false
            }
            if (!copied) {
                settleOwnedState(DownloadState.Idle)
                return MirrorStageOutcome.COPY_FAILED
            }
            if (prefetchReservation != null && partFile.length() != prefetchReservation.reservedBytes) {
                throw PrefetchBudgetExceededException(safeKey)
            }

            // `null` when Zotero records no checksum, or when the copy could not be read to hash it.
            val stagedMd5 = if (expectedMd5 != null) {
                computeFileMd5OffMain(partFile, operation, safeKey)
            } else {
                null
            }
            val outcome = judgeStagedMirrorCopy(
                stagedBytes = partFile.length(),
                announcedBytes = announcedBytes,
                expectedMd5 = expectedMd5,
                stagedMd5 = stagedMd5,
                hasExistingCopy = hasExistingCopy
            )
            if (outcome != MirrorStageOutcome.REPLACED) {
                cleanupFileQuietly(partFile)
                settleOwnedState(DownloadState.Idle)
                return outcome
            }

            ensureOperationActive(operation, safeKey)
            atomicMoveFile(partFile, targetFile)
            if (documentLastModified > 0L) {
                targetFile.setLastModified(documentLastModified)
            }
            invalidateCachedDigest(targetFile.absolutePath)
            settleOwnedState(
                DownloadState.Cached(safeKey, targetFile, targetFile.length())
            )
            return MirrorStageOutcome.REPLACED
        } catch (ce: CancellationException) {
            cleanupFileQuietly(partFile)
            settleOwnedState(DownloadState.Idle)
            throw ce
        } catch (t: Throwable) {
            cleanupFileQuietly(partFile)
            settleOwnedState(DownloadState.Idle)
            throw t
        } finally {
            handle.partFile = null
            activeDownloads.remove(safeKey, handle)
        }
    }

    /**
     * Copies the document served by [openStream] into [unverifiedCopyDir]`/<KEY>/<name>` and
     * returns it. This is the reader's "仍打开" copy: it is deliberately not verified against
     * Zotero's checksum (that is the point), and it is deliberately not cache state — nothing here
     * writes an attachment cache path/eTag, touches LRU eviction or updates cache statistics.
     *
     * The caller supplies the stream, so the SAF `ContentResolver` stays outside and this runs on
     * the plain JVM (see `UnverifiedLocalCopyTest`). The file is replaced atomically on every call;
     * an empty or failing stream leaves no file behind.
     */
    internal suspend fun stageUnverifiedLocalCopy(
        safeKey: String,
        filename: String,
        isPdf: Boolean,
        openStream: () -> InputStream
    ): Result<File> {
        val keyDir = runCatching {
            OneDrivePathEncoder.ensureWithinDirectory(
                unverifiedCopyDir,
                File(unverifiedCopyDir, safeKey)
            )
        }.getOrNull() ?: return Result.failure(
            IOException("Unverified local copy directory is invalid")
        )
        if (!keyDir.exists() && !keyDir.mkdirs()) {
            return Result.failure(IOException("Unable to create the unverified local copy directory"))
        }
        val safeName = OneDrivePathEncoder.sanitizeLocalFilename(
            filename = filename,
            fallbackKey = safeKey,
            isPdf = isPdf
        )
        val targetFile = runCatching {
            OneDrivePathEncoder.ensureWithinDirectory(unverifiedCopyDir, File(keyDir, safeName))
        }.getOrNull() ?: return Result.failure(
            IOException("Unverified local copy path is invalid")
        )
        val partFile = runCatching {
            OneDrivePathEncoder.ensureWithinDirectory(
                unverifiedCopyDir,
                File(keyDir, "$safeName.${UUID.randomUUID().toString().take(8)}.part")
            )
        }.getOrNull() ?: return Result.failure(
            IOException("Unverified local copy path is invalid")
        )

        val copied = try {
            currentCoroutineContext().ensureActive()
            openStream().use { input ->
                FileOutputStream(partFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        // A SAF provider read can block for a long time; check between chunks so
                        // a superseded open stops the copy instead of finishing it unseen.
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            partFile.length() > 0L
        } catch (ce: CancellationException) {
            cleanupFileQuietly(partFile)
            throw ce
        } catch (t: Throwable) {
            cleanupFileQuietly(partFile)
            return Result.failure(t)
        }
        if (!copied) {
            cleanupFileQuietly(partFile)
            return Result.failure(IOException("The local file is empty"))
        }

        return try {
            atomicMoveFile(partFile, targetFile)
            Result.success(targetFile)
        } catch (ce: CancellationException) {
            cleanupFileQuietly(partFile)
            throw ce
        } catch (t: Throwable) {
            cleanupFileQuietly(partFile)
            Result.failure(t)
        }
    }

    internal data class SafChildEntry(
        val docId: String,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val lastModified: Long
    )

    /** SAF counterpart of [ChildSelection]: selected entry or a structured refusal. */
    internal sealed interface SafeChildSelection {
        data class Selected(val child: SafChildEntry) : SafeChildSelection
        data class NoMatch(
            val reason: AttachmentMatchFailureReason,
            val candidateNames: List<String> = emptyList()
        ) : SafeChildSelection
    }

    /**
     * SAF counterpart of the Graph `/children` selector (contract §8, invariant I8).
     *
     * Candidates are converted to [MatchCandidate] and resolved by the very same
     * [AttachmentNameMatcher.selectUnique] used for Graph `/children`, so the two data sources
     * cannot drift on rank, PDF eligibility, ambiguity or tie-break rules. A `NoMatch` outcome is
     * logged with its reason (no filenames/paths are logged as a whole) and returns null so the
     * caller can fall through to the app cache / Graph. Stem-similar names are never returned.
     */
    internal fun selectBestSafChild(
        children: List<SafChildEntry>,
        attachment: AttachmentEntity
    ): SafChildEntry? =
        (selectBestSafChildOutcome(children, attachment) as? SafeChildSelection.Selected)?.child

    /**
     * Structured SAF outcome used by tests and by callers that need the refusal reason/candidate
     * names. Selection is identical to [selectBestSafChild]; only the reporting differs.
     */
    internal fun selectBestSafChildOutcome(
        children: List<SafChildEntry>,
        attachment: AttachmentEntity
    ): SafeChildSelection {
        if (children.isEmpty()) {
            return SafeChildSelection.NoMatch(AttachmentMatchFailureReason.NO_CANDIDATES)
        }

        val candidates = children.map { child ->
            MatchCandidate(
                id = child.docId,
                name = child.displayName,
                sizeBytes = child.sizeBytes,
                isFolder = child.mimeType == DocumentsContract.Document.MIME_TYPE_DIR,
                mimeType = child.mimeType.takeIf { it.isNotBlank() }
            )
        }
        return when (val outcome = AttachmentNameMatcher.selectUnique(
            expectedName = attachment.filename,
            candidates = candidates,
            requirePdf = attachment.isPdf()
        )) {
            is MatchOutcome.Selected -> {
                val child = children.firstOrNull { it.docId == outcome.candidate.id }
                if (child != null) {
                    SafeChildSelection.Selected(child)
                } else {
                    SafeChildSelection.NoMatch(AttachmentMatchFailureReason.NO_CANDIDATES)
                }
            }
            is MatchOutcome.NoMatch -> {
                Log.w(TAG, "SAF mirror match refused: ${outcome.reason.name}")
                runCatching {
                    SafeCrashRecorder.leaveBreadcrumb("onedrive_saf_match_${outcome.reason.name}")
                }
                SafeChildSelection.NoMatch(outcome.reason, outcome.candidateNames)
            }
        }
    }

    /**
     * Reuses an app-private `files/pdf_cache/` file only when its name is provably related to the
     * expected attachment filename, then verifies MD5 when Zotero provides one. The rules are in
     * the "附件匹配" section of `docs/architecture.md`: a cached file is reused only from this
     * attachment's own key directory and only on R1-R4 name evidence, and a wrong-name file is
     * invalidated in place.
     *
     * A wrong-name file (typically a legacy "largest PDF" fallback) is invalidated in place:
     * only that single file, the cache columns and the parent item's flags are touched. Other
     * candidates that do match are kept and reused, and `lastReadPage`/`totalPages` are never
     * modified. Mirror files never reach this method. A blank `attachment.filename` has no name
     * basis, so no cached file is auto-reused.
     *
     * A copy whose MD5 contradicts Zotero's is never deleted here and is not returned: it is not a
     * hit, unless its mismatch was accepted earlier (see [parseAcceptedMd5Mismatch]). Callers that
     * can refresh it use [resolveCachedResolution] to get at the copy.
     */
    internal suspend fun resolveExistingCachedFile(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation? = null
    ): File? =
        (resolveCachedResolution(safeKey, attachment, operation) as? CachedResolution.Hit)?.file

    /**
     * [resolveExistingCachedFile] with the "stale" outcome kept: the first usable copy whose MD5
     * contradicts Zotero's and whose mismatch was never accepted. It is left on disk with its
     * cache metadata, so a failed refresh can still open it. A later candidate that matches wins.
     *
     * An accepted mismatch is honoured only while Zotero's MD5 is the one recorded at acceptance
     * and the file still hashes to the digest recorded at acceptance.
     */
    internal suspend fun resolveCachedResolution(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation? = null
    ): CachedResolution {
        ensureOperationActive(operation, safeKey)
        if (attachment.isDeleted) return CachedResolution.Miss
        if (!cacheRootDir.exists()) return CachedResolution.Miss
        val rowRead = readRowSafely(metadataStore, safeKey)
        var dbRow = (rowRead as? RowRead.Found)?.row ?: return CachedResolution.Miss
        if (dbRow.isDeleted) return CachedResolution.Miss
        var resolutionIdentity = publishIdentityOf(safeKey, dbRow, clearEpoch.get())
        val expectedName = dbRow.filename.trim()
        if (expectedName.isEmpty()) {
            // No name basis: a cached file may be a legacy fallback for another document.
            return CachedResolution.Miss
        }
        val expectedLocalName = OneDrivePathEncoder.sanitizeLocalFilename(
            filename = expectedName,
            fallbackKey = safeKey,
            isPdf = dbRow.isPdf()
        )
        val expectedMd5 = firstValidMd5Hex(dbRow.md5)
        val acceptedMismatch = parseAcceptedMd5Mismatch(dbRow.remoteETag)
            ?.takeIf { expectedMd5 != null && it.zoteroMd5.equals(expectedMd5, ignoreCase = true) }
        var staleCandidate: File? = null

        // DB-recorded path -> deterministic default path (the caller's stale attachment is never a source).
        val candidatePaths = ArrayList<String>(2)
        dbRow.localCachePath?.takeIf { it.isNotBlank() }?.let { candidatePaths.add(it) }
        candidatePaths.add(File(File(cacheRootDir, safeKey), expectedLocalName).absolutePath)

        // Targeted invalidation clears the row's cache columns and may suspend while an in-process
        // sync replaces the row. Continue only when the refreshed row still describes the same
        // identity and derived expectations; otherwise old candidate bytes must not be judged
        // against a newer generation and published under its identity.
        suspend fun refreshSnapshotAfterInvalidation(): Boolean {
            val refreshed = (readRowSafely(metadataStore, safeKey) as? RowRead.Found)?.row
            if (refreshed == null || refreshed.isDeleted) return false
            val refreshedName = refreshed.filename.trim()
            if (refreshedName.isEmpty() || refreshedName != expectedName) return false
            val refreshedLocalName = OneDrivePathEncoder.sanitizeLocalFilename(
                filename = refreshedName,
                fallbackKey = safeKey,
                isPdf = refreshed.isPdf()
            )
            val refreshedMd5 = firstValidMd5Hex(refreshed.md5)
            val refreshedAccepted = parseAcceptedMd5Mismatch(refreshed.remoteETag)
                ?.takeIf { refreshedMd5 != null && it.zoteroMd5.equals(refreshedMd5, ignoreCase = true) }
            val identityChanged = refreshed.version != dbRow.version ||
                refreshed.filename != dbRow.filename ||
                refreshedLocalName != expectedLocalName ||
                normalizePublishMd5(refreshed.md5) != normalizePublishMd5(dbRow.md5) ||
                refreshedMd5 != expectedMd5 ||
                refreshedAccepted != acceptedMismatch ||
                (refreshed.localCachePath != null && refreshed.localCachePath != dbRow.localCachePath)
            if (identityChanged) return false
            dbRow = refreshed
            resolutionIdentity = publishIdentityOf(safeKey, refreshed, clearEpoch.get())
            return true
        }

        val ownership = CacheOwnership.rule(prefs)
        val visitedCanonicalPaths = HashSet<String>()
        for (rawPath in candidatePaths) {
            ensureOperationActive(operation, safeKey)
            // Same canonical file is handled once; out-of-cache paths are skipped, never deleted.
            val canonicalPath = runCatching {
                OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, File(rawPath))
            }.getOrNull()?.path ?: continue
            if (!visitedCanonicalPaths.add(canonicalPath)) continue

            // One shared name/path/key-directory verification for every cache hit (also used by
            // the offline-badge probe), so the reader and the badge cannot disagree.
            when (val check = inspectCachedCandidate(dbRow, cacheRootDir, rawPath, ownership = ownership, recordedCachePath = dbRow.localCachePath)) {
                is CachedCandidateCheck.Usable -> {
                    val actualMd5 = if (expectedMd5 == null) null else cachedFileMd5(check.file, operation, safeKey)
                    when {
                        expectedMd5 == null -> return CachedResolution.Hit(check.file, resolutionIdentity)
                        // Could not read the file to hash it: skip instead of judging unverified data.
                        actualMd5 == null -> Log.w(TAG, "Could not verify cached PDF MD5; skipping candidate")
                        actualMd5.equals(expectedMd5, ignoreCase = true) ->
                            return CachedResolution.Hit(check.file, resolutionIdentity)
                        acceptedMismatch != null && acceptedMismatch.fileMd5.equals(actualMd5, ignoreCase = true) ->
                            return CachedResolution.Hit(check.file, resolutionIdentity)
                        else -> {
                            // The copy is kept: deleting it before a replacement exists would leave
                            // nothing to open when the download fails.
                            Log.w(TAG, "Cached PDF MD5 mismatch; keeping the copy and trying to refresh it")
                            if (staleCandidate == null) staleCandidate = check.file
                        }
                    }
                }
                is CachedCandidateCheck.Rejected -> when (check.reason) {
                    // Contract §6.3/§6.5: a DB path pointing at another key's identically named
                    // file (corrupt or migrated data) is never a hit: clear this key's stale cache
                    // columns, but never delete the other attachment's file.
                    CachedCandidateRejection.OUTSIDE_KEY_DIR -> {
                        Log.w(TAG, "Cached file is outside this attachment's key directory; refusing reuse")
                        targetedInvalidateCachedFile(safeKey, dbRow, File(rawPath), "key_dir_mismatch")
                        // B-04-1 / W1E-04-H1: invalidation cleared the row's cache columns; rebuild
                        // the resolution snapshot from the latest row so openCachedFile does not
                        // see a stale snapshot with cache columns vs a CLEARED row, and refuse to
                        // continue if the row's identity changed while invalidation suspended.
                        if (!refreshSnapshotAfterInvalidation()) return CachedResolution.Miss
                    }
                    // Name verification comes first: an unknown MD5 must not resurrect a wrong file.
                    CachedCandidateRejection.NOT_NAME_EVIDENCE -> {
                        Log.w(TAG, "Cached file name does not match the expected attachment; invalidating it")
                        targetedInvalidateCachedFile(safeKey, dbRow, File(rawPath), "name_mismatch")
                        if (!refreshSnapshotAfterInvalidation()) return CachedResolution.Miss
                    }
                    CachedCandidateRejection.NOT_READABLE,
                    CachedCandidateRejection.OUTSIDE_CACHE_ROOT,
                    CachedCandidateRejection.HIDDEN_OR_PART,
                    CachedCandidateRejection.FOREIGN_OWNER -> Unit
                }
            }
        }

        return staleCandidate?.let { CachedResolution.Stale(it, resolutionIdentity) } ?: CachedResolution.Miss
    }

    /**
     * Reader-switch fast path: reuse an app-private cache file only after the complete contract
     * §6 checks ([resolveExistingCachedFile]: cache root, own key directory, expected name, MD5).
     *
     * A bare DB pointer that merely points at a readable file is never enough — legacy fallback
     * copies, cross-key pointers and `.part` leftovers must not be opened by the reader.
     */
    suspend fun resolveReusableCachedFile(attachment: AttachmentEntity): File? {
        val safeKey = runCatching {
            OneDrivePathEncoder.validateAttachmentKey(attachment.key)
        }.getOrNull() ?: return null
        val file = resolveExistingCachedFile(safeKey, attachment) ?: return null
        return file.takeIf { isReadableLocalFile(it) }
    }

    /**
     * Read-only local mirror access for note images. SAF trees are streamed directly instead of
     * being staged into `pdf_cache`, so no cache metadata, LRU pass or download state is touched
     * and the file is never written. A missing or revoked local folder is reported as a typed
     * result; no Graph request is ever made from this path.
     */
    override suspend fun readMirrorImage(
        attachment: AttachmentEntity,
        safeKey: String,
        maxBytes: Long
    ): NoteImageLocalSourceResult {
        val mirrorPath = prefs.localStorageMirrorPath
        val isSaf = mirrorPath.startsWith("content://", ignoreCase = true)
        val source = if (isSaf) NoteImageLocalSource.SAF_MIRROR else NoteImageLocalSource.DIRECT_MIRROR
        if (!isValidNoteImageAttachmentKey(safeKey) || attachment.key != safeKey) {
            return NoteImageLocalSourceResult.Missing(source)
        }

        val operation = registerOperation(safeKey, currentCoroutineContext()[Job])
            ?: return unavailableImageSource(source, NoteImageLocalSourceFailure.BUSY)
        try {
            return withContext(ioDispatcher) {
                try {
                    if (mirrorPath.isBlank()) {
                        return@withContext NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR)
                    }
                    val dbRow = try {
                        metadataStore.getAttachmentByKey(safeKey)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (_: Exception) {
                        null
                    }
                    if (attachment.isDeleted || dbRow == null || dbRow.isDeleted) {
                        return@withContext NoteImageLocalSourceResult.Missing(source)
                    }
                    if (isSaf) {
                        readSafMirrorImage(safeKey, attachment, mirrorPath, operation, maxBytes)
                    } else {
                        readDirectMirrorImage(safeKey, attachment, mirrorPath, operation, maxBytes)
                    }
                } catch (_: DownloadCancelledException) {
                    unavailableImageSource(source, NoteImageLocalSourceFailure.BUSY)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    unavailableImageSource(source, NoteImageLocalSourceFailure.FILE_UNREADABLE)
                }
            }
        } finally {
            unregisterOperation(operation)
        }
    }

    /**
     * Read-only app-cache access for note images. The newest metadata row must still exist and be
     * active; usable candidates pass the shared path/key-directory/name checks and optional MD5
     * verification. Rejected or unverified candidates are skipped, never deleted or invalidated.
     */
    override suspend fun readCachedImage(
        attachment: AttachmentEntity,
        safeKey: String,
        maxBytes: Long
    ): NoteImageLocalSourceResult {
        if (!isValidNoteImageAttachmentKey(safeKey) || attachment.key != safeKey) {
            return NoteImageLocalSourceResult.Missing(NoteImageLocalSource.APP_CACHE)
        }
        val operation = registerOperation(safeKey, currentCoroutineContext()[Job])
            ?: return unavailableImageSource(NoteImageLocalSource.APP_CACHE, NoteImageLocalSourceFailure.BUSY)
        try {
            return withContext(ioDispatcher) {
                try {
                    readCachedImageLocked(attachment, safeKey, maxBytes, operation)
                } catch (_: DownloadCancelledException) {
                    unavailableImageSource(NoteImageLocalSource.APP_CACHE, NoteImageLocalSourceFailure.BUSY)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    unavailableImageSource(NoteImageLocalSource.APP_CACHE, NoteImageLocalSourceFailure.FILE_UNREADABLE)
                }
            }
        } finally {
            unregisterOperation(operation)
        }
    }

    private fun readDirectMirrorImage(
        safeKey: String,
        attachment: AttachmentEntity,
        mirrorPath: String,
        operation: ActiveOperation,
        maxBytes: Long
    ): NoteImageLocalSourceResult {
        ensureOperationActive(operation, safeKey)
        val mirrorRoot = File(mirrorPath)
        if (!mirrorRoot.exists() || !mirrorRoot.isDirectory || !mirrorRoot.canRead()) {
            return unavailableImageSource(NoteImageLocalSource.DIRECT_MIRROR, NoteImageLocalSourceFailure.FOLDER_UNAVAILABLE)
        }
        val file = locateDirectMirrorFile(mirrorRoot, safeKey, attachment)
            ?: return NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR)
        if (!file.exists() || !file.isFile || !file.canRead()) {
            return unavailableImageSource(NoteImageLocalSource.DIRECT_MIRROR, NoteImageLocalSourceFailure.FILE_UNREADABLE)
        }
        val length = file.length()
        if (length <= 0L) return NoteImageLocalSourceResult.Missing(NoteImageLocalSource.DIRECT_MIRROR)
        if (maxBytes >= 0L && length > maxBytes) {
            return unavailableImageSource(NoteImageLocalSource.DIRECT_MIRROR, NoteImageLocalSourceFailure.TOO_LARGE)
        }
        val read = try {
            FileInputStream(file).use { input -> readBoundedImageBytes(input, maxBytes) }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            return unavailableImageSource(NoteImageLocalSource.DIRECT_MIRROR, NoteImageLocalSourceFailure.FILE_UNREADABLE)
        }
        return when (read) {
            BoundedImageRead.TooLarge ->
                unavailableImageSource(NoteImageLocalSource.DIRECT_MIRROR, NoteImageLocalSourceFailure.TOO_LARGE)
            BoundedImageRead.Failed ->
                unavailableImageSource(NoteImageLocalSource.DIRECT_MIRROR, NoteImageLocalSourceFailure.FILE_UNREADABLE)
            is BoundedImageRead.Bytes -> {
                if (read.value.isEmpty()) {
                    return unavailableImageSource(
                        NoteImageLocalSource.DIRECT_MIRROR,
                        NoteImageLocalSourceFailure.FILE_UNREADABLE
                    )
                }
                ensureOperationActive(operation, safeKey)
                NoteImageLocalSourceResult.Found(NoteImageLocalSource.DIRECT_MIRROR, read.value)
            }
        }
    }

    private suspend fun readSafMirrorImage(
        safeKey: String,
        attachment: AttachmentEntity,
        treeUriString: String,
        operation: ActiveOperation,
        maxBytes: Long
    ): NoteImageLocalSourceResult {
        ensureOperationActive(operation, safeKey)
        if (!safDocumentAccess.isAvailable) {
            return unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.SAF_UNAVAILABLE)
        }
        val document = try {
            val selected = safDocumentAccess.selectDocument(safeKey, attachment, treeUriString, operation)
            if (selected == null) null else safDocumentAccess.revalidateDocument(safeKey, attachment, treeUriString, selected, operation)
        } catch (_: DownloadCancelledException) {
            return unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.BUSY)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: LocalMirrorPermissionRevokedException) {
            return unavailableImageSource(
                NoteImageLocalSource.SAF_MIRROR,
                NoteImageLocalSourceFailure.SAF_PERMISSION_REVOKED
            )
        } catch (_: LocalMirrorUnavailableException) {
            return unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.SAF_UNAVAILABLE)
        } catch (_: LocalMirrorMatchException) {
            return unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.MATCH_REFUSED)
        } catch (_: Exception) {
            return unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.SAF_UNAVAILABLE)
        }
        if (document == null) return NoteImageLocalSourceResult.Missing(NoteImageLocalSource.SAF_MIRROR)

        if (document.sizeBytes > 0L && maxBytes >= 0L && document.sizeBytes > maxBytes) {
            return unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.TOO_LARGE)
        }
        val read = try {
            safDocumentAccess.openStream(treeUriString, document).use { input ->
                readBoundedImageBytes(input, maxBytes)
            }
        } catch (_: DownloadCancelledException) {
            return unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.BUSY)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            return unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.FILE_UNREADABLE)
        }
        return when (read) {
            BoundedImageRead.TooLarge ->
                unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.TOO_LARGE)
            BoundedImageRead.Failed ->
                unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.FILE_UNREADABLE)
            is BoundedImageRead.Bytes -> {
                if (read.value.isEmpty()) {
                    return unavailableImageSource(
                        NoteImageLocalSource.SAF_MIRROR,
                        NoteImageLocalSourceFailure.FILE_UNREADABLE
                    )
                }
                ensureOperationActive(operation, safeKey)
                NoteImageLocalSourceResult.Found(NoteImageLocalSource.SAF_MIRROR, read.value)
            }
        }
    }

    private suspend fun readCachedImageLocked(
        attachment: AttachmentEntity,
        safeKey: String,
        maxBytes: Long,
        operation: ActiveOperation
    ): NoteImageLocalSourceResult {
        val dbRow = try {
            metadataStore.getAttachmentByKey(safeKey)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            null
        }
        if (attachment.isDeleted || dbRow == null || dbRow.isDeleted) {
            return NoteImageLocalSourceResult.Missing(NoteImageLocalSource.APP_CACHE)
        }
        val expectedName = attachment.filename.trim()
        if (expectedName.isEmpty()) {
            return NoteImageLocalSourceResult.Missing(NoteImageLocalSource.APP_CACHE)
        }
        if (!cacheRootDir.exists() || !cacheRootDir.isDirectory) {
            return NoteImageLocalSourceResult.Missing(NoteImageLocalSource.APP_CACHE)
        }
        val expectedMd5 = firstValidMd5Hex(dbRow.md5, attachment.md5)
        val expectedLocalName = OneDrivePathEncoder.sanitizeLocalFilename(
            filename = expectedName,
            fallbackKey = safeKey,
            isPdf = attachment.isPdf()
        )
        val ownership = CacheOwnership.rule(prefs)
        val candidatePaths = ArrayList<String>(3)
        dbRow.localCachePath?.takeIf { it.isNotBlank() }?.let(candidatePaths::add)
        attachment.localCachePath?.takeIf { it.isNotBlank() }?.let(candidatePaths::add)
        candidatePaths.add(File(File(cacheRootDir, safeKey), expectedLocalName).absolutePath)

        val visitedCanonicalPaths = HashSet<String>()
        var sawUnverified = false
        var sawUnreadable = false
        for (rawPath in candidatePaths) {
            ensureOperationActive(operation, safeKey)
            val canonicalPath = runCatching {
                OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, File(rawPath))
            }.getOrNull()?.path ?: continue
            if (!visitedCanonicalPaths.add(canonicalPath)) continue
            val check = inspectCachedCandidate(dbRow, cacheRootDir, rawPath, ownership = ownership, recordedCachePath = dbRow.localCachePath)
            if (check !is CachedCandidateCheck.Usable) continue
            val file = check.file
            if (maxBytes >= 0L && file.length() > maxBytes) {
                return unavailableImageSource(NoteImageLocalSource.APP_CACHE, NoteImageLocalSourceFailure.TOO_LARGE)
            }
            if (expectedMd5 != null) {
                val matches = try {
                    cachedFileMatchesExpectedMd5(file, expectedMd5, operation, safeKey)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    null
                }
                if (matches != true) {
                    sawUnverified = true
                    continue
                }
            }
            val read = try {
                FileInputStream(file).use { input -> readBoundedImageBytes(input, maxBytes) }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                BoundedImageRead.Failed
            }
            when (read) {
                BoundedImageRead.TooLarge ->
                    return unavailableImageSource(NoteImageLocalSource.APP_CACHE, NoteImageLocalSourceFailure.TOO_LARGE)
                BoundedImageRead.Failed -> {
                    sawUnreadable = true
                    continue
                }
                is BoundedImageRead.Bytes -> {
                    if (read.value.isEmpty()) {
                        sawUnreadable = true
                        continue
                    }
                    ensureOperationActive(operation, safeKey)
                    return NoteImageLocalSourceResult.Found(NoteImageLocalSource.APP_CACHE, read.value)
                }
            }
        }
        return when {
            sawUnverified -> unavailableImageSource(
                NoteImageLocalSource.APP_CACHE,
                NoteImageLocalSourceFailure.CACHE_UNVERIFIED
            )
            sawUnreadable -> unavailableImageSource(
                NoteImageLocalSource.APP_CACHE,
                NoteImageLocalSourceFailure.FILE_UNREADABLE
            )
            else -> NoteImageLocalSourceResult.Missing(NoteImageLocalSource.APP_CACHE)
        }
    }

    private fun unavailableImageSource(
        source: NoteImageLocalSource,
        failure: NoteImageLocalSourceFailure
    ): NoteImageLocalSourceResult = NoteImageLocalSourceResult.Unavailable(source, failure)

    private sealed interface BoundedImageRead {
        data class Bytes(val value: ByteArray) : BoundedImageRead
        data object TooLarge : BoundedImageRead
        data object Failed : BoundedImageRead
    }

    private fun readBoundedImageBytes(input: InputStream, maxBytes: Long): BoundedImageRead {
        val maxAllowed = maxBytes.coerceAtLeast(0L)
        return try {
            val initialCapacity = minOf(maxAllowed, 64L * 1024L).toInt().coerceAtLeast(32)
            val out = ByteArrayOutputStream(initialCapacity)
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) {
                    val single = input.read()
                    if (single < 0) break
                    if (maxAllowed - total < 1L) return BoundedImageRead.TooLarge
                    out.write(single)
                    total += 1L
                    continue
                }
                if (maxAllowed - total < read.toLong()) return BoundedImageRead.TooLarge
                out.write(buffer, 0, read)
                total += read.toLong()
            }
            BoundedImageRead.Bytes(out.toByteArray())
        } catch (_: Exception) {
            BoundedImageRead.Failed
        }
    }

    /**
     * Contract §6.3: `files/pdf_cache/<KEY>/` is the only place a cached copy may be reused from.
     * The key directory must resolve to its own lexical path without a symlink, matching
     * `inspectCachedCandidate`; otherwise a symlinked key directory would make another key's file
     * look like this attachment's and deletion could destroy that other attachment's data. Both
     * [file] callers pass canonical paths (`ensureWithinDirectory` output).
     */
    private fun isInsideAttachmentKeyDir(safeKey: String, file: File): Boolean {
        val keyDir = runCatching {
            OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, safeKey)
        }.getOrNull() ?: return false
        return file.path == keyDir.path || file.path.startsWith(keyDir.path + File.separator)
    }

    /**
     * Deletes exactly the one wrong cached file, prunes its parent if empty, and clears only the
     * cache columns of this attachment. Matching siblings, reader progress and user mirror files
     * are untouched (contract §6.3). Deletion is additionally confined to this attachment's own
     * `pdf_cache/<KEY>/` directory: a corrupt DB path pointing at another key's file (or at
     * staging data outside the key directory) may have its stale cache columns cleared, but the
     * file itself is never deleted. Never call [PdfCacheManager.removeAttachmentCache] here.
     */
    private suspend fun targetedInvalidateCachedFile(
        safeKey: String,
        attachment: AttachmentEntity,
        file: File,
        reason: String
    ) {
        val safeFile = runCatching {
            OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, file)
        }.getOrNull() ?: return

        val insideKeyDir = isInsideAttachmentKeyDir(safeKey, safeFile)

        // The file is going away (or its row stops pointing at it): drop any memoized digest.
        invalidateCachedDigest(safeFile.absolutePath)

        if (insideKeyDir) {
            val deleted = runCatching { safeFile.isFile && safeFile.delete() }.getOrDefault(false)
            if (deleted) {
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, safeFile.parentFile)
            }
        } else {
            // Contract §6.3: never delete anything outside this attachment's key directory.
            Log.w(TAG, "Refusing to delete a cached file outside the attachment key directory")
        }

        runCatching {
            metadataStore.clearAttachmentCache(safeKey)
            val parentItemKey = attachment.parentItemKey
                ?: runCatching { metadataStore.getAttachmentByKey(safeKey)?.parentItemKey }.getOrNull()
            parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
        }
        runCatching {
            SafeCrashRecorder.leaveBreadcrumb(
                if (insideKeyDir) "onedrive_cache_invalidated_$reason" else "onedrive_cache_invalidated_${reason}_outside_key"
            )
        }
    }

    /**
     * `true`/`false` for a verified (mis)match; `null` when the file could not be hashed.
     *
     * The digest is the only expensive part of a cache hit, so it is (a) always computed on
     * [ioDispatcher] and never on the caller's (possibly main) thread, (b) cached per unchanged
     * `(canonical path, size, mtime)` fingerprint by [Md5VerificationMemo], and (c) interruptible:
     * the per-chunk loop checks coroutine/operation cancellation, so a replaced reader-switch task
     * stops reading a large PDF instead of finishing the hash for a session nobody will open.
     */
    private suspend fun cachedFileMatchesExpectedMd5(
        file: File,
        expectedMd5: String?,
        operation: ActiveOperation? = null,
        safeKey: String? = null
    ): Boolean? {
        if (expectedMd5 == null) return true
        return cachedFileMd5(file, operation, safeKey)?.equals(expectedMd5, ignoreCase = true)
    }

    /** The file's MD5 (memoized per unchanged fingerprint, read off the main thread), or `null`. */
    private suspend fun cachedFileMd5(
        file: File,
        operation: ActiveOperation? = null,
        safeKey: String? = null
    ): String? {
        val canonicalPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val sizeBytes = file.length()
        val lastModified = file.lastModified()
        md5Memo.cachedMd5(canonicalPath, sizeBytes, lastModified)?.let { return it }
        val actual = computeFileMd5OffMain(file, operation, safeKey) ?: return null
        // Only remember the digest for the fingerprint it was actually read under.
        if (file.length() == sizeBytes && file.lastModified() == lastModified) {
            md5Memo.recordVerification(canonicalPath, sizeBytes, lastModified, actual)
        }
        return actual
    }

    /** Full-file MD5 read on [ioDispatcher], cancellable between chunks; `null` on read failure. */
    private suspend fun computeFileMd5OffMain(
        file: File,
        operation: ActiveOperation?,
        safeKey: String?
    ): String? = withContext(ioDispatcher) {
        perfTrace("onedrive.md5") {
            try {
                onDigestReadStarted?.invoke(file)
                val digest = MessageDigest.getInstance("MD5")
                val buffer = ByteArray(16 * 1024)
                FileInputStream(file).use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (operation != null && safeKey != null) {
                            ensureOperationActive(operation, safeKey)
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) digest.update(buffer, 0, read)
                    }
                }
                digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        }
    }

    /**
     * Free bytes on the volume holding the cache, or null when unknown (preflight then skips the
     * check and the write path still maps a real ENOSPC to the storage-specific message). The
     * nearest existing ancestor is probed so a not-yet-created `pdf_cache/` still reports its
     * volume's space.
     */
    private fun availableDiskSpaceBytesForCache(): Long? {
        availableDiskSpaceProvider?.let { provider ->
            return runCatching { provider() }.getOrNull()
        }
        var dir: File? = cacheRootDir.absoluteFile
        while (dir != null && !dir.exists()) {
            dir = dir.parentFile
        }
        if (dir == null) return null
        return runCatching { dir.usableSpace }.getOrNull()?.takeIf { it > 0L }
    }

    /**
     * [recordOpen] is `false` for a collection prefetch, which must not look like a read.
     * [protectedAttachmentKeys] is added to the protection of every eviction pass this download
     * triggers, so a batch that fills the cache cannot evict the PDF the reader is showing.
     */
    private suspend fun downloadFromOneDriveLocked(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation,
        recordOpen: Boolean,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget? = null
    ): Result<File> {
        val handle = ActiveDownloadHandle(safeKey)
        activeDownloads[safeKey] = handle
        operation.attachHandle(handle)
        // Coalesces the burst of per-chunk `Downloading` copies; terminal states bypass it.
        val progressGate = DownloadProgressGate(progressStateIntervalMs)
        var partFile: File? = null
        var attachmentDir: File? = null
        var committedTarget: File? = null
        val downloadReservation = prefetchBudget?.newReservation()

        // Set once the transfer holds a slot; the permit goes back exactly then, and never for a
        // download that was cancelled while still waiting for one.
        var slotTaken = false
        return try {
            ensureOperationActive(operation, safeKey)
            val startRowRead = readRowSafely(metadataStore, safeKey)
            val startRow = (startRowRead as? RowRead.Found)?.row
            if (startRow == null || startRow.isDeleted) {
                updateState(safeKey, DownloadState.Idle)
                return Result.failure(
                    AttachmentIdentityChangedException(
                        if (startRow?.isDeleted == true) PublishRejectionReason.DELETED else PublishRejectionReason.MISSING_ROW
                    )
                )
            }
            val identity = publishIdentityOf(safeKey, startRow, clearEpoch.get())
            // No usable cache or mirror copy exists at this point. When the row already carries a
            // positive size and it cannot fit the remaining prefetch budget, skip before even the
            // metadata lookup so no request is sent for an attachment that would be discarded.
            val knownSize = attachment.cachedSizeBytes
            if (prefetchBudget != null &&
                knownSize > 0L &&
                !prefetchBudget.canFit(knownSize)
            ) {
                updateState(safeKey, DownloadState.Idle)
                return Result.failure(PrefetchBudgetExceededException(safeKey))
            }
            // Budget exhausted: skip remaining remote candidates (incl. unknown-size rows with
            // `cachedSizeBytes <= 0`) before slot/token/metadata; local hits already returned.
            if (prefetchBudget != null && prefetchBudget.remainingBytes <= 0L) {
                updateState(safeKey, DownloadState.Idle)
                return Result.failure(PrefetchBudgetExceededException(safeKey))
            }
            updateState(safeKey, DownloadState.Downloading(safeKey, bytesRead = 0L, totalBytes = -1L))

            awaitDownloadSlot(operation, handle, safeKey)
            slotTaken = true
            // The queue may have handed over the slot after the cancel landed, and a slot that
            // was free from the start says nothing about a cancel either.
            ensureOperationActive(operation, safeKey)

            var accessToken = authService.getValidAccessToken().getOrElse { err ->
                val message = safeDownloadFailureMessage(err, strings)
                updateState(safeKey, DownloadState.Failed(safeKey, message, isNotFound = false))
                val safeErr = if (err is OneDriveAuthException) err else safeDownloadException(err, message)
                return Result.failure(safeErr)
            }

            var retriedAuth = false
            var resolveResult: GraphResolveResult? = null
            var fastFailedByCooldown = false
            // Every metadata request first passes the shared gate: short cooldown -> wait for the
            // shared deadline in cancellable slices; long (> cap) cooldown -> fail fast, no request.
            suspend fun resolveOnceWithThrottleGate(attempt: Int) {
                if (fastFailedByCooldown) return
                try {
                    awaitSharedThrottlePermit(
                        safeKey = safeKey,
                        handle = handle,
                        operation = operation,
                        attempt = attempt
                    )
                    resolveResult = graphClient.resolveDriveItem(
                        accessToken = accessToken,
                        basePath = prefs.oneDriveBasePath,
                        attachment = attachment,
                        handle = handle
                    )
                } catch (_: GraphThrottleCooldownException) {
                    fastFailedByCooldown = true
                }
            }
            resolveOnceWithThrottleGate(attempt = 0)
            if (resolveResult is GraphResolveResult.Unauthorized) {
                retriedAuth = true
                accessToken = authService.forceRefreshAccessToken().getOrElse { err ->
                    val msg = safeDownloadFailureMessage(err, strings)
                    updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
                    val safeErr = if (err is OneDriveAuthException) err else safeDownloadException(err, msg)
                    return Result.failure(safeErr)
                }
                resolveOnceWithThrottleGate(attempt = 0)
            }
            // Every real 429/503 advances the shared gate (even when this entry will not retry);
            // then wait for the shared deadline and retry once. Over cap: true deadline recorded,
            // this entry fails, later entries fast-fail in that window (no request).
            var throttledResolveRetries = 0
            while (!fastFailedByCooldown) {
                val throttleError = resolveResult as? GraphResolveResult.Error ?: break
                val isThrottled = (throttleError.httpCode ?: 0) in OneDriveGraphClient.THROTTLE_HTTP_CODES
                if (!isThrottled) break
                val outcome = recordGraphThrottle(throttleError.retryAfterSeconds)
                if (throttledResolveRetries >= MAX_THROTTLED_RESOLVE_RETRIES) break
                if (outcome.ownWaitMillis == null) break
                throttledResolveRetries++
                runCatching { SafeCrashRecorder.leaveBreadcrumb("onedrive_throttle_wait:$throttledResolveRetries") }
                progressGate.reset()
                updateState(safeKey, DownloadState.Downloading(safeKey, bytesRead = 0L, totalBytes = -1L))
                try {
                    awaitSharedThrottlePermit(
                        safeKey = safeKey,
                        handle = handle,
                        operation = operation,
                        attempt = throttledResolveRetries,
                        initialWaitMillis = outcome.ownWaitMillis
                    )
                } catch (_: GraphThrottleCooldownException) {
                    fastFailedByCooldown = true
                    break
                }
                resolveOnceWithThrottleGate(attempt = throttledResolveRetries)
            }
            val driveItem: GraphDriveItemDto = if (fastFailedByCooldown) {
                val safeErrMsg = strings[R.string.data_onedrive_file_resolve_throttled]
                updateState(safeKey, DownloadState.Failed(safeKey, safeErrMsg, isNotFound = false))
                return Result.failure(SafeDownloadException(safeErrMsg))
            } else when (val resolved = resolveResult) {
                is GraphResolveResult.Found -> resolved.item
                is GraphResolveResult.NotFound -> {
                    val safeNotFoundMsg = SecretRedactor.redactText(resolved.message)
                    updateState(safeKey, DownloadState.Failed(safeKey, safeNotFoundMsg, isNotFound = true))
                    // Keep the reason-specific text (e.g. WRONG_NAME_ONLY's actual candidates)
                    // visible to the reader snackbar, not only the inline detail banner.
                    return Result.failure(SafeAttachmentNotFoundException(safeNotFoundMsg))
                }
                is GraphResolveResult.Unauthorized -> {
                    val msg = strings[R.string.data_onedrive_file_auth_expired_open_settings]
                    updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
                    return Result.failure(OneDriveAuthException(msg, oauthError = "session_expired", requiresReauth = true))
                }
                is GraphResolveResult.Error -> {
                    val isThrottled = (resolved.httpCode ?: 0) in OneDriveGraphClient.THROTTLE_HTTP_CODES
                    val safeErrMsg = if (isThrottled) {
                        strings[R.string.data_onedrive_file_resolve_throttled]
                    } else {
                        SecretRedactor.redactText(resolved.message)
                            .ifBlank { strings[R.string.data_onedrive_file_resolve_failed] }
                    }
                    updateState(safeKey, DownloadState.Failed(safeKey, safeErrMsg, isNotFound = false))
                    return Result.failure(
                        SafeDownloadException(
                            safeErrMsg,
                            requiresOneDrivePathSettings =
                                resolved.pathError?.isOneDriveBasePathProblem == true
                        )
                    )
                }
                null -> error("OneDrive metadata resolution produced no result and no cooldown fast-fail")
            }

            if (handle.isCancelled || operation.isCancelled) {
                throw DownloadCancelledException(safeKey)
            }

            // A prefetch budget skip is a control-flow outcome, not a failure: no body request, no
            // directory, no `.part` file and no cache pointer are created for this attachment.
            val declaredSize = driveItem.size
            if (prefetchBudget != null &&
                declaredSize > 0L &&
                !prefetchBudget.canFit(declaredSize)
            ) {
                updateState(safeKey, DownloadState.Idle)
                return Result.failure(PrefetchBudgetExceededException(safeKey))
            }
            if (prefetchBudget != null && declaredSize <= 0L && prefetchBudget.remainingBytes <= 0L) {
                updateState(safeKey, DownloadState.Idle)
                return Result.failure(PrefetchBudgetExceededException(safeKey))
            }
            if (declaredSize > 0L) {
                val freeBytes = availableDiskSpaceBytesForCache()
                if (freeBytes != null && freeBytes < declaredSize) {
                    val msg = strings[R.string.data_onedrive_file_storage_insufficient]
                    runCatching { SafeCrashRecorder.leaveBreadcrumb("onedrive_download_insufficient_storage") }
                    updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
                    return Result.failure(SafeDownloadException(msg))
                }
            }

            if (!cacheRootDir.exists()) {
                cacheRootDir.mkdirs()
            }
            val resolvedAttachmentDir = OneDrivePathEncoder.ensureWithinDirectory(
                cacheRootDir,
                File(cacheRootDir, safeKey)
            )
            attachmentDir = resolvedAttachmentDir
            if (!resolvedAttachmentDir.exists() && !resolvedAttachmentDir.mkdirs()) {
                throw IOException("Unable to create the PDF cache directory")
            }
            // Reap `.part` leftovers from an earlier process death before staging a new file. Runs
            // on the IO dispatcher (never on the caller's main thread) and only inside this key's
            // own app-private cache directory.
            cleanupOrphanPartFiles(safeKey, emptySet())

            val preferredName = driveItem.name.ifBlank { attachment.filename }
            val safeLocalFilename = OneDrivePathEncoder.sanitizeLocalFilename(
                filename = preferredName,
                fallbackKey = safeKey,
                isPdf = attachment.isPdf()
            )
            val targetFile = OneDrivePathEncoder.ensureWithinDirectory(
                cacheRootDir,
                File(resolvedAttachmentDir, safeLocalFilename)
            )
            val tempPartFile = OneDrivePathEncoder.ensureWithinDirectory(
                cacheRootDir,
                File(resolvedAttachmentDir, "$safeLocalFilename.${UUID.randomUUID().toString().take(8)}.part")
            )
            partFile = tempPartFile
            operation.partFile = tempPartFile

            val progressReporter: (Long, Long) -> Unit = { bytesRead, totalBytes ->
                if (!handle.isCancelled && !operation.isCancelled &&
                    progressGate.shouldPublish(bytesRead, totalBytes)
                ) {
                    updateState(
                        safeKey,
                        DownloadState.Downloading(
                            attachmentKey = safeKey,
                            bytesRead = bytesRead,
                            totalBytes = totalBytes
                        )
                    )
                }
            }

            var attempt = 0
            // One full download attempt, including the pre-signed URL -> authenticated /content ->
            // token-refresh fallback chain. Kept as a local suspend function so the bounded
            // transient-retry loop below can replay the WHOLE chain from scratch; every replay
            // deletes the partial .part file first (no Range/resume: server support is unverified).
            suspend fun runDownloadAttempt(): Result<Long> {
                // Every Graph call (initial, fallback or refreshed) first passes the shared throttle gate; a long cooldown throws [GraphThrottleCooldownException] without a request.
                return try {
                    awaitSharedThrottlePermit(safeKey, handle, operation, attempt)
                    Result.success(
                        graphClient.downloadToPartFile(
                            item = driveItem,
                            accessToken = accessToken,
                            partFile = tempPartFile,
                            handle = handle,
                            forceContentEndpoint = false,
                            onProgress = progressReporter,
                            prefetchReservation = downloadReservation
                        )
                    )
                } catch (_: PreSignedUrlExpiredException) {
                    // Pre-signed @microsoft.graph.downloadUrl returned 401/403 (e.g. expired);
                    // fall back to authenticated /me/drive/items/{id}/content, refreshing token on 401.
                    cleanupFileQuietly(tempPartFile)
                    downloadReservation?.releaseAll()
                    try {
                        awaitSharedThrottlePermit(safeKey, handle, operation, attempt)
                        Result.success(
                            graphClient.downloadToPartFile(
                                item = driveItem,
                                accessToken = accessToken,
                                partFile = tempPartFile,
                                handle = handle,
                                forceContentEndpoint = true,
                                onProgress = progressReporter,
                                prefetchReservation = downloadReservation
                            )
                        )
                    } catch (unauth: GraphUnauthorizedException) {
                        if (!retriedAuth) {
                            retriedAuth = true
                            cleanupFileQuietly(tempPartFile)
                            downloadReservation?.releaseAll()
                            accessToken = authService.forceRefreshAccessToken().getOrElse { err ->
                                val msg = safeDownloadFailureMessage(err, strings)
                                updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
                                val safeErr = if (err is OneDriveAuthException) err else safeDownloadException(err, msg)
                                return Result.failure(safeErr)
                            }
                            awaitSharedThrottlePermit(safeKey, handle, operation, attempt)
                            Result.success(
                                graphClient.downloadToPartFile(
                                    item = driveItem,
                                    accessToken = accessToken,
                                    partFile = tempPartFile,
                                    handle = handle,
                                    forceContentEndpoint = true,
                                    onProgress = progressReporter,
                                    prefetchReservation = downloadReservation
                                )
                            )
                        } else {
                            throw unauth
                        }
                    }
                } catch (unauth: GraphUnauthorizedException) {
                    if (!retriedAuth) {
                        retriedAuth = true
                        cleanupFileQuietly(tempPartFile)
                        downloadReservation?.releaseAll()
                        accessToken = authService.forceRefreshAccessToken().getOrElse { err ->
                            val msg = safeDownloadFailureMessage(err, strings)
                            updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
                            val safeErr = if (err is OneDriveAuthException) err else safeDownloadException(err, msg)
                            return Result.failure(safeErr)
                        }
                        awaitSharedThrottlePermit(safeKey, handle, operation, attempt)
                        Result.success(
                            graphClient.downloadToPartFile(
                                item = driveItem,
                                accessToken = accessToken,
                                partFile = tempPartFile,
                                handle = handle,
                                forceContentEndpoint = true,
                                onProgress = progressReporter,
                                prefetchReservation = downloadReservation
                            )
                        )
                    } else {
                        throw unauth
                    }
                }
            }

            // Bounded whole-file retry for transient transport failures and Graph throttling.
            // Every real 429/503 advances the shared gate (even without replay); throttle replay
            // waits for the shared deadline, a long cooldown fails fast; terminal failures
            // (incl. a cooldown fast-fail) re-throw to the existing catch chain below.
            var bytesDownloaded = 0L
            while (true) {
                attempt++
                try {
                    bytesDownloaded = runDownloadAttempt().getOrElse { return Result.failure(it) }
                    // A truncated body is not a file: replay the whole download instead of
                    // committing bytes Graph never announced. Unknown size (<= 0) is not checked.
                    if (driveItem.size > 0L && bytesDownloaded != driveItem.size) {
                        throw IncompleteDownloadException(driveItem.size, bytesDownloaded)
                    }
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (t is PrefetchBudgetExceededException) throw t
                    if (t is GraphThrottleCooldownException) throw t
                    val throttled = isThrottleFailure(t)
                    val throttleOutcome = if (throttled) {
                        recordGraphThrottle((t as GraphDownloadHttpException).retryAfterSeconds)
                    } else {
                        null
                    }
                    val delayMs = transientDownloadRetryDelayMs(t, maxThrottleWaitSeconds)
                    if (delayMs == null || attempt >= MAX_TRANSIENT_DOWNLOAD_ATTEMPTS ||
                        handle.isCancelled || operation.isCancelled
                    ) {
                        throw t
                    }
                    cleanupFileQuietly(tempPartFile)
                    downloadReservation?.releaseAll()
                    runCatching { SafeCrashRecorder.leaveBreadcrumb("onedrive_download_retry:$attempt") }
                    progressGate.reset()
                    updateState(safeKey, DownloadState.Downloading(safeKey, bytesRead = 0L, totalBytes = -1L))
                    if (throttled) {
                        awaitSharedThrottlePermit(
                            safeKey = safeKey,
                            handle = handle,
                            operation = operation,
                            attempt = attempt,
                            initialWaitMillis = throttleOutcome?.ownWaitMillis
                        )
                    } else {
                        awaitCancellableRetryDelay(
                            waitMs = delayMs,
                            safeKey = safeKey,
                            handle = handle,
                            operation = operation,
                            reason = DownloadWaitReason.TRANSIENT,
                            attempt = attempt
                        )
                    }
                }
            }

            if (handle.isCancelled || operation.isCancelled) {
                throw DownloadCancelledException(safeKey)
            }
            if (!tempPartFile.exists() || bytesDownloaded <= 0L) {
                throw IOException("Downloaded file is empty")
            }
            if (downloadReservation != null && tempPartFile.length() != downloadReservation.reservedBytes) {
                throw PrefetchBudgetExceededException(safeKey)
            }

            val previousPath = startRow.localCachePath

            // Judge the staged bytes against Zotero's MD5 before they replace anything. A mismatch
            // never blocks the open; it is recorded so the copy is not downloaded again.
            val zoteroMd5 = firstValidMd5Hex(startRow.md5, attachment.md5)
            val partMd5 = if (zoteroMd5 == null) null else computeFileMd5OffMain(tempPartFile, operation, safeKey)
            val acceptedMismatch = partMd5 != null && zoteroMd5 != null && !partMd5.equals(zoteroMd5, ignoreCase = true)

            val preMoveRead = readRowSafely(metadataStore, safeKey)
            val preMoveRow = (preMoveRead as? RowRead.Found)?.row
            val preMoveDecision = decidePublish(identity, preMoveRow, clearEpoch.get())
            if (preMoveDecision is AttachmentPublishDecision.Rejected) {
                throw AttachmentIdentityChangedException(preMoveDecision.reason)
            }

            ensureOperationActive(operation, safeKey)
            atomicMoveFile(tempPartFile, targetFile)
            partFile = null
            operation.partFile = null
            committedTarget = targetFile
            CacheOwnership.ensureMarker(resolvedAttachmentDir, prefs)
            // A freshly written file must never be validated against a memo entry for an older copy.
            invalidateCachedDigest(targetFile.absolutePath)
            onDownloadCommitCheckpoint?.invoke(DownloadCommitCheckpoint.FILE_REPLACED)

            // A cache wipe that landed during the move must not publish a cache pointer. An
            // ordinary cancel keeps the committed copy for the next open, so it continues to the
            // conditional pointer write below; only a wipe/discard exits early here.
            if ((handle.isCancelled || operation.isCancelled) &&
                operation.discardsCommittedFileOnCancel
            ) {
                committedTarget = null
                withContext(NonCancellable) {
                    cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    updateState(safeKey, DownloadState.Idle)
                }
                throw DownloadCancelledException(safeKey)
            }

            val preCommitRead = readRowSafely(metadataStore, safeKey)
            val preCommitRow = (preCommitRead as? RowRead.Found)?.row
            val preCommitDecision = decidePublish(identity, preCommitRow, clearEpoch.get())
            if (preCommitDecision is AttachmentPublishDecision.Rejected) {
                throw AttachmentIdentityChangedException(preCommitDecision.reason)
            }
            val finalSize = targetFile.length()
            // `0L` keeps the recorded open time when this is a prefetch, not a read.
            val now = if (recordOpen) clock() else 0L
            val updatedRows = metadataStore.updateAttachmentCacheIfIdentityMatches(
                attachmentKey = safeKey,
                localCachePath = targetFile.absolutePath,
                remoteETag = if (acceptedMismatch) {
                    encodeAcceptedMd5Mismatch(zoteroMd5!!, partMd5!!)
                } else {
                    driveItem.eTag
                },
                cachedSizeBytes = finalSize,
                lastOpenedAt = now,
                expectedVersion = identity.expectedVersion,
                expectedFilename = identity.expectedFilename,
                expectedMd5 = identity.expectedMd5
            )
            if (updatedRows != 1) {
                val reason = try {
                    withContext(NonCancellable) {
                        if (updatedRows > 1) {
                            rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, attachment.parentItemKey)
                            PublishRejectionReason.UNEXPECTED_ROW_COUNT
                        } else {
                            rejectionReasonAfterFailedUpdate(safeKey, identity)
                        }
                    }
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                        PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                        updateState(safeKey, DownloadState.Idle)
                        committedTarget = null
                    }
                    throw t
                }
                withContext(NonCancellable) {
                    cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    updateState(safeKey, DownloadState.Idle)
                }
                committedTarget = null
                return Result.failure(AttachmentIdentityChangedException(reason))
            }
            committedTarget = null
            onDownloadCommitCheckpoint?.invoke(DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN)

            withContext(NonCancellable) {
                sweepStaleCacheFilesAfterCommit(
                    safeKey = safeKey,
                    attachmentDir = resolvedAttachmentDir,
                    targetFile = targetFile,
                    previousPath = previousPath
                )
            }

            if (handle.isCancelled || operation.isCancelled) {
                if (operation.discardsCommittedFileOnCancel) {
                    withContext(NonCancellable) {
                        rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, attachment.parentItemKey)
                        cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                        PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                        updateState(safeKey, DownloadState.Idle)
                    }
                    return Result.failure(DownloadCancelledException(safeKey))
                }
                downloadReservation?.commit()
                if (acceptedMismatch) {
                    Log.w(TAG, "Downloaded PDF MD5 differs from Zotero's record; accepting it")
                    postNotice(safeKey, CacheNoticeKind.MD5_MISMATCH_ACCEPTED)
                }
                throw DownloadCancelledException(safeKey)
            }
            if (clearEpoch.get() != identity.clearEpoch) {
                withContext(NonCancellable) {
                    rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, attachment.parentItemKey)
                    cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    updateState(safeKey, DownloadState.Idle)
                }
                return Result.failure(AttachmentIdentityChangedException(PublishRejectionReason.EPOCH_CHANGED))
            }
            if (!isReadableLocalFile(targetFile)) {
                withContext(NonCancellable) {
                    rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, attachment.parentItemKey)
                    cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    updateState(safeKey, DownloadState.Idle)
                }
                return Result.failure(
                    SafeDownloadException(strings[R.string.data_onedrive_file_cached_file_unreadable])
                )
            }
            downloadReservation?.commit()
            withContext(NonCancellable) {
                try {
                    attachment.parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Post-commit flag refresh failed: ${t.javaClass.simpleName}")
                }
                try {
                    val outcome = PdfCacheEvictor.evictAfterCommit(
                        cacheRootDir = cacheRootDir,
                        metadataStore = metadataStore,
                        limitBytes = cacheLimitProvider(),
                        protectedAttachmentKey = safeKey,
                        committedBytes = finalSize,
                        additionalProtectedAttachmentKeys = protectedAttachmentKeys,
                        activeAttachmentKeys = { activeOperationKeys().toSet() }
                    )
                    outcome?.let {
                        invalidateCachedStates(it.evictedKeys + it.clearedMissingKeys)
                        if (it.evictedCount > 0 || it.clearedMissingKeys.isNotEmpty()) {
                            invalidateNoteImageState()
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Post-commit LRU eviction failed: ${t.javaClass.simpleName}")
                }
            }
            resolutionSources[safeKey] = AttachmentResolutionSource.DOWNLOAD
            updateState(safeKey, DownloadState.Cached(safeKey, targetFile, targetFile.length()))
            if (acceptedMismatch) {
                Log.w(TAG, "Downloaded PDF MD5 differs from Zotero's record; accepting it")
                postNotice(safeKey, CacheNoticeKind.MD5_MISMATCH_ACCEPTED)
            }
            Result.success(targetFile)
        } catch (budget: PrefetchBudgetExceededException) {
            withContext(NonCancellable) {
                cleanupFileQuietly(partFile)
                cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                updateState(safeKey, DownloadState.Idle)
            }
            Result.failure(budget)
        } catch (identity: AttachmentIdentityChangedException) {
            withContext(NonCancellable) {
                cleanupFileQuietly(partFile)
                cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                updateState(safeKey, DownloadState.Idle)
            }
            Result.failure(identity)
        } catch (cancelled: DownloadCancelledException) {
            withContext(NonCancellable) {
                cleanupFileQuietly(partFile)
                cleanupCommittedTargetOnCancel(operation, safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                updateState(safeKey, DownloadState.Idle)
            }
            Result.failure(cancelled)
        } catch (ce: CancellationException) {
            handle.cancel()
            withContext(NonCancellable) {
                cleanupFileQuietly(partFile)
                cleanupCommittedTargetOnCancel(operation, safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                updateState(safeKey, DownloadState.Idle)
            }
            throw ce
        } catch (ioe: IOException) {
            if (handle.isCancelled || operation.isCancelled) {
                withContext(NonCancellable) {
                    cleanupFileQuietly(partFile)
                    cleanupCommittedTargetOnCancel(operation, safeKey, committedTarget)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    updateState(safeKey, DownloadState.Idle)
                }
                Result.failure(DownloadCancelledException(safeKey))
            } else {
                withContext(NonCancellable) {
                    cleanupFileQuietly(partFile)
                    cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    SafeCrashRecorder.recordNonFatal("onedrive_download_io", ioe)
                    runCatching { Log.w(TAG, "OneDrive download I/O failed: ${ioe.javaClass.simpleName}") }
                    val msg = safeDownloadFailureMessage(ioe, strings)
                    updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
                }
                val msg = safeDownloadFailureMessage(ioe, strings)
                val safeErr = if (ioe is OneDriveAuthException) ioe else safeDownloadException(ioe, msg)
                Result.failure(safeErr)
            }
        } catch (e: Error) {
            withContext(NonCancellable) {
                cleanupFileQuietly(partFile)
                cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                updateState(safeKey, DownloadState.Idle)
            }
            throw e
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                cleanupFileQuietly(partFile)
                cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                SafeCrashRecorder.recordNonFatal("onedrive_download_unexpected", t)
                runCatching { Log.w(TAG, "OneDrive download failed unexpectedly: ${t.javaClass.simpleName}") }
                val msg = safeDownloadFailureMessage(t, strings)
                updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
            }
            val msg = safeDownloadFailureMessage(t, strings)
            Result.failure(safeDownloadException(t, msg))
        } finally {
            operation.partFile = null
            clearWaitNotice(safeKey)
            activeDownloads.remove(safeKey, handle)
            downloadReservation?.releaseAll()
            if (slotTaken) releaseDownloadSlot()
        }
    }

    /**
     * Takes one of the [maxConcurrentDownloads] transfer slots. While every slot is taken the
     * download is queued: it keeps its `Downloading` state, says so through a
     * [DownloadWaitReason.QUEUED] notice, and wakes on the next release. A cancel is honoured
     * during the whole wait. Whether the slot arrived before or after the cancel landed is for
     * the caller to look at the moment this returns: a release wakes a cancelled waiter straight
     * into a successful attempt, and that slot goes back unused.
     *
     * The permit is only ever taken by the non-suspending [Semaphore.tryAcquire]: wrapping a
     * suspending `acquire()` in a timeout could lose a permit that was granted in the same
     * instant the timeout fired, and a lost slot would shrink the limit for the rest of the
     * process.
     */
    private suspend fun awaitDownloadSlot(
        operation: ActiveOperation,
        handle: ActiveDownloadHandle,
        safeKey: String
    ) {
        if (downloadSlots.tryAcquire()) return
        publishWaitNotice(
            DownloadWaitNotice(
                attachmentKey = safeKey,
                reason = DownloadWaitReason.QUEUED,
                attempt = 0,
                totalMillis = 0L,
                remainingMillis = 0L
            )
        )
        try {
            while (true) {
                // Read the release counter before the next attempt: a slot freed between a failed
                // attempt and this read would otherwise be noticed only on the next slice.
                val releasesSeen = slotReleased.value
                currentCoroutineContext().ensureActive()
                if (downloadSlots.tryAcquire()) return
                if (handle.isCancelled || operation.isCancelled) {
                    throw DownloadCancelledException(safeKey)
                }
                withTimeoutOrNull(downloadSlotWaitSliceMillis) {
                    slotReleased.first { it > releasesSeen }
                }
            }
        } finally {
            clearWaitNotice(safeKey)
        }
    }

    private fun releaseDownloadSlot() {
        downloadSlots.release()
        slotReleased.update { it + 1L }
    }

    /**
     * Sleeps for [waitMs] in slices so a cancel or "clear all", which only flips
     * [ActiveDownloadHandle.isCancelled] / [ActiveOperation.isCancelled] instead of cancelling the
     * coroutine job, is observed promptly. A 60s Retry-After still lasts the full 60s for an active
     * request, but a user cancel is honoured within [RETRY_DELAY_CANCEL_POLL_MS] instead of after
     * the whole backoff.
     *
     * While waiting it publishes a [DownloadWaitNotice] with the reason and the remaining time, so
     * observers are not limited to a `Downloading(0, -1)` state ("no bytes, unknown total") for up
     * to two minutes. The notice is cleared as soon as the wait ends, by any exit path.
     */
    private suspend fun awaitCancellableRetryDelay(
        waitMs: Long,
        safeKey: String,
        handle: ActiveDownloadHandle,
        operation: ActiveOperation,
        reason: DownloadWaitReason,
        attempt: Int
    ) {
        val notice = DownloadWaitNotice(
            attachmentKey = safeKey,
            reason = reason,
            attempt = attempt,
            totalMillis = waitMs,
            remainingMillis = waitMs
        )
        publishWaitNotice(notice)
        var shownSeconds = waitRemainingSeconds(waitMs)
        try {
            var remainingMs = waitMs
            while (remainingMs > 0L) {
                if (handle.isCancelled || operation.isCancelled) {
                    throw DownloadCancelledException(safeKey)
                }
                currentCoroutineContext().ensureActive()
                val sliceMs = minOf(remainingMs, RETRY_DELAY_CANCEL_POLL_MS)
                delay(sliceMs)
                remainingMs -= sliceMs
                // Update at whole-second granularity: the label rounds up, and a 500 ms copy rate
                // would re-render the whole map twice a second for no visible change.
                val seconds = waitRemainingSeconds(remainingMs)
                if (remainingMs > 0L && seconds != shownSeconds) {
                    publishWaitNotice(notice.copy(remainingMillis = remainingMs))
                    shownSeconds = seconds
                }
            }
            if (handle.isCancelled || operation.isCancelled) {
                throw DownloadCancelledException(safeKey)
            }
        } finally {
            clearWaitNotice(safeKey)
        }
    }

    /** Records one real Graph 429/503 answer on the shared gate using the current cap. */
    private fun recordGraphThrottle(retryAfterSeconds: Long?): OneDriveThrottleGate.ThrottleOutcome =
        throttleGate.recordThrottle(retryAfterSeconds, maxThrottleWaitSeconds)

    /**
     * Waits for the shared gate, or throws [GraphThrottleCooldownException] in a long (> cap)
     * cooldown. Wait slices are <= [RETRY_DELAY_CANCEL_POLL_MS] and re-check
     * `handle/operation.isCancelled`, so a flag-only cancel is honoured within 500 ms virtual
     * time. Publishes the existing [DownloadWaitReason.THROTTLED] notice; [initialWaitMillis]
     * keeps the first notice's total equal to the entry's own Retry-After for the 1 s contract.
     */
    private suspend fun awaitSharedThrottlePermit(
        safeKey: String,
        handle: ActiveDownloadHandle,
        operation: ActiveOperation,
        attempt: Int,
        initialWaitMillis: Long? = null
    ) {
        var published: DownloadWaitNotice? = null
        var shownSeconds = 0L
        try {
            while (true) {
                if (handle.isCancelled || operation.isCancelled) {
                    throw DownloadCancelledException(safeKey)
                }
                currentCoroutineContext().ensureActive()
                when (val permit = throttleGate.check()) {
                    OneDriveThrottleGate.Permit.Proceed -> return
                    is OneDriveThrottleGate.Permit.FastFail ->
                        throw GraphThrottleCooldownException(permit.remainingSeconds)
                    is OneDriveThrottleGate.Permit.Wait -> {
                        val remainingMs = permit.remainingMillis
                        val seconds = waitRemainingSeconds(remainingMs)
                        val previous = published
                        if (previous == null) {
                            val firstWaitMs = initialWaitMillis ?: remainingMs
                            val first = DownloadWaitNotice(
                                attachmentKey = safeKey,
                                reason = DownloadWaitReason.THROTTLED,
                                attempt = attempt,
                                totalMillis = firstWaitMs,
                                remainingMillis = firstWaitMs
                            )
                            published = first
                            shownSeconds = waitRemainingSeconds(firstWaitMs)
                            publishWaitNotice(first)
                        } else if (seconds != shownSeconds) {
                            val updated = previous.copy(
                                totalMillis = maxOf(previous.totalMillis, remainingMs),
                                remainingMillis = remainingMs
                            )
                            published = updated
                            shownSeconds = seconds
                            publishWaitNotice(updated)
                        }
                        delay(minOf(remainingMs, RETRY_DELAY_CANCEL_POLL_MS))
                    }
                }
            }
        } finally {
            clearWaitNotice(safeKey)
        }
    }

    private fun updateState(attachmentKey: String, state: DownloadState) {
        _downloadStates.update { current ->
            if (state is DownloadState.Idle) {
                current - attachmentKey
            } else {
                current + (attachmentKey to state)
            }
        }
        // A terminal state means there is no wait to describe any more.
        if (state !is DownloadState.Downloading) {
            clearWaitNotice(attachmentKey)
        }
    }

    private fun publishWaitNotice(notice: DownloadWaitNotice) {
        _downloadWaitNotices.update { current -> current + (notice.attachmentKey to notice) }
    }

    private fun clearWaitNotice(attachmentKey: String) {
        _downloadWaitNotices.update { current ->
            if (attachmentKey in current) current - attachmentKey else current
        }
    }

    // -------------------------------------------------------------------------
    // CachedDigestMemoInvalidator (cache deletion keeps the MD5 memo honest)
    // -------------------------------------------------------------------------

    override fun invalidateCachedDigest(path: String) {
        md5Memo.invalidate(path)
        runCatching { md5Memo.invalidate(File(path).canonicalPath) }
    }

    override fun invalidateCachedDigestsUnder(directory: File) {
        md5Memo.invalidateUnder(directory)
    }

    override fun invalidateAllCachedDigests() {
        md5Memo.clear()
    }

    private fun atomicMoveFile(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    private fun cleanupFileQuietly(file: File?) {
        if (file == null) return
        runCatching {
            if (file.exists()) file.delete()
        }
    }

    /**
     * Handles a file this operation already moved over the cached copy when the operation ends
     * cancelled. A cache wipe or clear-all discards it; a user cancel keeps it for the next open,
     * which simply does not happen now.
     */
    private suspend fun cleanupCommittedTargetOnCancel(
        operation: ActiveOperation,
        safeKey: String,
        committedTarget: File?
    ) {
        if (committedTarget == null) return
        withContext(NonCancellable) {
            if (operation.discardsCommittedFileOnCancel) {
                cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
            } else {
                runCatching { SafeCrashRecorder.leaveBreadcrumb("onedrive_cancel_kept_committed_copy") }
            }
        }
    }

    companion object {
        private const val TAG = "OneDriveFileManager"
        private val MD5_HEX_REGEX = Regex("^[0-9a-fA-F]{32}$")

        /** Subdirectory of the app cache that holds "仍打开" copies; never `pdf_cache/`. */
        internal const val UNVERIFIED_LOCAL_COPY_DIR_NAME = "unverified_local_copies"

        /** Default temporary-copy directory under the app cache, outside `files/pdf_cache/`. */
        internal fun defaultUnverifiedCopyDir(cacheDir: File): File =
            File(cacheDir, UNVERIFIED_LOCAL_COPY_DIR_NAME)

        /** Total attempts per download (1 initial + 1 whole-file replay) for transient failures. */
        internal const val MAX_TRANSIENT_DOWNLOAD_ATTEMPTS = 2
        /** Extra metadata lookups after a throttled (429/503) answer. */
        internal const val MAX_THROTTLED_RESOLVE_RETRIES = 1
        internal const val DEFAULT_TRANSIENT_RETRY_DELAY_MS = 1_000L
        internal const val DEFAULT_THROTTLE_WAIT_SECONDS = 5L

        /**
         * Default ceiling for one `Retry-After` wait. Above this the retry is abandoned instead of
         * shortening the server's wait, so a request is never re-sent before its Retry-After.
         */
        internal const val DEFAULT_MAX_THROTTLE_WAIT_SECONDS = 120L

        /** Cancellation/clear is polled at this granularity while waiting out a backoff. */
        internal const val RETRY_DELAY_CANCEL_POLL_MS = 500L

        /**
         * Resolves the wait for one Graph 429/503 answer.
         *
         * Returns the server's `Retry-After` in milliseconds (default
         * [DEFAULT_THROTTLE_WAIT_SECONDS] when the header is absent/unparseable, floored at 1s), or
         * **null when the server asks for more than [maxWaitSeconds]**. Null means "do not retry":
         * waiting less than the server asked would re-send too early, which only prolongs the
         * throttle, so the caller surfaces the throttled failure instead.
         */
        internal fun throttleWaitMillis(
            retryAfterSeconds: Long?,
            maxWaitSeconds: Long
        ): Long? {
            val requestedSeconds = (retryAfterSeconds ?: DEFAULT_THROTTLE_WAIT_SECONDS)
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
        internal fun transientDownloadRetryDelayMs(
            t: Throwable,
            maxThrottleWaitSeconds: Long = DEFAULT_MAX_THROTTLE_WAIT_SECONDS
        ): Long? = when {
            t is GraphDownloadHttpException &&
                t.httpCode in OneDriveGraphClient.THROTTLE_HTTP_CODES ->
                throttleWaitMillis(t.retryAfterSeconds, maxThrottleWaitSeconds)
            t is GraphDownloadHttpException -> null
            t is GraphThrottleCooldownException -> null
            t is PreSignedUrlExpiredException ||
                t is GraphUnauthorizedException ||
                t is OneDriveAuthException ||
                t is SafeDownloadException ||
                t is FileNotFoundException -> null
            isStorageFullFailure(t) -> null
            t is IOException -> DEFAULT_TRANSIENT_RETRY_DELAY_MS
            else -> null
        }

        internal fun isValidMd5Hex(value: String?): Boolean =
            !value.isNullOrBlank() && MD5_HEX_REGEX.matches(value.trim())

        /**
         * The only definition of "this file is really offline-usable": a regular file that exists,
         * is readable and is not zero-length. Every `DownloadState.Cached` publication and every
         * "已离线" badge is derived from this check (on an IO dispatcher, never during composition).
         */
        internal fun isReadableLocalFile(file: File?): Boolean {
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
    internal fun isCacheNameCompatible(
        expectedLocalName: String,
        cachedName: String,
        safeKey: String
    ): Boolean {
        if (isKeyFallbackName(cachedName, safeKey)) return false
        return AttachmentNameMatcher.rankForCache(expectedLocalName, cachedName) != NameMatchRank.NONE
    }

        private fun firstValidMd5Hex(vararg candidates: String?): String? =
            candidates.firstNotNullOfOrNull { value ->
                value?.trim()?.takeIf { isValidMd5Hex(it) }
            }

        internal fun computeFileMd5Hex(file: File): String {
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

        fun checkLocalMirrorStatus(
            context: Context,
            mirrorPath: String,
            strings: AppStrings
        ): LocalMirrorStatus {
            val trimmed = mirrorPath.trim()
            if (trimmed.isEmpty()) return classifyLocalMirrorStatus(trimmed)

            if (trimmed.startsWith("content://", ignoreCase = true)) {
                val uri = runCatching { Uri.parse(trimmed) }.getOrNull()
                    ?: return classifyLocalMirrorStatus(trimmed, safUriParseOk = false)
                val displayLabel = formatSafTreeLabel(uri, strings)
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

        fun formatSafTreeLabel(uri: Uri, strings: AppStrings): String {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()
                ?: uri.lastPathSegment
                ?: uri.toString()
            return if (docId.startsWith("primary:", ignoreCase = true)) {
                strings.format(R.string.data_onedrive_file_internal_storage_path, docId.substringAfter(':'))
            } else {
                docId
            }
        }
    }
}
