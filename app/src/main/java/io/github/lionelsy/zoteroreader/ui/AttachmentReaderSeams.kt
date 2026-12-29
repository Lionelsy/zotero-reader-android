package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.LastReadAtWriteCoalescer
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorCopyMismatchException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReport
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import io.github.lionelsy.zoteroreader.ui.pdf.PdfSwitchPagePlan
import io.github.lionelsy.zoteroreader.ui.pdf.pdfSessionAfterPageReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Reader-switch fast path: reuse an app-private cache file only through the full cache-reuse
 * contract, and fall through to the ordinary open path when resolution throws. A cancellation is
 * not folded into that fall-through.
 */
internal suspend fun resolveSwitchReusableCache(
    files: OneDriveFileService,
    target: AttachmentEntity,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO
): File? = withContext(ioDispatcher) {
    try {
        (files as? OneDriveFileManager)?.resolveReusableCachedFile(target)
    } catch (ce: CancellationException) {
        throw ce
    } catch (_: Throwable) {
        null
    }
}

internal fun switchSourcePageWriteName(sourceAttachmentKey: String): String =
    "pdf-switch-progress:$sourceAttachmentKey"

internal data class SwitchSourcePageWritePlan(
    val writerName: String,
    val sourcePageIndex: Int,
    val targetLastReadPage: Int,
    val shouldWrite: Boolean
)

internal fun planSwitchSourcePageWrite(
    sourceAttachmentKey: String,
    sourceLastReadPage: Int,
    targetPageIndex: Int,
    staleClearEpoch: Boolean,
    requestIsCurrent: Boolean
): SwitchSourcePageWritePlan = SwitchSourcePageWritePlan(
    writerName = switchSourcePageWriteName(sourceAttachmentKey),
    sourcePageIndex = sourceLastReadPage.coerceAtLeast(0),
    targetLastReadPage = targetPageIndex.coerceAtLeast(0),
    shouldWrite = shouldStartSwitchSourcePageWrite(staleClearEpoch, requestIsCurrent)
)

internal fun shouldStartSwitchSourcePageWrite(
    staleClearEpoch: Boolean,
    requestIsCurrent: Boolean
): Boolean = !staleClearEpoch && requestIsCurrent

/** Publishes switch progress only while [request] still owns the switch; returns whether it ran. */
internal fun publishOwnedPdfSwitchProgress(
    readerCoordinator: ReaderRequestCoordinator,
    request: ReaderRequestCoordinator.Request,
    targetAttachmentKey: String,
    publish: () -> Unit
): Boolean {
    if (!readerCoordinator.publishProgress(request, targetAttachmentKey)) return false
    publish()
    return true
}

/** Clears switch progress only while [request] still owns it; returns whether it ran. */
internal fun clearOwnedPdfSwitchProgress(
    readerCoordinator: ReaderRequestCoordinator,
    request: ReaderRequestCoordinator.Request,
    clear: () -> Unit
): Boolean {
    if (!readerCoordinator.clearProgress(request)) return false
    clear()
    return true
}

/** Which PDF sources are usable for the current probed local-folder status. */
internal data class PdfSourceReadiness(
    val localFolderReady: Boolean,
    val isOneDriveReady: Boolean
)

internal fun resolvePdfSourceReadiness(
    signedIn: Boolean,
    hasOneDriveToken: Boolean,
    localFolderStatus: LocalMirrorStatus
): PdfSourceReadiness {
    val localFolderReady = localFolderStatus.isAccessible
    return PdfSourceReadiness(
        localFolderReady = localFolderReady,
        isOneDriveReady = signedIn || hasOneDriveToken || localFolderReady
    )
}

/** Local-source failure copy: always points at the folder, never at OneDrive sign-in. */
internal fun localFolderUnavailableMessage(
    status: LocalMirrorStatus,
    strings: AppStrings
): String = when (status) {
    is LocalMirrorStatus.SafPermissionRevoked ->
        strings.format(
            R.string.viewmodel_local_folder_permission_revoked,
            status.displayLabel
        )
    is LocalMirrorStatus.SafUnavailable ->
        strings.format(
            R.string.viewmodel_local_folder_unavailable,
            status.displayLabel
        )
    is LocalMirrorStatus.DirectUnreadable ->
        strings.format(
            R.string.viewmodel_local_folder_direct_unreadable,
            status.path
        )
    LocalMirrorStatus.Checking ->
        strings[R.string.viewmodel_local_folder_checking]
    else ->
        strings[R.string.viewmodel_local_folder_temporarily_unavailable]
}

