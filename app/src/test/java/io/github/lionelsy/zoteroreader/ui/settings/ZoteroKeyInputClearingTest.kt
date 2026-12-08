package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Key stays in the input field unless the validation that just ran succeeded, so a rejected
 * Key can be corrected and submitted again instead of being pasted from scratch. The field watcher
 * only needs the state on screen when the button was pressed and the state reported now; in
 * particular it must not depend on seeing the intermediate Validating state.
 */
class ZoteroKeyInputClearingTest {

    private fun success() = ZoteroKeyValidationUiState.Success(
        userId = "123456",
        username = "Reader",
        canReadLibrary = true,
        canReadNotes = true,
        hasWriteAccess = false,
        readOnlyVerified = true
    )

    @Test
    fun aSuccessThatFollowsTheSubmissionClearsTheSubmittedKey() {
        assertEquals(
            ZoteroKeySubmissionStep.ClearInput,
            zoteroKeySubmissionStep(
                submittedState = ZoteroKeyValidationUiState.Validating("Verifying the Key"),
                currentState = success()
            )
        )
    }

    @Test
    fun aSuccessClearsEvenWhenComposeNeverSawTheValidatingState() {
        assertEquals(
            "a validation that finishes before a frame renders must still clear the field",
            ZoteroKeySubmissionStep.ClearInput,
            zoteroKeySubmissionStep(
                submittedState = ZoteroKeyValidationUiState.Idle,
                currentState = success()
            )
        )
        assertEquals(
            ZoteroKeySubmissionStep.ClearInput,
            zoteroKeySubmissionStep(
                submittedState = ZoteroKeyValidationUiState.Error("An older rejection"),
                currentState = success()
            )
        )
    }

    @Test
    fun aSuccessAlreadyOnScreenWhenTheButtonWasPressedIsNotThisSubmissionsResult() {
        val onScreen = success()

        assertEquals(
            ZoteroKeySubmissionStep.KeepWaiting,
            zoteroKeySubmissionStep(submittedState = onScreen, currentState = onScreen)
        )
    }

    @Test
    fun resubmittingTheSameKeyProducesANewSuccessThatClearsAgain() {
        val previousSave = success()
        val currentSave = success()

        assertEquals(
            "equal Success values from two saves are still two different results",
            ZoteroKeySubmissionStep.ClearInput,
            zoteroKeySubmissionStep(submittedState = previousSave, currentState = currentSave)
        )
    }

    @Test
    fun idleKeepsTheSubmittedKey() {
        assertEquals(
            ZoteroKeySubmissionStep.KeepInput,
            zoteroKeySubmissionStep(
                submittedState = ZoteroKeyValidationUiState.Validating("Verifying the Key"),
                currentState = ZoteroKeyValidationUiState.Idle
            )
        )
    }

    @Test
    fun validatingKeepsTheSubmittedKeyWaiting() {
        assertEquals(
            ZoteroKeySubmissionStep.KeepWaiting,
            zoteroKeySubmissionStep(
                submittedState = ZoteroKeyValidationUiState.Idle,
                currentState = ZoteroKeyValidationUiState.Validating("Verifying the Key")
            )
        )
    }

    @Test
    fun awaitingAccountSwitchConfirmationKeepsTheSubmittedKeyWaiting() {
        assertEquals(
            ZoteroKeySubmissionStep.KeepWaiting,
            zoteroKeySubmissionStep(
                submittedState = ZoteroKeyValidationUiState.Idle,
                currentState = ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
                    keyInfo = ZoteroKeyInfo(
                        userId = "123456",
                        username = "Reader",
                        key = "submitted-key",
                        canReadLibrary = true
                    ),
                    currentUserId = "654321",
                    currentUsername = "Other reader"
                )
            )
        )
    }

    @Test
    fun anErrorThatFollowsTheSubmissionKeepsTheSubmittedKey() {
        assertEquals(
            ZoteroKeySubmissionStep.KeepInput,
            zoteroKeySubmissionStep(
                submittedState = ZoteroKeyValidationUiState.Validating("Verifying the Key"),
                currentState = ZoteroKeyValidationUiState.Error("The Key was rejected")
            )
        )
    }

    @Test
    fun anErrorAlreadyOnScreenWhenTheButtonWasPressedIsNotThisSubmissionsResult() {
        val onScreen = ZoteroKeyValidationUiState.Error("An older rejection")

        assertEquals(
            ZoteroKeySubmissionStep.KeepWaiting,
            zoteroKeySubmissionStep(submittedState = onScreen, currentState = onScreen)
        )
    }
}
