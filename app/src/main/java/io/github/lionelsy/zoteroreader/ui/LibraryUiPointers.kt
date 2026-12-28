package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.ClearAllStart
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Every UI value that points into the current library, plus the jobs and pending sync state that
 * belong to it. Both the account-switch reset and "clear all data" drop these so the two paths
 * stay in step; that includes the list's navigation filter, search term and sidebar tag filter,
 * which go back to All Items and empty strings. The OneDrive browser label is cleared only by
 * "clear all data", because a Zotero account switch does not end the Microsoft sign-in.
 *
 * Free of Android types, so a JVM test can drive both reset entry points and assert every pointer,
 * the prefetch cancellation and the preserved OneDrive label.
 */
internal class LibraryUiPointers(
    private val readerCoordinator: ReaderRequestCoordinator,
    private val cancelLastReadAtWrites: () -> Unit,
    private val cancelAttachmentDownload: (String) -> Unit,
    initialSortOrder: ItemSortOrder,
    persistSortOrder: (ItemSortOrder) -> Unit = {}
) {
    val pdfSession = MutableStateFlow<PdfDocumentSession?>(null)
    val pdfSwitchProgress = MutableStateFlow<PdfSwitchProgress?>(null)
    val failedPdfSwitchKeys = MutableStateFlow<Set<String>>(emptySet())
    val selectedItemKey = MutableStateFlow<String?>(null)

    /** The list view, search term and sidebar tag filter; both library resets restore defaults. */
    val navigationFilter = MutableStateFlow<NavigationFilter>(NavigationFilter.AllItems)
    val searchQuery = MutableStateFlow("")
    val tagFilterQuery = MutableStateFlow("")

    /**
     * Monotonic signal that a whole-library reset committed: advanced exactly once at the end of
     * [resetSelectionAndReaderSession] and [resetForClearAll]. Not saved across process death;
     * the UI keys its detail saved-state clean-up on a change of this value.
     */
    private val _resetGeneration = MutableStateFlow(0L)
    val resetGeneration: StateFlow<Long> = _resetGeneration.asStateFlow()
    val openNoteTarget = MutableStateFlow<NoteViewerTarget?>(null)
    val openNoteLoading = MutableStateFlow<NoteLoadingTarget?>(null)
    val prefetchState = MutableStateFlow<CollectionPrefetchState?>(null)
    val keyValidation = MutableStateFlow<ZoteroKeyValidationUiState>(ZoteroKeyValidationUiState.Idle)
    val localCopyMismatchPrompt = MutableStateFlow<LocalCopyMismatchPrompt?>(null)
    val oneDriveAuthBrowserLabel = MutableStateFlow<String?>(null)
    val sortOrderState = SortOrderState(initialSortOrder, persistSortOrder)
    val sortOrder: MutableStateFlow<ItemSortOrder> get() = sortOrderState.mutableState
    val listSelection = ListSelectionController()

    /** Hydrates the sort choice from persisted preferences without writing it back. */
    fun hydrateSortOrder(order: ItemSortOrder) {
        sortOrderState.hydrate(order)
    }

    /** Advances [resetGeneration] by exactly 1; called only at the end of a whole-library reset. */
    internal fun advanceResetGeneration() {
        _resetGeneration.update { it + 1L }
    }

    /** Restores the default view, search and tag filter; ordered like applyListSelectionState. */
    private fun resetListViewState() {
        searchQuery.value = ""
        navigationFilter.value = NavigationFilter.AllItems
        tagFilterQuery.value = ""
    }

    var activePrefetchJob: Job? = null

    /**
     * The job of every PDF file task in flight, by attachment key: downloads are not cancelled by
     * the next open, so several can run at once and both library resets have to stop them all.
     */
    val activeOpenAttachmentJobs = HashMap<String, Job>()
    var lastRequestedFullSync: Boolean? = null

    /**
     * Drops every pointer into the library for an account switch: the reader session, every
     * in-flight PDF download (open or switch, foreground or left in the background), the prefetch
     * (cancelled where it stands), pending pause writes, the selection and the failed-sync replay.
     * The OneDrive browser label stays.
     */
    fun resetSelectionAndReaderSession() {
        val request = readerCoordinator.reset()
        // No download may keep filling (or report on) rows that are about to go. Each one's
        // transfer is stopped by key as well: cancelling the job asks it to stop, the key cancel
        // also aborts a blocking read the coroutine cannot leave on its own.
        val downloadKeys = activeOpenAttachmentJobs.keys.toSet() + setOfNotNull(request?.attachmentKey)
        activeOpenAttachmentJobs.values.forEach { it.cancel() }
        activeOpenAttachmentJobs.clear()
        downloadKeys.forEach(cancelAttachmentDownload)
        // No offline-cache task may keep filling (or report on) a library that is about to go.
        activePrefetchJob?.cancel()
        activePrefetchJob = null
        prefetchState.value = null
        listSelection.reset()
        pdfSwitchProgress.value = null
        pdfSession.value = null
        failedPdfSwitchKeys.value = emptySet()
        // No reading session survives the wipe: drop a pending pause write instead of letting it
        // race the items/attachments delete.
        cancelLastReadAtWrites()
        resetListViewState()
        selectedItemKey.value = null
        openNoteTarget.value = null
        openNoteLoading.value = null
        localCopyMismatchPrompt.value = null
        // There is no failed attempt to replay after the library was wiped.
        lastRequestedFullSync = null
        // Advance only after every pointer has been dropped: the UI cleans its detail saved state
        // for the keys tracked before this reset.
        advanceResetGeneration()
    }

    /**
     * Drops every UI pointer for "clear all data". Writers were stopped and joined before this
     * runs, so only the handle cleanup is separate ([forgetStoppedWriters]); the clearing-specific
     * state (pending Key state, browser label, sort order) goes too.
     */
    fun resetForClearAll() {
        pdfSession.value = null
        readerCoordinator.reset()
        // Drop a pending pause write instead of letting it race the items/attachments delete.
        cancelLastReadAtWrites()
        pdfSwitchProgress.value = null
        failedPdfSwitchKeys.value = emptySet()
        prefetchState.value = null
        listSelection.reset()
        keyValidation.value = ZoteroKeyValidationUiState.Idle
        localCopyMismatchPrompt.value = null
        oneDriveAuthBrowserLabel.value = null
        resetListViewState()
        selectedItemKey.value = null
        openNoteTarget.value = null
        openNoteLoading.value = null
        // The order preference is wiped with the library; do not keep a choice on screen that the
        // next process will not have.
        sortOrderState.resetForClearAll()
        // There is no failed attempt to replay after the library was wiped.
        lastRequestedFullSync = null
        advanceResetGeneration()
    }

    /** The writers joined by "clear all data" are over for good: drop their handles. */
    fun forgetStoppedWriters() {
        activePrefetchJob = null
        activeOpenAttachmentJobs.clear()
    }
}

