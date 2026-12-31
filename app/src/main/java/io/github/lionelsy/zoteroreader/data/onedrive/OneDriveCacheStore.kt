package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao

/**
 * Minimal persistence facade used by [OneDriveFileManager] and [PdfCacheManager].
 * Production delegates directly to Room's [LibraryDao]; pure JVM unit tests can plug in
 * a lightweight in-memory implementation without Robolectric.
 */
internal interface AttachmentCacheMetadataStore {
    suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity?
    suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity>
    suspend fun updateAttachmentCache(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long
    )
    suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long)
    suspend fun clearAttachmentCache(attachmentKey: String)

    /**
     * Clears the cache pointer columns only while the row still records exactly [expectedPath]
     * (raw string equality, matching the SQL conditional UPDATE). Returns the number of rows
     * affected (0 or 1).
     *
     * In-memory stores inherit this default: read the row with [getAttachmentByKey], compare
     * [AttachmentEntity.localCachePath] with [expectedPath], then call [clearAttachmentCache].
     * Room delegates to `LibraryDao.clearAttachmentCacheIfPathMatches` in one conditional UPDATE,
     * so a pointer another writer changed after the caller's read is never wiped.
     */
    suspend fun clearAttachmentCacheIfPathMatches(attachmentKey: String, expectedPath: String): Int {
        val row = getAttachmentByKey(attachmentKey) ?: return 0
        if (row.localCachePath != expectedPath) return 0
        clearAttachmentCache(attachmentKey)
        return 1
    }

    /**
     * Updates the cache pointer only while the row still has the identity the download captured:
     * live, same version, same filename and the same MD5 normalised to lowercase (null/blank
     * collapse to ""). Returns the number of rows affected (0 or 1). In-memory stores inherit this
     * default; Room and the shared test fake override it with an atomic compare-and-write.
     */
    suspend fun updateAttachmentCacheIfIdentityMatches(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long,
        expectedVersion: Long,
        expectedFilename: String,
        expectedMd5: String?
    ): Int {
        val row = getAttachmentByKey(attachmentKey) ?: return 0
        if (row.isDeleted) return 0
        if (row.version != expectedVersion) return 0
        if (row.filename != expectedFilename) return 0
        if (normalizePublishMd5(row.md5) != normalizePublishMd5(expectedMd5)) return 0
        updateAttachmentCache(attachmentKey, localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt)
        return 1
    }

    suspend fun clearAllAttachmentCaches()
    suspend fun refreshItemAttachmentFlags(itemKey: String)
    suspend fun refreshAllItemAttachmentFlags()
    suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String>
    suspend fun getPdfAttachmentsInCollections(collectionKeys: List<String>): List<AttachmentEntity>
}

internal class RoomAttachmentCacheMetadataStore(
    private val dao: LibraryDao
) : AttachmentCacheMetadataStore {
    override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? =
        dao.getAttachmentByKey(attachmentKey)

    override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> =
        dao.getCachedAttachmentsOrderByLru()

    override suspend fun updateAttachmentCache(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long
    ) = dao.updateAttachmentCache(attachmentKey, localCachePath, remoteETag, cachedSizeBytes, lastOpenedAt)

    override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) =
        dao.updateAttachmentLastOpened(attachmentKey, lastOpenedAt)

    override suspend fun clearAttachmentCache(attachmentKey: String) =
        dao.clearAttachmentCache(attachmentKey)

    override suspend fun clearAttachmentCacheIfPathMatches(
        attachmentKey: String,
        expectedPath: String
    ): Int = dao.clearAttachmentCacheIfPathMatches(attachmentKey, expectedPath)

    override suspend fun updateAttachmentCacheIfIdentityMatches(
        attachmentKey: String,
        localCachePath: String?,
        remoteETag: String?,
        cachedSizeBytes: Long,
        lastOpenedAt: Long,
        expectedVersion: Long,
        expectedFilename: String,
        expectedMd5: String?
    ): Int = dao.updateAttachmentCacheIfIdentityMatches(
        attachmentKey = attachmentKey,
        localCachePath = localCachePath,
        remoteETag = remoteETag,
        cachedSizeBytes = cachedSizeBytes,
        lastOpenedAt = lastOpenedAt,
        expectedVersion = expectedVersion,
        expectedFilename = expectedFilename,
        expectedMd5 = normalizePublishMd5(expectedMd5)
    )

    override suspend fun clearAllAttachmentCaches() = dao.clearAllAttachmentCaches()

    override suspend fun refreshItemAttachmentFlags(itemKey: String) =
        dao.refreshItemAttachmentFlags(itemKey)

    override suspend fun refreshAllItemAttachmentFlags() = dao.refreshAllItemAttachmentFlags()

    override suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String> =
        dao.getCollectionTreeKeys(rootCollectionKey)

    override suspend fun getPdfAttachmentsInCollections(collectionKeys: List<String>): List<AttachmentEntity> =
        dao.getPdfAttachmentsInCollections(collectionKeys)
}

/**
 * Decides whether a successful cache commit warrants a fresh full-directory LRU pass.
 *
 * Coalescing is bounded, never unbounded: the first commit in a process, a commit after
 * [minIntervalMillis], the [maxDeferredCommits]-th deferred commit, and a commit whose deferred
 * bytes reach a quarter of the cache limit all force a scan. Explicit evictions bypass this class
 * entirely. Thread-safe; one instance per cache root.
 */
internal class PostCommitEvictionGate(
    private val minIntervalMillis: Long = POST_COMMIT_EVICT_MIN_INTERVAL_MS,
    private val maxDeferredCommits: Int = POST_COMMIT_EVICT_MAX_DEFERRED_COMMITS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private var lastScanAtMs: Long? = null
    private var commitsSinceScan = 0
    private var bytesSinceScan = 0L
    private var scanInFlight = false

    /** @return true when a scan is due now; also marks it in flight so peers do not duplicate it. */
    @Synchronized
    fun onCommit(committedBytes: Long, limitBytes: Long): Boolean {
        if (scanInFlight) return false
        val addedBytes = committedBytes.coerceAtLeast(0L)
        val pendingCommits = commitsSinceScan + 1
        val pendingBytes = bytesSinceScan + addedBytes
        val lastScan = lastScanAtMs
        val due = lastScan == null ||
            pendingCommits >= maxDeferredCommits ||
            pendingBytes >= deferredByteBudget(limitBytes) ||
            clock() - lastScan >= minIntervalMillis
        if (due) {
            scanInFlight = true
        } else {
            commitsSinceScan = pendingCommits
            bytesSinceScan = pendingBytes
        }
        return due
    }

    @Synchronized
    fun recordScan() {
        scanInFlight = false
        lastScanAtMs = clock()
        commitsSinceScan = 0
        bytesSinceScan = 0L
    }

    /** A cancelled/failed pass must not count as a scan; force the next commit to retry. */
    @Synchronized
    fun recordFailedScan() {
        scanInFlight = false
        lastScanAtMs = null
        commitsSinceScan = 0
        bytesSinceScan = 0L
    }

    private fun deferredByteBudget(limitBytes: Long): Long {
        val quarter = if (limitBytes > 0L) limitBytes / 4L else 0L
        return quarter.coerceIn(
            POST_COMMIT_EVICT_MIN_DEFERRED_BYTES,
            POST_COMMIT_EVICT_MAX_DEFERRED_BYTES
        )
    }
}
