package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.data.prefs.StoredContinueReadingDismissal
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import io.github.lionelsy.zoteroreader.ui.list.ContinueReadingPolicy
import io.github.lionelsy.zoteroreader.ui.list.toDismissal
import io.github.lionelsy.zoteroreader.ui.list.toUiState
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Startup observers, continue-reading persistence, mirror-path and notice relays, and the
 * startup failure reporting. Every dependency is a value, flow or lambda resolved by the
 * ViewModel; the constructor touches no preference, database or string resource.
 */
internal class MainViewModelStartupObservers(
    private val scope: CoroutineScope,
    private val safeHandler: CoroutineExceptionHandler,
    private val strings: () -> AppStrings,
    private val deferredRuntime: Boolean,
    private val settingsSlot: MutableStateFlow<AppSettingsSnapshot>?,
    private val syncProgressSlot: MutableStateFlow<SyncProgress>?,
    private val oneDriveAccountSlot: MutableStateFlow<OneDriveAccountInfo>?,
    private val downloadStatesSlot: MutableStateFlow<Map<String, DownloadState>>?,
    private val downloadWaitNoticesSlot: MutableStateFlow<Map<String, DownloadWaitNotice>>?,
    private val transferQueueSlot: MutableStateFlow<TransferQueueSnapshot>,
    private val pointers: LibraryUiPointers,
    private val collapsedCollectionKeys: MutableStateFlow<Set<String>>,
    private val pinnedCollectionKeys: MutableStateFlow<Set<String>>,
    private val continueReadingSession: MutableStateFlow<ContinueReadingSession?>,
    private val continueReadingDismissal: MutableStateFlow<StoredContinueReadingDismissal?>,
    private val libraryDaoSlot: MutableStateFlow<LibraryDao?>,
    private val selectionWriteback: SelectionWritebackGate,
    private val snackbarQueue: SnackbarQueue,
    private val prefs: () -> AppPreferences,
    private val boundPrefs: () -> AppPreferences?,
    private val isClearingAllData: StateFlow<Boolean>,
    private val oneDriveFiles: () -> OneDriveFileService,
    private val localMirrorStartup: LocalMirrorStartupCoordinator,
    private val localMirrorStartupSnapshot: (StartupRuntimeState?) -> LocalMirrorStartupSnapshot,
    private val pdfAttachmentsForCore: (ItemCoreDetails) -> List<AttachmentEntity>,
    private val openAttachmentInReader: (ItemEntity, AttachmentEntity, List<AttachmentEntity>, Int?) -> Unit,
    private val selectItem: (String?) -> Unit,
    private val rejectWhileBusy: () -> Boolean,
    private val emitSnackbar: (String) -> Unit,
    private val retryStartupRuntime: () -> Unit,
    private val maybeFinishStartup: () -> Unit,
    private val observeOAuthCallbackResults: () -> Unit,
    private val restoreOneDriveSignInPendingState: () -> Unit,
    private val observeClearAllWipe: () -> Unit,
    private val refreshLocalFolderStatus: () -> Unit,
    private val refreshOfflineTruth: () -> Unit,
    private val onAppStartupReadyForAutoSync: () -> Unit,
    private val bindOwner: (ClearAllDataOwner) -> Unit,
    private val runtimeSyncControllerOrNull: () -> SyncController?
) {
    var startupSettingsArrived: Boolean = !deferredRuntime
        private set
    var startupOwnerBound: Boolean = !deferredRuntime
        private set
    var startupAccountArrived: Boolean = !deferredRuntime
        private set
    private var continueReadingValidityStarted = false

    fun steps(bound: BoundRuntime): List<Pair<String, () -> Unit>> = listOf(
        "bind-owner" to {
            bindOwner(bound.clearAllOwner)
            startupOwnerBound = true
        },
        "continue-reading-validity" to { observeContinueReadingValidity() },
        "collect-settings" to {
            scope.launch(safeHandler) {
                bound.prefs.settingsFlow.collect { snapshot ->
                    settingsSlot?.value = snapshot
                    if (!startupSettingsArrived) {
                        startupSettingsArrived = true
                        hydrateStartupPreferences(bound.prefs)
                    }
                    maybeFinishStartup()
                }
            }
        },
        "collect-sync-progress" to {
            scope.launch(safeHandler) {
                bound.zoteroSync.syncProgress.collect { progress ->
                    syncProgressSlot?.value = progress
                }
            }
        },
        "collect-account-state" to {
            scope.launch(safeHandler) {
                bound.oneDriveAuth.accountState.collect { account ->
                    oneDriveAccountSlot?.value = account
                    if (!startupAccountArrived) {
                        startupAccountArrived = true
                        maybeFinishStartup()
                    }
                }
            }
        },
        "collect-download-states" to {
            scope.launch(safeHandler) {
                bound.oneDriveFiles.downloadStates.collect { states ->
                    downloadStatesSlot?.value = states
                }
            }
        },
        "collect-download-wait-notices" to {
            scope.launch(safeHandler) {
                downloadWaitNoticesOf(bound.oneDriveFiles).collect { notices ->
                    downloadWaitNoticesSlot?.value = notices
                }
            }
        },
        "collect-transfer-queue" to { collectTransferQueue(bound.transferCoordinator) },
        "collect-transfer-notices" to { collectTransferNotices(bound.transferCoordinator) },
        "auto-sync-arm" to { onAppStartupReadyForAutoSync() },
        "cache-notices" to { observeCacheNotices() },
        "sync-cancellation-notices" to { observeSyncCancellationNotices() },
        "oauth-callback-results" to { observeOAuthCallbackResults() },
        "clear-all-wipe" to { observeClearAllWipe() },
        "restore-onedrive-sign-in" to { restoreOneDriveSignInPendingState() },
        "refresh-local-folder-status" to { refreshLocalFolderStatus() },
        "refresh-offline-truth" to { refreshOfflineTruth() },
        "mirror-path-changes" to { observeMirrorPathChanges(bound.prefs) }
    )

    fun collectTransferQueue(coordinator: PdfTransferCoordinator) {
        scope.launch(safeHandler) {
            coordinator.queue.collect { snapshot ->
                transferQueueSlot.value = snapshot
            }
        }
    }

    fun collectTransferNotices(coordinator: PdfTransferCoordinator) {
        scope.launch(safeHandler) {
            coordinator.notices.collect { notices ->
                if (notices.isNotEmpty()) {
                    notices.forEach { notice ->
                        if (coordinator.consumeNotice(notice.id)) {
                            emitSnackbar(transferCancelNoticeMessage(notice, strings()))
                        }
                    }
                }
            }
        }
    }

    fun handleStartupRuntimeFailure(error: Throwable) {
        SafeCrashRecorder.recordNonFatal("viewmodel_startup_runtime", error)
        // The binder publishes FAILED only after onLoaded returns, so pass FAILED explicitly:
        // a staged cold-start pick is dropped now and never replayed after a retry.
        localMirrorStartup.onLifecycle(
            localMirrorStartupSnapshot(StartupRuntimeState.FAILED)
        )
        emitStartupFailureNotice()
    }

    fun emitStartupFailureNotice() {
        snackbarQueue.removeTopic(STARTUP_FAILURE_TOPIC)
        snackbarQueue.enqueue(
            StartupGatePolicy.startupFailureNotice(
                message = strings()[R.string.viewmodel_startup_load_failed],
                retryLabel = strings()[R.string.viewmodel_action_retry],
                onRetry = retryStartupRuntime
            )
        )
    }

    fun hydrateStartupPreferences(prefs: AppPreferences) {
        pointers.hydrateSortOrder(prefs.itemSortOrder)
        collapsedCollectionKeys.value = prefs.collapsedCollectionKeys
        pinnedCollectionKeys.value = prefs.pinnedCollectionKeys
    }

    /**
     * Preferences for continue-reading writes without touching the throwing [prefs] getter before
     * the deferred runtime is bound. Returns null while nothing is bound yet, so early calls just
     * skip persistence.
     */
    private fun prefsForContinueReading(): AppPreferences? =
        boundPrefs() ?: if (!deferredRuntime) prefs() else null

    fun hydrateContinueReadingFromPrefs(prefs: AppPreferences) {
        val session = prefs.readContinueReadingSession()
        val dismissal = prefs.readContinueReadingDismissal()
        continueReadingSession.value = session
        continueReadingDismissal.value = dismissal
        if (session != null && !session.isValid()) {
            clearContinueReadingForLibraryReset()
        }
    }

    /**
     * Applies a continue-reading record for the list-top "continue reading" card. Writes only the
     * memory flows and one ordinary preference key, never `emitSnapshot()`, so a page flip does
     * not re-read or re-emit the whole settings snapshot.
     */
    fun applyContinueReadingRecord(record: ContinueReadingSession) {
        if (!record.isValid()) return
        // Update the session flow before clearing a dismissal of the same item: a newer reading
        // record brings the closed card back.
        continueReadingSession.value = record
        prefsForContinueReading()?.writeContinueReadingSession(record)
        val dismissal = continueReadingDismissal.value
        if (dismissal != null &&
            dismissal.itemKey == record.itemKey &&
            dismissal.lastReadAtEpochMillis <= record.updatedAtEpochMillis
        ) {
            continueReadingDismissal.value = null
            prefsForContinueReading()?.writeContinueReadingDismissal(null)
        }
    }

    /** Drops the in-memory and persisted continue-reading records (clear-all, account switch, invalid record). */
    fun clearContinueReadingForLibraryReset() {
        continueReadingSession.value = null
        continueReadingDismissal.value = null
        prefsForContinueReading()?.clearContinueReading()
    }

    /**
     * Hides and clears the stored continue-reading record when its item disappears from the
     * current library (deleted, trashed or removed by sync) or its recorded PDF attachment is gone.
     * Starts after the DAO slot is filled, so the deferred runtime simply waits for the binding.
     */
    fun observeContinueReadingValidity() {
        if (continueReadingValidityStarted) return
        continueReadingValidityStarted = true
        scope.launch(safeHandler) {
            daoFlow { dao ->
                continueReadingValidityUpdates(
                    dao = dao,
                    sessions = continueReadingSession,
                    currentSession = { continueReadingSession.value },
                    onClear = { clearContinueReadingForLibraryReset() }
                )
            }.collect { }
        }
    }

    /** Reopens the recorded PDF at its recorded page; missing items/attachments clear the record. */
    fun openContinueReading() {
        if (rejectWhileBusy()) return
        val session = continueReadingSession.value ?: return
        if (!ContinueReadingPolicy.isVisible(
                session.toUiState(null),
                continueReadingDismissal.value?.toDismissal()
            )
        ) {
            return
        }
        val dao = libraryDaoSlot.value ?: return
        val startedGeneration = selectionWriteback.capture()
        scope.launch(safeHandler) {
            selectionWriteback.run(
                startedGeneration = startedGeneration,
                read = {
                    withContext(Dispatchers.IO) {
                        runCatching { dao.getItemCoreDetails(session.itemKey) }.getOrNull()
                    }
                },
                commit = { core ->
                    withContext(Dispatchers.Main.immediate) {
                        // Re-check inside the main continuation: admission and the write must be one
                        // main-thread step even if a caller's read resumes on another dispatcher.
                        if (!selectionWriteback.canCommit(startedGeneration)) return@withContext
                        if (continueReadingSession.value != session) {
                            return@withContext
                        }
                        if (core == null) {
                            clearContinueReadingForLibraryReset()
                            return@withContext
                        }
                        selectItem(session.itemKey)
                        val pdfs = pdfAttachmentsForCore(core)
                        val attachment = pdfs.firstOrNull { it.key == session.attachmentKey }
                        if (attachment == null) {
                            clearContinueReadingForLibraryReset()
                            return@withContext
                        }
                        openAttachmentInReader(core.item, attachment, pdfs, session.pageIndex)
                    }
                }
            )
        }
    }

    /** Closes the list-top continue-reading card until the same item is read again. */
    fun dismissContinueReading() {
        val session = continueReadingSession.value ?: return
        val dismissal = StoredContinueReadingDismissal(
            itemKey = session.itemKey,
            lastReadAtEpochMillis = session.updatedAtEpochMillis
        )
        continueReadingDismissal.value = dismissal
        prefsForContinueReading()?.writeContinueReadingDismissal(dismissal)
    }

    fun observeMirrorPathChanges(prefs: AppPreferences) {
        // A folder change (picker, config import, clear-all) must re-probe the real permission and
        // recompute which attachments are actually offline, instead of trusting the stored path.
        scope.launch(safeHandler) {
            prefs.settingsFlow
                .map { it.localStorageMirrorPath }
                .distinctUntilChanged()
                .collect {
                    refreshLocalFolderStatus()
                    refreshOfflineTruth()
                }
        }
    }

    fun observeCacheNotices() {
        val source = oneDriveFiles() as? CacheNoticeSource ?: return
        scope.launch(safeHandler) {
            relayCacheNotices(source, snackbarQueue)
        }
    }

    fun observeSyncCancellationNotices() {
        val source = runtimeSyncControllerOrNull() ?: return
        scope.launch(safeHandler) {
            relaySyncCancellationNotices(
                source = source,
                queue = snackbarQueue,
                strings = strings(),
                isClearingAllData = { isClearingAllData.value }
            )
        }
    }

    private fun <T> daoFlow(block: (LibraryDao) -> Flow<T>): Flow<T> =
        projectionDaoFlow<LibraryDao, T>(libraryDaoSlot, block)
}