/** Attachment and parent-item keys backed by a probed readable file. */
internal data class OfflineTruthKeys(
    val attachmentKeys: Set<String>,
    val itemKeys: Set<String>
)

internal suspend fun offlineTruthKeySets(
    rows: List<AttachmentEntity>,
    cachedStates: List<DownloadState.Cached>,
    rowReadable: (AttachmentEntity) -> Boolean,
    cachedFileReadable: (DownloadState.Cached) -> Boolean,
    parentItemKeyFor: suspend (String) -> String?
): OfflineTruthKeys {
    val readableRows = rows.filter(rowReadable)
    val readableStates = cachedStates.filter(cachedFileReadable)
    val attachments = HashSet<String>()
    readableRows.mapTo(attachments) { it.key }
    readableStates.mapTo(attachments) { it.attachmentKey }
    val items = HashSet<String>()
    readableRows.forEach { row -> row.parentItemKey?.let(items::add) }
    for (state in readableStates) {
        val parent = parentItemKeyFor(state.attachmentKey)
        if (parent != null) items.add(parent)
    }
    return OfflineTruthKeys(
        attachmentKeys = attachments,
        itemKeys = items
    )
}

/**
 * Reports a finished prefetch run: a successful report is summarized into the snackbar and
 * triggers the cache/offline refreshes; a failure is reported only when it is not a stale-epoch
 * or cancellation result.
 */
internal suspend fun completePrefetchRun(
    collectionName: String,
    result: Result<PrefetchReport>,
    isStaleEpoch: () -> Boolean,
    strings: AppStrings,
    emitSnackbar: (String) -> Unit,
    onSuccess: () -> Unit,
    onFailure: (String, Throwable) -> Unit
) {
    if (isStaleEpoch()) return
    result.onSuccess { report ->
        if (isStaleEpoch()) return@onSuccess
        emitSnackbar(prefetchSummary(collectionName, report, strings))
        onSuccess()
    }.onFailure { error ->
        if (error !is CancellationException && !isStaleEpoch()) {
            onFailure(strings[R.string.viewmodel_prefetch_failed], error)
        }
    }
}

/**
 * Whether the captured source page may still be persisted. A live session on the same source
 * with a newer page wins; a committed switch (live session on another key, or closed) still gets
 * the captured source page written.
 */
internal fun shouldPersistCapturedSourcePage(
    liveAttachmentKey: String?,
    liveLastReadPage: Int?,
    sourceAttachmentKey: String,
    capturedSourcePageIndex: Int
): Boolean {
    if (liveAttachmentKey == null || liveLastReadPage == null) return true
    if (liveAttachmentKey != sourceAttachmentKey) return true
    return liveLastReadPage.coerceAtLeast(0) == capturedSourcePageIndex
}

/**
 * Configured-source redownload with its OneDrive and local-mirror capabilities injected. The
 * source-selection rule lives in [redownloadAttachmentFromSources].
 */
internal suspend fun redownloadAttachmentFromConfiguredSources(
    attachment: AttachmentEntity,
    oneDriveSource: Boolean,
    localSource: Boolean,
    redownloadFromOneDrive: suspend (AttachmentEntity) -> Result<File>,
    ensureLocalMirror: suspend (AttachmentEntity) -> Result<File>,
    strings: AppStrings
): RedownloadSourceOutcome = redownloadAttachmentFromSources(
    attachment = attachment,
    oneDriveSource = oneDriveSource,
    localSource = localSource,
    redownloadFromOneDrive = redownloadFromOneDrive,
    ensureLocalMirror = ensureLocalMirror,
    strings = strings
)

internal enum class AttachmentResolutionEntry {
    PRIMARY_READER_OPEN,
    EXTERNAL,
    IN_READER_SWITCH
}

internal fun surfacesLocalCopyMismatchOnOpen(entry: AttachmentResolutionEntry): Boolean =
    entry == AttachmentResolutionEntry.PRIMARY_READER_OPEN

/**
 * Resolves an attachment the way the caller's entry point expects: the reader's primary open asks
 * the manager to surface a local-copy checksum mismatch, while external open and in-reader switch
 * keep the cache-or-Graph fallback. Folder-only setups stay on the local mirror and never call
 * Graph.
 */
