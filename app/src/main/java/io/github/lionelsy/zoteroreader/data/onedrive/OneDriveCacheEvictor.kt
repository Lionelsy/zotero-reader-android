package io.github.lionelsy.zoteroreader.data.onedrive

import android.util.Log
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared thread-safe LRU eviction & directory inspection engine used by both
 * [OneDriveFileManager] (after completed downloads, coalesced by [PostCommitEvictionGate]) and
 * [PdfCacheManager] (explicit, never coalesced).
 */
internal object PdfCacheEvictor {
    private const val TAG = "PdfCacheEvictor"
    val evictionMutex = Mutex()

    data class DiskScanResult(
        val files: List<File>,
        val totalBytes: Long
    )

    /**
     * What one eviction pass actually did. [evictedKeys] is the set of tracked attachments whose
     * cache file was deleted; [clearedMissingKeys] had its cache pointer reconciled because the
     * file it named no longer exists — either a row that already pointed at a missing file when
     * the pass read the rows, or a row that a concurrent commit wrote for an orphan file the pass
     * deleted just before noticing it. Both sets must have their in-memory
     * [DownloadState.Cached] entries invalidated, otherwise a list/detail badge could keep
     * claiming "已离线" for a file that is gone.
     */
    data class EvictionOutcome(
        val evictedCount: Int,
        val evictedKeys: Set<String>,
        val clearedMissingKeys: Set<String>
    )

    fun scanCachedFiles(cacheRootDir: File): DiskScanResult {
        if (!cacheRootDir.exists() || !cacheRootDir.isDirectory) {
            return DiskScanResult(emptyList(), 0L)
        }
        val files = ArrayList<File>()
        var totalBytes = 0L
        collectCachedFilesRecursive(cacheRootDir, files)
        for (file in files) {
            totalBytes += file.length()
        }
        return DiskScanResult(files, totalBytes)
    }

    private fun collectCachedFilesRecursive(dir: File, out: MutableList<File>) {
        val entries = dir.listFiles() ?: return
        for (entry in entries) {
            // Skip hidden metadata files/dirs (e.g. .DS_Store) and active .part downloads.
            // Note: external preview copies live in non-hidden `external_preview/` so they ARE
            // accounted for in cache stats and evicted first by LRU.
            if (entry.name.startsWith(".")) continue
            // A symlink can point at another key's directory or outside the cache root; never
            // follow it while scanning or evicting.
            if (Files.isSymbolicLink(entry.toPath())) continue
            if (entry.isDirectory) {
                collectCachedFilesRecursive(entry, out)
            } else if (entry.isFile && !entry.name.endsWith(".part", ignoreCase = true)) {
                out.add(entry)
            }
        }
    }

    suspend fun evictIfNeeded(
        cacheRootDir: File,
        metadataStore: AttachmentCacheMetadataStore,
        limitBytes: Long,
        protectedAttachmentKey: String? = null,
        activeAttachmentKeys: () -> Set<String> = { emptySet() }
    ): Int = evictWithOutcome(
        cacheRootDir = cacheRootDir,
        metadataStore = metadataStore,
        limitBytes = limitBytes,
        protectedAttachmentKey = protectedAttachmentKey,
        activeAttachmentKeys = activeAttachmentKeys
    ).evictedCount

