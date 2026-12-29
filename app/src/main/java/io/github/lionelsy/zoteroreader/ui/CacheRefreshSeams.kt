package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/** One single-pass offline-truth scan result; [unreadableStates] carries the probed state objects
 * so the drop step removes exactly those states and never a newer `Cached` for the same key. */
internal data class OfflineTruthScan(
    val readableRows: List<AttachmentEntity>, val staleRows: List<AttachmentEntity>,
    val readableStates: List<DownloadState.Cached>, val unreadableStates: List<DownloadState.Cached>,
    val keys: OfflineTruthKeys
)

/** One pass: each row probed once (`rowReadable`), each `Cached` state once (`cachedFileReadable`);
 * row parents reused for states whose key is in [rows] (even unreadable rows); only readable states
 * with no row for their key are loaded, de-duplicated, in chunks of [parentKeyChunkSize] (default
 * [LibraryDao.SQLITE_BIND_CHUNK]=500, under SQLite's 999 bind limit) via [loadParentItemKeys] (not
 * called when nothing is missing). A readable state with no row/parent still adds its attachment
 * key and no item key. */
internal suspend fun scanOfflineTruth(
    rows: List<AttachmentEntity>, cachedStates: List<DownloadState.Cached>,
    rowReadable: (AttachmentEntity) -> Boolean, cachedFileReadable: (DownloadState.Cached) -> Boolean,
    loadParentItemKeys: suspend (List<String>) -> Map<String, String?>,
    parentKeyChunkSize: Int = LibraryDao.SQLITE_BIND_CHUNK
): OfflineTruthScan {
    val readableRows = ArrayList<AttachmentEntity>(rows.size)
    val staleRows = ArrayList<AttachmentEntity>()
    val rowParentByKey = HashMap<String, String?>(rows.size * 2)
    for (row in rows) {
        rowParentByKey[row.key] = row.parentItemKey
        if (rowReadable(row)) readableRows += row else staleRows += row
    }
    val readableStates = ArrayList<DownloadState.Cached>(cachedStates.size)
    val unreadableStates = ArrayList<DownloadState.Cached>()
    for (state in cachedStates) if (cachedFileReadable(state)) readableStates += state else unreadableStates += state
    val missingKeys = LinkedHashSet<String>()
    for (state in readableStates) if (state.attachmentKey !in rowParentByKey) missingKeys += state.attachmentKey
    val loadedParents = HashMap<String, String?>(missingKeys.size * 2)
    if (missingKeys.isNotEmpty()) {
        val chunkSize = parentKeyChunkSize.coerceAtLeast(1)
        for (chunk in missingKeys.toList().chunked(chunkSize)) loadedParents.putAll(loadParentItemKeys(chunk))
    }
    val attachments = LinkedHashSet<String>()
    for (row in readableRows) attachments += row.key
    for (state in readableStates) attachments += state.attachmentKey
    val items = LinkedHashSet<String>()
    for (row in readableRows) row.parentItemKey?.let { items += it }
    for (state in readableStates) {
        val parent = if (state.attachmentKey in rowParentByKey) rowParentByKey[state.attachmentKey] else loadedParents[state.attachmentKey]
        if (parent != null) items += parent
    }
    return OfflineTruthScan(readableRows, staleRows, readableStates, unreadableStates, OfflineTruthKeys(attachments, items))
}

/**
 * Single coordinator for cache-stats and offline-truth refreshes. Every [request] takes a new
 * generation id; the previous job is cancelled when [cancelSuperseded] is true (production), and
 * every publish/cleanup/drop step checks the id too, so the newest request always wins. A request
 * that asks for stats but is superseded before publishing leaves a pending-stats `statsPending`
 * latch (guarded by [requestLock]); the next request reads it as its effective stats flag, so an
 * offline-only request that supersedes a stats request still runs one stats scan instead of
 * dropping the publish. One request = at most one stats scan ([loadCacheStats], only when
 * effective stats are pending) + one offline scan ([loadCachedRows] -> [scanOfflineTruth] ->
 * cleanup -> publish keys -> [dropUnreadableStates]); IO runs on [ioDispatcher], publish callbacks
 * on [scope]'s dispatcher. [cancelSuperseded] is kept internal so tests can exercise the
 * generation guards alone (false = latest generation wins).
 */