internal suspend fun resolveAttachmentForEntry(
    entry: AttachmentResolutionEntry,
    files: OneDriveFileService,
    localOnly: Boolean,
    attachment: AttachmentEntity,
    localOnlyFailure: () -> Throwable
): Result<File> {
    val manager = files as? OneDriveFileManager
    if (localOnly) {
        return manager?.ensureLocalMirrorAttachment(attachment)
            ?: Result.failure(localOnlyFailure())
    }
    return if (surfacesLocalCopyMismatchOnOpen(entry) && manager != null) {
        manager.ensureCachedAttachmentForReader(attachment)
    } else {
        files.ensureCachedAttachment(attachment)
    }
}

internal fun localCopyMismatchPromptForFailure(
    error: Throwable,
    attachment: AttachmentEntity,
    item: ItemEntity,
    allPdfAttachments: List<AttachmentEntity>,
    initialPageOverride: Int?,
    hasOneDriveSource: Boolean
): LocalCopyMismatchPrompt? = if (error is LocalMirrorCopyMismatchException) {
    LocalCopyMismatchPrompt(
        attachment = attachment,
        item = item,
        allPdfAttachments = allPdfAttachments,
        initialPageOverride = initialPageOverride,
        hasOneDriveSource = hasOneDriveSource
    )
} else {
    null
}

internal fun consumeLocalCopyMismatchPrompt(
    promptState: MutableStateFlow<LocalCopyMismatchPrompt?>
): LocalCopyMismatchPrompt? {
    val prompt = promptState.value ?: return null
    promptState.value = null
    return prompt
}

internal fun clearLocalCopyMismatchPrompt(
    promptState: MutableStateFlow<LocalCopyMismatchPrompt?>
) {
    promptState.value = null
}

internal fun mismatchRedownloadFailurePrefix(sourceLabel: String, strings: AppStrings): String =
    strings.format(R.string.viewmodel_attachment_reload_failed, sourceLabel)

internal fun offlineTruthProbeIsCurrent(probeId: Long, currentProbeId: Long): Boolean =
    currentProbeId == probeId

internal fun shouldClearStaleCachePointer(
    currentLocalCachePath: String?,
    stalePath: String?,
    currentRowOffline: Boolean
): Boolean {
    if (stalePath == null) return false
    if (currentLocalCachePath != stalePath) return false
    return !currentRowOffline
}

internal data class PdfPageProgressWrite(
    val attachmentKey: String,
    val lastReadPage: Int,
    val totalPages: Int
)

internal data class PdfPageChangePlan(
    val proceed: Boolean,
    val updatedSession: PdfDocumentSession?,
    val pauseItemKey: String?,
    val progressWrite: PdfPageProgressWrite?
)

internal fun planPdfPageChange(
    session: PdfDocumentSession?,
    attachmentKey: String,
    pageIndex: Int,
    totalPages: Int,
    clearingAllData: Boolean
): PdfPageChangePlan {
    if (clearingAllData || session == null) {
        return PdfPageChangePlan(
            proceed = false,
            updatedSession = null,
            pauseItemKey = null,
            progressWrite = null
        )
    }
    val updated = pdfSessionAfterPageReport(
        session = session,
        attachmentKey = attachmentKey,
        pageIndex = pageIndex,
        totalPages = totalPages
    )
    return PdfPageChangePlan(
        proceed = true,
        updatedSession = updated,
        pauseItemKey = updated?.itemKey,
        progressWrite = PdfPageProgressWrite(
            attachmentKey = attachmentKey,
            lastReadPage = pageIndex.coerceAtLeast(0),
            totalPages = totalPages
        )
    )
}

/** Owns cache-access stamps separately from verified open/leave `items.lastReadAt` writes. */
internal class ReaderReadTimestampOwner(
    private val coalescer: LastReadAtWriteCoalescer,
    private val clock: () -> Long,
    private val markItemRead: suspend (itemKey: String, isRead: Boolean, lastReadAt: Long) -> Unit,
    private val updateAttachmentLastOpened: suspend (attachmentKey: String, lastReadAt: Long) -> Unit
) {
    /** LRU metadata only: touches `attachments.lastOpenedAt`, never the read mark. */
    suspend fun stampCacheAccess(attachmentKey: String) {
        val now = clock()
        updateAttachmentLastOpened(attachmentKey, now)
    }
    /** Verified open: writes the item read mark with one captured timestamp. */
    suspend fun markItemReadOnOpen(itemKey: String) {
        val now = clock()
        markItemRead(itemKey, true, now)
    }
    fun onOpened(itemKey: String) = coalescer.onOpened(itemKey)
    fun onPageSettled(itemKey: String) = coalescer.onPageSettled(itemKey)
    fun onLeft(itemKey: String? = null) = coalescer.onLeft(itemKey)
    fun cancel() = coalescer.cancel()
}