    /**
     * Post-commit eviction: the same full LRU pass as [evictWithOutcome], but coalesced with the
     * commits around it. A batch prefetch (or several quick downloads) would otherwise walk all of
     * `pdf_cache/` and re-query every cached row after each single file. Returns `null` when the
     * pass was merged into a recent one.
     *
     * The gate forces a pass on the first commit after process start, after
     * [POST_COMMIT_EVICT_MIN_INTERVAL_MS], once [POST_COMMIT_EVICT_MAX_DEFERRED_COMMITS] commits
     * were deferred, or when the deferred bytes reach a quarter of the cache limit (bounded to
     * [POST_COMMIT_EVICT_MIN_DEFERRED_BYTES]..[POST_COMMIT_EVICT_MAX_DEFERRED_BYTES]). Explicit
     * [evictIfNeeded]/[evictWithOutcome]/`PdfCacheManager.evictIfNeeded` calls are never skipped.
     *
     * [additionalProtectedAttachmentKeys] are protected besides the key that was just committed;
     * a collection prefetch passes the PDF the reader is showing, so a batch that fills the cache
     * cannot delete it from under the reader.
     */
    suspend fun evictAfterCommit(
        cacheRootDir: File,
        metadataStore: AttachmentCacheMetadataStore,
        limitBytes: Long,
        protectedAttachmentKey: String? = null,
        committedBytes: Long = 0L,
        additionalProtectedAttachmentKeys: Set<String> = emptySet(),
        activeAttachmentKeys: () -> Set<String> = { emptySet() }
    ): EvictionOutcome? {
        val gate = gateFor(cacheRootDir)
        if (!gate.onCommit(committedBytes, limitBytes)) return null
        return try {
            evictWithOutcome(
                cacheRootDir = cacheRootDir,
                metadataStore = metadataStore,
                limitBytes = limitBytes,
                protectedAttachmentKey = protectedAttachmentKey,
                additionalProtectedAttachmentKeys = additionalProtectedAttachmentKeys,
                activeAttachmentKeys = activeAttachmentKeys
            )
        } catch (t: Throwable) {
            // Never leave the gate "in flight": the next commit must be able to retry the pass.
            gate.recordFailedScan()
            throw t
        }
    }

    private val postCommitGates = ConcurrentHashMap<String, PostCommitEvictionGate>()

    private fun gateFor(cacheRootDir: File): PostCommitEvictionGate {
        val key = runCatching { cacheRootDir.canonicalPath }
            .getOrDefault(cacheRootDir.absolutePath)
        return postCommitGates.computeIfAbsent(key) {
            PostCommitEvictionGate(
                minIntervalMillis = POST_COMMIT_EVICT_MIN_INTERVAL_MS,
                maxDeferredCommits = POST_COMMIT_EVICT_MAX_DEFERRED_COMMITS
            )
        }
    }

    /** Test seam: forget every coalescing window (each new temp cache root gets a fresh gate too). */
    internal fun resetPostCommitCoalescingForTests() {
        postCommitGates.clear()
    }

