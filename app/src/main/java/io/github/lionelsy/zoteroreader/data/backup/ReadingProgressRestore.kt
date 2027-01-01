package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.domain.AccountSwitchCleanupReport
import io.github.lionelsy.zoteroreader.domain.CleanupFailureReason
import io.github.lionelsy.zoteroreader.domain.CleanupStepOutcome
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import io.github.lionelsy.zoteroreader.domain.runCleanupStep
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files

/**
 * The local library access the restore needs. Injected so the rules below run on the JVM with a
 * fake, without Room.
 */
internal interface ReadingProgressStore {
    /** The local rows for [keys] that exist, keyed by key; a key the library does not have is absent. */
    suspend fun itemRows(keys: List<String>): Map<String, ReadingProgressItemRow>

    /** The local rows for [keys] that exist, keyed by key. */
    suspend fun attachmentRows(keys: List<String>): Map<String, ReadingProgressAttachmentRow>

    /**
     * Writes the backup's read mark into [item]'s row. The caller only calls this for a row whose
     * `lastReadAt` is still 0; the production statement checks that again, so a local mark written
     * meanwhile always wins.
     */
    suspend fun writeItem(item: ReadingProgressItem)

    /**
     * Writes the backup's page into [attachment]'s row. The caller only calls this for a row whose
     * `lastReadPage` is still 0; `totalPages` is written only when the backup has a positive one.
     */
    suspend fun writeAttachment(attachment: ReadingProgressAttachment)
}

/** The sidebar's collapsed/pinned group keys, read and persisted as one pair. */
internal class ReadingProgressGroups(
    val collapsed: () -> Set<String>,
    val pinned: () -> Set<String>,
    val save: (collapsed: Set<String>, pinned: Set<String>) -> Unit
)

internal enum class StagedProgressReadFailure {
    NOT_REGULAR_FILE,
    TOO_LARGE,
    UNREADABLE,
    MALFORMED,
    INVALID_ROWS
}

internal class StagedProgressReadException(
    val failure: StagedProgressReadFailure,
    cause: Throwable? = null
) : IOException("staged reading progress could not be read: $failure", cause)

/**
 * Restores the optional reading progress of an imported configuration backup.
 *
 * Pure Kotlin (files, the library, the preferences and the account are injected), so its rules are
 * tested directly instead of being read out of the ViewModel:
 *
 * - the progress belongs to the Zotero account that made the backup (`zotero.userId`), never to
 *   whichever account the device has later. Every use compares the two trimmed IDs; a mismatch at
 *   import applies nothing and writes no staging, a mismatch before a backfill drops the staging;
 * - the group state is applied last, once every row is written or staged, and takes effect
 *   immediately: the local collapsed/pinned sets are unioned with the backup's, persisted and
 *   reported to the caller (the ViewModel's two state flows). A failure before that point leaves
 *   them untouched;
 * - a read mark is written only into a row that exists and still has `lastReadAt == 0`; a row with
 *   a local timestamp keeps it and still counts as matched. A page is written the same way
 *   (`lastReadPage == 0`), and `totalPages` only when the backup has a positive one;
 * - a row the library does not have yet is staged in [pendingFile] — an app-private JSON file that
 *   carries the account ID, written through a temporary file and a rename. It is not a database
 *   table and not in the cache directory: clearing the cache must not drop it. The whole progress
 *   is staged before any row is written, so a failure part-way still keeps the rows it did not
 *   reach. For the backfill (`readPending`) a corrupt or unreadable file counts as none; export reads strictly through `pendingForExport` and rejects it;
 * - a new import's progress replaces the staging only when it carries rows; an empty section and a backup without progress never touch it;
 * - after a successful sync the same pass runs again and deletes exactly the matched keys. Only
 *   when nothing is left does the file go away; a sync that wrote some rows never empties it.
 *
 * Failures of this step are contained: [restore] reports [ReadingProgressRestoreReport.Failed] and
 * [restorePendingAfterSync] gives up silently, so a restore can never fail an import that already
 * wrote its configuration or a sync that already committed.
 */