/** What a reader open wants to show once the file is there, and how its failure is surfaced. */
internal data class PdfOpenIntent(
    val item: ItemEntity,
    val attachment: AttachmentEntity,
    val allPdfAttachments: List<AttachmentEntity>,
    /** Where the reader lands; null means the attachment's last read page. */
    val initialPage: Int? = null,
    /** Only a plain reader open turns a checksum contradiction into the copy-mismatch dialog. */
    val surfaceLocalCopyMismatch: Boolean = true,
    /**
     * Reports a failure instead of the default (dialog or snackbar); the copy-mismatch dialog's
     * "重新下载" names the source it tried, which only its own resolver knows.
     */
    val reportFailure: ((Throwable) -> Unit)? = null
)

/** One in-reader attachment switch: where the reader is now and where the target should open. */
internal data class PdfSwitchIntent(
    val target: AttachmentEntity,
    val targetPageIndex: Int,
    val sourceSession: PdfDocumentSession,
    val pagePlan: PdfSwitchPagePlan,
    val targetPageIsExplicit: Boolean = false
)

/** What [PdfFileTaskCoordinator.requestOpen] did with a tap. */
internal enum class PdfOpenRequest { REFINED, REBOUND, STARTED }

/**
 * Resolves the file of one attachment (may download). [entry] says how a local copy that
 * contradicts Zotero's checksum is treated: asked about, or passed over for OneDrive's.
 */
internal typealias PdfFileResolver =
    suspend (attachment: AttachmentEntity, entry: AttachmentResolutionEntry) -> Result<File>

/**
 * Android-free task host: everything a file task needs that touches the database, the file
 * service or the UI state. [MainViewModel] implements it; a JVM test records the calls.
 */
internal interface PdfFileTaskHost {
    suspend fun resolve(attachment: AttachmentEntity, entry: AttachmentResolutionEntry): Result<File>

    fun currentEpoch(): Long

    fun isStaleEpoch(startedEpoch: Long): Boolean

    /**
     * Publishes the session of a reader open; false when the intent stopped being current, or a
     * clear started, on the way. [landingPage] is read once the hops to the IO dispatcher are
     * done, not before: a "定位" that arrives in the meantime is where the reader lands.
     */
    suspend fun publishOpen(
        request: ReaderRequestCoordinator.Request,
        intent: PdfOpenIntent,
        startedEpoch: Long,
        file: File,
        landingPage: () -> Int?
    ): Boolean

    /** Shows an open failure the way [PdfOpenIntent] asks: the copy-mismatch dialog, or a snackbar. */
    fun reportOpenFailure(
        request: ReaderRequestCoordinator.Request,
        intent: PdfOpenIntent,
        error: Throwable,
        landingPage: Int?
    )

    suspend fun latestAttachment(attachment: AttachmentEntity): AttachmentEntity

    /** The target's verified cached copy, when there is one; the switch then needs no download. */
    suspend fun reusableCachedFile(attachment: AttachmentEntity): File?

    /**
     * Commits the switched session; false when the intent stopped being current, a clear started,
     * or the reader no longer shows the source.
     */
    suspend fun commitSwitch(
        request: ReaderRequestCoordinator.Request,
        intent: PdfSwitchIntent,
        startedEpoch: Long,
        file: File
    ): Boolean

    fun publishSwitchProgress(request: ReaderRequestCoordinator.Request, intent: PdfSwitchIntent)

    fun clearSwitchProgress(request: ReaderRequestCoordinator.Request)

    fun reportSwitchFailure(
        request: ReaderRequestCoordinator.Request,
        intent: PdfSwitchIntent,
        error: Throwable
    )

    /**
     * A task settled with no intent waiting for its file, whether it succeeded or not: nothing is
     * opened or reported, and the offline state is brought up to date.
     */
    fun onDetachedResult(attachmentKey: String, result: Result<File>)

    /**
     * Stops the transfer for [attachmentKey] that [job] owns ([job] null: whichever is on the
     * wire), then re-probes the offline state once it has stopped.
     */
    fun cancelTask(job: Job?, attachmentKey: String)
}

