package io.github.lionelsy.zoteroreader.sync

import android.content.Context
import android.content.SharedPreferences
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.prefs.SecretWipeResult
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** Why a wipe stopped before it touched anything that persists. */
enum class ClearAllAbort { WRITERS, TRANSFERS, SYNC, OAUTH_CALLBACKS, MAINTENANCE }

/** How a request to start the wipe was answered: it is running, one was already running, or the note could not be written. */
enum class ClearAllStart { STARTED, ALREADY_RUNNING, PENDING_FLAG_NOT_SAVED, BUSY_MAINTENANCE }

/** How often the note is removed before the outcome reports that it stays. */
internal const val CLEAR_ALL_NOTE_CLEAR_ATTEMPTS = 3

/**
 * How one run of the "clear all data" wipe ended.
 *
 * [aborted] is set when the wipe stopped before it touched anything, because a writer, the sync
 * or a sign-in callback could not be stopped. [failedSteps] names the steps that threw while they
 * ran, in the words the user sees for them; [credentialFailure] says why credentials may still be
 * on disk. [resumed] marks the run that finished a wipe an earlier process had started, and
 * [unexpectedFailure] the one where the wipe itself threw instead of reporting.
 */
data class ClearAllWipeOutcome(
    val clearedFiles: Int = 0,
    val failedSteps: List<String> = emptyList(),
    val credentialFailure: String? = null,
    val aborted: ClearAllAbort? = null,
    /** True when this run finished a wipe that an earlier process had started. */
    val resumed: Boolean = false,
    /** True when the wipe itself threw instead of reporting, so nothing is known about what it did. */
    val unexpectedFailure: Boolean = false,
    /**
     * True when the note that says a wipe is owed could not be removed after this one ran to its
     * end. The next launch then cannot tell it from an interrupted wipe and runs the wipe again.
     */
    val noteRemains: Boolean = false
) {
    /** Every step ran and none failed. A resumed wipe counts the same way. */
    val isComplete: Boolean
        get() = aborted == null &&
            failedSteps.isEmpty() &&
            credentialFailure == null &&
            !unexpectedFailure
}

/**
 * Everything the wipe touches, as calls, so that the order between them can be tested without
 * Android, Room or a network.
 */
class ClearAllWipeTargets(
    val joinSync: suspend () -> Unit,
    val awaitOAuthCallbacks: suspend () -> Unit,
    val releaseFolderGrants: suspend () -> Unit,
    val clearPdfCache: suspend () -> Int,
    val clearLibrary: suspend () -> Unit,
    val signOutOneDrive: suspend () -> Unit,
    val clearCredentials: suspend () -> SecretWipeResult,
    val stopTransfers: suspend () -> Unit = {}
)

/**
 * One run of the wipe, in an order that is safe to repeat from the start.
 *
 *  1. [stopWriters] (the caller's own coroutines), then [ClearAllWipeTargets.stopTransfers] (the
 *     application PDF queue, with normal-cancel semantics), then [ClearAllWipeTargets.joinSync] and
 *     [ClearAllWipeTargets.awaitOAuthCallbacks]: nothing may still be able to write while the wipe
 *     runs. A failure here aborts the wipe before it touches anything.
 *  2. Folder access, the PDF cache, then the library.
 *  3. Only once the library is gone: sign out of OneDrive and clear the credentials.
 *
 * Step 3 waits for step 2 on purpose. The credentials carry the Zotero user id, and that id is
 * what makes saving a Key of another account ask for confirmation *and* drop the old library.
 * Clearing it first left a window in which the library of account A was still on the device and
 * a Key of account B could be saved without either happening: two accounts in one library. If the
 * library cannot be cleared, the credentials (and with them the user id) stay, so the next Key of
 * another account is still recognised as an account switch. The wipe is reported as incomplete
 * either way.
 *
 * Every step is idempotent, so a wipe that was interrupted is simply run again from the start.
 * Each step reports a failure and lets the next one run; only cancellation stops the wipe, and it
 * is never swallowed. Free of Android types apart from the step names, so it runs on the JVM.
 */
