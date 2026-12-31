package io.github.lionelsy.zoteroreader.data.onedrive

import android.util.Log
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val TAG = "OneDriveFileManager"

internal class OneDriveCacheCommitSupport(
    private val cacheRootDir: File,
    private val metadataStore: AttachmentCacheMetadataStore,
    private val registry: OneDriveDownloadRegistry,
    private val cacheResolver: OneDriveCacheResolver,
    private val clock: () -> Long,
    private val ioDispatcher: () -> CoroutineDispatcher,
    private val availableDiskSpaceProvider: () -> (() -> Long)?
) {
    /**
     * Deletes stale `.part` files inside this attachment's own cache directory only. User mirror
     * files live outside `files/pdf_cache/` and are never touched; [livePartFiles] protects a
     * staging file that belongs to an operation still unwinding.
     */
    internal fun cleanupOrphanPartFiles(safeKey: String, livePartFiles: Set<File>) {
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
    internal suspend fun sweepOrphanPartFiles(): Int = withContext(ioDispatcher()) {
        val liveKeys = registry.activeOperationsSnapshot().mapTo(HashSet()) { it.attachmentKey }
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
    internal suspend fun rollbackCommittedCachePointer(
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
    internal suspend fun cleanupCommittedTargetIfUnreferenced(safeKey: String, targetFile: File?) {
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
    internal suspend fun rejectionReasonAfterFailedUpdate(
        safeKey: String,
        identity: AttachmentPublishIdentity,
        epoch: Long = registry.clearEpoch.get()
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
    internal suspend fun sweepStaleCacheFilesAfterCommit(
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
            val protectedPaths = registry.activeOperationProtectedPaths()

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
                if (cacheResolver.isInsideAttachmentKeyDir(safeKey, previousFile) &&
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

    /**
     * Free bytes on the volume holding the cache, or null when unknown (preflight then skips the
     * check and the write path still maps a real ENOSPC to the storage-specific message). The
     * nearest existing ancestor is probed so a not-yet-created `pdf_cache/` still reports its
     * volume's space.
     */
    internal fun availableDiskSpaceBytesForCache(): Long? {
        availableDiskSpaceProvider()?.let { provider ->
            return runCatching { provider() }.getOrNull()
        }
        var dir: File? = cacheRootDir.absoluteFile
        while (dir != null && !dir.exists()) {
            dir = dir.parentFile
        }
        if (dir == null) return null
        return runCatching { dir.usableSpace }.getOrNull()?.takeIf { it > 0L }
    }

    internal fun atomicMoveFile(source: File, target: File) {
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

    internal fun cleanupFileQuietly(file: File?) {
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
    internal suspend fun cleanupCommittedTargetOnCancel(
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
}
