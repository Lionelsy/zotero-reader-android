package io.github.lionelsy.zoteroreader.domain

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import kotlinx.coroutines.flow.StateFlow

/** Where the bytes of a note inline image come from. Only local, already-present data counts. */
enum class NoteImageLocalSource {
    DIRECT_MIRROR,
    SAF_MIRROR,
    APP_CACHE
}

/** Bitmap formats the note image reader can decode; the value is derived from magic bytes. */
enum class NoteImageMime(val value: String) {
    PNG("image/png"),
    JPEG("image/jpeg"),
    GIF("image/gif"),
    WEBP("image/webp")
}

/**
 * Bounds applied to every [NoteImageLocalService.resolve] call so a note with hostile or very
 * large images cannot exhaust memory. All limits are per resolve call.
 */
data class NoteImageLimits(
    val maxBytesPerImage: Long = 5L * 1024L * 1024L,
    val maxTotalBytes: Long = 20L * 1024L * 1024L,
    val maxPixelsPerImage: Long = 16_000_000L,
    val maxImagesPerResolve: Int = 32
)

/** Why a note image attachment cannot be shown from local data. */
enum class NoteImageUnavailableReason {
    INVALID_KEY,
    MISSING_ATTACHMENT,
    DELETED_ATTACHMENT,
    NOT_IMAGE_ATTACHMENT,
    UNSUPPORTED_IMAGE_TYPE,
    LOCAL_FOLDER_UNAVAILABLE,
    SAF_PERMISSION_REVOKED,
    SAF_UNAVAILABLE,
    LOCAL_FILE_NOT_FOUND,
    LOCAL_FILE_UNREADABLE,
    LOCAL_COPY_UNVERIFIED,
    IMAGE_TOO_LARGE,
    IMAGE_TOO_MANY_PIXELS,
    INVALID_IMAGE_DATA,
    TOTAL_BYTES_EXCEEDED,
    TOO_MANY_IMAGES,
    LOCAL_SOURCE_BUSY,
    METADATA_UNAVAILABLE
}

/**
 * Outcome for one note image attachment key. [Available] carries validated bytes and their
 * dimensions; [Unavailable] carries no bytes and never exposes filesystem paths or raw errors.
 */
sealed interface NoteImageLocalResult {
    val attachmentKey: String

    data class Available(
        override val attachmentKey: String,
        val source: NoteImageLocalSource,
        val mimeType: NoteImageMime,
        val bytes: ByteArray,
        val width: Int,
        val height: Int
    ) : NoteImageLocalResult {
        val sizeBytes: Long get() = bytes.size.toLong()
    }

    data class Unavailable(
        override val attachmentKey: String,
        val reason: NoteImageUnavailableReason
    ) : NoteImageLocalResult
}

/** Batched attachment metadata lookup; production delegates to the Room attachment table. */
fun interface NoteImageAttachmentMetadataSource {
    suspend fun loadAttachments(keys: List<String>): List<AttachmentEntity>
}

/** Why a local file source could not hand back the image bytes. */
enum class NoteImageLocalSourceFailure {
    FOLDER_UNAVAILABLE,
    SAF_PERMISSION_REVOKED,
    SAF_UNAVAILABLE,
    MATCH_REFUSED,
    FILE_UNREADABLE,
    TOO_LARGE,
    CACHE_UNVERIFIED,
    BUSY
}

/** Result from one local-only file source: a mirror (direct/SAF) or the app-private cache. */
sealed interface NoteImageLocalSourceResult {
    val source: NoteImageLocalSource

    data class Found(
        override val source: NoteImageLocalSource,
        val bytes: ByteArray
    ) : NoteImageLocalSourceResult

    data class Missing(
        override val source: NoteImageLocalSource
    ) : NoteImageLocalSourceResult

    data class Unavailable(
        override val source: NoteImageLocalSource,
        val failure: NoteImageLocalSourceFailure
    ) : NoteImageLocalSourceResult
}

/**
 * Read-only local file seam for note images. Implementations must never download, sync or write
 * cache metadata; they only read the configured local folder (or staged cache copy) within bounds.
 */
interface NoteImageLocalFileSource {
    suspend fun readMirrorImage(
        attachment: AttachmentEntity,
        safeKey: String,
        maxBytes: Long
    ): NoteImageLocalSourceResult

    suspend fun readCachedImage(
        attachment: AttachmentEntity,
        safeKey: String,
        maxBytes: Long
    ): NoteImageLocalSourceResult
}

/** Resolves note image attachment keys to validated local-only bytes. */
interface NoteImageLocalService {
    suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult>
    suspend fun resolveOne(key: String): NoteImageLocalResult
}

/**
 * Optional notification hook for local note image state changes.
 *
 * [noteImageRevision] increments whenever locally resolved image bytes or attachment metadata
 * may have changed: cache wipes, cache eviction, attachment removal, sync completion, account
 * switch or the app returning to the foreground. Observers must discard already resolved image
 * results and rendered note documents built from them, then resolve again from local-only
 * sources. Implementations must not trigger a download, sync or upload from this hook.
 */
interface NoteImageInvalidationSource {
    val noteImageRevision: StateFlow<Long>
    fun invalidateNoteImageState()
}

/**
 * Attachment keys referenced by `data-attachment-key` are Zotero keys: ASCII letters and digits
 * only, at most 64 characters. No trimming, separators, dots, whitespace or control characters are
 * accepted, so an untrusted note cannot smuggle a path segment into local resolution.
 */
internal fun isValidNoteImageAttachmentKey(key: String): Boolean {
    if (key.isEmpty() || key.length > 64) return false
    for (ch in key) {
        val asciiLetter = ch in 'a'..'z' || ch in 'A'..'Z'
        val asciiDigit = ch in '0'..'9'
        if (!asciiLetter && !asciiDigit) return false
    }
    return true
}
