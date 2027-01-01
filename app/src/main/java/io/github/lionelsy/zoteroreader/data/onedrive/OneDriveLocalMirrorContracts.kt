package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.SafeUserMessageException
import java.io.File
import java.io.IOException
import java.io.InputStream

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
