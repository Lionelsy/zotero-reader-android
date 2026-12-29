package io.github.lionelsy.zoteroreader.data.onedrive

import android.content.Context
import android.util.Log
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.OAuthConstants
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearIncompleteException
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.UNLIMITED_CACHE_LIMIT_BYTES
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferHandle
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferPriority
import io.github.lionelsy.zoteroreader.sync.transfer.TransferSourceStoppedException
import io.github.lionelsy.zoteroreader.sync.transfer.TransferRetryResolverFactory
import io.github.lionelsy.zoteroreader.ui.pdf.PaperTranslationSelection
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationFormat
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationPdfSelector
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationSelectionPolicy
import io.github.lionelsy.zoteroreader.ui.pdf.TranslationSkipReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

/** Upper bound for waiting on cooperative prefetch cancellation before a cache wipe. */
const val DEFAULT_PREFETCH_QUIESCE_TIMEOUT_MS = 10_000L

/** Fallback per-PDF estimate for prefetch preflight when a row has no recorded size yet. */
internal const val DEFAULT_ESTIMATED_PREFETCH_PDF_BYTES = 10L * 1024L * 1024L

/**
 * Final result of one collection prefetch. Only [available] may be reported as "已离线缓存";
 * `successCount` during the loop is not a terminal number because the final bounded LRU pass can
 * still evict files that were downloaded earlier in the same run.
 *
 * Invariant: `available + evicted + failed + skippedOverLimit == total`.
 */
data class PrefetchReport(
    val retainedCache: Int,
    val mirrored: Int,
    val evicted: Int,
    val failed: Int,
    val total: Int,
    val skippedOverLimit: Int = 0
) {
    /** Attachments that can actually be opened offline right now. */
    val available: Int get() = retainedCache + mirrored
}

/**
 * Pre-download estimate for one collection prefetch, used to warn the user before a batch that
 * would exceed the cache budget starts downloading.
 *
 * [alreadyCachedCount] counts attachments that need no download: a usable app-cache copy or a
 * file read in place from a configured direct local folder. [toCacheCount] counts attachments
 * that can write new bytes into the app cache, and [estimatedDownloadBytes] estimates only those.
 */
data class PrefetchPlan(
    val totalCount: Int,
    val alreadyCachedCount: Int,
    val toCacheCount: Int,
    val estimatedDownloadBytes: Long,
    val currentCacheBytes: Long,
    val cacheLimitBytes: Long,
    val availableCacheBytes: Long,
    val exceedsCacheLimit: Boolean,
    val downloadBudgetBytes: Long?
)

/**
 * Optional preflight contract implemented by [PdfCacheManager]: estimates whether a collection
 * prefetch fits the cache budget before any download starts. Hosts treat a missing implementation
 * or a failed estimate as fail-open.
 */
interface PrefetchPreflightService {
    suspend fun planPrefetch(
        collectionKey: String,
        includeSubcollections: Boolean,
        localOnly: Boolean = false
    ): Result<PrefetchPlan>
}

/**
 * Optional extended prefetch contract implemented by [PdfCacheManager]. The base
 * `PdfCacheService.prefetchCollection` cannot carry the retained/evicted breakdown, so hosts cast
 * to this interface when available and fall back to the plain count otherwise.
 *
 * [localOnly] describes the caller's PDF sources, exactly as its reader open does: true when a
 * local folder is the only usable source (no OneDrive account or token). Such a batch resolves
 * each PDF from the folder and the app cache alone, so a PDF missing from the folder is one failed
 * attachment and the batch goes on; it never reaches the OneDrive auth failure that used to stop
 * the whole batch and point a folder-only user at the OneDrive settings. Left `false` the batch
 * keeps that short-circuit.
 */
interface PrefetchReportService {
    suspend fun prefetchCollectionWithReport(
        collectionKey: String,
        includeSubcollections: Boolean,
        protectedAttachmentKey: String?,
        localOnly: Boolean = false,
        maxNewCacheBytes: Long? = null,
        onProgress: (completed: Int, total: Int) -> Unit
    ): Result<PrefetchReport>
}

/** Probe facade so offline truth can be unit-tested without touching a real filesystem. */
fun interface LocalCacheFileProbe {
    fun isReadableFile(path: String?): Boolean
}

/**
 * The single definition of "this attachment is really offline": its recorded cache path must point
 * at an existing, readable, non-empty regular file. A stale DB pointer, a `DownloadState.Cached`
 * left over from a deleted file, or a zero-byte `.part` never counts.
 *
 * Callers must run this on an IO dispatcher (or feed it a fake probe); it is never called from
 * composition.
 */
fun isOfflineTruth(
    localCachePath: String?,
    probe: LocalCacheFileProbe = RealLocalCacheFileProbe
): Boolean = probe.isReadableFile(localCachePath)

/**
 * Why a recorded cache path is not a usable offline copy: per the "附件匹配" section of
 * `docs/architecture.md`, only a readable non-empty regular file inside this attachment's own
 * key directory and carrying R1-R4 name evidence counts.
 * Only [CachedCandidateRejection.OUTSIDE_KEY_DIR] and [CachedCandidateRejection.NOT_NAME_EVIDENCE]
 * are "this key's stale copy" and may be invalidated in place; the others are simply skipped.
 */
internal enum class CachedCandidateRejection {
    NOT_READABLE,
    OUTSIDE_CACHE_ROOT,
    OUTSIDE_KEY_DIR,
    HIDDEN_OR_PART,
    NOT_NAME_EVIDENCE,
    FOREIGN_OWNER
}

internal sealed interface CachedCandidateCheck {
    data class Usable(val file: File) : CachedCandidateCheck
    data class Rejected(val reason: CachedCandidateRejection) : CachedCandidateCheck
}

/**
 * The single name/path/key-directory verification for a recorded cache path.
 *
 * Both cache-hit entry points share it so they cannot drift:
 * - [OneDriveFileManager.resolveExistingCachedFile] (reader open, prefetch and the reader-switch
 *   fast path through `resolveReusableCachedFile`), which then verifies MD5;
 * - [isOfflineTruth] (the "已离线" badge probe), which must NOT hash a whole file.
 *
 * Checks, in order: the basename is not hidden/`.part`, the probe can read a non-empty regular
 * file, the canonical path stays inside `pdf_cache/`, it belongs to this attachment's own `<KEY>/`
 * directory, and its basename carries R1/R2/R3/R4 name evidence for the expected filename.
 */
internal fun inspectCachedCandidate(
    attachment: AttachmentEntity,
    cacheRootDir: File,
    rawPath: String?,
    probe: LocalCacheFileProbe = RealLocalCacheFileProbe,
    ownership: CacheOwnershipChecker? = null,
    recordedCachePath: String? = attachment.localCachePath
): CachedCandidateCheck {
    val path = rawPath?.takeIf { it.isNotBlank() }
        ?: return CachedCandidateCheck.Rejected(CachedCandidateRejection.NOT_READABLE)
    val rawName = File(path).name
    if (rawName.startsWith(".") || rawName.endsWith(".part", ignoreCase = true)) {
        return CachedCandidateCheck.Rejected(CachedCandidateRejection.HIDDEN_OR_PART)
    }
    if (!probe.isReadableFile(path)) {
        return CachedCandidateCheck.Rejected(CachedCandidateRejection.NOT_READABLE)
    }
    val file = runCatching {
        OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, File(path))
    }.getOrNull() ?: return CachedCandidateCheck.Rejected(CachedCandidateRejection.OUTSIDE_CACHE_ROOT)
    if (file.name.startsWith(".") || file.name.endsWith(".part", ignoreCase = true)) {
        return CachedCandidateCheck.Rejected(CachedCandidateRejection.HIDDEN_OR_PART)
    }
    val safeKey = runCatching {
        OneDrivePathEncoder.validateAttachmentKey(attachment.key)
    }.getOrNull() ?: return CachedCandidateCheck.Rejected(CachedCandidateRejection.OUTSIDE_KEY_DIR)
    val keyDir = runCatching {
        OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, safeKey)
    }.getOrNull() ?: return CachedCandidateCheck.Rejected(CachedCandidateRejection.OUTSIDE_KEY_DIR)
    // Contract §6.3: only this attachment's own key directory may back its cache hit.
    if (file.path != keyDir.path && !file.path.startsWith(keyDir.path + File.separator)) {
        return CachedCandidateCheck.Rejected(CachedCandidateRejection.OUTSIDE_KEY_DIR)
    }
    if (!(ownership?.allows(file, keyDir, recordedCachePath) ?: true)) {
        return CachedCandidateCheck.Rejected(CachedCandidateRejection.FOREIGN_OWNER)
    }
    val expectedName = attachment.filename.trim()
    if (expectedName.isEmpty()) {
        return CachedCandidateCheck.Rejected(CachedCandidateRejection.NOT_NAME_EVIDENCE)
    }
    val expectedLocalName = OneDrivePathEncoder.sanitizeLocalFilename(
        filename = expectedName,
        fallbackKey = safeKey,
        isPdf = attachment.isPdf()
    )
    return if (OneDriveFileManager.isCacheNameCompatible(expectedLocalName, file.name, safeKey)) {
        CachedCandidateCheck.Usable(file)
    } else {
        CachedCandidateCheck.Rejected(CachedCandidateRejection.NOT_NAME_EVIDENCE)
    }
}

