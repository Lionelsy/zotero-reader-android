package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.ui.ZoteroKeyValidationUiState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Key stays in the input field unless the validation that just ran succeeded, so a rejected
 * Key can be corrected and submitted again instead of being pasted from scratch.
 */
class ZoteroKeyInputClearingTest {

    @Test
    fun aSuccessClearsTheSubmittedKey() {
        assertTrue(
            clearsZoteroKeyInputAfter(
                ZoteroKeyValidationUiState.Success(
                    userId = "123456",
                    username = "Reader",
                    canReadLibrary = true,
                    canReadNotes = true,
                    hasWriteAccess = false,
                    readOnlyVerified = true
                )
            )
        )
    }

    @Test
    fun idleKeepsTheSubmittedKey() {
        assertFalse(clearsZoteroKeyInputAfter(ZoteroKeyValidationUiState.Idle))
    }

    @Test
    fun validatingKeepsTheSubmittedKey() {
        assertFalse(clearsZoteroKeyInputAfter(ZoteroKeyValidationUiState.Validating("Verifying the Key")))
    }

    @Test
    fun awaitingAccountSwitchConfirmationKeepsTheSubmittedKey() {
        assertFalse(
            clearsZoteroKeyInputAfter(
                ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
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
    fun anErrorKeepsTheSubmittedKey() {
        assertFalse(clearsZoteroKeyInputAfter(ZoteroKeyValidationUiState.Error("The Key was rejected")))
    }
}
