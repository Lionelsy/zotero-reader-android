package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour of the legacy-container cleanup hook attached to the real [ResilientSecretStore].
 *
 * The hook contract and cleanup attempt are resolved through [SecretMigrationBridge], so every
 * test fails with an [AssertionError] on the branch before the hook exists. The delegate is a
 * healthy hardware-backed disk store; the hook stands in for a readable legacy container that
 * survives a clear-all or sign-out, and the coordinator tests drive the real record-key protocol.
 */
class ResilientLegacyCleanupTest {

    private val strings = ResourceFileAppStrings()

    private val apiKeyValue = "wipe-secret-zotero-api-key-12345"
    private val accessTokenValue = "signout-secret-access-token-67890"
    private val refreshTokenValue = "signout-secret-refresh-token-abcde"
    private val emailValue = "signout-secret-user@example.com"

    private fun secretValues(): List<String> = listOf(
        apiKeyValue,
        accessTokenValue,
        refreshTokenValue,
        emailValue
    )

    private fun secretKeyNames(): List<String> = listOf(
        "zotero_api_key",
        "onedrive_access_token",
        "onedrive_refresh_token",
        "onedrive_account_email",
        "onedrive_account_display_name"
    )

    private fun assertNoSecretMaterial(text: String?) {
        if (text == null) return
        secretKeyNames().forEach { key ->
            assertFalse("failure text leaked credential key name $key: $text", text.contains(key))
        }
        secretValues().forEach { value ->
            assertFalse("failure text leaked credential plaintext $value: $text", text.contains(value))
        }
    }

    private fun retryNote(): String =
        strings[R.string.settings_secret_container_destroy_failed_retry]

    private fun unrecordedNote(): String =
        strings[R.string.settings_secret_container_destroy_failed_unrecorded]

    // ---------------------------------------------------------------------------------------
    // Fakes
    // ---------------------------------------------------------------------------------------

    private class HealthyDiskStore(
        override val strings: AppStrings,
        override val isHardwareBackedPersistent: Boolean = true
    ) : SecretStore {
        val values = HashMap<String, String>()
        val longs = HashMap<String, Long>()

        var clearCalls: Int = 0
        var credentialRemovalCalls: Int = 0

        override fun getString(key: String): String? = values[key]

        override fun putString(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }

        override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue

        override fun putLong(key: String, value: Long) {
            longs[key] = value
        }

        override fun removeKeys(vararg keys: String) {
            keys.forEach {
                values.remove(it)
                longs.remove(it)
            }
        }

        override fun removeCredentials(vararg keys: String): CredentialRemoval {
            credentialRemovalCalls++
            keys.forEach {
                values.remove(it)
                longs.remove(it)
            }
            return CredentialRemoval.PERSISTED
        }

        override fun clearAll() {
            clearCalls++
            values.clear()
            longs.clear()
        }
    }

    private class HookController {
        var calls: Int = 0
        var behavior: () -> Any = {
            SecretMigrationBridge.legacyCleanupAttempt(
                attempted = true,
                outcome = ContainerDestruction(filesGone = true, keyDeleted = true),
                residualReadable = false,
                retryRecorded = true
            )
        }

        val hook: Any by lazy {
            SecretMigrationBridge.legacyCleanupHook {
                calls++
                behavior()
            }
        }
    }

    private class Harness(strings: AppStrings, persistent: Boolean = true) {
        val disk = HealthyDiskStore(strings, persistent)
        val deleteCalls = mutableListOf<String>()
        val resilient = ResilientSecretStore(
            delegate = disk,
            deleteDiskContainer = {
                deleteCalls += "delete"
                ContainerDestruction(filesGone = true, keyDeleted = true)
            }
        )
        val hook = HookController()
        val prefs: AppPreferences

        init {
            SecretMigrationBridge.attachLegacyCleanupHook(resilient, hook.hook)
            prefs = AppPreferences.createForTesting(
                secretStore = resilient,
                generalStore = InMemoryGeneralPrefsStore(),
                strings = strings
            )
        }

        fun seedZoteroKey(value: String) {
            prefs.zoteroApiKey = value
        }

        fun seedOneDriveSession() {
            prefs.oneDriveAccessToken = "signout-secret-access-token-67890"
            prefs.oneDriveRefreshToken = "signout-secret-refresh-token-abcde"
            prefs.oneDriveAccountEmail = "signout-secret-user@example.com"
            prefs.oneDriveAccountDisplayName = "Secret Display Name"
            prefs.oneDriveTokenExpiresAt = 123456789L
        }
    }

    private class CoordinatorGeneralStore(val events: MutableList<String>) : GeneralPrefsStore {
        val values = HashMap<String, Boolean>()
        var refuseDurable: (String, Boolean) -> Boolean = { _, _ -> false }
        val durableWrites = mutableListOf<String>()

        fun seedBoolean(key: String, value: Boolean) {
            values[key] = value
        }

        override fun getString(key: String): String? = null

        override fun putString(key: String, value: String?) = Unit

