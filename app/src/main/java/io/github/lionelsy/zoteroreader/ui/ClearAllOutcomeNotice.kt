package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.sync.ClearAllAbort
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome

/** Topic of the "a wipe is still owed" warning; withdrawn when the note is gone or a new result lands. */
internal const val CLEAR_ALL_NOTE_REMAINS_TOPIC = "clear-all-note-remains"

internal data class ClearAllOutcomeNotice(
    val message: String,
    val persistent: Boolean,
    val mustRead: Boolean,
    val refreshStats: Boolean,
    val topic: String? = null
)

internal fun clearAllOutcomeNotice(outcome: ClearAllWipeOutcome, strings: AppStrings): ClearAllOutcomeNotice {
    val aborted = outcome.aborted
    val standardResult = !outcome.unexpectedFailure && aborted == null
    val base = when {
        outcome.unexpectedFailure -> strings[R.string.viewmodel_coroutine_recovered]
        aborted != null -> abortedClearMessage(aborted, strings)
        !outcome.isComplete -> {
            val problems = buildList {
                addAll(outcome.failedSteps)
                outcome.credentialFailure?.let { add(strings.format(R.string.viewmodel_clear_problem_credentials, it)) }
            }
            strings.format(
                R.string.viewmodel_clear_incomplete,
                problems.joinToString(strings[R.string.viewmodel_clear_problem_separator])
            )
        }
        outcome.resumed -> strings[R.string.viewmodel_clear_resumed_complete]
        else -> {
            val suffix = if (outcome.clearedFiles > 0)
                strings.plural(R.plurals.viewmodel_clear_suffix_pdfs, outcome.clearedFiles, outcome.clearedFiles) else ""
            strings.format(R.string.viewmodel_clear_success, suffix)
        }
    }
    val note = if (outcome.noteRemains) strings[R.string.viewmodel_clear_note_remains] else null
    val persistent = if (outcome.noteRemains) true else standardResult && !outcome.isComplete
    return ClearAllOutcomeNotice(
        message = if (note == null) base else base + "\n\n" + note,
        persistent = persistent,
        mustRead = persistent,
        refreshStats = standardResult,
        topic = if (outcome.noteRemains) CLEAR_ALL_NOTE_REMAINS_TOPIC else null
    )
}

/**
 * The notice for a wipe owed by the last process whose start-up resume was refused: no outcome
 * exists yet, so this warning is the only report and must stay until the note is gone.
 */
internal fun clearAllUnsettledNoteNotice(strings: AppStrings): ClearAllOutcomeNotice =
    ClearAllOutcomeNotice(
        message = strings[R.string.viewmodel_clear_note_remains],
        persistent = true,
        mustRead = true,
        refreshStats = false,
        topic = CLEAR_ALL_NOTE_REMAINS_TOPIC
    )

private fun abortedClearMessage(abort: ClearAllAbort, strings: AppStrings): String = when (abort) {
    ClearAllAbort.WRITERS -> strings[R.string.viewmodel_clear_aborted_writers]
    ClearAllAbort.TRANSFERS -> strings[R.string.viewmodel_clear_aborted_transfers]
    ClearAllAbort.SYNC -> strings[R.string.viewmodel_clear_aborted_sync]
    ClearAllAbort.OAUTH_CALLBACKS -> strings[R.string.viewmodel_clear_aborted_oauth]
    ClearAllAbort.MAINTENANCE -> strings[R.string.viewmodel_clear_aborted_maintenance]
}
