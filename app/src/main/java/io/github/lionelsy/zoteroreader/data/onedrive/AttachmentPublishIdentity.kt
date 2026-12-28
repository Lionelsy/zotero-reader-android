package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import java.io.IOException
import java.util.Locale

/** Immutable publish identity captured when one download / SAF copy / cache-pointer write starts. */
internal data class AttachmentPublishIdentity(
    val attachmentKey: String,
    val expectedVersion: Long,
    val expectedFilename: String,
    /** Normalized once at capture: `md5.orEmpty().trim().lowercase(Locale.ROOT)`. */
    val expectedMd5: String,
    val expectedIsDeleted: Boolean = false,
    val expectedLocalCachePath: String? = null,
    val expectedRemoteETag: String? = null,
    val expectedCachedSizeBytes: Long = 0L,
    val clearEpoch: Long
)

internal enum class PublishRejectionReason {
    DELETED,
    MISSING_ROW,
    EPOCH_CHANGED,
    VERSION_CHANGED,
    FILENAME_CHANGED,
    MD5_CHANGED,
    CLEARED,
    CONDITIONAL_UPDATE_REJECTED,
    UNEXPECTED_ROW_COUNT
}

internal sealed class AttachmentPublishDecision {
    data object Accepted : AttachmentPublishDecision()
    data class Rejected(val reason: PublishRejectionReason) : AttachmentPublishDecision()
}

/** Comparison form of a Zotero MD5: null/blank collapse to "", hex case is folded. */
internal fun normalizePublishMd5(value: String?): String =
    value?.trim()?.lowercase(Locale.ROOT).orEmpty()

internal fun publishIdentityOf(
    attachmentKey: String,
    row: AttachmentEntity,
    clearEpoch: Long
): AttachmentPublishIdentity = AttachmentPublishIdentity(
    attachmentKey = attachmentKey,
    expectedVersion = row.version,
    expectedFilename = row.filename,
    expectedMd5 = normalizePublishMd5(row.md5),
    expectedIsDeleted = row.isDeleted,
    expectedLocalCachePath = row.localCachePath,
    expectedRemoteETag = row.remoteETag,
    expectedCachedSizeBytes = row.cachedSizeBytes,
    clearEpoch = clearEpoch
)

internal fun decidePublish(
    identity: AttachmentPublishIdentity,
    currentRow: AttachmentEntity?,
    currentClearEpoch: Long
): AttachmentPublishDecision {
    if (identity.expectedIsDeleted || currentRow?.isDeleted == true) {
        return AttachmentPublishDecision.Rejected(PublishRejectionReason.DELETED)
    }
    if (currentRow == null) {
        return AttachmentPublishDecision.Rejected(PublishRejectionReason.MISSING_ROW)
    }
    if (currentClearEpoch != identity.clearEpoch) {
        return AttachmentPublishDecision.Rejected(PublishRejectionReason.EPOCH_CHANGED)
    }
    if (currentRow.version != identity.expectedVersion) {
        return AttachmentPublishDecision.Rejected(PublishRejectionReason.VERSION_CHANGED)
    }
    if (currentRow.filename != identity.expectedFilename) {
        return AttachmentPublishDecision.Rejected(PublishRejectionReason.FILENAME_CHANGED)
    }
    if (normalizePublishMd5(currentRow.md5) != identity.expectedMd5) {
        return AttachmentPublishDecision.Rejected(PublishRejectionReason.MD5_CHANGED)
    }
    val snapshotHadCacheColumns = identity.expectedLocalCachePath != null ||
        identity.expectedRemoteETag != null ||
        identity.expectedCachedSizeBytes > 0L
    val rowCacheColumnsCleared = currentRow.localCachePath == null &&
        currentRow.remoteETag == null &&
        currentRow.cachedSizeBytes == 0L
    if (snapshotHadCacheColumns && rowCacheColumnsCleared) {
        return AttachmentPublishDecision.Rejected(PublishRejectionReason.CLEARED)
    }
    return AttachmentPublishDecision.Accepted
}

/** Internal, non-user-facing identity rejection; [message] never contains key, filename or URL. */
internal class AttachmentIdentityChangedException(
    val reason: PublishRejectionReason
) : IOException("Attachment publish identity changed: $reason")