        override fun getLong(key: String, defaultValue: Long): Long = defaultValue

        override fun putLong(key: String, value: Long) = Unit

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            values[key] ?: defaultValue

        override fun putBoolean(key: String, value: Boolean) {
            values[key] = value
        }

        override fun putBooleanDurable(key: String, value: Boolean): Boolean {
            events += "durable:$key=$value"
            durableWrites += "$key=$value"
            if (refuseDurable(key, value)) return false
            values[key] = value
            return true
        }

        override fun removeKeys(vararg keys: String) {
            keys.forEach { values.remove(it) }
        }
    }

    private fun destroyed(): ContainerDestruction =
        ContainerDestruction(filesGone = true, keyDeleted = true)

    private fun survived(record: WipeRecord = WipeRecord.SETTLED): ContainerDestruction =
        ContainerDestruction(filesGone = false, keyDeleted = false, record = record)

    private fun recordedAttempt(
        residual: Boolean = true,
        retryRecorded: Boolean = true,
        destroyedReadable: Boolean = !residual
    ): Any = SecretMigrationBridge.legacyCleanupAttempt(
        attempted = true,
        outcome = if (residual) survived() else destroyed(),
        residualReadable = residual,
        retryRecorded = retryRecorded,
        destroyedReadableContainer = destroyedReadable
    )

    // ---------------------------------------------------------------------------------------
    // wipeAllSecrets with the legacy cleanup hook
    // ---------------------------------------------------------------------------------------

    @Test
    fun clearAllSecretsWithRecordedLegacyResidualIsNotSuccessfulAndPromisesRetry() {
        val h = Harness(strings)
        h.seedZoteroKey(apiKeyValue)
        h.hook.behavior = { recordedAttempt(residual = true, retryRecorded = true) }

        val result = h.prefs.clearAllSecrets()

        assertFalse("a readable legacy container means the wipe must not report success", result.isSuccess)
        assertTrue("the active memory store was cleared", result.memoryCleared)
        assertFalse("disk credentials are not cleared while the legacy container is readable", result.diskCleared)
        assertNotNull("the residual risk must reach the caller", result.failure)
        assertTrue(
            "the failure must tell the user it will be retried: ${result.failure}",
            result.failure.orEmpty().contains(retryNote())
        )
        assertFalse(
            "an unrecorded hint must not be shown when the record is on disk",
            result.failure.orEmpty().contains(unrecordedNote())
        )
        assertNoSecretMaterial(result.failure)
        assertTrue("legacy secrets may survive the wipe", h.prefs.savedSecretsMaySurviveWipe)
        assertTrue("the retry is recorded", h.prefs.wipeRetryIsRecorded)
        assertNotNull("the status surface must show the residual risk", h.prefs.secureStorageError)
        assertTrue(
            "the status surface must mention the retry note",
            h.prefs.secureStorageError.orEmpty().contains(retryNote())
        )
        assertNoSecretMaterial(h.prefs.secureStorageError)
        assertEquals("the active disk store is still cleared", 1, h.disk.clearCalls)
        assertNull(h.prefs.zoteroApiKey)
        assertEquals("the cleanup hook ran once", 1, h.hook.calls)
    }

    @Test
    fun clearAllSecretsWithUnrecordedLegacyResidualReportsNoAutomaticRetry() {
        val h = Harness(strings)
        h.seedZoteroKey(apiKeyValue)
        h.hook.behavior = { recordedAttempt(residual = true, retryRecorded = false) }

        val result = h.prefs.clearAllSecrets()

        assertFalse(result.isSuccess)
        assertTrue(result.memoryCleared)
        assertFalse(result.diskCleared)
        assertNotNull(result.failure)
        assertTrue(
            "unrecorded residual must say no launch retries by itself: ${result.failure}",
            result.failure.orEmpty().contains(unrecordedNote())
        )
        assertFalse(
            "must not promise a retry when the record was refused",
            result.failure.orEmpty().contains(retryNote())
        )
        assertNoSecretMaterial(result.failure)
        assertTrue(h.prefs.savedSecretsMaySurviveWipe)
        assertFalse("the retry record was refused by the disk", h.prefs.wipeRetryIsRecorded)
        assertNoSecretMaterial(h.prefs.secureStorageError)
    }

    @Test
    fun clearAllSecretsRecoversWhenTheLegacyCleanupHookSucceedsAndClearsResidualFlags() {
        val h = Harness(strings)
        h.seedZoteroKey(apiKeyValue)
        h.hook.behavior = { recordedAttempt(residual = true, retryRecorded = true) }

        val failed = h.prefs.clearAllSecrets()
        assertFalse(failed.isSuccess)
        assertTrue(h.prefs.savedSecretsMaySurviveWipe)

        h.hook.behavior = { recordedAttempt(residual = false, retryRecorded = true) }

        val recovered = h.prefs.clearAllSecrets()

        assertTrue("a successful hook restores a complete wipe", recovered.isSuccess)
        assertTrue(recovered.memoryCleared)
        assertTrue(recovered.diskCleared)
        assertNull(recovered.failure)
        assertFalse("the legacy residual flag must be cleared", h.prefs.savedSecretsMaySurviveWipe)
        assertTrue("the retry-record flag returns to its normal true state", h.prefs.wipeRetryIsRecorded)
        assertNull("no residual note may remain on the status surface", h.prefs.secureStorageError)
        assertEquals(2, h.hook.calls)
        assertNull(h.prefs.zoteroApiKey)
    }

