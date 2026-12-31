package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID

internal class OneDriveSafMirrorStager(
    private val progressStateIntervalMs: () -> Long,
    private val state: OneDriveDownloadStateChannel,
    private val registry: OneDriveDownloadRegistry,
    private val cacheResolver: OneDriveCacheResolver,
    private val commitSupport: OneDriveCacheCommitSupport,
    private val unverifiedCopyDir: File
) {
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
        registry.publishActiveHandle(safeKey, handle)
        operation.attachHandle(handle)
        handle.partFile = partFile
        val progressGate = DownloadProgressGate(progressStateIntervalMs())
        val totalBytes = if (announcedBytes > 0L) announcedBytes else -1L

        // Publish a terminal state only while this staging handle still owns the key, so a newer
        // operation for the same attachment is never hidden by this copy settling.
        fun settleOwnedState(terminal: DownloadState) {
            val owned = registry.removeActiveHandle(safeKey, handle)
            if (owned || registry.activeHandle(safeKey) == null) {
                state.updateState(safeKey, terminal)
            }
        }

        try {
            currentCoroutineContext().ensureActive()
            registry.ensureOperationActive(operation, safeKey)
            if (progressGate.shouldPublish(0L, totalBytes)) {
                state.updateState(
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
                            registry.ensureOperationActive(operation, safeKey)
                            val read = input.read(buffer)
                            currentCoroutineContext().ensureActive()
                            registry.ensureOperationActive(operation, safeKey)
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
                                    state.updateState(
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
                    commitSupport.cleanupFileQuietly(partFile)
                    false
                } else {
                    true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (budget: PrefetchBudgetExceededException) {
                commitSupport.cleanupFileQuietly(partFile)
                throw budget
            } catch (_: Throwable) {
                commitSupport.cleanupFileQuietly(partFile)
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
                cacheResolver.computeFileMd5OffMain(partFile, operation, safeKey)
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
                commitSupport.cleanupFileQuietly(partFile)
                settleOwnedState(DownloadState.Idle)
                return outcome
            }

            registry.ensureOperationActive(operation, safeKey)
            commitSupport.atomicMoveFile(partFile, targetFile)
            if (documentLastModified > 0L) {
                targetFile.setLastModified(documentLastModified)
            }
            cacheResolver.invalidateCachedDigest(targetFile.absolutePath)
            settleOwnedState(
                DownloadState.Cached(safeKey, targetFile, targetFile.length())
            )
            return MirrorStageOutcome.REPLACED
        } catch (ce: CancellationException) {
            commitSupport.cleanupFileQuietly(partFile)
            settleOwnedState(DownloadState.Idle)
            throw ce
        } catch (t: Throwable) {
            commitSupport.cleanupFileQuietly(partFile)
            settleOwnedState(DownloadState.Idle)
            throw t
        } finally {
            handle.partFile = null
            registry.removeActiveHandle(safeKey, handle)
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
            commitSupport.cleanupFileQuietly(partFile)
            throw ce
        } catch (t: Throwable) {
            commitSupport.cleanupFileQuietly(partFile)
            return Result.failure(t)
        }
        if (!copied) {
            commitSupport.cleanupFileQuietly(partFile)
            return Result.failure(IOException("The local file is empty"))
        }

        return try {
            commitSupport.atomicMoveFile(partFile, targetFile)
            Result.success(targetFile)
        } catch (ce: CancellationException) {
            commitSupport.cleanupFileQuietly(partFile)
            throw ce
        } catch (t: Throwable) {
            commitSupport.cleanupFileQuietly(partFile)
            Result.failure(t)
        }
    }
}