/**
 * Full offline-truth check for one DB row, following the "附件匹配" section of
 * `docs/architecture.md`: the recorded path must be a readable regular file inside
 * `cacheRootDir/<attachment.key>/`,
 * must not be a hidden file or an active `.part`, and its basename must carry name evidence for
 * the expected attachment. A stale pointer to a deleted file, a cross-key file, a `.part`
 * leftover or a legacy wrong-name copy therefore never counts as "已离线".
 *
 * Delegates to [inspectCachedCandidate], the same entry [OneDriveFileManager.resolveExistingCachedFile]
 * uses for cache hits, so the badge and the reader can never disagree on path/name/key rules.
 */
fun isOfflineTruth(
    attachment: AttachmentEntity,
    cacheRootDir: File?,
    probe: LocalCacheFileProbe = RealLocalCacheFileProbe,
    ownership: CacheOwnershipChecker? = null
): Boolean {
    val root = cacheRootDir ?: return false
    return inspectCachedCandidate(
        attachment = attachment,
        cacheRootDir = root,
        rawPath = attachment.localCachePath,
        probe = probe,
        ownership = ownership
    ) is CachedCandidateCheck.Usable
}

/**
 * Optional cache-truth probe implemented by [PdfCacheManager]. Hosts use it when they need the
 * cache-root/key-directory/name checks that a bare path probe cannot express.
 */
interface OfflineCacheProbe {
    fun isCachedFileUsable(attachment: AttachmentEntity): Boolean
}

object RealLocalCacheFileProbe : LocalCacheFileProbe {
    override fun isReadableFile(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val file = File(path)
        // Path-only checks shared by every caller. Cache-root/key-directory/name evidence needs
        // the attachment row and is enforced by the `isOfflineTruth(attachment, cacheRootDir)`
        // overload used in production.
        if (file.name.startsWith(".") || file.name.endsWith(".part", ignoreCase = true)) {
            return false
        }
        return runCatching {
            file.exists() && file.isFile && file.canRead() && file.length() > 0L
        }.getOrDefault(false)
    }
}

/**
 * Local PDF cache manager for `files/pdf_cache/` implementing [PdfCacheService].
 *
 * Capabilities:
 * - Accurate disk-backed cache statistics ([getCacheStats]).
 * - Strict LRU eviction ordered by `lastOpenedAt ASC` until total cached bytes <= cache limit.
 *   Never-opened copies sort first (`lastOpenedAt == 0`: everything a prefetch brought in), so
 *   they are evicted ahead of every PDF the user really opened.
 * - Single-attachment cache removal and full cache clearing with DB flag synchronization.
 * - Sequential collection (and optional subcollection tree) batch prefetching with progress callback.
 */