    @Test
    fun throwingLegacyCleanupHookIsTreatedAsUnrecordedResidualWithoutCrashing() {
        val h = Harness(strings)
        h.seedZoteroKey(apiKeyValue)
        h.hook.behavior = { throw IllegalStateException("hook failed") }

        val result = h.prefs.clearAllSecrets()

        assertFalse(result.isSuccess)
        assertTrue(result.memoryCleared)
        assertFalse(result.diskCleared)
        assertNotNull(result.failure)
        assertTrue(
            "a throwing hook cannot prove the record is on disk: ${result.failure}",
            result.failure.orEmpty().contains(unrecordedNote())
        )
        assertNoSecretMaterial(result.failure)
        assertTrue(h.prefs.savedSecretsMaySurviveWipe)
        assertFalse(h.prefs.wipeRetryIsRecorded)
    }

    // ---------------------------------------------------------------------------------------
    // removeCredentials / signOutOneDriveSession with the legacy cleanup hook
    // ---------------------------------------------------------------------------------------

    @Test
    fun signOutWithRecordedLegacyResidualReportsLeftBehindNotPersisted() {
        val h = Harness(strings)
        h.seedOneDriveSession()
        h.hook.behavior = { recordedAttempt(residual = true, retryRecorded = true) }

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(
            "active removal succeeded, but saved credentials may still be in the legacy container",
            CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND,
            removal
        )
        assertTrue(removal != CredentialRemoval.PERSISTED)
        assertNull("the active session is removed from this process", h.prefs.oneDriveAccessToken)
        assertNull(h.prefs.oneDriveRefreshToken)
        assertTrue("a readable legacy container may still hold saved credentials", h.prefs.savedSecretsMaySurviveWipe)
        assertTrue("the retry record is promised", h.prefs.wipeRetryIsRecorded)
        assertNotNull(h.prefs.secureStorageError)
        assertTrue(
            "the sign-out residual must be visible on the status surface",
            h.prefs.secureStorageError.orEmpty().contains(retryNote())
        )
        assertNoSecretMaterial(h.prefs.secureStorageError)
        assertEquals(1, h.hook.calls)
        assertEquals(1, h.disk.credentialRemovalCalls)
        assertFalse(
            "the active container itself must not be destroyed for a legacy residual",
            h.deleteCalls.isNotEmpty()
        )
    }

    @Test
    fun signOutWithUnrecordedLegacyResidualReportsLeftUnrecorded() {
        val h = Harness(strings)
        h.seedOneDriveSession()
        h.hook.behavior = { recordedAttempt(residual = true, retryRecorded = false) }

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(
            "without a retry record the legacy session may return",
            CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED,
            removal
        )
        assertTrue(h.prefs.savedSecretsMaySurviveWipe)
        assertFalse(h.prefs.wipeRetryIsRecorded)
        assertNotNull(h.prefs.secureStorageError)
        assertTrue(
            "the status surface must not promise a retry",
            h.prefs.secureStorageError.orEmpty().contains(unrecordedNote())
        )
        assertNoSecretMaterial(h.prefs.secureStorageError)
    }

    @Test
    fun removeCredentialsReturnsPersistedAndClearsResidualFlagsAfterHookSucceeds() {
        val h = Harness(strings)
        h.seedOneDriveSession()
        h.hook.behavior = { recordedAttempt(residual = true, retryRecorded = true) }

        val residual = h.resilient.removeCredentials(
            "onedrive_access_token",
            "onedrive_refresh_token",
            "onedrive_account_email",
            "onedrive_account_display_name"
        )
        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND, residual)
        assertTrue(h.resilient.savedSecretsMaySurviveWipe)
        assertTrue(h.resilient.wipeRetryIsRecorded)

        h.hook.behavior = { recordedAttempt(residual = false, retryRecorded = true) }

        val persisted = h.resilient.removeCredentials("onedrive_access_token")

