package io.github.lionelsy.zoteroreader.data.onedrive

import android.util.Log
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.perfTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

private const val TAG = "OneDriveFileManager"

internal class OneDriveCacheResolver(
    private val cacheRootDir: File,
    private val metadataStore: AttachmentCacheMetadataStore,
    private val prefs: AppPreferences,
    private val registry: OneDriveDownloadRegistry,
    private val ioDispatcher: () -> CoroutineDispatcher,
    private val onDigestReadStarted: () -> ((File) -> Unit)?
) {
    /** Memoized full-file MD5 verifications; exposed for tests to assert repeat hits do not re-read. */
    internal val md5Memo: Md5VerificationMemo = Md5VerificationMemo()

    /**
     * Reuses an app-private `files/pdf_cache/` file only when its name is provably related to the
     * expected attachment filename, then verifies MD5 when Zotero provides one. The rules are in
     * the "附件匹配" section of `docs/architecture.md`: a cached file is reused only from this
     * attachment's own key directory and only on R1-R4 name evidence, and a wrong-name file is
     * invalidated in place.
     *
     * A wrong-name file (typically a legacy "largest PDF" fallback) is invalidated in place:
     * only that single file, the cache columns and the parent item's flags are touched. Other
     * candidates that do match are kept and reused, and `lastReadPage`/`totalPages` are never
     * modified. Mirror files never reach this method. A blank `attachment.filename` has no name
     * basis, so no cached file is auto-reused.
     *
     * A copy whose MD5 contradicts Zotero's is never deleted here and is not returned: it is not a
     * hit, unless its mismatch was accepted earlier (see [parseAcceptedMd5Mismatch]). Callers that
     * can refresh it use [resolveCachedResolution] to get at the copy.
     */
    internal suspend fun resolveExistingCachedFile(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation? = null
    ): File? =
        (resolveCachedResolution(safeKey, attachment, operation) as? CachedResolution.Hit)?.file

    /**
     * [resolveExistingCachedFile] with the "stale" outcome kept: the first usable copy whose MD5
     * contradicts Zotero's and whose mismatch was never accepted. It is left on disk with its
     * cache metadata, so a failed refresh can still open it. A later candidate that matches wins.
     *
     * An accepted mismatch is honoured only while Zotero's MD5 is the one recorded at acceptance
     * and the file still hashes to the digest recorded at acceptance.
     */
    internal suspend fun resolveCachedResolution(
        safeKey: String,
        attachment: AttachmentEntity,
        operation: ActiveOperation? = null
    ): CachedResolution {
        registry.ensureOperationActive(operation, safeKey)
        if (attachment.isDeleted) return CachedResolution.Miss
        if (!cacheRootDir.exists()) return CachedResolution.Miss
        val rowRead = readRowSafely(metadataStore, safeKey)
        var dbRow = (rowRead as? RowRead.Found)?.row ?: return CachedResolution.Miss
        if (dbRow.isDeleted) return CachedResolution.Miss
        var resolutionIdentity = publishIdentityOf(safeKey, dbRow, registry.clearEpoch.get())
        val expectedName = dbRow.filename.trim()
        if (expectedName.isEmpty()) {
            // No name basis: a cached file may be a legacy fallback for another document.
            return CachedResolution.Miss
        }
        val expectedLocalName = OneDrivePathEncoder.sanitizeLocalFilename(
            filename = expectedName,
            fallbackKey = safeKey,
            isPdf = dbRow.isPdf()
        )
        val expectedMd5 = firstValidMd5Hex(dbRow.md5)
        val acceptedMismatch = parseAcceptedMd5Mismatch(dbRow.remoteETag)
            ?.takeIf { expectedMd5 != null && it.zoteroMd5.equals(expectedMd5, ignoreCase = true) }
        var staleCandidate: File? = null

        // DB-recorded path -> deterministic default path (the caller's stale attachment is never a source).
        val candidatePaths = ArrayList<String>(2)
        dbRow.localCachePath?.takeIf { it.isNotBlank() }?.let { candidatePaths.add(it) }
        candidatePaths.add(File(File(cacheRootDir, safeKey), expectedLocalName).absolutePath)

        // Targeted invalidation clears the row's cache columns and may suspend while an in-process
        // sync replaces the row. Continue only when the refreshed row still describes the same
        // identity and derived expectations; otherwise old candidate bytes must not be judged
        // against a newer generation and published under its identity.
        suspend fun refreshSnapshotAfterInvalidation(): Boolean {
            val refreshed = (readRowSafely(metadataStore, safeKey) as? RowRead.Found)?.row
            if (refreshed == null || refreshed.isDeleted) return false
            val refreshedName = refreshed.filename.trim()
            if (refreshedName.isEmpty() || refreshedName != expectedName) return false
            val refreshedLocalName = OneDrivePathEncoder.sanitizeLocalFilename(
                filename = refreshedName,
                fallbackKey = safeKey,
                isPdf = refreshed.isPdf()
            )
            val refreshedMd5 = firstValidMd5Hex(refreshed.md5)
            val refreshedAccepted = parseAcceptedMd5Mismatch(refreshed.remoteETag)
                ?.takeIf { refreshedMd5 != null && it.zoteroMd5.equals(refreshedMd5, ignoreCase = true) }
            val identityChanged = refreshed.version != dbRow.version ||
                refreshed.filename != dbRow.filename ||
                refreshedLocalName != expectedLocalName ||
                normalizePublishMd5(refreshed.md5) != normalizePublishMd5(dbRow.md5) ||
                refreshedMd5 != expectedMd5 ||
                refreshedAccepted != acceptedMismatch ||
                (refreshed.localCachePath != null && refreshed.localCachePath != dbRow.localCachePath)
            if (identityChanged) return false
            dbRow = refreshed
            resolutionIdentity = publishIdentityOf(safeKey, refreshed, registry.clearEpoch.get())
            return true
        }

        val ownership = CacheOwnership.rule(prefs)
        val visitedCanonicalPaths = HashSet<String>()
        for (rawPath in candidatePaths) {
            registry.ensureOperationActive(operation, safeKey)
            // Same canonical file is handled once; out-of-cache paths are skipped, never deleted.
            val canonicalPath = runCatching {
                OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, File(rawPath))
            }.getOrNull()?.path ?: continue
            if (!visitedCanonicalPaths.add(canonicalPath)) continue

            // One shared name/path/key-directory verification for every cache hit (also used by
            // the offline-badge probe), so the reader and the badge cannot disagree.
            when (val check = inspectCachedCandidate(dbRow, cacheRootDir, rawPath, ownership = ownership, recordedCachePath = dbRow.localCachePath)) {
                is CachedCandidateCheck.Usable -> {
                    val actualMd5 = if (expectedMd5 == null) null else cachedFileMd5(check.file, operation, safeKey)
                    when {
                        expectedMd5 == null -> return CachedResolution.Hit(check.file, resolutionIdentity)
                        // Could not read the file to hash it: skip instead of judging unverified data.
                        actualMd5 == null -> Log.w(TAG, "Could not verify cached PDF MD5; skipping candidate")
                        actualMd5.equals(expectedMd5, ignoreCase = true) ->
                            return CachedResolution.Hit(check.file, resolutionIdentity)
                        acceptedMismatch != null && acceptedMismatch.fileMd5.equals(actualMd5, ignoreCase = true) ->
                            return CachedResolution.Hit(check.file, resolutionIdentity)
                        else -> {
                            // The copy is kept: deleting it before a replacement exists would leave
                            // nothing to open when the download fails.
                            Log.w(TAG, "Cached PDF MD5 mismatch; keeping the copy and trying to refresh it")
                            if (staleCandidate == null) staleCandidate = check.file
                        }
                    }
                }
                is CachedCandidateCheck.Rejected -> when (check.reason) {
                    // Contract §6.3/§6.5: a DB path pointing at another key's identically named
                    // file (corrupt or migrated data) is never a hit: clear this key's stale cache
                    // columns, but never delete the other attachment's file.
                    CachedCandidateRejection.OUTSIDE_KEY_DIR -> {
                        Log.w(TAG, "Cached file is outside this attachment's key directory; refusing reuse")
                        targetedInvalidateCachedFile(safeKey, dbRow, File(rawPath), "key_dir_mismatch")
                        // B-04-1 / W1E-04-H1: invalidation cleared the row's cache columns; rebuild
                        // the resolution snapshot from the latest row so openCachedFile does not
                        // see a stale snapshot with cache columns vs a CLEARED row, and refuse to
                        // continue if the row's identity changed while invalidation suspended.
                        if (!refreshSnapshotAfterInvalidation()) return CachedResolution.Miss
                    }
                    // Name verification comes first: an unknown MD5 must not resurrect a wrong file.
                    CachedCandidateRejection.NOT_NAME_EVIDENCE -> {
                        Log.w(TAG, "Cached file name does not match the expected attachment; invalidating it")
                        targetedInvalidateCachedFile(safeKey, dbRow, File(rawPath), "name_mismatch")
                        if (!refreshSnapshotAfterInvalidation()) return CachedResolution.Miss
                    }
                    CachedCandidateRejection.NOT_READABLE,
                    CachedCandidateRejection.OUTSIDE_CACHE_ROOT,
                    CachedCandidateRejection.HIDDEN_OR_PART,
                    CachedCandidateRejection.FOREIGN_OWNER -> Unit
                }
            }
        }

        return staleCandidate?.let { CachedResolution.Stale(it, resolutionIdentity) } ?: CachedResolution.Miss
    }

    /**
     * Reader-switch fast path: reuse an app-private cache file only after the complete contract
     * §6 checks ([resolveExistingCachedFile]: cache root, own key directory, expected name, MD5).
     *
     * A bare DB pointer that merely points at a readable file is never enough — legacy fallback
     * copies, cross-key pointers and `.part` leftovers must not be opened by the reader.
     */
    internal suspend fun resolveReusableCachedFile(attachment: AttachmentEntity): File? {
        val safeKey = runCatching {
            OneDrivePathEncoder.validateAttachmentKey(attachment.key)
        }.getOrNull() ?: return null
        val file = resolveExistingCachedFile(safeKey, attachment) ?: return null
        return file.takeIf { isReadableCachedFile(it) }
    }

    /**
     * Contract §6.3: `files/pdf_cache/<KEY>/` is the only place a cached copy may be reused from.
     * The key directory must resolve to its own lexical path without a symlink, matching
     * `inspectCachedCandidate`; otherwise a symlinked key directory would make another key's file
     * look like this attachment's and deletion could destroy that other attachment's data. Both
     * [file] callers pass canonical paths (`ensureWithinDirectory` output).
     */
    internal fun isInsideAttachmentKeyDir(safeKey: String, file: File): Boolean {
        val keyDir = runCatching {
            OneDrivePathEncoder.canonicalKeyDirectory(cacheRootDir, safeKey)
        }.getOrNull() ?: return false
        return file.path == keyDir.path || file.path.startsWith(keyDir.path + File.separator)
    }

    /**
     * Deletes exactly the one wrong cached file, prunes its parent if empty, and clears only the
     * cache columns of this attachment. Matching siblings, reader progress and user mirror files
     * are untouched (contract §6.3). Deletion is additionally confined to this attachment's own
     * `pdf_cache/<KEY>/` directory: a corrupt DB path pointing at another key's file (or at
     * staging data outside the key directory) may have its stale cache columns cleared, but the
     * file itself is never deleted. Never call [PdfCacheManager.removeAttachmentCache] here.
     */
    private suspend fun targetedInvalidateCachedFile(
        safeKey: String,
        attachment: AttachmentEntity,
        file: File,
        reason: String
    ) {
        val safeFile = runCatching {
            OneDrivePathEncoder.ensureWithinDirectory(cacheRootDir, file)
        }.getOrNull() ?: return

        val insideKeyDir = isInsideAttachmentKeyDir(safeKey, safeFile)

        // The file is going away (or its row stops pointing at it): drop any memoized digest.
        invalidateCachedDigest(safeFile.absolutePath)

        if (insideKeyDir) {
            val deleted = runCatching { safeFile.isFile && safeFile.delete() }.getOrDefault(false)
            if (deleted) {
                PdfCacheEvictor.pruneEmptyParentDir(cacheRootDir, safeFile.parentFile)
            }
        } else {
            // Contract §6.3: never delete anything outside this attachment's key directory.
            Log.w(TAG, "Refusing to delete a cached file outside the attachment key directory")
        }

        runCatching {
            metadataStore.clearAttachmentCache(safeKey)
            val parentItemKey = attachment.parentItemKey
                ?: runCatching { metadataStore.getAttachmentByKey(safeKey)?.parentItemKey }.getOrNull()
            parentItemKey?.let { metadataStore.refreshItemAttachmentFlags(it) }
        }
        runCatching {
            SafeCrashRecorder.leaveBreadcrumb(
                if (insideKeyDir) "onedrive_cache_invalidated_$reason" else "onedrive_cache_invalidated_${reason}_outside_key"
            )
        }
    }

    /**
     * `true`/`false` for a verified (mis)match; `null` when the file could not be hashed.
     *
     * The digest is the only expensive part of a cache hit, so it is (a) always computed on
     * [ioDispatcher] and never on the caller's (possibly main) thread, (b) cached per unchanged
     * `(canonical path, size, mtime)` fingerprint by [Md5VerificationMemo], and (c) interruptible:
     * the per-chunk loop checks coroutine/operation cancellation, so a replaced reader-switch task
     * stops reading a large PDF instead of finishing the hash for a session nobody will open.
     */
    internal suspend fun cachedFileMatchesExpectedMd5(
        file: File,
        expectedMd5: String?,
        operation: ActiveOperation? = null,
        safeKey: String? = null
    ): Boolean? {
        if (expectedMd5 == null) return true
        return cachedFileMd5(file, operation, safeKey)?.equals(expectedMd5, ignoreCase = true)
    }

    /** The file's MD5 (memoized per unchanged fingerprint, read off the main thread), or `null`. */
    internal suspend fun cachedFileMd5(
        file: File,
        operation: ActiveOperation? = null,
        safeKey: String? = null
    ): String? {
        val canonicalPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val sizeBytes = file.length()
        val lastModified = file.lastModified()
        md5Memo.cachedMd5(canonicalPath, sizeBytes, lastModified)?.let { return it }
        val actual = computeFileMd5OffMain(file, operation, safeKey) ?: return null
        // Only remember the digest for the fingerprint it was actually read under.
        if (file.length() == sizeBytes && file.lastModified() == lastModified) {
            md5Memo.recordVerification(canonicalPath, sizeBytes, lastModified, actual)
        }
        return actual
    }

    /** Full-file MD5 read on [ioDispatcher], cancellable between chunks; `null` on read failure. */
    internal suspend fun computeFileMd5OffMain(
        file: File,
        operation: ActiveOperation?,
        safeKey: String?
    ): String? = withContext(ioDispatcher()) {
        perfTrace("onedrive.md5") {
            try {
                onDigestReadStarted()?.invoke(file)
                val digest = MessageDigest.getInstance("MD5")
                val buffer = ByteArray(16 * 1024)
                FileInputStream(file).use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (operation != null && safeKey != null) {
                            registry.ensureOperationActive(operation, safeKey)
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read > 0) digest.update(buffer, 0, read)
                    }
                }
                digest.digest().joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        }
    }

    internal fun invalidateCachedDigest(path: String) {
        md5Memo.invalidate(path)
        runCatching { md5Memo.invalidate(File(path).canonicalPath) }
    }

    internal fun invalidateCachedDigestsUnder(directory: File) {
        md5Memo.invalidateUnder(directory)
    }

    internal fun invalidateAllCachedDigests() {
        md5Memo.clear()
    }
}
