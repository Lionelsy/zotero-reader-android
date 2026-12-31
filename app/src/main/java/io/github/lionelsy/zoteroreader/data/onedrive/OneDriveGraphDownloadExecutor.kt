package io.github.lionelsy.zoteroreader.data.onedrive

import android.util.Log
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.SecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

private const val TAG = "OneDriveFileManager"

internal class OneDriveGraphDownloadExecutor(
    private val graphClient: OneDriveGraphClient,
    private val authService: OneDriveAuthService,
    private val cacheRootDir: File,
    private val metadataStore: AttachmentCacheMetadataStore,
    private val prefs: AppPreferences,
    private val strings: AppStrings,
    private val state: OneDriveDownloadStateChannel,
    private val registry: OneDriveDownloadRegistry,
    private val commitSupport: OneDriveCacheCommitSupport,
    private val cacheResolver: OneDriveCacheResolver,
    private val throttle: OneDriveDownloadThrottle,
    private val clock: () -> Long,
    private val cacheLimitProvider: () -> Long,
    private val progressStateIntervalMs: () -> Long,
    private val onDownloadCommitCheckpoint: () -> ((DownloadCommitCheckpoint) -> Unit)?,
    private val maxThrottleWaitSeconds: () -> Long
) {
    /**
     * [recordOpen] is `false` for a collection prefetch, which must not look like a read.
     * [protectedAttachmentKeys] is added to the protection of every eviction pass this download
     * triggers, so a batch that fills the cache cannot evict the PDF the reader is showing.
     */
    internal suspend fun downloadFromOneDriveLocked(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation,
        recordOpen: Boolean,
        protectedAttachmentKeys: Set<String>,
        prefetchBudget: PrefetchDownloadBudget? = null
    ): Result<File> {
        val handle = ActiveDownloadHandle(safeKey)
        registry.publishActiveHandle(safeKey, handle)
        operation.attachHandle(handle)
        // Coalesces the burst of per-chunk `Downloading` copies; terminal states bypass it.
        val progressGate = DownloadProgressGate(progressStateIntervalMs())
        var partFile: File? = null
        var attachmentDir: File? = null
        var committedTarget: File? = null
        val downloadReservation = prefetchBudget?.newReservation()

        // Set once the transfer holds a slot; the permit goes back exactly then, and never for a
        // download that was cancelled while still waiting for one.
        var slotTaken = false
        return try {
            registry.ensureOperationActive(operation, safeKey)
            val startRowRead = readRowSafely(metadataStore, safeKey)
            val startRow = (startRowRead as? RowRead.Found)?.row
            if (startRow == null || startRow.isDeleted) {
                state.updateState(safeKey, DownloadState.Idle)
                return Result.failure(
                    AttachmentIdentityChangedException(
                        if (startRow?.isDeleted == true) PublishRejectionReason.DELETED else PublishRejectionReason.MISSING_ROW
                    )
                )
            }
            val identity = publishIdentityOf(safeKey, startRow, registry.clearEpoch.get())
            // No usable cache or mirror copy exists at this point. When the row already carries a
            // positive size and it cannot fit the remaining prefetch budget, skip before even the
            // metadata lookup so no request is sent for an attachment that would be discarded.
            val knownSize = attachment.cachedSizeBytes
            if (prefetchBudget != null &&
                knownSize > 0L &&
                !prefetchBudget.canFit(knownSize)
            ) {
                state.updateState(safeKey, DownloadState.Idle)
                return Result.failure(PrefetchBudgetExceededException(safeKey))
            }
            // Budget exhausted: skip remaining remote candidates (incl. unknown-size rows with
            // `cachedSizeBytes <= 0`) before slot/token/metadata; local hits already returned.
            if (prefetchBudget != null && prefetchBudget.remainingBytes <= 0L) {
                state.updateState(safeKey, DownloadState.Idle)
                return Result.failure(PrefetchBudgetExceededException(safeKey))
            }
            state.updateState(safeKey, DownloadState.Downloading(safeKey, bytesRead = 0L, totalBytes = -1L))

            throttle.awaitDownloadSlot(operation, handle, safeKey)
            slotTaken = true
            // The queue may have handed over the slot after the cancel landed, and a slot that
            // was free from the start says nothing about a cancel either.
            registry.ensureOperationActive(operation, safeKey)

            var accessToken = authService.getValidAccessToken().getOrElse { err ->
                val message = safeDownloadFailureMessage(err, strings)
                state.updateState(safeKey, DownloadState.Failed(safeKey, message, isNotFound = false))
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
                    throttle.awaitSharedThrottlePermit(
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
                    state.updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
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
                val outcome = throttle.recordGraphThrottle(throttleError.retryAfterSeconds)
                if (throttledResolveRetries >= OneDriveFileManager.MAX_THROTTLED_RESOLVE_RETRIES) break
                if (outcome.ownWaitMillis == null) break
                throttledResolveRetries++
                runCatching { SafeCrashRecorder.leaveBreadcrumb("onedrive_throttle_wait:$throttledResolveRetries") }
                progressGate.reset()
                state.updateState(safeKey, DownloadState.Downloading(safeKey, bytesRead = 0L, totalBytes = -1L))
                try {
                    throttle.awaitSharedThrottlePermit(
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
                state.updateState(safeKey, DownloadState.Failed(safeKey, safeErrMsg, isNotFound = false))
                return Result.failure(SafeDownloadException(safeErrMsg))
            } else when (val resolved = resolveResult) {
                is GraphResolveResult.Found -> resolved.item
                is GraphResolveResult.NotFound -> {
                    val safeNotFoundMsg = SecretRedactor.redactText(resolved.message)
                    state.updateState(safeKey, DownloadState.Failed(safeKey, safeNotFoundMsg, isNotFound = true))
                    // Keep the reason-specific text (e.g. WRONG_NAME_ONLY's actual candidates)
                    // visible to the reader snackbar, not only the inline detail banner.
                    return Result.failure(SafeAttachmentNotFoundException(safeNotFoundMsg))
                }
                is GraphResolveResult.Unauthorized -> {
                    val msg = strings[R.string.data_onedrive_file_auth_expired_open_settings]
                    state.updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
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
                    state.updateState(safeKey, DownloadState.Failed(safeKey, safeErrMsg, isNotFound = false))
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
                state.updateState(safeKey, DownloadState.Idle)
                return Result.failure(PrefetchBudgetExceededException(safeKey))
            }
            if (prefetchBudget != null && declaredSize <= 0L && prefetchBudget.remainingBytes <= 0L) {
                state.updateState(safeKey, DownloadState.Idle)
                return Result.failure(PrefetchBudgetExceededException(safeKey))
            }
            if (declaredSize > 0L) {
                val freeBytes = commitSupport.availableDiskSpaceBytesForCache()
                if (freeBytes != null && freeBytes < declaredSize) {
                    val msg = strings[R.string.data_onedrive_file_storage_insufficient]
                    runCatching { SafeCrashRecorder.leaveBreadcrumb("onedrive_download_insufficient_storage") }
                    state.updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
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
            commitSupport.cleanupOrphanPartFiles(safeKey, emptySet())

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
                    state.updateState(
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
                    throttle.awaitSharedThrottlePermit(safeKey, handle, operation, attempt)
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
                    commitSupport.cleanupFileQuietly(tempPartFile)
                    downloadReservation?.releaseAll()
                    try {
                        throttle.awaitSharedThrottlePermit(safeKey, handle, operation, attempt)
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
                            commitSupport.cleanupFileQuietly(tempPartFile)
                            downloadReservation?.releaseAll()
                            accessToken = authService.forceRefreshAccessToken().getOrElse { err ->
                                val msg = safeDownloadFailureMessage(err, strings)
                                state.updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
                                val safeErr = if (err is OneDriveAuthException) err else safeDownloadException(err, msg)
                                return Result.failure(safeErr)
                            }
                            throttle.awaitSharedThrottlePermit(safeKey, handle, operation, attempt)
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
                        commitSupport.cleanupFileQuietly(tempPartFile)
                        downloadReservation?.releaseAll()
                        accessToken = authService.forceRefreshAccessToken().getOrElse { err ->
                            val msg = safeDownloadFailureMessage(err, strings)
                            state.updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
                            val safeErr = if (err is OneDriveAuthException) err else safeDownloadException(err, msg)
                            return Result.failure(safeErr)
                        }
                        throttle.awaitSharedThrottlePermit(safeKey, handle, operation, attempt)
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
                        throttle.recordGraphThrottle((t as GraphDownloadHttpException).retryAfterSeconds)
                    } else {
                        null
                    }
                    val delayMs = OneDriveFileManager.transientDownloadRetryDelayMs(t, maxThrottleWaitSeconds())
                    if (delayMs == null || attempt >= OneDriveFileManager.MAX_TRANSIENT_DOWNLOAD_ATTEMPTS ||
                        handle.isCancelled || operation.isCancelled
                    ) {
                        throw t
                    }
                    commitSupport.cleanupFileQuietly(tempPartFile)
                    downloadReservation?.releaseAll()
                    runCatching { SafeCrashRecorder.leaveBreadcrumb("onedrive_download_retry:$attempt") }
                    progressGate.reset()
                    state.updateState(safeKey, DownloadState.Downloading(safeKey, bytesRead = 0L, totalBytes = -1L))
                    if (throttled) {
                        throttle.awaitSharedThrottlePermit(
                            safeKey = safeKey,
                            handle = handle,
                            operation = operation,
                            attempt = attempt,
                            initialWaitMillis = throttleOutcome?.ownWaitMillis
                        )
                    } else {
                        throttle.awaitCancellableRetryDelay(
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
            val partMd5 = if (zoteroMd5 == null) null else cacheResolver.computeFileMd5OffMain(tempPartFile, operation, safeKey)
            val acceptedMismatch = partMd5 != null && zoteroMd5 != null && !partMd5.equals(zoteroMd5, ignoreCase = true)

            val preMoveRead = readRowSafely(metadataStore, safeKey)
            val preMoveRow = (preMoveRead as? RowRead.Found)?.row
            val preMoveDecision = decidePublish(identity, preMoveRow, registry.clearEpoch.get())
            if (preMoveDecision is AttachmentPublishDecision.Rejected) {
                throw AttachmentIdentityChangedException(preMoveDecision.reason)
            }

            registry.ensureOperationActive(operation, safeKey)
            commitSupport.atomicMoveFile(tempPartFile, targetFile)
            partFile = null
            operation.partFile = null
            committedTarget = targetFile
            CacheOwnership.ensureMarker(resolvedAttachmentDir, prefs)
            // A freshly written file must never be validated against a memo entry for an older copy.
            cacheResolver.invalidateCachedDigest(targetFile.absolutePath)
            onDownloadCommitCheckpoint()?.invoke(DownloadCommitCheckpoint.FILE_REPLACED)

            // A cache wipe that landed during the move must not publish a cache pointer. An
            // ordinary cancel keeps the committed copy for the next open, so it continues to the
            // conditional pointer write below; only a wipe/discard exits early here.
            if ((handle.isCancelled || operation.isCancelled) &&
                operation.discardsCommittedFileOnCancel
            ) {
                committedTarget = null
                withContext(NonCancellable) {
                    commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    state.updateState(safeKey, DownloadState.Idle)
                }
                throw DownloadCancelledException(safeKey)
            }

            val preCommitRead = readRowSafely(metadataStore, safeKey)
            val preCommitRow = (preCommitRead as? RowRead.Found)?.row
            val preCommitDecision = decidePublish(identity, preCommitRow, registry.clearEpoch.get())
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
                            commitSupport.rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, attachment.parentItemKey)
                            PublishRejectionReason.UNEXPECTED_ROW_COUNT
                        } else {
                            commitSupport.rejectionReasonAfterFailedUpdate(safeKey, identity)
                        }
                    }
                } catch (t: Throwable) {
                    withContext(NonCancellable) {
                        commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                        PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                        state.updateState(safeKey, DownloadState.Idle)
                        committedTarget = null
                    }
                    throw t
                }
                withContext(NonCancellable) {
                    commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    state.updateState(safeKey, DownloadState.Idle)
                }
                committedTarget = null
                return Result.failure(AttachmentIdentityChangedException(reason))
            }
            committedTarget = null
            onDownloadCommitCheckpoint()?.invoke(DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN)

            withContext(NonCancellable) {
                commitSupport.sweepStaleCacheFilesAfterCommit(
                    safeKey = safeKey,
                    attachmentDir = resolvedAttachmentDir,
                    targetFile = targetFile,
                    previousPath = previousPath
                )
            }

            if (handle.isCancelled || operation.isCancelled) {
                if (operation.discardsCommittedFileOnCancel) {
                    withContext(NonCancellable) {
                        commitSupport.rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, attachment.parentItemKey)
                        commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                        PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                        state.updateState(safeKey, DownloadState.Idle)
                    }
                    return Result.failure(DownloadCancelledException(safeKey))
                }
                downloadReservation?.commit()
                if (acceptedMismatch) {
                    Log.w(TAG, "Downloaded PDF MD5 differs from Zotero's record; accepting it")
                    state.postNotice(safeKey, CacheNoticeKind.MD5_MISMATCH_ACCEPTED)
                }
                throw DownloadCancelledException(safeKey)
            }
            if (registry.clearEpoch.get() != identity.clearEpoch) {
                withContext(NonCancellable) {
                    commitSupport.rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, attachment.parentItemKey)
                    commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    state.updateState(safeKey, DownloadState.Idle)
                }
                return Result.failure(AttachmentIdentityChangedException(PublishRejectionReason.EPOCH_CHANGED))
            }
            if (!OneDriveFileManager.isReadableLocalFile(targetFile)) {
                withContext(NonCancellable) {
                    commitSupport.rollbackCommittedCachePointer(safeKey, targetFile.absolutePath, attachment.parentItemKey)
                    commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, targetFile)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    state.updateState(safeKey, DownloadState.Idle)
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
            state.recordResolutionSource(safeKey, AttachmentResolutionSource.DOWNLOAD)
            state.updateState(safeKey, DownloadState.Cached(safeKey, targetFile, targetFile.length()))
            if (acceptedMismatch) {
                Log.w(TAG, "Downloaded PDF MD5 differs from Zotero's record; accepting it")
                state.postNotice(safeKey, CacheNoticeKind.MD5_MISMATCH_ACCEPTED)
            }
            Result.success(targetFile)
        } catch (budget: PrefetchBudgetExceededException) {
            withContext(NonCancellable) {
                commitSupport.cleanupFileQuietly(partFile)
                commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                state.updateState(safeKey, DownloadState.Idle)
            }
            Result.failure(budget)
        } catch (identity: AttachmentIdentityChangedException) {
            withContext(NonCancellable) {
                commitSupport.cleanupFileQuietly(partFile)
                commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                state.updateState(safeKey, DownloadState.Idle)
            }
            Result.failure(identity)
        } catch (cancelled: DownloadCancelledException) {
            withContext(NonCancellable) {
                commitSupport.cleanupFileQuietly(partFile)
                commitSupport.cleanupCommittedTargetOnCancel(operation, safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                state.updateState(safeKey, DownloadState.Idle)
            }
            Result.failure(cancelled)
        } catch (ce: CancellationException) {
            handle.cancel()
            withContext(NonCancellable) {
                commitSupport.cleanupFileQuietly(partFile)
                commitSupport.cleanupCommittedTargetOnCancel(operation, safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                state.updateState(safeKey, DownloadState.Idle)
            }
            throw ce
        } catch (ioe: IOException) {
            if (handle.isCancelled || operation.isCancelled) {
                withContext(NonCancellable) {
                    commitSupport.cleanupFileQuietly(partFile)
                    commitSupport.cleanupCommittedTargetOnCancel(operation, safeKey, committedTarget)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    state.updateState(safeKey, DownloadState.Idle)
                }
                Result.failure(DownloadCancelledException(safeKey))
            } else {
                withContext(NonCancellable) {
                    commitSupport.cleanupFileQuietly(partFile)
                    commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                    SafeCrashRecorder.recordNonFatal("onedrive_download_io", ioe)
                    runCatching { Log.w(TAG, "OneDrive download I/O failed: ${ioe.javaClass.simpleName}") }
                    val msg = safeDownloadFailureMessage(ioe, strings)
                    state.updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
                }
                val msg = safeDownloadFailureMessage(ioe, strings)
                val safeErr = if (ioe is OneDriveAuthException) ioe else safeDownloadException(ioe, msg)
                Result.failure(safeErr)
            }
        } catch (e: Error) {
            withContext(NonCancellable) {
                commitSupport.cleanupFileQuietly(partFile)
                commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                state.updateState(safeKey, DownloadState.Idle)
            }
            throw e
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                commitSupport.cleanupFileQuietly(partFile)
                commitSupport.cleanupCommittedTargetIfUnreferenced(safeKey, committedTarget)
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, attachmentDir)
                SafeCrashRecorder.recordNonFatal("onedrive_download_unexpected", t)
                runCatching { Log.w(TAG, "OneDrive download failed unexpectedly: ${t.javaClass.simpleName}") }
                val msg = safeDownloadFailureMessage(t, strings)
                state.updateState(safeKey, DownloadState.Failed(safeKey, msg, isNotFound = false))
            }
            val msg = safeDownloadFailureMessage(t, strings)
            Result.failure(safeDownloadException(t, msg))
        } finally {
            operation.partFile = null
            state.clearWaitNotice(safeKey)
            registry.removeActiveHandle(safeKey, handle)
            downloadReservation?.releaseAll()
            if (slotTaken) throttle.releaseDownloadSlot()
        }
    }
}
