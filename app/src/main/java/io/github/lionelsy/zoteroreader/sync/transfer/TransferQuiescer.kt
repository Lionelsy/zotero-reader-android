package io.github.lionelsy.zoteroreader.sync.transfer

/** Why the coordinator entered maintenance and stopped accepting/keeping transfers. */
enum class TransferMaintenanceReason {
    CLEAR_ALL,
    ACCOUNT_SWITCH,
    CLEAR_PDF_CACHE,
    CONFIG_BACKUP,
    REMOVE_ATTACHMENT
}

/** Ownership token for a coordinator maintenance window; closing is idempotent. */
interface TransferMaintenanceToken : AutoCloseable {
    override fun close()
}

/** Queue-level quiescing contract; file safety stays entirely in OneDriveFileManager. */
interface TransferQuiescer {
    fun beginMaintenance(reason: TransferMaintenanceReason): TransferMaintenanceToken

    /**
     * Cancels every queued/running item with normal-cancel semantics (never a cache wipe) and
     * waits up to [timeoutMillis] for the operations to leave.
     */
    suspend fun cancelAllAndAwait(timeoutMillis: Long = 10_000L): Boolean

    suspend fun awaitIdle(timeoutMillis: Long = 10_000L): Boolean
}

/** Raised when a transfer request is refused because of maintenance or a key-level removal. */
class TransferMaintenanceException(
    message: String = "PDF transfer refused while maintenance is active"
) : IllegalStateException(message)