    /**
     * One bounded LRU pass. The walk follows [AttachmentCacheMetadataStore.getCachedAttachmentsOrderByLru]:
     * never-opened copies (`lastOpenedAt == 0`, i.e. everything a collection prefetch brought in)
     * first, then the least recently opened ones. [protectedAttachmentKey] and
     * [additionalProtectedAttachmentKeys] are skipped, so a pass can end above [limitBytes] rather
     * than delete the PDF the reader is showing.
     *
     * Nothing inside the key directory of an [activeAttachmentKeys] entry is deleted either,
     * tracked or not. A download that just moved its file into place but has not written the cache
     * pointer yet looks exactly like an orphan to this scan, and with several downloads running
     * at once another one's commit can trigger a pass right inside that window. Their bytes still
     * count towards the total, so the pass evicts other files to get under [limitBytes].
     *
     * [activeAttachmentKeys] is asked rather than handed a set: once for the tracked rows, again
     * after the disk scan (a pass can wait a long while for [evictionMutex], and the metadata
     * reads inside it queue behind sync transactions), and once more before every deletion. A
     * download that registers in that time would otherwise be scanned as, or deleted as, an
     * orphan it never got to protect. When a pass has to delete, the rows are read once more as
     * well: a download that committed while the pass was reading and scanning is over by then, so
     * the active keys cannot vouch for its file any more, only its row can.
     *
     * Orphan deletion repeats that idea per file. After the rows have been read once more into
     * [committedMeanwhile], every orphan candidate is checked against its own key's latest row
     * (one primary-key lookup) and the active keys are refreshed only after that read. A live row
     * whose pointer still canonicalizes to the file protects it; a row that cannot be
     * canonicalized, or a lookup that fails, cannot prove the file is safe and leaves it alone
     * too. If the row was written between that check and the delete, the file is gone by then:
     * the delete is reconciled by reading the row once more and clearing it only while it still
     * names the deleted path and no new file has appeared there, reporting the key in
     * [EvictionOutcome.clearedMissingKeys] when the path-conditioned clear affected a row.
     */
    suspend fun evictWithOutcome(
        cacheRootDir: File,
        metadataStore: AttachmentCacheMetadataStore,
        limitBytes: Long,
        protectedAttachmentKey: String? = null,
        additionalProtectedAttachmentKeys: Set<String> = emptySet(),
        activeAttachmentKeys: () -> Set<String> = { emptySet() }
    ): EvictionOutcome {
        val gate = gateFor(cacheRootDir)
        var completed = false
        try {
            val outcome = evictionMutex.withLock {
        if (!cacheRootDir.exists()) return@withLock EvictionOutcome(0, emptySet(), emptySet())

        // Clean up any legacy hidden `.external_preview` directory from older builds.
        val legacyHiddenPreview = File(cacheRootDir, ".external_preview")
        if (legacyHiddenPreview.exists() && !Files.isSymbolicLink(legacyHiddenPreview.toPath())) {
            runCatching { legacyHiddenPreview.deleteRecursively() }
        }

        val lruAttachments = metadataStore.getCachedAttachmentsOrderByLru()
        val trackedCanonicalPaths = HashSet<String>()
        val existingEntries = ArrayList<Pair<AttachmentEntity, File>>()
        val clearedMissingKeys = LinkedHashSet<String>()

        val trackedActiveKeys = activeAttachmentKeys()

        for (att in lruAttachments) {
            if (att.key in trackedActiveKeys) continue
            val path = att.localCachePath
            if (path.isNullOrBlank()) continue
            val file = File(path)
            val canonical = runCatching { file.canonicalFile }.getOrNull() ?: continue
            val isInsideCache = runCatching {
                OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, file)
            }.isSuccess

            if (!isInsideCache) {
                // Never delete files outside app-private pdf_cache directory.
                continue
            }

            if (file.exists() && file.isFile) {
                val safeKey = runCatching {
                    OneDrivePathEncoder.validateAttachmentKey(att.key)
                }.getOrNull()
                val insideOwnKeyDir = safeKey != null &&
                    !Files.isSymbolicLink(file.toPath()) &&
                    isInsideRealKeyDirectory(cacheRootDir, safeKey, canonical)
                if (!insideOwnKeyDir) {
                    // A symlinked key directory or file must never make another attachment's
                    // (or an outside) file look evictable through this attachment's row.
                    continue
                }
                trackedCanonicalPaths.add(canonical.path)
                existingEntries.add(att to canonical)
            } else {
                // Reconcile stale DB metadata pointing to a missing file.
                metadataStore.clearAttachmentCache(att.key)
                att.parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
                clearedMissingKeys.add(att.key)
            }
        }

        val diskScan = scanCachedFiles(cacheRootDir)

        // Key directories an operation still owns, read after the scan: a download registers
        // long before it moves its file into place, so every file the scan saw without a cache
        // pointer belongs to a key that is in this set. Asked again before each deletion, since a
        // pass has room for a download to register while it runs.
        var activeKeys = activeAttachmentKeys()

        fun refreshActiveKeys() {
            val now = activeAttachmentKeys()
            if (now != activeKeys) activeKeys = now
        }

        // Resolved against the canonical root; a key that cannot name a directory protects
        // nothing (and names no file either).
        fun ownedByAnOperation(file: File): Boolean {
            val parentPath = file.parentFile?.path ?: return false
            return activeKeys.any { key ->
                val dir = runCatching {
                    OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, key).path
                }.getOrNull()
                dir != null && (parentPath == dir || parentPath.startsWith(dir + File.separator))
            }
        }

        val orphanFiles = diskScan.files
            .map { it.canonicalFile }
            .filter { it.path !in trackedCanonicalPaths }
            .sortedBy { it.lastModified() }

        var totalBytes = existingEntries.sumOf { it.second.length() } +
            orphanFiles.sumOf { it.length() }

        if (totalBytes <= limitBytes) {
            return@withLock EvictionOutcome(0, emptySet(), clearedMissingKeys)
        }

        var evictedCount = 0
        val evictedKeys = LinkedHashSet<String>()

        // The rows as they are now. A download that committed while this pass was reading and
        // scanning is over by the time the deletions start, so the active keys cannot vouch for
        // its file any more; its row can. Such a file is left alone this once (it is not in
        // [existingEntries] either) and counts as tracked from the next pass on.
        val committedMeanwhile = metadataStore.getCachedAttachmentsOrderByLru()
            .mapNotNull { att -> att.localCachePath?.takeIf { it.isNotBlank() } }
            .mapNotNull { path -> runCatching { File(path).canonicalFile }.getOrNull()?.path }
            .toSet()

        // Evict unreferenced orphan files first, skipping what sits in a key directory an
        // operation in flight owns (the file may be its next tracked copy). Each orphan is
        // rechecked against its own key's latest row right before deletion: a download that
        // committed while this pass was reading and scanning has already unregistered its
        // operation, so only its row can still vouch for the file. The active-key snapshot is
        // refreshed after that read, and a file deleted just before its row appeared is
        // reconciled below instead of leaving a dangling pointer behind.
        for (orphan in orphanFiles) {
            if (totalBytes <= limitBytes) break
            if (orphan.path in committedMeanwhile) continue
            val orphanKey = orphan.parentFile?.name ?: continue
            val read = readRowSafely(metadataStore, orphanKey)
            if (read !is RowRead.Found) continue
            if (liveCachePointerOf(read.row).mayReference(orphan.path)) continue
            refreshActiveKeys()
            if (ownedByAnOperation(orphan)) continue
            if (!orphan.exists() || !orphan.isFile) continue
            val size = orphan.length()
            if (orphan.delete()) {
                totalBytes = (totalBytes - size).coerceAtLeast(0L)
                evictedCount++
                pruneEmptyParentDir(cacheRootDir, orphan.parentFile)
                reconcileOrphanDeletedWhileReferenced(metadataStore, orphanKey, orphan, clearedMissingKeys)
            }
        }

        // Evict tracked cached PDFs in strict lastOpenedAt ASC (LRU) order.
        val protectedKeys = additionalProtectedAttachmentKeys + setOfNotNull(protectedAttachmentKey)
        for ((att, file) in existingEntries) {
            if (totalBytes <= limitBytes) break
            if (att.key in protectedKeys) continue
            refreshActiveKeys()
            if (att.key in activeKeys) continue

            val size = file.length()
            val deleted = !file.exists() || file.delete()
            if (deleted) {
                totalBytes = (totalBytes - size).coerceAtLeast(0L)
                evictedCount++
                pruneEmptyParentDir(cacheRootDir, file.parentFile)
                metadataStore.clearAttachmentCache(att.key)
                att.parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
                evictedKeys.add(att.key)
            }
        }

        if (evictedCount > 0) {
            Log.i(TAG, "LRU evicted $evictedCount cached file(s); remaining=$totalBytes bytes")
        }
        EvictionOutcome(evictedCount, evictedKeys, clearedMissingKeys)
            }
            completed = true
            return outcome
        } finally {
            // A finished pass satisfies the gate; a cancelled/failed one must not look like a scan.
            if (completed) gate.recordScan() else gate.recordFailedScan()
        }
    }

    /**
     * A row that was written for [orphanKey] between its pre-delete recheck and the delete can
     * still point at the file that was just removed. Clear it only while it still targets that
     * exact canonical path, the path-conditioned clear reports an affected row, and no new file
     * has appeared at the same path (a concurrent re-commit would own that file). The key is
     * reported in [clearedMissingKeys] only when a row was actually cleared, so the caller can
     * drop its `Cached` state without guessing.
     *
     * A failed lookup or an ordinary failure of the conditional clear is contained here: the
     * next eviction pass or the offline-truth probe reconciles the pointer instead. Cancellation
     * and `Error` propagate unchanged.
     */
    private suspend fun reconcileOrphanDeletedWhileReferenced(
        metadataStore: AttachmentCacheMetadataStore,
        orphanKey: String,
        orphan: File,
        clearedMissingKeys: MutableSet<String>
    ) {
        val read = readRowSafely(metadataStore, orphanKey)
        if (read !is RowRead.Found) return
        val row = read.row ?: return
        val rawPath = row.localCachePath
        if (row.isDeleted || rawPath.isNullOrBlank()) return
        if (canonicalPathOrNull(File(rawPath)) != orphan.path) return
        if (orphan.exists()) return
        val cleared = try {
            metadataStore.clearAttachmentCacheIfPathMatches(orphanKey, rawPath)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Error) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (cleared != null && cleared > 0) {
            clearedMissingKeys.add(orphanKey)
        }
    }

    private fun isInsideRealKeyDirectory(cacheRootDir: File, safeKey: String, file: File): Boolean {
        val keyDir = runCatching {
            OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, safeKey)
        }.getOrNull() ?: return false
        return file.path == keyDir.path || file.path.startsWith(keyDir.path + File.separator)
    }

    fun pruneEmptyParentDir(cacheRootDir: File, parentDir: File?) {
        if (parentDir == null) return
        val canonicalRoot = runCatching { cacheRootDir.canonicalFile }.getOrNull() ?: return
        var current: File? = runCatching { parentDir.canonicalFile }.getOrNull()
        while (current != null && current != canonicalRoot) {
            val isChild = current.path.startsWith(canonicalRoot.path + File.separator)
            if (!isChild) break
            val children = current.listFiles()
            if (children != null && children.all { CacheOwnership.isOwnershipMarker(it) }) {
                if (!children.all { it.delete() }) break
                if (current.delete()) current = current.parentFile else break
            } else break
        }
    }
}