internal suspend fun runClearAllWipe(
    targets: ClearAllWipeTargets,
    stopWriters: suspend () -> Unit,
    strings: AppStrings,
    recordNonFatal: (String, Throwable) -> Unit
): ClearAllWipeOutcome {
    // Do NOT wipe while a writer may still be running: that is exactly the race this stop phase
    // exists to remove.
    try {
        stopWriters()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        recordNonFatal("clear_all_stop_writers", t)
        return ClearAllWipeOutcome(aborted = ClearAllAbort.WRITERS)
    }
    try {
        targets.stopTransfers()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        recordNonFatal("clear_all_stop_transfers", t)
        return ClearAllWipeOutcome(aborted = ClearAllAbort.TRANSFERS)
    }
    try {
        targets.joinSync()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        recordNonFatal("clear_all_sync_controller", t)
        return ClearAllWipeOutcome(aborted = ClearAllAbort.SYNC)
    }
    // A blocking token call may still write tokens as it unwinds; waiting here puts that write
    // before the credential wipe, not after it.
    try {
        targets.awaitOAuthCallbacks()
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        recordNonFatal("clear_all_oauth_callbacks", t)
        return ClearAllWipeOutcome(aborted = ClearAllAbort.OAUTH_CALLBACKS)
    }

    val failedSteps = mutableListOf<String>()
    suspend fun step(label: String, crashTag: String, block: suspend () -> Unit) {
        try {
            block()
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            failedSteps += label
            recordNonFatal("clear_all_$crashTag", t)
        }
    }

    var clearedFiles = 0
    var libraryCleared = false
    var credentialFailure: String? = null
    step(strings[R.string.viewmodel_clear_step_release_folder_grant], "saf_permissions") {
        targets.releaseFolderGrants()
    }
    step(strings[R.string.viewmodel_clear_step_clear_pdf_cache], "clear_pdf_cache") {
        clearedFiles = targets.clearPdfCache()
    }
    step(strings[R.string.viewmodel_clear_step_clear_library], "clear_library") {
        targets.clearLibrary()
        libraryCleared = true
    }
    if (libraryCleared) {
        step(strings[R.string.viewmodel_clear_step_sign_out_onedrive], "onedrive_sign_out") {
            targets.signOutOneDrive()
        }
        var wipe: SecretWipeResult? = null
        step(strings[R.string.viewmodel_clear_step_clear_credentials], "clear_secrets") {
            wipe = targets.clearCredentials()
        }
        val result = wipe
        if (result != null && !result.isSuccess) {
            credentialFailure =
                result.failure ?: strings[R.string.viewmodel_clear_credentials_may_remain]
        }
    }
    return ClearAllWipeOutcome(
        clearedFiles = clearedFiles,
        failedSteps = failedSteps.toList(),
        credentialFailure = credentialFailure
    )
}

/**
 * The on-disk note that a clear all was started and has not run to its end.
 *
 * It is written before the wipe touches anything and read once per process, so a wipe that was
 * cut short by the Activity going away or by the process dying is finished at the next launch.
 * The implementation must write synchronously: `apply()` only queues the write.
 */
interface ClearAllPendingMarker {
    val isSet: Boolean

    /** False when the note could not be written; the caller must then not wipe at all. */
    fun mark(): Boolean

    fun clear(): Boolean
}

/**
 * [ClearAllPendingMarker] in a SharedPreferences file of its own, so that no step of the wipe can
 * delete the note that says the wipe is still owed. Never backed up or transferred: the app
 * opts out of both.
 */
class SharedPrefsClearAllPendingMarker(private val prefs: SharedPreferences) : ClearAllPendingMarker {

    override val isSet: Boolean
        get() = prefs.getBoolean(KEY, false)

    override fun mark(): Boolean = prefs.edit().putBoolean(KEY, true).commit()

    override fun clear(): Boolean = prefs.edit().remove(KEY).commit()

    companion object {
        const val FILE = "zotero_od_clear_all"
        private const val KEY = "clear_all_pending"
    }
}

/**
 * The owner of the wipe as the ViewModel sees it: the application-scoped controller in production
 * and a recording fake in a JVM test.
 */
internal interface ClearAllDataOwner {
    /** True from the moment the note is on disk until the wipe has run to its end. */
    val isRunning: StateFlow<Boolean>

    /**
     * True while the note that says a wipe is owed stays on disk: running, unremoved, or a
     * start-up resume refused by the maintenance lease or a note that could not be written.
     */
    val pendingNoteUnresolved: StateFlow<Boolean> get() = isRunning

    /**
     * The result of resuming an owed note at process start, or null when no note was owed.
     * Owners that do not model start-up resume report null.
     */
    val startupResumeResult: StateFlow<ClearAllStart?> get() = noStartupResume

    /** Starts a wipe; [stopWriters] runs first, in the wipe's own scope. */
    fun start(stopWriters: suspend () -> Unit = {}): ClearAllStart

