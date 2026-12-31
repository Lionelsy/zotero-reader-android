package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.asClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferPriority
import java.io.File
import kotlinx.coroutines.CancellationException

internal class MainViewModelRuntimeWiring(
    private val deferredRuntime: Boolean,
    private val runtimeServices: MainViewModelRuntimeServices?,
    private val boundCoordinator: () -> PdfTransferCoordinator? = { null },
    private val boundGate: () -> MaintenanceGate? = { null },
    private val boundClearAllOwner: () -> ClearAllDataOwner? = { null },
    private val boundSyncController: () -> SyncController? = { null },
    private val applicationCoordinator: () -> PdfTransferCoordinator? = { null },
    private val applicationClearAllOwner: () -> ClearAllDataOwner? = { null },
    private val applicationSyncController: () -> SyncController? = { null }
) {
    init {
        require(runtimeServices == null || !deferredRuntime) {
            "runtimeServices cannot be combined with deferredRuntime"
        }
    }

    val explicitCoordinator: PdfTransferCoordinator?
        get() = boundCoordinator() ?: runtimeServices?.transferCoordinator

    val apiCoordinator: PdfTransferCoordinator?
        get() = boundCoordinator() ?: runtimeServices?.transferCoordinator
            ?: if (runtimeServices == null && !deferredRuntime) applicationCoordinator() else null

    val maintenanceGate: MaintenanceGate?
        get() = boundGate() ?: runtimeServices?.maintenanceGate

    val handoffOwner: ClearAllDataOwner?
        get() = when {
            deferredRuntime -> null
            runtimeServices != null -> runtimeServices.clearAllData?.asClearAllDataOwner()
            else -> applicationClearAllOwner()
        }

    val clearAllOwnerOrNull: ClearAllDataOwner?
        get() = boundClearAllOwner()
            ?: runtimeServices?.clearAllData?.asClearAllDataOwner()
            ?: if (runtimeServices == null) applicationClearAllOwner() else null

    val syncControllerOrNull: SyncController?
        get() = boundSyncController() ?: runtimeServices?.syncController
            ?: if (runtimeServices == null && !deferredRuntime) applicationSyncController() else null

    val usesLegacyApplicationRuntime: Boolean
        get() = runtimeServices == null
}

internal suspend fun resolveInteractiveTransfer(
    coordinator: PdfTransferCoordinator?,
    attachment: AttachmentEntity,
    kind: TransferKind,
    redownload: Boolean = false,
    resolver: suspend () -> Result<File>
): Result<File> {
    if (coordinator == null) return resolver()
    val handle = coordinator.enqueue(
        attachment = attachment,
        kind = kind,
        priority = when (kind) {
            TransferKind.READER_OPEN,
            TransferKind.REDOWNLOAD,
            TransferKind.EXTERNAL_OPEN -> TransferPriority.INTERACTIVE
            TransferKind.TRANSLATION_BATCH -> TransferPriority.USER_BATCH
            TransferKind.COLLECTION_PREFETCH -> TransferPriority.PREFETCH
        },
        redownload = redownload,
        resolver = resolver
    )
    return try {
        handle.result.await()
    } catch (ce: CancellationException) {
        // Dropping a waiter only withdraws this caller's interest; the queue item continues.
        throw ce
    }
}
