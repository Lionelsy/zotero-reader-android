package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.CredentialResilienceBridge
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for the secure-storage branch of [ConfigImportGate.blockReason]
 * (WAVE1-CONTRACT-v2 §4.3, §5.2.3 G01–G05).
 *
 * The seven-argument overload and the new string key do not exist on the baseline, so the tests
 * call the gate through [CredentialResilienceBridge]. The expected wording always comes from
 * `R.string.viewmodel_config_import_blocked_secure_storage` through the bridge, never from a
 * hard-coded literal or a direct `R.string.*` reference (which would not compile before the key
 * lands).
 */
class ConfigImportGateSecureStorageTest {

    private val strings = ResourceFileAppStrings()

    private val secureStorageKey = "viewmodel_config_import_blocked_secure_storage"

    private fun secureStorageMessage(): String =
        CredentialResilienceBridge.resourceString(strings, secureStorageKey)

    private fun blockReason(
        isClearing: Boolean = false,
        syncRunning: Boolean = false,
        keyValidation: ZoteroKeyValidationUiState = ZoteroKeyValidationUiState.Idle,
        oneDriveSignInPending: Boolean = false,
        oneDriveSignInBuilding: Boolean = false,
        credentialsPersistable: () -> Boolean = { true }
    ): String? = CredentialResilienceBridge.blockReasonWithCredentialsPersistable(
        isClearing = isClearing,
        syncRunning = syncRunning,
        keyValidation = keyValidation,
        oneDriveSignInPending = oneDriveSignInPending,
        strings = strings,
        oneDriveSignInBuilding = oneDriveSignInBuilding,
        credentialsPersistable = credentialsPersistable
    )

