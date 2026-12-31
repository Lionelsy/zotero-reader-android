package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.OAuthCallbackStatus
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val ONE_DRIVE_SIGN_IN_POLL_INTERVAL_MS = 5_000L

/**
 * Owns the OneDrive OAuth state that is not pinned to the ViewModel's authorize-intent and
 * pasted-callback entry points: callback status observation, the waiting-for-browser pending
 * flag and expiry polling, the attempt-marker epoch bookkeeping and sign-out. Every dependency is
 * a value, flow or lambda resolved by the ViewModel; the constructor touches no preference,
 * database, string resource or encrypted store.
 */
internal class OneDriveSignInController(
    private val scope: CoroutineScope,
    private val safeHandler: CoroutineExceptionHandler,
    private val strings: () -> AppStrings,
    private val snackbarQueue: SnackbarQueue,
    private val isClearingAllData: StateFlow<Boolean>,
    private val oneDriveOAuthEpoch: () -> Long,
    private val oauthStatuses: StateFlow<OAuthCallbackStatus>?,
    private val consumeOAuthCallbackStatus: () -> Unit,
    private val oneDriveAuth: () -> OneDriveAuthService,
    private val writeAttemptMarker: suspend (Long, Long) -> Unit,
    private val rejectWhileBusy: () -> Boolean,
    private val emitSnackbar: (String) -> Unit
) {
    private val _pending = MutableStateFlow(false)
    val pending: StateFlow<Boolean> = _pending.asStateFlow()

    /** Serialises the encrypted sign-in-attempt marker writes off the main thread. */
    val writeMutex: Mutex = Mutex()

    /** Supersedes earlier attempt-marker writes when a newer start/cancel/clear takes over. */
    val attemptEpoch: AtomicLong = AtomicLong(0L)

    /** Prevents two taps while the authorize intent is being built off the main thread. */
    val intentInFlight: AtomicBoolean = AtomicBoolean(false)

    private var signInExpiryPollJob: Job? = null

    /**
     * Clear-generation captured when the app-level OAuth exchange reported `Processing`, and
     * whether that report arrived while a clear-all was already running. Both are read only on the
     * main dispatcher (StateFlow collector); they let [observeOAuthCallbackResults] recognize a
     * `Success` that belongs to a sign-in started before/at the wipe even though the exchange
     * itself lives in the Application scope and cannot be cancelled from here.
     */
    private var oauthCallbackEpoch: Long? = null
    private var oauthCallbackStartedWhileClearing = false

    fun observeOAuthCallbackResults() {
        val statuses = oauthStatuses ?: return
        scope.launch(safeHandler) {
            statuses.collect { status ->
                when (status) {
                    OAuthCallbackStatus.Idle -> Unit
                    OAuthCallbackStatus.Processing -> {
                        // The exchange runs in the Application scope and has no cancellation
                        // handle this ViewModel can reach. Remember which clear generation it
                        // belongs to so a late Success can be recognized and discarded instead of
                        // resurrecting a signed-in UI after the wipe.
                        oauthCallbackEpoch = oneDriveOAuthEpoch()
                        oauthCallbackStartedWhileClearing = isClearingAllData.value
                        snackbarQueue.enqueue(
                            UiSnackbar(
                                strings()[R.string.viewmodel_onedrive_finishing_sign_in],
                                topic = OAUTH_PROCESSING_TOPIC
                            )
                        )
                    }
                    is OAuthCallbackStatus.Success -> {
                        snackbarQueue.removeTopic(OAUTH_PROCESSING_TOPIC)
                        val stale = consumeOAuthGeneration()
                        if (stale) {
                            consumeOAuthCallbackStatus()
                            // The exchange wrote tokens/profile after the wipe. It cannot be
                            // cancelled from here, so erase its result again rather than showing
                            // "connected" over an empty credential store.
                            scope.launch(safeHandler) {
                                try {
                                    oneDriveAuth().signOut()
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (t: Throwable) {
                                    SafeCrashRecorder.recordNonFatal("clear_all_stale_oauth", t)
                                }
                            }
                            emitSnackbar(strings()[R.string.viewmodel_onedrive_stale_result_cleared])
                        } else {
                            endOneDriveSignInPendingNow()
                            val identity = status.account.email
                                ?: status.account.displayName
                                ?: strings()[R.string.viewmodel_microsoft_account]
                            emitSnackbar(
                                strings().format(R.string.viewmodel_onedrive_connected, identity)
                            )
                            consumeOAuthCallbackStatus()
                        }
                    }
                    is OAuthCallbackStatus.Failure -> {
                        snackbarQueue.removeTopic(OAUTH_PROCESSING_TOPIC)
                        val stale = consumeOAuthGeneration()
                        if (stale) {
                            consumeOAuthCallbackStatus()
                            emitSnackbar(strings()[R.string.viewmodel_onedrive_stale_result_ignored])
                        } else {
                            endOneDriveSignInPendingNow()
                            emitSnackbar(status.message)
                            consumeOAuthCallbackStatus()
                        }
                    }
                }
            }
        }
    }

    /**
     * True when the currently reported OAuth result belongs to a sign-in that started before (or
     * during) a clear-all: the generation differs, the exchange began while clearing, or the clear
     * is still running. Resets the per-exchange markers so the next `Processing` starts clean.
     */
    private fun consumeOAuthGeneration(): Boolean {
        val startedEpoch = oauthCallbackEpoch
        oauthCallbackEpoch = null
        val startedWhileClearing = oauthCallbackStartedWhileClearing
        oauthCallbackStartedWhileClearing = false
        if (startedEpoch == null) {
            // No `Processing` was observed (e.g. the result predates this ViewModel). It is only
            // stale if a clear is running right now.
            return startedWhileClearing || isClearingAllData.value
        }
        return isStaleClearResult(
            resultEpoch = startedEpoch,
            currentEpoch = oneDriveOAuthEpoch(),
            startedWhileClearing = startedWhileClearing,
            clearingNow = isClearingAllData.value
        )
    }

    /**
     * Restores the "waiting for browser" panel after process death while a PKCE session is still
     * inside its 10-minute TTL. Browser label is unknown in that case (harmless).
     */
    fun restoreOneDriveSignInPendingState() {
        scope.launch(safeHandler) {
            val active = withContext(Dispatchers.IO) {
                runCatching { oneDriveAuth().hasActiveOAuthSession() }.getOrDefault(false)
            }
            if (active) {
                startOneDriveSignInExpiryPolling()
            }
        }
    }

    /** Clears the waiting-for-browser UI state; the encrypted marker is written off the main thread. */
    fun clearOneDriveSignInPendingUi() {
        signInExpiryPollJob?.cancel()
        signInExpiryPollJob = null
        _pending.value = false
    }

    /** Supersedes any earlier attempt-marker write that has not reached the encrypted store yet. */
    fun nextOneDriveSignInAttemptEpoch(): Long =
        attemptEpoch.incrementAndGet()

    fun startOneDriveSignInExpiryPolling(
        attemptEpoch: Long = this.attemptEpoch.get()
    ) {
        val attemptCounter = this.attemptEpoch
        _pending.value = true
        signInExpiryPollJob?.cancel()
        signInExpiryPollJob = scope.launch(safeHandler) {
            while (isActive) {
                delay(ONE_DRIVE_SIGN_IN_POLL_INTERVAL_MS)
                val active = withContext(Dispatchers.IO) {
                    runCatching { oneDriveAuth().hasActiveOAuthSession() }.getOrDefault(false)
                }
                if (!active) {
                    // A newer sign-in or cancel superseded this poll; leave its state alone.
                    if (attemptEpoch == attemptCounter.get()) {
                        _pending.value = false
                        // The PKCE session expired naturally; close the exported-callback window
                        // too, otherwise a forged/late redirect can toast for the rest of the
                        // 15-minute attempt window after the 10-minute PKCE TTL.
                        writeAttemptMarker(0L, attemptEpoch)
                        signInExpiryPollJob = null
                    }
                    break
                }
            }
        }
    }

    /** Coroutine callers: clears the UI state and waits for the marker clear off the main thread. */
    suspend fun endOneDriveSignInPendingNow() {
        clearOneDriveSignInPendingUi()
        val attemptEpoch = nextOneDriveSignInAttemptEpoch()
        writeAttemptMarker(0L, attemptEpoch)
    }

    /**
     * Clear-all removes the marker as part of [AppPreferences.clearAllSecrets]'s secret wipe. A
     * separate write here could race the container destruction, so only the UI state is cleared
     * now and any in-flight attempt write is superseded.
     */
    fun endOneDriveSignInPendingForClearAll() {
        clearOneDriveSignInPendingUi()
        nextOneDriveSignInAttemptEpoch()
    }

    fun signOutOneDrive() {
        if (rejectWhileBusy()) return
        clearOneDriveSignInPendingUi()
        val attemptEpoch = nextOneDriveSignInAttemptEpoch()
        scope.launch(safeHandler) {
            writeAttemptMarker(0L, attemptEpoch)
            enqueueOneDriveSignOutNotice(oneDriveAuth(), strings(), snackbarQueue)
        }
    }
}
