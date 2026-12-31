package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceFailure
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import io.github.lionelsy.zoteroreader.domain.isValidNoteImageAttachmentKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream

internal class OneDriveNoteImageReader(
    private val cacheRootDir: File,
    private val metadataStore: AttachmentCacheMetadataStore,
    private val prefs: AppPreferences,
    private val registry: OneDriveDownloadRegistry,
    private val cacheResolver: OneDriveCacheResolver,
    private val ioDispatcher: () -> CoroutineDispatcher,
    private val safDocumentAccess: () -> SafMirrorDocumentAccess
) {
    /**
     * Read-only local mirror access for note images. SAF trees are streamed directly instead of
     * being staged into `pdf_cache`, so no cache metadata, LRU pass or download state is touched
     * and the file is never written. A missing or revoked local folder is reported as a typed
     * result; no Graph request is ever made from this path.
     */
    internal suspend fun readMirrorImage(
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

        val operation = registry.registerOperation(safeKey, currentCoroutineContext()[Job])
            ?: return unavailableImageSource(source, NoteImageLocalSourceFailure.BUSY)
        try {
            return withContext(ioDispatcher()) {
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
            registry.unregisterOperation(operation)
        }
    }

    /**
     * Read-only app-cache access for note images. The newest metadata row must still exist and be
     * active; usable candidates pass the shared path/key-directory/name checks and optional MD5
     * verification. Rejected or unverified candidates are skipped, never deleted or invalidated.
     */
    internal suspend fun readCachedImage(
        attachment: AttachmentEntity,
        safeKey: String,
        maxBytes: Long
    ): NoteImageLocalSourceResult {
        if (!isValidNoteImageAttachmentKey(safeKey) || attachment.key != safeKey) {
            return NoteImageLocalSourceResult.Missing(NoteImageLocalSource.APP_CACHE)
        }
        val operation = registry.registerOperation(safeKey, currentCoroutineContext()[Job])
            ?: return unavailableImageSource(NoteImageLocalSource.APP_CACHE, NoteImageLocalSourceFailure.BUSY)
        try {
            return withContext(ioDispatcher()) {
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
            registry.unregisterOperation(operation)
        }
    }

    private fun readDirectMirrorImage(
        safeKey: String,
        attachment: AttachmentEntity,
        mirrorPath: String,
        operation: ActiveOperation,
        maxBytes: Long
    ): NoteImageLocalSourceResult {
        registry.ensureOperationActive(operation, safeKey)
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
                registry.ensureOperationActive(operation, safeKey)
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
        registry.ensureOperationActive(operation, safeKey)
        if (!safDocumentAccess().isAvailable) {
            return unavailableImageSource(NoteImageLocalSource.SAF_MIRROR, NoteImageLocalSourceFailure.SAF_UNAVAILABLE)
        }
        val document = try {
            val selected = safDocumentAccess().selectDocument(safeKey, attachment, treeUriString, operation)
            if (selected == null) null else safDocumentAccess().revalidateDocument(safeKey, attachment, treeUriString, selected, operation)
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
            safDocumentAccess().openStream(treeUriString, document).use { input ->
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
                registry.ensureOperationActive(operation, safeKey)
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
            registry.ensureOperationActive(operation, safeKey)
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
                    cacheResolver.cachedFileMatchesExpectedMd5(file, expectedMd5, operation, safeKey)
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
                    registry.ensureOperationActive(operation, safeKey)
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
}