internal class CacheRefreshCoordinator(
    private val scope: CoroutineScope, private val ioDispatcher: CoroutineDispatcher,
    private val loadCacheStats: suspend () -> CacheStats,
    private val loadCachedRows: suspend () -> List<AttachmentEntity>,
    private val loadCachedStates: () -> List<DownloadState.Cached>,
    private val rowReadable: (AttachmentEntity) -> Boolean,
    private val cachedFileReadable: (DownloadState.Cached) -> Boolean,
    private val loadParentItemKeys: suspend (List<String>) -> Map<String, String?>,
    private val reReadRow: suspend (String) -> AttachmentEntity?,
    private val clearStalePointerIfPathMatches: suspend (String, String) -> Int,
    private val refreshParentAttachmentFlags: suspend (String) -> Unit,
    private val publishCacheStats: (CacheStats) -> Unit,
    private val publishOfflineKeys: (OfflineTruthKeys) -> Unit,
    private val dropUnreadableStates: suspend (List<DownloadState.Cached>) -> Unit,
    private val onError: (Throwable) -> Unit = {}, private val cancelSuperseded: Boolean = true
) {
    private val generation = AtomicLong(0L)
    private val requestLock = Any()
    private var currentJob: Job? = null
    private var statsPending = false // guarded by requestLock
    internal fun isCurrent(requestId: Long): Boolean = generation.get() == requestId

    internal fun request(includeStats: Boolean): Long {
        val requestId: Long
        val previous: Job?
        val effectiveStats: Boolean
        synchronized(requestLock) {
            requestId = generation.incrementAndGet()
            statsPending = statsPending || includeStats
            effectiveStats = statsPending
            previous = currentJob
            currentJob = null
        }
        if (cancelSuperseded) previous?.cancel()
        val job = scope.launch { runRequest(requestId, effectiveStats) }
        synchronized(requestLock) {
            if (generation.get() == requestId) currentJob = job
            else if (cancelSuperseded) job.cancel()
        }
        return requestId
    }

    private suspend fun runRequest(requestId: Long, includeStats: Boolean) {
        val outcome = try {
            withContext(ioDispatcher) { runScan(requestId, includeStats) }
        } catch (error: CancellationException) { throw error } catch (error: Throwable) {
            synchronized(requestLock) { if (generation.get() == requestId) statsPending = false }
            reportError(error); return
        }
        if (outcome == null || !isCurrent(requestId)) return
        try {
            outcome.stats?.let { stats -> if (isCurrent(requestId)) publishCacheStats(stats) }
            if (!isCurrent(requestId)) return
            publishOfflineKeys(outcome.keys)
            if (!isCurrent(requestId)) return
            withContext(ioDispatcher) {
                if (isCurrent(requestId)) dropUnreadableStates(outcome.unreadableStates)
            }
        } catch (error: CancellationException) { throw error } catch (error: Throwable) { reportError(error) }
        finally { synchronized(requestLock) { if (generation.get() == requestId) statsPending = false } }
    }

    private suspend fun runScan(requestId: Long, includeStats: Boolean): RefreshOutcome? {
        if (!isCurrent(requestId)) return null
        val stats: CacheStats? = if (!includeStats) null else try {
            loadCacheStats()
        } catch (error: CancellationException) { throw error } catch (error: Throwable) { reportError(error); null }
        if (!isCurrent(requestId)) return null
        val rows = loadCachedRows()
        if (!isCurrent(requestId)) return null
        val scan = scanOfflineTruth(rows, loadCachedStates(), rowReadable, cachedFileReadable, loadParentItemKeys)
        if (!isCurrent(requestId)) return null
        cleanStaleRows(requestId, scan.staleRows)
        if (!isCurrent(requestId)) return null
        return RefreshOutcome(stats, scan.keys, scan.unreadableStates)
    }

    private suspend fun cleanStaleRows(requestId: Long, staleRows: List<AttachmentEntity>) {
        for (row in staleRows) {
            if (!isCurrent(requestId)) return
            val stalePath = row.localCachePath ?: continue
            try {
                val current = reReadRow(row.key)
                // Re-check after the re-read: a commit that landed while this probe was reading
                // (even at the same path) has bumped the generation and must survive this probe.
                if (!isCurrent(requestId)) return
                val currentIsOffline = current != null && rowReadable(current)
                if (!shouldClearStaleCachePointer(current?.localCachePath, stalePath, currentIsOffline)) continue
                val updated = clearStalePointerIfPathMatches(row.key, stalePath)
                if (updated > 0) row.parentItemKey?.let { refreshParentAttachmentFlags(it) }
            } catch (error: CancellationException) { throw error } catch (_: Throwable) {
                // One bad row must not abort the rest of the stale-pointer cleanup.
            }
        }
    }

    private fun reportError(error: Throwable) { try { onError(error) } catch (_: Throwable) { } }

    private data class RefreshOutcome(
        val stats: CacheStats?, val keys: OfflineTruthKeys, val unreadableStates: List<DownloadState.Cached>
    )
}
