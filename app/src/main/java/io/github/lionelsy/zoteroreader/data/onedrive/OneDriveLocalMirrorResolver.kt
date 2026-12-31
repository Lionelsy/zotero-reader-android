package io.github.lionelsy.zoteroreader.data.onedrive

import android.util.Log
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearIncompleteException
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.util.UUID

private const val TAG = "OneDriveFileManager"

internal class OneDriveLocalMirrorResolver(
    private val cacheRootDir: File,
    private val metadataStore: AttachmentCacheMetadataStore,
    private val prefs: AppPreferences,
    private val strings: AppStrings,
    private val state: OneDriveDownloadStateChannel,
    private val registry: OneDriveDownloadRegistry,
    private val cacheResolver: OneDriveCacheResolver,
    private val commitSupport: OneDriveCacheCommitSupport,
    private val stager: OneDriveSafMirrorStager,
    private val clock: () -> Long,
    private val cacheLimitProvider: () -> Long,
    private val onDownloadCommitCheckpoint: () -> ((DownloadCommitCheckpoint) -> Unit)?,
    private val safDocumentAccess: () -> SafMirrorDocumentAccess,
    private val ioDispatcher: () -> CoroutineDispatcher,
    private val unverifiedCopyDir: File,
    private val unverifiedCopyLister: (File) -> Array<File>?,
    private val unverifiedCopyDeleter: (File) -> Boolean
) {
    internal suspend fun resolveLocalMirrorFile(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation,
        recordOpen: Boolean,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget? = null
    ): File? {
        registry.ensureOperationActive(operation, safeKey)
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
    internal fun resolveDirectMirrorFile(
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
     * Resolves an attachment inside a user-authorized SAF document tree (`content://...`) on
     * Android 10+ (scoped storage compliant, strictly read-only) and stages a validated local copy
     * under `files/pdf_cache/{KEY}/` so [android.graphics.pdf.PdfRenderer] and [FileProvider] can
     * read it with zero network traffic while LRU cache eviction keeps disk bounded.
     *
     * Returns `null` when the folder holds no usable copy of the attachment, including when the
     * local file is not allowed to displace the cached copy; the caller then resolves from the
     * app cache and, if configured, OneDrive.
     */
    internal suspend fun resolveSafMirrorFile(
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
        val identity = publishIdentityOf(safeKey, dbRow, registry.clearEpoch.get())
        val selectedDoc = safDocumentAccess().selectDocument(safeKey, dbRow, treeUriString, operation) ?: return null
        // Lightweight revalidation BEFORE filename, alreadyFresh, budget or `saf:` ETag decisions.
        val matchedDoc = safDocumentAccess().revalidateDocument(safeKey, dbRow, treeUriString, selectedDoc, operation)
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
            ?.takeIf { cacheResolver.isInsideAttachmentKeyDir(safeKey, it) && OneDriveFileManager.isReadableLocalFile(it) && ownership.allows(it, attachmentDir, dbRow.localCachePath) }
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
                cacheResolver.cachedFileMatchesExpectedMd5(targetFile, expectedMd5, operation, safeKey) == true)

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
                val safPreStageDecision = decidePublish(identity, safPreStageRow, registry.clearEpoch.get())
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
                // The copy is judged before it replaces anything: see [OneDriveSafMirrorStager.stageMirrorCopy].
                val stage = try {
                    stager.stageMirrorCopy(
                        openStream = {
                            safDocumentAccess().openStream(treeUriString, matchedDoc)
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

            registry.ensureOperationActive(operation, safeKey)
            val safPreCommitRead = readRowSafely(metadataStore, safeKey)
            val safPreCommitRow = (safPreCommitRead as? RowRead.Found)?.row
            // B-04-3 / W1E-C2-N7: alreadyFresh ignores the global epoch (an unrelated key clear must
            // not turn a valid fresh hit into EPOCH_CHANGED); row identity checks still apply.
            val safEpochForDecision = if (alreadyFresh) identity.clearEpoch else registry.clearEpoch.get()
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
                                commitSupport.rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, dbRow.parentItemKey)
                            }
                            PublishRejectionReason.UNEXPECTED_ROW_COUNT
                        } else {
                            commitSupport.rejectionReasonAfterFailedUpdate(safeKey, identity, epoch = safEpochForDecision)
                        }
                        if (!alreadyFresh) {
                            commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                            PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                        }
                        state.updateState(safeKey, DownloadState.Idle)
                        computed
                    }
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        if (!alreadyFresh) {
                            commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                            PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                        }
                        state.updateState(safeKey, DownloadState.Idle)
                        safCommittedTarget = null
                    }
                    throw t
                }
                safCommittedTarget = null
                throw AttachmentIdentityChangedException(reason)
            }
            safCommittedTarget = null
            onDownloadCommitCheckpoint()?.invoke(DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN)

            if (operation.isCancelled || !currentCoroutineContext().isActive) {
                if (!alreadyFresh) {
                    if (operation.discardsCommittedFileOnCancel || registry.clearEpoch.get() != identity.clearEpoch) {
                        withContext(NonCancellable) {
                            commitSupport.rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, dbRow.parentItemKey)
                            commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                            PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                            state.updateState(safeKey, DownloadState.Idle)
                        }
                    } else {
                        prefetchReservation?.commit()
                    }
                }
                throw DownloadCancelledException(safeKey)
            }
            if (!alreadyFresh && registry.clearEpoch.get() != identity.clearEpoch) {
                withContext(NonCancellable) {
                    commitSupport.rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, dbRow.parentItemKey)
                    commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    state.updateState(safeKey, DownloadState.Idle)
                }
                throw AttachmentIdentityChangedException(PublishRejectionReason.EPOCH_CHANGED)
            }
            if (!alreadyFresh && !OneDriveFileManager.isReadableLocalFile(targetFile)) {
                withContext(NonCancellable) {
                    commitSupport.rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, dbRow.parentItemKey)
                    commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    state.updateState(safeKey, DownloadState.Idle)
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
                        activeAttachmentKeys = { registry.activeOperationKeys().toSet() }
                    )
                    outcome?.let {
                        state.invalidateCachedStates(it.evictedKeys + it.clearedMissingKeys)
                        if (it.evictedCount > 0 || it.clearedMissingKeys.isNotEmpty()) {
                            state.invalidateNoteImageState()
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
            state.updateState(safeKey, DownloadState.Idle)
            withContext(NonCancellable) {
                commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, safCommittedTarget)
                safCommittedTarget = null
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
            }
            throw t
        } finally {
            prefetchReservation?.releaseAll()
        }
    }

    internal suspend fun hasLocalMirrorCopyForPrefetch(attachment: AttachmentEntity): Boolean {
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
        if (!safDocumentAccess().isAvailable) return false
        return try {
            safDocumentAccess().selectDocument(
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
    internal suspend fun openUnverifiedLocalCopy(attachment: AttachmentEntity): Result<File> {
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
                withContext(ioDispatcher()) {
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

        if (!safDocumentAccess().isAvailable) {
            return Result.failure(LocalMirrorUnavailableException(mirrorPath, strings))
        }
        return try {
            withContext(ioDispatcher()) {
                currentCoroutineContext().ensureActive()
                val selected = safDocumentAccess().selectDocument(
                    safeKey = safeKey,
                    attachment = attachment,
                    treeUriString = mirrorPath,
                    // No cache operation is registered for this copy: it writes nothing that a
                    // cache wipe must roll back, and the reader request's Job cancels it.
                    operation = null
                ) ?: return@withContext Result.failure(
                    LocalMirrorAttachmentMissingException(mirrorPath, strings)
                )
                val document = safDocumentAccess().revalidateDocument(safeKey, attachment, mirrorPath, selected, null)
                    ?: return@withContext Result.failure(LocalMirrorAttachmentMissingException(mirrorPath, strings))
                stager.stageUnverifiedLocalCopy(
                    safeKey = safeKey,
                    filename = document.displayName.ifBlank { attachment.filename },
                    isPdf = attachment.isPdf(),
                    openStream = {
                        safDocumentAccess().openStream(mirrorPath, document)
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
    internal suspend fun clearUnverifiedLocalCopies(): Int {
        val report = clearUnverifiedLocalCopiesWithReport()
        if (!report.isComplete) throw PdfCacheClearIncompleteException(report)
        return report.deletedFileCount
    }
    internal suspend fun clearUnverifiedLocalCopiesWithReport(): PdfCacheClearReport = withContext(ioDispatcher()) {
        val root = unverifiedCopyDir
        if (!root.exists() && !Files.isSymbolicLink(root.toPath())) return@withContext PdfCacheClearReport()
        deleteRecursivelyCountingRegularFiles(root, unverifiedCopyLister, unverifiedCopyDeleter, countsAsCachedFile = { true })
    }
}
