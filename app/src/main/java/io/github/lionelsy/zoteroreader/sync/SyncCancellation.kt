package io.github.lionelsy.zoteroreader.sync

import kotlinx.coroutines.flow.StateFlow

/** Why a sync run was cancelled; decides the feedback shown to the user. */
enum class SyncCancelReason {
    USER,
    SYSTEM_TIMEOUT
}

/** One cancellation that still needs to be shown to the UI. */
data class SyncCancellationNotice(
    val id: Long,
    val reason: SyncCancelReason
)

/**
 * Observable queue of sync cancellation notices. Implemented by the application-scoped
 * [SyncController] so a cancellation issued from the notification survives an absent screen; the
 * UI consumes each notice after turning it into feedback.
 */
interface SyncCancellationNoticeSource {
    /** Pending notices, oldest first. A notice is never dropped before it is consumed. */
    val cancellationNotices: StateFlow<List<SyncCancellationNotice>>

    /** Removes the notice with [id]; returns true when it was pending. */
    fun consumeNotice(id: Long): Boolean
}
