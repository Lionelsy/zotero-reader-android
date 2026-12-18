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

/**
 * Stops only the blocking download owned by [request] and schedules the offline-truth refresh
 * after that operation stops. No request means nothing to cancel and nothing to refresh.
 */
internal fun cancelOwnedReaderRequestDownload(
    request: ReaderRequestCoordinator.Request?,
    ownerJobFor: (ReaderRequestCoordinator.Request) -> Job?,
    files: OneDriveFileService,
    refreshAfterAbort: (Job?, String) -> Unit
) {
    if (request == null) return
    val ownerJob = ownerJobFor(request)
    cancelOwnedDownloadOperation(
        files = files,
        attachmentKey = request.attachmentKey,
        ownerJob = ownerJob
    )
    refreshAfterAbort(ownerJob, request.attachmentKey)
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

internal suspend fun completeUnverifiedLocalCopyOpen(
    openUnverified: suspend () -> Result<File>,
    isStaleEpoch: () -> Boolean,
    readerCoordinator: ReaderRequestCoordinator,
    request: ReaderRequestCoordinator.Request,
    publishOpened: suspend (File) -> Unit,
    reportFailure: (Throwable) -> Unit
) {
    val result = openUnverified()
    result.onSuccess { file ->
        if (!isStaleEpoch() && readerCoordinator.isCurrent(request)) {
            publishOpened(file)
        }
    }.onFailure { error ->
        if (error !is CancellationException &&
            !isStaleEpoch() &&
            readerCoordinator.isCurrent(request)
        ) {
            reportFailure(error)
        }
    }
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

/**
 * Whether the reader open for [attachmentKey] should start a new request. A request already in
 * flight for the same attachment answers the repeat: it only refines where the open lands.
 */
internal fun openReaderRequestUnlessInFlight(
    readerCoordinator: ReaderRequestCoordinator,
    attachmentKey: String,
    activeOpenLandingPages: Map<String, OpenLandingPage>,
    initialPageOverride: Int?,
    beginRequest: () -> ReaderRequestCoordinator.Request
): ReaderRequestCoordinator.Request? {
    if (readerCoordinator.inFlightFor(attachmentKey) != null) {
        activeOpenLandingPages[attachmentKey]?.refine(initialPageOverride)
        return null
    }
    return beginRequest()
}

/**
 * Begins a reader request while aborting only the superseded request's owned download operation,
 * never whole-key cancelling the target. Runs [refreshAfterAbort] with the superseded request's
 * owner job so offline truth is re-probed after that operation stops.
 */
internal fun abortSupersededReaderRequest(
    readerCoordinator: ReaderRequestCoordinator,
    kind: Kind,
    attachmentKey: String,
    activeOpenAttachmentJobs: Map<String, Job>,
    activePdfSwitchJob: Job?,
    files: OneDriveFileService,
    refreshAfterAbort: (Job?, String) -> Unit,
    beforeBegin: () -> Unit = {}
): ReaderRequestCoordinator.Request = beginReaderRequestWithAbort(
    readerCoordinator = readerCoordinator,
    kind = kind,
    attachmentKey = attachmentKey,
    cancelPreviousDownload = { previous ->
        val ownerJob = ownerJobForReaderRequest(
            request = previous,
            activeOpenAttachmentJobs = activeOpenAttachmentJobs,
            activePdfSwitchJob = activePdfSwitchJob
        )
        cancelOwnedDownloadOperation(
            files = files,
            attachmentKey = previous.attachmentKey,
            ownerJob = ownerJob
        )
        refreshAfterAbort(ownerJob, previous.attachmentKey)
    },
    beforeBegin = beforeBegin
)

/**
 * Ends only the open request this ViewModel started for [attachmentKey]. A switch request in
 * flight for the same attachment belongs to another owner and is left untouched; with no open
 * job nothing is finished or removed.
 */
internal fun endCancelledOpenRequest(
    attachmentKey: String,
    openJob: Job?,
    readerCoordinator: ReaderRequestCoordinator,
    activeOpenAttachmentJobs: MutableMap<String, Job>,
    activeOpenLandingPages: MutableMap<String, OpenLandingPage>
) {
    if (openJob == null) return
    readerCoordinator.inFlightFor(attachmentKey)
        ?.takeIf { it.kind == Kind.OPEN }
        ?.let { readerCoordinator.finish(it) }
    activeOpenAttachmentJobs.remove(attachmentKey)
    activeOpenLandingPages.remove(attachmentKey)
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
    if (clearingAllData) {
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

/** Owns the opening `items.lastReadAt` write and the debounced reading-session coalescer. */
internal class ReaderReadTimestampOwner(
    private val coalescer: LastReadAtWriteCoalescer,
    private val clock: () -> Long,
    private val markItemRead: suspend (itemKey: String, isRead: Boolean, lastReadAt: Long) -> Unit,
    private val updateAttachmentLastOpened: suspend (attachmentKey: String, lastReadAt: Long) -> Unit
) {
    /** Writes the item's read mark and the attachment's open stamp with one captured timestamp. */
    suspend fun stampOpenAndMarkAttachment(itemKey: String, attachmentKey: String) {
        val now = clock()
        markItemRead(itemKey, true, now)
        updateAttachmentLastOpened(attachmentKey, now)
    }

    fun onOpened(itemKey: String) = coalescer.onOpened(itemKey)

    fun onPageSettled(itemKey: String) = coalescer.onPageSettled(itemKey)

    fun onLeft(itemKey: String? = null) = coalescer.onLeft(itemKey)

    fun cancel() = coalescer.cancel()
}