class PdfCacheManager internal constructor(
    private val cacheRootDir: File,
    private val metadataStore: AttachmentCacheMetadataStore,
    private val prefs: AppPreferences,
    private val fileService: OneDriveFileService,
    private val strings: AppStrings,
    private val transferCoordinator: PdfTransferCoordinator? = null
) : PdfCacheService, PrefetchReportService, PrefetchPreflightService, OfflineCacheProbe,
    TranslationBatchPrefetchService {

    constructor(
        context: Context,
        database: AppDatabase,
        prefs: AppPreferences,
        fileService: OneDriveFileService,
        strings: AppStrings,
        transferCoordinator: PdfTransferCoordinator? = null
    ) : this(
        cacheRootDir = File((context.applicationContext ?: context).filesDir, OAuthConstants.PDF_CACHE_DIR_NAME),
        metadataStore = RoomAttachmentCacheMetadataStore(database.libraryDao()),
        prefs = prefs,
        fileService = fileService,
        strings = strings,
        transferCoordinator = transferCoordinator
    )

    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    internal var cacheLimitProvider: () -> Long = { prefs.cacheLimitBytes }
    internal var cacheFileLister: (File) -> Array<File>? = { it.listFiles() }
    internal var cacheFileDeleter: (File) -> Boolean = { it.delete() }

    /**
     * Test-only observation point invoked between the producer's closed-batch check and
     * [PdfTransferCoordinator.enqueue]; production leaves it null. It is deliberately
     * non-suspending so the enqueue loop keeps no suspension point.
     */
    internal var beforeBatchEnqueueForTest: ((attachmentKey: String) -> Unit)? = null

    /**
     * Per-PDF estimate used by [planPrefetch] for attachments without a recorded size. Ten
     * megabytes is a deliberately conservative approximation: the preflight warns early rather
     * than promising a precise download total.
     */
    internal var estimatedPdfBytes: Long = DEFAULT_ESTIMATED_PREFETCH_PDF_BYTES

    private class ActivePrefetch(val job: Job?) {
        val done = CompletableDeferred<Unit>()
    }

    /**
     * In-flight [prefetchCollection] calls. Guarded by [prefetchLock]; [done] lets a cache wipe
     * wait for the batch to leave its current `ensureCachedAttachment` before deleting files.
     */
    private val prefetchLock = Any()
    private val activePrefetches = LinkedHashSet<ActivePrefetch>()

    /** Cancels every in-flight prefetch batch and waits (bounded) for the coroutines to exit. */
    suspend fun cancelAllPrefetchesAndAwait(
        timeoutMillis: Long = DEFAULT_PREFETCH_QUIESCE_TIMEOUT_MS
    ): Boolean {
        cancelActivePrefetches()
        return awaitPrefetchIdle(timeoutMillis)
    }

    /**
     * Waits (bounded) until no prefetch batch other than the caller's own job is running. Returns
     * `false` on timeout so a wipe can still proceed (and log) instead of hanging forever.
     */
    suspend fun awaitPrefetchIdle(
        timeoutMillis: Long = DEFAULT_PREFETCH_QUIESCE_TIMEOUT_MS
    ): Boolean = withTimeoutOrNull(timeoutMillis) {
        val current = currentCoroutineContext()[Job]
        while (true) {
            val pending = synchronized(prefetchLock) {
                activePrefetches.filter { it.job != current }
            }
            if (pending.isEmpty()) break
            pending.forEach { it.done.await() }
        }
        true
    } ?: false

    private suspend fun cancelActivePrefetches() {
        val current = currentCoroutineContext()[Job]
        val snapshot = synchronized(prefetchLock) { activePrefetches.toList() }
        snapshot.forEach { prefetch ->
            val job = prefetch.job
            if (job != null && job != current) job.cancel()
        }
    }

    override suspend fun getCacheStats(): CacheStats = withContext(ioDispatcher) {
        // `.part` staging files are invisible to the scan, so a crashed download would otherwise
        // leave bytes that no statistic and no cache limit ever accounts for. Sweep them first.
        (fileService as? OrphanPartSweeper)?.sweepOrphanPartFiles()
        val scan = PdfCacheEvictor.scanCachedFiles(cacheRootDir)
        CacheStats(
            totalBytes = scan.totalBytes,
            fileCount = scan.files.size,
            limitBytes = cacheLimitProvider(),
            cacheDirectoryPath = cacheRootDir.absolutePath
        )
    }

    override suspend fun evictIfNeeded(): Int = withContext(ioDispatcher) {
        val outcome = PdfCacheEvictor.evictWithOutcome(
            cacheRootDir = cacheRootDir,
            metadataStore = metadataStore,
            limitBytes = cacheLimitProvider(),
            protectedAttachmentKey = null,
            activeAttachmentKeys = { activeOperationKeys() }
        )
        invalidateDownloadStates(outcome)
        if (outcome.evictedCount > 0 || outcome.clearedMissingKeys.isNotEmpty()) {
            notifyNoteImageInvalidation()
        }
        outcome.evictedCount
    }

    /**
     * Keys with a download or SAF copy in flight. An eviction pass leaves their key directories
     * alone: between a download's atomic move and its pointer write its file is not tracked yet,
     * and it must not go as an orphan when another download's commit triggers this pass.
     */
    private fun activeOperationKeys(): Set<String> =
        (fileService as? DownloadQuiescer)?.activeOperationKeys()?.toSet().orEmpty()

    /**
     * Signals local image state observers (e.g. the note reader) after a cache operation that may
     * have changed or removed local image bytes. Services implementing [NoteImageInvalidationSource]
     * only bump an in-memory revision; nothing is downloaded.
     */
    private fun notifyNoteImageInvalidation() {
        (fileService as? NoteImageInvalidationSource)?.invalidateNoteImageState()
    }

    /**
     * Removes `Cached` download states for files an eviction/removal just deleted. Without this a
     * list/detail badge could keep showing "已离线" for a file that no longer exists.
     */
    private fun invalidateDownloadStates(outcome: PdfCacheEvictor.EvictionOutcome) {
        invalidateDownloadStates(outcome.evictedKeys + outcome.clearedMissingKeys)
    }

    private fun invalidateDownloadStates(attachmentKeys: Collection<String>) {
        if (attachmentKeys.isEmpty()) return
        val synchronizer = fileService as? DownloadStateSynchronizer ?: return
        synchronizer.invalidateCachedStates(attachmentKeys)
    }

    override fun isCachedFileUsable(attachment: AttachmentEntity): Boolean =
        isOfflineTruth(attachment, cacheRootDir, ownership = CacheOwnership.rule(prefs))

    override suspend fun removeAttachmentCache(attachmentKey: String): Boolean = withContext(ioDispatcher) {
        val safeKey = runCatching {
            OneDrivePathEncoder.validateAttachmentKey(attachmentKey)
        }.getOrNull() ?: return@withContext false

        // Coordinator-owned key maintenance cancels queued/running queue rows for this key too,
        // and closes the file-service per-key gate in the same operation. Direct manager callers
        // (outside the ViewModel) get the same guarantee; without a coordinator fall back to the
        // file-service gate alone.
        val coordinatorToken = transferCoordinator?.beginKeyMaintenance(safeKey)
        val keyQuiescer = fileService as? KeyDownloadQuiescer
        if (coordinatorToken == null) {
            if (keyQuiescer != null) {
                keyQuiescer.beginKeyClear(safeKey)
            } else {
                fileService.cancelDownload(safeKey)
            }
        }
        try {
            // Wait for the cancelled download/SAF copy to leave its atomic-move / cache-metadata
            // section before deleting the file and clearing the row. Otherwise a late commit could
            // recreate the pointer after this removal. A timeout still deletes; the service-side
            // cancellation checks refuse the late write.
            (fileService as? DownloadQuiescer)?.let { quiescer ->
                if (!quiescer.awaitDownloadIdle(safeKey)) {
                    Log.w(TAG, "Download did not stop before cache removal; deleting anyway")
                }
            }

            val removed = PdfCacheEvictor.evictionMutex.withLock {
                val existing = metadataStore.getAttachmentByKey(safeKey)

                val keyDir = runCatching {
                    OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, safeKey)
                }.getOrNull()

                val recordedPath = existing?.localCachePath
                val target = recordedPath?.takeIf { it.isNotBlank() }
                    ?.let { resolveRealCacheFileUnderKeyDir(it, safeKey) }?.takeIf { it.exists() }
                val removalReport = (target?.let { deleteRecursivelyCountingRegularFiles(it, cacheFileLister, cacheFileDeleter) }
                    ?: PdfCacheClearReport()) +
                    if (keyDir != null && keyDir.exists()) deleteRecursivelyCountingRegularFiles(keyDir, cacheFileLister, cacheFileDeleter)
                    else PdfCacheClearReport()
                var removedAny = false
                if (removalReport.isComplete) {
                    if (!recordedPath.isNullOrBlank() || removalReport.deletedFileCount > 0) {
                        metadataStore.clearAttachmentCache(safeKey); existing?.parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }; removedAny = true
                    }
                    (fileService as? CachedDigestMemoInvalidator)?.let { inv ->
                        recordedPath?.takeIf { it.isNotBlank() }?.let(inv::invalidateCachedDigest); keyDir?.let(inv::invalidateCachedDigestsUnder)
                    }
                    (fileService as? DownloadStateSynchronizer)?.invalidateCachedStates(listOf(safeKey))
                }
                removedAny
            }
            if (removed) {
                notifyNoteImageInvalidation()
            }
            removed
        } finally {
            if (coordinatorToken != null) {
                coordinatorToken.close()
            } else {
                keyQuiescer?.endKeyClear(safeKey)
            }
        }
    }

    override suspend fun clearAllCacheWithReport(): PdfCacheClearReport = withContext(ioDispatcher) {
        val quiescer = fileService as? DownloadQuiescer
        // Freeze new download/SAF-copy work and make every in-flight operation cancellable BEFORE
        // deleting files or clearing metadata. This prevents a download that returns after the wipe
        // from re-creating pdf_cache/<KEY>/ or a DB cache pointer.
        quiescer?.beginClear()
        try {
            // Prefetches stop by themselves: their next ensureCachedAttachment is rejected by the
            // clearing service. Wait a bounded window first so the common path keeps its normal
            // Result/finally behaviour; only cancel the coroutines when that window expires.
            if (!awaitPrefetchIdle()) {
                if (!cancelAllPrefetchesAndAwait()) {
                    Log.w(TAG, "Prefetch did not stop before cache clear; deleting anyway")
                }
            }
            if (quiescer != null) {
                if (!quiescer.cancelAllDownloadsAndAwait()) {
                    Log.w(
                        TAG,
                        "Downloads still active before cache clear: ${quiescer.activeOperationKeys().size}"
                    )
                }
            }

            PdfCacheEvictor.evictionMutex.withLock {
                var report = PdfCacheClearReport()
                val affectedKeys = LinkedHashSet<String>()
                metadataStore.getCachedAttachmentsOrderByLru().forEach { affectedKeys.add(it.key) }
                affectedKeys.addAll(fileService.downloadStates.value.keys)
                val root = cacheRootDir
                when {
                    !root.exists() && !Files.isSymbolicLink(root.toPath()) -> Unit
                    Files.isSymbolicLink(root.toPath()) || !root.isDirectory ->
                        report += PdfCacheClearReport(enumerationFailureCount = 1)
                    else -> {
                        val children = try { cacheFileLister(root) } catch (ce: CancellationException) { throw ce }
                            catch (e: Error) { throw e } catch (_: Throwable) { null }
                        if (children == null) report += PdfCacheClearReport(enumerationFailureCount = 1)
                        else for (child in children) report += deleteRecursivelyCountingRegularFiles(child, cacheFileLister, cacheFileDeleter)
                    }
                }
                report += try {
                    (fileService as? UnverifiedLocalCopyWiper)?.clearUnverifiedLocalCopiesWithReport() ?: PdfCacheClearReport()
                } catch (ce: CancellationException) { throw ce } catch (e: Error) { throw e } catch (_: Throwable) { PdfCacheClearReport(failedDeletionCount = 1) }
                if (report.isComplete) {
                    // Durable BEFORE the DB cache columns / offline flags are cleared. An incomplete
                    // clear never bumps it, so same-account residuals stay usable until a retry succeeds.
                    prefs.cacheGeneration = prefs.cacheGeneration + 1L
                    metadataStore.clearAllAttachmentCaches(); metadataStore.refreshAllItemAttachmentFlags()
                    (fileService as? CachedDigestMemoInvalidator)?.invalidateAllCachedDigests()
                    (fileService as? DownloadStateSynchronizer)?.invalidateCachedStates(affectedKeys)
                    Log.i(TAG, "Cleared PDF cache (${report.deletedFileCount} file(s) deleted)")
                } else Log.w(TAG, "PDF cache clear incomplete (deleted=${report.deletedFileCount}, failed=${report.failedDeletionCount}, unenumerable=${report.enumerationFailureCount})")
                report
            }
        } finally {
            try {
                // Notify image observers only after clearing is lifted, so a re-resolve triggered
                // by the revision cannot hit the BUSY rejection while clearingAll is still true.
                quiescer?.endClear()
            } finally {
                notifyNoteImageInvalidation()
            }
        }
    }

    override suspend fun clearAllCache(): Int {
        val report = clearAllCacheWithReport()
        if (!report.isComplete) throw PdfCacheClearIncompleteException(report)
        return report.deletedFileCount
    }

    /**
     * Removes cached files at [paths] that a sync run invalidated.
     *
     * Contract: every invalidation this call learns about has **already been committed to the
     * DB** by the sync transaction before this method is entered — a metadata/filename change
     * clears `localCachePath`, a `/deleted` tombstone sets `isDeleted = 1` and keeps the old path.
     * Because of that order, a live row (`!isDeleted`) whose `localCachePath` still canonicalizes
     * to a target that exists is not the state this call is cleaning up: it is a concurrent
     * commit (download, open, redownload) that landed after the sync transaction. Such a path is
     * skipped untouched, exactly like a path whose attachment key has an operation in flight.
     *
     * Per path: blank, invalid, out-of-root and symlinked paths are ignored as before. For an
     * existing file the key's latest row is read first (a failed lookup skips the path
     * conservatively) and the active-key snapshot is taken after that read; that order narrows
     * the window in which a concurrent commit can slip through, but it cannot close it — a commit
     * that registers and finishes after the read is not in the snapshot (see the residual
     * interleaving in the design notes). A fresh commit or an
     * active key skips the whole path: this method does not touch the file, the digest memo, empty
     * directories, the download-state invalidator or the note-image revision (the sync callback
     * advances the note-image revision after this method returns). A tombstoned row
     * (`isDeleted`) is treated as invalidated, not as a fresh commit. A missing file still
     * contributes its key to the invalidation set so a dangling `Cached` state is dropped.
     *
     * @return the number of files actually deleted; skipped and missing paths are not counted.
     */
    override suspend fun removeStaleCachePaths(paths: Collection<String>): Int = withContext(ioDispatcher) {
        if (paths.isEmpty() || !cacheRootDir.exists()) return@withContext 0
        PdfCacheEvictor.evictionMutex.withLock {
            // Map every reported path back to its attachment before deleting, so the matching
            // `Cached` download state is dropped even when the file was already missing. This is
            // an affected-keys fallback only: it is a snapshot taken before the loop and must
            // never be used as a protection criterion.
            val keyByPath = runCatching { metadataStore.getCachedAttachmentsOrderByLru() }
                .getOrDefault(emptyList())
                .mapNotNull { row ->
                    row.localCachePath?.takeIf { it.isNotBlank() }?.let { path ->
                        runCatching { File(path).canonicalPath }.getOrNull()?.let { it to row.key }
                    }
                }
                .toMap()
            val canonicalRoot = runCatching { cacheRootDir.canonicalPath }.getOrNull()
            val affectedKeys = LinkedHashSet<String>()
            var deletedCount = 0
            for (rawPath in paths) {
                if (rawPath.isBlank()) continue
                val keySegment = File(rawPath).parentFile?.name ?: continue
                val target = resolveRealCacheFileUnderKeyDir(rawPath, keySegment) ?: continue
                val mappedKey = keyByPath[target.path]
                val dirKey = if (canonicalRoot != null &&
                    target.parentFile?.parentFile?.path == canonicalRoot
                ) {
                    target.parentFile?.name
                } else {
                    null
                }
                val exists = target.exists() && target.isFile
                if (exists) {
                    // Read the key's latest row before refreshing the active-key snapshot: the
                    // row is the only witness of a commit that finished between the sync commit
                    // and this callback (its operation has already unregistered by then).
                    val read = readRowSafely(metadataStore, keySegment)
                    if (read !is RowRead.Found) continue
                    val freshCommit = liveCachePointerOf(read.row).mayReference(target.path)
                    if (keySegment in activeOperationKeys() || freshCommit) continue
                } else if (keySegment in activeOperationKeys()) {
                    // An active operation manages this key's directory; the state it produces is
                    // published by that operation itself, so this path leaves no trace at all.
                    continue
                }
                if (mappedKey != null) {
                    affectedKeys.add(mappedKey)
                } else if (dirKey != null) {
                    // The DB row may already be gone (sync deleted it first); the key directory
                    // name still identifies which Cached state must be dropped.
                    affectedKeys.add(dirKey)
                }
                if (exists && target.delete()) {
                    deletedCount++
                    (fileService as? CachedDigestMemoInvalidator)
                        ?.invalidateCachedDigest(target.absolutePath)
                    PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, target.parentFile)
                }
            }
            // A deleted file must not keep advertising 已离线 until the next global refresh.
            invalidateDownloadStates(affectedKeys)
            if (deletedCount > 0) {
                Log.i(TAG, "Removed $deletedCount invalidated cached PDF file(s)")
            }
            if (deletedCount > 0 || affectedKeys.isNotEmpty()) {
                notifyNoteImageInvalidation()
            }
            deletedCount
        }
    }

    override suspend fun prefetchCollection(
        collectionKey: String,
        includeSubcollections: Boolean,
        onProgress: (completed: Int, total: Int) -> Unit
    ): Result<Int> = prefetchCollectionWithReport(
        collectionKey = collectionKey,
        includeSubcollections = includeSubcollections,
        protectedAttachmentKey = null,
        onProgress = onProgress
    ).map { it.available }

    override suspend fun planPrefetch(
        collectionKey: String,
        includeSubcollections: Boolean,
        localOnly: Boolean
    ): Result<PrefetchPlan> = withContext(ioDispatcher) {
        try {
            val trimmedKey = collectionKey.trim()
            if (trimmedKey.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("Collection key must not be empty"))
            }

            val collectionKeys = if (includeSubcollections) {
                metadataStore.getCollectionTreeKeys(trimmedKey).ifEmpty { listOf(trimmedKey) }
            } else {
                listOf(trimmedKey)
            }
            val pdfAttachments = metadataStore.getPdfAttachmentsInCollections(collectionKeys)

            val mirrorPath = prefs.localStorageMirrorPath
            val directMirror = mirrorPath.isNotBlank() &&
                !mirrorPath.startsWith("content://", ignoreCase = true)
            val directMirrorRoot = if (directMirror) {
                File(mirrorPath).takeIf { it.exists() && it.isDirectory && it.canRead() }
            } else {
                null
            }
            var alreadyCachedCount = 0
            var toCacheCount = 0
            var estimatedDownloadBytes = 0L
            for (attachment in pdfAttachments) {
                currentCoroutineContext().ensureActive()
                val candidate = inspectCachedCandidate(
                    attachment = attachment,
                    cacheRootDir = cacheRootDir,
                    rawPath = attachment.localCachePath,
                    ownership = CacheOwnership.rule(prefs)
                )
                if (candidate is CachedCandidateCheck.Usable) {
                    alreadyCachedCount++
                    continue
                }
                val mirrorFile = directMirrorRoot?.let { mirrorRoot ->
                    runCatching { OneDrivePathEncoder.validateAttachmentKey(attachment.key) }
                        .getOrNull()
                        ?.let { safeKey -> locateDirectMirrorFile(mirrorRoot, safeKey, attachment) }
                }
                if (mirrorFile != null) {
                    // A directly readable local-folder file is resolved in place: the prefetch
                    // writes nothing to the app cache and consumes no download budget.
                    alreadyCachedCount++
                    continue
                }
                if (directMirror && (directMirrorRoot == null || localOnly)) {
                    // A folder-only direct-folder prefetch never writes app-cache bytes, and an
                    // unreadable configured folder fails before any download: a missing file is
                    // not a pending download and must not trigger the over-limit prompt.
                    continue
                }
                toCacheCount++
                val estimate = attachment.cachedSizeBytes
                    .takeIf { it > 0L }
                    ?: estimatedPdfBytes.coerceAtLeast(0L)
                estimatedDownloadBytes =
                    CacheBudgetEstimator.addSaturated(estimatedDownloadBytes, estimate)
            }

            val currentCacheBytes = PdfCacheEvictor.scanCachedFiles(cacheRootDir).totalBytes
            val limitBytes = cacheLimitProvider()
            val budget = CacheBudgetEstimator.compute(
                estimatedDownloadBytes = estimatedDownloadBytes,
                currentCacheBytes = currentCacheBytes,
                cacheLimitBytes = limitBytes
            )

            Result.success(
                PrefetchPlan(
                    totalCount = pdfAttachments.size,
                    alreadyCachedCount = alreadyCachedCount,
                    toCacheCount = toCacheCount,
                    estimatedDownloadBytes = estimatedDownloadBytes,
                    currentCacheBytes = budget.currentCacheBytes,
                    cacheLimitBytes = budget.cacheLimitBytes,
                    availableCacheBytes = budget.availableCacheBytes,
                    exceedsCacheLimit = budget.exceedsCacheLimit,
                    downloadBudgetBytes = budget.downloadBudgetBytes
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun resolvePrefetchOne(
        attachment: AttachmentEntity,
        prefetchResolver: PrefetchFileResolver?,
        budgetedResolver: BudgetedPrefetchFileResolver?,
        localOnly: Boolean,
        downloadBudget: PrefetchDownloadBudget?,
        readerKeys: Set<String>
    ): Result<File> = when {
        prefetchResolver == null -> fileService.ensureCachedAttachment(attachment)
        // Folder-only setup: same source as the reader open, and OneDrive (which is
        // not configured) is never asked.
        localOnly && downloadBudget != null && budgetedResolver != null ->
            budgetedResolver.ensureLocalMirrorForPrefetch(
                attachment,
                readerKeys,
                downloadBudget
            )
        localOnly -> prefetchResolver.ensureLocalMirrorForPrefetch(attachment, readerKeys)
        downloadBudget != null && budgetedResolver != null ->
            budgetedResolver.ensureCachedForPrefetch(attachment, readerKeys, downloadBudget)
        else -> prefetchResolver.ensureCachedForPrefetch(
            attachment,
            readerKeys,
            prefetchBudget = downloadBudget?.remainingBytes
        )
    }

    override suspend fun prefetchCollectionWithReport(
        collectionKey: String,
        includeSubcollections: Boolean,
        protectedAttachmentKey: String?,
        localOnly: Boolean,
        maxNewCacheBytes: Long?,
        onProgress: (completed: Int, total: Int) -> Unit
    ): Result<PrefetchReport> = withContext(ioDispatcher) {
        val prefetch = ActivePrefetch(currentCoroutineContext()[Job])
        synchronized(prefetchLock) { activePrefetches.add(prefetch) }
        try {
            val trimmedKey = collectionKey.trim()
            if (trimmedKey.isEmpty()) {
                return@withContext Result.failure(IllegalArgumentException("Collection key must not be empty"))
            }

            val collectionKeys = if (includeSubcollections) {
                metadataStore.getCollectionTreeKeys(trimmedKey).ifEmpty { listOf(trimmedKey) }
            } else {
                listOf(trimmedKey)
            }

            val pdfAttachments = metadataStore.getPdfAttachmentsInCollections(collectionKeys)
            val total = pdfAttachments.size
            onProgress(0, total)

            if (total == 0) {
                return@withContext Result.success(
                    PrefetchReport(retainedCache = 0, mirrored = 0, evicted = 0, failed = 0, total = 0)
                )
            }

            val provenance = fileService as? AttachmentResolutionProvenance
            // A real file service resolves a prefetch without recording a read; a plain
            // `OneDriveFileService` (test double) only has `ensureCachedAttachment`.
            val prefetchResolver = fileService as? PrefetchFileResolver
            val budgetedResolver = prefetchResolver as? BudgetedPrefetchFileResolver
            // The caller's ceiling may come from a preflight snapshot taken before a long
            // confirmation wait. Clamp it to the cache space free right now so the batch cannot
            // overflow the limit and let LRU evict files this same batch just downloaded.
            val effectiveMaxNewCacheBytes = CacheBudgetEstimator.clampToFreeNow(
                requestedBudgetBytes = maxNewCacheBytes,
                currentCacheBytes = PdfCacheEvictor.scanCachedFiles(cacheRootDir).totalBytes,
                cacheLimitBytes = cacheLimitProvider()
            )
            val downloadBudget = effectiveMaxNewCacheBytes?.let(::PrefetchDownloadBudget)
            val readerKeys = setOfNotNull(protectedAttachmentKey)
            val resolved = LinkedHashMap<String, Pair<File, AttachmentResolutionSource>>()
            val skippedKeys = LinkedHashSet<String>()
            var completedCount = 0
            var lastFailure: Throwable? = null
            val safScanScope = openSafMirrorScanScopeOrNull(fileService, pdfAttachments.map { it.key })
            try {
                for (attachment in pdfAttachments) {
                    currentCoroutineContext().ensureActive()
                    val resolveCall: suspend () -> Result<File> = {
                        resolvePrefetchOne(attachment, prefetchResolver, budgetedResolver, localOnly, downloadBudget, readerKeys)
                    }
                    val result = try {
                        if (safScanScope != null) safScanScope.run { resolveCall() } else resolveCall()
                    } catch (ce: CancellationException) {
                        // A service-level clear/cancel is reported as a cancellation value so the
                        // caller can reset its progress state; a cancelled Job still propagates from
                        // the surrounding withContext even if this block returns normally.
                        return@withContext Result.failure(ce)
                    }
                    val file = result.getOrNull()
                    if (file != null) {
                        val source = provenance?.lastResolutionSource(attachment.key)
                            ?: AttachmentResolutionSource.CACHE
                        resolved[attachment.key] = file to source
                        lastFailure = null
                    } else {
                        val failure = result.exceptionOrNull()
                        // A clear/cancel rejects the operation with a CancellationException value; stop
                        // the whole batch instead of walking the remaining attachments.
                        if (failure is CancellationException) {
                            return@withContext Result.failure(failure)
                        }
                        if (failure is PrefetchBudgetExceededException) {
                            // The attachment does not fit the remaining budget: skip it without a
                            // download and without treating it as a batch failure.
                            skippedKeys.add(attachment.key)
                            completedCount++
                            onProgress(completedCount, total)
                            continue
                        }
                        lastFailure = failure
                    }
                    completedCount++
                    onProgress(completedCount, total)
                    // Short-circuit immediately when OneDrive is unconfigured, signed out, or expired
                    // so large collections never loop through hundreds of auth failures. A revoked
                    // local folder is equally terminal (it must not be retried per attachment). In a
                    // folder-only batch no OneDrive auth failure can occur: a PDF the folder lacks is
                    // a per-attachment failure and the loop simply continues with the next one.
                    val failure = result.exceptionOrNull()
                    if (failure is OneDriveAuthException ||
                        failure is LocalMirrorPermissionRevokedException ||
                        failure is LocalMirrorUnavailableException
                    ) {
                        break
                    }
                }
            } finally { safScanScope?.close() }

            // One bounded final eviction, protecting the attachment the reader currently shows.
            // Without it the counts below could describe files the next eviction removes.
            val eviction = PdfCacheEvictor.evictWithOutcome(
                cacheRootDir = cacheRootDir,
                metadataStore = metadataStore,
                limitBytes = cacheLimitProvider(),
                protectedAttachmentKey = protectedAttachmentKey,
                activeAttachmentKeys = { activeOperationKeys() }
            )
            invalidateDownloadStates(eviction)
            if (eviction.evictedCount > 0 || eviction.clearedMissingKeys.isNotEmpty()) {
                notifyNoteImageInvalidation()
            }

            // Classify from what is *actually readable now*, not from mid-loop success calls.
            var retainedCache = 0
            var mirrored = 0
            var evicted = 0
            var failed = 0
            var skippedOverLimit = 0
            for (attachment in pdfAttachments) {
                if (attachment.key in skippedKeys) {
                    skippedOverLimit++
                    continue
                }
                val entry = resolved[attachment.key]
                val file = entry?.first
                val stillThere = isReadableLocalFile(file) &&
                    attachment.key !in eviction.evictedKeys
                when {
                    stillThere && entry?.second == AttachmentResolutionSource.MIRROR -> mirrored++
                    stillThere -> retainedCache++
                    // Succeeded earlier in the batch but no longer on disk: this is exactly the
                    // "download succeeded, then LRU removed it" case that must be reported.
                    entry != null -> evicted++
                    else -> failed++
                }
            }
            val report = PrefetchReport(
                retainedCache = retainedCache,
                mirrored = mirrored,
                evicted = evicted,
                failed = failed,
                total = total,
                skippedOverLimit = skippedOverLimit
            )

            // A batch whose usable result is empty is a failure, not "0 cached".
            if (report.available == 0 && lastFailure != null) {
                // The typed local-folder failures pass through unchanged: like a reader open in a
                // folder-only setup, the host then offers the folder picker, never OneDrive.
                val safeFailure = if (lastFailure is OneDriveAuthException ||
                    lastFailure is SafeDownloadException ||
                    lastFailure is LocalMirrorPermissionRevokedException ||
                    lastFailure is LocalMirrorUnavailableException ||
                    lastFailure is LocalMirrorAttachmentMissingException ||
                    lastFailure is LocalMirrorCopyMismatchException
                ) {
                    lastFailure
                } else {
                    safeDownloadException(lastFailure, safeDownloadFailureMessage(lastFailure, strings))
                }
                Result.failure(safeFailure)
            } else {
                Result.success(report)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Collection prefetch failed: ${t.javaClass.simpleName}") }
            Result.failure(safeDownloadException(t, safeDownloadFailureMessage(t, strings)))
        } finally {
            synchronized(prefetchLock) { activePrefetches.remove(prefetch) }
            prefetch.done.complete(Unit)
        }
    }

    override suspend fun planTranslationBatch(
        request: TranslationBatchRequest,
        localOnly: Boolean
    ): Result<TranslationBatchPlan> = withContext(ioDispatcher) {
        try {
            val selections = request.papers.map { paper ->
                TranslationPdfSelector.select(
                    item = paper.item,
                    attachments = paper.attachments,
                    manualPair = paper.manualPair,
                    policy = request.policy
                )
            }
            val safProbeKeys: Set<String> = if (localOnly) {
                selections.filterIsInstance<PaperTranslationSelection.Selected>().flatMap { it.targets }.map { it.key }.toSet()
            } else emptySet()
            val mirrorPath = prefs.localStorageMirrorPath
            val directMirror = mirrorPath.isNotBlank() &&
                !mirrorPath.startsWith("content://", ignoreCase = true)
            val directMirrorRoot = if (directMirror) {
                File(mirrorPath).takeIf { it.exists() && it.isDirectory && it.canRead() }
            } else {
                null
            }

            var papersWithTranslation = 0
            var papersWithoutTranslation = 0
            var papersAmbiguous = 0
            var papersAlreadyOffline = 0
            var targetFileCount = 0
            var filesToDownload = 0
            var alreadyOfflineFiles = 0
            var estimatedDownloadBytes = 0L
            var unavailableInLocalFolder = 0
            var formatChoiceRelevant = false
            val allTargets = mutableListOf<TranslationAttachmentTarget>()
            val downloadTargets = mutableListOf<TranslationAttachmentTarget>()

            fun isTargetOffline(attachment: AttachmentEntity): Boolean {
                val candidate = inspectCachedCandidate(
                    attachment = attachment,
                    cacheRootDir = cacheRootDir,
                    rawPath = attachment.localCachePath,
                    ownership = CacheOwnership.rule(prefs)
                )
                if (candidate is CachedCandidateCheck.Usable) return true
                if (directMirrorRoot != null) {
                    val safeKey = runCatching { OneDrivePathEncoder.validateAttachmentKey(attachment.key) }
                        .getOrNull()
                    if (safeKey != null && locateDirectMirrorFile(directMirrorRoot, safeKey, attachment) != null) {
                        return true
                    }
                }
                return false
            }

            val localProbe = fileService as? LocalMirrorAvailabilityProbe
            val safScanScope = openSafMirrorScanScopeOrNull(fileService, safProbeKeys)
            suspend fun isUnavailableInLocalFolder(attachment: AttachmentEntity): Boolean {
                if (!localOnly) return false
                if (localProbe != null) {
                    return runCatching {
                        if (safScanScope != null) safScanScope.run { !localProbe.hasLocalMirrorCopyForPrefetch(attachment) }
                        else !localProbe.hasLocalMirrorCopyForPrefetch(attachment)
                    }.getOrDefault(false)
                }
                return directMirror && (
                    directMirrorRoot == null || locateDirectMirrorTarget(directMirrorRoot, attachment) == null
                    )
            }

            try {
                request.papers.forEachIndexed { index, paper ->
                    currentCoroutineContext().ensureActive()
                    val selection = selections[index]
                    when (selection) {
                        is PaperTranslationSelection.Selected -> {
                            if (selection.evidence != null) papersWithTranslation++
                            // A fallback original / all-PDF selection has no translation evidence
                            // but is selected for download, not skipped as untranslated.
                            val candidateFormats = (selection.formats + selection.candidates.map { it.format })
                                .filter { it != TranslationFormat.UNSPECIFIED }
                                .distinct()
                            if (candidateFormats.size > 1) formatChoiceRelevant = true
                            val selectedTargets = selection.targets.distinctBy { it.key }
                            var offlineForPaper = 0
                            selectedTargets.forEach { attachment ->
                                val format = selection.formats.getOrNull(
                                    selection.targets.indexOfFirst { it.key == attachment.key }
                                ) ?: TranslationFormat.UNSPECIFIED
                                val marker = selection.candidates
                                    .firstOrNull { it.attachment.key == attachment.key }
                                    ?.marker
                                val candidateTarget = TranslationAttachmentTarget(
                                    itemKey = paper.item.key,
                                    itemTitle = paper.item.title,
                                    attachment = attachment,
                                    evidence = selection.evidence,
                                    format = format,
                                    marker = marker
                                )
                                allTargets += candidateTarget
                                targetFileCount++
                                if (isTargetOffline(attachment)) {
                                    offlineForPaper++
                                    alreadyOfflineFiles++
                                } else if (isUnavailableInLocalFolder(attachment)) {
                                    // Folder-only mode never falls back to Graph: keep this target only
                                    // in the warning count, not in "will queue" or the byte estimate.
                                    unavailableInLocalFolder++
                                } else {
                                    filesToDownload++
                                    downloadTargets += candidateTarget
                                    val estimate = attachment.cachedSizeBytes
                                        .takeIf { it > 0L }
                                        ?: estimatedPdfBytes.coerceAtLeast(0L)
                                    estimatedDownloadBytes = CacheBudgetEstimator.addSaturated(
                                        estimatedDownloadBytes,
                                        estimate
                                    )
                                }
                            }
                            if (selectedTargets.isNotEmpty() && offlineForPaper == selectedTargets.size) {
                                papersAlreadyOffline++
                            }
                        }
                        is PaperTranslationSelection.Ambiguous -> papersAmbiguous++
                        is PaperTranslationSelection.Skipped -> when (selection.reason) {
                            TranslationSkipReason.AMBIGUOUS_ORIGINAL,
                            TranslationSkipReason.AMBIGUOUS_TRANSLATION -> papersAmbiguous++
                            else -> papersWithoutTranslation++
                        }
                        is PaperTranslationSelection.NoPdf -> papersWithoutTranslation++
                    }
                }
            } finally { safScanScope?.close() }

            val currentCacheBytes = PdfCacheEvictor.scanCachedFiles(cacheRootDir).totalBytes
            val limitBytes = cacheLimitProvider()
            val budget = CacheBudgetEstimator.compute(
                estimatedDownloadBytes = estimatedDownloadBytes,
                currentCacheBytes = currentCacheBytes,
                cacheLimitBytes = limitBytes
            )
            val summary = TranslationBatchOptionSummary(
                scope = request.policy.scope,
                formatPreference = request.policy.formatPreference,
                formatChoiceRelevant = formatChoiceRelevant,
                maxFilesPerPaper = if (
                    request.policy.formatPreference == TranslationFormatPreference.BOTH &&
                        request.policy.scope != TranslationDownloadScope.ALL_PDFS
                ) 2 else 1
            )
            Result.success(
                TranslationBatchPlan(
                    selectedPaperCount = request.papers.size,
                    papersWithTranslation = papersWithTranslation,
                    papersWithoutTranslation = papersWithoutTranslation,
                    papersAmbiguous = papersAmbiguous,
                    papersAlreadyOffline = papersAlreadyOffline,
                    targetFileCount = targetFileCount,
                    filesToDownload = filesToDownload,
                    alreadyOfflineFiles = alreadyOfflineFiles,
                    estimatedDownloadBytes = estimatedDownloadBytes,
                    currentCacheBytes = budget.currentCacheBytes,
                    cacheLimitBytes = budget.cacheLimitBytes,
                    availableCacheBytes = budget.availableCacheBytes,
                    exceedsCacheLimit = budget.exceedsCacheLimit,
                    downloadBudgetBytes = budget.downloadBudgetBytes,
                    optionSummary = summary,
                    preview = selections,
                    targets = allTargets,
                    downloadTargets = downloadTargets,
                    unavailableInLocalFolder = unavailableInLocalFolder
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun locateDirectMirrorTarget(root: File?, attachment: AttachmentEntity): File? {
        if (root == null) return null
        val safeKey = runCatching { OneDrivePathEncoder.validateAttachmentKey(attachment.key) }
            .getOrNull() ?: return null
        return locateDirectMirrorFile(root, safeKey, attachment)
    }

    override suspend fun prefetchTranslationBatch(
        request: TranslationBatchExecutionRequest,
        onProgress: (completed: Int, total: Int, itemKey: String) -> Unit,
        onItemState: (TranslationItemProgress) -> Unit
    ): Result<TranslationBatchReport> = withContext(ioDispatcher) {
        val prefetch = ActivePrefetch(currentCoroutineContext()[Job])
        synchronized(prefetchLock) { activePrefetches.add(prefetch) }
        try {
            val coordinator = transferCoordinator
            if (coordinator != null) {
                prefetchTranslationBatchViaCoordinator(coordinator, request, onProgress, onItemState)
            } else {
                prefetchTranslationBatchDirect(request, onProgress, onItemState)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            runCatching { Log.w(TAG, "Translation batch prefetch failed: ${t.javaClass.simpleName}") }
            Result.failure(safeDownloadException(t, safeDownloadFailureMessage(t, strings)))
        } finally {
            synchronized(prefetchLock) { activePrefetches.remove(prefetch) }
            prefetch.done.complete(Unit)
        }
    }

    private suspend fun prefetchTranslationBatchDirect(
        request: TranslationBatchExecutionRequest,
        onProgress: (completed: Int, total: Int, itemKey: String) -> Unit,
        onItemState: (TranslationItemProgress) -> Unit
    ): Result<TranslationBatchReport> {
        val targets = request.targets
        val total = targets.size
        onProgress(0, total, "")
        if (total == 0) {
            return Result.success(
                TranslationBatchReport(
                    selectedPaperCount = request.selectedPaperCount,
                    plannedFileCount = 0,
                    noTranslationPapers = request.noTranslationPapers,
                    ambiguousPapers = request.ambiguousPapers,
                    alreadyOfflineFiles = request.alreadyOfflineFiles,
                    retainedCache = 0,
                    mirrored = 0,
                    evicted = 0,
                    failed = 0,
                    skippedOverLimit = 0,
                    cancelled = 0,
                    alreadyOfflinePapers = request.alreadyOfflinePapers
                )
            )
        }
        val budget = CacheBudgetEstimator.clampToFreeNow(
            requestedBudgetBytes = request.maxNewCacheBytes,
            currentCacheBytes = PdfCacheEvictor.scanCachedFiles(cacheRootDir).totalBytes,
            cacheLimitBytes = cacheLimitProvider()
        )?.let(::PrefetchDownloadBudget)
        val provenance = fileService as? AttachmentResolutionProvenance
        val prefetchResolver = fileService as? PrefetchFileResolver
        val budgetedResolver = prefetchResolver as? BudgetedPrefetchFileResolver
        val readerKeys = setOfNotNull(request.protectedAttachmentKey)
        val mirrorPath = prefs.localStorageMirrorPath
        val directMirror = mirrorPath.isNotBlank() &&
            !mirrorPath.startsWith("content://", ignoreCase = true)
        val localOnly = request.localOnly
        val resolved = LinkedHashMap<String, Pair<File, AttachmentResolutionSource>>()
        val skippedOverLimit = LinkedHashSet<String>()
        val skippedUnavailable = LinkedHashSet<String>()
        val cancelledKeys = LinkedHashSet<String>()
        val failedKeys = LinkedHashSet<String>()
        var completedCount = 0
        var lastFailure: Throwable? = null
        var stoppedBySourceFailure = false

        val safScanScope = openSafMirrorScanScopeOrNull(fileService, targets.map { it.attachment.key })
        try {
            for ((index, target) in targets.withIndex()) {
                currentCoroutineContext().ensureActive()
                val key = target.attachment.key
                onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.RUNNING))
                val resolveCall: suspend () -> Result<File> = {
                    resolvePrefetchOne(target.attachment, prefetchResolver, budgetedResolver, localOnly, budget, readerKeys)
                }
                val result = try {
                    if (safScanScope != null) safScanScope.run { resolveCall() } else resolveCall()
                } catch (ce: CancellationException) {
                    throw ce
                }
                val file = result.getOrNull()
                if (file != null) {
                    resolved[key] = file to (provenance?.lastResolutionSource(key) ?: AttachmentResolutionSource.CACHE)
                    onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.SUCCEEDED))
                    lastFailure = null
                } else {
                    val failure = result.exceptionOrNull()
                    when {
                        failure is CancellationException || failure is DownloadCancelledException -> {
                            cancelledKeys += key
                            onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.CANCELLED))
                            for (rest in index + 1 until total) {
                                val restKey = targets[rest].attachment.key
                                cancelledKeys += restKey
                                onItemState(
                                    TranslationItemProgress(
                                        targets[rest].itemKey,
                                        restKey,
                                        TranslationItemState.CANCELLED
                                    )
                                )
                            }
                            completedCount = total
                            onProgress(completedCount, total, key)
                            break
                        }
                        failure is PrefetchBudgetExceededException -> {
                            skippedOverLimit += key
                            onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.SKIPPED_OVER_LIMIT))
                        }
                        failure is LocalMirrorAttachmentMissingException && localOnly -> {
                            skippedUnavailable += key
                            onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.SKIPPED_UNAVAILABLE))
                        }
                        else -> {
                            lastFailure = failure
                            failedKeys += key
                            onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.FAILED))
                        }
                    }
                    if (failure is OneDriveAuthException ||
                        failure is LocalMirrorPermissionRevokedException ||
                        failure is LocalMirrorUnavailableException
                    ) {
                        stoppedBySourceFailure = true
                        for (rest in index + 1 until total) {
                            val restKey = targets[rest].attachment.key
                            failedKeys += restKey
                            onItemState(TranslationItemProgress(targets[rest].itemKey, restKey, TranslationItemState.FAILED))
                        }
                        completedCount = total
                        onProgress(completedCount, total, key)
                        break
                    }
                }
                completedCount++
                onProgress(completedCount, total, key)
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            safScanScope?.close()
        }
        return Result.success(
            finalizeTranslationBatchReport(
                request = request,
                resolved = resolved,
                skippedOverLimit = skippedOverLimit,
                skippedUnavailable = skippedUnavailable,
                cancelledKeys = cancelledKeys,
                failedKeys = failedKeys,
                lastFailure = lastFailure,
                stoppedBySourceFailure = stoppedBySourceFailure
            )
        ).let { result ->
            if (resolved.isEmpty() && lastFailure != null && cancelledKeys.isEmpty() &&
                failedKeys.isNotEmpty() && failedKeys.size == total
            ) {
                val safeFailure = if (lastFailure is OneDriveAuthException ||
                    lastFailure is SafeDownloadException ||
                    lastFailure is LocalMirrorPermissionRevokedException ||
                    lastFailure is LocalMirrorUnavailableException ||
                    lastFailure is LocalMirrorAttachmentMissingException ||
                    lastFailure is LocalMirrorCopyMismatchException
                ) {
                    lastFailure
                } else {
                    safeDownloadException(lastFailure!!, safeDownloadFailureMessage(lastFailure!!, strings))
                }
                Result.failure(safeFailure)
            } else {
                result
            }
        }
    }

    private suspend fun prefetchTranslationBatchViaCoordinator(
        coordinator: PdfTransferCoordinator,
        request: TranslationBatchExecutionRequest,
        onProgress: (completed: Int, total: Int, itemKey: String) -> Unit,
        onItemState: (TranslationItemProgress) -> Unit
    ): Result<TranslationBatchReport> {
        if (request.targets.isEmpty()) {
            return prefetchTranslationBatchViaCoordinatorInner(
                coordinator = coordinator,
                request = request,
                batchId = "",
                onEviction = {},
                onProgress = onProgress,
                onItemState = onItemState
            )
        }
        val batchId = request.batchId ?: "translation-batch-${System.nanoTime()}"
        val finalized = AtomicBoolean(false)
        fun finishBatch(evictedKeys: Set<String> = emptySet()) {
            if (finalized.compareAndSet(false, true)) {
                coordinator.finalizeBatch(batchId, evictedKeys)
            }
        }
        coordinator.createBatch(
            batchId = batchId,
            label = request.batchLabel ?: batchId,
            kind = TransferKind.TRANSLATION_BATCH,
            policySummary = request.policy.formatPreference.name,
            deferFinalization = true
        )
        try {
            return prefetchTranslationBatchViaCoordinatorInner(
                coordinator = coordinator,
                request = request,
                batchId = batchId,
                onEviction = ::finishBatch,
                onProgress = onProgress,
                onItemState = onItemState
            )
        } catch (ce: CancellationException) {
            // Dropping the prefetch coroutine must stop the app-scoped coordinator work too; the
            // cache wipe / cancelAllPrefetchesAndAwait caller waits for done and expects idle.
            coordinator.cancelBatch(batchId)
            finishBatch()
            withContext(NonCancellable) {
                withTimeoutOrNull(DEFAULT_PREFETCH_QUIESCE_TIMEOUT_MS) {
                    coordinator.queue.first { snapshot ->
                        val batchState = snapshot.batches.firstOrNull { it.id == batchId }?.state
                        val batchIsTerminal = batchState == null ||
                            batchState == TransferBatchState.CANCELLED ||
                            batchState == TransferBatchState.COMPLETED ||
                            batchState == TransferBatchState.COMPLETED_WITH_FAILURES
                        batchIsTerminal && snapshot.items.none {
                            it.belongsToBatch(batchId) &&
                                (it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING)
                        }
                    }
                    true
                }
            }
            finishBatch() // idempotent (AtomicBoolean)
            throw ce
        } finally {
            finishBatch()
        }
    }

    private suspend fun prefetchTranslationBatchViaCoordinatorInner(
        coordinator: PdfTransferCoordinator,
        request: TranslationBatchExecutionRequest,
        batchId: String,
        onEviction: (Set<String>) -> Unit,
        onProgress: (completed: Int, total: Int, itemKey: String) -> Unit,
        onItemState: (TranslationItemProgress) -> Unit
    ): Result<TranslationBatchReport> {
        val targets = request.targets
        val total = targets.size
        onProgress(0, total, "")
        if (total == 0) {
            return Result.success(
                TranslationBatchReport(
                    selectedPaperCount = request.selectedPaperCount,
                    plannedFileCount = 0,
                    noTranslationPapers = request.noTranslationPapers,
                    ambiguousPapers = request.ambiguousPapers,
                    alreadyOfflineFiles = request.alreadyOfflineFiles,
                    retainedCache = 0,
                    mirrored = 0,
                    evicted = 0,
                    failed = 0,
                    skippedOverLimit = 0,
                    cancelled = 0,
                    alreadyOfflinePapers = request.alreadyOfflinePapers
                )
            )
        }
        val budget = CacheBudgetEstimator.clampToFreeNow(
            requestedBudgetBytes = request.maxNewCacheBytes,
            currentCacheBytes = PdfCacheEvictor.scanCachedFiles(cacheRootDir).totalBytes,
            cacheLimitBytes = cacheLimitProvider()
        )?.let(::PrefetchDownloadBudget)
        val finiteBudgetMutex = if (budget != null) Mutex() else null
        val provenance = fileService as? AttachmentResolutionProvenance
        val prefetchResolver = fileService as? PrefetchFileResolver
        val budgetedResolver = prefetchResolver as? BudgetedPrefetchFileResolver
        val readerKeys = setOfNotNull(request.protectedAttachmentKey)
        val localOnly = request.localOnly
        val resolved = java.util.concurrent.ConcurrentHashMap<String, Pair<File, AttachmentResolutionSource>>()
        val skippedOverLimit = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val skippedUnavailable = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val cancelledKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val failedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val failureByKey = java.util.concurrent.ConcurrentHashMap<String, Throwable>()
        val completed = java.util.concurrent.atomic.AtomicInteger(0)
        var stoppedBySourceFailure = false

        val resolvedInResolver = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val safScanScope = openSafMirrorScanScopeOrNull(fileService, targets.map { it.attachment.key })
        try {
        suspend fun enqueueBatchTargets(): List<Pair<TranslationAttachmentTarget, TransferHandle>> {
            val handles = ArrayList<Pair<TranslationAttachmentTarget, TransferHandle>>(total)
            for (target in targets) {
            val key = target.attachment.key
            // A-05-1: cancellation of the producer must unwind through the outer catch (cancelBatch +
            // quiesce + finishBatch + rethrow), never be swallowed as a per-target "continue".
            currentCoroutineContext().ensureActive()
            if (coordinator.isBatchClosed(batchId)) {
                if (coordinator.isBatchClosedBySourceFailure(batchId)) {
                    // B-05-1: closed by source failure -> unqueued targets count as failed + stopped.
                    failedKeys += key
                    failureByKey[key] = TransferSourceStoppedException(
                        key,
                        IllegalStateException("Transfer batch admission closed after source failure")
                    )
                    stoppedBySourceFailure = true
                    onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.FAILED))
                } else {
                    // Closed by cancel / finalize / normal completion: reuse reports cancelled, 0 downloads,
                    // no failure or stoppedBySourceFailure flag.
                    cancelledKeys += key
                    onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.CANCELLED))
                }
                onProgress(completed.incrementAndGet(), total, key)
                continue
            }
            beforeBatchEnqueueForTest?.invoke(key)
            val handle = coordinator.enqueue(
                attachment = target.attachment,
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.USER_BATCH,
                batchId = batchId,
                resolver = {
                    onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.RUNNING))
                    val resolveCall: suspend () -> Result<File> = {
                        resolvePrefetchOne(target.attachment, prefetchResolver, budgetedResolver, localOnly, budget, readerKeys)
                    }
                    val resolverBlock: suspend () -> Result<File> = {
                        if (safScanScope != null) safScanScope.run { resolveCall() } else resolveCall()
                    }
                    val result = if (finiteBudgetMutex != null) {
                        finiteBudgetMutex.withLock { resolverBlock() }
                    } else {
                        resolverBlock()
                    }
                    if (result.isSuccess) {
                        resolvedInResolver += key
                        onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.SUCCEEDED))
                    } else {
                        val failure = result.exceptionOrNull()
                        when {
                            failure is PrefetchBudgetExceededException -> {
                                skippedOverLimit += key
                                onItemState(
                                    TranslationItemProgress(
                                        target.itemKey,
                                        key,
                                        TranslationItemState.SKIPPED_OVER_LIMIT
                                    )
                                )
                            }
                            failure is LocalMirrorAttachmentMissingException && localOnly -> {
                                skippedUnavailable += key
                                onItemState(
                                    TranslationItemProgress(
                                        target.itemKey,
                                        key,
                                        TranslationItemState.SKIPPED_UNAVAILABLE
                                    )
                                )
                            }
                            failure is CancellationException || failure is DownloadCancelledException -> {
                                cancelledKeys += key
                                onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.CANCELLED))
                            }
                            else -> {
                                failedKeys += key
                                if (failure != null) failureByKey[key] = failure
                                onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.FAILED))
                            }
                        }
                    }
                    result
                },
                retryResolverFactory = PrefetchRetryFactory(this, localOnly, readerKeys)
            )
            handles += target to handle
            }
            return handles
        }
        val handles = coordinator.withBatchPublishScope { enqueueBatchTargets() }
        handles.forEach { (target, handle) ->
            val key = target.attachment.key
            val result = awaitBatchResultOrCut(handle, coordinator, batchId)
            if (result == null) {
                cancelledKeys += key
                onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.CANCELLED))
                onProgress(completed.incrementAndGet(), total, key)
                return@forEach
            }
            if (result.isSuccess) {
                val file = result.getOrNull()
                if (file != null && resolved.putIfAbsent(
                        key,
                        file to (provenance?.lastResolutionSource(key) ?: AttachmentResolutionSource.CACHE)
                    ) == null
                ) {
                    if (!resolvedInResolver.remove(key)) {
                        onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.SUCCEEDED))
                    }
                } else {
                    resolvedInResolver.remove(key)
                }
            } else {
                val failure = result.exceptionOrNull()
                val rejectedBySourceFailure = handle.rejectedBySourceFailureClose &&
                    (failure is DownloadCancelledException || failure is CancellationException)
                when {
                    // A producer that saw the batch open just before enqueue can still receive a
                    // rejected handle after a source-stopping close wins the admission lock. The
                    // handle carries the lock-time rejection reason, so that unqueued target is
                    // classified exactly like the closed-batch pre-check branch above.
                    rejectedBySourceFailure -> {
                        if (failedKeys.add(key)) {
                            failureByKey[key] = TransferSourceStoppedException(
                                key,
                                IllegalStateException("Transfer batch admission closed after source failure")
                            )
                            onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.FAILED))
                        }
                        stoppedBySourceFailure = true
                    }
                    failure is PrefetchBudgetExceededException -> {
                        if (skippedOverLimit.add(key)) {
                            onItemState(
                                TranslationItemProgress(target.itemKey, key, TranslationItemState.SKIPPED_OVER_LIMIT)
                            )
                        }
                    }
                    failure is LocalMirrorAttachmentMissingException && localOnly -> {
                        if (skippedUnavailable.add(key)) {
                            onItemState(
                                TranslationItemProgress(target.itemKey, key, TranslationItemState.SKIPPED_UNAVAILABLE)
                            )
                        }
                    }
                    failure is DownloadCancelledException || failure is CancellationException -> {
                        if (cancelledKeys.add(key)) {
                            onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.CANCELLED))
                        }
                    }
                    else -> {
                        if (failedKeys.add(key)) {
                            if (failure != null) failureByKey[key] = failure
                            onItemState(TranslationItemProgress(target.itemKey, key, TranslationItemState.FAILED))
                        }
                        if (failure is TransferSourceStoppedException ||
                            failure is OneDriveAuthException ||
                            failure is LocalMirrorPermissionRevokedException ||
                            failure is LocalMirrorUnavailableException
                        ) {
                            stoppedBySourceFailure = true
                        }
                    }
                }
            }
            onProgress(completed.incrementAndGet(), total, key)
        }
        } finally {
            safScanScope?.close()
        }
        currentCoroutineContext().ensureActive()
        val failures = failureByKey.values.toList()
        val lastFailure = failures.firstOrNull {
            it is OneDriveAuthException ||
                it is LocalMirrorPermissionRevokedException ||
                it is LocalMirrorUnavailableException
        } ?: failures.firstOrNull { it !is TransferSourceStoppedException }
            ?: failures.firstNotNullOfOrNull { (it as? TransferSourceStoppedException)?.causeError }
            ?: failures.firstOrNull()
        val report = finalizeTranslationBatchReport(
            request = request,
            resolved = resolved,
            skippedOverLimit = skippedOverLimit,
            skippedUnavailable = skippedUnavailable,
            cancelledKeys = cancelledKeys,
            failedKeys = failedKeys,
            lastFailure = lastFailure,
            stoppedBySourceFailure = stoppedBySourceFailure,
            onEviction = onEviction
        )
        return if (report.succeeded == 0 && lastFailure != null && cancelledKeys.isEmpty() &&
            failedKeys.size == total
        ) {
            val safeFailure = if (lastFailure is OneDriveAuthException ||
                lastFailure is SafeDownloadException ||
                lastFailure is LocalMirrorPermissionRevokedException ||
                lastFailure is LocalMirrorUnavailableException ||
                lastFailure is LocalMirrorAttachmentMissingException ||
                lastFailure is LocalMirrorCopyMismatchException
            ) {
                lastFailure
            } else {
                safeDownloadException(lastFailure, safeDownloadFailureMessage(lastFailure, strings))
            }
            Result.failure(safeFailure)
        } else {
            Result.success(report)
        }
    }

    private class PrefetchRetryFactory(
        private val manager: PdfCacheManager,
        private val localOnly: Boolean,
        private val readerKeys: Set<String>
    ) : TransferRetryResolverFactory {
        override fun create(attachment: AttachmentEntity): (suspend () -> Result<File>)? =
            { manager.createPrefetchRetryResolver(attachment, localOnly, readerKeys) }
    }

    private suspend fun createPrefetchRetryResolver(
        attachment: AttachmentEntity,
        localOnly: Boolean,
        readerKeys: Set<String>
    ): Result<File> {
        val prefetchResolver = fileService as? PrefetchFileResolver
        val budgetedResolver = prefetchResolver as? BudgetedPrefetchFileResolver
        return resolvePrefetchOne(
            attachment = attachment,
            prefetchResolver = prefetchResolver,
            budgetedResolver = budgetedResolver,
            localOnly = localOnly,
            downloadBudget = null,
            readerKeys = readerKeys
        )
    }

    private suspend fun awaitBatchResultOrCut(
        handle: TransferHandle,
        coordinator: PdfTransferCoordinator,
        batchId: String
    ): Result<File>? {
        if (handle.result.isCompleted) return handle.result.await()
        currentCoroutineContext().ensureActive()
        if (coordinator.isBatchCancelled(batchId)) return null
        return coroutineScope {
            val cut = CompletableDeferred<Unit>()
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                coordinator.awaitBatchCancelled(batchId)
                cut.complete(Unit)
            }
            try {
                val raced: Result<File>? = select {
                    handle.result.onAwait { it }
                    cut.onAwait { null }
                }
                if (raced == null && handle.result.isCompleted) handle.result.await() else raced
            } finally {
                watcher.cancel()
            }
        }
    }

    private suspend fun finalizeTranslationBatchReport(
        request: TranslationBatchExecutionRequest,
        resolved: Map<String, Pair<File, AttachmentResolutionSource>>,
        skippedOverLimit: Set<String>,
        skippedUnavailable: Set<String>,
        cancelledKeys: Set<String>,
        failedKeys: Set<String>,
        lastFailure: Throwable?,
        stoppedBySourceFailure: Boolean,
        onEviction: ((Set<String>) -> Unit)? = null
    ): TranslationBatchReport {
        val targets = request.targets
        val protectedReaderKey = request.protectedAttachmentKeyProvider?.invoke()
            ?: request.protectedAttachmentKey
        val eviction = PdfCacheEvictor.evictWithOutcome(
            cacheRootDir = cacheRootDir,
            metadataStore = metadataStore,
            limitBytes = cacheLimitProvider(),
            protectedAttachmentKey = protectedReaderKey,
            activeAttachmentKeys = { activeOperationKeys() }
        )
        invalidateDownloadStates(eviction)
        if (eviction.evictedCount > 0 || eviction.clearedMissingKeys.isNotEmpty()) {
            notifyNoteImageInvalidation()
        }
        onEviction?.invoke(eviction.evictedKeys)
        var retainedCache = 0
        var mirrored = 0
        var evicted = 0
        var failed = 0
        var skippedOverLimitCount = 0
        var skippedUnavailableCount = 0
        var cancelled = 0
        val succeededPaperKeys = LinkedHashSet<String>()
        for (target in targets) {
            val key = target.attachment.key
            val entry = resolved[key]
            val stillThere = entry != null && isReadableLocalFile(entry.first) && key !in eviction.evictedKeys
            when {
                entry != null && stillThere && entry.second == AttachmentResolutionSource.MIRROR -> {
                    mirrored++
                    succeededPaperKeys += target.itemKey
                }
                entry != null && stillThere -> {
                    retainedCache++
                    succeededPaperKeys += target.itemKey
                }
                entry != null -> evicted++
                key in cancelledKeys -> cancelled++
                key in skippedOverLimit -> skippedOverLimitCount++
                key in skippedUnavailable -> skippedUnavailableCount++
                key in failedKeys -> failed++
                else -> failed++
            }
        }
        return TranslationBatchReport(
            selectedPaperCount = request.selectedPaperCount,
            plannedFileCount = targets.size,
            noTranslationPapers = request.noTranslationPapers,
            ambiguousPapers = request.ambiguousPapers,
            alreadyOfflineFiles = request.alreadyOfflineFiles,
            retainedCache = retainedCache,
            mirrored = mirrored,
            evicted = evicted,
            failed = failed,
            skippedOverLimit = skippedOverLimitCount,
            cancelled = cancelled,
            stoppedBySourceFailure = stoppedBySourceFailure,
            skippedUnavailable = skippedUnavailableCount,
            alreadyOfflinePapers = request.alreadyOfflinePapers,
            succeededPapers = succeededPaperKeys.size
        )
    }

    private fun isReadableLocalFile(file: File?): Boolean =
        OneDriveFileManager.isReadableLocalFile(file)

    private fun resolveRealCacheFileUnderKeyDir(rawPath: String, safeKey: String): File? {
        val keyDir = runCatching {
            OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, safeKey)
        }.getOrNull() ?: return null
        val rawFile = File(rawPath)
        if (Files.isSymbolicLink(rawFile.toPath())) return null
        val target = runCatching {
            OneDrivePathEncoder.ensureWithinDirectory(keyDir, rawFile)
        }.getOrNull() ?: return null
        return target.takeIf { it.path == File(keyDir, rawFile.name).path }
    }

    companion object {
        private const val TAG = "PdfCacheManager"
    }
}
