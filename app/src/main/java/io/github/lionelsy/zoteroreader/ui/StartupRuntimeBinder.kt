package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Observable lifecycle of [StartupRuntimeBinder]; a cancelled attempt stays [LOADING]. */
enum class StartupRuntimeState { LOADING, READY, FAILED }

/**
 * Starts one deferred startup bind without running [load] on the caller's thread. [start] returns
 * immediately; [load] runs on [ioDispatcher], and [onLoaded] is delivered back in [scope]'s
 * context so the ViewModel can publish its slots on the main dispatcher. Only one attempt runs at
 * a time, [retry] is accepted only after [StartupRuntimeState.FAILED], a non-cancellation failure
 * of [onLoaded] is published as [StartupRuntimeState.FAILED], and a cancellation thrown by either
 * callback keeps the current state and clears the active attempt.
 */
internal class StartupRuntimeBinder<T>(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val load: () -> T,
    private val onLoaded: (Result<T>) -> Unit
) {
    private val _state = MutableStateFlow(StartupRuntimeState.LOADING)
    val state: StateFlow<StartupRuntimeState> = _state.asStateFlow()
    private val lock = Any()
    private var started = false
    private var nextAttemptId = 0L
    private var activeAttemptId: Long? = null

    fun start() { launchAttempt(beginAttempt(allowRetry = false) ?: return) }
    fun retry() { launchAttempt(beginAttempt(allowRetry = true) ?: return) }

    private fun beginAttempt(allowRetry: Boolean): Long? {
        return synchronized(lock) {
            if (!started) {
                if (allowRetry) return null
                started = true
            } else if (!allowRetry || activeAttemptId != null ||
                _state.value != StartupRuntimeState.FAILED
            ) return null
            val id = ++nextAttemptId
            activeAttemptId = id
            _state.value = StartupRuntimeState.LOADING
            id
        }
    }

    private fun launchAttempt(attemptId: Long) {
        scope.launch {
            try {
                val result = try {
                    Result.success(withContext(ioDispatcher) { load() })
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                val callbackFailure = try {
                    onLoaded(result); null
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    t
                }
                completeAttempt(
                    attemptId,
                    if (result.isSuccess && callbackFailure != null) Result.failure(callbackFailure) else result
                )
            } catch (ce: CancellationException) {
                cancelAttempt(attemptId)
                throw ce
            }
        }
    }

    private fun completeAttempt(attemptId: Long, outcome: Result<T>) {
        synchronized(lock) {
            if (activeAttemptId != attemptId) return
            activeAttemptId = null
            _state.value = if (outcome.isSuccess) StartupRuntimeState.READY else StartupRuntimeState.FAILED
        }
    }

    private fun cancelAttempt(attemptId: Long) {
        synchronized(lock) { if (activeAttemptId == attemptId) activeAttemptId = null }
    }
}
