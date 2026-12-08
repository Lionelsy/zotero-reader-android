package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState

/** What a reported validation state means for the Key that is currently in the input field. */
internal enum class ZoteroKeySubmissionStep {
    /** This submission has no result yet; the field keeps its text. */
    KeepWaiting,

    /** The submission ended without saving a Key; keep the text for a correction and a retry. */
    KeepInput,

    /** The submission saved the Key; empty the field. */
    ClearInput
}

/**
 * Decides what the field watcher does, from the state that was on screen when the user pressed
 * the button and the state the ViewModel reports now.
 *
 * The state is compared by identity, not equality, for two reasons:
 * - a Success that was already on screen when the button was pressed is not this submission's
 *   result and must not wipe text being typed or submitted;
 * - a repeated submit of the same Key produces an equal but distinct Success and must clear again.
 *
 * Because of that, the decision does not depend on Compose observing the intermediate Validating
 * state: a validation that succeeds before a frame renders still reports a new Success object and
 * clears the field.
 */
internal fun zoteroKeySubmissionStep(
    submittedState: ZoteroKeyValidationUiState?,
    currentState: ZoteroKeyValidationUiState
): ZoteroKeySubmissionStep = when (currentState) {
    is ZoteroKeyValidationUiState.Validating,
    is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation ->
        ZoteroKeySubmissionStep.KeepWaiting
    is ZoteroKeyValidationUiState.Success ->
        if (submittedState != null && currentState === submittedState) {
            ZoteroKeySubmissionStep.KeepWaiting
        } else {
            ZoteroKeySubmissionStep.ClearInput
        }
    // Idle or Error: this attempt ended without a saved Key unless the state is still the one
    // that was on screen when the button was pressed.
    else ->
        if (submittedState != null && currentState === submittedState) {
            ZoteroKeySubmissionStep.KeepWaiting
        } else {
            ZoteroKeySubmissionStep.KeepInput
        }
}
