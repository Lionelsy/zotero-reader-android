package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.StartupUiSeed
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.asClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The services resolved by the deferred startup bind, published to the ViewModel in one step. */
internal data class BoundRuntime(
    val prefs: AppPreferences,
    val libraryDao: LibraryDao,
    val zoteroSync: ZoteroSyncService,
    val oneDriveAuth: OneDriveAuthService,
    val oneDriveFiles: OneDriveFileService,
    val pdfCache: PdfCacheService,
    val clearAllOwner: ClearAllDataOwner,
    val syncController: SyncController,
    val transferCoordinator: PdfTransferCoordinator,
    val maintenanceGate: MaintenanceGate
)

/**
 * Owns the runtime graph the ViewModel binds against: the `@Volatile` bound fields, the DAO slot,
 * the service getters, the deferred startup placeholder slots and the [StartupRuntimeBinder]
 * factory. With `deferredRuntime = false` every getter reads [deps] directly (legacy and tests);
 * with `deferredRuntime = true` the constructor reads only [startupSeed] and no service getter may
 * be used before [bind] has published the bound graph.
 */
internal class MainViewModelRuntimeBinding(
    private val deps: AppDependencies,
    private val application: ZoteroOdApplication,
    private val deferredRuntime: Boolean,
    private val startupSeed: StartupUiSeed?,
    scope: CoroutineScope,
    onBound: (BoundRuntime) -> Unit,
    onFailure: (Throwable) -> Unit
) {
    @Volatile
    var boundPrefs: AppPreferences? = null
        private set

    @Volatile
    private var boundZoteroSync: ZoteroSyncService? = null

    @Volatile
    private var boundOneDriveAuth: OneDriveAuthService? = null

    @Volatile
    private var boundOneDriveFiles: OneDriveFileService? = null

    @Volatile
    private var boundPdfCache: PdfCacheService? = null

    @Volatile
    var boundClearAllOwner: ClearAllDataOwner? = null
        private set

    @Volatile
    var boundSyncController: SyncController? = null
        private set

    @Volatile
    var boundTransferCoordinator: PdfTransferCoordinator? = null
        private set

    @Volatile
    var boundMaintenanceGate: MaintenanceGate? = null
        private set

    val libraryDaoSlot = MutableStateFlow<LibraryDao?>(
        if (deferredRuntime) null else deps.database.libraryDao()
    )

    val libraryDao: LibraryDao
        get() = libraryDaoSlot.value ?: error("Library database is not bound yet")

    val prefs: AppPreferences
        get() = boundPrefs ?: if (deferredRuntime) {
            error("Preferences are not bound yet")
        } else {
            deps.prefs
        }

    val zoteroSync: ZoteroSyncService
        get() = boundZoteroSync ?: if (deferredRuntime) {
            error("Zotero sync is not bound yet")
        } else {
            deps.zoteroSync
        }

    val oneDriveAuth: OneDriveAuthService
        get() = boundOneDriveAuth ?: if (deferredRuntime) {
            error("OneDrive auth is not bound yet")
        } else {
            deps.oneDriveAuth
        }

    val oneDriveFiles: OneDriveFileService
        get() = boundOneDriveFiles ?: if (deferredRuntime) {
            error("OneDrive files are not bound yet")
        } else {
            deps.oneDriveFiles
        }

    val pdfCache: PdfCacheService
        get() = boundPdfCache ?: if (deferredRuntime) {
            error("PDF cache is not bound yet")
        } else {
            deps.pdfCache
        }

    val runtimeReady: MutableStateFlow<Boolean> = MutableStateFlow(!deferredRuntime)
    val settingsLoadedFlow: MutableStateFlow<Boolean> = MutableStateFlow(!deferredRuntime)
    val settingsLoaded: StateFlow<Boolean> = settingsLoadedFlow.asStateFlow()

    val transferQueueSlot: MutableStateFlow<TransferQueueSnapshot> =
        MutableStateFlow(TransferQueueSnapshot())
    val transferQueue: StateFlow<TransferQueueSnapshot> = transferQueueSlot.asStateFlow()

    val settingsSlot: MutableStateFlow<AppSettingsSnapshot>? = if (deferredRuntime) {
        MutableStateFlow(requireNotNull(startupSeed).toPlaceholderSettings())
    } else {
        null
    }
    val settings: StateFlow<AppSettingsSnapshot> = settingsSlot ?: prefs.settingsFlow

    val syncProgressSlot: MutableStateFlow<SyncProgress>? = if (deferredRuntime) {
        MutableStateFlow(SyncProgress())
    } else {
        null
    }
    val syncProgress: StateFlow<SyncProgress> = syncProgressSlot ?: zoteroSync.syncProgress

    val oneDriveAccountSlot: MutableStateFlow<OneDriveAccountInfo>? = if (deferredRuntime) {
        MutableStateFlow(requireNotNull(startupSeed).toPlaceholderAccount())
    } else {
        null
    }
    val oneDriveAccount: StateFlow<OneDriveAccountInfo> =
        oneDriveAccountSlot ?: oneDriveAuth.accountState

    val downloadStatesSlot: MutableStateFlow<Map<String, DownloadState>>? = if (deferredRuntime) {
        MutableStateFlow(emptyMap())
    } else {
        null
    }
    val downloadStates: StateFlow<Map<String, DownloadState>> =
        downloadStatesSlot ?: oneDriveFiles.downloadStates

    val downloadWaitNoticesSlot: MutableStateFlow<Map<String, DownloadWaitNotice>>? = if (deferredRuntime) {
        MutableStateFlow(emptyMap())
    } else {
        null
    }
    val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>> =
        downloadWaitNoticesSlot ?: downloadWaitNoticesOf(oneDriveFiles)

    val startupBinder = StartupRuntimeBinder<BoundRuntime>(
        scope = scope,
        load = {
            BoundRuntime(
                prefs = deps.prefs,
                libraryDao = deps.database.libraryDao(),
                zoteroSync = deps.zoteroSync,
                oneDriveAuth = deps.oneDriveAuth,
                oneDriveFiles = deps.oneDriveFiles,
                pdfCache = deps.pdfCache,
                clearAllOwner = application.clearAllData.asClearAllDataOwner(),
                syncController = application.syncController,
                transferCoordinator = application.transferCoordinator,
                maintenanceGate = application.maintenanceGate
            )
        },
        onLoaded = { result ->
            result.fold(
                onSuccess = { bound ->
                    try {
                        onBound(bound)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (error: Throwable) {
                        onFailure(error)
                        throw error
                    }
                },
                onFailure = { error -> onFailure(error) }
            )
        }
    )

    val startupRuntimeState: StateFlow<StartupRuntimeState> =
        if (deferredRuntime) startupBinder.state
        else MutableStateFlow(StartupRuntimeState.READY).asStateFlow()

    fun bind(bound: BoundRuntime) {
        boundPrefs = bound.prefs
        boundZoteroSync = bound.zoteroSync
        boundOneDriveAuth = bound.oneDriveAuth
        boundOneDriveFiles = bound.oneDriveFiles
        boundPdfCache = bound.pdfCache
        boundClearAllOwner = bound.clearAllOwner
        boundSyncController = bound.syncController
        boundTransferCoordinator = bound.transferCoordinator
        boundMaintenanceGate = bound.maintenanceGate
        // Publish the DAO last so DAO-backed projections observe a fully bound prefs/auth graph.
        libraryDaoSlot.value = bound.libraryDao
        runtimeReady.value = true
    }
}
