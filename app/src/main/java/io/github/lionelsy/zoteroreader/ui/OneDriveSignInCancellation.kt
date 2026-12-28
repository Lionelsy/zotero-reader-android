package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One user-initiated cancel frozen when the Cancel button was tapped. [prepare] runs
 * synchronously on the caller's thread: captures the auth layer's pending attempt id before
 * anything can suspend, clears the waiting UI and advances the marker epoch. The suspend body
 * clears the redirect-window marker then asks the auth layer to cancel only that captured
 * attempt, off the caller's thread; resuming after a newer sign-in sees a stale id, leaves the
 * new PKCE untouched and shows no "cancelled" notice. [begin] is the single production entry
 * point: it freezes the cancel synchronously and launches [run] in the given scope, so JVM tests
 * can exercise the exact ordering MainViewModel relies on. Kept apart from [MainViewModel].
 */
internal class OneDriveSignInCancel private constructor(
    val attemptId: Long,
    private val attemptEpoch: Long,
    private val writeAttemptMarker: suspend (value: Long, expectedEpoch: Long) -> Unit,
    private val auth: OneDriveAuthService,
    private val onCancelled: () -> Unit,
    private val ioDispatcher: CoroutineDispatcher
) {
    suspend fun run() {
        writeAttemptMarker(0L, attemptEpoch)
        val cancelled = withContext(ioDispatcher) {
            auth.cancelPendingOAuthSession(attemptId)
        }
        if (cancelled) {
            onCancelled()
        }
    }

    companion object {
        fun prepare(
            auth: OneDriveAuthService,
            clearPendingUi: () -> Unit,
            nextAttemptEpoch: () -> Long,
            writeAttemptMarker: suspend (value: Long, expectedEpoch: Long) -> Unit,
            onCancelled: () -> Unit,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO
        ): OneDriveSignInCancel {
            val attemptId = auth.pendingOAuthAttemptId()
            clearPendingUi()
            val attemptEpoch = nextAttemptEpoch()
            return OneDriveSignInCancel(
                attemptId = attemptId,
                attemptEpoch = attemptEpoch,
                writeAttemptMarker = writeAttemptMarker,
                auth = auth,
                onCancelled = onCancelled,
                ioDispatcher = ioDispatcher
            )
        }

        /**
         * Freezes the pending attempt synchronously on the caller's thread, then runs the cancel
         * in [scope]; [coroutineContext] carries the caller's exception handler. MainViewModel's
         * whole cancel entry point is one call to this function. Returns the launched [Job].
         */
        fun begin(
            scope: CoroutineScope,
            auth: OneDriveAuthService,
            clearPendingUi: () -> Unit,
            nextAttemptEpoch: () -> Long,
            writeAttemptMarker: suspend (value: Long, expectedEpoch: Long) -> Unit,
            onCancelled: () -> Unit,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            coroutineContext: CoroutineContext = EmptyCoroutineContext
        ): Job {
            val cancel = prepare(
                auth = auth,
                clearPendingUi = clearPendingUi,
                nextAttemptEpoch = nextAttemptEpoch,
                writeAttemptMarker = writeAttemptMarker,
                onCancelled = onCancelled,
                ioDispatcher = ioDispatcher
            )
            return scope.launch(coroutineContext) { cancel.run() }
        }
    }
}