class ReadingProgressRestore internal constructor(
    /** Staged rows, e.g. `filesDir/imported-reading-progress.json`. */
    private val pendingFile: File,
    private val currentUserId: () -> String?,
    private val library: ReadingProgressStore,
    private val groups: ReadingProgressGroups,
    /** Size seam for [pendingForExport]; production reads [File.length]. */
    private val stagedLength: (File) -> Long = { it.length() },
    /** Text seam for [pendingForExport]; production calls [File.readText]. */
    private val stagedText: (File) -> String = { it.readText() }
) {
    private val json = Json {
        ignoreUnknownKeys = true
    }

    /**
     * Restores [progress] from a backup whose `zotero.userId` is [backupUserId], right after the
     * import wrote the configuration.
     *
     * [onGroupsApplied] publishes the unioned group state to the ViewModel's flows; the preferences
     * have been written when it is called.
     */
    suspend fun restore(
        progress: ReadingProgressConfigBackup?,
        backupUserId: String?,
        onGroupsApplied: (collapsed: Set<String>, pinned: Set<String>) -> Unit = { _, _ -> }
    ): ReadingProgressRestoreReport {
        if (progress == null) {
            // Not even an older staging may be touched: this backup said nothing about progress.
            return ReadingProgressRestoreReport.NotIncluded
        }
        return try {
            if (!sameAccount(backupUserId, currentUserId())) {
                ReadingProgressRestoreReport.ForeignAccount
            } else {
                val wanted = wantedRows(backupUserId.orEmpty().trim(), progress)
                // An empty progress section carries no rows and must not erase an earlier staging:
                // apply only its sidebar group state and leave the staged file untouched.
                if (wanted.items.isEmpty() && wanted.attachments.isEmpty()) {
                    applyGroups(progress, onGroupsApplied)
                    return ReadingProgressRestoreReport.Applied()
                }
                // Stage every row before the library is touched. A write that fails part-way then
                // still leaves the rows it never reached in the file, and the next sync matches
                // the already written ones against the library instead of applying them twice.
                // The groups are applied last, once every row is written or staged: a failure in
                // either step then leaves them untouched, so no failure leaves the sidebar
                // changed while the import says the progress was not restored. On success they
                // still take effect immediately, before the result reaches the screen.
                writePending(wanted)
                val remaining = applyRows(wanted)
                writePending(remaining)
                applyGroups(progress, onGroupsApplied)
                ReadingProgressRestoreReport.Applied(
                    pendingItems = remaining.items.size,
                    pendingAttachments = remaining.attachments.size
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ReadingProgressRestoreReport.Failed
        }
    }

    /**
     * Second pass, at the successful end of a sync: writes the staged rows the sync just added into
     * the library and keeps the ones it did not add for the next sync.
     */
    suspend fun restorePendingAfterSync() {
        val pending = readPending() ?: return
        try {
            if (!sameAccount(pending.userId, currentUserId())) {
                // The account changed after the import: these rows belong to a library this device
                // no longer has, and nothing may write them into the current one.
                deletePending()
                return
            }
            val remaining = applyRows(pending)
            if (remaining.items.isEmpty() && remaining.attachments.isEmpty()) {
                deletePending()
            } else {
                writePending(remaining)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Best effort: the run this follows has committed, and the rows that are still staged
            // are picked up by the next successful sync.
        }
    }

    /**
     * Deletes the staged rows. Best effort only: the account check before every use is what keeps
     * a staging from being applied to another account.
     */
    fun discardPending(): CleanupStepOutcome = deletePending()

    /**
     * The staged rows an export may carry: read strictly and only for the configured account.
     * Absence, a blank owner or another account is null; anything that exists but cannot be
     * trusted throws [StagedProgressReadException]. Read-only; ignores the `.tmp` sibling.
     */
    fun pendingForExport(): ReadingProgressConfigBackup? {
        if (!pendingFile.exists()) return null
        if (!pendingFile.isFile) {
            throw StagedProgressReadException(StagedProgressReadFailure.NOT_REGULAR_FILE)
        }
        val length = try {
            stagedLength(pendingFile)
        } catch (e: Exception) {
            throw StagedProgressReadException(StagedProgressReadFailure.UNREADABLE, e)
        }
        if (length > ConfigBackupManager.MAX_BACKUP_BYTES.toLong()) {
            throw StagedProgressReadException(StagedProgressReadFailure.TOO_LARGE)
        }
        val text = try {
            stagedText(pendingFile)
        } catch (e: Exception) {
            throw StagedProgressReadException(StagedProgressReadFailure.UNREADABLE, e)
        }
        val pending = try {
            json.decodeFromString<PendingReadingProgress>(text)
        } catch (e: Exception) {
            throw StagedProgressReadException(StagedProgressReadFailure.MALFORMED, e)
        }
        // Blank owners and another account are both "not ours": ignore, never fail, never delete.
        if (!sameAccount(pending.userId, currentUserId())) return null
        return validatedExportRows(pending)
    }

    private fun validatedExportRows(pending: PendingReadingProgress): ReadingProgressConfigBackup {
        val itemKeys = HashSet<String>()
        val itemsValid = pending.items.all { item ->
            item.k.isNotBlank() && item.t > 0L && itemKeys.add(item.k)
        }
        val attachmentKeys = HashSet<String>()
        val attachmentsValid = pending.attachments.all { attachment ->
            attachment.k.isNotBlank() &&
                attachment.p > 0 &&
                attachment.n >= 0 &&
                attachmentKeys.add(attachment.k)
        }
        if (!itemsValid || !attachmentsValid) {
            throw StagedProgressReadException(StagedProgressReadFailure.INVALID_ROWS)
        }
        return ReadingProgressConfigBackup(
            items = pending.items.sortedBy { it.k },
            attachments = pending.attachments.sortedBy { it.k }
        )
    }

    suspend fun exportProgress(
        items: suspend () -> List<ReadingProgressItemRow>,
        attachments: suspend () -> List<ReadingProgressAttachmentRow>,
        collapsedCollectionKeys: Set<String>,
        pinnedCollectionKeys: Set<String>
    ): ReadingProgressConfigBackup {
        // Read the staging first: the sync backfill writes library rows before shrinking or
        // deleting the file, so this order cannot miss a row moving from staging into the library.
        val pending = pendingForExport()
        return ConfigBackupManager.mergeReadingProgress(
            items = items(),
            attachments = attachments(),
            collapsedCollectionKeys = collapsedCollectionKeys,
            pinnedCollectionKeys = pinnedCollectionKeys,
            pending = pending
        )
    }

    private fun sameAccount(backupUserId: String?, currentUserId: String?): Boolean =
        sameReadingProgressAccount(backupUserId, currentUserId)

    private fun applyGroups(
        progress: ReadingProgressConfigBackup,
        onGroupsApplied: (collapsed: Set<String>, pinned: Set<String>) -> Unit
    ) {
        val collapsed = groups.collapsed() + progress.collapsedCollectionKeys.filter { it.isNotBlank() }
        val pinned = groups.pinned() + progress.pinnedCollectionKeys.filter { it.isNotBlank() }
        groups.save(collapsed, pinned)
        onGroupsApplied(collapsed, pinned)
    }

    /** The backup's rows, filtered to the keys the staging format can carry. */
    private fun wantedRows(userId: String, progress: ReadingProgressConfigBackup): PendingReadingProgress =
        PendingReadingProgress(
            userId = userId,
            items = progress.items.filter { it.k.isNotBlank() }.distinctBy { it.k },
            attachments = progress.attachments.filter { it.k.isNotBlank() }.distinctBy { it.k }
        )

    /** Writes what the library already has and returns the rows it does not have (still staged). */
    private suspend fun applyRows(wanted: PendingReadingProgress): PendingReadingProgress {
        val localItems = library.itemRows(wanted.items.map { it.k })
        val remainingItems = wanted.items.filter { item ->
            val local = localItems[item.k] ?: return@filter true
            // The local progress wins; a row that already has one is matched all the same.
            if (local.lastReadAt == 0L) library.writeItem(item)
            false
        }

        val localAttachments = library.attachmentRows(wanted.attachments.map { it.k })
        val remainingAttachments = wanted.attachments.filter { attachment ->
            val local = localAttachments[attachment.k] ?: return@filter true
            if (local.lastReadPage == 0) library.writeAttachment(attachment)
            false
        }

        return wanted.copy(items = remainingItems, attachments = remainingAttachments)
    }

    private fun readPending(): PendingReadingProgress? {
        if (!pendingFile.isFile) return null
        // A damaged or unreadable file is the same as no staging: nothing to restore, no crash.
        return runCatching {
            json.decodeFromString<PendingReadingProgress>(pendingFile.readText())
        }.getOrNull()?.takeIf { it.userId.isNotBlank() }
    }

    private fun writePending(pending: PendingReadingProgress) {
        if (pending.items.isEmpty() && pending.attachments.isEmpty()) {
            deletePending()
            return
        }
        val bytes = json.encodeToString(pending).toByteArray(Charsets.UTF_8)
        val parent = pendingFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        // Write beside the target and rename, so a crash mid-write cannot leave half a JSON file
        // that the next use would read as corrupt.
        val temp = File(parent, "${pendingFile.name}.tmp")
        FileOutputStream(temp).use { stream ->
            stream.write(bytes)
            stream.flush()
            runCatching { stream.fd.sync() }
        }
        val moved = temp.renameTo(pendingFile) || run {
            pendingFile.delete()
            temp.renameTo(pendingFile)
        }
        if (!moved) {
            temp.delete()
            throw IOException("could not replace the staged reading progress")
        }
    }

    private fun deletePending(): CleanupStepOutcome {
        val main = deleteFileOutcome(pendingFile)
        val temp = pendingFile.parentFile?.let { deleteFileOutcome(File(it, "${pendingFile.name}.tmp")) } ?: CleanupStepOutcome.AlreadyClean
        return when {
            main is CleanupStepOutcome.Failed -> main
            temp is CleanupStepOutcome.Failed -> temp
            main is CleanupStepOutcome.Completed || temp is CleanupStepOutcome.Completed -> CleanupStepOutcome.Completed
            else -> CleanupStepOutcome.AlreadyClean
        }
    }
    private fun deleteFileOutcome(file: File): CleanupStepOutcome = try {
        if (!file.exists() && !Files.isSymbolicLink(file.toPath())) CleanupStepOutcome.AlreadyClean
        else if (file.delete() || !file.exists()) CleanupStepOutcome.Completed
        else CleanupStepOutcome.Failed(CleanupFailureReason.DELETE_FAILED)
    } catch (ce: CancellationException) { throw ce } catch (e: Error) { throw e } catch (_: Throwable) {
        CleanupStepOutcome.Failed(CleanupFailureReason.IO_ERROR)
    }

    @Serializable
    private data class PendingReadingProgress(
        val userId: String,
        val items: List<ReadingProgressItem> = emptyList(),
        val attachments: List<ReadingProgressAttachment> = emptyList()
    )

    companion object {
        /** Name of the staged-progress file inside the app's private files directory. */
        const val PENDING_FILE_NAME = "imported-reading-progress.json"
    }
}

/**
 * The application's restore owner together with the two callbacks the sync repository wires to
 * it: a successful sync runs the after-sync backfill, and an account switch clears the PDF cache
 * and drops the staging that described the library that just went.
 */
internal class ReadingProgressRestoreWiring(
    val restore: ReadingProgressRestore,
    val onSyncCompleted: suspend () -> Unit,
    val onAccountSwitched: suspend () -> AccountSwitchCleanupReport
)

/**
 * Builds the application-owned restore with the staging file under [filesDir] (private app state,
 * not a cache the OS may clear), and wires the sync-completion and account-switch callbacks.
 */
internal fun readingProgressWiring(
    filesDir: File,
    currentUserId: () -> String?,
    library: ReadingProgressStore,
    groups: ReadingProgressGroups,
    clearPdfCache: suspend () -> PdfCacheClearReport
): ReadingProgressRestoreWiring {
    val restore = ReadingProgressRestore(
        pendingFile = File(filesDir, ReadingProgressRestore.PENDING_FILE_NAME),
        currentUserId = currentUserId,
        library = library,
        groups = groups
    )
    return ReadingProgressRestoreWiring(
        restore = restore,
        onSyncCompleted = { restore.restorePendingAfterSync() },
        onAccountSwitched = {
            val pdf = runCleanupStep { clearPdfCache().toCleanupStepOutcome() }
            // The staging describes rows of the library that just went; attempt it even after PDF failure.
            val staged = runCleanupStep { restore.discardPending() }
            AccountSwitchCleanupReport(pdfCache = pdf, stagedProgress = staged)
        }
    )
}

/**
 * Whether [payload]'s progress would be restored for the account the import leaves configured: an
 * import that brings a Key writes `zotero.userId`, one that does not keeps the current account.
 *
 * Only used to keep the account-switch confirmation from listing progress the account rule would
 * refuse; [ReadingProgressRestore.restore] decides again, against the live account.
 */
internal fun readingProgressAppliesToAccount(
    payload: ConfigBackupPayload,
    currentUserId: String?
): Boolean {
    val owner = payload.zotero?.userId?.trim().orEmpty()
    if (owner.isEmpty()) return false
    val accountAfterImport = if (!payload.zotero?.apiKey.isNullOrBlank()) {
        owner
    } else {
        currentUserId?.trim().orEmpty()
    }
    return owner == accountAfterImport
}

/** The trimmed-ID comparison every use of a backup's progress makes. */
private fun sameReadingProgressAccount(backupUserId: String?, currentUserId: String?): Boolean {
    val owner = backupUserId?.trim().orEmpty()
    return owner.isNotEmpty() && owner == currentUserId?.trim().orEmpty()
}

/** The Room-backed [ReadingProgressStore] used by the app. */
internal class LibraryDaoReadingProgressStore(private val dao: LibraryDao) : ReadingProgressStore {
    override suspend fun itemRows(keys: List<String>): Map<String, ReadingProgressItemRow> =
        dao.getItemsWithReadState(keys).associateBy { it.key }

    override suspend fun attachmentRows(keys: List<String>): Map<String, ReadingProgressAttachmentRow> =
        dao.getAttachmentPageStates(keys).associateBy { it.key }

    override suspend fun writeItem(item: ReadingProgressItem) {
        dao.applyImportedItemProgress(item.k, item.r, item.t)
    }

    override suspend fun writeAttachment(attachment: ReadingProgressAttachment) {
        dao.applyImportedAttachmentProgress(attachment.k, attachment.p, attachment.n)
    }
}
