package io.github.lionelsy.zoteroreader.data.zotero

/**
 * Fixed diagnostics for P1-6 FTS repair. Callers never pass raw throwables/messages (D4):
 * the recorded throwable is always a fresh IllegalStateException with a fixed message.
 */
internal object FtsRepairDiagnostics {
    const val TAG = "zotero_fts_repair_after_interrupt"   // 33 chars (<= 48)
    const val MESSAGE = "deferred FTS repair failed"

    /** Best-effort record; only OutOfMemoryError from the recorder is swallowed. */
    fun recordFtsRepairFailure(record: (String, Throwable) -> Unit) {
        try {
            record(TAG, IllegalStateException(MESSAGE))
        } catch (_: OutOfMemoryError) {
            // Recording must never mask the original failure/cancellation.
        }
    }
}
