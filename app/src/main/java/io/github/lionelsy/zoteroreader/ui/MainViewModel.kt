package io.github.lionelsy.zoteroreader.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.sqlite.db.SimpleSQLiteQuery
import io.github.lionelsy.zoteroreader.OAuthCallbackStatus
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.OAuthPasteResult
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.userMessageForOAuthCallbackRejection
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionItemMembership
import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import io.github.lionelsy.zoteroreader.data.db.CreatorNames
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemListMetaRow
import io.github.lionelsy.zoteroreader.data.db.LastReadAtWriteCoalescer
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.MultiTermSearchSql
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteLoadResult
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportOutcome
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressAttachment
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressGroups
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressItem
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestore
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressStore
import io.github.lionelsy.zoteroreader.data.onedrive.DetachedDownloadFailurePublisher
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadQuiescer
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadStateSynchronizer
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorCopyMismatchException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorProbeGate
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUnavailableException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUpdateRunner
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUpdateSnackbar
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.onedrive.OfflineCacheProbe
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPlan
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPreflightService
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReport
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReportService
import io.github.lionelsy.zoteroreader.data.onedrive.ScopedDownloadCanceller
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchExecutionRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchPrefetchService
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationPaperInput
import io.github.lionelsy.zoteroreader.data.onedrive.isOfflineTruth
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.data.prefs.StartupUiSeed
import io.github.lionelsy.zoteroreader.data.prefs.StoredContinueReadingDismissal
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.domain.AccountSwitchCleanupReport
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckResult
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveClientIdUpdate
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.domain.UNLIMITED_CACHE_LIMIT_BYTES
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.ui.list.ContinueReadingPolicy
import io.github.lionelsy.zoteroreader.ui.list.ListLoadGate
import io.github.lionelsy.zoteroreader.ui.list.ListRowsScope
import io.github.lionelsy.zoteroreader.ui.list.ListSource
import io.github.lionelsy.zoteroreader.ui.list.Preordered
import io.github.lionelsy.zoteroreader.ui.list.RowsSnapshot
import io.github.lionelsy.zoteroreader.ui.list.applySearchDebounce
import io.github.lionelsy.zoteroreader.ui.list.applyShowAutoTagsPreference
import io.github.lionelsy.zoteroreader.ui.list.asSnapshot
import io.github.lionelsy.zoteroreader.ui.list.intersectSearchWithView
import io.github.lionelsy.zoteroreader.ui.list.isSearchScopedToView
import io.github.lionelsy.zoteroreader.ui.list.itemListRowsFlow
import io.github.lionelsy.zoteroreader.ui.list.itemListRowsFor
import io.github.lionelsy.zoteroreader.ui.list.resolveListSource
import io.github.lionelsy.zoteroreader.ui.list.sampleWhileRunning
import io.github.lionelsy.zoteroreader.ui.list.toDismissal
import io.github.lionelsy.zoteroreader.ui.list.toUiState
import io.github.lionelsy.zoteroreader.ui.pdf.BilingualPairSide
import io.github.lionelsy.zoteroreader.ui.pdf.AndroidPdfOpenVerifier
import io.github.lionelsy.zoteroreader.ui.pdf.PdfOpenVerifier
import android.os.Looper
import io.github.lionelsy.zoteroreader.ui.pdf.PdfSwitchPagePlan
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSelectionPolicy
import io.github.lionelsy.zoteroreader.ui.pdf.openedPdfSession
import io.github.lionelsy.zoteroreader.ui.pdf.pdfNoteSummariesFlow
import io.github.lionelsy.zoteroreader.ui.pdf.pdfSessionAfterPageReport
import io.github.lionelsy.zoteroreader.ui.pdf.planPdfAttachmentSwitch
import io.github.lionelsy.zoteroreader.ui.pdf.redownloadedPdfSession
import io.github.lionelsy.zoteroreader.ui.pdf.resolveContinueReadingEdition
import io.github.lionelsy.zoteroreader.ui.pdf.switchedPdfSession
import io.github.lionelsy.zoteroreader.ui.sidebar.CollectionExpansion
import io.github.lionelsy.zoteroreader.ui.sidebar.SyncCopy
import io.github.lionelsy.zoteroreader.ui.settings.ConfigBackupActionRunner
import io.github.lionelsy.zoteroreader.ui.settings.OneDriveConfigSaveResult
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocus
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocusState
import io.github.lionelsy.zoteroreader.ui.settings.applyOneDriveConfigSave
import io.github.lionelsy.zoteroreader.ui.settings.planOneDriveConfigSave
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.ui.transfer.BatchDownloadConfirmState
import io.github.lionelsy.zoteroreader.ui.transfer.translationBatchSummary
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.ClearAllDataController
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.ClearAllPendingMarker
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncStartResult
import io.github.lionelsy.zoteroreader.sync.SyncTrigger
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundLeaseReservation
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundReservationScope
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferHandle
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceToken
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import io.github.lionelsy.zoteroreader.sync.asClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.releasePersistedSafGrant
import io.github.lionelsy.zoteroreader.util.ExternalPdfOpener
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.perfTraceFirstEmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class MainViewModel(
    private val deps: AppDependencies,
    private val application: ZoteroOdApplication,
    private val startupSeed: StartupUiSeed? = null,
    private val deferredRuntime: Boolean = false,
    private val runtimeServices: MainViewModelRuntimeServices? = null
) : ViewModel() {

    init {
        require(!deferredRuntime || startupSeed != null) {
            "deferred startup requires a general-preferences seed"
        }
        require(runtimeServices == null || !deferredRuntime) {
            "runtimeServices cannot be combined with deferredRuntime"
        }
    }

    private val runtimeWiring: MainViewModelRuntimeWiring by lazy(LazyThreadSafetyMode.NONE) { MainViewModelRuntimeWiring(deferredRuntime, runtimeServices, boundCoordinator = { boundTransferCoordinator }, boundGate = { boundMaintenanceGate }, boundClearAllOwner = { boundClearAllOwner }, boundSyncController = { boundSyncController }, applicationCoordinator = { application.transferCoordinator }, applicationClearAllOwner = { application.clearAllData.asClearAllDataOwner() }, applicationSyncController = { application.syncController }) }

    private val runtimeBinding = MainViewModelRuntimeBinding(
        deps = deps,
        application = application,
        deferredRuntime = deferredRuntime,
        startupSeed = startupSeed,
        scope = viewModelScope,
        onBound = { bound -> bindStartupRuntime(bound) },
        onFailure = { error -> handleStartupRuntimeFailure(error) }
    )

    private val libraryDaoSlot: MutableStateFlow<LibraryDao?> get() = runtimeBinding.libraryDaoSlot
    private val libraryDao: LibraryDao get() = runtimeBinding.libraryDao
    private val prefs: AppPreferences get() = runtimeBinding.prefs
    private val zoteroSync: ZoteroSyncService get() = runtimeBinding.zoteroSync
    private val oneDriveAuth: OneDriveAuthService get() = runtimeBinding.oneDriveAuth
    private val oneDriveFiles: OneDriveFileService get() = runtimeBinding.oneDriveFiles
    private val pdfCache: PdfCacheService get() = runtimeBinding.pdfCache

    private val boundPrefs: AppPreferences? get() = runtimeBinding.boundPrefs
    private val boundClearAllOwner: ClearAllDataOwner? get() = runtimeBinding.boundClearAllOwner
    private val boundSyncController: SyncController? get() = runtimeBinding.boundSyncController
    private val boundTransferCoordinator: PdfTransferCoordinator? get() = runtimeBinding.boundTransferCoordinator
    private val boundMaintenanceGate: MaintenanceGate? get() = runtimeBinding.boundMaintenanceGate

    private val syncController: SyncController
        get() = runtimeWiring.syncControllerOrNull ?: if (deferredRuntime) {
            error("Sync controller is not bound yet")
        } else {
            error("Sync controller is not wired")
        }

    private val transferCoordinator: PdfTransferCoordinator?
        get() = runtimeWiring.apiCoordinator


    private fun runtimeCancelOAuthCallbacks() {
        val services = runtimeServices
        if (services == null) {
            application.cancelOAuthCallbacks()
        } else {
            services.oauthCallbacks?.cancelCallbacks()
        }
    }

    private fun runtimeBeginAuxiliaryMaintenance(): () -> Unit = runtimeServices?.let { it.beginAuxiliaryMaintenance?.invoke() ?: {} } ?: application.beginAuxiliaryMaintenance()

    private fun runtimeReadingProgressRestore(): ReadingProgressRestore? = runtimeServices?.let { it.readingProgress } ?: if (runtimeServices == null) application.readingProgressRestore else null

    /**
     * Runs one interactive transfer through the explicit coordinator when one is wired.
     * Cancelling the caller's waiter coroutine never cancels the physical transfer; only an
     * explicit [TransferHandle.cancelItem] or maintenance cancellation does. Legacy
     * direct-construction tests keep the synchronous file-service path.
     */
    private suspend fun resolveViaCoordinator(
        attachment: AttachmentEntity,
        kind: TransferKind,
        redownload: Boolean = false,
        resolver: suspend () -> Result<File>
    ): Result<File> = resolveInteractiveTransfer(
        runtimeWiring.explicitCoordinator,
        attachment,
        kind,
        redownload,
        resolver
    )

    private val _runtimeReady: MutableStateFlow<Boolean> get() = runtimeBinding.runtimeReady
    private val _settingsLoaded: MutableStateFlow<Boolean> get() = runtimeBinding.settingsLoadedFlow
    val settingsLoaded: StateFlow<Boolean> get() = runtimeBinding.settingsLoaded

    private val transferQueueSlot: MutableStateFlow<TransferQueueSnapshot> get() = runtimeBinding.transferQueueSlot
    val transferQueue: StateFlow<TransferQueueSnapshot> get() = runtimeBinding.transferQueue
    val transferNotices: StateFlow<List<io.github.lionelsy.zoteroreader.sync.transfer.TransferNotice>> =
        if (deferredRuntime || runtimeServices != null) {
            MutableStateFlow(emptyList())
        } else {
            application.transferCoordinator.notices
        }

    val batchConfirmState: StateFlow<BatchDownloadConfirmState?> get() = batchController.batchConfirmState

    private val startupSettingsArrived: Boolean get() = startupObservers.startupSettingsArrived
    private val startupOwnerBound: Boolean get() = startupObservers.startupOwnerBound
    private val startupAccountArrived: Boolean get() = startupObservers.startupAccountArrived
    private val startupObserverGate = StartupObserverGate()


    private val safeCoroutineHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            SafeCrashRecorder.recordNonFatal("viewmodel_coroutine", throwable)
            emitSnackbar(deps.strings[R.string.viewmodel_coroutine_recovered])
        }
    }

    /**
     * Owns `items.lastReadAt` during a reading session. Page changes persist only
     * `attachments.lastReadPage`; the list-level timestamp is written on open (in
     * [openAttachmentInReader]), after a reading pause, and on close. This keeps a page flip from
     * invalidating every list/sidebar projection just to refresh "Recently Read".
     */
    private val readTimestampOwner = ReaderReadTimestampOwner(
        coalescer = LastReadAtWriteCoalescer(
            scope = viewModelScope,
            write = { itemKey, timestamp -> persistItemLastReadAt(itemKey, timestamp) },
            errorHandler = safeCoroutineHandler
        ),
        clock = { System.currentTimeMillis() },
        markItemRead = { itemKey, isRead, lastReadAt ->
            libraryDao.markItemRead(itemKey, isRead = isRead, lastReadAt = lastReadAt)
        },
        updateAttachmentLastOpened = { attachmentKey, lastReadAt ->
            libraryDao.updateAttachmentLastOpened(attachmentKey, lastReadAt)
        }
    )

    /**
     * Single owner of the in-flight open/switch request. Only the request returned by
     * [ReaderRequestCoordinator.begin] may commit a session or write [PdfSwitchProgress].
     */
    private val readerCoordinator = ReaderRequestCoordinator()

    /** Every UI value that points into the current library; reset by both clear paths. */
    private val pointers = LibraryUiPointers(
        readerCoordinator = readerCoordinator,
        cancelLastReadAtWrites = readTimestampOwner::cancel,
        cancelAttachmentDownload = { attachmentKey -> oneDriveFiles.cancelDownload(attachmentKey) },
        initialSortOrder = if (deferredRuntime) {
            requireNotNull(startupSeed).itemSortOrder
        } else {
            prefs.itemSortOrder
        },
        persistSortOrder = { order -> prefs.itemSortOrder = order }
    )

    // -------------------------------------------------------------------------
    // Core Navigation, Filter, Search & UI Overlay State
    // -------------------------------------------------------------------------

    private val _navigationFilter: MutableStateFlow<NavigationFilter> get() = pointers.navigationFilter
    val navigationFilter: StateFlow<NavigationFilter> = pointers.navigationFilter.asStateFlow()

    private val _searchQuery: MutableStateFlow<String> get() = pointers.searchQuery
    val searchQuery: StateFlow<String> = pointers.searchQuery.asStateFlow()

    // The order the user picked survives process death; the preference reads back the default
    // when nothing is stored or the stored name is unknown.
    private val _sortOrder: MutableStateFlow<ItemSortOrder> get() = pointers.sortOrder
    val sortOrder: StateFlow<ItemSortOrder> = pointers.sortOrder.asStateFlow()

    private val _tagFilterQuery: MutableStateFlow<String> get() = pointers.tagFilterQuery
    val tagFilterQuery: StateFlow<String> = pointers.tagFilterQuery.asStateFlow()

    // Effective expansion is derived from the persisted collapsed/pinned sets plus the tree's
    // default top-level expansion, so the sidebar survives process death and newly synced
    // top-level collections start visible.
    private val _collapsedCollectionKeys = MutableStateFlow(
        if (deferredRuntime) requireNotNull(startupSeed).collapsedCollectionKeys else prefs.collapsedCollectionKeys
    )
    private val _pinnedCollectionKeys = MutableStateFlow(
        if (deferredRuntime) requireNotNull(startupSeed).pinnedCollectionKeys else prefs.pinnedCollectionKeys
    )
    private val _expandedCollectionKeys = MutableStateFlow<Set<String>>(emptySet())
    val expandedCollectionKeys: StateFlow<Set<String>> = _expandedCollectionKeys.asStateFlow()

    private val _selectedItemKey: MutableStateFlow<String?> get() = pointers.selectedItemKey
    val selectedItemKey: StateFlow<String?> = pointers.selectedItemKey.asStateFlow()
    /** Monotonic library-reset signal for bounded detail saved-state clean-up (P2-10). */
    val libraryResetGeneration: StateFlow<Long> = pointers.resetGeneration
    val selectionMode: StateFlow<Boolean> = pointers.listSelection.selectionMode
    val selectedItemKeys: StateFlow<Set<String>> = pointers.listSelection.selectedItemKeys

    private val _showSettings = MutableStateFlow(false)
    val showSettings: StateFlow<Boolean> = _showSettings.asStateFlow()

    private val _isSidebarVisibleOnExpanded = MutableStateFlow(true)
    val isSidebarVisibleOnExpanded: StateFlow<Boolean> = _isSidebarVisibleOnExpanded.asStateFlow()

    private val _openNoteTarget: MutableStateFlow<NoteViewerTarget?> get() = pointers.openNoteTarget
    val openNoteTarget: StateFlow<NoteViewerTarget?> = pointers.openNoteTarget.asStateFlow()
    private val _openNoteLoading: MutableStateFlow<NoteLoadingTarget?> get() = pointers.openNoteLoading
    val openNoteLoading: StateFlow<NoteLoadingTarget?> = pointers.openNoteLoading.asStateFlow()

    private val _pdfSession: MutableStateFlow<PdfDocumentSession?> get() = pointers.pdfSession
    private val _pdfSwitchProgress: MutableStateFlow<PdfSwitchProgress?> get() = pointers.pdfSwitchProgress

    /**
     * The list-top "continue reading" record and the closed-card record, mirrored from general
     * preferences. Never part of `AppSettingsSnapshot`: a page flip only updates these flows and
     * one ordinary preference key, so it does not re-read or re-emit the settings snapshot.
     */
    private val _continueReadingSession = MutableStateFlow<ContinueReadingSession?>(null)
    val continueReadingSession: StateFlow<ContinueReadingSession?> = _continueReadingSession.asStateFlow()
    private val _continueReadingDismissal = MutableStateFlow<StoredContinueReadingDismissal?>(null)
    val continueReadingDismissal: StateFlow<StoredContinueReadingDismissal?> =
        _continueReadingDismissal.asStateFlow()


    /**
     * The local-copy mismatch the reader's open is waiting on. Null unless a reader open just
     * failed with [LocalMirrorCopyMismatchException]; the dialog is the only thing that consumes
     * it, so prefetch and cache paths can never trigger the prompt.
     */
    private val _localCopyMismatchPrompt: MutableStateFlow<LocalCopyMismatchPrompt?>
        get() = pointers.localCopyMismatchPrompt
    val localCopyMismatchPrompt: StateFlow<LocalCopyMismatchPrompt?> =
        _localCopyMismatchPrompt.asStateFlow()

    /**
     * Attachment keys whose most recent in-reader switch failed. The reader clears its optimistic
     * "下载中" pending state immediately, and the PDF list can show "下载失败" instead of leaving
     * the row non-selectable until the 10-second timeout.
     */
    private val _failedPdfSwitchKeys: MutableStateFlow<Set<String>> get() = pointers.failedPdfSwitchKeys
    val failedPdfSwitchKeys: StateFlow<Set<String>> = pointers.failedPdfSwitchKeys.asStateFlow()

    /**
     * Real local-folder readability, probed on IO. `Checking` is the honest state while the probe
     * runs: no UI may claim "已连接" or treat the folder as a PDF source before it resolves.
     */
    private val _localFolderStatus = MutableStateFlow<LocalMirrorStatus>(LocalMirrorStatus.Checking)
    val localFolderStatus: StateFlow<LocalMirrorStatus> = _localFolderStatus.asStateFlow()

    /**
     * Attachment keys whose recorded cache path passed the full offline-truth probe on IO
     * (readable cache file inside the attachment's own key directory with name evidence). This is
     * the only source of the "已离线" badge; a `DownloadState.Cached` alone is never enough. Empty
     * until the first IO probe completes.
     */
    private val _offlineAttachmentKeys = MutableStateFlow<Set<String>>(emptySet())
    val offlineAttachmentKeys: StateFlow<Set<String>> = _offlineAttachmentKeys.asStateFlow()

    /**
     * Item-level mirror of [offlineAttachmentKeys] for the list badge: an item counts as cached
     * only when at least one of its attachments was probed readable. A stale DB pointer for every
     * attachment clears the badge on the same frame instead of keeping a false "已离线".
     */
    private val _offlineItemKeys = MutableStateFlow<Set<String>>(emptySet())
    val offlineItemKeys: StateFlow<Set<String>> = _offlineItemKeys.asStateFlow()

    private val _prefetchState: MutableStateFlow<CollectionPrefetchState?> get() = pointers.prefetchState
    val prefetchState: StateFlow<CollectionPrefetchState?> = pointers.prefetchState.asStateFlow()

    private val _zoteroKeyValidation: MutableStateFlow<ZoteroKeyValidationUiState> get() = pointers.keyValidation
    val zoteroKeyValidation: StateFlow<ZoteroKeyValidationUiState> = pointers.keyValidation.asStateFlow()

    // Starts from defaults instead of reading `deps.prefs` during construction: the ViewModel is
    // created before the first frame and the Keystore-backed prefs are warmed up on an IO thread.
    // The real cache limit arrives via openSettings()/refreshCacheStats().
    private val _cacheStats = MutableStateFlow(CacheStats())
    val cacheStats: StateFlow<CacheStats> = _cacheStats.asStateFlow()

    // Owned here, not by the screen: messages wait through an Activity recreation or the app being
    // in the background, and leave only when the screen says it has finished showing them.
    private val snackbarQueue = SnackbarQueue()

    /** The message to show now (null when none); the screen reports back through [onSnackbarShown]. */
    val currentSnackbar: Flow<QueuedSnackbar?> = snackbarQueue.current

    fun onSnackbarShown(id: Long) = snackbarQueue.onShown(id)

    // -------------------------------------------------------------------------
    // OneDrive sign-in waiting state (browser hand-back is asynchronous)
    // -------------------------------------------------------------------------

    private val _oneDriveSignInPending: StateFlow<Boolean> get() = signInController.pending
    val oneDriveSignInPending: StateFlow<Boolean> get() = _oneDriveSignInPending

    private val _oneDriveAuthBrowserLabel: MutableStateFlow<String?> get() = pointers.oneDriveAuthBrowserLabel
    val oneDriveAuthBrowserLabel: StateFlow<String?> = pointers.oneDriveAuthBrowserLabel.asStateFlow()

    /** Serialises the encrypted sign-in-attempt marker writes off the main thread. */
    private val oneDriveSignInAttemptWriteMutex: Mutex get() = signInController.writeMutex

    /** Supersedes earlier attempt-marker writes when a newer start/cancel/clear takes over. */
    private val oneDriveSignInAttemptEpoch: AtomicLong get() = signInController.attemptEpoch

    /** Prevents two taps while the authorize intent is being built off the main thread. */
    private val oneDriveSignInIntentInFlight: AtomicBoolean get() = signInController.intentInFlight

    private val settingsFocusState = SettingsFocusState()
    val settingsFocus: StateFlow<SettingsFocus> = settingsFocusState.focus

    /**
     * Every coroutine this ViewModel starts that can write data (sync waiters, Key validation,
     * PDF open/switch/redownload/external open, prefetch). "Clear all" stops all of them in one
     * place before wiping anything; the application-scoped sync itself is cancelled separately
     * through [ZoteroOdApplication.syncController].
     */
    private val clearableWriters = ClearAllWriters()

    /**
     * Monotonic generation for "clear all". A coroutine captures the epoch when it starts and may
     * only write UI state while that epoch is still current. Clearing bumps it, so a writer that
     * escaped cancellation (blocking network/SAF call) still cannot repopulate the reader, a
     * success badge or a cached credential snapshot afterwards.
     */
    private val clearAllEpoch = AtomicLong(0L)
    private val zoteroAccountEpoch = AtomicLong(0L)
    private val oneDriveOAuthEpoch = AtomicLong(0L)

    /**
     * Composite library generation for asynchronous UI/cache callbacks. It advances on clear-all
     * and on a confirmed Zotero account switch/config-import switch (never in the shared pointer
     * reset), so a switch operation has to capture it after advancing its own account epoch.
     */
    private fun libraryEpoch(): Long =
        composeLibraryEpoch(clearAllEpoch = clearAllEpoch.get(), zoteroAccountEpoch = zoteroAccountEpoch.get())

    private val localMirrorStartup get() = accountActions.localMirrorStartup

    private fun localMirrorStartupSnapshot(
        startupStateOverride: StartupRuntimeState? = null
    ): LocalMirrorStartupSnapshot = accountActions.localMirrorStartupSnapshot(startupStateOverride)

    /** Single coordinator for cache statistics and offline truth: every refresh takes a new
     * generation, one request = one optional stats traversal + one single-pass offline scan, and
     * only the newest generation may clear stale pointers, publish keys or drop states. The three
     * startup/mirror-path call sites request offline-only refreshes. */
    private val cacheRefreshCoordinator: CacheRefreshCoordinator by lazy(LazyThreadSafetyMode.NONE) {
        CacheRefreshCoordinator(
            scope = viewModelScope, ioDispatcher = Dispatchers.IO,
            loadCacheStats = { pdfCache.getCacheStats() },
            loadCachedRows = { runCatching { libraryDao.getCachedAttachmentsOrderByLru() }.getOrDefault(emptyList()) },
            loadCachedStates = { oneDriveFiles.downloadStates.value.values.filterIsInstance<DownloadState.Cached>() },
            rowReadable = { row -> (pdfCache as? OfflineCacheProbe)?.isCachedFileUsable(row) ?: isOfflineTruth(row.localCachePath) },
            cachedFileReadable = { state -> OneDriveFileManager.isReadableLocalFile(state.localFile) },
            loadParentItemKeys = { chunk ->
                runCatching { libraryDao.getAttachmentsByKeys(chunk) }.getOrDefault(emptyList())
                    .associate { row -> row.key to row.parentItemKey }
            },
            reReadRow = { key -> libraryDao.getAttachmentByKey(key) },
            clearStalePointerIfPathMatches = { key, path -> libraryDao.clearAttachmentCacheIfPathMatches(key, path) },
            refreshParentAttachmentFlags = { parentKey -> libraryDao.refreshItemAttachmentFlags(parentKey) },
            publishCacheStats = { stats -> _cacheStats.value = stats },
            publishOfflineKeys = { keys -> _offlineAttachmentKeys.value = keys.attachmentKeys; _offlineItemKeys.value = keys.itemKeys },
            dropUnreadableStates = { states -> (oneDriveFiles as? DownloadStateSynchronizer)?.dropCachedStates(states) },
            onError = { error -> SafeCrashRecorder.recordNonFatal("viewmodel_cache_refresh", error) }
        )
    }

    /**
     * The mode the most recent sync attempt actually asked for, or null when this ViewModel has
     * not started one yet (e.g. a persisted error survived a process restart). Every retry entry
     * point reads this through [nextSyncRetryMode] so a failed full pull is retried as a full
     * pull and a failed routine pull stays incremental. After a process restart it is null, and
     * the repository's persisted record is what keeps a full pull a full pull.
     */
    private var lastRequestedFullSync: Boolean?
        get() = pointers.lastRequestedFullSync
        set(value) { pointers.lastRequestedFullSync = value }

    private var activePrefetchJob: Job?
        get() = pointers.activePrefetchJob
        set(value) { pointers.activePrefetchJob = value }

    /** Jobs of the file tasks by attachment key; the library resets cancel them wholesale. */
    private val activeOpenAttachmentJobs: HashMap<String, Job>
        get() = pointers.activeOpenAttachmentJobs

    private val stateWiring = MainViewModelStateWiring(
        clearableWriters = clearableWriters,
        clearAllEpoch = clearAllEpoch,
        oneDriveOAuthEpoch = oneDriveOAuthEpoch,
        snackbarQueue = snackbarQueue,
        strings = { deps.strings },
        runtimeOwner = { runtimeWiring.handoffOwner },
        runtimeCoordinator = { runtimeWiring.explicitCoordinator },
        runtimeCancelOAuthCallbacks = { runtimeCancelOAuthCallbacks() },
        cancelLegacyDownload = { attachmentKey -> oneDriveFiles.cancelDownload(attachmentKey) },
        ownerProvider = if (deferredRuntime) {
            { application.clearAllData.asClearAllDataOwner() }
        } else {
            null
        },
        keyValidationState = { _zoteroKeyValidation.value },
        setKeyValidationState = { _zoteroKeyValidation.value = it },
        verifyApiKey = { key -> zoteroSync.verifyApiKey(key) },
        saveVerifiedApiKey = { info, confirmedSwitchFromUserId ->
            zoteroSync.saveVerifiedApiKey(info, confirmedSwitchFromUserId)
        },
        onZoteroKeySaved = { info, switchedAccount -> accountActions.onZoteroApiKeySaved(info, switchedAccount) },
        onZoteroKeyError = { error -> accountActions.showZoteroKeyError(error) },
        currentResetGeneration = { pointers.resetGeneration.value },
        launchNote = { block -> viewModelScope.launch(safeCoroutineHandler) { block() } },
        loadNote = ::loadNoteSafely,
        currentEpoch = { libraryEpoch() },
        isStaleEpoch = ::isStaleClearEpoch,
        publishNoteLoading = { _openNoteLoading.value = it },
        publishNoteTarget = { _openNoteTarget.value = it },
        emitSnackbar = { message -> emitSnackbar(message) },
        dismissBatchConfirm = { dismissBatchConfirm() },
        endOneDriveSignInPendingForClearAll = { endOneDriveSignInPendingForClearAll() },
        forgetStoppedWriters = { pointers.forgetStoppedWriters() },
        resetPointersSelection = { pointers.resetSelectionAndReaderSession() },
        resetPointersForClearAll = { pointers.resetForClearAll() },
        resetPdfProgress = { readerSession.resetProgress() },
        clearContinueReadingForLibraryReset = { clearContinueReadingForLibraryReset() }
    )

    private val clearAllHandoff: ClearAllHandoff get() = stateWiring.clearAllHandoff
    private val keyChange: ZoteroKeyChangeController get() = stateWiring.keyChange

    /**
     * True from the moment "clear all" starts until the database/vault wipe completes. The sync
     * button is disabled during this window so a new run cannot start after the application-scoped
     * sync is cancelled and joined but before the old watermarks/data are gone.
     *
     * It is the application's flag (see `ZoteroOdApplication.clearAllData`), not this ViewModel's:
     * the wipe outlives the Activity that asked for it, so a ViewModel recreated mid-wipe is locked
     * too.
     */
    val isClearingAllData: StateFlow<Boolean> = clearAllHandoff.isClearingAllData

    /**
     * True while the note of an unfinished wipe stays on disk: the next launch wipes again, so
     * config imports and library syncs are refused until it is gone.
     */
    private val clearAllNoteUnresolved: StateFlow<Boolean> = clearAllHandoff.pendingNoteUnresolved

    private val selectionWriteback: SelectionWritebackGate get() = stateWiring.selectionWriteback
    private val noteOpenSession: NoteOpenSession get() = stateWiring.noteOpenSession

    // -------------------------------------------------------------------------
    // Reactive Flows from Preferences, Services & Room
    // -------------------------------------------------------------------------

    private val settingsSlot: MutableStateFlow<AppSettingsSnapshot>? get() = runtimeBinding.settingsSlot
    val settings: StateFlow<AppSettingsSnapshot> get() = runtimeBinding.settings

    private val syncProgressSlot: MutableStateFlow<SyncProgress>? get() = runtimeBinding.syncProgressSlot
    val syncProgress: StateFlow<SyncProgress> get() = runtimeBinding.syncProgress

    private val oneDriveAccountSlot: MutableStateFlow<OneDriveAccountInfo>? get() = runtimeBinding.oneDriveAccountSlot
    val oneDriveAccount: StateFlow<OneDriveAccountInfo> get() = runtimeBinding.oneDriveAccount

    private val downloadStatesSlot: MutableStateFlow<Map<String, DownloadState>>? get() = runtimeBinding.downloadStatesSlot
    val downloadStates: StateFlow<Map<String, DownloadState>> get() = runtimeBinding.downloadStates

    private val downloadWaitNoticesSlot: MutableStateFlow<Map<String, DownloadWaitNotice>>? get() = runtimeBinding.downloadWaitNoticesSlot
    val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>> get() = runtimeBinding.downloadWaitNotices

    /**
     * Boolean sync gate used to `sample` the list projections only while a sync is running, so a
     * long sync does not rebuild the 10k-row tag map / 1.2k-row note-count map on every batch.
     */
    private val syncRunning: Flow<Boolean> = projectionSyncRunning(syncProgress)

    /**
     * Emits nothing until the deferred runtime publishes the DAO, then switches to each query.
     * Legacy/tests already start with the slot filled, so their flows behave as before.
     */
    private fun <T> daoFlow(block: (LibraryDao) -> Flow<T>): Flow<T> =
        projectionDaoFlow<LibraryDao, T>(libraryDaoSlot, block)

    private val projectionError: (String, Throwable) -> Unit = { tag, e ->
        SafeCrashRecorder.recordNonFatal(tag, e)
    }

    private val syncStateUpdates: Flow<SyncStateEntity?> =
        projectionSyncStateUpdates(libraryDaoSlot, projectionError)

    val syncState: StateFlow<SyncStateEntity?> = projectionSyncState(viewModelScope, syncStateUpdates)

    /**
     * False until the first `sync_state` emission (including "no row" as null). Without this a
     * just-saved API Key with no successful sync yet was indistinguishable from a cold start:
     * `syncState == null` rendered "正在读取文库…" forever and suppressed the first-run guide.
     */
    val syncStateLoaded: StateFlow<Boolean> = projectionSyncStateLoaded(viewModelScope, syncStateUpdates)

    /**
     * True while the persisted sync error is the error of a "re-fetch everything" that did not
     * complete. A routine sync does not finish that pull: it runs incrementally and leaves the
     * reminder in place. The ways out are a retry that completes the pull and the user dropping
     * it ([abandonFullRefetch]), so the list pane's error strip offers that action only while
     * this is true.
     *
     * The error is a Room row and the kind of run that left it is a preference; the repository
     * writes the row first and the preference right after. Reading the preference on either
     * change keeps the two halves together: a run reports that it stopped running only after both
     * are written, and dropping the pull rewrites the row.
     */
    val fullRefetchPending: StateFlow<Boolean> = projectionFullRefetchPending(
        viewModelScope, syncStateUpdates, syncRunning
    ) { prefs.lastSyncFailureWasFullRefetch }

    // One SQL snapshot instead of five independent COUNT flows: one items/attachments/notes
    // invalidation now runs a single query, and the five badges can never disagree mid-frame.
    // The projection is coalesced during sync bursts like the list projections, so a batch that
    // rewrites items does not republish the same five counters into Compose for every write.
    val sidebarCounts: StateFlow<SidebarCounts> =
        projectionSidebarCounts(viewModelScope, libraryDaoSlot, syncRunning, projectionError)

    val collectionTreeNodes: StateFlow<List<CollectionTreeNode>> = projectionCollectionTreeNodes(
        viewModelScope, libraryDaoSlot, syncRunning, _collapsedCollectionKeys, _pinnedCollectionKeys,
        { expanded -> _expandedCollectionKeys.value = expanded }, projectionError
    )

    val visibleTags: StateFlow<List<TagWithCount>> = projectionVisibleTags(
        viewModelScope, libraryDaoSlot, syncRunning,
        settings.map { it.showAutoTags }, _tagFilterQuery, projectionError
    )

    /**
     * The sidebar "show automatic tags" switch as a distinct stream, so the tag list is
     * re-subscribed exactly when it flips and not on every unrelated settings snapshot (A2).
     */
    private val showAutoTagsFlow: Flow<Boolean> =
        settings.map { it.showAutoTags }.distinctUntilChanged()

    // One per-item metadata query feeds both list badges. Previously the note-count map and the
    // manual-tag map each ran their own full-table scan, so a sync batch invalidated both and the
    // two projections could briefly disagree within a frame.
    private val itemListMeta: StateFlow<List<ItemListMetaRow>> =
        projectionItemListMeta(viewModelScope, libraryDaoSlot, syncRunning, projectionError)

    val noteCountsByItem: StateFlow<Map<String, Int>> =
        projectNoteCountsByItem(viewModelScope, itemListMeta, projectionError)

    val manualTagsByItem: StateFlow<Map<String, List<String>>> =
        projectManualTagsByItem(viewModelScope, itemListMeta, projectionError)

    /**
     * Debounced, trimmed search term (full length: length and word limits are classified by
     * LibraryQueryHelpers.classifySearchQuery, never silently truncated). Empty queries bypass
     * the debounce so the first frame and the "clear search" action take effect immediately.
     */
    private val debouncedSearchQueryFlow: Flow<String> = _searchQuery.applySearchDebounce()

    /**
     * Search term actually applied to the list (used for the breadcrumb/empty-state wording).
     * Carries the full trimmed query; over-limit queries are classified by the list pane's
     * UiCopy.searchLimitNotice from this same value and show the explicit limit state instead of rows.
     */
    val appliedSearchQuery: StateFlow<String> =
        projectionAppliedSearchQuery(viewModelScope, debouncedSearchQueryFlow)

    private val listProjectionState = ListProjectionState(
        scope = viewModelScope, libraryDaoSlot = libraryDaoSlot, syncRunning = syncRunning,
        navigationFilter = _navigationFilter, debouncedQuery = debouncedSearchQueryFlow,
        showAutoTags = showAutoTagsFlow, sortOrder = _sortOrder,
        onAutoTagScopeChanged = {
            viewModelScope.launch(safeCoroutineHandler) {
                pointers.listSelection.clear()
                dismissBatchConfirm()
            }
        },
        onListLoadFailed = { emitSnackbar(deps.strings[R.string.viewmodel_library_load_failed]) },
        onError = projectionError,
        searchItems = { dao, searchTerm -> searchItemsCombined(dao, searchTerm) }
    )

    /**
     * For the rows currently found by search: the author a hit matched that `creatorsSummary`
     * cannot show ([CreatorNames.matchedHiddenAuthor]), keyed by item key. Empty outside a
     * search and while the results still belong to the previous term.
     */
    val searchMatchedAuthors: StateFlow<Map<String, String>> =
        projectSearchMatchedAuthors(viewModelScope, listProjectionState.searchAuthorHits, appliedSearchQuery)

    val displayedList: StateFlow<DisplayedList<ItemListRow>?> = listProjectionState.displayedList

    val displayedNoteList: StateFlow<DisplayedList<NoteSummaryRow>?> = listProjectionState.displayedNoteList

    val listContentLoaded: StateFlow<Boolean> = listProjectionState.listContentLoaded

    private val detailLookupBinding = projectSelectedDetailLookup<ItemCoreDetails, List<NoteSummaryRow>>(
        scope = viewModelScope, selectedItemKey = _selectedItemKey, emptyNotes = { emptyList() },
        core = { key -> daoFlow { it.observeItemCoreDetails(key) } },
        notes = { key -> daoFlow { it.observeNoteSummariesForItem(key) } },
        onError = projectionError, emitDetailsUnavailable = { emitSnackbar(deps.strings[R.string.viewmodel_item_details_unavailable]) }
    )

    val selectedDetailLookup: StateFlow<DetailLookup<ItemCoreDetails, List<NoteSummaryRow>>> =
        detailLookupBinding.lookupFlow

    /** Runs the lookup for the selected item again; the detail pane offers this after a failure. */
    fun retrySelectedItemDetails() {
        detailLookupBinding.retry()
    }

    // Summary-only projection for the PDF split pane: opening a 75-note paper must not read a
    // single htmlContent/plainText body. `observeNoteSummariesForItem` selects key/title/dates
    // and only a bounded SUBSTR preview; bodies are fetched one at a time in the split pane.
    private val activePdfNoteSummaries: Flow<List<NoteSummaryRow>> =
        projectActivePdfNoteSummaries(_pdfSession, { key -> daoFlow { it.observeNoteSummariesForItem(key) } }, projectionError)

    private val activePdfAnnotations: Flow<List<AnnotationEntity>> =
        projectActivePdfAnnotations(_pdfSession, { key -> daoFlow { it.observeAnnotationsForItem(key) } }, projectionError)

    /**
     * The manual pair of the item the reader currently has open. Keyed by the session rather than
     * the selection so a reader opened from the list (where nothing is selected in the detail
     * pane) still reads the same stored row as the detail entry.
     */
    private val activePdfBilingualPair: Flow<BilingualPairEntity?> =
        projectActivePdfBilingualPair(_pdfSession, { itemKey -> daoFlow { it.observeBilingualPair(itemKey) } }, projectionError)

    /**
     * The stored manual original <-> translation choice of the selected item. The detail pane uses
     * it for the attachment-menu state and the PDF picker labels; the pure pair rules treat a
     * half-filled row as "not effective" and fall back to automatic detection.
     */
    val selectedBilingualPair: StateFlow<BilingualPairEntity?> = projectSelectedBilingualPair(
        viewModelScope, _selectedItemKey, { itemKey -> daoFlow { it.observeBilingualPair(itemKey) } }, projectionError
    )

    val openPdfState: StateFlow<OpenPdfReaderState?> = projectOpenPdfState(
        viewModelScope, _pdfSession, activePdfNoteSummaries, activePdfAnnotations,
        _pdfSwitchProgress, activePdfBilingualPair, projectionError
    )

    private val runtimeBinder: StartupRuntimeBinder<BoundRuntime>
        get() = runtimeBinding.startupBinder

    val startupRuntimeState: StateFlow<StartupRuntimeState>
        get() = runtimeBinding.startupRuntimeState

    private val signInController: OneDriveSignInController = OneDriveSignInController(
        scope = viewModelScope, safeHandler = safeCoroutineHandler, strings = { deps.strings },
        snackbarQueue = snackbarQueue, isClearingAllData = isClearingAllData,
        oneDriveOAuthEpoch = { oneDriveOAuthEpoch.get() },
        oauthStatuses = runtimeServices?.oauthCallbacks?.status
            ?: if (runtimeServices == null) application.oauthCallbackStatus else null,
        consumeOAuthCallbackStatus = {
            val host = runtimeServices?.oauthCallbacks
            if (host != null) host.consumeStatus() else application.consumeOAuthCallbackStatus()
        },
        oneDriveAuth = { oneDriveAuth }, writeAttemptMarker = { value, expectedEpoch ->
            writeOneDriveSignInAttemptAt(value, expectedEpoch)
        },
        rejectWhileBusy = ::rejectWhileBusy, emitSnackbar = { message -> emitSnackbar(message) }
    )

    private val readerSession: PdfReaderSessionController = PdfReaderSessionController(
        scope = viewModelScope, safeHandler = safeCoroutineHandler, strings = { deps.strings },
        libraryDao = { libraryDao }, oneDriveFiles = { oneDriveFiles }, prefs = { prefs },
        settings = settings, localFolderStatus = localFolderStatus, readerCoordinator = readerCoordinator,
        readTimestampOwner = readTimestampOwner, pdfSession = _pdfSession, pdfSwitchProgress = _pdfSwitchProgress,
        failedPdfSwitchKeys = _failedPdfSwitchKeys, localCopyMismatchPrompt = _localCopyMismatchPrompt,
        selectedItemKey = _selectedItemKey, selectedDetailLookup = selectedDetailLookup,
        activeOpenAttachmentJobs = activeOpenAttachmentJobs, isClearingAllData = isClearingAllData,
        libraryEpoch = ::libraryEpoch, isStaleClearEpoch = ::isStaleClearEpoch,
        launchWriter = ::launchClearableWriter, emitSnackbar = { message -> emitSnackbar(message) },
        emitActionable = { message, actionLabel, action -> emitSnackbar(message, actionLabel, action) },
        showAttachmentFailure = ::showAttachmentFailure, showOneDriveNotReady = ::showOneDriveNotReady,
        dismissBatchConfirm = ::dismissBatchConfirm, rejectWhileBusy = ::rejectWhileBusy,
        applyContinueReadingRecord = ::applyContinueReadingRecord, refreshCacheStats = ::refreshCacheStats,
        openSettingsFor = ::openSettingsFor, hasOneDriveSource = ::hasOneDriveSource,
        hasLocalFolderSource = ::hasLocalFolderSource, isAttachmentReallyOffline = ::isAttachmentReallyOffline,
        runtimeCoordinator = { runtimeWiring.explicitCoordinator },
        resolveViaCoordinator = { attachment, kind, redownload, resolver ->
            resolveViaCoordinator(attachment, kind, redownload, resolver)
        },
        ensureLocalMirror = { target -> attachmentActions.ensureLocalMirrorForRedownload(target) }
    )

    private val attachmentActions: AttachmentActionsController = AttachmentActionsController(
        strings = { deps.strings }, libraryDao = { libraryDao }, oneDriveFiles = { oneDriveFiles },
        pdfCache = { pdfCache }, externalOpener = { deps.externalOpener }, settings = settings,
        localFolderStatus = localFolderStatus, pdfSession = _pdfSession, selectedItemKey = _selectedItemKey,
        libraryEpoch = ::libraryEpoch, isStaleClearEpoch = ::isStaleClearEpoch,
        launchWriter = ::launchClearableWriter, emitSnackbar = { message -> emitSnackbar(message) },
        showAttachmentFailure = ::showAttachmentFailure, showOneDriveNotReady = ::showOneDriveNotReady,
        refreshCacheStats = ::refreshCacheStats, rejectWhileBusy = ::rejectWhileBusy,
        hasOneDriveSource = ::hasOneDriveSource, hasLocalFolderSource = ::hasLocalFolderSource,
        isAttachmentReallyOffline = ::isAttachmentReallyOffline,
        runtimeCoordinator = { runtimeWiring.explicitCoordinator },
        resolveViaCoordinator = { attachment, kind, redownload, resolver ->
            resolveViaCoordinator(attachment, kind, redownload, resolver)
        },
        resolveAttachmentFile = { attachment, entry -> readerSession.resolveAttachmentFile(attachment, entry) },
        showLocalFolderUnavailable = { status -> readerSession.showLocalFolderUnavailable(status) },
        isAnyPdfSourceUsable = { readerSession.isAnyPdfSourceUsable() },
        pdfTasks = readerSession.pdfTasks
    )

    private val batchController: TranslationBatchController = TranslationBatchController(
        scope = viewModelScope, safeHandler = safeCoroutineHandler, strings = { deps.strings },
        snackbarQueue = snackbarQueue, libraryDao = { libraryDao }, pdfCache = { pdfCache },
        oneDriveFiles = { oneDriveFiles }, prefs = { prefs }, settings = settings,
        localFolderStatus = localFolderStatus, selectedItemKeys = selectedItemKeys, pdfSession = _pdfSession,
        prefetchState = _prefetchState, activePrefetchJob = { activePrefetchJob },
        setActivePrefetchJob = { activePrefetchJob = it },
        libraryEpoch = ::libraryEpoch, isStaleClearEpoch = ::isStaleClearEpoch,
        launchWriter = ::launchClearableWriter, emitSnackbar = { message -> emitSnackbar(message) },
        formatAttachmentError = ::formatAttachmentError, showAttachmentFailure = ::showAttachmentFailure,
        showOneDriveNotReady = ::showOneDriveNotReady,
        showLocalFolderUnavailable = { status -> readerSession.showLocalFolderUnavailable(status) },
        refreshCacheStats = ::refreshCacheStats, rejectWhileBusy = ::rejectWhileBusy,
        hasOneDriveSource = ::hasOneDriveSource, hasLocalFolderSource = ::hasLocalFolderSource,
        isOneDriveOrMirrorConfigured = ::isOneDriveOrMirrorConfigured,
        exitListSelection = { pointers.listSelection.exit() },
        scheduleOfflineTruthRefreshAfterStops = { ownerJob, attachmentKey ->
            readerSession.scheduleOfflineTruthRefreshAfterStops(ownerJob, attachmentKey)
        },
        transferQueueSlot = transferQueueSlot,
        runtimeCoordinator = { runtimeWiring.explicitCoordinator },
        transferCoordinator = { runtimeWiring.apiCoordinator }
    )

    private val feedback = MainViewModelFeedback(
        strings = { deps.strings }, snackbarQueue = snackbarQueue, settings = settings,
        isClearingAllData = isClearingAllData, libraryDao = { libraryDao },
        openSettingsFor = ::openSettingsFor, emitSnackbar = { message -> emitSnackbar(message) }
    )

    private val accountActions: MainViewModelAccountActions = MainViewModelAccountActions(
        scope = viewModelScope, safeHandler = safeCoroutineHandler, strings = { deps.strings },
        prefs = { prefs }, boundPrefs = { boundPrefs }, libraryDao = { libraryDao },
        pdfCache = { pdfCache }, oneDriveAuth = { oneDriveAuth }, zoteroSync = { zoteroSync },
        syncProgress = syncProgress, settings = settings, settingsLoaded = settingsLoaded,
        syncState = syncState, isClearingAllData = isClearingAllData,
        isStaleClearEpoch = ::isStaleClearEpoch, libraryEpoch = ::libraryEpoch,
        clearAllEpoch = { clearAllEpoch.get() },
        advanceAccountEpoch = { zoteroAccountEpoch.incrementAndGet() },
        clearableWriters = clearableWriters, launchWriter = ::launchClearableWriter,
        emitSnackbar = { message -> emitSnackbar(message) },
        emitActionable = { message, actionLabel, action -> emitSnackbar(message, actionLabel, action) },
        openSettingsFor = ::openSettingsFor, rejectWhileBusy = ::rejectWhileBusy,
        rejectWhileBusyForSync = ::rejectWhileBusyForSync, refreshCacheStats = ::refreshCacheStats,
        refreshLocalFolderStatus = ::refreshLocalFolderStatus,
        runtimeCoordinator = { runtimeWiring.explicitCoordinator },
        runtimeGate = { runtimeWiring.maintenanceGate },
        runtimeClearAllOwner = { runtimeWiring.clearAllOwnerOrNull },
        runtimeReadingProgressRestore = ::runtimeReadingProgressRestore,
        runtimeBeginAuxiliaryMaintenance = ::runtimeBeginAuxiliaryMaintenance,
        runtimeSyncController = { runtimeWiring.syncControllerOrNull ?: if (deferredRuntime) error("Sync controller is not bound yet") else error("Sync controller is not wired") },
        checkLocalMirrorStatus = { path, strings -> OneDriveFileManager.checkLocalMirrorStatus(application, path, strings) },
        contentResolver = { application.contentResolver }, cacheDir = { application.cacheDir },
        resetSelectionAndReaderSession = { stateWiring.resetSelectionAndReaderSession() },
        endOneDriveSignInPendingNow = { endOneDriveSignInPendingNow() },
        onExternalProgressRestored = { readerSession.onExternalProgressRestored() },
        resyncLibrary = { forceFullSync -> syncLibrary(forceFullSync = forceFullSync) },
        snackbarQueue = snackbarQueue, keyChange = keyChange,
        keyValidationState = _zoteroKeyValidation,
        oneDriveAuthBrowserLabel = _oneDriveAuthBrowserLabel,
        lastRequestedFullSync = { lastRequestedFullSync },
        setLastRequestedFullSync = { lastRequestedFullSync = it },
        collapsedCollectionKeys = _collapsedCollectionKeys,
        pinnedCollectionKeys = _pinnedCollectionKeys, deferredRuntime = deferredRuntime,
        configBackupBusy = { configBackupBusy.value },
        startupRuntimeState = startupRuntimeState
    )

    private val settingsClearActions: MainViewModelSettingsClearActions = MainViewModelSettingsClearActions(
        scope = viewModelScope, safeHandler = safeCoroutineHandler, strings = { deps.strings },
        prefs = { prefs }, pointers = pointers, localFolderStatus = _localFolderStatus,
        runtimeReady = _runtimeReady, deferredRuntime = deferredRuntime, settings = settings,
        clearAllHandoff = clearAllHandoff, snackbarQueue = snackbarQueue,
        localFolderProbe = accountActions.localFolderProbe,
        cacheRefreshCoordinator = { cacheRefreshCoordinator }, pdfCache = { pdfCache },
        runtimeCoordinator = { runtimeWiring.explicitCoordinator },
        runtimeGate = { runtimeWiring.maintenanceGate },
        checkLocalMirrorStatus = { path, strings -> OneDriveFileManager.checkLocalMirrorStatus(application, path, strings) },
        rejectWhileBusy = ::rejectWhileBusy, dismissBatchConfirm = ::dismissBatchConfirm,
        configBackupBusy = { configBackupBusy.value },
        emitSnackbar = { message -> emitSnackbar(message) }
    )

    private val navigationController: MainViewModelNavigationController = MainViewModelNavigationController(
        scope = viewModelScope, safeHandler = safeCoroutineHandler, strings = { deps.strings },
        prefs = { prefs }, libraryDao = { libraryDao }, pointers = pointers,
        collapsedCollectionKeys = _collapsedCollectionKeys, pinnedCollectionKeys = _pinnedCollectionKeys,
        expandedCollectionKeys = _expandedCollectionKeys, showSettings = _showSettings,
        isSidebarVisibleOnExpanded = _isSidebarVisibleOnExpanded,
        collectionTreeNodes = collectionTreeNodes, selectionWriteback = selectionWriteback,
        settingsFocusState = settingsFocusState, settingsLoaded = settingsLoaded,
        startupRuntimeState = startupRuntimeState, deferredRuntime = deferredRuntime,
        runtimeReady = _runtimeReady, keyValidationState = _zoteroKeyValidation,
        noteOpenSession = noteOpenSession, dismissBatchConfirm = ::dismissBatchConfirm,
        closePdfReader = ::closePdfReader, refreshCacheStats = ::refreshCacheStats,
        emitSnackbar = { message -> emitSnackbar(message) },
        emitStartupFailureNotice = ::emitStartupFailureNotice,
        externalOpener = { deps.externalOpener }, oneDriveAccount = oneDriveAccount,
        settings = settings, localFolderStatus = localFolderStatus,
        offlineAttachmentKeys = _offlineAttachmentKeys
    )

    private val startupObservers: MainViewModelStartupObservers = MainViewModelStartupObservers(
        scope = viewModelScope, safeHandler = safeCoroutineHandler, strings = { deps.strings },
        deferredRuntime = deferredRuntime, settingsSlot = settingsSlot,
        syncProgressSlot = syncProgressSlot, oneDriveAccountSlot = oneDriveAccountSlot,
        downloadStatesSlot = downloadStatesSlot, downloadWaitNoticesSlot = downloadWaitNoticesSlot,
        transferQueueSlot = transferQueueSlot, pointers = pointers,
        collapsedCollectionKeys = _collapsedCollectionKeys,
        pinnedCollectionKeys = _pinnedCollectionKeys,
        continueReadingSession = _continueReadingSession,
        continueReadingDismissal = _continueReadingDismissal,
        libraryDaoSlot = libraryDaoSlot, selectionWriteback = selectionWriteback,
        snackbarQueue = snackbarQueue, prefs = { prefs }, boundPrefs = { boundPrefs },
        isClearingAllData = isClearingAllData, oneDriveFiles = { oneDriveFiles },
        localMirrorStartup = accountActions.localMirrorStartup,
        localMirrorStartupSnapshot = { state -> localMirrorStartupSnapshot(state) },
        pdfAttachmentsForCore = { core -> readerSession.pdfAttachmentsForCore(core) },
        openAttachmentInReader = { item, attachment, pdfs, pageIndex ->
            readerSession.openAttachmentInReader(item, attachment, pdfs, pageIndex)
        },
        selectItem = ::selectItem, rejectWhileBusy = ::rejectWhileBusy,
        emitSnackbar = { message -> emitSnackbar(message) },
        retryStartupRuntime = ::retryStartupRuntime, maybeFinishStartup = ::maybeFinishStartup,
        observeOAuthCallbackResults = ::observeOAuthCallbackResults,
        restoreOneDriveSignInPendingState = ::restoreOneDriveSignInPendingState,
        observeClearAllWipe = ::observeClearAllWipe,
        refreshLocalFolderStatus = ::refreshLocalFolderStatus,
        refreshOfflineTruth = ::refreshOfflineTruth,
        onAppStartupReadyForAutoSync = { application.onAppStartupReadyForAutoSync() },
        bindOwner = { owner -> clearAllHandoff.bindOwner(owner, viewModelScope) },
        runtimeSyncControllerOrNull = { runtimeWiring.syncControllerOrNull }
    )

    init {
        if (deferredRuntime) {
            // Nothing heavy is read on the constructor thread; the binder resolves preferences,
            // Room, auth and file services on IO and switches the slots on the main dispatcher.
            runtimeBinder.start()
        } else {
            observeCacheNotices()
            observeSyncCancellationNotices()
            observeOAuthCallbackResults()
            observeClearAllWipe()
            restoreOneDriveSignInPendingState()
            refreshLocalFolderStatus()
            refreshOfflineTruth()
            observeMirrorPathChanges(prefs)
            hydrateContinueReadingFromPrefs(prefs)
            observeContinueReadingValidity()
            runtimeServices?.transferCoordinator?.let { coordinator ->
                collectTransferQueue(coordinator)
                collectTransferNotices(coordinator)
            }
        }
    }

    private fun bindStartupRuntime(bound: BoundRuntime) {
        runtimeBinding.bind(bound)
        hydrateContinueReadingFromPrefs(bound.prefs)
        val registrationComplete = startupObserverGate.runSteps(startupObservers.steps(bound))
        check(registrationComplete && startupObserverGate.isComplete) {
            "startup observers incomplete"
        }
        snackbarQueue.removeTopic(STARTUP_FAILURE_TOPIC)
        maybeFinishStartup()
    }

    private fun handleStartupRuntimeFailure(error: Throwable) = startupObservers.handleStartupRuntimeFailure(error)
    private fun emitStartupFailureNotice() = startupObservers.emitStartupFailureNotice()
    private fun collectTransferQueue(coordinator: PdfTransferCoordinator) = startupObservers.collectTransferQueue(coordinator)
    private fun collectTransferNotices(coordinator: PdfTransferCoordinator) = startupObservers.collectTransferNotices(coordinator)

    fun retryStartupRuntime() {
        if (!StartupGatePolicy.canRetryStartup(deferredRuntime, runtimeBinder.state.value)) return
        runtimeBinder.retry()
    }

    private fun hydrateContinueReadingFromPrefs(prefs: AppPreferences) = startupObservers.hydrateContinueReadingFromPrefs(prefs)
    private fun applyContinueReadingRecord(record: ContinueReadingSession) = startupObservers.applyContinueReadingRecord(record)
    private fun clearContinueReadingForLibraryReset() = startupObservers.clearContinueReadingForLibraryReset()
    private fun observeContinueReadingValidity() = startupObservers.observeContinueReadingValidity()
    fun openContinueReading() = startupObservers.openContinueReading()
    fun dismissContinueReading() = startupObservers.dismissContinueReading()

    private fun maybeFinishStartup() {
        if (!deferredRuntime) return
        if (startupRuntimeState.value == StartupRuntimeState.FAILED) {
            localMirrorStartup.onLifecycle(localMirrorStartupSnapshot())
            return
        }
        if (!StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = startupSettingsArrived,
                ownerBound = startupOwnerBound,
                accountArrived = startupAccountArrived,
                isClearing = isClearingAllData.value,
                registrationComplete = startupObserverGate.isComplete,
                state = startupRuntimeState.value
            )
        ) {
            localMirrorStartup.onLifecycle(localMirrorStartupSnapshot())
            return
        }
        _settingsLoaded.value = true
        // Same main-thread step as settingsLoaded turning true: replay a staged cold-start SAF
        // pick once (the staging machine clears its slot before returning Replay; a clear,
        // failure, startup-resume clear or epoch change observed here drops it instead).
        localMirrorStartup.onLifecycle(localMirrorStartupSnapshot())
    }

    private fun observeMirrorPathChanges(prefs: AppPreferences) = startupObservers.observeMirrorPathChanges(prefs)
    private fun observeCacheNotices() = startupObservers.observeCacheNotices()
    private fun observeSyncCancellationNotices() = startupObservers.observeSyncCancellationNotices()

    private fun observeOAuthCallbackResults() = signInController.observeOAuthCallbackResults()

    private fun restoreOneDriveSignInPendingState() = signInController.restoreOneDriveSignInPendingState()

    /** Clears the waiting-for-browser UI state; the encrypted marker is written off the main thread. */
    private fun clearOneDriveSignInPendingUi() = signInController.clearOneDriveSignInPendingUi()

    /** Supersedes any earlier attempt-marker write that has not reached the encrypted store yet. */
    private fun nextOneDriveSignInAttemptEpoch(): Long = signInController.nextOneDriveSignInAttemptEpoch()

    /**
     * Writes the sign-in attempt marker through the encrypted store off the main thread. The write
     * is serialised so a late "attempt started" write can never overwrite a newer clear, and the
     * snapshot summary is refreshed because this bookkeeping setter does not publish by itself.
     */
    private suspend fun writeOneDriveSignInAttemptAt(value: Long, expectedEpoch: Long) {
        oneDriveSignInAttemptWriteMutex.withLock {
            withContext(Dispatchers.IO) {
                if (oneDriveSignInAttemptEpoch.get() != expectedEpoch) return@withContext
                prefs.oneDriveSignInAttemptAt = value
                prefs.publishSnapshotAfterBookkeeping()
            }
        }
    }

    /** Called after the authorize intent was successfully handed to a browser. */
    fun onOneDriveAuthorizeLaunched(browserLabel: String?) {
        // The browser hand-off may race a clear-all or a config-backup action: do not re-arm the
        // pending-sign-in state (and its 15-minute forged-callback window) after the credentials
        // were wiped or while an import may replace them.
        if (writeBlockReason() != null) return
        _oneDriveAuthBrowserLabel.value = browserLabel?.takeIf { it.isNotBlank() }
        // Lets the exported redirect activity distinguish a genuine late/expired callback from a
        // forged custom-scheme intent launched by another app while no sign-in was attempted. The
        // marker lives in the encrypted store, so the write runs off the main thread.
        val attemptEpoch = nextOneDriveSignInAttemptEpoch()
        viewModelScope.launch(safeCoroutineHandler) {
            writeOneDriveSignInAttemptAt(System.currentTimeMillis(), attemptEpoch)
        }
        startOneDriveSignInExpiryPolling(attemptEpoch)
    }

    private fun startOneDriveSignInExpiryPolling(attemptEpoch: Long) =
        signInController.startOneDriveSignInExpiryPolling(attemptEpoch)

    /** Coroutine callers: clears the UI state and waits for the marker clear off the main thread. */
    private suspend fun endOneDriveSignInPendingNow() = signInController.endOneDriveSignInPendingNow()

    /**
     * Clear-all removes the marker as part of [AppPreferences.clearAllSecrets]'s secret wipe. A
     * separate write here could race the container destruction, so only the UI state is cleared
     * now and any in-flight attempt write is superseded.
     */
    private fun endOneDriveSignInPendingForClearAll() = signInController.endOneDriveSignInPendingForClearAll()

    /** User-initiated cancel; keeps tokens of an already signed-in account. */
    fun cancelOneDriveSignIn() {
        // Capture the pending attempt id and clear the waiting UI synchronously, before anything
        // can suspend: a cancel resuming after a newer sign-in began must not cancel that newer
        // attempt, and only a cancel that actually matched shows "cancelled".
        OneDriveSignInCancel.begin(
            scope = viewModelScope,
            auth = oneDriveAuth,
            clearPendingUi = { clearOneDriveSignInPendingUi() },
            nextAttemptEpoch = { nextOneDriveSignInAttemptEpoch() },
            writeAttemptMarker = { value, expectedEpoch -> writeOneDriveSignInAttemptAt(value, expectedEpoch) },
            onCancelled = { emitSnackbar(deps.strings[R.string.viewmodel_onedrive_sign_in_cancelled]) },
            coroutineContext = safeCoroutineHandler
        )
    }

    /**
     * Pasted-callback channel: the browser stayed on the result page and the `zoterood://` hand
     * back never arrived. Everything is validated inside the auth manager with the same PKCE
     * state/TTL/one-time rules as a real redirect. The pasted text itself never leaves the app.
     */
    fun completeOneDriveSignInFromPastedUrl(raw: String) {
        if (rejectWhileBusy()) return
        if (raw.isBlank()) {
            emitSnackbar(deps.strings[R.string.viewmodel_onedrive_paste_link_hint])
            return
        }
        viewModelScope.launch(safeCoroutineHandler) {
            // Validation reads the pending OAuth state and may clear expired PKCE state in the
            // encrypted container, so the application hand-off runs off the main thread.
            val outcome = withContext(Dispatchers.IO) {
                val services = runtimeServices
                if (services == null) {
                    application.handlePastedOAuthCallback(raw)
                } else {
                    services.oauthCallbacks?.handlePastedCallback(raw)
                        ?: OAuthPasteResult.NotCallbackLink
                }
            }
            when (outcome) {
                OAuthPasteResult.Accepted -> Unit // Result arrives via oauthCallbackStatus.
                OAuthPasteResult.Busy -> emitSnackbar(deps.strings[R.string.viewmodel_onedrive_busy])
                is OAuthPasteResult.Rejected ->
                    emitSnackbar(userMessageForOAuthCallbackRejection(outcome.rejection, deps.strings))
                OAuthPasteResult.NotCallbackLink ->
                    emitSnackbar(deps.strings[R.string.viewmodel_onedrive_not_callback_link])
            }
        }
    }

    /** Alias kept so both blueprinted names (`…FromPastedUrl` / `…WithPastedUrl`) resolve. */
    fun completeOneDriveSignInWithPastedUrl(raw: String) {
        completeOneDriveSignInFromPastedUrl(raw)
    }

    // -------------------------------------------------------------------------
    // Navigation, Filtering & Search Actions
    // -------------------------------------------------------------------------

    fun selectFilter(filter: NavigationFilter) = navigationController.selectFilter(filter)
    fun resetToAllItems() = navigationController.resetToAllItems()
    fun searchWholeLibrary() = navigationController.searchWholeLibrary()
    fun selectCollectionByEntity(collection: CollectionEntity) = navigationController.selectCollectionByEntity(collection)
    fun selectTag(tag: String) = navigationController.selectTag(tag)
    fun toggleCollectionExpanded(collectionKey: String) = navigationController.toggleCollectionExpanded(collectionKey)
    fun updateSearchQuery(query: String) = navigationController.updateSearchQuery(query)
    fun updateTagFilterQuery(query: String) = navigationController.updateTagFilterQuery(query)
    fun updateSortOrder(order: ItemSortOrder) = navigationController.updateSortOrder(order)
    fun selectItem(itemKey: String?) = navigationController.selectItem(itemKey)
    fun enterSelectionMode(initialItemKey: String? = null) = navigationController.enterSelectionMode(initialItemKey)
    fun toggleItemSelection(itemKey: String) = navigationController.toggleItemSelection(itemKey)
    fun exitSelectionMode() = navigationController.exitSelectionMode()
    fun toggleSelectAllVisible(visibleItemKeys: Collection<String>) = navigationController.toggleSelectAllVisible(visibleItemKeys)
    fun dismissBatchConfirm() = batchController.dismissBatchConfirm()
    fun toggleExpandedSidebar() = navigationController.toggleExpandedSidebar()
    fun openSettings() = navigationController.openSettings()
    fun openSettingsFor(focus: SettingsFocus) = navigationController.openSettingsFor(focus)
    fun closeSettings() = navigationController.closeSettings()
    fun consumeSettingsFocus() = navigationController.consumeSettingsFocus()

    private val configBackupActions = ConfigBackupActionRunner(viewModelScope)

    /** True while an action started by [launchConfigBackupAction] is still running. */
    val configBackupBusy: StateFlow<Boolean> = configBackupActions.busy

    /**
     * Runs a config-backup action outside the Settings composition. An import clears the previous
     * account's local data before it writes, so an Activity rebuild (language, dark mode, font
     * size) must not cancel the coroutine halfway through.
     *
     * The action then outlives the card's own `working` state, which a rebuild discards. The gate
     * keeps a second import or export from overlapping the one still running: it refuses the new
     * action, and [configBackupBusy] lets a rebuilt card keep its actions disabled until the first
     * one has ended.
     */
    fun launchConfigBackupAction(action: suspend () -> Unit) = configBackupActions.launch(action)

    fun openNote(note: NoteEntity, parentItemTitle: String?) = navigationController.openNote(note, parentItemTitle)
    fun openNoteByKey(noteKey: String, parentItemTitle: String?) = navigationController.openNoteByKey(noteKey, parentItemTitle)
    suspend fun loadNoteSafely(noteKey: String): NoteEntity? = navigationController.loadNoteSafely(noteKey)
    fun closeNote() = navigationController.closeNote()
    fun toggleItemReadStatus(item: ItemEntity) = navigationController.toggleItemReadStatus(item)

    // -------------------------------------------------------------------------
    // Built-in PDF Reader & Attachment Management
    // -------------------------------------------------------------------------

    fun isOneDriveOrMirrorConfigured(): Boolean = navigationController.isOneDriveOrMirrorConfigured()
    private fun hasOneDriveSource(): Boolean = navigationController.hasOneDriveSource()
    private fun hasLocalFolderSource(): Boolean = navigationController.hasLocalFolderSource()
    private fun isAttachmentReallyOffline(attachment: AttachmentEntity): Boolean = navigationController.isAttachmentReallyOffline(attachment)

    fun openAttachmentInReader(
        item: ItemEntity,
        attachment: AttachmentEntity,
        allPdfAttachments: List<AttachmentEntity>
    ) = readerSession.openAttachmentInReader(item, attachment, allPdfAttachments)

    fun openAnnotationInPdf(annotation: AnnotationEntity, pageIndex: Int) =
        readerSession.openAnnotationInPdf(annotation, pageIndex)

    fun openUnverifiedLocalCopyAnyway() = readerSession.openUnverifiedLocalCopyAnyway()

    fun redownloadLocalCopyMismatch() = readerSession.redownloadLocalCopyMismatch()

    fun dismissLocalCopyMismatch() = readerSession.dismissLocalCopyMismatch()

    fun switchPdfAttachmentInReader(targetAttachment: AttachmentEntity, targetPageIndex: Int) =
        readerSession.switchPdfAttachmentInReader(targetAttachment, targetPageIndex)

    fun switchPdfAttachmentInReaderToPage(targetAttachment: AttachmentEntity, pageIndex: Int) =
        readerSession.switchPdfAttachmentInReaderToPage(targetAttachment, pageIndex)

    fun cancelPdfAttachmentSwitch() = readerSession.cancelPdfAttachmentSwitch()
    fun onPdfPageChanged(attachmentKey: String, pageIndex: Int, totalPages: Int) =
        readerSession.onPdfPageChanged(attachmentKey, pageIndex, totalPages)

    fun onPdfPageChangedFromSession(sessionGeneration: Long, attachmentKey: String, pageIndex: Int, totalPages: Int) =
        readerSession.onPdfPageChangedFromSession(sessionGeneration, attachmentKey, pageIndex, totalPages)

    fun togglePdfNightInvert(enabled: Boolean) = readerSession.togglePdfNightInvert(enabled)

    fun setPdfPaperTint(tint: PdfPaperTint) = readerSession.setPdfPaperTint(tint)

    fun setPdfKeepScreenOn(enabled: Boolean) = readerSession.setPdfKeepScreenOn(enabled)

    fun setPdfSmartFitEnabled(enabled: Boolean) = readerSession.setPdfSmartFitEnabled(enabled)

    fun togglePdfSplitNotes(enabled: Boolean) = readerSession.togglePdfSplitNotes(enabled)

    fun togglePdfTwoPageSpread(enabled: Boolean) = readerSession.togglePdfTwoPageSpread(enabled)

    fun closePdfReader() = readerSession.closePdfReader()
    fun openAttachmentExternally(
        context: Context,
        attachment: AttachmentEntity,
        title: String? = null,
        useChooser: Boolean = false
    ) = attachmentActions.openAttachmentExternally(context, attachment, title, useChooser)

    fun openFileExternally(
        context: Context,
        file: File,
        title: String? = null,
        useChooser: Boolean = false
    ) = attachmentActions.openFileExternally(context, file, title, useChooser)
    fun redownloadAttachment(attachment: AttachmentEntity) = attachmentActions.redownloadAttachment(attachment)

    fun removeAttachmentCache(attachment: AttachmentEntity) = attachmentActions.removeAttachmentCache(attachment)
    fun assignBilingualPairSide(
        item: ItemEntity,
        attachment: AttachmentEntity,
        side: BilingualPairSide
    ) = attachmentActions.assignBilingualPairSide(item, attachment, side)

    fun clearBilingualPair(item: ItemEntity) = attachmentActions.clearBilingualPair(item)

    fun cancelAttachmentDownload(attachmentKey: String) = attachmentActions.cancelAttachmentDownload(attachmentKey)
    // -------------------------------------------------------------------------
    // Manual update check (Settings only; nothing triggers it on its own)
    // -------------------------------------------------------------------------

    private val updateCheckHolder = UpdateCheckStateHolder()
    val updateCheck: StateFlow<UpdateCheckUiState> = updateCheckHolder.updateCheck

    /** The page that lists the releases; safe to open whether or not a check has run. */
    val releasesPageUrl: String
        get() = deps.appUpdates.releasesPageUrl

    /**
     * Runs one check. Its only caller is the "Check for updates" button in Settings (pinned by
     * `AppUpdateContractTest`), so each tap costs at most one request of GitHub's anonymous hourly
     * quota: a second tap while one is running does nothing.
     */
    fun checkForUpdates() {
        if (!updateCheckHolder.tryStart()) return
        viewModelScope.launch(safeCoroutineHandler) {
            try {
                updateCheckHolder.complete(deps.appUpdates.checkForUpdate())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unexpected: Exception) {
                // The card must never be left saying "checking": whatever this was, it is a failed check.
                updateCheckHolder.failUnexpected(unexpected.javaClass.simpleName)
            }
        }
    }

    fun openExternalUrl(context: Context, url: String) = navigationController.openExternalUrl(context, url)

    fun prefetchCollection(collectionKey: String, collectionName: String) =
        batchController.prefetchCollection(collectionKey, collectionName)

    /** Opens the shared translation-batch confirm card for the current list selection. */
    fun openTranslationBatchForSelection() = batchController.openTranslationBatchForSelection()

    /** Temporary scope pill on the confirm card; debounced recomputation never auto-starts. */
    fun updateBatchConfirmScope(scope: TranslationDownloadScope) =
        batchController.updateBatchConfirmScope(scope)

    /** Temporary format-priority pill on the confirm card; does not write back to Settings. */
    fun updateBatchConfirmFormatPreference(preference: TranslationFormatPreference) =
        batchController.updateBatchConfirmFormatPreference(preference)

    /** Explicit user confirmation only: no policy change or timer ever starts a batch. */
    fun confirmBatchDownload() = batchController.confirmBatchDownload()

    fun cancelCollectionPrefetch() = batchController.cancelCollectionPrefetch()

    fun cancelTransferBatch(batchId: String) = batchController.cancelTransferBatch(batchId)

    // -------------------------------------------------------------------------
    // Zotero Sync, OneDrive OAuth & Settings Actions
    // -------------------------------------------------------------------------

    fun validateAndSaveZoteroApiKey(rawApiKey: String) = accountActions.validateAndSaveZoteroApiKey(rawApiKey)


    /**
     * The user agreed to switch to the Zotero account the pending Key belongs to, after reading what
     * that deletes. The repository stores the Key and clears the previous account's local library;
     * the two waits, the pointer reset and the store all run in
     * [ZoteroKeyChangeController.confirmSwitch]. That call claims the pending question before
     * it waits.
     *
     * The consent names the account the dialog showed as the one being replaced
     * ([ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation.currentUserId]). If another
     * account is configured by the time the repository decides, the consent is not spent: nothing
     * is cleared, and nothing is stored unless the Key turns out to belong to the account
     * configured right then. A tap with no pending question does nothing. One the maintenance gate
     * refuses replaces the question with an error, so the Key has to be verified again.
     */
    fun confirmZoteroAccountSwitch() {
        if (_zoteroKeyValidation.value !is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation) {
            return
        }
        if (rejectWhileBusy()) return
        if (syncProgress.value.isRunning) {
            // The library cannot be cleared under a running sync; the confirmation is dropped so a
            // later tap cannot apply it to a library a sync has since rewritten.
            _zoteroKeyValidation.value =
                ZoteroKeyValidationUiState.Error(deps.strings[R.string.viewmodel_zotero_key_switch_blocked_sync])
            return
        }
        launchClearableWriter(name = "zotero-key-save") {
            val coordinator = runtimeWiring.explicitCoordinator
            val gate = runtimeWiring.maintenanceGate
            val lease = if (gate != null) gate.tryAcquireExclusive() else null
            if (gate != null && lease == null) {
                _zoteroKeyValidation.value = ZoteroKeyValidationUiState.Error(
                    deps.strings[R.string.viewmodel_maintenance_in_progress]
                )
                return@launchClearableWriter
            }
            var token: TransferMaintenanceToken? = null
            try {
                keyChange.confirmSwitch(
                    waitForWriters = {
                        // A confirmed account switch begins a new Zotero library generation only once the
                        // maintenance lease is actually held, so a refused switch leaves old callbacks intact.
                        zoteroAccountEpoch.incrementAndGet()
                        val startedEpoch = libraryEpoch()
                        val currentJob = coroutineContext[Job]
                        // Stop ViewModel writers other than this key-save coroutine.
                        clearableWriters.stopAll(except = currentJob) { attachmentKey ->
                            cancelOwnedDownloadOperation(
                                files = oneDriveFiles,
                                attachmentKey = attachmentKey,
                                ownerJob = null
                            )
                        }
                        startedEpoch
                    },
                    stopTransfers = {
                        // The app queue, stopped only once the controller has not stepped aside.
                        if (coordinator != null) {
                            token = coordinator.beginMaintenance(TransferMaintenanceReason.ACCOUNT_SWITCH)
                            if (!coordinator.cancelAllAndAwait()) {
                                SafeCrashRecorder.recordNonFatal(
                                    "account_switch_transfer_timeout",
                                    IllegalStateException("PDF transfers did not become idle")
                                )
                            }
                        }
                    }
                )
            } finally {
                token?.close()
                lease?.close()
            }
        }
    }

    /**
     * The user backed out of an account switch. The new Key was never stored, so dropping the
     * pending state is all it takes: the previous Key, its account and the local data stay as they
     * were. Once the switch is confirmed the question is off screen and nothing here reaches it.
     * It comes back, with its cancel, only while nothing has been cleared: when a wait of the
     * switch fails or is cancelled, or the library generation moved on while it waited, and the
     * form still shows that switch.
     */
    fun cancelZoteroAccountSwitch() {
        if (keyChange.cancelSwitch()) {
            emitSnackbar(deps.strings[R.string.data_zotero_account_switch_key_change_cancelled])
        }
    }

    fun syncLibrary(forceFullSync: Boolean = false) {
        if (rejectWhileBusyForSync()) return
        accountActions.syncLibrary(forceFullSync = forceFullSync)
    }

    fun cancelSync() = accountActions.cancelSync()
    fun retryFailedSync() = accountActions.retryFailedSync()
    fun abandonFullRefetch() = accountActions.abandonFullRefetch()
    fun saveOneDriveConfig(clientId: String, basePath: String, localMirrorPath: String) = accountActions.saveOneDriveConfig(clientId, basePath, localMirrorPath)
    fun updateLocalMirrorPath(mirrorPathOrTreeUri: String) = accountActions.updateLocalMirrorPath(mirrorPathOrTreeUri)

    /**
     * Builds the authorize intent off the main thread and delivers the result on the main thread.
     * Building it reads and rewrites the encrypted credential container (client binding and
     * pending PKCE state), so UI callers must not invoke [buildOneDriveSignInIntent] directly.
     *
     * Registered as a clearable writer so a clear-all cancels and joins it before wiping, and the
     * write gate is checked again after the write: a clear-all or config-backup action that starts
     * while the container is being rewritten must never receive a usable browser intent.
     */
    fun buildOneDriveSignInIntentAsync(clientId: String, onResult: (Result<Intent>) -> Unit) {
        if (!oneDriveSignInIntentInFlight.compareAndSet(false, true)) return
        val startedEpoch = libraryEpoch()
        val job = launchClearableWriter(name = "onedrive-sign-in-intent") {
            val result = withContext(Dispatchers.IO) {
                try {
                    buildOneDriveSignInIntent(clientId, startedEpoch)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
            // Re-check on the main thread after the IO write too: a clear-all or backup action
            // can start between the IO gate check and the callback below.
            onResult(signInIntentBlockedFailure(startedEpoch) ?: result)
        }
        // Also covers a job cancelled before its body ever starts.
        job.invokeOnCompletion { oneDriveSignInIntentInFlight.set(false) }
    }

    /**
     * Reads and rewrites the encrypted credential container; production callers go through
     * [buildOneDriveSignInIntentAsync] so this never runs on the main thread.
     */
    fun buildOneDriveSignInIntent(clientId: String): Result<Intent> =
        buildOneDriveSignInIntent(clientId, libraryEpoch())

    private fun buildOneDriveSignInIntent(
        clientId: String,
        startedEpoch: Long
    ): Result<Intent> {
        // Return the reason instead of also emitting a snackbar: the caller already surfaces
        // `Result.failure` messages, and a double snackbar would be noise.
        signInIntentBlockedFailure(startedEpoch)?.let { return it }
        val trimmed = clientId.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(
                IllegalArgumentException(deps.strings[R.string.viewmodel_onedrive_client_id_required])
            )
        }
        // First sign-in: no `prompt` so the sole signed-in Microsoft account is reused without
        // an extra account picker. Re-authorization keeps `prompt=select_account` so switching
        // accounts is explicit instead of silently reusing the browser's current session.
        val reauthorizing = oneDriveAccount.value.isSignedIn || settings.value.hasOneDriveToken
        val result = if (reauthorizing) {
            oneDriveAuth.buildReauthorizeIntent(trimmed)
        } else {
            oneDriveAuth.buildAuthorizeIntent(trimmed)
        }
        if (result.isFailure) return result
        // The client-id, PKCE and issued-client writes above are made by auth.applyAuthorize and
        // are only useful for a sign-in that may still run: a clear-all or config-backup action
        // that started meanwhile must not get this intent.
        return signInIntentBlockedFailure(startedEpoch) ?: result
    }

    /**
     * Why an authorize intent must not be handed to the browser any more, or null. The write gate
     * covers a clear-all/config-backup action running right now; the epoch catches one that
     * started and ended (or switched the Zotero account) while the container was rewritten.
     */
    private fun signInIntentBlockedFailure(startedEpoch: Long): Result<Intent>? {
        writeBlockReason()?.let { reason ->
            return Result.failure(IllegalStateException(reason))
        }
        if (isStaleClearEpoch(startedEpoch)) {
            return Result.failure(
                IllegalStateException(deps.strings[R.string.viewmodel_clearing_in_progress])
            )
        }
        return null
    }

    fun signOutOneDrive() = signInController.signOutOneDrive()

    suspend fun exportConfigBackup(
        passphrase: CharArray,
        includeReadingProgress: Boolean
    ): Result<ByteArray> = accountActions.exportConfigBackup(passphrase, includeReadingProgress)

    /**
     * Step 1 of an import: decrypts the backup and works out what applying it would do, compared
     * with the Zotero account configured on this device. Writes nothing, so backing out at the
     * confirmation that follows leaves no trace: no cleared library, no signed-out OneDrive
     * session, no half-written preference.
     *
     * A backup from another Zotero account clears the previous account's local library — including
     * read marks and reading positions, which exist only in those rows — so that case comes back
     * with [ConfigBackupImportPlan.accountSwitchConfirmation] for the user to agree to.
     */
    suspend fun inspectConfigBackup(bytes: ByteArray, passphrase: CharArray): Result<ConfigBackupImportPlan> {
        configImportBlockReason()?.let { return Result.failure(IllegalStateException(it)) }
        return withContext(Dispatchers.Default) {
            runCatching {
                configBackupImportFlow().inspect(bytes, passphrase)
            }
        }
    }

    private fun configBackupImportFlow(): ConfigBackupImportFlow = accountActions.configBackupImportFlow()

    /**
     * Step 2 of an import: applies a plan from [inspectConfigBackup]. [confirmedAccountSwitch] must
     * be true only after the user agreed to [ConfigBackupImportPlan.accountSwitchConfirmation]; the
     * account comparison is made again here, against the account configured right now, and the
     * consent only counts while the plan still describes that account. Anything else is refused
     * before anything is cleared or written.
     */
    suspend fun applyConfigBackup(
        plan: ConfigBackupImportPlan,
        confirmedAccountSwitch: Boolean
    ): Result<String> {
        configImportBlockReason()?.let { return Result.failure(IllegalStateException(it)) }
        return accountActions.applyConfigBackup(plan, confirmedAccountSwitch) { p, c ->
            configBackupImportFlow().apply(p, c)
        }
    }

    /** Why an import cannot start right now, or null. Both steps ask, so a confirmation is never requested for an import that is then refused. */
    private fun configImportBlockReason(): String? = ConfigImportGate.blockReason(
        isClearing = isClearingAllData.value,
        syncRunning = syncProgress.value.isRunning,
        keyValidation = _zoteroKeyValidation.value,
        oneDriveSignInPending = _oneDriveSignInPending.value,
        strings = deps.strings,
        // A sign-in whose authorize intent is being built off the main thread is still pending:
        // it is rewriting the client id and PKCE state and will hand the browser intent to the UI.
        oneDriveSignInBuilding = oneDriveSignInIntentInFlight.get(),
        // Credential writes must be able to reach disk; pure-preference backups are refused too
        // for one uniform, pre-decrypt entry decision.
        credentialsPersistable = { prefs.canPersistCredentials },
        clearAllNoteUnresolved = clearAllNoteUnresolved.value
    )


    fun setShowAutoTags(enabled: Boolean) = settingsClearActions.setShowAutoTags(enabled)
    fun setAutoSyncEnabled(enabled: Boolean) = settingsClearActions.setAutoSyncEnabled(enabled)

    fun cancelAllTransfers() = batchController.cancelAllTransfers()

    fun cancelTransferItem(transferId: String) = batchController.cancelTransferItem(transferId)

    fun retryTransferItem(transferId: String) = batchController.retryTransferItem(transferId)

    fun clearFinishedTransfers() = batchController.clearFinishedTransfers()

    fun consumeTransferNotice(id: Long): Boolean = batchController.consumeTransferNotice(id)

    fun setThemeMode(mode: ThemeMode) = settingsClearActions.setThemeMode(mode)
    fun setTranslationPdfFormatPreference(preference: TranslationFormatPreference) = settingsClearActions.setTranslationPdfFormatPreference(preference)
    fun setCacheLimitBytes(limitBytes: Long) = settingsClearActions.setCacheLimitBytes(limitBytes)

    fun clearAllPdfCache() = settingsClearActions.clearAllPdfCache()
    fun clearAllCredentials() = settingsClearActions.clearAllCredentials()

    private fun reportClearAllOutcome(outcome: ClearAllWipeOutcome) = settingsClearActions.reportClearAllOutcome(outcome)
    private fun enqueueClearAllNotice(notice: ClearAllOutcomeNotice) = settingsClearActions.enqueueClearAllNotice(notice)

    /**
     * Reports each wipe once, when it ends.
     *
     * The owner keeps the outcome of a wipe that ended with nobody watching. That is the one
     * resumed at start-up (it can be over before the first screen exists) and one that outlived
     * the ViewModel that started it; both are picked up here, and handed out only once.
     */
    private fun observeClearAllWipe() {
        viewModelScope.launch(safeCoroutineHandler) {
            // The queue keeps what is reported before the UI observes it, so there is nothing to wait for.
            val outcome = clearAllHandoff.takeUnreportedOutcome()
            if (outcome != null) {
                reportClearAllOutcome(outcome)
            } else if (clearAllHandoff.startupResumeRefused && clearAllHandoff.pendingNoteUnresolved.value) {
                // The start-up resume was refused and produced no outcome: without this persistent
                // warning the user would never learn the next launch wipes again.
                enqueueClearAllNotice(clearAllUnsettledNoteNotice(deps.strings))
            }
            var wasRunning = clearAllHandoff.isClearingAllData.value
            var wasNoteUnresolved = clearAllHandoff.pendingNoteUnresolved.value
            maybeFinishStartup()
            launch {
                clearAllHandoff.isClearingAllData.collect { running ->
                    if (wasRunning && !running) {
                        clearAllHandoff.takeUnreportedOutcome()?.let(::reportClearAllOutcome)
                    }
                    wasRunning = running
                    maybeFinishStartup()
                }
            }
            launch {
                clearAllHandoff.pendingNoteUnresolved.collect { unresolved ->
                    if (wasNoteUnresolved && !unresolved) {
                        snackbarQueue.removeTopic(CLEAR_ALL_NOTE_REMAINS_TOPIC)
                    }
                    wasNoteUnresolved = unresolved
                }
            }
        }
    }


    /**
     * Entry-point gate for every action that can start a writer: a clear-all, an owed wipe note
     * (only when [blockOnUnresolvedClearNote] asks; config imports ask via [configImportBlockReason]),
     * a running config-backup action, or a start-up runtime that failed or is still loading.
     */
    private fun writeBlockReason(blockOnUnresolvedClearNote: Boolean = false): String? =
        StartupGatePolicy.writeBlockReason(
            deferred = deferredRuntime,
            settingsLoaded = settingsLoaded.value,
            state = startupRuntimeState.value,
            isClearing = isClearingAllData.value,
            configBackupBusy = configBackupBusy.value,
            strings = deps.strings,
            clearAllNoteUnresolved = blockOnUnresolvedClearNote && clearAllNoteUnresolved.value
        )

    private fun rejectWhileBusy(): Boolean {
        val reason = writeBlockReason() ?: return false
        emitSnackbar(reason)
        return true
    }

    /** Same gate for starting a library sync, also refused while a wipe note is owed. */
    private fun rejectWhileBusyForSync(): Boolean {
        val reason = writeBlockReason(blockOnUnresolvedClearNote = true) ?: return false
        emitSnackbar(reason)
        return true
    }

    /**
     * Registers a ViewModel writer with [clearableWriters] and removes it on completion. The
     * registration happens right after `launch`, on the main thread, before any suspension can
     * expose the job to a clear-all running on the same dispatcher.
     */
    private fun launchClearableWriter(
        name: String,
        attachmentKey: String? = null,
        block: suspend () -> Unit
    ): Job = launchTrackedClearableWriter(
        viewModelScope, safeCoroutineHandler, clearableWriters, name, attachmentKey, block
    )

    /** True when the clear generation changed after [startedEpoch] was captured. */
    private fun isStaleClearEpoch(startedEpoch: Long): Boolean =
        isStaleLibraryEpoch(startedEpoch = startedEpoch, currentEpoch = libraryEpoch())

    fun refreshCacheStats() = settingsClearActions.refreshCacheStats()
    private fun refreshLocalFolderStatus() = settingsClearActions.refreshLocalFolderStatus()
    private fun refreshOfflineTruth() = settingsClearActions.refreshOfflineTruth()

    fun emitSnackbar(message: String) {
        snackbarQueue.enqueue(UiSnackbar(message))
    }

    /**
     * First-run guidance that stays actionable: the message names the missing prerequisite and
     * carries a "去设置" action that lands on the exact Settings card which fixes it. The guide
     * itself stays where it is, so the user can dismiss the hint and pick another path instead of
     * being silently navigated away from the first screen.
     */
    fun emitSetupHint(message: String, focus: SettingsFocus) {
        emitSnackbar(
            message = message,
            actionLabel = deps.strings[R.string.viewmodel_action_open_settings_hint],
            action = { openSettingsFor(focus) }
        )
    }

    private fun emitSnackbar(message: String, actionLabel: String, action: () -> Unit) = feedback.emitActionable(message, actionLabel, action)

    // -------------------------------------------------------------------------
    // Internal Query & Sorting Helpers
    // -------------------------------------------------------------------------

    private suspend fun persistItemLastReadAt(itemKey: String, timestamp: Long) = feedback.persistItemLastReadAt(itemKey, timestamp)

    /** Binds the projections `searchItemsCombined` builder to [dao] and this ViewModel's author-hit sink. */
    private fun searchItemsCombined(
        dao: LibraryDao,
        query: String
    ): Flow<List<ItemListRow>> = searchItemsCombined(
        query = query,
        searchFts = { ftsQuery ->
            dao.searchItemListRowsFts(ftsQuery).perfTraceFirstEmission("vm.search.fts")
        },
        searchLike = { terms ->
            val bound = MultiTermSearchSql.itemLikeSearchSql(terms)
            dao.searchItemListRowsLikeTerms(
                SimpleSQLiteQuery(bound.sql, bound.args.toTypedArray<Any?>())
            ).perfTraceFirstEmission("vm.search.like")
        },
        onError = { tag, e -> SafeCrashRecorder.recordNonFatal(tag, e) },
        onAuthorHits = { safeQuery, matchedAuthors ->
            listProjectionState.publishAuthorHits(safeQuery, matchedAuthors)
        }
    )

    private fun formatAttachmentError(error: Throwable): String = feedback.formatAttachmentError(error)

    private fun showOneDriveNotReady() = feedback.showOneDriveNotReady()

    private fun showAttachmentFailure(prefix: String?, error: Throwable) = feedback.showAttachmentFailure(prefix, error)

    internal fun debugMaintenanceExclusiveHeld(): Boolean = runtimeWiring.maintenanceGate?.isExclusiveHeld ?: false
    internal fun debugMaintenanceSharedCount(): Int = runtimeWiring.maintenanceGate?.activeSharedCount ?: 0
    internal fun debugTryAcquireExclusiveLease(): AutoCloseable? = runtimeWiring.maintenanceGate?.tryAcquireExclusive()
    internal fun debugTryAcquireSharedLease(): AutoCloseable? = runtimeWiring.maintenanceGate?.tryAcquireShared()
    internal fun debugTransferActiveCount(): Int = (runtimeWiring.explicitCoordinator?.queue?.value ?: transferQueueSlot.value).activeCount
    internal fun debugTransferMaintenanceEpoch(): Long = (runtimeWiring.explicitCoordinator?.queue?.value ?: transferQueueSlot.value).maintenanceEpoch
    internal fun debugTransferItemStateName(attachmentKey: String): String? {
        val queue = runtimeWiring.explicitCoordinator?.queue?.value ?: transferQueueSlot.value
        val state = queue.items.firstOrNull { it.attachmentKey == attachmentKey }?.state ?: return null
        return when (state) {
            TransferItemState.QUEUED -> "QUEUED"
            TransferItemState.RUNNING -> "RUNNING"
            TransferItemState.SUCCEEDED -> "SUCCEEDED"
            TransferItemState.FAILED -> "FAILED"
            TransferItemState.CANCELLED -> "CANCELLED"
            TransferItemState.SKIPPED -> "SKIPPED"
        }
    }

    class Factory(
        private val application: ZoteroOdApplication
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(MainViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return MainViewModel(
                deps = application,
                application = application,
                startupSeed = application.startupUiSeed,
                deferredRuntime = true
            ) as T
        }
    }

    companion object {
        const val UNLIMITED_CACHE_BYTES: Long = UNLIMITED_CACHE_LIMIT_BYTES // 1 TB sentinel

        @JvmStatic
        internal fun isolatedRuntimeServicesForTests(fileService: OneDriveFileService, scope: CoroutineScope): MainViewModelRuntimeServices {
            val gate = MaintenanceGate()
            val coordinator = PdfTransferCoordinator(scope, { fileService }, gate, ForegroundWorkTracker(), Dispatchers.IO)
            val clearAllData = ClearAllDataController(
                scope,
                object : ClearAllPendingMarker {
                    override val isSet: Boolean = false
                    override fun mark(): Boolean = true
                    override fun clear(): Boolean = true
                },
                wipe = { stopWriters -> stopWriters(); ClearAllWipeOutcome() },
                acquireStartLease = { gate.tryAcquireExclusive()?.let { lease -> { lease.close() } } }
            )
            return MainViewModelRuntimeServices(coordinator, gate, clearAllData)
        }

        /**
         * Guidance shown when a PDF action needs OneDrive but no usable source is configured.
         * Distinguishes "Client ID missing" from "configured but not signed in" so the user knows
         * which Settings field to act on; metadata and notes never depend on this.
         */
        internal fun oneDriveNotReadyMessage(hasClientId: Boolean, strings: AppStrings): String =
            if (hasClientId) {
                strings[R.string.viewmodel_onedrive_not_signed_in]
            } else {
                strings[R.string.viewmodel_onedrive_source_not_configured]
            }

        /**
         * Pure decision used by the persistent retry entry points (list-pane error strip and
         * sidebar footer); the failure snackbar replays what its own run's sentence says.
         *
         * A retry must replay the operation that failed: a failed full pull has to run with
         * `forceFullSync = true`, while a failed routine pull must stay incremental. The evidence,
         * strongest first:
         *
         *  - [persistedFailureIsFullRefetch]: the sync repository's record, kept next to the error
         *    it persists, that this error was left by a "re-fetch everything" that did not
         *    complete. It is the only evidence that survives the process, and it describes the
         *    very error the entry point sits on, so it also settles the case of a later run that
         *    was cancelled before it reported anything, or completed without finishing the pull.
         *  - [lastRequestedFullSync]: the mode this ViewModel last asked for. Null when it
         *    observed no attempt (a recreated ViewModel, or a process restart).
         *  - [failedProgressIsFullSync]: the failed run's own [SyncProgress.isFullSync] report,
         *    still readable from the app-scoped progress by a ViewModel that observed nothing.
         *
         * With no evidence at all the retry is incremental, so it is never broader than the
         * failed request. A failed *first* sync reports isFullSync but is requested
         * incrementally; its retry is still a full pull on the server.
         */
        internal fun nextSyncRetryMode(
            lastRequestedFullSync: Boolean?,
            failedProgressIsFullSync: Boolean,
            persistedFailureIsFullRefetch: Boolean
        ): Boolean = when {
            persistedFailureIsFullRefetch -> true
            lastRequestedFullSync == true -> true
            lastRequestedFullSync == false -> false
            failedProgressIsFullSync -> true
            else -> false
        }

        /**
         * Pure decision behind [fullRefetchPending]: the error on record and the repository's note
         * of which kind of run left it are one fact in two places, and both are needed. Without
         * the note the error is a routine failure's, which a routine sync clears. Without an
         * error there is nothing to be reminded of, whatever an old note says.
         */
        internal fun isFullRefetchPending(
            persistedError: String?,
            persistedFailureIsFullRefetch: Boolean
        ): Boolean = !persistedError.isNullOrBlank() && persistedFailureIsFullRefetch

        /**
         * Pure mapping behind [checkForUpdates]. A version reaches the card in its canonical text
         * (`1.0.2`, `1.0.2-rc.1`), built from the parsed number and never echoed from the response.
         */
        internal fun toUpdateCheckUiState(result: AppUpdateCheckResult): UpdateCheckUiState = when (result) {
            is AppUpdateCheckResult.UpToDate -> UpdateCheckUiState.UpToDate(result.latestVersion.toString())
            is AppUpdateCheckResult.Available ->
                UpdateCheckUiState.Available(result.version.toString(), result.releasePageUrl)
            is AppUpdateCheckResult.Failed -> UpdateCheckUiState.Failed(result.reason, result.detail)
        }

        internal fun buildVisibleCollectionTree(
            entries: List<CollectionWithCount>,
            expandedKeys: Set<String>,
            memberships: List<CollectionItemMembership>
        ): List<CollectionTreeNode> = buildVisibleCollectionTreeForUi(entries, expandedKeys, memberships)
    }
}
