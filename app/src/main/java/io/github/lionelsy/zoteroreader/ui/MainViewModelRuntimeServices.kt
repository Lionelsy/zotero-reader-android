package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.OAuthCallbackStatus
import io.github.lionelsy.zoteroreader.OAuthPasteResult
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestore
import io.github.lionelsy.zoteroreader.sync.ClearAllDataController
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import kotlinx.coroutines.flow.StateFlow

class MainViewModelRuntimeServices(
    val transferCoordinator: PdfTransferCoordinator? = null,
    val maintenanceGate: MaintenanceGate? = null,
    val clearAllData: ClearAllDataController? = null,
    val syncController: SyncController? = null,
    val oauthCallbacks: OAuthCallbackHost? = null,
    val beginAuxiliaryMaintenance: (() -> () -> Unit)? = null,
    val readingProgress: ReadingProgressRestore? = null
)

interface OAuthCallbackHost {
    val status: StateFlow<OAuthCallbackStatus>
    fun consumeStatus()
    fun handlePastedCallback(raw: String): OAuthPasteResult
    fun cancelCallbacks()
}
