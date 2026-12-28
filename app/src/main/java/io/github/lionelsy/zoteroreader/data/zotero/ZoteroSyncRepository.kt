package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.ZoteroIdentityCommitOutcome
import io.github.lionelsy.zoteroreader.domain.AccountSwitchCleanupReport
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CleanupFailureReason
import io.github.lionelsy.zoteroreader.domain.CleanupStepOutcome
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.perfTrace
import io.github.lionelsy.zoteroreader.util.perfTraceSuspend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import retrofit2.Response
import java.io.IOException
import java.io.Reader
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.random.Random

/**
 * Statistics for a single [ZoteroSyncRepository.syncLibraryWithResult] run.
 *
 * Exposed so UI / diagnostics can describe what actually changed without
 * re-deriving it from `SyncProgress` (which is a coalescing StateFlow and can
 * skip intermediate values).
 */
data class SyncOutcome(
    val isFullSync: Boolean,
    val papersChanged: Int,
    val notesChanged: Int,
    val attachmentsChanged: Int,
    val annotationsChanged: Int,
    val deletedCount: Int,
    /** Keys whose payload batches were persisted during this run. */
    val processedCount: Int,
    /** Total keys the run set out to fetch after `since`. */
    val changedTotal: Int,
    /** Library version this run started from. */
    val fromVersion: Long,
    /** Library version persisted at the end of the run. */
    val toVersion: Long,
    /** Active (non-deleted, non-trashed) top-level items after the run. */
    val totalActiveItems: Int,
    /** Records quarantined this run after repeated parse failures (watermark moved past them). */
    val skippedParseCount: Int = 0,
    /** Records whose parse failed this run and will be retried on the next sync. */
    val pendingParseCount: Int = 0,
    /** Re-fetched records already applied earlier, excluded from change counts. */
    val replayedDuplicateCount: Int = 0,
    /** Requested detail keys this run could not cover; the watermark is held below them. */
    val pendingUncoveredCount: Int = 0
)

/**
 * Retry budget shared by every request in one top-level key chunk, including all nodes of a split
 * tree. Counts retries and measures the wall-clock time since the chunk's first failure so splitting
 * a batch cannot multiply the retry allowance per node. Not thread-safe: a sync issues requests
 * serially.
 */
internal class ChunkRetryBudget(
    val policy: SyncRetryPolicy,
    private val nanoTime: () -> Long
) {
    private var retriesUsed = 0
    private var firstFailureAtNanos = -1L

    val retriesUsedCount: Int get() = retriesUsed

    /** Records the first failure time of the chunk; later calls are no-ops. */
    fun noteFailure() {
        if (firstFailureAtNanos < 0L) firstFailureAtNanos = nanoTime()
    }

    /** True once the wall-clock budget since the first failure has been exceeded. */
    fun budgetExhausted(): Boolean =
        firstFailureAtNanos >= 0L &&
            nanoTime() - firstFailureAtNanos > policy.maxRetryBudgetMs * MS_TO_NS

    fun consumeRetry() {
        retriesUsed += 1
    }

    private companion object {
        const val MS_TO_NS = 1_000_000L
    }
}

/** Result of one logical request run through [ZoteroSyncRepository]. */
private sealed interface RetryOutcome<out T> {
    class Value<T>(val value: T) : RetryOutcome<T>
    class Unread(val response: Response<ResponseBody>) : RetryOutcome<Nothing>
}

private const val UNIDENTIFIED_TOP_CHUNK_KEY_PREFIX = "__unidentified_"

/** State shared by all nodes of one top-level key chunk while it is fetched and split. */
private class TopChunkState(
    val start: Int,
    val end: Int,
    val firstKey: String,
    val firstVersion: Long,
    val lastKey: String,
    val retryBudget: ChunkRetryBudget
) {
    val unidentifiedKey: String get() = "$UNIDENTIFIED_TOP_CHUNK_KEY_PREFIX${firstKey}_${lastKey}"
    var unidentifiedCount: Int = 0
    var sizeLimitDiagRecorded: Boolean = false
    var memoryLimitDiagRecorded: Boolean = false
    var deferredMinVersion: Long? = null
    /** Lowest listed version of a deferred key still above the run's floor, across sub-batches. */
    var deferredAboveFloorMinVersion: Long? = null
}

/** Why a single-key leaf was skipped instead of fetched. */
private enum class SkipKind { OOM, SIZE_LIMIT }

/**
 * Fixed crash-ring tag for a failure that escapes the whole sync run: response-size boundary
 * exceptions get stable tags so code shrinking cannot rename them, and every other failure keeps
 * its class simple name.
 */
internal fun outerSyncDiagnosticTag(e: Throwable): String = when (e) {
    is ResponseTooLargeException -> "ZoteroSync:ResponseTooLargeException"
    is RecordTooLargeException -> "ZoteroSync:RecordTooLargeException"
    is ZoteroLongCooldownException,
    is ZoteroRateLimitedException,
    is ZoteroServerHintTooLongException -> "ZoteroSync:ZoteroSyncException"
    else -> "ZoteroSync:${e.javaClass.simpleName}"
}

/**
 * Strictly read-only Zotero Web API v3 incremental synchronization engine.
 *
 * Key guarantees:
 * - Only HTTP GET requests are issued; API Key is never logged or exposed in error messages.
 * - Saving a Key is two steps: `verifyApiKey` checks `access.user.write` (and group write
 *   permissions) without writing anything; `saveVerifiedApiKey` then persists the Key together
 *   with `readOnlyVerified` in [AppPreferences] so UI can warn about non-read-only keys. A Key
 *   from another account than the configured one is only stored with a consent naming that
 *   account, and the switch clears the previous account's local library first.
 * - Full & incremental syncs always write through [LibraryDao.persistSyncBatch], which routes
 *   through `upsertItemsPreservingLocalState` / `upsertAttachmentsPreservingCache`, strictly
 *   preserving local PDF cache paths, ETags, cached sizes, read status, and `lastReadPage` /
 *   `totalPages` progress.
 * - Derived data ([io.github.lionelsy.zoteroreader.data.db.ItemFtsEntity] rows and the denormalized
 *   `hasPdfAttachment` / `hasBilingualDualPdf` / `hasCachedPdf` columns) is maintained in the same
 *   transaction as each batch. Incremental runs refresh FTS rows for the keys touched by the
 *   batch; a full sync (first sync or explicit "re-fetch everything") skips per-batch FTS work,
 *   marks the index pending in each batch transaction and rebuilds the whole index once at the
 *   end. A cancelled or failed full sync repairs the index before it returns, and the next sync
 *   repairs a pending mark left behind by a killed process before any other work.
 * - A large first sync into an empty local library pre-reads `/items/top`. Records persisted by
 *   that pass are not requested or written again by the version-ordered loop, but still hold
 *   their positions there so checkpoints keep describing the lowest unpersisted version. An
 *   explicit full re-fetch does not pre-read `/items/top`.
 * - The library-version watermark (the next `since`) advances incrementally: after each
 *   persisted batch it moves to just below the lowest version that is still unpersisted, and
 *   never above `min(Last-Modified-Version(/deleted), Last-Modified-Version(/items))`. That
 *   keeps a failed run resumable without ever skipping a change.
 * - An explicit "re-fetch everything" is the exception: it never resumes. Its progress is not a
 *   checkpoint, so a retry starts over from version 0, and its failure message says so. The
 *   repository records next to the persisted error that a full pull left it
 *   ([AppPreferences.lastSyncFailureWasFullRefetch]), so "Retry" still replays the full pull after
 *   a process restart; the record never outlives the error it describes.
 * - Such a pull stays pending until a retry completes it or the user drops it
 *   ([ZoteroSyncService.abandonPendingFullRefetch]). A routine sync that runs meanwhile is still
 *   incremental and advances the watermark as usual, but it neither finishes that pull nor makes
 *   the app forget it: the error and the record stay, and a routine run that fails meanwhile is
 *   reported as the pending pull's failure, because that is what "Retry" then replays.
 */
