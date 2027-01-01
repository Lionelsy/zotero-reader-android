package io.github.lionelsy.zoteroreader.ui

/**
 * Request-token policy for the translation batch confirmation card: every new plan or policy
 * update takes a fresh token, only the newest non-stale request stays current, and dismissing
 * invalidates both the pending plan and the ability to confirm it. Plain Kotlin so the token and
 * epoch rules are testable without Android.
 */
internal class BatchConfirmGate {
    private var token = 0L
    private var pendingToken: Long? = null
    private var startedEpoch = 0L

    /** Starts a new plan for [startedEpoch] and returns its request id; older ids stop matching. */
    fun begin(startedEpoch: Long): Long {
        token += 1
        pendingToken = token
        this.startedEpoch = startedEpoch
        return token
    }

    /** Invalidates the pending request and advances the token so a late plan cannot land. */
    fun dismiss() {
        token += 1
        pendingToken = null
    }

    /** True only while [requestId] is the latest request for [startedEpoch] and not stale. */
    fun isCurrent(requestId: Long, startedEpoch: Long, isStale: Boolean): Boolean =
        !isStale &&
            pendingToken != null &&
            requestId == pendingToken &&
            startedEpoch == this.startedEpoch

    /** True only while [requestId] is the pending request that may still be confirmed. */
    fun canConfirm(requestId: Long): Boolean =
        pendingToken != null && requestId == pendingToken
}
