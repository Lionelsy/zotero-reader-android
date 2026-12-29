package io.github.lionelsy.zoteroreader.data.notes

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.openSafMirrorScanScopeOrNull
import io.github.lionelsy.zoteroreader.domain.NoteImageAttachmentMetadataSource
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLimits
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalFileSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceFailure
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import io.github.lionelsy.zoteroreader.domain.isValidNoteImageAttachmentKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Resolves note image attachment keys from local-only data.
 *
 * The resolver validates each key, loads attachment rows in one batch, rejects non-image or
 * deleted rows, then asks the injected [NoteImageLocalFileSource] for the configured local mirror
 * first and the app-private cache second. It never downloads, syncs or writes cache metadata, and
 * validates every returned image by magic bytes, byte budget and pixel budget before exposing it.
 * Callers receive a deterministic [NoteImageLocalResult] for every unique input key, in input
 * order.
 *
 * No image bytes are cached across calls: every [resolve] reads the local sources again, so a
 * changed mirror file or a cache wipe is visible on the next resolve. The revision hook delegates
 * to [localFiles] when it also implements [NoteImageInvalidationSource] so cache wipes and account
 * changes signal observers to discard previously resolved images.
 */
class NoteImageLocalResolver(
    private val loadAttachments: NoteImageAttachmentMetadataSource,
    private val localFiles: NoteImageLocalFileSource,
    private val limits: NoteImageLimits = NoteImageLimits(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : NoteImageLocalService, NoteImageInvalidationSource {

    private val invalidationDelegate: NoteImageInvalidationSource? =
        localFiles as? NoteImageInvalidationSource
    private val ownRevision = MutableStateFlow(0L)

    override val noteImageRevision: StateFlow<Long> =
        invalidationDelegate?.noteImageRevision ?: ownRevision.asStateFlow()

    override fun invalidateNoteImageState() {
        val delegate = invalidationDelegate
        if (delegate != null) {
            delegate.invalidateNoteImageState()
        } else {
            ownRevision.update { it + 1L }
        }
    }

    override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> {
        val keysInOrder = keys.distinct()
        if (keysInOrder.isEmpty()) return emptyMap()

        val results = HashMap<String, NoteImageLocalResult>(keysInOrder.size)
        val attemptedKeys = ArrayList<String>(minOf(keysInOrder.size, limits.maxImagesPerResolve.coerceAtLeast(0)))
        for (key in keysInOrder) {
            if (!isValidNoteImageAttachmentKey(key)) {
                results[key] = unavailable(key, NoteImageUnavailableReason.INVALID_KEY)
            } else if (attemptedKeys.size >= limits.maxImagesPerResolve) {
                results[key] = unavailable(key, NoteImageUnavailableReason.TOO_MANY_IMAGES)
            } else {
                attemptedKeys.add(key)
            }
        }
        if (attemptedKeys.isEmpty()) return orderedResults(keysInOrder, results)

        val attachmentsByKey: Map<String, AttachmentEntity> = try {
            val rows = withContext(ioDispatcher) { loadAttachments.loadAttachments(attemptedKeys) }
            rows.associateBy { it.key }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            attemptedKeys.forEach { key ->
                results[key] = unavailable(key, NoteImageUnavailableReason.METADATA_UNAVAILABLE)
            }
            return orderedResults(keysInOrder, results)
        }

        var reservedBytes = 0L
        val scanScope = openSafMirrorScanScopeOrNull(localFiles, attemptedKeys)
        val resolveAttempted: suspend () -> Unit = {
            for (key in attemptedKeys) {
                val attachment = attachmentsByKey[key]
                if (attachment == null) {
                    results[key] = unavailable(key, NoteImageUnavailableReason.MISSING_ATTACHMENT)
                    continue
                }
                if (attachment.isDeleted) {
                    results[key] = unavailable(key, NoteImageUnavailableReason.DELETED_ATTACHMENT)
                    continue
                }
                when (classifyImageAttachment(attachment)) {
                    ImageAttachmentKind.NOT_IMAGE -> results[key] = unavailable(key, NoteImageUnavailableReason.NOT_IMAGE_ATTACHMENT)
                    ImageAttachmentKind.UNSUPPORTED_IMAGE -> results[key] = unavailable(key, NoteImageUnavailableReason.UNSUPPORTED_IMAGE_TYPE)
                    ImageAttachmentKind.CANDIDATE -> {
                        val result = resolveCandidate(key, attachment, reservedBytes)
                        if (result is NoteImageLocalResult.Available) reservedBytes += result.sizeBytes
                        results[key] = result
                    }
                }
            }
        }
        if (scanScope != null) { try { scanScope.run { resolveAttempted() } } finally { scanScope.close() } } else resolveAttempted()
        return orderedResults(keysInOrder, results)
    }

    override suspend fun resolveOne(key: String): NoteImageLocalResult =
        resolve(listOf(key))[key] ?: unavailable(key, NoteImageUnavailableReason.INVALID_KEY)

    private suspend fun resolveCandidate(
        key: String,
        attachment: AttachmentEntity,
        reservedBytes: Long
    ): NoteImageLocalResult {
        val mirrorResult = readSource(
            fallbackSource = NoteImageLocalSource.DIRECT_MIRROR
        ) {
            localFiles.readMirrorImage(
                attachment = attachment,
                safeKey = key,
                maxBytes = limits.maxBytesPerImage
            )
        }

        var mirrorFailure: NoteImageUnavailableReason? = null
        when (mirrorResult) {
            is NoteImageLocalSourceResult.Found -> {
                return validateBytes(
                    key = key,
                    source = mirrorResult.source,
                    bytes = mirrorResult.bytes,
                    reservedBytes = reservedBytes
                )
            }
            is NoteImageLocalSourceResult.Unavailable -> {
                if (mirrorResult.failure == NoteImageLocalSourceFailure.TOO_LARGE) {
                    return unavailable(key, NoteImageUnavailableReason.IMAGE_TOO_LARGE)
                }
                mirrorFailure = mapSourceFailure(mirrorResult.failure)
            }
            is NoteImageLocalSourceResult.Missing -> Unit
        }

        val cacheResult = readSource(
            fallbackSource = NoteImageLocalSource.APP_CACHE
        ) {
            localFiles.readCachedImage(
                attachment = attachment,
                safeKey = key,
                maxBytes = limits.maxBytesPerImage
            )
        }

        return when (cacheResult) {
            is NoteImageLocalSourceResult.Found -> validateBytes(
                key = key,
                source = NoteImageLocalSource.APP_CACHE,
                bytes = cacheResult.bytes,
                reservedBytes = reservedBytes
            )
            is NoteImageLocalSourceResult.Unavailable -> {
                val cacheFailure = if (cacheResult.failure == NoteImageLocalSourceFailure.TOO_LARGE) {
                    NoteImageUnavailableReason.IMAGE_TOO_LARGE
                } else {
                    mapSourceFailure(cacheResult.failure)
                }
                unavailable(key, mirrorFailure ?: cacheFailure)
            }
            is NoteImageLocalSourceResult.Missing -> {
                unavailable(key, mirrorFailure ?: NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND)
            }
        }
    }

    private suspend fun readSource(
        fallbackSource: NoteImageLocalSource,
        block: suspend () -> NoteImageLocalSourceResult
    ): NoteImageLocalSourceResult = try {
        withContext(ioDispatcher) { block() }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        NoteImageLocalSourceResult.Unavailable(
            source = fallbackSource,
            failure = NoteImageLocalSourceFailure.FILE_UNREADABLE
        )
    }

    private fun validateBytes(
        key: String,
        source: NoteImageLocalSource,
        bytes: ByteArray,
        reservedBytes: Long
    ): NoteImageLocalResult {
        if (bytes.size.toLong() > limits.maxBytesPerImage) {
            return unavailable(key, NoteImageUnavailableReason.IMAGE_TOO_LARGE)
        }
        if (bytes.isEmpty()) {
            return unavailable(key, NoteImageUnavailableReason.INVALID_IMAGE_DATA)
        }
        val header = NoteImageFormat.inspect(bytes)
            ?: return unavailable(key, NoteImageUnavailableReason.INVALID_IMAGE_DATA)
        val pixels = header.width.toLong() * header.height.toLong()
        if (pixels > limits.maxPixelsPerImage) {
            return unavailable(key, NoteImageUnavailableReason.IMAGE_TOO_MANY_PIXELS)
        }
        if (limits.maxTotalBytes < 0L ||
            reservedBytes < 0L ||
            bytes.size.toLong() > limits.maxTotalBytes - reservedBytes
        ) {
            return unavailable(key, NoteImageUnavailableReason.TOTAL_BYTES_EXCEEDED)
        }
        return NoteImageLocalResult.Available(
            attachmentKey = key,
            source = source,
            mimeType = header.mimeType,
            bytes = bytes,
            width = header.width,
            height = header.height
        )
    }

    private fun classifyImageAttachment(attachment: AttachmentEntity): ImageAttachmentKind {
        val contentType = attachment.contentType
            .substringBefore(';')
            .trim()
            .lowercase(Locale.ROOT)
        return when {
            contentType in SUPPORTED_BITMAP_CONTENT_TYPES -> ImageAttachmentKind.CANDIDATE
            contentType.startsWith("image/") -> ImageAttachmentKind.UNSUPPORTED_IMAGE
            contentType.isEmpty() || contentType == "application/octet-stream" -> {
                classifyFilenameExtension(attachment.filename)
            }
            else -> ImageAttachmentKind.NOT_IMAGE
        }
    }

    private fun classifyFilenameExtension(filename: String): ImageAttachmentKind {
        val basename = filename.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
        val dot = basename.lastIndexOf('.')
        if (dot <= 0 || dot == basename.lastIndex) return ImageAttachmentKind.NOT_IMAGE
        return when (basename.substring(dot + 1).lowercase(Locale.ROOT)) {
            "png", "jpg", "jpeg", "gif", "webp" -> ImageAttachmentKind.CANDIDATE
            "svg" -> ImageAttachmentKind.UNSUPPORTED_IMAGE
            else -> ImageAttachmentKind.NOT_IMAGE
        }
    }

    private fun mapSourceFailure(failure: NoteImageLocalSourceFailure): NoteImageUnavailableReason =
        when (failure) {
            NoteImageLocalSourceFailure.FOLDER_UNAVAILABLE ->
                NoteImageUnavailableReason.LOCAL_FOLDER_UNAVAILABLE
            NoteImageLocalSourceFailure.SAF_PERMISSION_REVOKED ->
                NoteImageUnavailableReason.SAF_PERMISSION_REVOKED
            NoteImageLocalSourceFailure.SAF_UNAVAILABLE ->
                NoteImageUnavailableReason.SAF_UNAVAILABLE
            NoteImageLocalSourceFailure.MATCH_REFUSED ->
                NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND
            NoteImageLocalSourceFailure.FILE_UNREADABLE ->
                NoteImageUnavailableReason.LOCAL_FILE_UNREADABLE
            NoteImageLocalSourceFailure.TOO_LARGE ->
                NoteImageUnavailableReason.IMAGE_TOO_LARGE
            NoteImageLocalSourceFailure.CACHE_UNVERIFIED ->
                NoteImageUnavailableReason.LOCAL_COPY_UNVERIFIED
            NoteImageLocalSourceFailure.BUSY ->
                NoteImageUnavailableReason.LOCAL_SOURCE_BUSY
        }

    private fun unavailable(
        key: String,
        reason: NoteImageUnavailableReason
    ): NoteImageLocalResult = NoteImageLocalResult.Unavailable(key, reason)

    private fun orderedResults(
        keysInOrder: List<String>,
        results: Map<String, NoteImageLocalResult>
    ): Map<String, NoteImageLocalResult> {
        val ordered = LinkedHashMap<String, NoteImageLocalResult>(keysInOrder.size)
        for (key in keysInOrder) {
            ordered[key] = results.getValue(key)
        }
        return ordered
    }

    private enum class ImageAttachmentKind {
        CANDIDATE,
        NOT_IMAGE,
        UNSUPPORTED_IMAGE
    }

    private companion object {
        val SUPPORTED_BITMAP_CONTENT_TYPES = setOf(
            "image/png",
            "image/jpeg",
            "image/jpg",
            "image/gif",
            "image/webp"
        )
    }
}
