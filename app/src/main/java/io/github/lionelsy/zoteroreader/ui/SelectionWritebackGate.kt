package io.github.lionelsy.zoteroreader.ui

/**
 * Guards an asynchronous selection write-back against a whole-library reset or a running
 * clear-all: [capture] records `LibraryUiPointers.resetGeneration` before suspending; after the
 * read, [canCommit] admits only the same generation while no clear-all is running. Android-free.
 *
 * Main dispatcher only: [canCommit] and the caller's commit must run in one main-thread
 * continuation that resumes on the same thread that mutates `resetGeneration`, so a reset cannot
 * interleave between the admission check and the write it admits. Production callers must run
 * [canCommit] and the commit in one main-thread continuation after their suspending read;
 * `openContinueReading` additionally re-checks [canCommit] inside `withContext(Dispatchers.Main.immediate)`.
 */
internal class SelectionWritebackGate(
    private val currentResetGeneration: () -> Long,
    private val clearingNow: () -> Boolean
) {
    /** Captures the reset generation a selection task starts under. */
    fun capture(): Long = currentResetGeneration()

    /** True when a task captured under [startedGeneration] may still write back. */
    fun canCommit(startedGeneration: Long): Boolean =
        startedGeneration == currentResetGeneration() && !clearingNow()

    /** Runs [read]; calls [commit] only when the captured generation is current and not clearing. */
    suspend fun <T> run(
        startedGeneration: Long,
        read: suspend () -> T,
        commit: suspend (T) -> Unit
    ): Boolean {
        val result = read()
        if (!canCommit(startedGeneration)) return false
        commit(result)
        return true
    }
}
