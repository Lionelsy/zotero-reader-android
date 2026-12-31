package io.github.lionelsy.zoteroreader.ui

import android.os.Looper
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.onedrive.DetachedDownloadFailurePublisher
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadQuiescer
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUnavailableException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.ui.pdf.AndroidPdfOpenVerifier
import io.github.lionelsy.zoteroreader.ui.pdf.PdfOpenVerifier
import io.github.lionelsy.zoteroreader.ui.pdf.PdfSwitchPagePlan
import io.github.lionelsy.zoteroreader.ui.pdf.openedPdfSession
import io.github.lionelsy.zoteroreader.ui.pdf.planPdfAttachmentSwitch
import io.github.lionelsy.zoteroreader.ui.pdf.switchedPdfSession
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocus
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Owns the built-in PDF reader session: opening and switching attachments, publishing a verified
 * session, page-change progress, reader preferences and the per-attachment file tasks. Every
 * dependency is a value, flow or lambda resolved by the ViewModel; the constructor touches no
 * preference, database, string resource or verifier, so deferred startup stays free of early
 * service reads.
 */
internal class PdfReaderSessionController(
    private val scope: CoroutineScope,
    private val safeHandler: CoroutineExceptionHandler,
    private val strings: () -> AppStrings,
    private val libraryDao: () -> LibraryDao,
    private val oneDriveFiles: () -> OneDriveFileService,
    private val prefs: () -> AppPreferences,
    private val settings: StateFlow<AppSettingsSnapshot>,
    private val localFolderStatus: StateFlow<LocalMirrorStatus>,
    private val readerCoordinator: ReaderRequestCoordinator,
    private val readTimestampOwner: ReaderReadTimestampOwner,
    private val pdfSession: MutableStateFlow<PdfDocumentSession?>,
    private val pdfSwitchProgress: MutableStateFlow<PdfSwitchProgress?>,
    private val failedPdfSwitchKeys: MutableStateFlow<Set<String>>,
    private val localCopyMismatchPrompt: MutableStateFlow<LocalCopyMismatchPrompt?>,
    private val selectedItemKey: StateFlow<String?>,
    private val selectedDetailLookup: StateFlow<DetailLookup<ItemCoreDetails, List<NoteSummaryRow>>>,
    private val activeOpenAttachmentJobs: MutableMap<String, Job>,
    private val isClearingAllData: StateFlow<Boolean>,
    private val libraryEpoch: () -> Long,
    private val isStaleClearEpoch: (Long) -> Boolean,
    private val launchWriter: (name: String, attachmentKey: String?, block: suspend () -> Unit) -> Job,
    private val emitSnackbar: (String) -> Unit,
    private val emitActionable: (message: String, actionLabel: String, action: () -> Unit) -> Unit,
    private val showAttachmentFailure: (String?, Throwable) -> Unit,
    private val showOneDriveNotReady: () -> Unit,
    private val dismissBatchConfirm: () -> Unit,
    private val rejectWhileBusy: () -> Boolean,
    private val applyContinueReadingRecord: (ContinueReadingSession) -> Unit,
    private val refreshCacheStats: () -> Unit,
    private val openSettingsFor: (SettingsFocus) -> Unit,
    private val hasOneDriveSource: () -> Boolean,
    private val hasLocalFolderSource: () -> Boolean,
    private val isAttachmentReallyOffline: (AttachmentEntity) -> Boolean,
    private val runtimeCoordinator: () -> PdfTransferCoordinator?,
    private val resolveViaCoordinator: suspend (
        AttachmentEntity,
        TransferKind,
        Boolean,
        suspend () -> Result<File>
    ) -> Result<File>,
    private val ensureLocalMirror: suspend (AttachmentEntity) -> Result<File>
) {
    /** Monotonic per-attempt generation for open/switch publication (main dispatcher only). */
    private val pdfSessionGenerations = PdfSessionGenerationSource()
    /** Real opening probe; lazy so deferred startup does not resolve app strings early. */
    private val pdfOpenVerifier: PdfOpenVerifier by lazy(LazyThreadSafetyMode.NONE) {
        AndroidPdfOpenVerifier(strings())
    }

    private val pdfProgressCoordinator = PdfReadingProgressCoordinator(clock = { System.currentTimeMillis() })
    private val pdfProgressWriter = PdfProgressSerialWriter(
        launch = { block -> launchClearableWriter(name = "pdf-progress-writer", block = block) },
        write = { w -> withContext(Dispatchers.IO) { if (!isStaleClearEpoch(w.libraryEpoch) && !isClearingAllData.value) libraryDao().updateReadProgress(w.attachmentKey, w.lastReadPage, w.totalPages, w.lastOpenedAt) } },
        isStale = { w -> isStaleClearEpoch(w.libraryEpoch) || isClearingAllData.value },
        onFailure = { error -> SafeCrashRecorder.recordNonFatal("pdf_progress_write", error) },
        onWriteFailed = { progress -> pdfProgressCoordinator.onProgressWriteFailed(progress) }
    )

    /**
     * Saved two-page-spread choice per item. The reader's `rememberSaveable` only survives while
     * that composition exists; closing the reader destroys it, so the host remembers the user's
     * pick and seeds the next session for the same item.
     */
    private val pdfTwoPageSpreadByItem = mutableMapOf<String, Boolean>()

    /**
     * One download per attachment, kept apart from the intent to open it (see
     * [PdfFileTaskCoordinator]). Opening another PDF, closing the reader or switching attachments
     * moves the intent only; a download ends when it finishes or when the user cancels it.
     */
    internal val pdfTasks = PdfFileTaskCoordinator(
        readerCoordinator = readerCoordinator,
        host = pdfFileTaskHost(),
        clearEpoch = { libraryEpoch() },
        isStaleEpoch = { epoch -> isStaleClearEpoch(epoch) },
        launch = { name, attachmentKey, block -> launchClearableWriter(name, attachmentKey, block) },
        taskJobs = activeOpenAttachmentJobs,
        onNewIntent = {
            // A newer intent supersedes the switch overlay and an unanswered mismatch question.
            pdfSwitchProgress.value = null
            localCopyMismatchPrompt.value = null
        }
    )

    private fun launchClearableWriter(
        name: String,
        attachmentKey: String? = null,
        block: suspend () -> Unit
    ): Job = launchWriter(name, attachmentKey, block)

    fun openAttachmentInReader(
        item: ItemEntity,
        attachment: AttachmentEntity,
        allPdfAttachments: List<AttachmentEntity>
    ) {
        // A detail callback captured before a selection change still carries the old item; the
        // reader must not open that item's PDF while another key is selected (or a query is in
        // flight). The gated detail pane normally prevents this, but click dispatch can race
        // recomposition on compact screens.
        runGatedDetailAction(
            targetKey = item.key,
            selectedKey = selectedItemKey.value,
            onRejected = { emitSnackbar(strings()[it]) }
        ) {
            openAttachmentInReader(item, attachment, allPdfAttachments, initialPageOverride = null)
        }
    }

    /**
     * Opens the PDF that owns [annotation] at the annotation's page. Called from the detail pane's
     * annotation cards.
     *
     * The annotation's `parentAttachmentKey` is authoritative: a deleted/missing/non-PDF parent
     * produces a "批注所属 PDF 不可用" message and opens nothing. Falling back to another PDF
     * would jump to a page number that belongs to a different document.
     */
    fun openAnnotationInPdf(annotation: AnnotationEntity, pageIndex: Int) {
        when (val result = resolveDetailAnnotationOpen<ItemCoreDetails>(
            selectedItemKey = selectedItemKey.value,
            detailLookup = selectedDetailLookup.value,
            annotation = annotation,
            pageIndex = pageIndex,
            coreItemKey = { it.item.key },
            corePdfAttachments = ::pdfAttachmentsForCore
        )) {
            is DetailAnnotationOpenResult.Open -> openAttachmentInReader(
                item = result.core.item,
                attachment = result.attachment,
                allPdfAttachments = result.allPdfAttachments,
                initialPageOverride = result.pageIndex
            )
            is DetailAnnotationOpenResult.Refused ->
                emitSnackbar(strings()[result.messageRes])
        }
    }

    internal fun pdfAttachmentsForCore(core: ItemCoreDetails): List<AttachmentEntity> =
        core.activeAttachments
            .map { it.attachment }
            .filter { it.isPdf() && !it.isDeleted }

    internal fun openAttachmentInReader(
        item: ItemEntity,
        attachment: AttachmentEntity,
        allPdfAttachments: List<AttachmentEntity>,
        initialPageOverride: Int?
    ) {
        if (rejectWhileBusy()) return
        dismissBatchConfirm()
        if (!isAttachmentReallyOffline(attachment) && !isAnyPdfSourceUsable()) {
            return
        }
        // A tap on a PDF that is still downloading never restarts it: the task coordinator only
        // refines where the reader lands, or moves the intent back to a download the user had left
        // for another PDF. The download itself is not the intent's to stop.
        pdfTasks.requestOpen(
            PdfOpenIntent(
                item = item,
                attachment = attachment,
                allPdfAttachments = allPdfAttachments,
                initialPage = initialPageOverride
            )
        )
    }

    /**
     * Publishes the reader session for a resolved [file], once [request] still owns the open and
     * no clear started meanwhile. Shared by an ordinary open, the copy-mismatch dialog's "仍打开"
     * and its "改从 OneDrive 重新下载", which differ only in how [file] was obtained. Returns
     * false, without touching anything, when the intent moved on or a clear started on the way.
     */
    private suspend fun publishOpenedPdfSession(
        request: ReaderRequestCoordinator.Request, startedEpoch: Long, item: ItemEntity,
        attachment: AttachmentEntity, allPdfAttachments: List<AttachmentEntity>, file: File, landingPage: () -> Int?
    ): Boolean {
        val attemptGeneration = pdfSessionGenerations.allocate()
        return publishOpenedPdfOutcome(
            publish = {
                publishPdfSessionAfterVerify(
                    readerCoordinator = readerCoordinator, request = request,
                    isStaleEpoch = { isStaleClearEpoch(startedEpoch) }, attemptGeneration = attemptGeneration,
                    currentSessionGeneration = pdfSessionGenerations::current,
                    refreshAttachment = { withContext(Dispatchers.IO) {
                        readTimestampOwner.stampCacheAccess(attachment.key) // LRU only, never marks read
                        libraryDao().getAttachmentByKey(attachment.key) ?: attachment } },
                    refreshAlternates = { withContext(Dispatchers.IO) {
                        libraryDao().getAttachmentsForItem(item.key).filter { it.isPdf() } }.ifEmpty { allPdfAttachments } },
                    verifyOpen = { pdfOpenVerifier.verify(file) },
                    clearProgress = { pdfSwitchProgress.value = null },
                    markFailedKey = { key -> failedPdfSwitchKeys.value = failedPdfSwitchKeys.value - key },
                    markReadOnOpen = { withContext(Dispatchers.IO) { readTimestampOwner.markItemReadOnOpen(item.key) } },
                    writeSession = { freshAttachment, refreshedAlternates, openVerified ->
                        val epoch = libraryEpoch()
                        val effectiveLanding = landingPage() ?: pdfProgressCoordinator.knownPageFor(freshAttachment.key, epoch)
                        val session = openedPdfSession(
                            item = item, attachment = freshAttachment, filePath = file.absolutePath,
                            alternateAttachments = pdfProgressCoordinator.withKnownPages(refreshedAlternates, epoch),
                            landingPage = effectiveLanding, showTwoPageSpread = pdfTwoPageSpreadByItem[item.key] == true,
                            sessionGeneration = attemptGeneration, openVerified = openVerified
                        )
                        if (openVerified) {
                            pdfProgressCoordinator.onSessionOpened(session, epoch).continueReading?.let(applyContinueReadingRecord)
                        } else {
                            val previous = pdfSession.value
                            if (previous != null && previous.openVerified) {
                                pdfProgressCoordinator.onSessionClosed(epoch, previous, isClearingAllData.value).also { closed ->
                                    closed.continueReading?.let(applyContinueReadingRecord)
                                    closed.roomWrite?.let(pdfProgressWriter::enqueue)
                                }
                            }
                        }
                        pdfSession.value = session
                    }
                )
            },
            onVerified = { readTimestampOwner.onOpened(item.key) },
            refreshCache = { refreshCacheStats() }
        )
    }

    /** What the file tasks of [pdfTasks] need from this ViewModel; every call is on the main thread. */
    private fun pdfFileTaskHost(): PdfFileTaskHost = object : PdfFileTaskHost {
        override suspend fun resolve(
            attachment: AttachmentEntity,
            entry: AttachmentResolutionEntry
        ): Result<File> = resolveAttachmentFile(attachment, entry)

        override fun currentEpoch(): Long = libraryEpoch()

        override fun isStaleEpoch(startedEpoch: Long): Boolean = isStaleClearEpoch(startedEpoch)

        override suspend fun publishOpen(
            request: ReaderRequestCoordinator.Request,
            intent: PdfOpenIntent,
            startedEpoch: Long,
            file: File,
            landingPage: () -> Int?
        ): Boolean = publishOpenedPdfSession(
            request = request,
            startedEpoch = startedEpoch,
            item = intent.item,
            attachment = intent.attachment,
            allPdfAttachments = intent.allPdfAttachments,
            file = file,
            landingPage = landingPage
        )

        override fun reportOpenFailure(
            request: ReaderRequestCoordinator.Request,
            intent: PdfOpenIntent,
            error: Throwable,
            landingPage: Int?
        ) {
            intent.reportFailure?.let { report ->
                report(error)
                return
            }
            val prompt = if (intent.surfaceLocalCopyMismatch) {
                localCopyMismatchPromptForFailure(
                    error = error,
                    attachment = intent.attachment,
                    item = intent.item,
                    allPdfAttachments = intent.allPdfAttachments,
                    initialPageOverride = landingPage,
                    hasOneDriveSource = hasOneDriveSource()
                )
            } else {
                null
            }
            if (prompt != null) {
                // The local folder holds a copy, but not the recorded one. Ask before
                // either reading those bytes or downloading over the local source.
                localCopyMismatchPrompt.value = prompt
            } else {
                showAttachmentFailure(null, error)
            }
        }

        override suspend fun latestAttachment(attachment: AttachmentEntity): AttachmentEntity =
            withContext(Dispatchers.IO) {
                libraryDao().getAttachmentByKey(attachment.key) ?: attachment
            }

        override suspend fun reusableCachedFile(attachment: AttachmentEntity): File? =
            resolveSwitchReusableCache(files = oneDriveFiles(), target = attachment)

        override suspend fun commitSwitch(request: ReaderRequestCoordinator.Request, intent: PdfSwitchIntent, startedEpoch: Long, file: File): Boolean {
            if (isStaleClearEpoch(startedEpoch)) return false
            val freshTarget = withContext(Dispatchers.IO) { libraryDao().getAttachmentByKey(intent.target.key) ?: intent.target }
            if (isStaleClearEpoch(startedEpoch) || !readerCoordinator.isCurrent(request)) return false
            val pagePlan = intent.pagePlan.copy(targetInitialPage = resolvePdfSwitchTargetPage(
                targetPageIsExplicit = intent.targetPageIsExplicit, requestedPageIndex = intent.targetPageIndex,
                coordinatorKnownPage = pdfProgressCoordinator.knownPageFor(freshTarget.key, libraryEpoch()),
                freshRoomPage = freshTarget.lastReadPage
            ))
            return when (val outcome = commitSwitchedPdfSession(request, intent.sourceSession, freshTarget, file, pagePlan, startedEpoch)) {
                is PdfSwitchCommitOutcome.Committed -> {
                    failedPdfSwitchKeys.value = failedPdfSwitchKeys.value - freshTarget.key
                    readTimestampOwner.onOpened(intent.sourceSession.itemKey)
                    refreshCacheStats(); true
                }
                is PdfSwitchCommitOutcome.VerificationFailed -> {
                    clearSwitchProgress(request); reportSwitchFailure(request, intent, outcome.error); true
                }
                PdfSwitchCommitOutcome.Abandoned -> false
            }
        }

        override fun publishSwitchProgress(
            request: ReaderRequestCoordinator.Request,
            intent: PdfSwitchIntent
        ) {
            this@PdfReaderSessionController.publishSwitchProgress(
                request,
                intent.target,
                intent.targetPageIndex
            )
        }

        override fun clearSwitchProgress(request: ReaderRequestCoordinator.Request) {
            this@PdfReaderSessionController.clearSwitchProgress(request)
        }

        override fun reportSwitchFailure(
            request: ReaderRequestCoordinator.Request,
            intent: PdfSwitchIntent,
            error: Throwable
        ) {
            failedPdfSwitchKeys.value = failedPdfSwitchKeys.value + intent.target.key
            showAttachmentFailure(
                strings()[R.string.viewmodel_attachment_switch_failed],
                error
            )
        }

        override fun onDetachedResult(attachmentKey: String, result: Result<File>) {
            // The file (or its failure) is back on the library's radar: sizes, badges and the
            // offline lists catch up. Nothing is opened and nothing is reported.
            refreshCacheStats()
            val error = result.exceptionOrNull() ?: return
            if (error is CancellationException) return
            // The transfer already published `Failed` for its own failures; a local copy that
            // contradicts Zotero's checksum is the exception (a focused open turns it into a
            // dialog), so that one is put on the card here.
            if (oneDriveFiles().downloadStates.value[attachmentKey] !is DownloadState.Failed) {
                (oneDriveFiles() as? DetachedDownloadFailurePublisher)
                    ?.publishDetachedFailure(attachmentKey, error)
            }
        }

        override fun cancelTask(job: Job?, attachmentKey: String) {
            val coordinator = runtimeCoordinator()
            if (coordinator != null) {
                // The physical transfer lives in the application scope, not in the waiter job.
                coordinator.cancelActiveForKey(attachmentKey, TransferCancelReason.USER)
                job?.cancel()
                // Wait on the underlying file operation rather than the cancelled waiter coroutine.
                scheduleOfflineTruthRefresh(null, attachmentKey)
                return
            }
            job?.cancel()
            // Only this task's owned operation (or, with no task, the transfer currently on the
            // wire) stops; another operation queued for the same attachment keeps running.
            cancelOwnedDownloadOperation(
                files = oneDriveFiles(),
                attachmentKey = attachmentKey,
                ownerJob = job
            )
            scheduleOfflineTruthRefresh(job, attachmentKey)
        }
    }

    /**
     * "仍打开" on the copy-mismatch dialog: opens the local file despite Zotero's checksum.
     *
     * The copy comes from [OneDriveFileManager.openUnverifiedLocalCopy] and lives outside
     * `files/pdf_cache/`; it is not cache state, so the attachment row, the offline list and the
     * LRU order stay untouched. The file is published through the same request/clear-epoch gates
     * as an ordinary open, so a superseded open or a clear-all still wins.
     */
    fun openUnverifiedLocalCopyAnyway() {
        val prompt = consumeLocalCopyMismatchPrompt(localCopyMismatchPrompt) ?: return
        if (rejectWhileBusy()) return
        val manager = oneDriveFiles() as? OneDriveFileManager
        if (manager == null) {
            showAttachmentFailure(
                null,
                LocalMirrorUnavailableException(
                    settings.value.localStorageMirrorPath,
                    strings()
                )
            )
            return
        }
        pdfTasks.requestOpenWith(
            intent = PdfOpenIntent(
                item = prompt.item,
                attachment = prompt.attachment,
                allPdfAttachments = prompt.allPdfAttachments,
                initialPage = prompt.initialPageOverride,
                // These bytes were read on purpose, despite the checksum; a failure is a message.
                surfaceLocalCopyMismatch = false
            ),
            resolver = { target, _ ->
                resolveViaCoordinator(target, TransferKind.READER_OPEN, false) {
                    manager.openUnverifiedLocalCopy(target)
                }
            }
        )
    }

    /**
     * "改从 OneDrive 重新下载" on the copy-mismatch dialog. Downloads the attachment through the
     * configured sources and, on success, opens the target PDF directly through the reader's own
     * request and clear-epoch gates instead of only showing the reloaded hint. Failure keeps the
     * reload-failure report; cancelling the download neither opens the PDF nor reports a failure.
     */
    fun redownloadLocalCopyMismatch() {
        val prompt = consumeLocalCopyMismatchPrompt(localCopyMismatchPrompt) ?: return
        if (rejectWhileBusy()) return
        val oneDriveSource = hasOneDriveSource()
        val localSource = hasLocalFolderSource()
        if (!oneDriveSource && !localSource) {
            if (settings.value.localStorageMirrorPath.isNotBlank()) {
                showLocalFolderUnavailable(localFolderStatus.value)
            } else {
                showOneDriveNotReady()
            }
            return
        }
        // The failure message names the source that was tried, which only the resolver learns.
        var triedSource: String? = null
        pdfTasks.requestOpenWith(
            intent = PdfOpenIntent(
                item = prompt.item,
                attachment = prompt.attachment,
                allPdfAttachments = prompt.allPdfAttachments,
                initialPage = prompt.initialPageOverride,
                surfaceLocalCopyMismatch = false,
                reportFailure = { error ->
                    showAttachmentFailure(
                        mismatchRedownloadFailurePrefix(
                            triedSource ?: "OneDrive",
                            strings()
                        ),
                        error
                    )
                }
            ),
            resolver = { target, _ ->
                resolveViaCoordinator(target, TransferKind.REDOWNLOAD, true) {
                    redownloadAttachmentFromConfiguredSources(
                        attachment = target,
                        oneDriveSource = oneDriveSource,
                        localSource = localSource,
                        redownloadFromOneDrive = { oneDriveFiles().redownloadAttachment(it) },
                        ensureLocalMirror = { target -> ensureLocalMirror(target) },
                        strings = strings()
                    ).let { outcome ->
                        triedSource = outcome.sourceLabel
                        outcome.result
                    }
                }
            }
        )
    }

    fun dismissLocalCopyMismatch() {
        clearLocalCopyMismatchPrompt(localCopyMismatchPrompt)
    }

    /**
     * Gate for every PDF action: either a real offline copy exists, a probed local folder is
     * readable, or OneDrive is configured. A revoked SAF grant must never be treated as "configured"
     * (that would route the action to Graph or show a misleading "not configured" hint).
     */
    internal fun isAnyPdfSourceUsable(): Boolean {
        if (hasOneDriveSource()) return true
        val status = localFolderStatus.value
        if (status.isAccessible) return true
        if (settings.value.localStorageMirrorPath.isNotBlank()) {
            showLocalFolderUnavailable(status)
        } else {
            showOneDriveNotReady()
        }
        return false
    }

    /** Recomputes cache statistics and offline truth now and once more after the cancelled
     * download stops (commit-window cancel: post-stop probe turns the badge offline). */
    internal fun scheduleOfflineTruthRefresh(ownerJob: Job?, attachmentKey: String?) {
        refreshCacheStats()
        scheduleOfflineTruthRefreshAfterStops(ownerJob, attachmentKey)
    }

    /** Post-stop half: waits for [ownerJob]/quiesce then requests exactly one combined refresh. */
    internal fun scheduleOfflineTruthRefreshAfterStops(ownerJob: Job?, attachmentKey: String?) {
        scope.launch(safeHandler) {
            refreshOfflineTruthAfterDownloadStops(
                ownerJob = ownerJob, quiescer = oneDriveFiles() as? DownloadQuiescer,
                attachmentKey = attachmentKey
            ) { refreshCacheStats() }
        }
    }

    /** Publishes the overlay only when [request] still owns the switch. */
    private fun publishSwitchProgress(
        request: ReaderRequestCoordinator.Request,
        target: AttachmentEntity,
        targetPageIndex: Int
    ) {
        publishOwnedPdfSwitchProgress(readerCoordinator, request, target.key) {
            pdfSwitchProgress.value = PdfSwitchProgress(
                targetAttachment = target,
                targetPageIndex = targetPageIndex,
                fromLocalFolder = hasLocalFolderSource()
            )
        }
    }

    /** Clears the overlay only when [request] still owns it (a superseded request is a no-op). */
    private fun clearSwitchProgress(request: ReaderRequestCoordinator.Request) {
        clearOwnedPdfSwitchProgress(readerCoordinator, request) {
            pdfSwitchProgress.value = null
        }
    }

    /**
     * Resolves the attachment from the source the user actually configured. A folder-only setup
     * (no OneDrive token/account) must never fall through to a Graph download.
     *
     * [reportLocalCopyMismatch] is set only by the reader's primary open, which turns a
     * [LocalMirrorCopyMismatchException] into the "仍打开" / "改从 OneDrive 重新下载" dialog. The
     * external-reader and in-reader-switch entry points keep their previous behavior: a copy that
     * contradicts Zotero's checksum is ignored and the verified cache or Graph serves the file.
     */
    internal suspend fun resolveAttachmentFile(
        attachment: AttachmentEntity,
        entry: AttachmentResolutionEntry = AttachmentResolutionEntry.EXTERNAL
    ): Result<File> {
        val localOnly = prefetchLocalOnly(hasOneDriveSource(), hasLocalFolderSource())
        val resolver: suspend () -> Result<File> = {
            resolveAttachmentForEntry(
                entry = entry,
                files = oneDriveFiles(),
                localOnly = localOnly,
                attachment = attachment,
                localOnlyFailure = {
                    LocalMirrorUnavailableException(settings.value.localStorageMirrorPath, strings())
                }
            )
        }
        val kind = when (entry) {
            AttachmentResolutionEntry.PRIMARY_READER_OPEN,
            AttachmentResolutionEntry.IN_READER_SWITCH -> TransferKind.READER_OPEN
            AttachmentResolutionEntry.EXTERNAL -> TransferKind.EXTERNAL_OPEN
        }
        return resolveViaCoordinator(attachment, kind, false, resolver)
    }

    /** Local-source failure copy: always points at the folder, never at OneDrive sign-in. */
    internal fun showLocalFolderUnavailable(status: LocalMirrorStatus) {
        emitActionable(
            localFolderUnavailableMessage(status, strings()),
            strings()[R.string.viewmodel_action_open_settings],
            { openSettingsFor(SettingsFocus.ONEDRIVE) }
        )
    }

    /**
     * Switches the reader to [targetAttachment], opening it on [targetPageIndex].
     *
     * The parameter is the *target* page only. The previous attachment's saved page is taken from
     * the live session (`activeAttachment.lastReadPage`, kept current by [onPdfPageChanged]), so
     * annotation jumps can open a sibling PDF at the annotation's exact page without overwriting
     * the page the user was reading with the annotation's page number.
     *
     * The download the switch needs is a file task like any other: when an earlier open already
     * started it, the switch adopts that download instead of starting it over.
     */
    fun switchPdfAttachmentInReader(targetAttachment: AttachmentEntity, targetPageIndex: Int) =
        switchPdfAttachmentInReaderInternal(targetAttachment, targetPageIndex, targetPageIsExplicit = false)
    fun switchPdfAttachmentInReaderToPage(targetAttachment: AttachmentEntity, pageIndex: Int) =
        switchPdfAttachmentInReaderInternal(targetAttachment, pageIndex, targetPageIsExplicit = true)
    private fun switchPdfAttachmentInReaderInternal(
        targetAttachment: AttachmentEntity, targetPageIndex: Int, targetPageIsExplicit: Boolean
    ) {
        if (rejectWhileBusy()) return
        val currentSession = pdfSession.value ?: return
        if (currentSession.activeAttachment.key == targetAttachment.key) return
        if (readerCoordinator.inFlightFor(targetAttachment.key)?.kind == ReaderRequestCoordinator.Kind.SWITCH) return
        failedPdfSwitchKeys.value = failedPdfSwitchKeys.value - targetAttachment.key
        val startedEpoch = libraryEpoch()
        val sourcePageIndex = pdfProgressCoordinator.activePageFor(currentSession)
        val effectiveTargetPage = resolvePdfSwitchTargetPage(targetPageIsExplicit, targetPageIndex,
            pdfProgressCoordinator.knownPageFor(targetAttachment.key, startedEpoch), targetAttachment.lastReadPage)
        val prevAttachment = currentSession.activeAttachment.copy(lastReadPage = sourcePageIndex)
        val pagePlan = planPdfAttachmentSwitch(prevAttachment, effectiveTargetPage)
        pdfTasks.requestSwitch(PdfSwitchIntent(targetAttachment, effectiveTargetPage, currentSession, pagePlan, targetPageIsExplicit))
        pdfProgressCoordinator.onSwitchSourceCaptured(startedEpoch, isClearingAllData.value, currentSession.sessionGeneration,
            prevAttachment.key, sourcePageIndex, prevAttachment.totalPages).roomWrite?.let(pdfProgressWriter::enqueue)
    }

    /**
     * Commits the switched session only if [request] is still current and the reader still shows
     * the same source attachment. Uses the latest session snapshot (so `showSplitNotes` toggled
     * during the download is preserved) and never resurrects a session after the reader closed.
     */
    private suspend fun commitSwitchedPdfSession(
        request: ReaderRequestCoordinator.Request, sourceSession: PdfDocumentSession,
        targetAttachment: AttachmentEntity, file: File, pagePlan: PdfSwitchPagePlan, startedEpoch: Long
    ): PdfSwitchCommitOutcome {
        val attemptGeneration = pdfSessionGenerations.allocate()
        return commitSwitchedSessionAfterVerify(
            readerCoordinator = readerCoordinator, request = request, sourceSession = sourceSession,
            attemptGeneration = attemptGeneration, isStaleEpoch = { isStaleClearEpoch(startedEpoch) },
            currentSessionGeneration = pdfSessionGenerations::current,
            refreshAlternates = { withContext(Dispatchers.IO) {
                libraryDao().updateAttachmentLastOpened(targetAttachment.key, System.currentTimeMillis())
                libraryDao().getAttachmentsForItem(sourceSession.itemKey).filter { it.isPdf() } }.ifEmpty { sourceSession.alternateAttachments } },
            verifyOpen = { pdfOpenVerifier.verify(file) }, readSession = { pdfSession.value },
            clearProgress = { clearSwitchProgress(request) },
            markReadOnOpen = { withContext(Dispatchers.IO) { readTimestampOwner.markItemReadOnOpen(sourceSession.itemKey) } },
            writeSession = { latestSession, refreshedAlternates ->
                val epoch = libraryEpoch()
                val session = switchedPdfSession(
                    latestSession = latestSession, targetAttachment = targetAttachment, filePath = file.absolutePath,
                    alternateAttachments = pdfProgressCoordinator.withKnownPages(refreshedAlternates, epoch), pagePlan = pagePlan
                ).copy(sessionGeneration = attemptGeneration, openVerified = true)
                pdfProgressCoordinator.onSessionOpened(session, epoch).continueReading?.let(applyContinueReadingRecord)
                pdfSession.value = session
            }
        )
    }

    fun cancelPdfAttachmentSwitch() {
        // Invalidate the attempt before cancelling anything: any late return from the download
        // sees a stale token, so it can neither publish the target session nor clear a newer
        // attempt's progress. Stopping the file task is what actually stops the blocking copy;
        // it is the user's explicit cancel, so this download ends here while every other goes on.
        readerCoordinator.currentRequest()
            ?.takeIf { it.kind == ReaderRequestCoordinator.Kind.SWITCH }
            ?.let { pdfTasks.cancel(it.attachmentKey) }
        pdfSwitchProgress.value = null
    }

    fun onPdfPageChanged(attachmentKey: String, pageIndex: Int, totalPages: Int) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onPdfPageChangedOnMain(attachmentKey, pageIndex, totalPages)
        } else {
            scope.launch(safeHandler) { onPdfPageChangedOnMain(attachmentKey, pageIndex, totalPages) }
        }
    }
    private fun onPdfPageChangedOnMain(attachmentKey: String, pageIndex: Int, totalPages: Int) {
        val generation = pdfProgressCoordinator.ownerGenerationFor(attachmentKey) ?: return
        onPdfPageChangedFromSessionOnMain(generation, attachmentKey, pageIndex, totalPages)
    }
    fun onPdfPageChangedFromSession(sessionGeneration: Long, attachmentKey: String, pageIndex: Int, totalPages: Int) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onPdfPageChangedFromSessionOnMain(sessionGeneration, attachmentKey, pageIndex, totalPages)
        } else {
            scope.launch(safeHandler) {
                onPdfPageChangedFromSessionOnMain(sessionGeneration, attachmentKey, pageIndex, totalPages)
            }
        }
    }
    private fun onPdfPageChangedFromSessionOnMain(sessionGeneration: Long, attachmentKey: String, pageIndex: Int, totalPages: Int) {
        val commit = pdfProgressCoordinator.onPageReported(libraryEpoch(), pdfSession.value, sessionGeneration,
            attachmentKey, pageIndex, totalPages, isClearingAllData.value)
        if (!commit.accepted) return
        commit.updatedSession?.let { updated -> if (pdfSession.value?.sessionGeneration == updated.sessionGeneration) pdfSession.value = updated }
        commit.settlePauseItemKey?.let { readTimestampOwner.onPageSettled(it) }
        commit.continueReading?.let(applyContinueReadingRecord)
        commit.roomWrite?.let(pdfProgressWriter::enqueue)
    }

    fun togglePdfNightInvert(enabled: Boolean) {
        if (rejectWhileBusy()) return
        prefs().pdfNightInvert = enabled
    }

    fun setPdfPaperTint(tint: PdfPaperTint) {
        if (rejectWhileBusy()) return
        prefs().pdfPaperTint = tint
    }

    fun setPdfKeepScreenOn(enabled: Boolean) {
        if (rejectWhileBusy()) return
        prefs().pdfKeepScreenOn = enabled
    }

    fun setPdfSmartFitEnabled(enabled: Boolean) {
        if (rejectWhileBusy()) return
        prefs().pdfSmartFitEnabled = enabled
    }

    fun togglePdfSplitNotes(enabled: Boolean) {
        val current = pdfSession.value ?: return
        pdfSession.value = current.copy(showSplitNotes = enabled)
    }

    fun togglePdfTwoPageSpread(enabled: Boolean) {
        val current = pdfSession.value ?: return
        pdfTwoPageSpreadByItem[current.itemKey] = enabled
        pdfSession.value = current.copy(showTwoPageSpread = enabled)
    }

    fun closePdfReader() {
        val closingSession = pdfSession.value
        val closingItemKey = closingSession?.itemKey
        if (closingSession != null) {
            val commit = pdfProgressCoordinator.onSessionClosed(libraryEpoch(), closingSession, isClearingAllData.value)
            commit.continueReading?.let(applyContinueReadingRecord)
            commit.roomWrite?.let(pdfProgressWriter::enqueue)
        }
        pdfTasks.withdrawAll(); pdfSwitchProgress.value = null; pdfSession.value = null; failedPdfSwitchKeys.value = emptySet()
        val verifiedItemKey = closingItemKey?.takeIf { closingSession?.openVerified == true }
        if (verifiedItemKey != null && !isClearingAllData.value) readTimestampOwner.onLeft(verifiedItemKey) else readTimestampOwner.cancel()
    }

    /** The existing ViewModel call sites keep their names and route through this controller. */
    internal fun resetProgress() {
        pdfProgressCoordinator.reset()
        pdfProgressWriter.reset()
    }

    /** Restores externally supplied progress after a config import and persists it. */
    internal fun onExternalProgressRestored() {
        pdfProgressCoordinator.onExternalProgressRestored()
        pdfProgressWriter.reset()
    }
}
