package io.github.lionelsy.zoteroreader.sync.transfer

/** Scheduling priority of one PDF transfer. Interactive opens may use the reserved slot. */
enum class TransferPriority {
    INTERACTIVE,
    USER_BATCH,
    PREFETCH
}

enum class TransferKind {
    READER_OPEN,
    REDOWNLOAD,
    EXTERNAL_OPEN,
    TRANSLATION_BATCH,
    COLLECTION_PREFETCH
}

enum class TransferItemState {
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
    SKIPPED
}

enum class TransferBatchState {
    PLANNING,
    RUNNING,
    COMPLETED,
    COMPLETED_WITH_FAILURES,
    CANCELLED
}

/** Why a transfer task ended without success. */
enum class TransferCancelReason {
    USER,
    SYSTEM_TIMEOUT,
    CLEAR_ALL,
    ACCOUNT_SWITCH,
    CLEAR_PDF_CACHE,
    REMOVE_ATTACHMENT,
    MAINTENANCE
}

data class TransferItemSnapshot(
    val id: String,
    val attachmentKey: String,
    val displayName: String,
    val kind: TransferKind,
    val priority: TransferPriority,
    val state: TransferItemState,
    val queuePosition: Int? = null,
    val bytesDownloaded: Long = 0L,
    val bytesTotal: Long? = null,
    val failureMessage: String? = null,
    val retryable: Boolean = true,
    val batchId: String? = null,
    /** Backoff/wait reason from the file manager, when one is published for this key. */
    val waitReason: String? = null
)

data class TransferBatchSnapshot(
    val id: String,
    val label: String,
    val kind: TransferKind,
    val state: TransferBatchState,
    val completedCount: Int,
    val failedCount: Int,
    val skippedCount: Int,
    val totalCount: Int,
    val policySummary: String? = null
) {
    val finishedCount: Int
        get() = completedCount + failedCount + skippedCount
    val isTerminal: Boolean
        get() = state == TransferBatchState.COMPLETED ||
            state == TransferBatchState.COMPLETED_WITH_FAILURES ||
            state == TransferBatchState.CANCELLED
}

data class TransferQueueSnapshot(
    val items: List<TransferItemSnapshot> = emptyList(),
    val batches: List<TransferBatchSnapshot> = emptyList(),
    val activeCount: Int = 0,
    val queuedCount: Int = 0,
    val failedCount: Int = 0,
    /** Incremented by maintenance/clear/account-switch boundaries to discard late callbacks. */
    val maintenanceEpoch: Long = 0L
) {
    val hasActiveWork: Boolean
        get() = activeCount > 0 || queuedCount > 0
    val totalCount: Int
        get() = items.count { it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING } +
            items.count {
                it.state == TransferItemState.SUCCEEDED ||
                    it.state == TransferItemState.FAILED ||
                    it.state == TransferItemState.SKIPPED
            }
}
