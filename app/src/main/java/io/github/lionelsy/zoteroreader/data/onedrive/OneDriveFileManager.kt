package io.github.lionelsy.zoteroreader.data.onedrive

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheNotice
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalFileSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import io.github.lionelsy.zoteroreader.domain.OAuthConstants
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.SecretRedactor
import io.github.lionelsy.zoteroreader.util.perfTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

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
    internal val throttleGate: OneDriveThrottleGate
        get() = downloadThrottle.throttleGate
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
        prefs.localStorageMirrorPath, prefs.zoteroUserId?.trim().orEmpty(), prefs.cacheGeneration, registry.clearEpoch.get()
    )
    internal fun openSafMirrorScanScope(targetKeys: Collection<String>): SafMirrorScanScopeHandle =
        SafMirrorScanScopeImpl(this, safDocumentAccess, targetKeys.toSet(), strings) { operation, key ->
            registry.ensureOperationActive(operation, key)
        }

    /** Coalescing window for `Downloading` state copies; tests may widen it. */
    internal var progressStateIntervalMs: Long = DEFAULT_PROGRESS_STATE_INTERVAL_MS

    internal val md5Memo: Md5VerificationMemo
        get() = cacheResolver.md5Memo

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

    private val stateChannel = OneDriveDownloadStateChannel()
    private val registry = OneDriveDownloadRegistry(stateChannel, strings)
    private val cacheResolver = OneDriveCacheResolver(
        cacheRootDir,
        metadataStore,
        prefs,
        registry,
        ioDispatcher = { ioDispatcher },
        onDigestReadStarted = { onDigestReadStarted }
    )
    private val commitSupport = OneDriveCacheCommitSupport(
        cacheRootDir,
        metadataStore,
        registry,
        cacheResolver,
        clock = { clock() },
        ioDispatcher = { ioDispatcher },
        availableDiskSpaceProvider = { availableDiskSpaceProvider }
    )
    private val downloadThrottle = OneDriveDownloadThrottle(
        stateChannel,
        throttleClock = { throttleClock() },
        maxThrottleWaitSeconds = { maxThrottleWaitSeconds },
        slotWaitSliceMillis = { downloadSlotWaitSliceMillis },
        maxConcurrentDownloads = maxConcurrentDownloads
    )
    private val stager = OneDriveSafMirrorStager(
        progressStateIntervalMs = { progressStateIntervalMs },
        state = stateChannel,
        registry = registry,
        cacheResolver = cacheResolver,
        commitSupport = commitSupport,
        unverifiedCopyDir = unverifiedCopyDir
    )
    private val mirrorResolver = OneDriveLocalMirrorResolver(
        cacheRootDir = cacheRootDir,
        metadataStore = metadataStore,
        prefs = prefs,
        strings = strings,
        state = stateChannel,
        registry = registry,
        cacheResolver = cacheResolver,
        commitSupport = commitSupport,
        stager = stager,
        clock = { clock() },
        cacheLimitProvider = { cacheLimitProvider() },
        onDownloadCommitCheckpoint = { onDownloadCommitCheckpoint },
        safDocumentAccess = { safDocumentAccess },
        ioDispatcher = { ioDispatcher },
        unverifiedCopyDir = unverifiedCopyDir,
        unverifiedCopyLister = { file -> unverifiedCopyLister(file) },
        unverifiedCopyDeleter = { file -> unverifiedCopyDeleter(file) }
    )
    private val noteImageReader = OneDriveNoteImageReader(
        cacheRootDir = cacheRootDir,
        metadataStore = metadataStore,
        prefs = prefs,
        registry = registry,
        cacheResolver = cacheResolver,
        ioDispatcher = { ioDispatcher },
        safDocumentAccess = { safDocumentAccess }
    )
    private val executor = OneDriveGraphDownloadExecutor(
        graphClient = graphClient,
        authService = authService,
        cacheRootDir = cacheRootDir,
        metadataStore = metadataStore,
        prefs = prefs,
        strings = strings,
        state = stateChannel,
        registry = registry,
        commitSupport = commitSupport,
        cacheResolver = cacheResolver,
        throttle = downloadThrottle,
        clock = { clock() },
        cacheLimitProvider = { cacheLimitProvider() },
        progressStateIntervalMs = { progressStateIntervalMs },
        onDownloadCommitCheckpoint = { onDownloadCommitCheckpoint },
        maxThrottleWaitSeconds = { maxThrottleWaitSeconds }
    )

    override val downloadStates: StateFlow<Map<String, DownloadState>>
        get() = stateChannel.downloadStates

    override val noteImageRevision: StateFlow<Long>
        get() = stateChannel.noteImageRevision

    override fun invalidateNoteImageState() {
        stateChannel.invalidateNoteImageState()
    }

    override val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>>
        get() = stateChannel.downloadWaitNotices

    override val cacheNotices: StateFlow<List<CacheNotice>>
        get() = stateChannel.cacheNotices

    override fun consumeNotice(id: Long) {
        stateChannel.consumeNotice(id)
    }

    private fun postNotice(attachmentKey: String, kind: CacheNoticeKind) {
        stateChannel.postNotice(attachmentKey, kind)
    }

    private fun recordResolutionSource(attachmentKey: String, source: AttachmentResolutionSource) {
        stateChannel.recordResolutionSource(attachmentKey, source)
    }

    override fun lastResolutionSource(attachmentKey: String): AttachmentResolutionSource? =
        stateChannel.lastResolutionSource(attachmentKey)

    private val perKeyLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * How long a queued download sleeps before it looks at its cancel flags again when no slot was
     * released. Tests stretch it, so that only a release can wake the download.
     */
    internal var downloadSlotWaitSliceMillis: Long = DOWNLOAD_SLOT_WAIT_SLICE_MS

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
                        mirrorResolver.resolveLocalMirrorFile(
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
                        recordResolutionSource(safeKey, AttachmentResolutionSource.MIRROR)
                        updateState(
                            safeKey,
                            DownloadState.Cached(safeKey, mirrorFile, mirrorFile.length())
                        )
                        return@withContext Result.success(mirrorFile)
                    }

                    // Mode 2: Existing local app-private cache in files/pdf_cache/
                    val resolution = try {
                        cacheResolver.resolveCachedResolution(safeKey, attachment, operation)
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
                        if (registry.clearEpoch.get() != resolutionIdentity.clearEpoch) {
                            return Result.failure(
                                AttachmentIdentityChangedException(PublishRejectionReason.EPOCH_CHANGED)
                            )
                        }
                        val currentRow = (currentRead as? RowRead.Found)?.row
                        val decision = decidePublish(resolutionIdentity, currentRow, registry.clearEpoch.get())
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
                                    commitSupport.rejectionReasonAfterFailedUpdate(safeKey, resolutionIdentity)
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
                                    commitSupport.rollbackCommittedCachePointer(
                                        safeKey = safeKey,
                                        committedPath = cachedFile.absolutePath,
                                        parentItemKey = attachment.parentItemKey
                                    )
                                }
                            }
                            throw DownloadCancelledException(safeKey)
                        }
                        if (registry.clearEpoch.get() != resolutionIdentity.clearEpoch) {
                            if (pointerWritten) {
                                withContext(NonCancellable) {
                                    commitSupport.rollbackCommittedCachePointer(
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
                        recordResolutionSource(safeKey, AttachmentResolutionSource.CACHE)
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
                    val downloaded = executor.downloadFromOneDriveLocked(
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

    override suspend fun hasLocalMirrorCopyForPrefetch(attachment: AttachmentEntity): Boolean =
        mirrorResolver.hasLocalMirrorCopyForPrefetch(attachment)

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
                        mirrorResolver.resolveLocalMirrorFile(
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
                        recordResolutionSource(safeKey, AttachmentResolutionSource.MIRROR)
                        updateState(
                            safeKey,
                            DownloadState.Cached(safeKey, mirrorFile, mirrorFile.length())
                        )
                        return@withContext Result.success(mirrorFile)
                    }

                    // A previously staged app-private copy is still local data. Reuse it before
                    // reporting a folder problem; this path never reaches Graph.
                    val cachedResolution = try {
                        cacheResolver.resolveCachedResolution(safeKey, attachment, operation)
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
                        val mirrorDecision = decidePublish(mirrorIdentity, freshRow, registry.clearEpoch.get())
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
                                    commitSupport.rejectionReasonAfterFailedUpdate(safeKey, mirrorIdentity)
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
                                    commitSupport.rollbackCommittedCachePointer(safeKey, cachedFile.absolutePath, attachment.parentItemKey)
                                }
                            }
                            throw DownloadCancelledException(safeKey)
                        }
                        if (registry.clearEpoch.get() != mirrorIdentity.clearEpoch) {
                            if (mirrorPointerWritten) {
                                withContext(NonCancellable) {
                                    commitSupport.rollbackCommittedCachePointer(safeKey, cachedFile.absolutePath, attachment.parentItemKey)
                                }
                            }
                            updateState(safeKey, DownloadState.Idle)
                            return@withContext Result.failure(
                                AttachmentIdentityChangedException(PublishRejectionReason.EPOCH_CHANGED)
                            )
                        }
                        recordResolutionSource(safeKey, AttachmentResolutionSource.CACHE)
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

    suspend fun openUnverifiedLocalCopy(attachment: AttachmentEntity): Result<File> =
        mirrorResolver.openUnverifiedLocalCopy(attachment)

    override suspend fun clearUnverifiedLocalCopies(): Int =
        mirrorResolver.clearUnverifiedLocalCopies()

    override suspend fun clearUnverifiedLocalCopiesWithReport(): PdfCacheClearReport =
        mirrorResolver.clearUnverifiedLocalCopiesWithReport()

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
                    executor.downloadFromOneDriveLocked(
                        safeKey = safeKey,
                        attachment = attachment,
                        operation = operation,
                        recordOpen = true,
                        protectedAttachmentKeys = emptySet()
                    ).onSuccess { recordResolutionSource(safeKey, AttachmentResolutionSource.DOWNLOAD) }
                }
            }
        } finally {
            unregisterOperation(operation)
        }
    }

    override fun cancelDownload(attachmentKey: String) {
        registry.cancelDownload(attachmentKey)
    }

    override fun cancelOperation(attachmentKey: String, ownerJob: Job): Boolean =
        registry.cancelOperation(attachmentKey, ownerJob)

    override fun cancelActiveDownload(attachmentKey: String): Boolean =
        registry.cancelActiveDownload(attachmentKey)

    override fun cancelOperationsOwnedBy(ownerJob: Job): Int =
        registry.cancelOperationsOwnedBy(ownerJob)

    // -------------------------------------------------------------------------
    // DownloadStateSynchronizer (cache truthfulness)
    // -------------------------------------------------------------------------

    override fun invalidateCachedStates(attachmentKeys: Collection<String>) {
        stateChannel.invalidateCachedStates(attachmentKeys)
    }

    override fun dropUnreadableCachedStates() {
        stateChannel.dropUnreadableCachedStates()
    }

    override fun dropCachedStates(unreadableStates: Collection<DownloadState.Cached>) {
        stateChannel.dropCachedStates(unreadableStates)
    }

    override fun publishDetachedFailure(attachmentKey: String, error: Throwable) {
        registry.publishDetachedFailure(attachmentKey, error)
    }

    // -------------------------------------------------------------------------
    // DownloadQuiescer (clear-all / cache wipe coordination)
    // -------------------------------------------------------------------------

    override fun beginClear() {
        registry.beginClear()
    }

    override fun endClear() {
        registry.endClear()
    }

    override fun cancelAllDownloads() {
        registry.cancelAllDownloads()
    }

    override fun beginKeyClear(attachmentKey: String) {
        registry.beginKeyClear(attachmentKey)
    }

    override fun endKeyClear(attachmentKey: String) {
        registry.endKeyClear(attachmentKey)
    }

    override fun cancelKeyDownloadsForCacheWipe(attachmentKey: String) {
        registry.cancelKeyDownloadsForCacheWipe(attachmentKey)
    }

    override suspend fun cancelAllDownloadsAndAwait(timeoutMillis: Long): Boolean =
        registry.cancelAllDownloadsAndAwait(timeoutMillis)

    override suspend fun awaitDownloadIdle(attachmentKey: String, timeoutMillis: Long): Boolean =
        registry.awaitDownloadIdle(attachmentKey, timeoutMillis)

    suspend fun awaitDownloadsIdle(timeoutMillis: Long = DEFAULT_DOWNLOAD_QUIESCE_TIMEOUT_MS): Boolean =
        registry.awaitDownloadsIdle(timeoutMillis)

    override fun activeOperationKeys(): List<String> =
        registry.activeOperationKeys()

    private fun registerOperation(attachmentKey: String, job: Job?): ActiveOperation? =
        registry.registerOperation(attachmentKey, job)

    private fun unregisterOperation(operation: ActiveOperation) {
        registry.unregisterOperation(operation)
    }

    private fun ensureOperationActive(operation: ActiveOperation?, safeKey: String) {
        registry.ensureOperationActive(operation, safeKey)
    }

    override suspend fun sweepOrphanPartFiles(): Int =
        commitSupport.sweepOrphanPartFiles()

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
            registry.ensureOperationActive(operation, safeKey)
            val query = activeSafTreeQuery() ?: return@perfTrace null
            val scoped = currentCoroutineContext()[SafMirrorScanScopeImpl]?.selectDocument(this, query, safeKey, attachment, treeUriString, operation)
            if (scoped is SafScopedSelectResult.Resolved) return@perfTrace scoped.document
            selectDocumentInTree(query, safeKey, attachment, treeUriString, operation)
        }
        override suspend fun revalidateDocument(
            safeKey: String, attachment: AttachmentEntity, treeUriString: String, document: SafMirrorDocument, operation: ActiveOperation?
        ): SafMirrorDocument? {
            registry.ensureOperationActive(operation, safeKey)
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
        registry.ensureOperationActive(operation, safeKey)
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
        registry.ensureOperationActive(operation, safeKey)
        if (!query.isTreeUriParsable(treeUriString)) return null
        val rootDocId = query.treeRootDocumentId(treeUriString)
        val label = formatSafTreeLabelForTree(treeUriString, rootDocId, strings)
        if (!query.hasPersistedRead(treeUriString)) { Log.w(TAG, "SAF read permission for local mirror tree is missing or revoked"); throw LocalMirrorPermissionRevokedException(label, strings) }
        val meta = query.documentMetadata(treeUriString, document.docId)
        if (meta != null && meta.isConsistentWith(document)) {
            registry.ensureOperationActive(operation, safeKey)
            return meta.mergeWithSelected(document)
        }
        return try { selectDocumentInTree(query, safeKey, attachment, treeUriString, operation) } catch (_: LocalMirrorMatchException) { null }
    }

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
    ): MirrorStageOutcome = stager.stageMirrorCopy(
        openStream, partFile, targetFile, announcedBytes, documentLastModified,
        expectedMd5, hasExistingCopy, operation, safeKey, prefetchReservation
    )

    internal suspend fun stageUnverifiedLocalCopy(
        safeKey: String,
        filename: String,
        isPdf: Boolean,
        openStream: () -> InputStream
    ): Result<File> = stager.stageUnverifiedLocalCopy(safeKey, filename, isPdf, openStream)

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

    internal suspend fun resolveExistingCachedFile(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation? = null
    ): File? = cacheResolver.resolveExistingCachedFile(safeKey, attachment, operation)

    internal suspend fun resolveCachedResolution(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation? = null
    ): CachedResolution = cacheResolver.resolveCachedResolution(safeKey, attachment, operation)

    suspend fun resolveReusableCachedFile(attachment: AttachmentEntity): File? =
        cacheResolver.resolveReusableCachedFile(attachment)

    override suspend fun readMirrorImage(
        attachment: AttachmentEntity,
        safeKey: String,
        maxBytes: Long
    ): NoteImageLocalSourceResult = noteImageReader.readMirrorImage(attachment, safeKey, maxBytes)

    override suspend fun readCachedImage(
        attachment: AttachmentEntity,
        safeKey: String,
        maxBytes: Long
    ): NoteImageLocalSourceResult = noteImageReader.readCachedImage(attachment, safeKey, maxBytes)

    private fun updateState(attachmentKey: String, state: DownloadState) {
        stateChannel.updateState(attachmentKey, state)
    }

    // -------------------------------------------------------------------------
    // CachedDigestMemoInvalidator (cache deletion keeps the MD5 memo honest)
    // -------------------------------------------------------------------------

    override fun invalidateCachedDigest(path: String) {
        cacheResolver.invalidateCachedDigest(path)
    }

    override fun invalidateCachedDigestsUnder(directory: File) {
        cacheResolver.invalidateCachedDigestsUnder(directory)
    }

    override fun invalidateAllCachedDigests() {
        cacheResolver.invalidateAllCachedDigests()
    }

    companion object {
        private const val TAG = "OneDriveFileManager"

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

        internal fun throttleWaitMillis(
            retryAfterSeconds: Long?,
            maxWaitSeconds: Long
        ): Long? = computeThrottleWaitMillis(retryAfterSeconds, maxWaitSeconds)

        internal fun transientDownloadRetryDelayMs(
            t: Throwable,
            maxThrottleWaitSeconds: Long = DEFAULT_MAX_THROTTLE_WAIT_SECONDS
        ): Long? = classifyTransientDownloadRetryDelay(t, maxThrottleWaitSeconds)

        internal fun isValidMd5Hex(value: String?): Boolean = isValidMd5HexValue(value)

        internal fun isReadableLocalFile(file: File?): Boolean = isReadableCachedFile(file)

        internal fun isCacheNameCompatible(
            expectedLocalName: String,
            cachedName: String,
            safeKey: String
        ): Boolean = isCacheNameCompatibleValue(expectedLocalName, cachedName, safeKey)

        internal fun computeFileMd5Hex(file: File): String = computeMd5Hex(file)

        fun checkLocalMirrorStatus(
            context: Context,
            mirrorPath: String,
            strings: AppStrings
        ): LocalMirrorStatus = checkLocalMirrorStatusProbe(context, mirrorPath, strings)

        fun formatSafTreeLabel(uri: Uri, strings: AppStrings): String =
            formatSafTreeLabelText(uri, strings)
    }
}