        assertEquals(
            "a successful legacy cleanup restores the normal persisted result",
            CredentialRemoval.PERSISTED,
            persisted
        )
        assertFalse("the residual flag is cleared", h.resilient.savedSecretsMaySurviveWipe)
        assertTrue(h.resilient.wipeRetryIsRecorded)
        assertNull("no residual note remains in the runtime error surface", h.resilient.runtimeFailureError)
    }

    @Test
    fun removeCredentialsDoesNotReportPersistedWhileLegacyResidualIsReadable() {
        val h = Harness(strings)
        h.hook.behavior = { recordedAttempt(residual = true, retryRecorded = true) }

        val outcome = h.resilient.removeCredentials("onedrive_access_token")

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND, outcome)
        assertTrue("the status surface carries the residual note", h.resilient.runtimeFailureError.orEmpty().contains(retryNote()))

        h.hook.behavior = { recordedAttempt(residual = true, retryRecorded = false) }

        val unrecorded = h.resilient.removeCredentials("onedrive_access_token")

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED, unrecorded)
        assertTrue(h.resilient.runtimeFailureError.orEmpty().contains(unrecordedNote()))
        assertNoSecretMaterial(h.resilient.runtimeFailureError)
    }

    @Test
    fun signOutOnMemoryOnlyStoreReportsSavedCredentialsClearedWhenHookDestroysReadableLegacyContainer() {
        val h = Harness(strings, persistent = false)
        h.seedOneDriveSession()
        h.hook.behavior = { recordedAttempt(residual = false, retryRecorded = true) }

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(
            "the sign-out destroyed a readable legacy container while holding memory only",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            removal
        )
        assertNull("the active session is removed from memory", h.prefs.oneDriveAccessToken)
        assertNull(h.prefs.oneDriveRefreshToken)
        assertFalse("nothing readable is left behind", h.prefs.savedSecretsMaySurviveWipe)
        assertTrue(h.prefs.wipeRetryIsRecorded)
        assertNull("a cleared outcome is a notice, not a storage error", h.prefs.secureStorageError)
        assertEquals("the cleanup hook ran once", 1, h.hook.calls)
        assertTrue(
            "the active container is not destroyed for a legacy cleanup",
            h.deleteCalls.isEmpty()
        )
    }

    @Test
    fun signOutOnMemoryOnlyStoreReportsNothingPersistedWhenLegacyCleanupIsANoOp() {
        val h = Harness(strings, persistent = false)
        h.seedOneDriveSession()
        h.hook.behavior = {
            SecretMigrationBridge.legacyCleanupAttempt(
                attempted = false,
                outcome = null,
                residualReadable = false,
                retryRecorded = true,
                destroyedReadableContainer = false
            )
        }

        val removal = h.prefs.signOutOneDriveSession()

        assertEquals(
            "no readable container existed before or after, so nothing changed on disk",
            CredentialRemoval.NOTHING_PERSISTED,
            removal
        )
        assertNull(h.prefs.oneDriveAccessToken)
        assertFalse(h.prefs.savedSecretsMaySurviveWipe)
        assertNull(h.prefs.secureStorageError)
        assertEquals(1, h.hook.calls)
    }

    @Test
    fun memoryOnlySignOutDestroysReadableLegacyContainerThroughCoordinatorAndReportsCleared() {
        val events = mutableListOf<String>()
        val general = CoordinatorGeneralStore(events)
        val cleanupKey = SecretMigrationBridge.legacyCleanupKey()
        var artifactsPresent = true
        var destroyCalls = 0
        val coordinator = SecretMigrationBridge.createCoordinator(
            generalStore = general,
            destroyLegacyContainer = {
                destroyCalls++
                artifactsPresent = false
                ContainerDestruction(filesGone = true, keyDeleted = true)
            },
            legacyArtifactsPresent = { artifactsPresent },
            delaysMs = emptyList(),
            sleep = {},
            onRetry = {}
        )
        val resilient = ResilientSecretStore(
            delegate = InMemorySecretStore(strings),
            deleteDiskContainer = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        )
        SecretMigrationBridge.attachLegacyCleanupHook(resilient, coordinator)
        val prefs = AppPreferences.createForTesting(
            secretStore = resilient,
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        )
        prefs.oneDriveAccessToken = accessTokenValue
        prefs.oneDriveRefreshToken = refreshTokenValue
        prefs.oneDriveAccountEmail = emailValue

        val first = prefs.signOutOneDriveSession()

        assertEquals(
            "the sign-out destroyed a readable legacy container while holding memory only",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            first
        )
        assertFalse("nothing readable is left behind", prefs.savedSecretsMaySurviveWipe)
        assertTrue(prefs.wipeRetryIsRecorded)
        assertNull("a cleared outcome is a notice, not a storage error", prefs.secureStorageError)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(1, destroyCalls)
        assertFalse(
            "the cleanup record is cleared after success",
            general.getBoolean(cleanupKey, false)
        )
        assertNoSecretMaterial(prefs.secureStorageError)

        val second = prefs.signOutOneDriveSession()

        assertEquals(
            "once the legacy container is gone this is an ordinary memory-only sign-out",
            CredentialRemoval.NOTHING_PERSISTED,
            second
        )
        assertEquals("nothing is left to destroy on a second sign-out", 1, destroyCalls)
    }

    @Test
    fun memoryOnlySignOutWithOnlyAStaleCleanupRecordReportsNothingPersisted() {
        val events = mutableListOf<String>()
        val general = CoordinatorGeneralStore(events)
        val cleanupKey = SecretMigrationBridge.legacyCleanupKey()
        general.seedBoolean(cleanupKey, true)
        var destroyCalls = 0
        val coordinator = SecretMigrationBridge.createCoordinator(
            generalStore = general,
            destroyLegacyContainer = {
                destroyCalls++
                ContainerDestruction(filesGone = true, keyDeleted = true)
            },
            legacyArtifactsPresent = { false },
            delaysMs = emptyList(),
            sleep = {},
            onRetry = {}
        )
        val resilient = ResilientSecretStore(
            delegate = InMemorySecretStore(strings),
            deleteDiskContainer = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        )
        SecretMigrationBridge.attachLegacyCleanupHook(resilient, coordinator)
        val prefs = AppPreferences.createForTesting(
            secretStore = resilient,
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        )
        prefs.oneDriveAccessToken = accessTokenValue

        val removal = prefs.signOutOneDriveSession()

        assertEquals(
            "a stale record with no readable legacy container cleared nothing",
            CredentialRemoval.NOTHING_PERSISTED,
            removal
        )
        assertEquals("the recorded cleanup is still finished", 1, destroyCalls)
        assertFalse("the stale cleanup record is cleared", general.getBoolean(cleanupKey, false))
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertNull(prefs.secureStorageError)
        assertNull(prefs.oneDriveAccessToken)
    }

    // ---------------------------------------------------------------------------------------
    // LegacySecretCleanupCoordinator record-key protocol
    // ---------------------------------------------------------------------------------------

    private class CoordinatorHarness(
        delaysMs: List<Long> = listOf(5L)
    ) {
        val events = mutableListOf<String>()
        val sleeps = mutableListOf<Long>()
        val general = CoordinatorGeneralStore(events)
        val cleanupKey: String = SecretMigrationBridge.legacyCleanupKey()
        val oldKey: String = SecretMigrationBridge.keyConstant()
        val newKey: String = SecretMigrationBridge.newContainerWipeKey()
        var artifactsPresent: Boolean = true
        var destroyCalls: Int = 0
        var destroyOutcome: () -> ContainerDestruction = {
            ContainerDestruction(filesGone = true, keyDeleted = true)
        }

        val coordinator: Any

        init {
            coordinator = SecretMigrationBridge.createCoordinator(
                generalStore = general,
                destroyLegacyContainer = {
                    destroyCalls++
                    events += "destroyer"
                    destroyOutcome()
                },
                legacyArtifactsPresent = {
                    events += "artifactsPresent"
                    artifactsPresent
                },
                delaysMs = delaysMs,
                sleep = { sleeps += it },
                onRetry = { events += "retry:${it.javaClass.simpleName}" }
            )
        }

        fun retry(): Any = SecretMigrationBridge.retryForUserAction(coordinator)
    }

    @Test
    fun coordinatorWritesCleanupRecordBeforeDeletingAndClearsItOnSuccessWithoutTouchingOtherKeys() {
        val h = CoordinatorHarness()
        val attempt = h.retry()

        assertTrue(SecretMigrationBridge.attemptAttempted(attempt))
        assertFalse("a finished cleanup leaves no readable residual", SecretMigrationBridge.attemptResidualReadable(attempt))
        assertTrue(SecretMigrationBridge.attemptRetryRecorded(attempt))
        val outcome = SecretMigrationBridge.attemptOutcome(attempt)
        assertNotNull(outcome)
        assertTrue(outcome!!.secretsGone)
        assertEquals(1, h.destroyCalls)
        assertFalse("the cleanup record is cleared after success", h.general.getBoolean(h.cleanupKey, false))
        assertFalse("the old wipe key is untouched", h.general.getBoolean(h.oldKey, false))
        assertFalse("the new wipe key is untouched", h.general.getBoolean(h.newKey, false))
        assertTrue(
            "no write may touch KEY or NEW_CONTAINER_WIPE_KEY",
            h.general.durableWrites.all { it.startsWith("${h.cleanupKey}=") }
        )
        val writeIndex = h.events.indexOf("durable:${h.cleanupKey}=true")
        val deleteIndex = h.events.indexOf("destroyer")
        assertTrue(
            "the cleanup record must be written before the legacy destroyer runs",
            writeIndex >= 0 && deleteIndex > writeIndex
        )
    }

    @Test
    fun coordinatorFailureKeepsCleanupRecordAndRetriesLaterOnTheSameUserAction() {
        val h = CoordinatorHarness(delaysMs = listOf(5L))
        h.destroyOutcome = { ContainerDestruction(filesGone = false, keyDeleted = false) }

        val failed = h.retry()

        assertTrue(SecretMigrationBridge.attemptAttempted(failed))
        assertTrue("a failed delete leaves a readable residual", SecretMigrationBridge.attemptResidualReadable(failed))
        assertTrue(SecretMigrationBridge.attemptRetryRecorded(failed))
        assertTrue("the legacy cleanup record stays on disk", h.general.getBoolean(h.cleanupKey, true))
        assertFalse(h.general.getBoolean(h.oldKey, false))
        assertFalse(h.general.getBoolean(h.newKey, false))
        assertEquals("one attempt plus one after each wait", 2, h.destroyCalls)
        assertEquals(listOf(5L), h.sleeps)
        assertTrue(
            "no write may touch KEY or NEW_CONTAINER_WIPE_KEY",
            h.general.durableWrites.all { it.startsWith("${h.cleanupKey}=") }
        )

        h.destroyOutcome = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        val recovered = h.retry()

        assertTrue(SecretMigrationBridge.attemptAttempted(recovered))
        assertFalse(SecretMigrationBridge.attemptResidualReadable(recovered))
        assertTrue(SecretMigrationBridge.attemptRetryRecorded(recovered))
        assertFalse("a later success clears the cleanup record", h.general.getBoolean(h.cleanupKey, false))
        assertFalse(h.general.getBoolean(h.oldKey, false))
        assertFalse(h.general.getBoolean(h.newKey, false))
        assertEquals(3, h.destroyCalls)
    }

    @Test
    fun coordinatorReportsUnrecordedResidualWhenTheRecordCannotBeWritten() {
        val h = CoordinatorHarness()
        h.general.refuseDurable = { key, value -> key == h.cleanupKey && value }
        h.destroyOutcome = { ContainerDestruction(filesGone = false, keyDeleted = false) }

        val attempt = h.retry()

        assertTrue(SecretMigrationBridge.attemptAttempted(attempt))
        assertTrue(SecretMigrationBridge.attemptResidualReadable(attempt))
        assertFalse("the record was refused, so no retry is promised", SecretMigrationBridge.attemptRetryRecorded(attempt))
        assertFalse(h.general.getBoolean(h.cleanupKey, false))
        assertFalse(h.general.getBoolean(h.oldKey, false))
        assertFalse(h.general.getBoolean(h.newKey, false))
        assertTrue(
            "no write may touch KEY or NEW_CONTAINER_WIPE_KEY",
            h.general.durableWrites.all { it.startsWith("${h.cleanupKey}=") }
        )
    }

    @Test
    fun coordinatorIsANoOpWhenNoLegacyArtifactsOrRecordExist() {
        val h = CoordinatorHarness()
        h.artifactsPresent = false

        val attempt = h.retry()

        assertFalse("nothing to do means no attempt", SecretMigrationBridge.attemptAttempted(attempt))
        assertFalse(SecretMigrationBridge.attemptResidualReadable(attempt))
        assertNull(SecretMigrationBridge.attemptOutcome(attempt))
        assertEquals(0, h.destroyCalls)
        assertTrue("a no-op must not write any preference", h.general.durableWrites.isEmpty())
        assertTrue(h.events.none { it == "destroyer" })
    }

    @Test
    fun coordinatorAttachedToResilientStoreBlocksSuccessUntilCleanupSucceeds() {
        val events = mutableListOf<String>()
        val general = CoordinatorGeneralStore(events)
        var artifactsPresent = true
        var destroyOutcome: () -> ContainerDestruction = {
            ContainerDestruction(filesGone = false, keyDeleted = false)
        }
        val coordinator = SecretMigrationBridge.createCoordinator(
            generalStore = general,
            destroyLegacyContainer = {
                events += "destroyer"
                destroyOutcome()
            },
            legacyArtifactsPresent = { artifactsPresent },
            delaysMs = listOf(5L),
            sleep = {},
            onRetry = {}
        )
        val cleanupKey = SecretMigrationBridge.legacyCleanupKey()
        val disk = HealthyDiskStore(strings)
        val resilient = ResilientSecretStore(
            delegate = disk,
            deleteDiskContainer = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        )
        SecretMigrationBridge.attachLegacyCleanupHook(resilient, coordinator)
        val prefs = AppPreferences.createForTesting(
            secretStore = resilient,
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        )
        prefs.zoteroApiKey = apiKeyValue

        val failed = prefs.clearAllSecrets()

        assertFalse(failed.isSuccess)
        assertFalse(failed.diskCleared)
        assertTrue(prefs.savedSecretsMaySurviveWipe)
        assertTrue(prefs.wipeRetryIsRecorded)
        assertTrue(general.getBoolean(cleanupKey, true))
        assertTrue(failed.failure.orEmpty().contains(retryNote()))
        assertNoSecretMaterial(failed.failure)

        destroyOutcome = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        artifactsPresent = false
        val recovered = prefs.clearAllSecrets()

        assertTrue("after the legacy cleanup succeeds the wipe is complete", recovered.isSuccess)
        assertNull(recovered.failure)
        assertFalse(general.getBoolean(cleanupKey, false))
        assertFalse(prefs.savedSecretsMaySurviveWipe)
        assertNull(prefs.zoteroApiKey)
    }

    // ---------------------------------------------------------------------------------------
    // Readable-versus-present legacy cleanup semantics and destruction outcome boundaries
    // ---------------------------------------------------------------------------------------

    private class CleanupReadabilityScenario(
        readable: Boolean,
        strings: AppStrings
    ) {
        val events = mutableListOf<String>()
        val general = CoordinatorGeneralStore(events)
        val cleanupKey: String = SecretMigrationBridge.legacyCleanupKey()
        var artifactsPresent: Boolean = true
        var destroyCalls: Int = 0
        val coordinator: Any = SecretMigrationBridge.createCoordinator(
            generalStore = general,
            destroyLegacyContainer = {
                destroyCalls++
                artifactsPresent = false
                ContainerDestruction(filesGone = true, keyDeleted = true)
            },
            legacyArtifactsPresent = { artifactsPresent },
            legacyReadableContainerPresent = { readable },
            delaysMs = emptyList(),
            sleep = {},
            onRetry = {}
        )
        val prefs: AppPreferences

        init {
            val resilient = ResilientSecretStore(
                delegate = InMemorySecretStore(strings),
                deleteDiskContainer = { ContainerDestruction(filesGone = true, keyDeleted = true) }
            )
            SecretMigrationBridge.attachLegacyCleanupHook(resilient, coordinator)
            prefs = AppPreferences.createForTesting(
                secretStore = resilient,
                generalStore = InMemoryGeneralPrefsStore(),
                strings = strings
            )
        }
    }

    @Test
    fun coordinatorDistinguishesUnreadableLegacyResidueFromAReadableContainer() {
        val direct = CleanupReadabilityScenario(readable = false, strings = strings)
        val attempt = SecretMigrationBridge.retryForUserAction(direct.coordinator)

        assertTrue(SecretMigrationBridge.attemptAttempted(attempt))
        assertFalse(
            "destroying an unreadable residue is not destroying a readable container",
            SecretMigrationBridge.attemptDestroyedReadableContainer(attempt)
        )
        assertFalse(SecretMigrationBridge.attemptResidualReadable(attempt))
        assertEquals(1, direct.destroyCalls)
        assertFalse(direct.general.getBoolean(direct.cleanupKey, false))

        val memoryOnly = CleanupReadabilityScenario(readable = false, strings = strings)
        memoryOnly.prefs.oneDriveAccessToken = accessTokenValue
        memoryOnly.prefs.oneDriveRefreshToken = refreshTokenValue
        memoryOnly.prefs.oneDriveAccountEmail = emailValue

        val removal = memoryOnly.prefs.signOutOneDriveSession()

        assertEquals(
            "an unreadable legacy residue held no saved credentials to clear",
            CredentialRemoval.NOTHING_PERSISTED,
            removal
        )
        assertEquals(1, memoryOnly.destroyCalls)
        assertFalse(memoryOnly.general.getBoolean(memoryOnly.cleanupKey, false))
        assertFalse(memoryOnly.prefs.savedSecretsMaySurviveWipe)
        assertNull(memoryOnly.prefs.secureStorageError)
        assertNull(memoryOnly.prefs.oneDriveAccessToken)

        val readable = CleanupReadabilityScenario(readable = true, strings = strings)
        val readableAttempt = SecretMigrationBridge.retryForUserAction(readable.coordinator)
        assertTrue(
            "destroying a readable legacy container clears saved credentials",
            SecretMigrationBridge.attemptDestroyedReadableContainer(readableAttempt)
        )

        val readableMemoryOnly = CleanupReadabilityScenario(readable = true, strings = strings)
        readableMemoryOnly.prefs.oneDriveAccessToken = accessTokenValue
        assertEquals(
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            readableMemoryOnly.prefs.signOutOneDriveSession()
        )
    }

    // Regression/characterization for the remaining destruction-outcome boundaries: these hold
    // on the previous coordinator as well and guard them while the readable-before flag changes.
    @Test
    fun coordinatorTreatsDeletedKeyAsDestroyedEvenWithFilesOrStaleRecordRemaining() {
        val filesRemain = CoordinatorHarness(delaysMs = emptyList())
        filesRemain.destroyOutcome = { ContainerDestruction(filesGone = false, keyDeleted = true) }

        val kept = filesRemain.retry()

        assertTrue(SecretMigrationBridge.attemptAttempted(kept))
        assertFalse(
            "a deleted key makes remaining files unreadable",
            SecretMigrationBridge.attemptResidualReadable(kept)
        )
        assertTrue(SecretMigrationBridge.attemptRetryRecorded(kept))
        assertTrue(SecretMigrationBridge.attemptDestroyedReadableContainer(kept))
        val keptOutcome = SecretMigrationBridge.attemptOutcome(kept)!!
        assertFalse(keptOutcome.filesGone)
        assertTrue(keptOutcome.keyDeleted)
        assertEquals(WipeRecord.SETTLED, keptOutcome.record)
        assertTrue("a deleted key completes the cleanup", keptOutcome.finished)
        assertFalse(filesRemain.general.getBoolean(filesRemain.cleanupKey, false))
        assertEquals(1, filesRemain.destroyCalls)

        val stale = CoordinatorHarness(delaysMs = emptyList())
        stale.general.refuseDurable = { key, value -> key == stale.cleanupKey && !value }
        stale.destroyOutcome = { ContainerDestruction(filesGone = true, keyDeleted = true) }

        val staleAttempt = stale.retry()

        val staleOutcome = SecretMigrationBridge.attemptOutcome(staleAttempt)!!
        assertFalse(
            "the key is deleted so nothing is readable",
            SecretMigrationBridge.attemptResidualReadable(staleAttempt)
        )
        assertTrue(SecretMigrationBridge.attemptRetryRecorded(staleAttempt))
        assertTrue(SecretMigrationBridge.attemptDestroyedReadableContainer(staleAttempt))
        assertEquals(WipeRecord.STALE, staleOutcome.record)
        assertFalse("a stale record keeps the next launch retrying", staleOutcome.finished)
        assertTrue("a refused clear leaves the record in memory", stale.general.getBoolean(stale.cleanupKey, false))
    }

    @Test
    fun coordinatorKeepsCleanupRecordAndRetriesWhenKeySurvivesEvenIfFilesAreGone() {
        val h = CoordinatorHarness(delaysMs = listOf(5L))
        h.destroyOutcome = { ContainerDestruction(filesGone = true, keyDeleted = false) }

        val failed = h.retry()

        assertTrue(SecretMigrationBridge.attemptAttempted(failed))
        assertTrue("a surviving key leaves a readable residual", SecretMigrationBridge.attemptResidualReadable(failed))
        assertTrue(SecretMigrationBridge.attemptRetryRecorded(failed))
        assertFalse(SecretMigrationBridge.attemptDestroyedReadableContainer(failed))
        val failedOutcome = SecretMigrationBridge.attemptOutcome(failed)!!
        assertTrue(failedOutcome.filesGone)
        assertFalse(failedOutcome.keyDeleted)
        assertEquals(WipeRecord.SETTLED, failedOutcome.record)
        assertFalse(failedOutcome.finished)
        assertTrue("the cleanup record stays for the retry", h.general.getBoolean(h.cleanupKey, true))
        assertEquals("one attempt plus one after each wait", 2, h.destroyCalls)
        assertEquals(listOf(5L), h.sleeps)

        h.destroyOutcome = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        val recovered = h.retry()

        assertFalse(SecretMigrationBridge.attemptResidualReadable(recovered))
        assertTrue(SecretMigrationBridge.attemptDestroyedReadableContainer(recovered))
        assertFalse(h.general.getBoolean(h.cleanupKey, false))
        assertEquals(3, h.destroyCalls)
    }

    @Test
    fun coordinatorReportsUnrecordedResidualWhenKeySurvivesAndRecordIsRefused() {
        val h = CoordinatorHarness(delaysMs = emptyList())
        h.general.refuseDurable = { key, _ -> key == h.cleanupKey }
        h.destroyOutcome = { ContainerDestruction(filesGone = true, keyDeleted = false) }

        val attempt = h.retry()

        assertTrue(SecretMigrationBridge.attemptAttempted(attempt))
        assertTrue(SecretMigrationBridge.attemptResidualReadable(attempt))
        assertFalse(
            "no record reached the disk, so no automatic retry is promised",
            SecretMigrationBridge.attemptRetryRecorded(attempt)
        )
        assertFalse(SecretMigrationBridge.attemptDestroyedReadableContainer(attempt))
        val outcome = SecretMigrationBridge.attemptOutcome(attempt)!!
        assertFalse(outcome.keyDeleted)
        assertEquals(WipeRecord.UNRECORDED, outcome.record)
        assertFalse(outcome.finished)
        assertFalse(h.general.getBoolean(h.cleanupKey, false))
        assertEquals(1, h.destroyCalls)
    }

    @Test
    fun coordinatorTreatsReadabilityProbeFailureAsReadableAndDestroys() {
        val events = mutableListOf<String>()
        val general = CoordinatorGeneralStore(events)
        val cleanupKey = SecretMigrationBridge.legacyCleanupKey()
        var destroyCalls = 0
        val coordinator = SecretMigrationBridge.createCoordinator(
            generalStore = general,
            destroyLegacyContainer = {
                destroyCalls++
                ContainerDestruction(filesGone = true, keyDeleted = true)
            },
            legacyArtifactsPresent = { true },
            legacyReadableContainerPresent = { throw IllegalStateException("readability probe failed") },
            delaysMs = emptyList(),
            sleep = {},
            onRetry = {}
        )

        val attempt = SecretMigrationBridge.retryForUserAction(coordinator)

        assertTrue(SecretMigrationBridge.attemptAttempted(attempt))
        assertTrue(
            "unknown readability must be treated conservatively as a readable container",
            SecretMigrationBridge.attemptDestroyedReadableContainer(attempt)
        )
        assertFalse(SecretMigrationBridge.attemptResidualReadable(attempt))
        assertEquals(1, destroyCalls)
        assertFalse(general.getBoolean(cleanupKey, false))
    }
}