/** Age before a cached `.part` file is treated as an orphan from a dead process. */
internal const val ORPHAN_PART_MIN_AGE_MS = 10 * 60 * 1000L

/**
 * Whether a cache file is a `.part` staging file no live operation can own: old enough that any
 * operation of this process would have finished or been reaped, and not reported as live.
 */
internal fun isOrphanPartFile(name: String, ageMillis: Long, live: Boolean): Boolean =
    !live && ageMillis >= ORPHAN_PART_MIN_AGE_MS && name.endsWith(".part", ignoreCase = true)

/**
 * Finds the readable local-folder copy for [attachment] under `<mirrorRoot>/<safeKey>/` in a
 * directly readable folder (not SAF). The caller has already verified that [mirrorRoot] is a
 * readable directory. Shared by reader resolution and prefetch preflight so both agree on which
 * attachments a prefetch reads in place, without writing the app cache or consuming its budget.
 */
internal fun locateDirectMirrorFile(
    mirrorRoot: File,
    safeKey: String,
    attachment: AttachmentEntity
): File? {
    val keyDir = runCatching {
        OneDrivePathEncoder.canonicalKeyDirectory(mirrorRoot, safeKey)
    }.getOrNull() ?: return null
    if (!keyDir.isDirectory || !keyDir.canRead()) return null

    val filename = attachment.filename.trim()
    if (filename.isNotEmpty()) {
        val direct = runCatching {
            val safeName = OneDrivePathEncoder.validateRemoteFilename(filename)
            OneDrivePathEncoder.ensureWithinDirectory(keyDir, File(keyDir, safeName))
        }.getOrNull()
        if (direct != null && direct.exists() && direct.isFile && direct.canRead() && direct.length() > 0L) {
            return direct
        }

        // Contract E1: after the exact name, only a UNIQUE NFC/case-insensitive match may be
        // returned. Multiple candidates are ambiguous and the mirror is skipped (the app
        // cache / Graph is consulted instead); never take "the first" or the largest mirror
        // file. Mirror files belong to the user and are only ever read, never deleted here.
        val uniqueNameMatches = keyDir.listFiles()
            ?.filter { entry ->
                !entry.name.startsWith(".") &&
                    entry.isFile &&
                    entry.canRead() &&
                    entry.length() > 0L &&
                    AttachmentNameMatcher.rankForSelection(filename, entry.name).let { rank ->
                        rank == NameMatchRank.R1 || rank == NameMatchRank.R2
                    }
            }
            .orEmpty()
        if (uniqueNameMatches.size > 1) {
            Log.w("OneDriveFileManager", "Local mirror has multiple case/NFC-equivalent candidates; skipping mirror")
            return null
        }
        uniqueNameMatches.singleOrNull()?.let { match ->
            return runCatching {
                OneDrivePathEncoder.ensureWithinDirectory(keyDir, match)
            }.getOrNull()
        }
    }
    return null
}