class ZoteroSyncRepository internal constructor(
    private val libraryDao: LibraryDao,
    private val prefs: AppPreferences,
    okHttpClient: OkHttpClient = OkHttpClient(),
    baseUrl: String = ZoteroApiConstants.DEFAULT_BASE_URL,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onAccountSwitched: (suspend () -> AccountSwitchCleanupReport)? = null,
    private val onInvalidateCachedFiles: (suspend (List<String>) -> Unit)? = null,
    private val onAfterLibraryCleared: (suspend () -> Unit)? = null,
    /**
     * Runs once at the successful end of a sync, after the final state is committed and before
     * COMPLETED is reported. The app uses it to fill in reading progress an imported backup staged
     * for rows the library did not have yet. An exception here is swallowed: the run has already
     * succeeded. Failures, cancellations and a run without a Key never call it.
     */
    private val onSyncCompleted: (suspend () -> Unit)? = null,
    /**
     * Best-effort "papers first" pass for a large first sync into an empty local library. The
     * primary constructor defaults to false so unit tests keep their exact request sequences; the
     * production constructor enables it explicitly. It never runs for an explicit full re-fetch,
     * whose library is already on screen. The pass never advances the watermark; a failed page is
     * simply retried by the normal key batches, and records it persisted at a version are skipped
     * by the key loop without losing their checkpoint position.
     */
    private val topFirstEnabled: Boolean = false,
    private val strings: AppStrings
) : ZoteroSyncService {

    constructor(
        database: AppDatabase,
        prefs: AppPreferences,
        okHttpClient: OkHttpClient = OkHttpClient(),
        baseUrl: String = ZoteroApiConstants.DEFAULT_BASE_URL,
        onAccountSwitched: (suspend () -> AccountSwitchCleanupReport)? = null,
        onInvalidateCachedFiles: (suspend (List<String>) -> Unit)? = null,
        onSyncCompleted: (suspend () -> Unit)? = null,
        strings: AppStrings
    ) : this(
        libraryDao = database.libraryDao(),
        prefs = prefs,
        okHttpClient = okHttpClient,
        baseUrl = baseUrl,
        onAccountSwitched = onAccountSwitched,
        onInvalidateCachedFiles = onInvalidateCachedFiles,
        onAfterLibraryCleared = { database.walCheckpointTruncate() },
        onSyncCompleted = onSyncCompleted,
        topFirstEnabled = true,
        strings = strings
    )

    private val api: ZoteroApi = ZoteroApiClientFactory.create(
        okHttpClient = okHttpClient,
        baseUrl = baseUrl
    )

    private val syncMutex = Mutex()
    private val _syncProgress = MutableStateFlow(SyncProgress())
    override val syncProgress: StateFlow<SyncProgress> = _syncProgress.asStateFlow()

    /**
     * Base progress used as the template for retry overlays so a retry never loses the
     * structured counters (papers/notes/...) or the stage/mode information.
     */
    @Volatile
    private var baseProgress: SyncProgress = SyncProgress()

    /**
     * Retry/backoff policy. `internal` mutable so JVM tests can shrink the waits; production
     * never changes it.
     */
    @Volatile
    internal var retryPolicy: SyncRetryPolicy = SyncRetryPolicy()

    /** Nanotime source, injectable for tests. */
    @Volatile
    internal var nanoTime: () -> Long = System::nanoTime

    /**
     * Response-size ceilings and parser budgets, snapshotted at the start of each fetch so one
     * response can never pull an unbounded body into memory. `internal` mutable so JVM tests can
     * force a boundary path; production never changes it.
     */
    @Volatile
    internal var responseLimits: SyncResponseLimits = SyncResponseLimits()

    /** Page cap for collection pagination; production keeps the full bound. */
    @Volatile
    internal var maxCollectionPages: Int = MAX_COLLECTION_PAGES

    /**
     * Streaming items parser used by `fetchItemsBatch` and `fetchTopItems`. `internal` mutable so
     * tests can inject a parser failure without crafting a giant response body; production keeps
     * the default streaming scanner. The third argument is the cooperative cancellation hook the
     * repository wires to `currentCoroutineContext().ensureActive()`.
     */
    @Volatile
    internal var itemsBatchParser: (Reader, StreamParseLimits, () -> Unit) -> ParsedItemsBatch =
        { r, l, check -> ZoteroJsonParser.parseItemsBatchStreaming(r, l, checkCancelled = check) }

    private val requestGate = Mutex()
    private var lastRequestAtNanos = 0L
    private var pausedUntilNanos = 0L
    private var longServerHintUntilNanos: Long? = null

    /**
     * Step 1 of a Key change. Asks Zotero whose Key this is and what it may read and reports the
     * answer; nothing is stored — not the Key, not the account, not the library — so the caller
     * can ask the user before [saveVerifiedApiKey] drops another account's local data.
     *
     * Serialized with sync like the save: a Key must never be checked against one account while a
     * run for another is writing the library.
     */
    override suspend fun verifyApiKey(apiKey: String): Result<ZoteroKeyInfo> =
        syncMutex.withLock {
            withContext(ioDispatcher) {
                val trimmedKey = apiKey.trim()
                val lastSyncedAt = runCatching { libraryDao.getSyncState()?.lastSyncTimestamp ?: 0L }
                    .getOrDefault(0L)

                if (trimmedKey.isEmpty()) {
                    val message = strings[R.string.data_zotero_sync_key_empty]
                    emitBase(
                        SyncProgress(
                            isRunning = false,
                            stage = SyncStage.ERROR,
                            message = message,
                            lastSyncedAt = lastSyncedAt,
                            errorMessage = message
                        )
                    )
                    return@withContext Result.failure(IllegalArgumentException(message))
                }

                emitBase(
                    SyncProgress(
                        isRunning = true,
                        stage = SyncStage.VALIDATING,
                        message = strings[R.string.data_zotero_sync_key_verifying],
                        lastSyncedAt = lastSyncedAt
                    )
                )

                try {
                    val keyInfo = fetchKeyInfo(trimmedKey)
                    val statusMessage = if (keyInfo.readOnlyVerified) {
                        strings.format(
                            R.string.data_zotero_sync_key_verified_read_only,
                            keyInfo.username
                        )
                    } else {
                        strings[R.string.data_zotero_sync_key_has_write_access]
                    }
                    emitBase(
                        SyncProgress(
                            isRunning = false,
                            stage = SyncStage.IDLE,
                            message = statusMessage,
                            lastSyncedAt = lastSyncedAt,
                            errorMessage = null
                        )
                    )
                    Result.success(keyInfo)
                } catch (e: CancellationException) {
                    _syncProgress.value = _syncProgress.value.copy(isRunning = false)
                    throw e
                } catch (e: Throwable) {
                    val safeMessage = buildSafeSyncErrorMessage(
                        e = e,
                        apiKey = trimmedKey,
                        fallback = strings[R.string.data_zotero_sync_key_verification_failed]
                    )
                    emitBase(
                        SyncProgress(
                            isRunning = false,
                            stage = SyncStage.ERROR,
                            message = safeMessage,
                            lastSyncedAt = lastSyncedAt,
                            errorMessage = safeMessage
                        )
                    )
                    // Strip raw cause so malformed /keys/current responses can never leak
                    // API key fragments via SerializationException chains.
                    Result.failure(ZoteroSyncException(safeMessage, cause = null))
                }
            }
        }

    /**
     * Step 2 of a Key change: stores a report [verifyApiKey] accepted.
     *
     * The account-switch decision is made here again, against the account configured at save
     * time, and it gates the deletion. A Key from another account is stored only with a
     * [confirmedSwitchFromUserId] that names the account configured right now; anything else
     * changes nothing and comes back as [ZoteroKeySaveOutcome.ConfirmationRequired].
     *
     * A save that fails is reported, not thrown: the message says whether the previous account's
     * local data had already been cleared, so the caller never has to guess what a failure left
     * behind — and never stays stuck waiting for an answer that never comes.
     */
    override suspend fun saveVerifiedApiKey(
        verified: ZoteroKeyInfo,
        confirmedSwitchFromUserId: String?
    ): Result<ZoteroKeySaveOutcome> =
        syncMutex.withLock {
            withContext(ioDispatcher) {
                if (!verified.canReadLibrary || verified.key.isBlank() || verified.userId.isBlank()) {
                    return@withContext Result.failure(
                        ZoteroSyncException(strings[R.string.data_zotero_sync_key_not_verified])
                    )
                }
                try {
                    val currentUserId = prefs.zoteroUserId?.trim().orEmpty()
                    if (ZoteroAccountSwitchPolicy.isAccountSwitch(currentUserId, verified.userId) &&
                        confirmedSwitchFromUserId?.trim() != currentUserId
                    ) {
                        Result.success(
                            ZoteroKeySaveOutcome.ConfirmationRequired(
                                currentUserId = currentUserId,
                                currentUsername = prefs.zoteroUsername
                            )
                        )
                    } else {
                        Result.success(
                            ZoteroKeySaveOutcome.Saved(verified, persistKeyInfo(verified))
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Error) {
                    throw e
                } catch (e: Throwable) {
                    // No raw cause: the message is all the caller may show, and it already says
                    // what was and was not changed.
                    Result.failure(
                        e as? ZoteroSyncException
                            ?: ZoteroSyncException(
                                strings[R.string.data_zotero_account_switch_key_save_failed_nothing_changed]
                            )
                    )
                }
            }
        }

    override suspend fun syncLibrary(forceFullSync: Boolean): Result<Unit> =
        syncLibraryWithResult(forceFullSync).map { }

    override suspend fun <T> withSyncLock(block: suspend () -> T): T =
        syncMutex.withLock { block() }

    /**
     * Runs a (possibly incremental) sync and returns structured statistics for this run.
     *
     * Kept `internal` because the UI only needs [syncProgress]; it exists so diagnostics and
     * tests can assert exactly what changed.
     */
    internal suspend fun syncLibraryWithResult(forceFullSync: Boolean): Result<SyncOutcome> =
        syncMutex.withLock {
            withContext(ioDispatcher) {
                performSyncLocked(forceFullSync)
            }
        }

    /**
     * Whether the persisted error ([SyncStateEntity.lastError]) is the error of a "re-fetch
     * everything" that did not complete. Both halves are needed: the record is what says which
     * kind of run left the error, and without an error on record there is nothing left to retry
     * or to drop.
     */
    private fun isFullRefetchPending(lastError: String?): Boolean =
        !lastError.isNullOrBlank() && runCatching { prefs.lastSyncFailureWasFullRefetch }.getOrDefault(false)

    override suspend fun abandonPendingFullRefetch(): Boolean = syncMutex.withLock {
        withContext(ioDispatcher) {
            // The mutex makes this wait for a running sync. A sync that completed meanwhile has
            // said whether a full pull is still pending: a retry that succeeded took the record
            // with the error, and then there is nothing left to drop.
            val latestState = runCatching { libraryDao.getSyncState() }.getOrNull()
                ?.takeIf { isFullRefetchPending(it.lastError) }
                ?: return@withContext false
            val errorCleared = runCatching {
                libraryDao.upsertSyncState(
                    latestState.copy(id = SyncStateEntity.SINGLETON_ID, lastError = null)
                )
            }.isSuccess
            // The record goes only once the error it describes is gone, as everywhere else.
            if (errorCleared) {
                runCatching { prefs.lastSyncFailureWasFullRefetch = false }
            }
            errorCleared
        }
    }

    private suspend fun performSyncLocked(forceFullSync: Boolean): Result<SyncOutcome> {
        val apiKey = prefs.zoteroApiKey?.trim().orEmpty()
        val existingState = runCatching { libraryDao.getSyncState() }.getOrNull()
        // Watermarks only ever move forward: an explicit "re-fetch everything" re-reads all
        // payloads but must not reset `libraryVersion` (a reset would replay /deleted needlessly
        // and could resurrect tombstones).
        val floorLibraryVersion = existingState?.libraryVersion ?: 0L
        val floorCollectionVersion = existingState?.lastCollectionVersion ?: 0L
        val previousLastSyncedAt = existingState?.lastSyncTimestamp ?: 0L
        val isFullSync = forceFullSync || floorLibraryVersion == 0L

        if (apiKey.isEmpty()) {
            repairPendingFtsSafely()
            val message = strings[R.string.data_zotero_sync_key_missing]
            emitBase(
                SyncProgress(
                    isRunning = false,
                    stage = SyncStage.ERROR,
                    message = message,
                    lastSyncedAt = previousLastSyncedAt,
                    errorMessage = message,
                    isFullSync = isFullSync,
                    fromVersion = floorLibraryVersion,
                    toVersion = floorLibraryVersion
                )
            )
            return Result.failure(IllegalStateException(message))
        }

        // A previous run received a Backoff/Retry-After hint above the accepted ceiling. Fail
        // fast until that cooldown elapses instead of hitting the server again immediately.
        val remainingCooldownSeconds = remainingLongServerHintSeconds()
        if (remainingCooldownSeconds > 0L) {
            repairPendingFtsSafely()
            val seconds = remainingCooldownSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val message = strings.format(
                R.string.data_zotero_sync_failed,
                strings.plural(
                    R.plurals.data_zotero_sync_cooldown_remaining,
                    seconds,
                    formatCount(seconds)
                )
            )
            emitBase(
                SyncProgress(
                    isRunning = false,
                    stage = SyncStage.ERROR,
                    message = message,
                    lastSyncedAt = previousLastSyncedAt,
                    errorMessage = message,
                    isFullSync = isFullSync,
                    fromVersion = floorLibraryVersion,
                    toVersion = floorLibraryVersion
                )
            )
            return Result.failure(ZoteroSyncException(message))
        }

        val appliedThroughBaseline = prefs.parseFailureAppliedThroughVersion
        val run = SyncRunState(
            isFullSync = isFullSync,
            fromVersion = floorLibraryVersion,
            lastSyncedAt = previousLastSyncedAt,
            appliedThroughBaseline = appliedThroughBaseline
        )
        var maxItemVersion = 0L
        // Upper bound for every checkpoint: min(LMV(/deleted), LMV(/items)).
        var itemCeiling: Long? = null
        var newCollectionVersion = floorCollectionVersion
        // Persisted across runs: one malformed key must not pin the watermark forever.
        val parseFailureCounts = prefs.parseFailureCounts.toMutableMap()
        // A record that failed to parse in an earlier run and is still pending must count as a
        // real change when this run heals it, even if its version is at or below the baseline.
        val pendingParseKeysAtStart: Set<String> = parseFailureCounts
            .filterValues { it in 1 until PARSE_FAILURE_SKIP_THRESHOLD }
            .keys
            .toSet()
        val quarantinedParseKeys = mutableSetOf<String>()
        // Records persisted by this run's /items/top pre-read, keyed to the version written. The
        // version-ordered loop skips them without dropping their place in `sortedKeys`.
        val persistedTopVersions = LinkedHashMap<String, Long>()
        // Whether this run wrote batches while FTS maintenance was deferred to one rebuild.
        var ftsDeferred = false
        // Whether this run's deferred whole-index rebuild already succeeded at the end of a full
        // sync. A later failure/cancel in the final commit window must not trigger a redundant
        // repair rebuild: the index is already rebuilt and the pending marker is cleared.
        var ftsEndRebuildDone = false
        // Whether a whole-index FTS rebuild already failed in this run. Rebuilds are never retried in
        // the same run: the committed pending marker survives for the next run's leading repair.
        var ftsRebuildFailedThisRun = false
        // Top-level synthetic keys that reached completion in this run. On a successful run the
        // finally block drops synthetic keys left behind by earlier chunk boundaries (a clean-left
        // split can lift the persisted watermark so the next run's `since` filter renames the
        // chunk key); a failed or cancelled run keeps every counter for the next retry.
        val completedTopChunkKeys = mutableSetOf<String>()
        var completedSuccessfully = false

        // Single entry point for the two whole-index rebuilds of a full sync (leading pending-marker
        // repair and end-of-full-sync rebuild). A failure (including cancellation, OOM or other Error)
        // marks the run failed and is rethrown unchanged so the existing catch paths decide the outcome.
        suspend fun rebuildFtsOnce() {
            if (ftsRebuildFailedThisRun) return
            try {
                perfTraceSuspend("sync.rebuild_fts") { libraryDao.rebuildFtsIndex() }
            } catch (t: Throwable) {
                ftsRebuildFailedThisRun = true
                throw t
            }
        }

        try {
            // A process killed in the middle of a full sync can leave the pending marker behind.
            // Repair the index before any network work, so even a sync that then fails (or is
            // attempted offline) leaves the items persisted earlier searchable.
            if (pendingFtsRebuildIsNeeded()) {
                emitRunProgress(run, SyncStage.REBUILDING_INDEX, strings[R.string.data_zotero_sync_rebuilding_index])
                rebuildFtsOnce()
            }
            var userId = prefs.zoteroUserId?.trim().orEmpty()
            if (userId.isEmpty()) {
                emitBase(
                    SyncProgress(
                        isRunning = true,
                        stage = SyncStage.VALIDATING,
                        message = strings[R.string.data_zotero_sync_fetching_account_info],
                        lastSyncedAt = previousLastSyncedAt,
                        isFullSync = isFullSync,
                        fromVersion = floorLibraryVersion
                    )
                )
                // No account is configured at this point, so storing the Key info cannot switch
                // accounts; the switch consent lives in saveVerifiedApiKey.
                val keyInfo = fetchKeyInfo(apiKey)
                persistKeyInfo(keyInfo)
                userId = keyInfo.userId
            }

            // 1. Collections (auto-paginated, limit=100)
            emitRunProgress(run, SyncStage.FETCHING_COLLECTIONS, strings[R.string.data_zotero_sync_fetching_collections])
            val effectiveCollectionSince = if (forceFullSync) 0L else floorCollectionVersion
            val collectionsResult = fetchAllCollections(
                userId = userId,
                apiKey = apiKey,
                since = effectiveCollectionSince,
                run = run
            )
            if (collectionsResult.collections.isNotEmpty()) {
                libraryDao.upsertCollections(collectionsResult.collections)
            }
            val persistedCollectionFloor = maxOf(
                floorCollectionVersion,
                libraryDao.getSyncState()?.lastCollectionVersion ?: 0L
            )
            newCollectionVersion = if (collectionsResult.complete) {
                (
                    collectionsResult.headerVersion
                        ?: maxOf(persistedCollectionFloor, collectionsResult.maxCollectionVersion)
                    ).coerceAtLeast(persistedCollectionFloor)
            } else {
                persistedCollectionFloor
            }

            // 2. /deleted — unconditional and BEFORE any item batch.
            //    Its Last-Modified-Version is an upper bound for every later checkpoint; running
            //    it after the batches could advance the watermark past deletions that have not
            //    been applied yet, leaving permanently orphaned rows.
            emitRunProgress(run, SyncStage.FETCHING_DELETED, strings[R.string.data_zotero_sync_cleaning_deleted_items])
            val deletedResult = fetchDeleted(
                userId = userId,
                apiKey = apiKey,
                // A force-full re-fetch replays /items from version 0, so it must replay the
                // tombstone stream from 0 as well. Otherwise a row that is already marked deleted
                // locally but was deleted after the persisted watermark (or whose tombstone the
                // user expects a full self-heal to reconcile) can never be corrected, because
                // /items never returns deleted records.
                since = if (forceFullSync) 0L else floorLibraryVersion
            )
            itemCeiling = deletedResult.headerVersion
            run.toVersion = itemCeiling ?: floorLibraryVersion
            val deletedData = deletedResult.deleted
            val confirmedDeletedItemKeys: Set<String> = deletedData.items.toSet()
            if (deletedData.collections.isNotEmpty() || deletedData.items.isNotEmpty()) {
                run.deleted = deletedData.collections.size + deletedData.items.size
                val invalidated = applyRemoteDeletions(
                    deletedData = deletedData,
                    newCollectionVersion = newCollectionVersion,
                    maintainFts = !isFullSync
                )
                if (isFullSync && deletedData.items.any { it.isNotBlank() }) {
                    ftsDeferred = true
                }
                if (invalidated.isNotEmpty()) {
                    notifyInvalidatedCachedFiles(invalidated)
                }
                emitRunProgress(
                    run,
                    SyncStage.FETCHING_DELETED,
                    strings.plural(
                        R.plurals.data_zotero_sync_cleaned_deleted_records,
                        run.deleted,
                        formatCount(run.deleted)
                    )
                )
            } else {
                // Nothing to delete, but the collection watermark may still have moved.
                advanceWatermarks(
                    libraryVersion = floorLibraryVersion,
                    collectionVersion = newCollectionVersion
                )
            }

            // 3. Changed keys (format=versions), sorted by version so that "persisted keys" are
            //    always the lowest-version prefix — the only shape that makes a checkpoint safe.
            emitRunProgress(
                run,
                SyncStage.FETCHING_ITEMS,
                if (isFullSync) {
                    strings[R.string.data_zotero_sync_refetching_library]
                } else {
                    strings[R.string.data_zotero_sync_checking_updates]
                }
            )
            val effectiveItemSince = if (forceFullSync) 0L else floorLibraryVersion
            val versionsResult = fetchItemVersions(
                userId = userId,
                apiKey = apiKey,
                since = effectiveItemSince
            )
            itemCeiling = minOfNullable(itemCeiling, versionsResult.headerVersion)
            run.toVersion = itemCeiling ?: floorLibraryVersion

            val sortedKeys = versionsResult.versions.entries.sortedBy { it.value }
            run.totalCount = sortedKeys.size
            fun currentBatchMessage(): String {
                val effectiveTotal = (run.totalCount - run.replayedDuplicates).coerceAtLeast(0)
                val base = when {
                    effectiveTotal <= 0 -> ""
                    isFullSync && forceFullSync -> strings.plural(
                        R.plurals.data_zotero_sync_full_refetch_total,
                        effectiveTotal,
                        formatCount(effectiveTotal)
                    )
                    isFullSync -> strings.plural(
                        R.plurals.data_zotero_sync_first_sync_total,
                        effectiveTotal,
                        formatCount(effectiveTotal)
                    )
                    else -> strings.plural(
                        R.plurals.data_zotero_sync_syncing_changes,
                        effectiveTotal,
                        formatCount(effectiveTotal)
                    )
                }
                return base + pendingParseSuffix(run)
            }

            // Large first sync: load top-level papers before the much larger child-record stream,
            // so the list becomes readable while notes/attachments/annotations are still arriving.
            // Only a first sync into an empty local library pre-reads: an explicit full re-fetch
            // already has the library on screen, and a library with active rows is not fresh.
            // This pass is deliberately best-effort and DOES NOT touch the library watermark: the
            // normal version-ordered key loop below remains the only writer allowed to advance
            // `sync_state.libraryVersion`, and it skips records this pass already persisted at
            // their listed version instead of requesting and writing them a second time.
            val preReadTopItems = isFullSync && !forceFullSync &&
                floorLibraryVersion == 0L && topFirstEnabled &&
                run.totalCount >= TOP_FIRST_MIN_KEYS &&
                libraryDao.countActiveItems() == 0
            if (preReadTopItems) {
                try {
                    fetchTopItems(
                        userId = userId,
                        apiKey = apiKey,
                        run = run,
                        maintainFts = !isFullSync,
                        persistedTopVersions = persistedTopVersions
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Error) {
                    throw e
                } catch (t: Throwable) {
                    if (isTopPrefetchPropagatingFailure(t)) throw t
                    // A server that does not expose /items/top, or a transient failure, must not
                    // fail the sync: the normal key loop is sufficient and still starts below.
                    SafeCrashRecorder.recordNonFatal("zotero_top_first", t)
                }
                if (persistedTopVersions.isNotEmpty()) ftsDeferred = true
            }

            // A malformed record must not be silently skipped past: the checkpoint is held below
            // the lowest failed version so the next sync re-fetches it after the payload heals.
            var parseFailureCap: Long? = null
            // Requested detail keys the response did not cover pin the checkpoint for the run.
            var uncoveredItemCap: Long? = null

            fun applyUnidentifiedCompletion(
                topChunk: TopChunkState,
                suppressFailureCap: Boolean = false
            ) {
                val key = topChunk.unidentifiedKey
                completedTopChunkKeys.add(key)
                val count = topChunk.unidentifiedCount
                if (count == 0) {
                    parseFailureCounts.remove(key)
                    return
                }
                val deferredAboveFloorMin = topChunk.deferredAboveFloorMinVersion
                    ?.takeIf { it > floorLibraryVersion }
                if (topChunk.firstVersion <= floorLibraryVersion && deferredAboveFloorMin == null) {
                    // A full re-fetch replayed a record at or below the floor: the floor may never
                    // move backwards, so surface it as skipped instead of pretending it healed. Any
                    // earlier pending count for this key is closed too: it has just been accounted
                    // for as skipped and must not pin pendingExists or the replay baseline. A chunk
                    // that also defers a key above the floor must not take this shortcut: that key
                    // still needs the pending attempts and cap below.
                    if (quarantinedParseKeys.add(key)) run.skippedParse += count
                    parseFailureCounts.remove(key)
                    return
                }
                val attempts = (parseFailureCounts[key] ?: 0) + 1
                parseFailureCounts[key] = attempts
                if (attempts >= PARSE_FAILURE_SKIP_THRESHOLD) {
                    if (quarantinedParseKeys.add(key)) run.skippedParse += count
                } else {
                    run.pendingParse += count
                    if (!suppressFailureCap) {
                        val cap = when {
                            topChunk.firstVersion > floorLibraryVersion ->
                                (topChunk.firstVersion - 1L).coerceAtLeast(floorLibraryVersion)
                            deferredAboveFloorMin != null ->
                                (deferredAboveFloorMin - 1L).coerceAtLeast(floorLibraryVersion)
                            else -> floorLibraryVersion
                        }
                        parseFailureCap = minOf(parseFailureCap ?: Long.MAX_VALUE, cap)
                    }
                }
            }

            suspend fun commitFetchedRange(
                start: Int,
                end: Int,
                batch: ParsedItemsBatch,
                skippedMaxVersion: Long,
                topChunk: TopChunkState,
                noContentStatus: Boolean = false
            ) {
                val entries = sortedKeys.subList(start, end)
                val completing = end == topChunk.end
                topChunk.unidentifiedCount += batch.unidentifiedParseFailureCount
                if (batch.maxVersion > maxItemVersion) {
                    maxItemVersion = batch.maxVersion
                }
                // A skipped key is already persisted, so its listed version is as safe a floor
                // for the headerless checkpoint ceiling as a fetched record's version.
                if (skippedMaxVersion > maxItemVersion) {
                    maxItemVersion = skippedMaxVersion
                }
                // Coverage classification needs the response summary, the failure list and the
                // persisted versions of candidate keys only; a fully covered batch reads no DAO.
                val requested = entries.map { RequestedKeyVersion(it.key, it.value) }
                val failedKeys = batch.failedParseKeys.distinct()
                val failedKeySet = failedKeys.toSet()
                val responseRecords = ZoteroRangeCoveragePolicy.responseRecordSummary(batch)
                val probeInput = RangeCoverageInput(
                    requested = requested,
                    responseRecords = responseRecords,
                    failedParseKeys = failedKeySet,
                    unidentifiedFailureCount = batch.unidentifiedParseFailureCount,
                    prefetchedVersions = persistedTopVersions,
                    confirmedDeletedKeys = confirmedDeletedItemKeys,
                    persistedVersions = emptyMap(),
                    legacyNoContent = noContentStatus
                )
                val lookupKeys = ZoteroRangeCoveragePolicy.keysNeedingPersistedLookup(probeInput)
                val persistedVersions = loadLocalPersistedVersions(lookupKeys)
                val decision = ZoteroRangeCoveragePolicy.classify(
                    probeInput.copy(persistedVersions = persistedVersions),
                    floorLibraryVersion
                )
                // Deferred keys must be known before completion runs so a floor-crossing chunk
                // cannot take the below-floor early exit while a deferred key above the floor is
                // still pending. The chunk-level record also covers a deferred key from an earlier
                // sub-batch when the completing sub-batch does not list it again.
                if (decision.deferredKeys.isNotEmpty()) {
                    val deferredMin = entries
                        .filter { it.key in decision.deferredKeys }
                        .minOfOrNull { it.value }
                    if (deferredMin != null) {
                        topChunk.deferredMinVersion = minOf(
                            topChunk.deferredMinVersion ?: Long.MAX_VALUE,
                            deferredMin
                        )
                    }
                    val deferredAboveFloorMin = entries
                        .filter { it.key in decision.deferredKeys && it.value > floorLibraryVersion }
                        .minOfOrNull { it.value }
                    if (deferredAboveFloorMin != null) {
                        topChunk.deferredAboveFloorMinVersion = minOf(
                            topChunk.deferredAboveFloorMinVersion ?: Long.MAX_VALUE,
                            deferredAboveFloorMin
                        )
                    }
                }
                // Unidentified completion runs before persistence so its synthetic failure cap can
                // honour a deferred key from an earlier sub-batch of this chunk.
                if (completing) applyUnidentifiedCompletion(topChunk, suppressFailureCap = decision.suppressSyntheticFailureCap && topChunk.deferredMinVersion == null)
                val effectiveBatch = ZoteroRangeCoveragePolicy.filterStaleEntities(
                    batch,
                    decision.staleKeys,
                    decision.duplicateOrMixedKeys
                )
                // Counters describe PERSISTED data only: they move after the batch transaction
                // succeeds. A disk/database failure must not report a batch that was never saved.
                val processedAfterChunk = run.processedCount + entries.size
                val ceiling = itemCeiling ?: maxOf(floorLibraryVersion, maxItemVersion)
                val remainingMinVersion = sortedKeys.getOrNull(end)?.value
                val uncappedCheckpoint = maxOf(
                    floorLibraryVersion,
                    if (remainingMinVersion == null) {
                        ceiling
                    } else {
                        minOf(remainingMinVersion - 1L, ceiling)
                    }
                )
                // Run-level coverage state: uncovered keys pin the watermark, deferred keys only
                // guard this chunk's synthetic failure cap, and the diagnostic is recorded once.
                if (decision.actionableUncoveredKeys.isNotEmpty()) {
                    run.pendingUncovered += decision.actionableUncoveredKeys.size
                    if (!run.uncoveredDiagnosticRecorded) {
                        run.uncoveredDiagnosticRecorded = true
                        recordSyncDiagnostic(
                            "zotero_sync_uncovered_items",
                            "requested items were not covered by the response"
                        )
                    }
                }
                if (decision.uncoveredCap != null) {
                    uncoveredItemCap = minOf(uncoveredItemCap ?: Long.MAX_VALUE, decision.uncoveredCap)
                }
                // Bound the watermark only for records that have NOT yet exhausted their
                // failure budget. A permanently malformed key is quarantined after
                // PARSE_FAILURE_SKIP_THRESHOLD runs and no longer pins the whole library.
                val requestedExpectedByKey = entries.associate { it.key to it.value }
                var unquarantinedFailureMin: Long? = null
                for (failedKey in failedKeys) {
                    // A missing version still belongs to this segment; the key's own listed
                    // version is the floor decision and cap basis, never another key's version.
                    val listedExpected = requestedExpectedByKey[failedKey]
                    val failedVersion = batch.failedParseVersions[failedKey]
                        ?.takeIf { it > 0L }
                        ?: listedExpected
                        ?: entries.first().value
                    val atOrBelowFloor = failedVersion <= floorLibraryVersion &&
                        (listedExpected == null || listedExpected <= floorLibraryVersion)
                    if (atOrBelowFloor) {
                        if (quarantinedParseKeys.add(failedKey)) run.skippedParse += 1
                    } else {
                        val attempts = (parseFailureCounts[failedKey] ?: 0) + 1
                        parseFailureCounts[failedKey] = attempts
                        if (attempts >= PARSE_FAILURE_SKIP_THRESHOLD) {
                            if (quarantinedParseKeys.add(failedKey)) run.skippedParse += 1
                        } else {
                            run.pendingParse += 1
                            // Pin on the lower of the reported and listed versions so a stale
                            // malformed record can neither advance past its listed version nor
                            // weaken the existing cap for a current failure.
                            val pinVersion = minOf(failedVersion, listedExpected ?: failedVersion)
                            unquarantinedFailureMin = unquarantinedFailureMin
                                ?.let { minOf(it, pinVersion) }
                                ?: pinVersion
                        }
                    }
                }
                // A key that parsed successfully this run starts a fresh failure streak; keys that
                // remain uncovered keep their old streak so a later retry still counts attempts.
                for (verdict in decision.verdicts) {
                    val cleared = when (verdict.coverage) {
                        RangeKeyCoverage.RESPONSE_COVERED,
                        RangeKeyCoverage.PREFETCHED_COVERED,
                        RangeKeyCoverage.PERSISTED_COVERED,
                        RangeKeyCoverage.TOMBSTONE_CONFIRMED,
                        RangeKeyCoverage.LEGACY_NO_CONTENT -> true
                        else -> false
                    }
                    if (cleared && verdict.key !in failedKeySet) parseFailureCounts.remove(verdict.key)
                }
                val failureMin = unquarantinedFailureMin
                if (failureMin != null) {
                    val failureCap = (failureMin - 1L)
                        .coerceAtLeast(floorLibraryVersion)
                    parseFailureCap = minOf(parseFailureCap ?: Long.MAX_VALUE, failureCap)
                }
                var checkpoint = parseFailureCap
                    ?.let { cap -> minOf(uncappedCheckpoint, cap) }
                    ?: uncappedCheckpoint
                // An unidentified record in a committed prefix of a split chunk holds this
                // segment's local checkpoint below the chunk's first version until completion
                // accounts for it; the global counters change only at completion. A floor-crossing
                // chunk with a deferred key above the floor uses that deferred key's version
                // instead, because the floor already sits above the chunk's first version.
                val deferredAboveFloorMin = topChunk.deferredAboveFloorMinVersion
                    ?.takeIf { it > floorLibraryVersion }
                if (!completing &&
                    topChunk.unidentifiedCount > 0 &&
                    (topChunk.firstVersion > floorLibraryVersion || deferredAboveFloorMin != null)
                ) {
                    val localCap = if (topChunk.firstVersion > floorLibraryVersion) {
                        (topChunk.firstVersion - 1L).coerceAtLeast(floorLibraryVersion)
                    } else {
                        (deferredAboveFloorMin!! - 1L).coerceAtLeast(floorLibraryVersion)
                    }
                    checkpoint = minOf(checkpoint, localCap)
                }
                checkpoint = ZoteroRangeCoveragePolicy.safeCheckpoint(
                    checkpoint,
                    uncoveredItemCap,
                    floorLibraryVersion
                )

                // A re-fetched record at or below the applied-through baseline and not one of
                // the records still pending repair was already persisted in an earlier run:
                // it is written again (preserving local state) but must not count as a change.
                // The version alone is not proof of persistence: an unidentified record that
                // heals, or a same-version key in a batch a failed/cancelled run never reached,
                // can sit below a baseline another record already advanced. Confirm that this
                // record's row and version are already in the library before treating it as a
                // replay.
                val replayedBaseline = run.appliedThroughBaseline
                val persistedItemVersions = if (replayedBaseline > 0L) {
                    libraryDao.getItemsByKeysChunked(effectiveBatch.items.map { it.key })
                        .associate { it.key to it.version }
                } else {
                    emptyMap()
                }
                val persistedNoteVersions = if (replayedBaseline > 0L) {
                    libraryDao.getNoteVersionsByKeysChunked(effectiveBatch.notes.map { it.key })
                        .associate { it.key to it.version }
                } else {
                    emptyMap()
                }
                val persistedAttachmentVersions = if (replayedBaseline > 0L) {
                    libraryDao.getAttachmentsByKeysChunked(effectiveBatch.attachments.map { it.key })
                        .associate { it.key to it.version }
                } else {
                    emptyMap()
                }
                val persistedAnnotationVersions = if (replayedBaseline > 0L) {
                    libraryDao.getAnnotationVersionsByKeysChunked(effectiveBatch.annotations.map { it.key })
                        .associate { it.key to it.version }
                } else {
                    emptyMap()
                }
                fun isReplayedDuplicate(
                    key: String,
                    version: Long,
                    persistedVersion: Long?
                ): Boolean =
                    replayedBaseline > 0L &&
                        version > 0L &&
                        version <= replayedBaseline &&
                        key !in pendingParseKeysAtStart &&
                        persistedVersion != null &&
                        persistedVersion >= version
                val replayedItems = effectiveBatch.items.count {
                    isReplayedDuplicate(it.key, it.version, persistedItemVersions[it.key])
                }
                val replayedNotes = effectiveBatch.notes.count {
                    isReplayedDuplicate(it.key, it.version, persistedNoteVersions[it.key])
                }
                val replayedAttachments = effectiveBatch.attachments.count {
                    isReplayedDuplicate(it.key, it.version, persistedAttachmentVersions[it.key])
                }
                val replayedAnnotations = effectiveBatch.annotations.count {
                    isReplayedDuplicate(it.key, it.version, persistedAnnotationVersions[it.key])
                }
                // A record the /items/top pre-read already persisted and counted in this run is
                // written again only when its version advanced; it must not be counted twice.
                val newItems = effectiveBatch.items.filterNot {
                    it.key in persistedTopVersions ||
                        isReplayedDuplicate(it.key, it.version, persistedItemVersions[it.key])
                }
                val newNotes = effectiveBatch.notes.filterNot {
                    it.key in persistedTopVersions ||
                        isReplayedDuplicate(it.key, it.version, persistedNoteVersions[it.key])
                }
                val newAttachments = effectiveBatch.attachments.filterNot {
                    it.key in persistedTopVersions ||
                        isReplayedDuplicate(it.key, it.version, persistedAttachmentVersions[it.key])
                }
                val newAnnotations = effectiveBatch.annotations.filterNot {
                    it.key in persistedTopVersions ||
                        isReplayedDuplicate(it.key, it.version, persistedAnnotationVersions[it.key])
                }
                val replayedCount =
                    replayedItems + replayedNotes + replayedAttachments + replayedAnnotations

                // Batch payload + derived data commit in ONE transaction, so the checkpoint
                // written right after can never run ahead of the data it vouches for. Incremental
                // runs also refresh the touched FTS rows there; a full sync skips that and records
                // the pending rebuild in the same transaction, to rebuild once after the loop.
                val hasBatchPayload = effectiveBatch.items.isNotEmpty() ||
                    effectiveBatch.itemKeysForRelations.isNotEmpty() ||
                    effectiveBatch.collectionRefs.isNotEmpty() ||
                    effectiveBatch.tags.isNotEmpty() ||
                    effectiveBatch.attachments.isNotEmpty() ||
                    effectiveBatch.notes.isNotEmpty() ||
                    effectiveBatch.annotations.isNotEmpty()
                val invalidatedPaths = if (hasBatchPayload) {
                    perfTraceSuspend("sync.persist_batch") {
                        libraryDao.persistSyncBatchAndMaintainDerivedState(
                            items = effectiveBatch.items,
                            itemKeysForRelations = effectiveBatch.itemKeysForRelations,
                            collectionRefs = effectiveBatch.collectionRefs,
                            tags = effectiveBatch.tags,
                            attachments = effectiveBatch.attachments,
                            notes = effectiveBatch.notes,
                            annotations = effectiveBatch.annotations,
                            maintainFts = !isFullSync
                        )
                    }
                } else {
                    emptyList()
                }
                if (hasBatchPayload && isFullSync) {
                    ftsDeferred = true
                }
                if (invalidatedPaths.isNotEmpty()) {
                    notifyInvalidatedCachedFiles(invalidatedPaths)
                }
                // advanceWatermarks keeps the maximum checkpoint any committed segment reached;
                // this segment's own checkpoint goes into the run's reported toVersion only.
                advanceWatermarks(
                    libraryVersion = checkpoint,
                    collectionVersion = newCollectionVersion
                )
                run.toVersion = checkpoint
                // Only now is the segment durably persisted, so it is safe to report it.
                val batchAppliedVersion = listOf(
                    effectiveBatch.items.maxOfOrNull { it.version } ?: 0L,
                    effectiveBatch.notes.maxOfOrNull { it.version } ?: 0L,
                    effectiveBatch.attachments.maxOfOrNull { it.version } ?: 0L,
                    effectiveBatch.annotations.maxOfOrNull { it.version } ?: 0L
                ).maxOrNull() ?: 0L
                if (batchAppliedVersion > run.maxAppliedVersion) {
                    run.maxAppliedVersion = batchAppliedVersion
                }
                run.papers += newItems.size
                run.notes += newNotes.size
                run.attachments += newAttachments.size
                run.annotations += newAnnotations.size
                run.replayedDuplicates += replayedCount
                run.processedCount = processedAfterChunk
                emitRunProgress(run, SyncStage.FETCHING_ITEMS, currentBatchMessage())
            }

            suspend fun commitSkippedSingleInRange(
                start: Int,
                end: Int,
                failedKey: String,
                listedVersion: Long,
                skippedMaxVersion: Long,
                kind: SkipKind,
                topChunk: TopChunkState
            ) {
                // Re-check cancellation before any state change: a cancel that raced the limit or
                // memory failure must propagate as cancellation with no skip and no watermark move.
                currentCoroutineContext().ensureActive()
                val entries = sortedKeys.subList(start, end)
                val completing = end == topChunk.end
                if (completing) applyUnidentifiedCompletion(topChunk)
                recordSkipDiagnostic(kind)
                if (skippedMaxVersion > maxItemVersion) maxItemVersion = skippedMaxVersion
                if (listedVersion > maxItemVersion) maxItemVersion = listedVersion
                val processedAfter = run.processedCount + entries.size
                val ceiling = itemCeiling ?: maxOf(floorLibraryVersion, maxItemVersion)
                val remaining = sortedKeys.getOrNull(end)?.value
                val uncapped = maxOf(
                    floorLibraryVersion,
                    if (remaining == null) ceiling else minOf(remaining - 1L, ceiling)
                )
                var checkpoint = parseFailureCap?.let { minOf(uncapped, it) } ?: uncapped
                val deferredAboveFloorMin = topChunk.deferredAboveFloorMinVersion
                    ?.takeIf { it > floorLibraryVersion }
                if (!completing &&
                    topChunk.unidentifiedCount > 0 &&
                    (topChunk.firstVersion > floorLibraryVersion || deferredAboveFloorMin != null)
                ) {
                    val localCap = if (topChunk.firstVersion > floorLibraryVersion) {
                        (topChunk.firstVersion - 1L).coerceAtLeast(floorLibraryVersion)
                    } else {
                        (deferredAboveFloorMin!! - 1L).coerceAtLeast(floorLibraryVersion)
                    }
                    checkpoint = minOf(checkpoint, localCap)
                }
                checkpoint = ZoteroRangeCoveragePolicy.safeCheckpoint(
                    checkpoint,
                    uncoveredItemCap,
                    floorLibraryVersion
                )
                if (quarantinedParseKeys.add(failedKey)) run.skippedParse += 1
                parseFailureCounts.remove(failedKey)
                for (entry in entries) if (entry.key != failedKey) parseFailureCounts.remove(entry.key)
                // A skipped leaf has no payload to persist or index; only the watermark advances,
                // past the listed version so a headerless run can still make progress.
                advanceWatermarks(
                    libraryVersion = checkpoint,
                    collectionVersion = newCollectionVersion
                )
                run.toVersion = checkpoint
                run.processedCount = processedAfter
                emitRunProgress(run, SyncStage.FETCHING_ITEMS, currentBatchMessage())
            }

            suspend fun synchronizeRange(
                start: Int,
                end: Int,
                topChunk: TopChunkState,
                emitBefore: Boolean
            ) {
                val entries = sortedKeys.subList(start, end)
                if (emitBefore) {
                    emitRunProgress(run, SyncStage.FETCHING_ITEMS, currentBatchMessage())
                }
                // Records the /items/top pre-read already persisted at this or a newer version
                // need neither a request nor a write. They stay in the range so `processedCount`
                // and `remainingMinVersion` still count them and keep the checkpoint just below
                // the lowest version that has not been persisted.
                var skippedMaxVersion = 0L
                val keysToFetch = ArrayList<String>(entries.size)
                for (entry in entries) {
                    val persistedVersion = persistedTopVersions[entry.key]
                    if (persistedVersion != null && persistedVersion >= entry.value) {
                        if (entry.value > skippedMaxVersion) skippedMaxVersion = entry.value
                    } else {
                        keysToFetch.add(entry.key)
                    }
                }
                if (keysToFetch.isEmpty()) {
                    commitFetchedRange(start, end, ParsedItemsBatch(), skippedMaxVersion, topChunk)
                    return
                }
                var failure: Throwable? = null
                var fetched: FetchedItemsBatch? = null
                try {
                    fetched = fetchItemsBatch(userId, apiKey, keysToFetch, topChunk.retryBudget)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ResponseTooLargeException) {
                    failure = e
                } catch (e: RecordTooLargeException) {
                    failure = e
                } catch (e: OutOfMemoryError) {
                    failure = e
                }
                val batch = fetched
                if (batch != null) {
                    commitFetchedRange(start, end, batch.batch, skippedMaxVersion, topChunk, noContentStatus = batch.noContentStatus)
                    return
                }
                // Check cancellation before any split or skip: cancellation wins over a
                // simultaneous size or memory failure and leaves no trace behind.
                val kind: SkipKind = when (failure) {
                    is OutOfMemoryError -> SkipKind.OOM
                    else -> SkipKind.SIZE_LIMIT
                }
                failure = null
                currentCoroutineContext().ensureActive()
                // The first failure of this top-level chunk starts its wall-clock retry budget,
                // including a fetch-phase limit or memory failure that triggers the split below.
                topChunk.retryBudget.noteFailure()
                if (keysToFetch.size > 1) {
                    recordBatchSplitDiagnosticOnce(topChunk, kind)
                    val mid = start + (end - start) / 2
                    synchronizeRange(start, mid, topChunk, emitBefore = false)
                    synchronizeRange(mid, end, topChunk, emitBefore = false)
                    return
                }
                val key = keysToFetch.single()
                val listedVersion = entries.first { it.key == key }.value
                commitSkippedSingleInRange(
                    start = start,
                    end = end,
                    failedKey = key,
                    listedVersion = listedVersion,
                    skippedMaxVersion = skippedMaxVersion,
                    kind = kind,
                    topChunk = topChunk
                )
            }

            // Index-based loop over the version-sorted keys: one top-level chunk of at most
            // ITEM_KEY_BATCH_SIZE keys shares a single retry budget; the chunk splits in half on a
            // response size or memory failure until each leaf either succeeds or is skipped.
            var chunkStart = 0
            while (chunkStart < sortedKeys.size) {
                val chunkEnd = minOf(
                    chunkStart + ZoteroApiConstants.ITEM_KEY_BATCH_SIZE,
                    sortedKeys.size
                )
                val topChunk = TopChunkState(
                    start = chunkStart,
                    end = chunkEnd,
                    firstKey = sortedKeys[chunkStart].key,
                    firstVersion = sortedKeys[chunkStart].value,
                    lastKey = sortedKeys[chunkEnd - 1].key,
                    retryBudget = ChunkRetryBudget(retryPolicy, nanoTime)
                )
                synchronizeRange(chunkStart, chunkEnd, topChunk, emitBefore = true)
                chunkStart = chunkEnd
            }

            // 4. A full sync (first sync or explicit "re-fetch everything") skipped per-batch FTS
            //    work and owes one whole-index rebuild here. Only an explicit re-fetch also pays
            //    for refreshing every attachment flag.
            if (isFullSync) {
                emitRunProgress(run, SyncStage.REBUILDING_INDEX, strings[R.string.data_zotero_sync_rebuilding_index])
                if (forceFullSync) {
                    libraryDao.refreshAllItemAttachmentFlags()
                }
                rebuildFtsOnce()
                ftsDeferred = false
                ftsEndRebuildDone = !ftsRebuildFailedThisRun
            }

            // 5. Final commit: only a completed run updates "last successful sync".
            val now = clock()
            val uncappedFinalLibraryVersion = maxOf(
                floorLibraryVersion,
                itemCeiling ?: maxOf(floorLibraryVersion, maxItemVersion)
            )
            // If a record failed to parse or a requested key was not covered, never let the run's
            // final "successful" watermark jump over it: the held checkpoint is what makes the
            // next sync retry.
            val finalCombinedCap = minOfNullable(parseFailureCap, uncoveredItemCap)
            val finalLibraryVersion = ZoteroRangeCoveragePolicy.safeCheckpoint(
                uncappedFinalLibraryVersion,
                finalCombinedCap,
                floorLibraryVersion
            )
            // A split chunk may already have durably committed a clean left segment whose
            // checkpoint is above a later parse-failure or coverage cap (for example an
            // unidentified record in the right half). The final state write is a monotonic merge
            // like [advanceWatermarks]: it may not move the persisted watermark backwards, while
            // the run's reported toVersion still names the conservative cap that forces a refetch.
            val persistedBeforeFinalCommit = libraryDao.getSyncState()
            val finalPersistedLibraryVersion = maxOf(
                persistedBeforeFinalCommit?.libraryVersion ?: 0L,
                finalLibraryVersion
            )
            val finalPersistedCollectionVersion = maxOf(
                persistedBeforeFinalCommit?.lastCollectionVersion ?: 0L,
                newCollectionVersion
            )
            val totalActiveItems = libraryDao.countActiveItems()
            // A routine run does not finish a pending full pull (the user has to drop it, see
            // [ZoteroSyncService.abandonPendingFullRefetch]), so it leaves that pull's error on
            // record. Only the sentence is replaced: the reason and counts in the old one belong
            // to the run that failed, and this run has just succeeded. The error this run started
            // with is still the one on record: nothing else writes it while the mutex is held.
            val fullRefetchPending = !forceFullSync && isFullRefetchPending(existingState?.lastError)
            libraryDao.upsertSyncState(
                SyncStateEntity(
                    id = SyncStateEntity.SINGLETON_ID,
                    libraryVersion = finalPersistedLibraryVersion,
                    lastSyncTimestamp = now,
                    lastCollectionVersion = finalPersistedCollectionVersion,
                    lastError = if (fullRefetchPending) {
                        strings[R.string.data_zotero_sync_full_refetch_unfinished]
                    } else {
                        null
                    },
                    totalItemsSynced = totalActiveItems
                )
            )
            // With the error gone, so is the record of which kind of run left it; a pending pull
            // keeps both. The run is already committed, so this write must never be what fails it.
            runCatching { prefs.lastSyncFailureWasFullRefetch = fullRefetchPending }
            // The run is committed: whatever the callback does, the result below is a success. A
            // failure here is swallowed on purpose, like the state write above.
            runCatching { onSyncCompleted?.invoke() }
            val completedMessage = completionMessage(run, forceFullSync)
            emitBase(
                SyncProgress(
                    isRunning = false,
                    stage = SyncStage.COMPLETED,
                    message = completedMessage,
                    currentCount = run.processedCount,
                    totalCount = run.totalCount,
                    lastSyncedAt = now,
                    errorMessage = null,
                    isFullSync = run.isFullSync,
                    papersChanged = run.papers,
                    notesChanged = run.notes,
                    attachmentsChanged = run.attachments,
                    annotationsChanged = run.annotations,
                    deletedCount = run.deleted,
                    skippedParseCount = run.skippedParse,
                    pendingParseCount = run.pendingParse,
                    replayedDuplicateCount = run.replayedDuplicates,
                    retryAttempt = 0,
                    retryDelaySeconds = 0,
                    fromVersion = run.fromVersion,
                    toVersion = finalLibraryVersion,
                    pendingUncoveredCount = run.pendingUncovered
                )
            )
            // The run is committed from here on; only now is it safe to prune stale synthetic keys.
            completedSuccessfully = true
            return Result.success(
                SyncOutcome(
                    isFullSync = run.isFullSync,
                    papersChanged = run.papers,
                    notesChanged = run.notes,
                    attachmentsChanged = run.attachments,
                    annotationsChanged = run.annotations,
                    deletedCount = run.deleted,
                    skippedParseCount = run.skippedParse,
                    pendingParseCount = run.pendingParse,
                    replayedDuplicateCount = run.replayedDuplicates,
                    processedCount = run.processedCount,
                    changedTotal = run.totalCount,
                    fromVersion = run.fromVersion,
                    toVersion = finalLibraryVersion,
                    totalActiveItems = totalActiveItems,
                    pendingUncoveredCount = run.pendingUncovered
                )
            )
        } catch (e: CancellationException) {
            // A full sync deferred FTS to its end; a cancelled run that ended before that rebuild
            // repairs the index before returning, outside the cancellation. Once the end rebuild
            // has already succeeded (ftsEndRebuildDone), a failure/cancel in the final commit
            // window must not run a second rebuild: the index is current and the marker is clear.
            // At most one whole-index rebuild runs per run: if an earlier rebuild already failed,
            // the committed marker is left for the next run instead of being retried here. A
            // cancelled repair is never diagnosed; the original cancellation and the cleanup below
            // stay the observable outcome.
            repairDeferredFtsAfterInterruptedFullSync(
                deferred = ftsDeferred || (!ftsEndRebuildDone && persistedTopVersions.isNotEmpty()),
                rebuildAlreadyFailed = ftsRebuildFailedThisRun,
                fromCancelPath = true
            )
            // Batches already persisted keep their checkpoint; never leave the UI "running" or
            // stuck on a retry/cooldown wait this cancelled run will never continue. Keep the
            // stage as it was: a cancel is not a failure and not a completion.
            emitBase(
                _syncProgress.value.copy(
                    isRunning = false,
                    errorMessage = null,
                    message = "",
                    retryAttempt = 0,
                    retryDelaySeconds = 0,
                    cooldownSeconds = 0
                )
            )
            throw e
        } catch (e: Throwable) {
            // Same obligation as the cancel path: batches committed without FTS maintenance must
            // stay searchable even when the run failed halfway through; once the deferred end
            // rebuild already succeeded there is nothing left to repair. At most one whole-index
            // rebuild per run: if an earlier rebuild already failed this run, leave the committed
            // marker for the next run instead of retrying here. The repair never masks `e`: a
            // non-cancellation repair failure is recorded as a fixed diagnostic and swallowed.
            // If the repair itself is cancelled on this live path, run the same cancel cleanup as
            // the cancel path before rethrowing (no diagnostic, no lastError / ERROR stage write);
            // the finally below still runs.
            try {
                repairDeferredFtsAfterInterruptedFullSync(
                    deferred = ftsDeferred || (!ftsEndRebuildDone && persistedTopVersions.isNotEmpty()),
                    rebuildAlreadyFailed = ftsRebuildFailedThisRun,
                    fromCancelPath = false
                )
            } catch (ce: CancellationException) {
                emitBase(
                    _syncProgress.value.copy(
                        isRunning = false,
                        errorMessage = null,
                        message = "",
                        retryAttempt = 0,
                        retryDelaySeconds = 0,
                        cooldownSeconds = 0
                    )
                )
                throw ce
            }
            // Keep consecutive-failure counters even for an aborted run, otherwise a malformed
            // record could never reach the quarantine threshold when the sync fails elsewhere.
            val safeMessage = buildSafeSyncErrorMessage(
                e = e,
                apiKey = apiKey,
                // The caller prefixes this with "同步失败："; keep the fallback free of the same
                // prefix so users never read "同步失败：Zotero 同步失败".
                fallback = strings[R.string.data_zotero_sync_retry_later]
            )
            // Re-read the row: `existingState` was captured before the run and would roll the
            // checkpoint watermark back if used here.
            val latestState = runCatching { libraryDao.getSyncState() }.getOrNull()
                ?: existingState
                ?: SyncStateEntity()
            // A full pull this run, or one left pending by an earlier run: either way the failure
            // on record is that pull's and "Retry" replays it, so the sentence has to say so.
            val fullRefetchPending = forceFullSync || isFullRefetchPending(latestState.lastError)
            val userFacing = failureMessage(run, forceFullSync, fullRefetchPending, safeMessage)
            // A failed full pull is persisted as the sentence the run reports: that a retry starts
            // over is the one part of it a restart must not lose. Every other failure keeps
            // persisting the bare reason.
            val errorPersisted = runCatching {
                libraryDao.upsertSyncState(
                    latestState.copy(
                        id = SyncStateEntity.SINGLETON_ID,
                        lastError = if (fullRefetchPending) userFacing else safeMessage
                    )
                )
            }.isSuccess
            // Which kind of run left this error travels with it, not in memory: after a process
            // restart nothing else says whether "Retry" has to replay a full pull. The record is
            // written only once the error itself is on record, so the two never describe
            // different runs. Losing the write costs a retry its full pull, never the run its
            // result.
            if (errorPersisted) {
                runCatching { prefs.lastSyncFailureWasFullRefetch = fullRefetchPending }
            }
            emitBase(
                SyncProgress(
                    isRunning = false,
                    stage = SyncStage.ERROR,
                    message = userFacing,
                    currentCount = run.processedCount,
                    totalCount = run.totalCount,
                    lastSyncedAt = previousLastSyncedAt,
                    errorMessage = userFacing,
                    isFullSync = run.isFullSync,
                    papersChanged = run.papers,
                    notesChanged = run.notes,
                    attachmentsChanged = run.attachments,
                    annotationsChanged = run.annotations,
                    deletedCount = run.deleted,
                    skippedParseCount = run.skippedParse,
                    pendingParseCount = run.pendingParse,
                    replayedDuplicateCount = run.replayedDuplicates,
                    retryAttempt = 0,
                    retryDelaySeconds = 0,
                    fromVersion = run.fromVersion,
                    toVersion = latestState.libraryVersion,
                    pendingUncoveredCount = run.pendingUncovered
                )
            )
            // Boundary exceptions get fixed tags so code shrinking cannot change the crash ring's
            // vocabulary; every other failure keeps its class simple name. Only the in-memory
            // ring sees the tag, and the user-facing text is sanitized.
            SafeCrashRecorder.recordNonFatal(
                outerSyncDiagnosticTag(e),
                ZoteroSyncException(safeMessage)
            )
            return Result.failure(ZoteroSyncException(userFacing, cause = null))
        } finally {
            // A completed run closes every synthetic top-chunk key that was not completed in this
            // run. A clean left half can advance the persisted watermark so the next run's `since`
            // filter renames the chunk key; without pruning, the old key would keep pendingExists
            // true and pin parseFailureAppliedThroughVersion, making a later full re-fetch count
            // already persisted records as replayed duplicates. Failed or cancelled runs keep all
            // counters so the next attempt still sees them.
            if (completedSuccessfully) {
                val staleUnidentifiedKeys = parseFailureCounts.keys.filter { key ->
                    key.startsWith(UNIDENTIFIED_TOP_CHUNK_KEY_PREFIX) && key !in completedTopChunkKeys
                }
                for (key in staleUnidentifiedKeys) parseFailureCounts.remove(key)
            }
            // Persist from one place for every outcome, including cancellation: a cancelled run
            // keeps its committed batches, so it must keep their consecutive parse-failure
            // counters too (and drop the ones it parsed fine), or a malformed record could never
            // reach the quarantine threshold when the sync is cancelled. The setter is a plain
            // store write, so it still runs after cancellation and before the mutex is released.
            prefs.parseFailureCounts = parseFailureCounts
            // While any parse failure is still pending, keep the highest version this run
            // confirmed applied so a retry can dedupe replayed records across process restarts.
            // Once nothing is pending, a completed run clears the baseline.
            val pendingExists = parseFailureCounts.values.any {
                it in 1 until PARSE_FAILURE_SKIP_THRESHOLD
            }
            prefs.parseFailureAppliedThroughVersion =
                if (pendingExists) run.maxAppliedVersion else 0L
        }
    }

    private suspend fun pendingFtsRebuildIsNeeded(): Boolean =
        try {
            libraryDao.isFtsRebuildPending()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("zotero_fts_pending", t)
            false
        }

    /**
     * Repairs a pending FTS rebuild before an early return that will issue no network request.
     * Kept best-effort so an empty key or long cooldown still reports its normal error; a
     * cancellation always propagates and a marker that cannot be repaired stays for the next run.
     */
    private suspend fun repairPendingFtsSafely() {
        try {
            if (!pendingFtsRebuildIsNeeded()) return
            perfTraceSuspend("sync.rebuild_fts") { libraryDao.rebuildFtsIndex() }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("zotero_fts_pending_repair", t)
        }
    }

    /**
     * Repairs `item_fts` after a full sync that deferred FTS maintenance ended before its
     * whole-index rebuild. Runs under [NonCancellable] so a cancelled run finishes the repair
     * before releasing the sync mutex. The committed pending marker is checked as well as
     * [deferred] so a cancellation right after a batch transaction commits still repairs the
     * index.
     *
     * At most one whole-index rebuild runs per sync run: when [rebuildAlreadyFailed] is true an
     * earlier rebuild already failed this run, so the marker is left for the next sync's leading
     * repair. [fromCancelPath] is passed explicitly by the caller (true from the cancellation
     * catch, false from the failure catch) so cancellation is never inferred from coroutine state:
     * on the cancel path a cancelled marker read or rebuild returns without recording anything,
     * leaving the original cancellation and its cleanup to run; on the live path a cancellation is
     * rethrown and the caller performs the cancel cleanup before rethrowing it. A non-cancellation
     * repair failure (including `OutOfMemoryError`) is recorded as a fixed diagnostic and swallowed
     * because each deferred batch already committed the pending marker, so the next sync retries
     * [LibraryDao.rebuildFtsIndex]; the original failure is never masked.
     */
    private suspend fun repairDeferredFtsAfterInterruptedFullSync(
        deferred: Boolean,
        rebuildAlreadyFailed: Boolean = false,
        fromCancelPath: Boolean
    ) {
        if (rebuildAlreadyFailed) return

        withContext(NonCancellable) {
            val markerPending = try {
                libraryDao.isFtsRebuildPending()
            } catch (e: CancellationException) {
                if (fromCancelPath) return@withContext
                throw e
            } catch (t: Throwable) {
                deferred
            }
            if (!deferred && !markerPending) return@withContext

            try {
                libraryDao.rebuildFtsIndex()
            } catch (e: CancellationException) {
                if (fromCancelPath) return@withContext
                throw e
            } catch (t: Throwable) {
                // Fixed diagnostic only: the raw throwable/message never reaches the crash ring.
                // Swallowed so the original failure (live path) or original cancellation (cancel
                // path) stays observable; OOM from the recorder itself is swallowed by the helper,
                // while cancellation or other Error from the recorder propagates.
                FtsRepairDiagnostics.recordFtsRepairFailure { tag, fixed ->
                    SafeCrashRecorder.recordNonFatal(tag, fixed)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Sync diagnostics and cache invalidation
    // -------------------------------------------------------------------------

    /**
     * Records a fixed diagnostic in the in-memory crash ring. Callers pass only fixed tag and
     * message text, never a key, payload or raw exception. A recorder write that runs out of memory
     * is ignored; cancellation and other errors propagate unchanged.
     */
    private fun recordSyncDiagnostic(tag: String, message: String) {
        try {
            SafeCrashRecorder.recordNonFatal(tag, IllegalStateException(message))
        } catch (_: OutOfMemoryError) {
            // Best-effort diagnostics must never change the sync outcome.
        }
    }

    /** Records at most one split diagnostic per top-level chunk and failure reason. */
    private fun recordBatchSplitDiagnosticOnce(topChunk: TopChunkState, kind: SkipKind) {
        if (kind == SkipKind.OOM) {
            if (!topChunk.memoryLimitDiagRecorded) {
                topChunk.memoryLimitDiagRecorded = true
                recordSyncDiagnostic("zotero_sync_batch_split", "item batch split: memory limit")
            }
        } else {
            if (!topChunk.sizeLimitDiagRecorded) {
                topChunk.sizeLimitDiagRecorded = true
                recordSyncDiagnostic(
                    "zotero_sync_batch_split",
                    "item batch split: response size limit"
                )
            }
        }
    }

    /** Records one fixed diagnostic for a skipped single-key leaf. */
    private fun recordSkipDiagnostic(kind: SkipKind) {
        when (kind) {
            SkipKind.OOM -> recordSyncDiagnostic(
                "zotero_item_skipped_oom",
                "item skipped: memory limit"
            )
            SkipKind.SIZE_LIMIT -> recordSyncDiagnostic(
                "zotero_item_skipped_oversized",
                "item skipped: response size limit"
            )
        }
    }

    /**
     * Best-effort cache invalidation callback invoked after committed rows are written.
     *
     * A cancellation is rethrown so a cancelled run stays cancelled and its cleanup path decides
     * the outcome. Ordinary `Exception`s from the hook are swallowed because a failing cache
     * notification must not fail a committed sync; `OutOfMemoryError` and other `Error`s
     * propagate naturally.
     */
    private suspend fun notifyInvalidatedCachedFiles(paths: List<String>) {
        try {
            onInvalidateCachedFiles?.invoke(paths)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            // Best-effort cache invalidation: ordinary failure must not fail the sync.
        }
    }

    // -------------------------------------------------------------------------
    // Progress emission
    // -------------------------------------------------------------------------

    private class SyncRunState(
        val isFullSync: Boolean,
        val fromVersion: Long,
        val lastSyncedAt: Long,
        val appliedThroughBaseline: Long
    ) {
        var totalCount = 0
        var processedCount = 0
        var papers = 0
        var notes = 0
        var attachments = 0
        var annotations = 0
        var deleted = 0
        var skippedParse = 0
        var pendingParse = 0
        var pendingUncovered = 0
        var uncoveredDiagnosticRecorded = false
        var replayedDuplicates = 0
        var maxAppliedVersion = appliedThroughBaseline
        var toVersion = 0L
    }

    private fun emitBase(progress: SyncProgress) {
        baseProgress = progress
        _syncProgress.value = progress
    }

    private fun emitRunProgress(run: SyncRunState, stage: SyncStage, message: String) {
        emitProgress(run, stage, message, run.processedCount, run.totalCount)
    }

    /**
     * Emits structured progress. Callers pass explicit counts only when the stage counts
     * something other than item keys (e.g. collection pages); everywhere else the item-key
     * counters are used. `message` never embeds the counts — the banner appends them once.
     */
    private fun emitProgress(
        run: SyncRunState,
        stage: SyncStage,
        message: String,
        currentCount: Int,
        totalCount: Int
    ) {
        emitBase(
            SyncProgress(
                isRunning = true,
                stage = stage,
                message = message,
                currentCount = currentCount,
                totalCount = totalCount,
                lastSyncedAt = run.lastSyncedAt,
                errorMessage = null,
                isFullSync = run.isFullSync,
                papersChanged = run.papers,
                notesChanged = run.notes,
                attachmentsChanged = run.attachments,
                annotationsChanged = run.annotations,
                deletedCount = run.deleted,
                skippedParseCount = run.skippedParse,
                pendingParseCount = run.pendingParse,
                replayedDuplicateCount = run.replayedDuplicates,
                retryAttempt = 0,
                retryDelaySeconds = 0,
                fromVersion = run.fromVersion,
                toVersion = run.toVersion,
                pendingUncoveredCount = run.pendingUncovered
            )
        )
    }

    /**
     * The sentence a failed run reports. The counts describe persisted batches only and exclude
     * replayed duplicates already applied in an earlier run.
     *
     * A routine sync resumes from its checkpoint, so its sentence may say that its progress is
     * saved. An explicit "re-fetch everything" never resumes: its batches sit below the watermark
     * and are no checkpoint, so a retry starts over from version 0. Its sentence says that, rather
     * than promising progress the next attempt will not use.
     *
     * While such a pull is pending the failure on record is that pull's, whichever run just
     * failed, because "Retry" replays the pull. The counts of a routine run say nothing about it,
     * so the sentence it gets is the one without counts.
     */
    private fun failureMessage(
        run: SyncRunState,
        forceFullSync: Boolean,
        fullRefetchPending: Boolean,
        reason: String
    ): String {
        val replayed = run.replayedDuplicates.coerceAtLeast(0)
        val effectiveProcessed = (run.processedCount - replayed).coerceAtLeast(0)
        val effectiveTotal = (run.totalCount - replayed).coerceAtLeast(0)
        return when {
            effectiveProcessed > 0 && forceFullSync -> strings.format(
                R.string.data_zotero_sync_full_refetch_incomplete,
                effectiveProcessed,
                effectiveTotal,
                reason
            )
            fullRefetchPending -> strings.format(R.string.data_zotero_sync_full_refetch_failed, reason)
            effectiveProcessed > 0 -> strings.format(
                R.string.data_zotero_sync_incomplete_progress_saved,
                effectiveProcessed,
                effectiveTotal,
                reason
            )
            else -> strings.format(R.string.data_zotero_sync_failed, reason)
        }
    }

    private fun pendingParseSuffix(run: SyncRunState): String =
        if (run.pendingParse > 0) {
            strings.plural(
                R.plurals.data_zotero_sync_pending_parse_suffix,
                run.pendingParse,
                formatCount(run.pendingParse)
            )
        } else {
            ""
        }

    private fun completionMessage(run: SyncRunState, forceFullSync: Boolean): String {
        val breakdown = changeBreakdown(run)
        val breakdownSuffix = if (breakdown.isEmpty()) {
            ""
        } else {
            strings.format(R.string.data_zotero_sync_breakdown_wrapper, breakdown)
        }
        val pendingUncovered = run.pendingUncovered
        val updated = (run.totalCount - run.replayedDuplicates - run.pendingParse - run.skippedParse - run.pendingUncovered)
            .coerceAtLeast(0)
        val deletionSuffix = if (run.deleted > 0) {
            strings.plural(
                R.plurals.data_zotero_sync_deleted_suffix,
                run.deleted,
                formatCount(run.deleted)
            )
        } else {
            ""
        }
        val skippedSuffix = if (run.skippedParse > 0) {
            strings.plural(
                R.plurals.data_zotero_sync_skipped_suffix,
                run.skippedParse,
                formatCount(run.skippedParse)
            )
        } else {
            ""
        }
        val pendingSuffix = pendingParseSuffix(run)
        return when {
            pendingUncovered == 0 && updated == 0 && run.deleted == 0 && run.pendingParse == 0 &&
                run.skippedParse == 0 -> strings[R.string.data_zotero_sync_library_up_to_date]
            pendingUncovered == 0 && updated == 0 && run.deleted == 0 && run.pendingParse == 0 ->
                strings.plural(
                    R.plurals.data_zotero_sync_completed_with_skipped,
                    run.skippedParse,
                    formatCount(run.skippedParse)
                )
            pendingUncovered == 0 && updated == 0 && run.deleted == 0 && run.skippedParse == 0 ->
                strings.plural(
                    R.plurals.data_zotero_sync_completed_with_pending,
                    run.pendingParse,
                    formatCount(run.pendingParse)
                )
            pendingUncovered == 0 && updated == 0 && run.deleted == 0 ->
                strings.plural(
                    R.plurals.data_zotero_sync_completed_with_skipped,
                    run.skippedParse,
                    formatCount(run.skippedParse)
                ) + pendingSuffix
            pendingUncovered == 0 && updated == 0 ->
                strings.plural(
                    R.plurals.data_zotero_sync_completed_with_deleted,
                    run.deleted,
                    formatCount(run.deleted)
                ) + skippedSuffix + pendingSuffix
            !run.isFullSync -> strings.plural(
                R.plurals.data_zotero_sync_completed_changes,
                updated,
                formatCount(updated)
            ) + breakdownSuffix + deletionSuffix + skippedSuffix + pendingSuffix
            forceFullSync -> strings.plural(
                R.plurals.data_zotero_sync_full_refetch_completed,
                updated,
                formatCount(updated)
            ) + breakdownSuffix + deletionSuffix + skippedSuffix + pendingSuffix
            else -> strings.plural(
                R.plurals.data_zotero_sync_first_sync_completed,
                updated,
                formatCount(updated)
            ) + breakdownSuffix + deletionSuffix + skippedSuffix + pendingSuffix
        }
    }

    private fun changeBreakdown(run: SyncRunState): String = buildList {
        if (run.papers > 0) add(strings.format(R.string.data_zotero_sync_breakdown_papers, run.papers))
        if (run.notes > 0) add(strings.format(R.string.data_zotero_sync_breakdown_notes, run.notes))
        if (run.attachments > 0) add(strings.format(R.string.data_zotero_sync_breakdown_attachments, run.attachments))
        if (run.annotations > 0) add(strings.format(R.string.data_zotero_sync_breakdown_annotations, run.annotations))
    }.joinToString(" · ")

    // -------------------------------------------------------------------------
    // Incremental derived-data helpers
    // -------------------------------------------------------------------------

    /** Highest locally persisted version per candidate key across the four entity tables. */
    private suspend fun loadLocalPersistedVersions(keys: List<String>): Map<String, Long> {
        if (keys.isEmpty()) return emptyMap()
        val result = HashMap<String, Long>(keys.size * 2)
        fun merge(key: String, version: Long) {
            val existing = result[key]
            if (existing == null || version > existing) result[key] = version
        }
        for (item in libraryDao.getItemsByKeysChunked(keys)) merge(item.key, item.version)
        for (record in libraryDao.getNoteVersionsByKeysChunked(keys)) merge(record.key, record.version)
        for (attachment in libraryDao.getAttachmentsByKeysChunked(keys)) merge(attachment.key, attachment.version)
        for (record in libraryDao.getAnnotationVersionsByKeysChunked(keys)) merge(record.key, record.version)
        return result
    }

    /** Monotonic watermark merge: never move a version backwards. */
    private suspend fun advanceWatermarks(libraryVersion: Long, collectionVersion: Long) {
        val existing = libraryDao.getSyncState()
        val current = existing ?: SyncStateEntity(SyncStateEntity.SINGLETON_ID)
        val mergedLibraryVersion = maxOf(current.libraryVersion, libraryVersion)
        val mergedCollectionVersion = maxOf(current.lastCollectionVersion, collectionVersion)
        if (existing != null &&
            mergedLibraryVersion == current.libraryVersion &&
            mergedCollectionVersion == current.lastCollectionVersion
        ) {
            // Nothing to advance; avoid a needless write + invalidation.
            return
        }
        libraryDao.upsertSyncState(
            current.copy(
                id = SyncStateEntity.SINGLETON_ID,
                libraryVersion = mergedLibraryVersion,
                lastCollectionVersion = mergedCollectionVersion
            )
        )
    }

    /**
     * Applies `/deleted` payload across all four tables plus derived data.
     *
     * @return Local PDF cache paths that must be removed from disk.
     */
    private suspend fun applyRemoteDeletions(
        deletedData: ZoteroDeletedResponseDto,
        newCollectionVersion: Long,
        maintainFts: Boolean = true
    ): List<String> {
        // `parseDeleted`/`parseDeletedStreaming` already trim, drop empties, dedupe and keep the
        // first-seen order, so the repository passes the parsed list through unchanged.
        val itemKeys = deletedData.items
        // Tombstone marking, attachment-flag refresh and FTS maintenance commit in one
        // transaction: observers must never see deleted rows next to stale derived state.
        val invalidatedPaths = libraryDao.applyDeletedKeysAndMaintainDerivedState(
            collectionKeys = deletedData.collections,
            itemKeys = itemKeys,
            maintainFts = maintainFts
        )
        // Deletions themselves do not move the library watermark; the item batches do.
        advanceWatermarks(libraryVersion = 0L, collectionVersion = newCollectionVersion)
        return invalidatedPaths
    }

    // -------------------------------------------------------------------------
    // Internal Network & Protocol Helpers
    // -------------------------------------------------------------------------

    /**
     * `GET /keys/current` for [apiKey] (already trimmed), reduced to what the app needs. Network
     * and parsing only: nothing is persisted here, so an unconfirmed account switch cannot have
     * side effects. The report carries [apiKey] as its Key: `/keys/current` echoes it, and the
     * submitted value is the one the user holds and the one that gets stored.
     */
    private suspend fun fetchKeyInfo(apiKey: String): ZoteroKeyInfo {
        val limits = responseLimits
        val ctx = currentCoroutineContext()
        val outcome = executeWithRetryAndRead(
            call = { api.getCurrentKey(apiKey = apiKey) },
            read = { response ->
                val body = response.body()
                if (body == null) {
                    ""
                } else {
                    body.use { b ->
                        readBoundedText(
                            body = b,
                            maxBytes = limits.keyInfoBytes,
                            endpoint = "key_info",
                            checkActive = { ctx.ensureActive() }
                        )
                    }
                }
            }
        )
        val text = when (outcome) {
            is RetryOutcome.Value -> outcome.value
            is RetryOutcome.Unread -> throwForUnsuccessfulResponse(outcome.response)
        }
        val keyInfo = ZoteroJsonParser.parseKeyInfo(text, fallbackKey = apiKey)
        // The permission check lives outside the retry loop: a key without library read access
        // fails immediately and is never retried.
        if (!keyInfo.canReadLibrary) {
            throw ZoteroSyncException(
                strings[R.string.data_zotero_sync_key_library_access_missing]
            )
        }
        return keyInfo.copy(key = apiKey)
    }

    /**
     * Stores a Key report that [fetchKeyInfo] accepted and reports whether it moved the device to
     * another Zotero account.
     *
     * When it did, the previous account's local library, its sync watermark, its parse-failure
     * counts and the retry record of its last sync error are dropped first: they all belong to the
     * previous user. Read marks and reading positions live only in those rows and this app only
     * ever sends GET requests to Zotero, so they cannot be fetched again — which is why every
     * caller must have the user's consent before reaching this with a foreign Key.
     *
     * A failure is rethrown as a [ZoteroSyncException] whose message states what the failed
     * attempt left behind: either nothing was changed, or the previous account's local data was
     * already cleared and the Key was not stored.
     *
     * The Key and the identity are committed as one unit: the Key, userId, username and read-only
     * flag are written in one durable commit, a failure restores the previous pair, and a
     * quarantined store reports the storage-lost message instead.
     */
    private suspend fun persistKeyInfo(keyInfo: ZoteroKeyInfo): Boolean {
        val switchedAccount = ZoteroAccountSwitchPolicy.isAccountSwitch(prefs.zoteroUserId, keyInfo.userId)
        var previousAccountCleared = false
        try {
            if (switchedAccount) {
                libraryDao.clearAllLibraryData()
                previousAccountCleared = true
                prefs.parseFailureCounts = emptyMap(); prefs.parseFailureAppliedThroughVersion = 0L
                prefs.lastSyncFailureWasFullRefetch = false
                try { onAfterLibraryCleared?.invoke() } catch (ce: CancellationException) { throw ce }
                catch (e: Error) { throw e } catch (t: Throwable) {
                    SafeCrashRecorder.recordNonFatal("zotero_account_switch_after_clear", t)
                }
                val cleanupReport = (try {
                    onAccountSwitched?.invoke() ?: AccountSwitchCleanupReport()
                } catch (ce: CancellationException) { throw ce } catch (e: Error) { throw e } catch (_: Throwable) {
                    AccountSwitchCleanupReport(
                        pdfCache = CleanupStepOutcome.Failed(CleanupFailureReason.UNKNOWN),
                        stagedProgress = CleanupStepOutcome.Failed(CleanupFailureReason.UNKNOWN)
                    )
                }).copy(libraryRows = CleanupStepOutcome.Completed)
                currentCoroutineContext().ensureActive()
                if (!cleanupReport.isComplete) {
                    throw ZoteroSyncException(
                        ZoteroAccountSwitchCopy.keySaveFailedCleanupIncomplete(cleanupReport, strings)
                    )
                }
            }
            currentCoroutineContext().ensureActive()
            val outcome = prefs.commitZoteroIdentity(
                apiKey = keyInfo.key,
                userId = keyInfo.userId,
                username = keyInfo.username,
                readOnlyVerified = keyInfo.readOnlyVerified
            )
            when (outcome) {
                ZoteroIdentityCommitOutcome.RECOVERY_REQUIRED ->
                    throw ZoteroSyncException(strings[R.string.data_zotero_identity_save_failed_storage_lost])
                ZoteroIdentityCommitOutcome.NOT_COMMITTED ->
                    throw ZoteroSyncException(
                        if (previousAccountCleared) ZoteroAccountSwitchCopy.keySaveFailedAfterClear(strings)
                        else strings[R.string.data_zotero_account_switch_key_save_failed_nothing_changed]
                    )
                ZoteroIdentityCommitOutcome.COMMITTED -> Unit
            }
        } catch (e: CancellationException) { throw e
        } catch (e: ZoteroSyncException) { throw e
        } catch (e: Error) { throw e
        } catch (e: Throwable) {
            throw ZoteroSyncException(
                if (previousAccountCleared) ZoteroAccountSwitchCopy.keySaveFailedAfterClear(strings)
                else strings[R.string.data_zotero_account_switch_key_save_failed_nothing_changed]
            )
        }
        return switchedAccount
    }

    private suspend fun fetchAllCollections(
        userId: String,
        apiKey: String,
        since: Long,
        run: SyncRunState
    ): CollectionsFetchResult {
        val extraRetries = minOf(
            retryPolicy.maxRetries.coerceAtLeast(0),
            COLLECTION_DRIFT_EXTRA_RETRIES
        )
        val pageCap = maxCollectionPages.coerceAtLeast(1)
        var attempt = 0
        var last: CollectionsAttemptResult? = null
        while (attempt <= extraRetries) {
            if (attempt > 0) {
                awaitRequestSlot()
                val waitMs = (retryPolicy.minDelayMs * attempt)
                    .coerceAtLeast(0L)
                    .coerceAtMost(retryPolicy.maxDelayMs.coerceAtLeast(0L))
                if (waitMs > 0L) delay(waitMs)
            }
            last = fetchCollectionsRoundOnce(userId, apiKey, since, run, pageCap)
            if (last.complete) {
                return CollectionsFetchResult(
                    collections = last.collections,
                    headerVersion = last.observedHeaderVersion,
                    maxCollectionVersion = last.maxCollectionVersion,
                    complete = true,
                    termination = last.termination,
                    attempts = attempt + 1
                )
            }
            attempt++
        }
        val finalAttempt = last!!
        recordSyncDiagnostic(
            "zotero_collections_pagination_incomplete",
            "collection pagination incomplete: ${finalAttempt.termination.diagnosticLabel()}"
        )
        return CollectionsFetchResult(
            collections = finalAttempt.collections,
            headerVersion = finalAttempt.observedHeaderVersion,
            maxCollectionVersion = finalAttempt.maxCollectionVersion,
            complete = false,
            termination = finalAttempt.termination,
            attempts = attempt
        )
    }

    private suspend fun fetchCollectionsRoundOnce(
        userId: String,
        apiKey: String,
        since: Long,
        run: SyncRunState,
        pageCap: Int
    ): CollectionsAttemptResult {
        val accumulated = ArrayList<CollectionEntity>()
        var maxCollectionVersion = 0L
        var state = ZoteroCollectionPaginationPolicy.initial(pageCap)
        var finished: CollectionPaginationStep.Finished? = null
        while (finished == null) {
            val offset = state.nextOffset
            val limits = responseLimits
            val ctx = currentCoroutineContext()
            val outcome = executeWithRetryAndRead(
                call = {
                    api.getCollections(
                        userId = userId,
                        apiKey = apiKey,
                        since = since,
                        limit = ZoteroApiConstants.COLLECTION_PAGE_SIZE,
                        start = offset
                    )
                },
                read = { response ->
                    val pageHeaderVersion = response.lastModifiedVersion()
                    val totalResults = response.totalResults()
                    val body = response.body()
                    val text = if (body == null) {
                        ""
                    } else {
                        body.use { b ->
                            readBoundedText(
                                body = b,
                                maxBytes = limits.collectionsPageBytes,
                                endpoint = "collections",
                                checkActive = { ctx.ensureActive() }
                            )
                        }
                    }
                    CollectionPagePayload(
                        parsedPage = ZoteroJsonParser.parseCollectionsPage(text),
                        headerVersion = pageHeaderVersion,
                        totalResults = totalResults
                    )
                }
            )
            val observation: CollectionPageObservation
            var payload: CollectionPagePayload? = null
            if (outcome is RetryOutcome.Unread && outcome.response.code() == HTTP_NOT_MODIFIED) {
                outcome.response.errorBody()?.close()
                observation = CollectionPageObservation(
                    offset = offset,
                    rawCount = 0,
                    validKeys = emptyList(),
                    headerVersion = outcome.response.lastModifiedVersion(),
                    totalResults = null,
                    notModified = true
                )
            } else {
                val pageRead = when (outcome) {
                    is RetryOutcome.Value -> outcome.value
                    is RetryOutcome.Unread -> throwForUnsuccessfulResponse(outcome.response)
                }
                payload = pageRead
                val parsed = pageRead.parsedPage
                observation = CollectionPageObservation(
                    offset = offset,
                    rawCount = parsed.rawCount,
                    validKeys = parsed.collections.map { it.key },
                    headerVersion = pageRead.headerVersion,
                    totalResults = pageRead.totalResults
                )
            }
            val parsedPayload = payload
            if (parsedPayload != null) {
                val parsed = parsedPayload.parsedPage
                if (parsed.collections.isNotEmpty()) accumulated.addAll(parsed.collections)
                if (parsed.maxVersion > maxCollectionVersion) {
                    maxCollectionVersion = parsed.maxVersion
                }
                if (parsed.rawCount > 0) {
                    emitProgress(
                        run = run,
                        stage = SyncStage.FETCHING_COLLECTIONS,
                        message = strings[R.string.data_zotero_sync_fetching_collections_page],
                        currentCount = accumulated.size,
                        totalCount = parsedPayload.totalResults ?: accumulated.size
                    )
                }
            }
            when (val step = ZoteroCollectionPaginationPolicy.observe(
                state = state,
                page = observation,
                pageLimit = ZoteroApiConstants.COLLECTION_PAGE_SIZE
            )) {
                is CollectionPaginationStep.Continue -> state = step.state
                is CollectionPaginationStep.Finished -> {
                    state = step.state
                    finished = step
                }
            }
        }
        val done = finished!!
        return CollectionsAttemptResult(
            collections = accumulated,
            maxCollectionVersion = maxCollectionVersion,
            observedHeaderVersion = done.state.targetHeaderVersion,
            termination = done.termination,
            complete = done.completed,
            defects = done.defects,
            pagesFetched = done.state.pagesFetched,
            distinctKeyCount = done.state.seenKeys.size,
            expectedTotal = done.state.expectedTotal,
            nextOffset = done.state.nextOffset
        )
    }

    private suspend fun fetchItemVersions(
        userId: String,
        apiKey: String,
        since: Long
    ): ItemVersionsFetchResult {
        val limits = responseLimits
        val ctx = currentCoroutineContext()
        val outcome = executeWithRetryAndRead(
            call = {
                api.getItemVersions(
                    userId = userId,
                    apiKey = apiKey,
                    since = since,
                    format = "versions",
                    includeTrashed = 1
                )
            },
            read = { response ->
                val headerVersion = response.lastModifiedVersion()
                val body = response.body()
                val versions: Map<String, Long> = if (body == null) {
                    emptyMap()
                } else {
                    body.use { b ->
                        readBoundedChars(
                            body = b,
                            maxBytes = limits.itemVersionsBytes,
                            endpoint = "item_versions",
                            checkActive = { ctx.ensureActive() }
                        ) { reader ->
                            parseItemVersionsStreaming(reader, limits.smallBatchFullBufferChars)
                        }
                    }
                }
                ItemVersionsRead(versions, headerVersion)
            }
        )
        return when (outcome) {
            is RetryOutcome.Value -> ItemVersionsFetchResult(
                outcome.value.versions,
                outcome.value.headerVersion
            )
            is RetryOutcome.Unread -> {
                val response = outcome.response
                if (response.code() == HTTP_NOT_MODIFIED) {
                    response.errorBody()?.close()
                    ItemVersionsFetchResult(emptyMap(), response.lastModifiedVersion())
                } else {
                    throwForUnsuccessfulResponse(response)
                }
            }
        }
    }

    private data class FetchedItemsBatch(
        val batch: ParsedItemsBatch,
        val noContentStatus: Boolean
    )

    private suspend fun fetchItemsBatch(
        userId: String,
        apiKey: String,
        keys: List<String>,
        retryBudget: ChunkRetryBudget = ChunkRetryBudget(retryPolicy, nanoTime)
    ): FetchedItemsBatch {
        val limits = responseLimits
        val parser = itemsBatchParser
        val ctx = currentCoroutineContext()
        val encodedKeys = keys.joinToString(",") { key ->
            URLEncoder.encode(key, StandardCharsets.UTF_8.name())
        }
        val outcome = executeWithRetryAndRead(
            call = {
                api.getItemsByKeys(
                    userId = userId,
                    apiKey = apiKey,
                    itemKeys = encodedKeys,
                    limit = ZoteroApiConstants.ITEM_KEY_BATCH_SIZE,
                    includeTrashed = 1
                )
            },
            read = { response ->
                val status = response.code()
                if (status == HTTP_NO_CONTENT) {
                    response.body()?.close()
                    FetchedItemsBatch(ParsedItemsBatch(), noContentStatus = true)
                } else {
                    val body = response.body()
                    if (body == null) {
                        FetchedItemsBatch(ParsedItemsBatch(), noContentStatus = false)
                    } else {
                        body.use { b ->
                            readBoundedChars(
                                body = b,
                                maxBytes = limits.itemsBatchBytes,
                                endpoint = "items_batch",
                                checkActive = { ctx.ensureActive() }
                            ) { reader ->
                                perfTrace("sync.parse_items") {
                                    FetchedItemsBatch(
                                        parser(reader, limits.streamParseLimits(), { ctx.ensureActive() }),
                                        noContentStatus = false
                                    )
                                }
                            }
                        }
                    }
                }
            },
            retryBudget = retryBudget
        )
        return when (outcome) {
            is RetryOutcome.Value -> outcome.value
            is RetryOutcome.Unread -> throwForUnsuccessfulResponse(outcome.response)
        }
    }

    /**
     * Best-effort parent-record prefetch for a large first sync.
     *
     * The pass intentionally has no checkpoint side effects. It writes parsed rows through the
     * same preserving batch path as the authoritative loop (so local cache paths and reading
     * progress survive) and records every key it wrote, with the version written, in
     * [persistedTopVersions]. The version-ordered batches still run afterwards and remain the only
     * writer allowed to advance the watermark; they skip a key listed there at a version not newer
     * than the listing (no request, no second write) while keeping its position for the
     * checkpoint. Counters move when a page is persisted, like in the authoritative loop, and a
     * record that failed to parse stays out of [persistedTopVersions] so the batches fetch and
     * account for it. If this pass is interrupted, the keys it already wrote stay listed and the
     * watermark is still at its pre-run value.
     */
    private suspend fun fetchTopItems(
        userId: String,
        apiKey: String,
        run: SyncRunState,
        maintainFts: Boolean,
        persistedTopVersions: MutableMap<String, Long>
    ) {
        var offset = 0
        var pages = 0
        while (pages < MAX_TOP_PAGES) {
            pages++
            // Each page snapshots the limits, parser and cancellation context it runs with.
            val limits = responseLimits
            val parser = itemsBatchParser
            val ctx = currentCoroutineContext()
            val outcome = executeWithRetryAndRead(
                call = {
                    api.getTopItems(
                        userId = userId,
                        apiKey = apiKey,
                        since = 0L,
                        limit = TOP_ITEM_PAGE_SIZE,
                        start = offset,
                        includeTrashed = 1
                    )
                },
                read = { response ->
                    val total = response.totalResults()
                    val body = response.body()
                    val parsed = if (body == null) {
                        ParsedItemsBatch()
                    } else {
                        body.use { b ->
                            readBoundedChars(
                                body = b,
                                maxBytes = limits.topItemsPageBytes,
                                endpoint = "top_items",
                                checkActive = { ctx.ensureActive() }
                            ) { reader ->
                                perfTrace("sync.parse_items") {
                                    parser(reader, limits.streamParseLimits(), { ctx.ensureActive() })
                                }
                            }
                        }
                    }
                    TopPageRead(parsed, total)
                }
            )
            if (outcome is RetryOutcome.Unread && outcome.response.code() == HTTP_NOT_MODIFIED) {
                outcome.response.errorBody()?.close()
                break
            }
            val pageRead = when (outcome) {
                is RetryOutcome.Value -> outcome.value
                is RetryOutcome.Unread -> throwForUnsuccessfulResponse(outcome.response)
            }
            val parsed = pageRead.parsed
            val total = pageRead.total
            if (parsed.rawCount == 0) break

            val hasPagePayload = parsed.items.isNotEmpty() ||
                parsed.itemKeysForRelations.isNotEmpty() ||
                parsed.collectionRefs.isNotEmpty() ||
                parsed.tags.isNotEmpty() ||
                parsed.attachments.isNotEmpty() ||
                parsed.notes.isNotEmpty() ||
                parsed.annotations.isNotEmpty()
            if (hasPagePayload) {
                val invalidatedPaths = perfTraceSuspend("sync.persist_batch") {
                    libraryDao.persistSyncBatchAndMaintainDerivedState(
                        items = parsed.items,
                        itemKeysForRelations = parsed.itemKeysForRelations,
                        collectionRefs = parsed.collectionRefs,
                        tags = parsed.tags,
                        attachments = parsed.attachments,
                        notes = parsed.notes,
                        annotations = parsed.annotations,
                        maintainFts = maintainFts
                    )
                }
                if (invalidatedPaths.isNotEmpty()) {
                    notifyInvalidatedCachedFiles(invalidatedPaths)
                }
                parsed.items.forEach {
                    if (persistedTopVersions.put(it.key, it.version) == null) run.papers += 1
                }
                parsed.notes.forEach {
                    if (persistedTopVersions.put(it.key, it.version) == null) run.notes += 1
                }
                parsed.attachments.forEach {
                    if (persistedTopVersions.put(it.key, it.version) == null) run.attachments += 1
                }
                parsed.annotations.forEach {
                    if (persistedTopVersions.put(it.key, it.version) == null) run.annotations += 1
                }
                // Only versions actually persisted count as applied; a malformed sibling on the
                // same page must not lift the replay-dedupe baseline past an unpersisted version.
                val pageAppliedVersion = listOf(
                    parsed.items.maxOfOrNull { it.version } ?: 0L,
                    parsed.notes.maxOfOrNull { it.version } ?: 0L,
                    parsed.attachments.maxOfOrNull { it.version } ?: 0L,
                    parsed.annotations.maxOfOrNull { it.version } ?: 0L
                ).maxOrNull() ?: 0L
                if (pageAppliedVersion > run.maxAppliedVersion) {
                    run.maxAppliedVersion = pageAppliedVersion
                }
            }
            offset += parsed.rawCount
            emitProgress(
                run = run,
                stage = SyncStage.FETCHING_ITEMS,
                message = strings[R.string.data_zotero_sync_top_items_prefetching],
                // Keep the same 0/total denominator as the authoritative loop below; otherwise
                // the banner would jump backwards when the key batches start.
                currentCount = 0,
                totalCount = run.totalCount
            )
            if (total != null && offset >= total) break
            if (total == null && parsed.rawCount < TOP_ITEM_PAGE_SIZE) break
        }
    }

    private suspend fun fetchDeleted(
        userId: String,
        apiKey: String,
        since: Long
    ): DeletedFetchResult {
        val limits = responseLimits
        val ctx = currentCoroutineContext()
        val outcome = executeWithRetryAndRead(
            call = {
                api.getDeleted(
                    userId = userId,
                    apiKey = apiKey,
                    since = since
                )
            },
            read = { response ->
                val headerVersion = response.lastModifiedVersion()
                val body = response.body()
                val deleted = if (body == null) {
                    ZoteroDeletedResponseDto()
                } else {
                    body.use { b ->
                        readBoundedChars(
                            body = b,
                            maxBytes = limits.deletedBytes,
                            endpoint = "deleted",
                            checkActive = { ctx.ensureActive() }
                        ) { reader ->
                            parseDeletedStreaming(reader, limits.smallBatchFullBufferChars)
                        }
                    }
                }
                DeletedFetchResult(deleted = deleted, headerVersion = headerVersion)
            }
        )
        return when (outcome) {
            is RetryOutcome.Value -> outcome.value
            is RetryOutcome.Unread -> {
                val response = outcome.response
                if (response.code() == HTTP_NOT_MODIFIED) {
                    response.errorBody()?.close()
                    DeletedFetchResult(
                        deleted = ZoteroDeletedResponseDto(),
                        headerVersion = response.lastModifiedVersion()
                    )
                } else {
                    throwForUnsuccessfulResponse(response)
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Retry / rate limiting
    // -------------------------------------------------------------------------

    private enum class RetryReason { RATE_LIMITED, SERVER_BUSY, NETWORK }

    /**
     * Reserves the next request slot: enforces the minimum interval between requests and any
     * outstanding server-requested backoff (`Backoff` header) before the caller issues a call.
     */
    private suspend fun awaitRequestSlot() {
        val policy = retryPolicy
        var cooldownWaitNanos = 0L
        var servedPauseDeadline = 0L
        var longRemainingSeconds = 0L
        val waitMs = requestGate.withLock {
            val now = nanoTime()
            longRemainingSeconds = remainingLongServerHintSecondsLocked(now)
            if (longRemainingSeconds > 0L) {
                return@withLock 0L
            }
            val earliest = maxOf(
                lastRequestAtNanos + policy.minRequestIntervalMs * MS_TO_NS,
                pausedUntilNanos
            )
            lastRequestAtNanos = maxOf(now, earliest)
            servedPauseDeadline = pausedUntilNanos
            cooldownWaitNanos = if (pausedUntilNanos > now) pausedUntilNanos - now else 0L
            (earliest - now) / MS_TO_NS
        }
        if (longRemainingSeconds > 0L) {
            val seconds = longRemainingSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val cooldownMessage = strings.plural(
                R.plurals.data_zotero_sync_cooldown_remaining,
                seconds,
                formatCount(seconds)
            )
            throw ZoteroLongCooldownException(longRemainingSeconds, cooldownMessage)
        }
        if (cooldownWaitNanos > 0L) {
            // A stage line emitted after the response replaced the overlay; keep the
            // server-requested pause visible for the whole delay instead of looking frozen.
            emitCooldownOverlay(waitMs.coerceAtLeast(1L))
        }
        if (waitMs > 0L) {
            delay(waitMs)
        }
        if (cooldownWaitNanos > 0L || waitMs > 0L) {
            // Normal completion only: a cancelled delay skips this block, leaving the pause and
            // the reserved last-request slot for the re-entering caller.
            requestGate.withLock {
                val afterWait = nanoTime()
                if (cooldownWaitNanos > 0L &&
                    (pausedUntilNanos == servedPauseDeadline || pausedUntilNanos <= afterWait)
                ) {
                    pausedUntilNanos = 0L
                }
                if (lastRequestAtNanos > afterWait) {
                    lastRequestAtNanos = afterWait
                }
            }
        }
        if (cooldownWaitNanos > 0L) {
            // The wait is over; the next request may show its stage line again.
            _syncProgress.value = baseProgress
        }
    }

    /** Whole seconds left on the remembered long cooldown (requestGate held), rounded up. */
    private fun remainingLongServerHintSecondsLocked(now: Long): Long {
        val deadline = longServerHintUntilNanos ?: return 0L
        val remainingNanos = deadline - now
        if (remainingNanos <= 0L) {
            longServerHintUntilNanos = null
            return 0L
        }
        return (remainingNanos - 1L) / (1_000L * MS_TO_NS) + 1L
    }

    /** Remembers a server hint beyond the accepted ceiling so the next run cannot hit early. */
    private suspend fun rememberLongServerHint(seconds: Long) {
        if (seconds <= 0L) return
        val nanosPerSecond = 1_000L * MS_TO_NS
        val durationNanos = seconds.coerceAtMost(Long.MAX_VALUE / nanosPerSecond) * nanosPerSecond
        requestGate.withLock {
            val now = nanoTime()
            val until = if (now > Long.MAX_VALUE - durationNanos) {
                Long.MAX_VALUE
            } else {
                now + durationNanos
            }
            val existing = longServerHintUntilNanos
            longServerHintUntilNanos = if (existing == null) until else maxOf(existing, until)
        }
    }

    /** Whole seconds left on the remembered long cooldown, rounded up; 0 once it has elapsed. */
    private suspend fun remainingLongServerHintSeconds(): Long = requestGate.withLock {
        remainingLongServerHintSecondsLocked(nanoTime())
    }

    private data class ShortHintPause(val deadlineNanos: Long)

    /**
     * Records a server hint at or below the accepted ceiling as a pause before the next request.
     * Returns the pause this call owns only when it becomes the active deadline; an existing later
     * deadline is left intact and returns null so a shorter wait never clears it.
     */
    private suspend fun rememberShortServerHint(seconds: Long): ShortHintPause? {
        if (seconds <= 0L) return null
        val nanosPerSecond = 1_000L * MS_TO_NS
        val durationNanos = seconds.coerceAtMost(Long.MAX_VALUE / nanosPerSecond) * nanosPerSecond
        return requestGate.withLock {
            val now = nanoTime()
            val deadline = if (now > Long.MAX_VALUE - durationNanos) {
                Long.MAX_VALUE
            } else {
                now + durationNanos
            }
            if (deadline >= pausedUntilNanos) {
                pausedUntilNanos = deadline
                ShortHintPause(deadline)
            } else {
                null
            }
        }
    }

    /** Clears a short pause that a completed wait already covered, unless a newer pause replaced it. */
    private suspend fun clearServedShortHintPause(pause: ShortHintPause?) {
        if (pause == null) return
        requestGate.withLock {
            if (pausedUntilNanos == pause.deadlineNanos) {
                pausedUntilNanos = 0L
            }
        }
    }

    private fun emitRetryOverlay(attempt: Int, waitMs: Long, text: String) {
        _syncProgress.value = baseProgress.copy(
            message = text,
            retryAttempt = attempt,
            retryDelaySeconds = ceilSeconds(waitMs)
        )
    }

    /** Successful response asked us to cool down; not a retry, but still a visible wait. */
    private fun emitCooldownOverlay(waitMs: Long) {
        _syncProgress.value = baseProgress.copy(
            message = strings[R.string.data_zotero_sync_cooldown],
            cooldownSeconds = ceilSeconds(waitMs)
        )
    }

    /**
     * Runs one logical request: retries call-phase `IOException` and retryable status codes under
     * the shared [retryBudget], then invokes [read] on a successful response. A terminal non-2xx
     * response is returned as [RetryOutcome.Unread] for the caller to map; a cancelled, oversized,
     * over-budget or otherwise non-retryable read failure propagates after the response is closed.
     */
    private suspend fun <T> executeWithRetryAndRead(
        call: suspend () -> Response<ResponseBody>,
        read: (Response<ResponseBody>) -> T,
        retryBudget: ChunkRetryBudget = ChunkRetryBudget(retryPolicy, nanoTime)
    ): RetryOutcome<T> {
        while (true) {
            awaitRequestSlot()
            var ioFailure: IOException? = null
            var response: Response<ResponseBody>? = try {
                call()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                ioFailure = e
                null
            }

            if (response != null && response.isSuccessful) {
                // A successful response drops the retry overlay before success-backoff handling
                // and before the body is read, matching the previous overlay lifetime.
                if (retryBudget.retriesUsedCount > 0) {
                    _syncProgress.value = baseProgress
                }
                val successBackoff = response.backoffSeconds()
                if (successBackoff != null && successBackoff > 0L) {
                    // `Backoff` may appear on successful responses; honour it before the next
                    // call. A hint beyond the accepted ceiling fails the run instead of being
                    // silently shortened.
                    if (successBackoff > retryBudget.policy.maxServerHintSeconds) {
                        rememberLongServerHint(successBackoff)
                        closeResponseQuietly(response)
                        throw ZoteroServerHintTooLongException(
                            strings[R.string.data_zotero_sync_cooldown_too_long]
                        )
                    }
                    rememberShortServerHint(successBackoff)
                }
                try {
                    return RetryOutcome.Value(read(response))
                } catch (e: CancellationException) {
                    closeResponseQuietly(response); throw e
                } catch (e: ZoteroSyncException) {
                    // It is an IOException subclass, so it must be matched before IOException.
                    closeResponseQuietly(response); throw e
                } catch (e: ResponseTooLargeException) {
                    closeResponseQuietly(response); currentCoroutineContext().ensureActive(); retryBudget.noteFailure(); throw e
                } catch (e: RecordTooLargeException) {
                    closeResponseQuietly(response); currentCoroutineContext().ensureActive(); retryBudget.noteFailure(); throw e
                } catch (e: OutOfMemoryError) {
                    closeResponseQuietly(response); currentCoroutineContext().ensureActive(); retryBudget.noteFailure(); throw e
                } catch (e: IOException) {
                    closeResponseQuietly(response)
                    // Already cancelled: propagate cancellation instead of retrying as a network error.
                    currentCoroutineContext().ensureActive()
                    ioFailure = e
                    response = null
                } catch (t: Throwable) {
                    // A non-IO read or parse failure is never retried.
                    closeResponseQuietly(response); throw t
                }
            }

            val activeResponse = response
            val code = activeResponse?.code()
            val hintSeconds: Long? = if (activeResponse == null) null else when (code) {
                HTTP_TOO_MANY_REQUESTS, HTTP_SERVICE_UNAVAILABLE ->
                    activeResponse.retryAfterSeconds() ?: activeResponse.backoffSeconds()
                else -> activeResponse.backoffSeconds()
            }
            val reason = when {
                code == null -> RetryReason.NETWORK
                // 429 is the rate limiter; 503 is "server busy/unavailable" and often arrives with
                // only a Backoff header. Conflating them showed "请求过于频繁" for a plain outage.
                code == HTTP_TOO_MANY_REQUESTS -> RetryReason.RATE_LIMITED
                else -> RetryReason.SERVER_BUSY
            }
            val retryable = code == null || code in RETRYABLE_HTTP_CODES
            val policy = retryBudget.policy
            val hintTooLong = hintSeconds != null && hintSeconds > policy.maxServerHintSeconds
            if (hintTooLong) rememberLongServerHint(hintSeconds)
            val shortHintPause = if (hintSeconds != null && !hintTooLong) {
                rememberShortServerHint(hintSeconds)
            } else {
                null
            }
            // The first failure starts the chunk's wall-clock retry budget, including failures
            // that are not retried so a single node matches the previous timing exactly.
            retryBudget.noteFailure()
            if (code == HTTP_NOT_MODIFIED && hintTooLong) {
                // A 304 is a success for callers: never let a ceiling-breaking Backoff become a
                // silent "not modified" and leave the run apparently healthy.
                closeResponseQuietly(activeResponse)
                throw ZoteroServerHintTooLongException(
                    strings[R.string.data_zotero_sync_cooldown_too_long]
                )
            }
            val retryIndex = retryBudget.retriesUsedCount
            val budgetExhausted = retryBudget.budgetExhausted()
            if (!retryable || retryIndex >= policy.maxRetries || hintTooLong || budgetExhausted) {
                if (activeResponse != null) {
                    // Deterministic client error / retries exhausted: let the caller map the status.
                    return RetryOutcome.Unread(activeResponse)
                }
                throw ioFailure ?: IOException("Zotero request failed")
            }
            activeResponse?.errorBody()?.close()

            val waitMs = if (hintSeconds != null) {
                // Server hint wins over the local exponential schedule. Do NOT clamp it to
                // maxDelayMs: retrying earlier than the server asked is worse than a slower
                // sync. Hints above maxServerHintSeconds already failed fast above.
                (hintSeconds * 1_000L).coerceAtLeast(policy.minDelayMs)
            } else {
                val base = policy.baseDelayMs shl retryIndex
                val jittered = (base * Random.nextLong(80L, 121L)) / 100L
                jittered.coerceIn(policy.minDelayMs, policy.maxDelayMs)
            }
            // Always describe the wait actually performed (a Retry-After: 0 is still raised to
            // minDelayMs), so the banner can never count down from a different number.
            val shownSeconds = ceilSeconds(waitMs)
            val text = when (reason) {
                RetryReason.RATE_LIMITED -> strings.plural(
                    R.plurals.data_zotero_sync_retry_rate_limited,
                    shownSeconds,
                    shownSeconds,
                    retryIndex + 1,
                    policy.maxRetries
                )
                RetryReason.SERVER_BUSY -> strings.plural(
                    R.plurals.data_zotero_sync_retry_server_busy,
                    shownSeconds,
                    shownSeconds,
                    retryIndex + 1,
                    policy.maxRetries
                )
                RetryReason.NETWORK -> strings.plural(
                    R.plurals.data_zotero_sync_retry_network,
                    shownSeconds,
                    shownSeconds,
                    retryIndex + 1,
                    policy.maxRetries
                )
            }
            emitRetryOverlay(retryIndex + 1, waitMs, text)
            retryBudget.consumeRetry()
            delay(waitMs)
            clearServedShortHintPause(shortHintPause)
        }
    }

    /**
     * Maps a terminal non-2xx response into the same user-facing sentences the retry loop always
     * produced, closing the error body. Step names and raw HTTP codes are deliberately not included.
     */
    private fun throwForUnsuccessfulResponse(response: Response<ResponseBody>): Nothing {
        val code = response.code()
        val hintSeconds = when (code) {
            HTTP_TOO_MANY_REQUESTS, HTTP_SERVICE_UNAVAILABLE ->
                response.retryAfterSeconds() ?: response.backoffSeconds()
            else -> response.backoffSeconds()
        }
        response.errorBody()?.close()
        val message = when (code) {
            401, 403 -> strings[R.string.data_zotero_sync_http_unauthorized]
            404 -> strings[R.string.data_zotero_sync_http_not_found]
            429 -> strings[R.string.data_zotero_sync_http_rate_limited]
            in 500..599 -> strings[R.string.data_zotero_sync_http_server_unavailable]
            else -> strings[R.string.data_zotero_sync_http_request_failed]
        }
        when {
            code == HTTP_TOO_MANY_REQUESTS -> throw ZoteroRateLimitedException(message)
            hintSeconds != null && hintSeconds > retryPolicy.maxServerHintSeconds ->
                throw ZoteroServerHintTooLongException(message)
            else -> throw ZoteroSyncException(message)
        }
    }

    /**
     * Failures that must abort the run instead of being swallowed as a best-effort `/items/top`
     * omission: cancellation/Errors are handled before this predicate, and these three signals
     * mean the server asked the client to stop now, not that the endpoint is unavailable.
     */
    private fun isTopPrefetchPropagatingFailure(t: Throwable): Boolean =
        t is ZoteroLongCooldownException ||
            t is ZoteroRateLimitedException ||
            t is ZoteroServerHintTooLongException

    private fun buildSafeSyncErrorMessage(
        e: Throwable,
        apiKey: String?,
        fallback: String
    ): String {
        val raw = when (e) {
            is ZoteroSyncException -> e.message
            is SerializationException -> strings[R.string.data_zotero_sync_parse_failed]
            is IllegalArgumentException -> {
                if (e.message == ZoteroJsonParser.INVALID_USER_ID_ERROR) {
                    strings[R.string.data_zotero_sync_account_invalid]
                } else {
                    fallback
                }
            }
            is java.net.SocketTimeoutException,
            is java.net.UnknownHostException,
            is java.net.ConnectException,
            is java.net.SocketException,
            is javax.net.ssl.SSLException -> strings[R.string.data_zotero_sync_network_unstable]
            is IOException -> strings[R.string.data_zotero_sync_connection_failed]
            else -> fallback
        }
        return sanitizeErrorMessage(raw, apiKey).ifBlank { fallback }
    }

    private fun sanitizeErrorMessage(rawMessage: String?, apiKey: String?): String {
        val base = rawMessage?.trim().orEmpty()
        if (base.isEmpty()) return ""
        val secret = apiKey?.trim().orEmpty()
        return if (secret.isNotEmpty() && base.contains(secret)) {
            base.replace(secret, "***")
        } else {
            base
        }
    }

    private data class CollectionsAttemptResult(
        val collections: List<CollectionEntity>,
        val maxCollectionVersion: Long,
        val observedHeaderVersion: Long?,
        val termination: CollectionPageTermination,
        val complete: Boolean,
        val defects: Set<CollectionPageTermination>,
        val pagesFetched: Int,
        val distinctKeyCount: Int,
        val expectedTotal: Int?,
        val nextOffset: Int
    )

    private data class CollectionsFetchResult(
        val collections: List<CollectionEntity>,
        val headerVersion: Long?,
        val maxCollectionVersion: Long,
        val complete: Boolean,
        val termination: CollectionPageTermination,
        val attempts: Int
    )

    private data class CollectionPagePayload(
        val parsedPage: ParsedCollectionsPage,
        val headerVersion: Long?,
        val totalResults: Int?
    )

    private data class ItemVersionsRead(
        val versions: Map<String, Long>,
        val headerVersion: Long?
    )

    private data class ItemVersionsFetchResult(
        val versions: Map<String, Long>,
        val headerVersion: Long?
    )

    private data class TopPageRead(
        val parsed: ParsedItemsBatch,
        val total: Int?
    )

    private data class DeletedFetchResult(
        val deleted: ZoteroDeletedResponseDto,
        val headerVersion: Long?
    )

    companion object {
        private const val HTTP_NOT_MODIFIED = 304
        private const val HTTP_NO_CONTENT = 204
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_SERVICE_UNAVAILABLE = 503
        private val RETRYABLE_HTTP_CODES = setOf(429, 500, 502, 503, 504)
        private const val MS_TO_NS = 1_000_000L
        private const val MAX_COLLECTION_PAGES = 1_000
        private const val COLLECTION_DRIFT_EXTRA_RETRIES = 2
        private const val TOP_ITEM_PAGE_SIZE = 100
        private const val MAX_TOP_PAGES = 1_000

        /**
         * Only large first syncs pay for the extra parent prefetch. Below this size the normal
         * 50-key batches are already fast enough to make the extra requests a net loss.
         */
        private const val TOP_FIRST_MIN_KEYS = 500

        /**
         * Consecutive failed parses after which a key is quarantined and the watermark may move
         * past it. Three runs give transient truncation/partial payloads two chances to heal.
         */
        internal const val PARSE_FAILURE_SKIP_THRESHOLD = 3

        /**
         * Protocol allows up to 4 concurrent requests; this engine stays strictly serial.
         * Kept as documentation for a future, invariant-preserving parallel implementation.
         */
        private const val MAX_CONCURRENCY = 1

        private fun minOfNullable(a: Long?, b: Long?): Long? = when {
            a == null -> b
            b == null -> a
            else -> minOf(a, b)
        }

        private fun formatCount(n: Int): String = String.format(Locale.US, "%,d", n)

        private fun ceilSeconds(waitMs: Long): Int = ((waitMs + 999L) / 1_000L).toInt()
    }
}

/**
 * Backoff / rate-limit policy for [ZoteroSyncRepository].
 *
 * Zotero documents `Backoff` as valid on *any* response (including 200s) and `Retry-After` on
 * 429/503. Server hints win over the local exponential schedule; a hint longer than
 * [maxServerHintSeconds] fails fast instead of stalling the UI for minutes.
 */
internal data class SyncRetryPolicy(
    /** Extra attempts after the first try. */
    val maxRetries: Int = 6,
    val minDelayMs: Long = 1_000L,
    /** Exponential base used when the server gives no hint: 1s, 2s, 4s, 8s, 16s, 32s. */
    val baseDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 60_000L,
    /**
     * Minimum spacing between two consecutive request *starts*.
     *
     * The previous 250 ms gate was self-imposed, not a Zotero protocol requirement, and
     * dominated the first-sync wall clock: a 2,655-object mocked library spent ~14 s sleeping
     * before its 57 requests. Zotero's documented guardrail is "up to 4 concurrent requests"
     * plus server `Backoff`/`Retry-After` hints; this engine stays serial, so 50 ms is a
     * conservative floor that still removes almost all avoidable idle time.
     */
    val minRequestIntervalMs: Long = 50L,
    /** A server hint above this many seconds is not retried at all. */
    val maxServerHintSeconds: Long = 60L,
    /** Total time one logical request may spend retrying. */
    val maxRetryBudgetMs: Long = 180_000L
)

open class ZoteroSyncException(
    message: String,
    cause: Throwable? = null
) : IOException(message, cause)

/** Internal marker: a server hint above the ceiling; remembered in memory for all entries. */
internal class ZoteroLongCooldownException(
    val remainingSeconds: Long,
    message: String
) : ZoteroSyncException(message)

/** Internal marker: a 429 exhausted its retry budget or arrived with a long hint. */
internal class ZoteroRateLimitedException(
    message: String
) : ZoteroSyncException(message)

/** Internal marker: a success/304/error response carried a hint above the accepted ceiling. */
internal class ZoteroServerHintTooLongException(
    message: String
) : ZoteroSyncException(message)