    /** The outcome of the wipe that has not been shown yet, and forgets it; null when none. */
    fun takeUnreportedOutcome(): ClearAllWipeOutcome?

    companion object {
        /** Shared all-null flow for owners that do not model a start-up resume. */
        internal val noStartupResume: StateFlow<ClearAllStart?> = MutableStateFlow(null)
    }
}

/** Adapts the public controller to the internal owner view without exposing the interface publicly. */
internal fun ClearAllDataController.asClearAllDataOwner(): ClearAllDataOwner =
    object : ClearAllDataOwner {
        override val isRunning: StateFlow<Boolean> get() = this@asClearAllDataOwner.isRunning
        override val pendingNoteUnresolved: StateFlow<Boolean>
            get() = this@asClearAllDataOwner.pendingNoteUnresolved
        override val startupResumeResult: StateFlow<ClearAllStart?>
            get() = this@asClearAllDataOwner.startupResumeResult
        override fun start(stopWriters: suspend () -> Unit): ClearAllStart =
            this@asClearAllDataOwner.start(stopWriters)
        override fun takeUnreportedOutcome(): ClearAllWipeOutcome? =
            this@asClearAllDataOwner.takeUnreportedOutcome()
    }

/**
 * Owner of the "clear all data" wipe, for the whole process.
 *
 * The wipe used to run in the ViewModel's scope, so it died with the Activity that asked for it
 * (back press on Android 11 and below, "don't keep activities", a process death) between two
 * steps. What it left behind was "credentials gone, library still there", or the other way round,
 * with nobody told and nothing left to finish it. Here the wipe runs in the [scope] of the
 * application and is bracketed by [ClearAllPendingMarker]: written before anything is touched and
 * cleared where a wipe runs to its end, however it went. A coroutine that is cancelled with the
 * process leaves the note, and the next process finds it in `init` and runs the wipe again before
 * anything else does.
 *
 * The outcome of a wipe is handed out exactly once ([takeUnreportedOutcome]): to the ViewModel
 * that watches [isRunning] when the wipe ends, or to the next one if there was none.
 *
 * Main thread only, like the scope it launches in; the lock only keeps the completion hook and
 * [start] from disagreeing.
 */