    private fun pendingSwitchState(): ZoteroKeyValidationUiState =
        ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
            keyInfo = ZoteroKeyInfo(
                userId = "222",
                username = "bob",
                key = "KEY_222",
                canReadLibrary = true
            ),
            currentUserId = "111",
            currentUsername = "alice"
        )

    private fun assertExistingBlockerOutranks(
        description: String,
        expected: String,
        isClearing: Boolean = false,
        syncRunning: Boolean = false,
        keyValidation: ZoteroKeyValidationUiState = ZoteroKeyValidationUiState.Idle,
        oneDriveSignInPending: Boolean = false,
        oneDriveSignInBuilding: Boolean = false
    ) {
        var evaluations = 0
        val counting: () -> Boolean = {
            evaluations += 1
            false
        }
        val reason = blockReason(
            isClearing = isClearing,
            syncRunning = syncRunning,
            keyValidation = keyValidation,
            oneDriveSignInPending = oneDriveSignInPending,
            oneDriveSignInBuilding = oneDriveSignInBuilding,
            credentialsPersistable = counting
        )
        assertEquals(
            "$description must keep its own blocker message, not the secure-storage message",
            expected,
            reason
        )
        assertEquals(
            "$description must return before credentialsPersistable is evaluated",
            0,
            evaluations
        )
        val reasonWithThrowingPredicate = blockReason(
            isClearing = isClearing,
            syncRunning = syncRunning,
            keyValidation = keyValidation,
            oneDriveSignInPending = oneDriveSignInPending,
            oneDriveSignInBuilding = oneDriveSignInBuilding,
            credentialsPersistable = { throw AssertionError("must not be evaluated") }
        )
        assertEquals(
            "$description with a throwing predicate must not throw, because the predicate is never evaluated",
            expected,
            reasonWithThrowingPredicate
        )
    }

    @Test
    fun persistableFalseBlocksWithSecureStorageMessage() {
        val reason = blockReason(credentialsPersistable = { false })
        assertNotNull(
            "an otherwise healthy state must be blocked when credentials cannot be persisted",
            reason
        )
        val expected = secureStorageMessage()
        assertEquals(
            "the secure-storage blocker must come from viewmodel_config_import_blocked_secure_storage",
            expected,
            reason
        )
        assertFalse(
            "the secure-storage message must not contain a percent sign: \"$reason\"",
            reason!!.contains('%')
        )
    }

    @Test
    fun persistableTrueWithNoBlockerReturnsNull_andSixArgDefaultUnchanged() {
        assertNull(
            "a persistable store with no other blocker must not block the import",
            blockReason(credentialsPersistable = { true })
        )
        assertNull(
            "a six-argument call with oneDriveSignInBuilding = false must keep its default persistable tail",
            ConfigImportGate.blockReason(
                isClearing = false,
                syncRunning = false,
                keyValidation = ZoteroKeyValidationUiState.Idle,
                oneDriveSignInPending = false,
                strings = strings,
                oneDriveSignInBuilding = false
            )
        )
        assertEquals(
            "oneDriveSignInBuilding = true must still block with the sign-in message",
            strings[R.string.viewmodel_config_import_blocked_sign_in],
            ConfigImportGate.blockReason(
                isClearing = false,
                syncRunning = false,
                keyValidation = ZoteroKeyValidationUiState.Idle,
                oneDriveSignInPending = false,
                strings = strings,
                oneDriveSignInBuilding = true
            )
        )
        assertEquals(
            "the six-argument default oneDriveSignInPending path must still block with the sign-in message",
            strings[R.string.viewmodel_config_import_blocked_sign_in],
            ConfigImportGate.blockReason(
                isClearing = false,
                syncRunning = false,
                keyValidation = ZoteroKeyValidationUiState.Idle,
                oneDriveSignInPending = true,
                strings = strings
            )
        )
    }

    @Test
    fun existingBlockersOutrankCredentialsPersistable_andLambdaIsNotEvaluated() {
        assertExistingBlockerOutranks(
            description = "clearing local data",
            expected = strings[R.string.viewmodel_clearing_in_progress],
            isClearing = true
        )
        assertExistingBlockerOutranks(
            description = "a running sync",
            expected = strings[R.string.viewmodel_config_import_blocked_sync],
            syncRunning = true
        )
        assertExistingBlockerOutranks(
            description = "a confirmed account switch still storing its Key",
            expected = strings[R.string.viewmodel_config_import_blocked_account_switch],
            keyValidation = ZoteroKeyValidationUiState.Validating("Switching", accountSwitch = true)
        )
        assertExistingBlockerOutranks(
            description = "a Key validation in flight",
            expected = strings[R.string.viewmodel_config_import_blocked_key_validation],
            keyValidation = ZoteroKeyValidationUiState.Validating("Verifying")
        )
        assertExistingBlockerOutranks(
            description = "a pending account-switch confirmation",
            expected = strings[R.string.viewmodel_config_import_blocked_pending_switch],
            keyValidation = pendingSwitchState()
        )
        assertExistingBlockerOutranks(
            description = "a pending OneDrive sign-in",
            expected = strings[R.string.viewmodel_config_import_blocked_sign_in],
            oneDriveSignInPending = true
        )
        assertExistingBlockerOutranks(
            description = "a OneDrive sign-in intent still being built",
            expected = strings[R.string.viewmodel_config_import_blocked_sign_in],
            oneDriveSignInBuilding = true
        )
    }

    @Test
    fun credentialsPersistableEvaluatedOnceOnlyWhenNoEarlierBlocker() {
        var evaluations = 0
        val blocked = blockReason(
            credentialsPersistable = {
                evaluations += 1
                false
            }
        )
        assertEquals(
            "the persistability predicate must be the reason in an otherwise unblocked state",
            secureStorageMessage(),
            blocked
        )
        assertEquals(
            "credentialsPersistable must be evaluated exactly once when the secure-storage branch is reached",
            1,
            evaluations
        )
        val allowed = blockReason(
            credentialsPersistable = {
                evaluations += 1
                true
            }
        )
        assertNull(
            "a persistable store with no other blocker must not block",
            allowed
        )
        assertEquals(
            "each gate call must evaluate credentialsPersistable at most once (one more evaluation for the second call)",
            2,
            evaluations
        )
    }

    @Test
    fun secureStorageMessageIsNonEmptyPlaceholderFreeAndDistinct() {
        val message = secureStorageMessage()
        assertTrue(
            "the secure-storage blocker message must not be blank",
            message.isNotBlank()
        )
        assertFalse(
            "the secure-storage blocker message must not contain a percent sign (it is read with get(), not format()): \"$message\"",
            message.contains('%')
        )
        val signInMessage = strings[R.string.viewmodel_config_import_blocked_sign_in]
        val syncMessage = strings[R.string.viewmodel_config_import_blocked_sync]
        assertNotEquals(
            "the secure-storage blocker must not reuse the sign-in blocker text",
            signInMessage,
            message
        )
        assertNotEquals(
            "the secure-storage blocker must not reuse the sync blocker text",
            syncMessage,
            message
        )
        val blockedWithNewPredicate = blockReason(credentialsPersistable = { false })
        val blockedBySignIn = ConfigImportGate.blockReason(
            isClearing = false,
            syncRunning = false,
            keyValidation = ZoteroKeyValidationUiState.Idle,
            oneDriveSignInPending = true,
            strings = strings
        )
        assertEquals(
            "the seven-argument blocked reason must be the secure-storage message",
            message,
            blockedWithNewPredicate
        )
        assertNotNull("the six-argument sign-in blocker must stay non-null", blockedBySignIn)
        assertNotEquals(
            "the secure-storage blocker must be distinguishable from the six-argument sign-in blocker",
            blockedBySignIn,
            blockedWithNewPredicate
        )
    }
}
