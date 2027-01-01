package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Job

/**
 * Assembles the clear-all / account-change / note-session wiring the ViewModel exposes:
 * [clearAllHandoff], [keyChange], [selectionWriteback] and [noteOpenSession], plus the two
 * library reset helpers in their original call order.
 *
 * Every dependency is a value, flow or lambda resolved when the wiring is created after
 * `pointers`; the constructor itself touches no preference, database or string resource, so the
 * deferred startup path stays free of early service reads.
 */
internal class MainViewModelStateWiring(
    clearableWriters: ClearAllWriters,
    clearAllEpoch: AtomicLong,
    oneDriveOAuthEpoch: AtomicLong,
    private val snackbarQueue: SnackbarQueue,
    strings: () -> AppStrings,
    runtimeOwner: () -> ClearAllDataOwner?,
    runtimeCoordinator: () -> PdfTransferCoordinator?,
    runtimeCancelOAuthCallbacks: () -> Unit,
    cancelLegacyDownload: (String) -> Unit,
    ownerProvider: (() -> ClearAllDataOwner)?,
    keyValidationState: () -> ZoteroKeyValidationUiState,
    setKeyValidationState: (ZoteroKeyValidationUiState) -> Unit,
    verifyApiKey: suspend (String) -> Result<ZoteroKeyInfo>,
    saveVerifiedApiKey: suspend (ZoteroKeyInfo, String?) -> Result<ZoteroKeySaveOutcome>,
    onZoteroKeySaved: (ZoteroKeyInfo, Boolean) -> Unit,
    onZoteroKeyError: (Throwable) -> Unit,
    currentResetGeneration: () -> Long,
    launchNote: (suspend () -> Unit) -> Job,
    loadNote: suspend (String) -> NoteEntity?,
    currentEpoch: () -> Long,
    isStaleEpoch: (Long) -> Boolean,
    publishNoteLoading: (NoteLoadingTarget?) -> Unit,
    publishNoteTarget: (NoteViewerTarget?) -> Unit,
    emitSnackbar: (String) -> Unit,
    private val dismissBatchConfirm: () -> Unit,
    endOneDriveSignInPendingForClearAll: () -> Unit,
    forgetStoppedWriters: () -> Unit,
    private val resetPointersSelection: () -> Unit,
    private val resetPointersForClearAll: () -> Unit,
    private val resetPdfProgress: () -> Unit,
    private val clearContinueReadingForLibraryReset: () -> Unit
) {
    val clearAllHandoff = ClearAllHandoff(
        owner = runtimeOwner(),
        clearableWriters = clearableWriters,
        cancelDownload = { attachmentKey ->
            val coordinator = runtimeCoordinator()
            if (coordinator != null) {
                coordinator.cancelActiveForKey(attachmentKey, TransferCancelReason.USER)
            } else {
                cancelLegacyDownload(attachmentKey)
            }
        },
        onWritersStopped = { stoppedWriters ->
            runCatching {
                SafeCrashRecorder.leaveBreadcrumb("clear_all_stopped=${stoppedWriters.size}")
            }
        },
        forgetStoppedWriters = { forgetStoppedWriters() },
        refusedMessage = { strings()[R.string.viewmodel_clear_start_refused] },
        inProgressMessage = { strings()[R.string.viewmodel_clearing_in_progress] },
        maintenanceBusyMessage = { strings()[R.string.viewmodel_clear_aborted_maintenance] },
        bumpClearEpoch = {
            clearAllEpoch.incrementAndGet()
            // Clear-all also ends any in-flight OneDrive sign-in callback generation.
            oneDriveOAuthEpoch.incrementAndGet()
        },
        endOneDriveSignIn = { endOneDriveSignInPendingForClearAll() },
        cancelOAuthCallbacks = { runtimeCancelOAuthCallbacks() },
        resetLibraryPointers = { resetLibraryPointersForClearAll() },
        emitSnackbar = { message -> emitSnackbar(message) },
        ownerProvider = ownerProvider
    )

    val keyChange = ZoteroKeyChangeController(
        state = keyValidationState,
        setState = setKeyValidationState,
        verifyApiKey = verifyApiKey,
        saveVerifiedApiKey = saveVerifiedApiKey,
        resetSelectionAndReaderSession = { resetSelectionAndReaderSession() },
        isStaleEpoch = isStaleEpoch,
        strings = strings(),
        onSaved = onZoteroKeySaved,
        onError = onZoteroKeyError
    )

    /** Drops a selection write-back captured under a stale reset generation or during a clear. */
    val selectionWriteback = SelectionWritebackGate(
        currentResetGeneration = currentResetGeneration,
        clearingNow = { clearAllHandoff.isClearingAllData.value }
    )

    /**
     * Owns the full-screen note open path: a newer request invalidates and cancels the previous
     * read, and only the newest request may publish loading state, a note target or the
     * unavailable notice. Main dispatcher only.
     */
    val noteOpenSession = NoteOpenSession(
        launch = launchNote,
        loadNote = loadNote,
        currentEpoch = currentEpoch,
        isStaleEpoch = isStaleEpoch,
        isBlocked = { clearAllHandoff.isClearingAllData.value },
        publishLoading = publishNoteLoading,
        publishTarget = publishNoteTarget,
        publishUnavailable = { emitSnackbar(strings()[R.string.viewmodel_note_unavailable]) }
    )

    /**
     * Drops every pointer into the current library: the selected item, the reader session, the
     * open note, the collection prefetch and the shared list filters (navigation filter, search
     * term and sidebar tag filter go back to All Items and empty strings; `resetGeneration`
     * advances so in-flight selection write-backs are dropped). For an account switch, which
     * has no clear-all generation of its own, this is the equivalent of the pointer resets in [clearAllCredentials]
     * plus the in-flight teardown of [closePdfReader]: `readerCoordinator.reset()` is what keeps an
     * open or switch that is still running from publishing a session for a file that is about to be
     * deleted.
     *
     * The prefetch is cancelled instead of being left to end by itself: it keeps downloading files
     * for rows that are about to be deleted, and its progress card and summary would describe a
     * collection of the account the user has just left.
     *
     * Main dispatcher only (the coordinator and the job maps are not thread-safe).
     */
    fun resetSelectionAndReaderSession() {
        noteOpenSession.reset()
        snackbarQueue.removeTopic(PREFETCH_LIMIT_PROMPT_TOPIC)
        dismissBatchConfirm()
        resetPointersSelection()
        resetPdfProgress()
        clearContinueReadingForLibraryReset()
    }

    /** Same shared-pointer drop for "clear all data"; the list filters go back to defaults too. */
    fun resetLibraryPointersForClearAll() {
        noteOpenSession.reset()
        snackbarQueue.removeTopic(PREFETCH_LIMIT_PROMPT_TOPIC)
        dismissBatchConfirm()
        resetPointersForClearAll()
        resetPdfProgress()
        clearContinueReadingForLibraryReset()
    }
}