class ClearAllDataController(
    private val scope: CoroutineScope,
    private val pending: ClearAllPendingMarker,
    private val wipe: suspend (stopWriters: suspend () -> Unit) -> ClearAllWipeOutcome,
    private val onUnexpectedFailure: (Throwable) -> Unit = {},
    /**
     * Acquires the exclusive maintenance lease synchronously before the note or any hand-off side
     * effect is touched. Returns the matching release action, or null when another maintenance
     * operation holds the gate. Defaults to an always-succeeds no-op for JVM tests.
     */
    private val acquireStartLease: () -> (() -> Unit)? = { {} },
    /** Diagnoses a note removal that threw; a diagnostic failure never escapes. */
    private val onNoteClearFailure: (Throwable) -> Unit = {}
) {
    private val lock = Any()
    private var current: Job? = null
    private var unreported: ClearAllWipeOutcome? = null

    private val _isRunning = MutableStateFlow(false)

    /** An unreadable note counts as owed: fail closed, never as "nothing to resume". */
    private val initiallyPending = runCatching { pending.isSet }.getOrDefault(true)
    private val _pendingNoteUnresolved = MutableStateFlow(initiallyPending)
    private val _startupResumeResult = MutableStateFlow<ClearAllStart?>(null)

    /** True from the moment the note is on disk until the wipe has run to its end. */
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    /** True while the note that says a wipe is owed stays on disk (running, unremoved, or refused resume). */
    val pendingNoteUnresolved: StateFlow<Boolean> = _pendingNoteUnresolved.asStateFlow()

    /** True while a wipe runs or while its note stays behind so the next launch wipes again. */
    val blocksNewWork: Boolean get() = _isRunning.value || _pendingNoteUnresolved.value

    /** The result of resuming an owed note at process start; null when no note was owed. */
    val startupResumeResult: StateFlow<ClearAllStart?> = _startupResumeResult.asStateFlow()

    /** True when the process-start resume was refused and the owed note is still on disk. */
    val startupResumeRefused: Boolean
        get() = _startupResumeResult.value == ClearAllStart.BUSY_MAINTENANCE ||
            _startupResumeResult.value == ClearAllStart.PENDING_FLAG_NOT_SAVED

    init {
        if (initiallyPending) resume()
    }

    /**
     * Starts a wipe. [stopWriters] runs first, in the wipe's own scope, so that what the caller
     * has in flight is stopped and joined before anything is wiped. It holds a reference to the
     * caller until it returns; a ViewModel that is destroyed meanwhile is only kept that long.
     */
    fun start(stopWriters: suspend () -> Unit = {}): ClearAllStart = start(stopWriters, resumed = false)

    private fun resume() {
        _startupResumeResult.value = start(stopWriters = {}, resumed = true)
    }

    private fun start(stopWriters: suspend () -> Unit, resumed: Boolean): ClearAllStart {
        var launched: Job? = null
        synchronized(lock) {
            if (current?.isActive == true) return ClearAllStart.ALREADY_RUNNING
            // Acquire maintenance before the note or any caller-visible hand-off side effect: an
            // aborted wipe must leave the screen, sign-in and library pointers untouched and must
            // not lose its outcome in a conflated false->true->false transition.
            val releaseLease = acquireStartLease() ?: return ClearAllStart.BUSY_MAINTENANCE
            // Without the note an interrupted wipe would be lost again, so a note that cannot be
            // written refuses the wipe instead of running it unprotected.
            if (!pending.mark()) {
                releaseLease()
                return ClearAllStart.PENDING_FLAG_NOT_SAVED
            }
            _pendingNoteUnresolved.value = true
            val released = AtomicBoolean(false)
            fun releaseOnce() {
                if (released.compareAndSet(false, true)) releaseLease()
            }
            _isRunning.value = true
            // LAZY so the job is registered before its body can run or end: on Main.immediate a
            // coroutine started eagerly would run the wipe inside `launch` and could finish before
            // anything remembers it.
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val outcome = try {
                        wipe(stopWriters)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (t: Throwable) {
                        // The wipe reports every failure it knows as an outcome; anything else is a
                        // fault in the wipe itself. Record it and let the ViewModel say that something
                        // went wrong, instead of crashing the process.
                        notifyUnexpectedFailure(t)
                        ClearAllWipeOutcome(unexpectedFailure = true)
                    }
                    finish(outcome.copy(resumed = resumed))
                } finally {
                    releaseOnce()
                }
            }
            current = job
            job.invokeOnCompletion { cause ->
                releaseOnce()
                if (cause != null) onInterrupted(cause)
            }
            launched = job
        }
        launched?.start()
        return ClearAllStart.STARTED
    }

    /** The outcome of the wipe that has not been shown yet, and forgets it; null when there is none. */
    fun takeUnreportedOutcome(): ClearAllWipeOutcome? = synchronized(lock) {
        unreported.also { unreported = null }
    }

    /**
     * The wipe ran to its end, however it went. The note is no longer owed: the user has been
     * told what did not work and the copy asks them to clear again.
     *
     * A note that stays because it could not be removed is not the same as one that stays
     * because the process died, and the next launch cannot tell them apart: it would run the
     * whole wipe again, over a library and sign-ins the user may have restored since. So the
     * removal is tried a few times and, if it still fails, the outcome says so and the user is
     * told.
     */
    private fun finish(outcome: ClearAllWipeOutcome) {
        var removed = false
        for (attempt in 1..CLEAR_ALL_NOTE_CLEAR_ATTEMPTS) {
            removed = try {
                pending.clear()
            } catch (t: Throwable) {
                notifyNoteClearFailure(t)
                false
            }
            if (removed) break
        }
        synchronized(lock) {
            current = null
            unreported = outcome.copy(noteRemains = !removed)
            _pendingNoteUnresolved.value = !removed
            _isRunning.value = false
        }
    }

    /**
     * The coroutine was cancelled before it could report (the process going away): the note stays,
     * so the next launch runs the wipe again. Nobody is told, because there is nobody left to tell.
     */
    private fun onInterrupted(cause: Throwable?) {
        // Fail closed: an unreadable marker is treated as still on disk, so the gate stays shut.
        val stillOnDisk = runCatching { pending.isSet }.getOrDefault(true)
        synchronized(lock) {
            current = null
            _pendingNoteUnresolved.value = stillOnDisk
            _isRunning.value = false
        }
        if (cause != null && cause !is CancellationException) notifyUnexpectedFailure(cause)
    }

    private fun notifyUnexpectedFailure(t: Throwable) {
        try {
            onUnexpectedFailure(t)
        } catch (_: Throwable) {
        }
    }

    private fun notifyNoteClearFailure(t: Throwable) {
        try {
            onNoteClearFailure(t)
        } catch (_: Throwable) {
        }
    }
}