/**
 * The ViewModel's side of "clear all data": the wipe belongs to the application-scoped owner, and
 * this class only hands over the ViewModel's own writer stopper and resets UI state after the
 * owner has answered. It keeps no clearing flag of its own ([isClearingAllData] is the owner's
 * flow) and no credential wipe: the one credential wipe lives in `runClearAllWipe`. It also
 * mirrors the owner's `pendingNoteUnresolved` and `startupResumeResult` flows, so the ViewModel
 * can show the persistent warning when a start-up resume was refused without an outcome.
 */
internal class ClearAllHandoff(
    private val owner: ClearAllDataOwner? = null,
    private val clearableWriters: ClearAllWriters,
    private val cancelDownload: (String) -> Unit,
    private val onWritersStopped: (List<String>) -> Unit,
    private val forgetStoppedWriters: () -> Unit,
    private val refusedMessage: () -> String,
    private val inProgressMessage: () -> String,
    private val maintenanceBusyMessage: () -> String,
    private val bumpClearEpoch: () -> Unit,
    private val endOneDriveSignIn: () -> Unit,
    private val cancelOAuthCallbacks: () -> Unit,
    private val resetLibraryPointers: () -> Unit,
    private val emitSnackbar: (String) -> Unit,
    private val ownerProvider: (() -> ClearAllDataOwner)? = null
) {
    private var resolvedOwner: ClearAllDataOwner? = owner
    private val deferredClearingState = MutableStateFlow(false)
    private val deferredPendingNoteUnresolved = MutableStateFlow(false)
    private val deferredStartupResumeResult = MutableStateFlow<ClearAllStart?>(null)
    private var ownerCollector: Job? = null
    private var noteOwnerCollector: Job? = null
    private var resumeOwnerCollector: Job? = null

    /**
     * The clearing state is the application's, so a ViewModel recreated mid-wipe is locked too.
     * When the owner is provided directly this is the owner's own flow; on the deferred startup
     * path a placeholder flow mirrors the owner once bound.
     */
    val isClearingAllData: StateFlow<Boolean> = owner?.isRunning ?: deferredClearingState

    /** True while the on-disk clear-all note is still owed (owner's flow, or deferred mirror). */
    val pendingNoteUnresolved: StateFlow<Boolean> = owner?.pendingNoteUnresolved ?: deferredPendingNoteUnresolved

    /** The process-start resume result, or null when no note was owed (owner's flow, or mirror). */
    val startupResumeResult: StateFlow<ClearAllStart?> =
        owner?.startupResumeResult ?: deferredStartupResumeResult

    /** True when the process-start resume was refused; the persistent warning is still owed. */
    val startupResumeRefused: Boolean
        get() = startupResumeResult.value == ClearAllStart.BUSY_MAINTENANCE ||
            startupResumeResult.value == ClearAllStart.PENDING_FLAG_NOT_SAVED

    /** Attaches the application-owned controller once the deferred startup runtime resolves it. */
    fun bindOwner(owner: ClearAllDataOwner, scope: CoroutineScope) {
        if (this.owner != null) return
        resolvedOwner = owner
        deferredClearingState.value = owner.isRunning.value
        deferredPendingNoteUnresolved.value = owner.pendingNoteUnresolved.value
        deferredStartupResumeResult.value = owner.startupResumeResult.value
        ownerCollector?.cancel()
        ownerCollector = scope.launch {
            owner.isRunning.collect { deferredClearingState.value = it }
        }
        noteOwnerCollector?.cancel()
        noteOwnerCollector = scope.launch {
            owner.pendingNoteUnresolved.collect { deferredPendingNoteUnresolved.value = it }
        }
        resumeOwnerCollector?.cancel()
        resumeOwnerCollector = scope.launch {
            owner.startupResumeResult.collect { deferredStartupResumeResult.value = it }
        }
    }

    private fun resolveOwner(): ClearAllDataOwner? {
        resolvedOwner?.let { return it }
        val provided = ownerProvider?.invoke() ?: return null
        resolvedOwner = provided
        deferredClearingState.value = provided.isRunning.value
        deferredPendingNoteUnresolved.value = provided.pendingNoteUnresolved.value
        deferredStartupResumeResult.value = provided.startupResumeResult.value
        return provided
    }

    /**
     * "Clear all data": asks the application owner first, passing this ViewModel's writer stopper
     * so the wipe joins them before touching storage. A refused start only reports why and leaves
     * the screen and any sign-in exactly as they were.
     */
    fun clearAllCredentials() {
        val owner = resolveOwner() ?: return
        // Single entry point: a second tap (or a queued dialog confirm) while a wipe runs must not
        // queue another.
        if (owner.isRunning.value) return
        val started = owner.start(stopWriters = ::stopViewModelWritersForWipe)
        if (started == ClearAllStart.BUSY_MAINTENANCE) {
            emitSnackbar(maintenanceBusyMessage())
            return
        }
        if (started == ClearAllStart.PENDING_FLAG_NOT_SAVED) {
            emitSnackbar(refusedMessage())
            return
        }
        // Tell the user at once: stopping a blocking download can take longer than a frame, and
        // from now on every other action is refused with this same message. (ALREADY_RUNNING is
        // excluded by the check above; the outcome arrives through [takeUnreportedOutcome].)
        if (started == ClearAllStart.STARTED) {
            emitSnackbar(inProgressMessage())
        }
        // Freeze new work for the whole window and bump the generation: a completion whose
        // generation is no longer current is discarded even if cancellation did not interrupt
        // its blocking section.
        bumpClearEpoch()
        endOneDriveSignIn()
        // The app-level OAuth exchange is invisible to the writer registry: cancel it now. The
        // wipe awaits it before clearing credentials, so its last write lands before the wipe.
        cancelOAuthCallbacks()
        // Drop every UI pointer immediately, not after the writer join: the reader must stop
        // showing a file that is about to be deleted, and no late callback may put these values
        // back (all of them check the generation that was just bumped).
        resetLibraryPointers()
    }

    /** The outcome of the wipe that has not been shown yet, consumed exactly once by the owner. */
    fun takeUnreportedOutcome(): ClearAllWipeOutcome? = resolveOwner()?.takeUnreportedOutcome()

    /**
     * Stops every ViewModel writer before anything persistent is wiped, in the wipe's own scope.
     * `stopAll` cancels and then JOINs: a blocking call cannot be interrupted, but waiting for it
     * guarantees its write happened before the wipe, so the wipe removes it instead of racing it.
     */
    private suspend fun stopViewModelWritersForWipe() {
        val stoppedWriters = clearableWriters.stopAll { attachmentKey ->
            cancelDownload(attachmentKey)
        }
        if (stoppedWriters.isNotEmpty()) {
            onWritersStopped(stoppedWriters)
        }
        // The joined jobs are over for good.
        forgetStoppedWriters()
    }
}