/**
 * One file task per attachment, decoupled from the single open intent that may use its result.
 *
 * A download lives as long as it takes. Opening another PDF, closing the reader or switching
 * attachments only moves the intent ([ReaderRequestCoordinator] holds it); nothing here cancels a
 * task except an explicit [cancel]. The task that finishes while the intent is elsewhere settles
 * quietly (the file stays cached), and a tap on a PDF that is still downloading rebinds that task
 * instead of starting the download over. Main dispatcher only, like [ReaderRequestCoordinator].
 *
 * Every task gets its file the way a reader open does, so a local copy that contradicts Zotero's
 * checksum comes back as a question for whoever is waiting. A reader switch never asks that
 * question: handed it, the task takes OneDrive's copy instead. The download therefore means the
 * same whoever started it, and either kind of intent may take it over without starting over.
 *
 * A result counts only while its task is still registered: one from a task that was stopped or
 * replaced on purpose, or that outlived a wipe of the library, is dropped without a word.
 */
internal class PdfFileTaskCoordinator(
    private val readerCoordinator: ReaderRequestCoordinator,
    private val host: PdfFileTaskHost,
    private val clearEpoch: () -> Long,
    private val isStaleEpoch: (Long) -> Boolean,
    private val launch: (name: String, attachmentKey: String, block: suspend () -> Unit) -> Job,
    private val taskJobs: MutableMap<String, Job>,
    /** Runs when a new intent supersedes the old one: stale switch overlays and dialogs go. */
    private val onNewIntent: () -> Unit
) {
    /** One in-flight resolve/download and the intent it is answering right now. */
    private class Task(
        val attachment: AttachmentEntity,
        val startedEpoch: Long,
        /** Replaces [host]'s resolve (the copy-mismatch dialog's answers name their own source). */
        val resolver: PdfFileResolver? = null
    ) {
        @Volatile
        var job: Job? = null

        /** Id of the intent (if any) waiting for this task's file. */
        var servedRequestId: Long = -1L
        var open: PdfOpenIntent? = null
        var switch: PdfSwitchIntent? = null

        /** Where the reader lands when an open takes this file; a later "定位" moves it. */
        var landing: OpenLandingPage = OpenLandingPage(null)
    }

    private val tasks = HashMap<String, Task>()

    /** Keys with a task still running, downloads in the background included. */
    val liveTaskKeys: Set<String>
        get() = tasks.filterValues { it.job?.isActive == true }.keys.toSet()

    /**
     * Opens [intent.attachment]. The PDF already has the intent: the tap only refines where the
     * reader lands. It is downloading without the intent (the user looked at another PDF): the
     * intent moves back to that download, which is not restarted. Otherwise a download starts.
     */
    fun requestOpen(intent: PdfOpenIntent): PdfOpenRequest {
        val key = intent.attachment.key
        val task = tasks[key]
        if (readerCoordinator.inFlightFor(key)?.kind == Kind.OPEN && task != null && task.job?.isActive == true) {
            task.landing.refine(intent.initialPage)
            task.open = intent
            return PdfOpenRequest.REFINED
        }
        return beginOpen(intent, resolver = null)
    }

    /**
     * The copy-mismatch dialog's answers: the file comes from [resolver], whatever the entry would
     * have resolved. The user has just decided about this very attachment, so a task still running
     * for it is replaced rather than adopted.
     */
    fun requestOpenWith(intent: PdfOpenIntent, resolver: PdfFileResolver) {
        val key = intent.attachment.key
        tasks[key]?.takeIf { it.job?.isActive == true }?.let { cancel(key) }
        beginOpen(intent, resolver)
    }

    private fun beginOpen(intent: PdfOpenIntent, resolver: PdfFileResolver?): PdfOpenRequest {
        val key = intent.attachment.key
        onNewIntent()
        val request = readerCoordinator.begin(Kind.OPEN, key)
        val task = tasks[key]
        if (task != null && canTakeAnIntent(task)) {
            task.servedRequestId = request.id
            task.open = intent
            // This tap says where the reader lands. A page named by an intent that is gone (a
            // switch's page, an earlier locate) is not carried over.
            task.landing = OpenLandingPage(intent.initialPage)
            return PdfOpenRequest.REBOUND
        }
        startTask(
            request = request,
            name = "pdf-open:$key",
            attachment = intent.attachment,
            open = intent,
            switch = null,
            initialPage = intent.initialPage,
            resolver = resolver
        )
        return PdfOpenRequest.STARTED
    }

    /**
     * Switches the reader to [intent.target]; false when that switch is already on its way. A
     * download an earlier open started for the same PDF is adopted: the file goes to the switch
     * when it arrives, and the overlay shows at once.
     */
    fun requestSwitch(intent: PdfSwitchIntent): Boolean {
        val key = intent.target.key
        if (readerCoordinator.inFlightFor(key)?.kind == Kind.SWITCH) return false
        onNewIntent()
        val request = readerCoordinator.begin(Kind.SWITCH, key)
        val task = tasks[key]
        if (task != null && canTakeAnIntent(task)) {
            task.servedRequestId = request.id
            task.switch = intent
            host.publishSwitchProgress(request, intent)
            return true
        }
        startTask(
            request = request,
            name = "pdf-switch:$key",
            attachment = intent.target,
            open = null,
            switch = intent,
            initialPage = intent.targetPageIndex,
            resolver = null
        )
        return true
    }

    /**
     * The one way a download stops: the user asked for it. Ends the intent for [attachmentKey] at
     * once (a tap right after is a real new open), then stops that task's coroutine and transfer.
     * Tasks for other attachments are not touched. Returns whether a task of ours was stopped.
     */
    fun cancel(attachmentKey: String): Boolean {
        val task = tasks[attachmentKey]
        val job = task?.job
        if (task == null || job == null || !job.isActive) {
            // No task of ours, but a prefetch or an external open may hold the key's transfer.
            host.cancelTask(null, attachmentKey)
            // A switch waiting on such a transfer is over all the same, or it would keep blocking
            // the next switch to the same PDF.
            readerCoordinator.inFlightFor(attachmentKey)
                ?.takeIf { it.kind == Kind.SWITCH }
                ?.let { request ->
                    host.clearSwitchProgress(request)
                    readerCoordinator.finish(request)
                }
            return false
        }
        tasks.remove(attachmentKey)
        if (taskJobs[attachmentKey] === job) taskJobs.remove(attachmentKey)
        // A cancelled switch takes its overlay with it, while the request can still clear it.
        ownedIntent(task)?.takeIf { it.kind == Kind.SWITCH }?.let { host.clearSwitchProgress(it) }
        finishServedIntent(task)
        host.cancelTask(job, attachmentKey)
        return true
    }

    /**
     * The reader closed: no intent is left, so a download that finishes later settles as a cached
     * copy. The tasks themselves keep running.
     */
    fun withdrawAll() {
        readerCoordinator.reset()
    }

    /** A task that may take an intent: still running, and not left over from before a wipe. */
    private fun canTakeAnIntent(task: Task): Boolean =
        task.job?.isActive == true && !isStaleEpoch(task.startedEpoch)

    private fun startTask(
        request: ReaderRequestCoordinator.Request,
        name: String,
        attachment: AttachmentEntity,
        open: PdfOpenIntent?,
        switch: PdfSwitchIntent?,
        initialPage: Int?,
        resolver: PdfFileResolver?
    ) {
        val task = Task(
            attachment = attachment,
            startedEpoch = clearEpoch(),
            resolver = resolver
        )
        task.servedRequestId = request.id
        task.open = open
        task.switch = switch
        task.landing = OpenLandingPage(initialPage)
        tasks[attachment.key] = task
        val job = launch(name, attachment.key) { runTask(task) }
        task.job = job
        taskJobs[attachment.key] = job
        job.invokeOnCompletion { if (taskJobs[attachment.key] === job) taskJobs.remove(attachment.key) }
    }

    private suspend fun runTask(task: Task) {
        try {
            val result = when {
                task.resolver != null -> task.resolver.invoke(task.attachment, AttachmentResolutionEntry.PRIMARY_READER_OPEN)
                task.switch != null -> resolveForSwitch(task)
                else -> host.resolve(task.attachment, AttachmentResolutionEntry.PRIMARY_READER_OPEN)
            }
            deliver(task, result)
        } finally {
            finish(task)
        }
    }

    /**
     * A task launched by a switch: the verified cache answers first (no download, no overlay),
     * then the overlay goes up, then the download. The cache is read even for a switch that was
     * superseded on the way: the file is what matters, the intent is decided at delivery.
     */
    private suspend fun resolveForSwitch(task: Task): Result<File> {
        val switch = task.switch
            ?: return host.resolve(task.attachment, AttachmentResolutionEntry.PRIMARY_READER_OPEN)
        val latestTarget = host.latestAttachment(switch.target)
        host.reusableCachedFile(latestTarget)?.let { return Result.success(it) }
        // The row read suspends: by now a later switch may own the task, and the overlay is its.
        val waiting = task.switch ?: switch
        ownedIntent(task)?.let { request -> host.publishSwitchProgress(request, waiting) }
        return host.resolve(latestTarget, AttachmentResolutionEntry.PRIMARY_READER_OPEN)
    }

    /**
     * Hands the file to whichever intent is waiting for it right now. The intent may change while
     * a delivery is under way (a switch can take over an open that is already between its IO
     * hops), so a delivery that lost its intent is tried once more before the result settles.
     */
    private suspend fun deliver(task: Task, result: Result<File>) {
        if (!resultStillCounts(task)) return
        repeat(2) {
            val focus = ownedIntent(task) ?: return settleDetached(task, result)
            val consumed = when (focus.kind) {
                Kind.OPEN -> deliverOpen(task, focus, result)
                Kind.SWITCH -> deliverSwitch(task, focus, result)
            }
            if (consumed) return
            if (!resultStillCounts(task)) return
        }
        settleDetached(task, result)
    }

    /** A stopped or replaced task says nothing, nor does a result that outlived a wipe. */
    private fun resultStillCounts(task: Task): Boolean =
        tasks[task.attachment.key] === task && !isStaleEpoch(task.startedEpoch)

    private suspend fun deliverOpen(
        task: Task,
        request: ReaderRequestCoordinator.Request,
        result: Result<File>
    ): Boolean {
        val intent = task.open ?: return false
        val error = result.exceptionOrNull()
        return when {
            error == null -> host.publishOpen(
                request,
                intent,
                task.startedEpoch,
                result.getOrThrow()
            ) { task.landing.page }
            // A stopped download (the user's cancel, a cache wipe) reports nothing.
            error is CancellationException -> true
            else -> {
                host.reportOpenFailure(request, intent, error, task.landing.page)
                true
            }
        }
    }

    private suspend fun deliverSwitch(
        task: Task,
        request: ReaderRequestCoordinator.Request,
        result: Result<File>
    ): Boolean {
        val intent = task.switch ?: return false
        var outcome = result
        if (outcome.exceptionOrNull() is LocalMirrorCopyMismatchException && task.resolver == null) {
            // The task asked the checksum question because an open would have. The switch does
            // not ask: it takes OneDrive's copy.
            outcome = host.resolve(
                host.latestAttachment(intent.target),
                AttachmentResolutionEntry.IN_READER_SWITCH
            )
        }
        val error = outcome.exceptionOrNull()
        if (error == null) {
            return host.commitSwitch(request, intent, task.startedEpoch, outcome.getOrThrow())
        }
        if (error is CancellationException) {
            // Stopped from elsewhere than the overlay's own button (a cache wipe, this PDF's
            // cache removed): the overlay goes with the switch all the same.
            host.clearSwitchProgress(request)
            return true
        }
        // Only the switch that still owns the reader clears its own overlay and reports.
        afterSwitchDownloadReturns(
            isStaleEpoch = { isStaleEpoch(task.startedEpoch) },
            readerCoordinator = readerCoordinator,
            request = request,
            clearProgress = { host.clearSwitchProgress(request) }
        ) {
            host.reportSwitchFailure(request, intent, error)
        }
        return true
    }

    private fun settleDetached(task: Task, result: Result<File>) {
        host.onDetachedResult(task.attachment.key, result)
    }

    /** The intent currently waiting for this task's file, or null (moved to another PDF, or none). */
    private fun ownedIntent(task: Task): ReaderRequestCoordinator.Request? =
        readerCoordinator.currentRequest()
            ?.takeIf { it.id == task.servedRequestId && it.attachmentKey == task.attachment.key }

    private fun finish(task: Task) {
        if (tasks[task.attachment.key] === task) tasks.remove(task.attachment.key)
        finishServedIntent(task)
    }

    /** The intent this task answered is over with it; a newer intent for another task stays. */
    private fun finishServedIntent(task: Task) {
        val current = readerCoordinator.currentRequest() ?: return
        if (current.id == task.servedRequestId && current.attachmentKey == task.attachment.key) {
            readerCoordinator.finish(current)
        }
    }
}
