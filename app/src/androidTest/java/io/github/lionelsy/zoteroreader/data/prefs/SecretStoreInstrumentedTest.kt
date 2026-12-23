package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.SecretKey

/**
 * Device-level acceptance tests for the real encrypted credential store.
 *
 * Unlike `AppPreferencesClearTest` (JVM, fake stores), every test here drives the production
 * [AppPreferences] constructor, so it exercises Android Keystore, the new Keystore AES-256-GCM
 * container in `noBackupFilesDir` and, where a test builds one, the read-only legacy
 * `shared_prefs/zotero_od_secure_secrets.xml` migration source.
 *
 * Covered guarantees:
 *
 *  1. Writing credentials and calling [AppPreferences.clearAllSecrets] makes every secret
 *     unreadable through the same instance and through the published settings snapshot.
 *  2. After a **degraded init** (Keystore cannot open the encrypted container), the container
 *     that survived on disk is destroyed, and `clearAllSecrets()` still reports a successful
 *     wipe, without claiming a second destruction.
 *  3. Re-creating [AppPreferences] after the wipe exposes no secrets, no account identifiers and
 *     no stale OneDrive scope state, while the wiped container itself stays readable.
 *  4. A **runtime decryption failure** (corrupted ciphertext entry) downgrades the store to
 *     memory-only and destroys the now-untrustworthy disk container as part of the downgrade;
 *     `clearAllSecrets()` reports the completed wipe without a second destruction.
 *  5. A corrupted ciphertext entry found at **init** is recognised as confirmed corruption on
 *     this device: the container files are reset and the store is rebuilt at once instead of being
 *     retried first; the new master key alias survives the reset.
 *  6. A sign-out the **disk refuses** makes the store give up on the disk and destroy the
 *     container's master key, and the next launch finds neither the session nor the Zotero Key.
 *  7. The record of a new-container destruction an earlier process did **not finish** is acted on
 *     before the next launch opens anything: the container is destroyed, not read.
 *  8. A recorded wipe that **cannot be finished** keeps that launch off the disk: the deleted
 *     session is not read back, and the launch after it finishes the wipe and starts over.
 *  9. A degraded launch that could **not destroy** the container it left behind reports the
 *     deleted session as left behind on sign-out, and destroys the container when all data is
 *     cleared.
 * 10. A record of a destruction that the disk **refuses to drop** keeps the launches after it off
 *     the disk: nothing is saved where the record would have it destroyed, and once the disk
 *     takes the write the store starts over.
 * 11-14. The new Keystore-backed container itself: round trip with fresh nonces, tamper detection,
 *     production destruction of only the new artifacts, and a non-AES key at the new alias.
 * 15-20. The legacy migration: lossless known-key copy and cleanup, read-only reader prechecks,
 *     transient and confirmed corruption handling, idempotent reruns and an old pending-wipe
 *     record that destroys instead of migrating.
 *
 * Implementation boundaries:
 *
 *  - A device whose AndroidKeyStore provider is missing or crashes at the framework level cannot
 *    be created from inside an instrumentation test. The degraded-init tests instead reproduce the
 *    exact observable failure: a non-AES RSA key occupies `NEW_SECRET_KEY_ALIAS`, so
 *    [KeystoreSecretStore] cannot load it as a secret key on both init attempts. That drives the
 *    production `initStores` first-catch / second-catch path.
 *  - A master key that survives its deletion cannot be produced on a real Keystore, so tests 8
 *    and 9 stand in for the new-container destruction through the constructor that takes one,
 *    and document the stand-in where they use it. Test 10 needs no stand-in: with the
 *    `shared_prefs` directory unwritable the real destruction gets the new master key deleted, and
 *    only its record is refused.
 *
 * These tests deliberately delete the process-wide default master keys between cases. Run this
 * class in its own instrumentation process (or in isolation); other tests that rely on the
 * `ZoteroOdApplication` preferences singleton in the same process would observe a degraded store.
 *
 * Run on an API 26+ emulator/device:
 * `./gradlew :app:connectedDebugAndroidTest \
 *   -Pandroid.testInstrumentationRunnerArguments.class=io.github.lionelsy.zoteroreader.data.prefs.SecretStoreInstrumentedTest`
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class SecretStoreInstrumentedTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun resetPersistentState() {
        // The Application singleton opens its own preferences in a background warm-up, which reads
        // OneDrive credentials while constructing the auth manager. Park that store in memory-only
        // fallback before this class deletes the master keys: the helper overwrites the new secret
        // container with invalid bytes so the next credential read is classified as confirmed
        // corruption and degrades the store, and its later read can no longer destroy the artifacts
        // a test just planted.
        parkApplicationPrefsInMemoryFallback()

        deletePreferencesFiles()
        deleteMasterKeyAlias()
        deleteNewSecretArtifacts()
    }

    /**
     * Forces the process-wide Application preferences store into memory-only fallback so its
     * background warm-up can no longer read the disk or destroy master keys behind a test's back.
     */
    private fun parkApplicationPrefsInMemoryFallback() {
        val application = context.applicationContext as? ZoteroOdApplication ?: return
        val appPrefs = runCatching { application.prefs }.getOrNull() ?: return
        // P1-9/R-E1: do NOT rely on deleting the master-key alias alone: with the precise classifier a
        // read after only deleting an alias is no longer guaranteed to be classified as confirmed
        // corruption on every API level (conservative numeric codes on API 31-32, varying shapes).
        runCatching { appPrefs.oneDriveRefreshToken = "prefs-parking-probe" }   // probe creates/updates container
        val wrote = runCatching {
            newSecretContainerFile(context.noBackupFilesDir).writeBytes("not-a-zrs2-container".toByteArray(Charsets.UTF_8))
        }.isSuccess
        if (!wrote) deleteNewSecretKeyAlias()                                   // last-resort fallback on unwritable dir; best-effort only: a live store with a cached masterKey may not degrade immediately
        runCatching { appPrefs.oneDriveRefreshToken }                           // read → SecretContainerCorruptedException → confirmed corrupt → degradeToMemory (destroys container + aliases)
        runCatching { appPrefs.oneDriveRefreshToken = null }                    // drop probe from memory fallback
    }

    @After
    fun removePersistentArtifacts() {
        // In case a test died with the directory unwritable: every later test writes there.
        File(context.applicationInfo.dataDir, "shared_prefs").setWritable(true, true)
        context.noBackupFilesDir.setWritable(true, true)
        deletePreferencesFiles()
        deleteMasterKeyAlias()
        deleteNewSecretArtifacts()
    }

    // ---------------------------------------------------------------------------------------
    // 1. Clear removes every secret from the active encrypted store
    // ---------------------------------------------------------------------------------------

    @Test
    fun clearAllSecrets_removesSecretsFromActiveEncryptedStore() {
        val prefs = newPreferences()
        assertTrue(
            "the real Keystore-backed container must be active on this device",
            prefs.isSecureStorageAvailable
        )

        prefs.zoteroApiKey = API_KEY
        prefs.oneDriveAccessToken = ACCESS_TOKEN
        prefs.oneDriveRefreshToken = REFRESH_TOKEN
        prefs.oneDriveTokenExpiresAt = 1_700_000_000_000L
        prefs.oneDriveAccountEmail = ACCOUNT_EMAIL
        prefs.oneDriveAccountDisplayName = "Instrumented User"
        prefs.oneDrivePkceCodeVerifier = "pkce-verifier"
        prefs.oneDriveOAuthState = "oauth-state"
        prefs.oneDriveOAuthStateCreatedAt = 111L
        prefs.oneDriveSignInAttemptAt = 222L
        prefs.zoteroUserId = "42"
        prefs.zoteroUsername = "researcher"
        prefs.zoteroReadOnlyVerified = true
        prefs.oneDriveClientId = "client-id"

        assertEquals("the credential must be readable before the wipe", API_KEY, prefs.zoteroApiKey)

        val result = prefs.clearAllSecrets()

        assertTrue("a healthy encrypted store must report a complete wipe", result.isSuccess)
        assertTrue(result.memoryCleared)
        assertTrue(result.diskCleared)
        assertNull(result.failure)
        assertEquals("the wipe outcome must be kept for the settings surface", result, prefs.lastSecretWipeResult)

        assertNull(prefs.zoteroApiKey)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(0L, prefs.oneDriveSignInAttemptAt)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.zoteroUserId)
        assertNull(prefs.zoteroUsername)
        assertNull(prefs.oneDriveClientId)

        val snapshot = prefs.settingsFlow.value
        assertFalse(snapshot.hasZoteroApiKey)
        assertEquals("", snapshot.maskedZoteroApiKey)
        assertFalse(snapshot.hasOneDriveToken)
        assertNull(snapshot.oneDriveAccountEmail)
        assertNull(snapshot.zoteroUserId)
        assertNull(snapshot.oneDriveClientId)
    }

    // ---------------------------------------------------------------------------------------
    // 2. Degraded init: the surviving container must be destroyed and the wipe must succeed
    // ---------------------------------------------------------------------------------------

    @Test
    fun degradedInitThenClearAllSecrets_destroysEncryptedContainer() {
        // Build a real new container with real ciphertext first, so the degraded init has
        // something recoverable on disk that must not survive.
        val healthy = newPreferences()
        assertTrue(healthy.isSecureStorageAvailable)
        healthy.zoteroApiKey = API_KEY
        healthy.oneDriveRefreshToken = REFRESH_TOKEN

        val container = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("precondition: the encrypted container must exist on disk", container.exists())
        assertTrue("precondition: the new master key must exist", newSecretKeyAliasExists())

        // Make every further attempt to open the new container fail, exactly as a Keystore that
        // can no longer serve the new master key would.
        installIncompatibleNewMasterKey()

        val degraded = newPreferences()

        assertFalse(
            "a store that cannot open the encrypted container must be memory-only",
            degraded.isSecureStorageAvailable
        )
        assertNotNull("the degraded init must be visible on the error surface", degraded.secureStorageError)
        assertTrue(
            "the degraded init must report that the unreadable container was destroyed: " +
                degraded.secureStorageError,
            degraded.secureStorageError.orEmpty()
                .contains(context.getString(R.string.settings_secret_container_deleted_note))
        )
        assertFalse("the container must not survive a degraded init", container.exists())
        assertFalse("the new master key must not survive a degraded init", newSecretKeyAliasExists())

        // Secrets written now go to volatile memory only; they must still be wiped by clear.
        degraded.zoteroApiKey = "memory-only-api-key"
        assertEquals("memory-only-api-key", degraded.zoteroApiKey)

        // The degraded init already destroyed the unreadable container, so clear-all has nothing
        // left to destroy and does not claim a second deletion.
        val result = degraded.clearAllSecrets()

        assertTrue(result.isSuccess)
        assertTrue(result.memoryCleared)
        assertTrue(result.diskCleared)
        assertFalse("nothing was left to destroy", result.diskContainerDeleted)
        assertNull(result.failure)
        assertNull("the memory-only secret must be wiped", degraded.zoteroApiKey)
        assertEquals(result, degraded.lastSecretWipeResult)
        assertFalse("no encrypted container may remain after the wipe", container.exists())
        assertFalse(
            "the crypto-erase must also remove the Keystore master key",
            newSecretKeyAliasExists()
        )
    }

    // ---------------------------------------------------------------------------------------
    // 3. Re-opening the store after a wipe exposes nothing
    // ---------------------------------------------------------------------------------------

    @Test
    fun recreatedPreferencesAfterClear_exposeNoSecrets() {
        val prefs = newPreferences()
        prefs.zoteroApiKey = API_KEY
        prefs.oneDriveRefreshToken = REFRESH_TOKEN
        prefs.oneDriveAccountEmail = ACCOUNT_EMAIL
        prefs.zoteroUserId = "42"
        prefs.oneDriveClientId = "client-id"
        prefs.oneDriveBasePath = "Custom/Zotero"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED

        val result = prefs.clearAllSecrets()
        assertTrue(result.isSuccess)

        // A brand-new instance reads the same on-disk container, like the next app launch.
        val reopened = newPreferences()

        assertTrue("the wiped container must still be readable", reopened.isSecureStorageAvailable)
        assertNull(reopened.secureStorageError)
        assertNull(reopened.zoteroApiKey)
        assertNull(reopened.oneDriveRefreshToken)
        assertNull(reopened.oneDriveAccountEmail)
        assertNull(reopened.zoteroUserId)
        assertNull(reopened.oneDriveClientId)
        assertEquals(AppPreferences.DEFAULT_ONEDRIVE_BASE_PATH, reopened.oneDriveBasePath)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, reopened.oneDriveScopeStatus)

        val snapshot = reopened.settingsFlow.value
        assertFalse(snapshot.hasZoteroApiKey)
        assertFalse(snapshot.hasOneDriveToken)
        assertNull(snapshot.oneDriveAccountEmail)
        assertNull(snapshot.zoteroUserId)
        assertNull(snapshot.oneDriveClientId)
        assertNull("a freshly opened instance has not performed a wipe", reopened.lastSecretWipeResult)
    }

    // ---------------------------------------------------------------------------------------
    // 4. Runtime decryption failure: the downgrade destroys the container; clear-all still succeeds
    // ---------------------------------------------------------------------------------------

    @Test
    fun runtimeDecryptFailureThenClearAllSecrets_destroysEncryptedContainer() {
        val prefs = newPreferences()
        assertTrue(prefs.isSecureStorageAvailable)

        prefs.oneDriveAccessToken = ACCESS_TOKEN
        val container = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("precondition: the new container exists", container.exists())
        val original = container.readBytes()
        assertTrue(original.isNotEmpty())
        val tampered = original.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 1).toByte()
        container.writeBytes(tampered)

        assertNull("a failed decrypt must not surface stale plaintext", prefs.oneDriveAccessToken)
        assertFalse("a decrypt failure must downgrade to memory-only", prefs.isSecureStorageAvailable)
        assertNotNull("the runtime failure must be visible on the error surface", prefs.secureStorageError)
        val fallbackTail = context.resources
            .getText(R.string.settings_secret_runtime_fallback)
            .toString()
            .substringAfter("%1\$s")
        assertTrue(
            "the downgrade must be surfaced: ${prefs.secureStorageError}",
            prefs.secureStorageError.orEmpty().contains(fallbackTail)
        )
        assertFalse("ciphertext must not outlive the downgrade", container.exists())
        assertFalse("the new master key must not outlive the downgrade", newSecretKeyAliasExists())

        prefs.oneDriveAccessToken = "memory-only-token"
        val result = prefs.clearAllSecrets()

        assertTrue(result.isSuccess)
        assertTrue(result.diskCleared)
        assertTrue("clear-all must confirm the container was destroyed", result.diskContainerDeleted)
        assertNull(result.failure)
        assertNull(prefs.oneDriveAccessToken)
        assertFalse("no container may remain after the wipe", container.exists())
        assertFalse("the master key must be gone as well", newSecretKeyAliasExists())
    }

    // ---------------------------------------------------------------------------------------
    // 5. Corrupted ciphertext found at init: confirmed corruption is not retried
    // ---------------------------------------------------------------------------------------

    @Test
    fun corruptedEntryAtInit_isRebuiltWithoutRetrying() {
        val healthy = newPreferences()
        assertTrue(healthy.isSecureStorageAvailable)
        healthy.oneDriveAccessToken = ACCESS_TOKEN
        val container = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("precondition: the new container exists", container.exists())
        val original = container.readBytes()
        assertTrue(original.isNotEmpty())
        container.writeBytes(original.copyOf(10))

        val rebuilt = newPreferences()

        assertTrue("the rebuilt container is usable again", rebuilt.isSecureStorageAvailable)
        assertNull("the corrupted credential is gone, not surfaced", rebuilt.oneDriveAccessToken)
        assertTrue("the new master key alias must still exist", newSecretKeyAliasExists())
        rebuilt.zoteroApiKey = API_KEY
        assertEquals("the rebuilt container persists new credentials", API_KEY, newPreferences().zoteroApiKey)
        // The exception this device really throws is the one SecretFailureClassifier has to
        // recognise; a retry would mean it was taken for a transient failure.
        val recent = SafeCrashRecorder.getRecentNonFatals()
        assertTrue(
            "the corrupt open must be recorded as the init failure: $recent",
            recent.any {
                it.contains("[keystore_init_first]") && it.contains("SecretContainerCorruptedException")
            }
        )
        assertTrue(
            "a confirmed-corrupt container is rebuilt at once, not retried: $recent",
            recent.none {
                it.contains("[keystore_init_retry]") && it.contains("SecretContainerCorruptedException")
            }
        )
    }

    // ---------------------------------------------------------------------------------------
    // 6. A sign-out the disk refuses: the store gives up, the master key goes, nothing comes back
    // ---------------------------------------------------------------------------------------

    @Test
    fun aSignOutTheDiskRefuses_destroysTheMasterKey_andTheNextLaunchFindsNothing() {
        val prefs = newPreferences()
        assertTrue(
            "the real Keystore-backed container must be active on this device",
            prefs.isSecureStorageAvailable
        )
        prefs.zoteroApiKey = API_KEY
        prefs.oneDriveAccessToken = ACCESS_TOKEN
        prefs.oneDriveRefreshToken = REFRESH_TOKEN
        val container = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("precondition: the credential is on disk", container.exists())

        val noBackupDir = context.noBackupFilesDir
        assertTrue(
            "precondition: the disk takes a write to begin with",
            runCatching { File(noBackupDir, "probe").apply { writeText("probe") } }.isSuccess
        )
        assertTrue(noBackupDir.setWritable(false, false))
        val removal = try {
            assertFalse(
                "precondition: the disk now refuses writes",
                runCatching { File(noBackupDir, "probe-again").writeText("probe") }.isSuccess
            )
            prefs.signOutOneDriveSession()
        } finally {
            noBackupDir.setWritable(true, true)
        }

        assertEquals(
            "a removal the disk refused is not left in this process",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            removal
        )
        assertFalse("the store gave up on the disk", prefs.isSecureStorageAvailable)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull("the Zotero Key went with the container", prefs.zoteroApiKey)
        assertNotNull("the reason is on the error surface", prefs.secureStorageError)
        assertFalse(
            "the master key is gone: whatever is left on disk cannot be decrypted",
            newSecretKeyAliasExists()
        )
        assertFalse(prefs.savedSecretsMaySurviveWipe)

        val nextLaunch = newPreferences()

        assertNull("the signed-out session must not come back", nextLaunch.oneDriveRefreshToken)
        assertNull("the container went as a whole", nextLaunch.zoteroApiKey)
    }

    // ---------------------------------------------------------------------------------------
    // 7. A recorded wipe is finished before the next launch opens anything
    // ---------------------------------------------------------------------------------------

    @Test
    fun aRecordedWipe_isFinishedBeforeTheNextLaunchOpensTheContainer() {
        val prefs = newPreferences()
        assertTrue(prefs.isSecureStorageAvailable)
        prefs.zoteroApiKey = API_KEY
        prefs.oneDriveRefreshToken = REFRESH_TOKEN
        val container = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("precondition: the new container is on disk", container.exists())

        // What a process leaves behind when it decided to destroy the container and then died, or
        // could not get the master key deleted, before finishing.
        assertTrue(
            "precondition: the record is on disk",
            generalPrefs().edit().putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true).commit()
        )
        assertTrue("precondition: the container is still on disk and readable", container.exists())

        val nextLaunch = newPreferences()

        assertNull(
            "the container is destroyed, not opened: the session is not read back",
            nextLaunch.oneDriveRefreshToken
        )
        assertNull("nor is anything else that was in it", nextLaunch.zoteroApiKey)
        assertFalse(
            "the record goes once the container is gone",
            generalPrefs().getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
        )
        assertTrue(
            "with nothing left to destroy, the store starts over on the disk",
            nextLaunch.isSecureStorageAvailable
        )
        nextLaunch.oneDriveRefreshToken = "signed-in-later"
        assertEquals("signed-in-later", newPreferences().oneDriveRefreshToken)
    }

    // ---------------------------------------------------------------------------------------
    // 8. A recorded wipe that cannot be finished keeps the launch off the disk
    // ---------------------------------------------------------------------------------------

    @Test
    fun aRecordedWipeThatCannotBeFinished_keepsTheLaunchOffTheDisk() {
        val prefs = newPreferences()
        assertTrue(prefs.isSecureStorageAvailable)
        prefs.zoteroApiKey = API_KEY
        prefs.oneDriveRefreshToken = REFRESH_TOKEN
        val container = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("precondition: the new container is on disk", container.exists())
        assertTrue(
            "precondition: the record is on disk",
            generalPrefs().edit().putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true).commit()
        )

        // A master key that survives its deletion cannot be produced on a real Keystore, so the
        // destruction achieves nothing here, until the test lets it. Opening the container now
        // would read the session back.
        var destructionAchievesNothing = true
        val launch = newPreferences(
            standIn = { context ->
                if (destructionAchievesNothing) ContainerDestruction(filesGone = false, keyDeleted = false)
                else destroyProductionSecretContainer(context)
            }
        )

        assertFalse(
            "a launch that could not finish the wipe must not open the container",
            launch.isSecureStorageAvailable
        )
        assertNull("the session the user signed out of is not read back", launch.oneDriveRefreshToken)
        assertNull("nor is anything else that was in the container", launch.zoteroApiKey)
        val launchText = context.getString(R.string.settings_secret_pending_wipe_failed).substringBefore("%1\$s")
        assertTrue(
            "the reason is on the error surface: ${launch.secureStorageError}",
            launch.secureStorageError.orEmpty().contains(launchText)
        )
        assertTrue(
            "and it says the next launch retries",
            launch.secureStorageError.orEmpty().contains(context.getString(R.string.settings_secret_container_delete_failed_note))
        )
        assertTrue(
            "the record stays for the next launch",
            generalPrefs().getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false)
        )
        assertTrue("the container is untouched, so the next launch still has something to finish", container.exists())

        // The container the launch could not destroy is the one holding the session. Signing out
        // destroys it as soon as the destruction can achieve anything, and that is a loss.
        destructionAchievesNothing = false

        assertEquals(
            "the launch knew the container was still there",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            launch.signOutOneDriveSession()
        )

        assertFalse("the container is gone", container.exists())
        assertFalse("and so is the master key", newSecretKeyAliasExists())
        assertFalse(
            "the record goes with it",
            generalPrefs().getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
        )
        assertTrue(
            "the reason text now says so: ${launch.secureStorageError}",
            launch.secureStorageError.orEmpty()
                .contains(context.getString(R.string.settings_secret_container_deleted_note))
        )

        val next = newPreferences()

        assertTrue("with nothing left to destroy, the store starts over on the disk", next.isSecureStorageAvailable)
        assertNull(next.oneDriveRefreshToken)
        assertNull(next.zoteroApiKey)
    }

    // ---------------------------------------------------------------------------------------
    // 9. A degraded launch that could not destroy its container leaves the session behind on
    //    sign-out; clear-all destroys it
    // ---------------------------------------------------------------------------------------

    @Test
    fun aDegradedLaunchThatCouldNotDestroyItsContainer_destroysItWhenAllDataIsCleared() {
        val healthy = newPreferences()
        healthy.oneDriveRefreshToken = REFRESH_TOKEN
        installIncompatibleNewMasterKey()
        // ... and the destruction that launch attempts does not get the master key deleted, until
        // the test lets it. The retry before it has already removed the file; the master key is
        // what is left, and with it whatever ciphertext a failed removal or a stale writer puts back.
        var destructionAchievesNothing = true
        val degraded = newPreferences(
            standIn = { context ->
                if (destructionAchievesNothing) ContainerDestruction(filesGone = true, keyDeleted = false)
                else destroyProductionSecretContainer(context)
            }
        )
        assertFalse(degraded.isSecureStorageAvailable)
        assertTrue("precondition: the master key survived, so the container can still be read", newSecretKeyAliasExists())
        assertTrue("precondition: the launch knows it left a readable container behind", degraded.savedSecretsMaySurviveWipe)

        val removal = degraded.signOutOneDriveSession()

        assertEquals(
            "the session is still in the container the launch could not destroy",
            CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND,
            removal
        )
        assertTrue(degraded.savedSecretsMaySurviveWipe)

        destructionAchievesNothing = false
        assertTrue("clearing all data retries the destruction", degraded.clearAllSecrets().isSuccess)
        assertFalse(degraded.savedSecretsMaySurviveWipe)
        assertFalse("the container is gone", newSecretContainerFile(context.noBackupFilesDir).exists())
        assertFalse("and so is the master key", newSecretKeyAliasExists())
    }

    // ---------------------------------------------------------------------------------------
    // 10. A record the disk refuses to drop keeps every launch off the disk until it does
    // ---------------------------------------------------------------------------------------

    @Test
    fun aRecordTheDiskRefusesToDrop_keepsTheLaunchesAfterItOffTheDisk() {
        val prefs = newPreferences()
        assertTrue(prefs.isSecureStorageAvailable)
        prefs.zoteroApiKey = API_KEY
        prefs.oneDriveRefreshToken = REFRESH_TOKEN
        val container = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("precondition: the new container is on disk", container.exists())
        assertTrue(
            "precondition: the record is on disk",
            generalPrefs().edit().putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true).commit()
        )

        // The destruction succeeds and the write that drops its record does not. A launch that
        // opened a container now would have the next one destroy everything saved into it.
        val sharedPrefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        assertTrue(
            "precondition: the disk takes a write to begin with",
            generalPrefs().edit().putBoolean("probe", true).commit()
        )
        assertTrue(sharedPrefsDir.setWritable(false, false))
        val launch = try {
            assertFalse(
                "precondition: the disk now refuses writes",
                generalPrefs().edit().putBoolean("probe", false).commit()
            )
            newPreferences()
        } finally {
            sharedPrefsDir.setWritable(true, true)
        }

        assertFalse(
            "nothing may be saved while the disk still asks for a destruction",
            launch.isSecureStorageAvailable
        )
        assertNull("the session that was in the container is not read back", launch.oneDriveRefreshToken)
        assertNull("nor is anything else that was in it", launch.zoteroApiKey)
        assertFalse(
            "the master key is gone, so nothing of the old container can be read",
            newSecretKeyAliasExists()
        )
        assertFalse("the container file is gone too", container.exists())
        assertTrue(
            "the reason is on the error surface: ${launch.secureStorageError}",
            launch.secureStorageError.orEmpty()
                .contains(context.getString(R.string.settings_secret_pending_wipe_record_stuck))
        )
        assertTrue(
            "the file on disk still carries the record",
            generalPrefsFile().readText().contains(
                """name="${PendingContainerWipe.NEW_CONTAINER_WIPE_KEY}" value="true""""
            )
        )

        // What a new process reads is the record in the file, not the value this process keeps in
        // memory (the refused write changed only that one).
        assertTrue(
            generalPrefs().edit().putBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true).commit()
        )
        val next = newPreferences()

        assertTrue("with the record dropped, the store starts over on the disk", next.isSecureStorageAvailable)
        assertNull(next.oneDriveRefreshToken)
        assertNull(next.zoteroApiKey)
        assertFalse(
            "the record goes once the disk takes the write",
            generalPrefs().getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
        )
        next.oneDriveRefreshToken = "signed-in-later"
        assertEquals(
            "a later launch does not destroy the container again",
            "signed-in-later",
            newPreferences().oneDriveRefreshToken
        )
    }

    // ---------------------------------------------------------------------------------------
    // 11. New Keystore-backed container: round trip, reopen, no plaintext, fresh nonces
    // ---------------------------------------------------------------------------------------

    @Test
    fun newSecretStoreRoundTripsReopensAndUsesFreshNonces() {
        val store = newSecretStore()
        assertTrue("the new store must be hardware-backed persistent", store.isHardwareBackedPersistent)
        assertNull(store.runtimeFailureError)

        val apiKey = "keystore-v2-api-key-中文🔑"
        val refreshToken = "keystore-v2-refresh-token-秘密"
        store.putString("zotero_api_key", apiKey)
        store.putLong("onedrive_token_expires_at", -1_700_000_000_123L)
        store.putString("onedrive_refresh_token", refreshToken)

        assertEquals(apiKey, store.getString("zotero_api_key"))
        assertEquals(-1_700_000_000_123L, store.getLong("onedrive_token_expires_at", 0L))
        assertNull("a long entry must read as a null string", store.getString("onedrive_token_expires_at"))
        assertEquals(
            "a text entry must fall back to the long default",
            99L,
            store.getLong("zotero_api_key", 99L)
        )

        val container = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("the new container must exist in noBackupFilesDir", container.exists())
        assertEquals(context.noBackupFilesDir.canonicalPath, container.parentFile?.canonicalPath)
        assertFalse(container.name == "zotero_od_secure_secrets.xml")

        val nonces = mutableListOf<String>()
        fun recordNonce(bytes: ByteArray) {
            assertTrue("container must contain the full header", bytes.size >= 17)
            val nonce = bytes.copyOfRange(5, 17)
            assertEquals("header nonce must be 12 bytes", 12, nonce.size)
            nonces += nonce.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
        }
        val written = container.readBytes()
        recordNonce(written)
        for (plaintext in listOf("zotero_api_key", apiKey, refreshToken)) {
            assertFalse("raw container leaked $plaintext", containsUtf8(written, plaintext))
        }

        val reopened = newSecretStore()
        assertEquals(apiKey, reopened.getString("zotero_api_key"))
        assertEquals(-1_700_000_000_123L, reopened.getLong("onedrive_token_expires_at", 0L))
        assertEquals(refreshToken, reopened.getString("onedrive_refresh_token"))

        reopened.putString("zotero_api_key", apiKey)
        recordNonce(container.readBytes())

        assertEquals(
            "credential removal must persist on the new store",
            CredentialRemoval.PERSISTED,
            reopened.removeCredentials("onedrive_refresh_token")
        )
        assertNull(reopened.getString("onedrive_refresh_token"))
        assertEquals(apiKey, reopened.getString("zotero_api_key"))
        recordNonce(container.readBytes())

        reopened.clearAll()
        assertNull(reopened.getString("zotero_api_key"))
        assertEquals(0L, reopened.getLong("onedrive_token_expires_at", 0L))
        recordNonce(container.readBytes())

        assertEquals("every write must use a fresh 12-byte nonce", nonces.size, nonces.toSet().size)

        val afterClear = newSecretStore()
        assertNull(afterClear.getString("zotero_api_key"))
        assertNull(afterClear.getString("onedrive_refresh_token"))
        assertEquals(0L, afterClear.getLong("onedrive_token_expires_at", 0L))
    }

    // ---------------------------------------------------------------------------------------
    // 12. Corrupted new container is confirmed corruption
    // ---------------------------------------------------------------------------------------

    @Test
    fun tamperedNewSecretContainerIsConfirmedCorrupt() {
        val store = newSecretStore()
        val secretKey = "zotero_api_key"
        val secretValue = "tamper-detection-secret-value"
        store.putString(secretKey, secretValue)
        val container = newSecretContainerFile(context.noBackupFilesDir)
        val original = container.readBytes()
        assertTrue(original.isNotEmpty())

        container.writeBytes(original.copyOf(10))
        val truncatedRead = expectInstrumentedFailure { store.getString(secretKey) }
        assertEquals(
            SecretFailureKind.CONFIRMED_CORRUPT,
            SecretFailureClassifier.classify(truncatedRead)
        )
        assertFalse("truncated failure must not leak value", truncatedRead.toString().contains(secretValue))
        assertFalse("truncated failure must not leak key", truncatedRead.toString().contains(secretKey))
        val truncatedOpen = expectInstrumentedFailure { newSecretStore() }
        assertEquals(
            SecretFailureKind.CONFIRMED_CORRUPT,
            SecretFailureClassifier.classify(truncatedOpen)
        )

        val badTag = original.copyOf()
        badTag[badTag.size - 1] = (badTag[badTag.size - 1].toInt() xor 1).toByte()
        container.writeBytes(badTag)
        val tagRead = expectInstrumentedFailure { store.getString(secretKey) }
        assertTrue(
            "a tampered tag must surface AEADBadTagException: $tagRead",
            tagRead is javax.crypto.AEADBadTagException
        )
        assertEquals(
            SecretFailureKind.CONFIRMED_CORRUPT,
            SecretFailureClassifier.classify(tagRead)
        )
        assertFalse("tampered failure must not leak value", tagRead.toString().contains(secretValue))
        assertFalse("tampered failure must not leak key", tagRead.toString().contains(secretKey))
        val tagOpen = expectInstrumentedFailure { newSecretStore() }
        assertEquals(
            SecretFailureKind.CONFIRMED_CORRUPT,
            SecretFailureClassifier.classify(tagOpen)
        )
    }

    // ---------------------------------------------------------------------------------------
    // 13. Production destruction removes only the new container and new key aliases
    // ---------------------------------------------------------------------------------------

    @Test
    fun destroyProductionSecretContainerRemovesOnlyNewArtifacts() {
        writeLegacyContainer(
            strings = mapOf("zotero_api_key" to API_KEY),
            longs = emptyMap()
        )
        assertTrue("precondition: legacy container exists", encryptedContainerExists())
        assertTrue("precondition: legacy master key exists", masterKeyAliasExists())

        val store = newSecretStore()
        store.putString("new_container_probe", ACCESS_TOKEN)
        val newContainer = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("precondition: new container exists", newContainer.exists())
        assertTrue("precondition: new master key exists", newSecretKeyAliasExists())

        // Rotate once so the live master key moves to the odd-generation rotation alias and the
        // primary alias is removed: destruction must clear both generation aliases.
        assertEquals(
            "credential removal must rotate the master key",
            CredentialRemoval.PERSISTED,
            store.removeCredentials("new_container_probe")
        )
        assertTrue("precondition: the container survives the rotation", newContainer.exists())
        assertFalse(
            "precondition: the primary alias is gone after rotation",
            newSecretKeyAliasExists(listOf(NEW_SECRET_KEY_ALIAS))
        )
        assertTrue(
            "precondition: the rotation alias now holds the live master key",
            newSecretKeyAliasExists(listOf(NEW_SECRET_KEY_ROTATION_ALIAS))
        )

        val destruction = destroyProductionSecretContainer(context)

        assertTrue("the new container file must be gone", destruction.filesGone)
        assertTrue("the new master key must be deleted", destruction.keyDeleted)
        assertFalse("the new container must not exist on disk", newContainer.exists())
        assertFalse(
            "no new temp file may remain",
            File(context.noBackupFilesDir, newContainer.name + ".tmp").exists()
        )
        assertFalse("the new master key alias must be gone", newSecretKeyAliasExists())
        assertTrue("the legacy container must survive", encryptedContainerExists())
        assertTrue("the legacy master key must survive", masterKeyAliasExists())

        val legacyReader = AndroidLegacySecretContainerReader(context)
        assertTrue("the legacy reader must still see the legacy container", legacyReader.exists())
        val legacyEntry = legacyReader.readKnownEntries()["zotero_api_key"]
        assertEquals(
            "the legacy credential must still be readable",
            API_KEY,
            (legacyEntry as SecretEntry.Text).value
        )
        assertEquals(
            "the legacy credential must still be readable through the raw legacy container",
            API_KEY,
            rawLegacyPrefs().getString("zotero_api_key", null)
        )
    }

    // ---------------------------------------------------------------------------------------
    // 14. A non-AES key planted at the new alias is confirmed corruption
    // ---------------------------------------------------------------------------------------

    @Test
    fun rsaKeyAtNewAliasIsConfirmedCorrupt() {
        installIncompatibleNewMasterKey()
        val failure = expectInstrumentedFailure { newSecretStore() }
        assertEquals(
            "a non-AES key at the new alias must be confirmed corruption",
            SecretFailureKind.CONFIRMED_CORRUPT,
            SecretFailureClassifier.classify(failure)
        )
        assertTrue(
            "the new alias must still hold the planted non-AES key",
            newSecretKeyAliasExists()
        )
        val text = failure.toString()
        assertFalse("the failure must not mention a credential key", text.contains("zotero_api_key"))
        assertFalse("the failure must not mention a credential value", text.contains(ACCESS_TOKEN))
    }

    // ---------------------------------------------------------------------------------------
    // 15. Legacy container migration: lossless copy, cleanup, no plaintext, idempotent
    // ---------------------------------------------------------------------------------------

    @Test
    fun legacyMigrationCopiesKnownKeysVerifiesAndRemovesLegacyArtifacts() {
        writeLegacyContainer()
        assertTrue("precondition: legacy XML exists", secretContainerFile().exists())
        assertTrue("precondition: legacy master key exists", masterKeyAliasExists())
        // A corrupt unknown entry would break getAll()/probe: the reader must only touch the ten
        // known keys of ALL_SECRET_KEYS.
        assertTrue(
            context.getSharedPreferences(AppPreferences.SECRET_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("__legacy_unknown_corrupt_entry__", "not-a-valid-aead-payload")
                .commit()
        )
        secretContainerBackupFile().writeBytes(secretContainerFile().readBytes())

        val general = TestGeneralStore(generalPrefs())
        val result = newLegacyMigration(generalStore = general).migrate()

        assertEquals(LegacyMigrationStatus.MIGRATED, result.status)
        assertEquals("all ten known keys are migrated", 10, result.migratedEntryCount)
        assertTrue(result.verifiedMarkerSet)
        assertFalse(result.legacyCleanupPending)

        val stored = newLegacyTarget().readAllEntries()
        assertEquals(expectedLegacyEntries(), stored)
        assertNull("unknown legacy keys must not be migrated", stored["__legacy_unknown_corrupt_entry__"])

        assertFalse("legacy XML and .bak must be gone", encryptedContainerExists())
        assertFalse("legacy master key alias must be gone", masterKeyAliasExists())
        assertFalse(generalPrefs().getBoolean(PendingContainerWipe.KEY, false))
        assertFalse(generalPrefs().getBoolean(PendingContainerWipe.LEGACY_CLEANUP_KEY, false))
        assertFalse(generalPrefs().getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false))
        assertTrue(generalPrefs().getBoolean(VERIFIED_MARKER_KEY, false))

        val container = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("new container must exist in noBackupFilesDir", container.exists())
        assertFalse("no temp file may remain", File(context.noBackupFilesDir, container.name + ".tmp").exists())
        val containerBytes = container.readBytes()
        legacyStringsFixture().keys.forEach { key ->
            assertFalse("new container leaked key name $key", containsUtf8(containerBytes, key))
        }
        legacyStringsFixture().values.filter { it.isNotEmpty() }.forEach { value ->
            assertFalse("new container leaked value $value", containsUtf8(containerBytes, value))
        }
        listOf(Long.MAX_VALUE.toString(), Long.MIN_VALUE.toString()).forEach { value ->
            assertFalse("new container leaked long value $value", containsUtf8(containerBytes, value))
        }
        val generalBytes = generalPrefsFile().readBytes()
        legacyStringsFixture().values.filter { it.isNotEmpty() }.forEach { value ->
            assertFalse("general prefs leaked $value", containsUtf8(generalBytes, value))
        }

        val reopened = openProductionSecretStore(context, ResourceAppStrings(context.resources))
        legacyStringsFixture().forEach { (key, value) ->
            assertEquals("string $key must survive migration", value, reopened.getString(key))
        }
        legacyLongsFixture().forEach { (key, value) ->
            assertEquals("long $key must survive migration", value, reopened.getLong(key, 0L))
        }
        assertNull(reopened.getString("__legacy_unknown_corrupt_entry__"))

        val beforeRerun = container.readBytes()
        val again = newLegacyMigration(generalStore = general).migrate()
        assertEquals(LegacyMigrationStatus.NO_LEGACY, again.status)
        assertArrayEquals("an idempotent rerun must not rewrite the new container", beforeRerun, container.readBytes())
    }

    // ---------------------------------------------------------------------------------------
    // 16. Legacy reader is read-only and rejects missing, blank or broken keysets
    // ---------------------------------------------------------------------------------------

    @Test
    fun legacyReaderIsReadOnlyAndRejectsMissingOrBrokenKeysets() {
        val freshReader = AndroidLegacySecretContainerReader(context)
        assertFalse("no legacy XML means nothing to migrate", freshReader.exists())
        assertTrue(freshReader.readKnownEntries().isEmpty())
        assertFalse(secretContainerFile().exists())
        assertFalse(secretContainerBackupFile().exists())
        assertFalse(masterKeyAliasExists())

        writeLegacyContainer()
        val legacyRaw = rawLegacyPrefs()
        val xmlBefore = secretContainerFile().readBytes()
        val reader = AndroidLegacySecretContainerReader(context)

        val entries = reader.readKnownEntries()

        assertEquals(expectedLegacyEntries(), entries)
        assertArrayEquals("reading the legacy container must not change its XML", xmlBefore, secretContainerFile().readBytes())
        assertTrue("reading the legacy container must not change or delete its alias", masterKeyAliasExists())
        assertEquals(
            "the legacy container stays readable after the read",
            legacyStringsFixture().getValue("zotero_api_key"),
            legacyRaw.getString("zotero_api_key", null)
        )

        if (secretContainerBackupFile().exists()) secretContainerBackupFile().delete()
        val validish = strongEncryptedKeysetHex()
        val brokenFixtures = listOf(
            "missing keyset" to legacyKeysetXml(validish, null),
            "blank keyset" to legacyKeysetXml(validish, "   "),
            "corrupt keyset" to legacyKeysetXml("@@@not-a-keyset@@@", validish),
            "weak hex keyset" to legacyKeysetXml("1201781a00", validish),
            "wrong keyset type" to
                "<map><string name=\"__androidx_security_crypto_encrypted_prefs_key_keyset__\">$validish</string>" +
                "<int name=\"__androidx_security_crypto_encrypted_prefs_value_keyset__\" value=\"1\" /></map>"
        )
        for ((label, xml) in brokenFixtures) {
            secretContainerFile().writeText(xml)
            val brokenBytes = secretContainerFile().readBytes()
            val brokenReader = AndroidLegacySecretContainerReader(context)

            assertTrue(brokenReader.exists())
            val error = expectInstrumentedFailure { brokenReader.readKnownEntries() }

            assertEquals(
                "$label must be confirmed corruption",
                SecretFailureKind.CONFIRMED_CORRUPT,
                SecretFailureClassifier.classify(error)
            )
            assertArrayEquals("$label must leave the old XML bytes untouched", brokenBytes, secretContainerFile().readBytes())
            assertTrue("$label must leave the old alias untouched", masterKeyAliasExists())
            assertFalse("$label must not create a backup file", secretContainerBackupFile().exists())
            assertFalse("$label failure leaked a key name", error.toString().contains("zotero_api_key"))
            assertFalse("$label failure leaked a value", error.toString().contains(legacyStringsFixture().getValue("zotero_api_key")))
        }

        // Migration must not create or write the new container for a broken precheck; a stand-in
        // deleter that does not delete proves the old bytes stay untouched even after LEGACY_CORRUPT.
        secretContainerFile().writeText(legacyKeysetXml(validish, null))
        val brokenBytes = secretContainerFile().readBytes()
        val general = TestGeneralStore(generalPrefs())
        val result = newLegacyMigration(
            generalStore = general,
            delaysMs = emptyList(),
            destroyer = { ContainerDestruction(filesGone = false, keyDeleted = false) }
        ).migrate()

        assertEquals(LegacyMigrationStatus.LEGACY_CORRUPT, result.status)
        assertArrayEquals("LEGACY_CORRUPT must leave old XML bytes untouched", brokenBytes, secretContainerFile().readBytes())
        assertFalse("broken legacy must not create the new container", newSecretContainerFile(context.noBackupFilesDir).exists())
        assertFalse("broken legacy must not create the new master key", newSecretKeyAliasExists())
        assertTrue("broken legacy must not delete the old alias through precheck", masterKeyAliasExists())
        assertFalse(result.toString().contains("zotero_api_key"))
    }

    @Test
    fun legacyXmlPrecheckAcceptsValidAndroidWrittenLegacyContainerOnDevice() {
        writeLegacyContainer()
        val xmlBefore = secretContainerFile().readBytes()
        val reader = AndroidLegacySecretContainerReader(context)

        assertTrue("precondition: legacy container exists", reader.exists())
        assertTrue("precondition: legacy container artifacts remain", reader.artifactsPresent())
        assertTrue("precondition: legacy container is readable", reader.readableArtifactsPresent())

        val entries = reader.readKnownEntries()

        assertEquals(expectedLegacyEntries(), entries)
        assertArrayEquals("valid legacy XML bytes must not change", xmlBefore, secretContainerFile().readBytes())
        assertTrue("the legacy master key must remain", masterKeyAliasExists())
        assertFalse(
            "reading must not create the new container",
            newSecretContainerFile(context.noBackupFilesDir).exists()
        )
        assertFalse("reading must not create the new master key", newSecretKeyAliasExists())

        // Production detection helpers must agree with the reader over the real legacy artifacts.
        assertTrue("production detection must see legacy files", hasLegacyContainerFiles(context))
        assertTrue("production detection must see legacy artifacts", legacySecretArtifactsPresent(context))
        assertTrue(
            "production detection must see a readable legacy container",
            legacySecretReadableContainerPresent(context)
        )

        // Alias only, main XML and .bak removed: an artifact, but not readable.
        secretContainerFile().delete()
        secretContainerBackupFile().delete()
        assertFalse(hasLegacyContainerFiles(context))
        assertFalse(reader.exists())
        assertTrue("the old alias alone is a legacy artifact", legacySecretArtifactsPresent(context))
        assertTrue("the old alias alone is a legacy artifact", reader.artifactsPresent())
        assertFalse("no XML is readable", reader.readableArtifactsPresent())
        assertFalse("no XML is readable", legacySecretReadableContainerPresent(context))

        // XML present but the legacy alias missing: an artifact, not readable.
        deleteMasterKeyAlias()
        secretContainerFile().writeBytes(xmlBefore)
        assertTrue(hasLegacyContainerFiles(context))
        assertTrue(reader.exists())
        assertTrue(legacySecretArtifactsPresent(context))
        assertFalse(
            "XML without the old alias must not be reported readable",
            legacySecretReadableContainerPresent(context)
        )
        assertTrue(reader.artifactsPresent())
        assertFalse(reader.readableArtifactsPresent())

        // .bak only, main XML and alias missing: recoverable source, not readable without alias.
        secretContainerBackupFile().writeBytes(xmlBefore)
        secretContainerFile().delete()
        assertTrue("the .bak sibling is a legacy source", hasLegacyContainerFiles(context))
        assertTrue("the .bak is a recoverable legacy source", reader.exists())
        assertTrue(legacySecretArtifactsPresent(context))
        assertFalse(legacySecretReadableContainerPresent(context))
        assertTrue(reader.artifactsPresent())
        assertFalse(reader.readableArtifactsPresent())

        // Neither files nor alias: no legacy artifact remains.
        secretContainerBackupFile().delete()
        assertFalse(hasLegacyContainerFiles(context))
        assertFalse(legacySecretArtifactsPresent(context))
        assertFalse(legacySecretReadableContainerPresent(context))
        assertFalse(reader.exists())
        assertFalse(reader.artifactsPresent())
        assertFalse(reader.readableArtifactsPresent())
    }

    // ---------------------------------------------------------------------------------------
    // 17. Transient legacy read failures retry and then keep legacy credentials intact
    // ---------------------------------------------------------------------------------------

    @Test
    fun legacyMigrationTransientFailureKeepsLegacyCredentials() {
        writeLegacyContainer()
        val retryingGeneral = TestGeneralStore(generalPrefs())
        val transient = ProviderException("transient legacy read failure")
        val wrapped = WrappedLegacyReader(
            delegate = AndroidLegacySecretContainerReader(context),
            error = transient,
            failuresLeft = 2
        )
        val sleeps = mutableListOf<Long>()

        val migrated = newLegacyMigration(
            generalStore = retryingGeneral,
            reader = wrapped,
            delaysMs = listOf(1L, 2L),
            sleep = { sleeps += it }
        ).migrate()

        assertEquals(LegacyMigrationStatus.MIGRATED, migrated.status)
        assertEquals("one initial read plus two retries", 3, wrapped.readCalls)
        assertEquals(listOf(1L, 2L), sleeps)
        assertEquals(expectedLegacyEntries(), newLegacyTarget().readAllEntries())
        assertFalse(encryptedContainerExists())
        assertFalse(masterKeyAliasExists())

        deleteNewSecretArtifacts()
        deletePreferencesFiles()
        deleteMasterKeyAlias()
        writeLegacyContainer()
        val failingGeneral = TestGeneralStore(generalPrefs())
        val persistentSleeps = mutableListOf<Long>()
        val failing = WrappedLegacyReader(
            delegate = AndroidLegacySecretContainerReader(context),
            error = transient,
            failuresLeft = 1_000_000
        )

        val failed = newLegacyMigration(
            generalStore = failingGeneral,
            reader = failing,
            delaysMs = listOf(1L, 2L),
            sleep = { persistentSleeps += it }
        ).migrate()

        assertEquals(LegacyMigrationStatus.TRANSIENT_FAILURE, failed.status)
        assertEquals("one initial read plus one per delay", 3, failing.readCalls)
        assertEquals(listOf(1L, 2L), persistentSleeps)
        assertTrue("legacy XML must stay for the retry", encryptedContainerExists())
        assertTrue("legacy alias must stay for the retry", masterKeyAliasExists())
        assertFalse("the new container must not be created on failure", newSecretContainerFile(context.noBackupFilesDir).exists())
        assertFalse("the new master key must not be created on failure", newSecretKeyAliasExists())
        assertEquals(
            "the legacy value remains readable",
            legacyStringsFixture().getValue("zotero_api_key"),
            rawLegacyPrefs().getString("zotero_api_key", null)
        )
        assertFalse(failingGeneral.getBoolean(VERIFIED_MARKER_KEY, false))
        assertFalse(failed.toString().contains("zotero_api_key"))
        assertFalse(failed.toString().contains(legacyStringsFixture().getValue("zotero_api_key")))

        failing.failuresLeft = 0
        val recovered = newLegacyMigration(generalStore = failingGeneral, reader = failing).migrate()

        assertEquals(LegacyMigrationStatus.MIGRATED, recovered.status)
        assertEquals(expectedLegacyEntries(), newLegacyTarget().readAllEntries())
        assertFalse(encryptedContainerExists())
        assertFalse(masterKeyAliasExists())
    }

    // ---------------------------------------------------------------------------------------
    // 18. Corrupted legacy container takes the confirmed-corrupt cleanup path
    // ---------------------------------------------------------------------------------------

    @Test
    fun corruptLegacyContainerTakesConfirmedCorruptPath() {
        writeLegacyContainer(
            strings = mapOf(
                "zotero_api_key" to API_KEY,
                "onedrive_refresh_token" to REFRESH_TOKEN
            ),
            longs = emptyMap()
        )
        val rawPrefs = context.getSharedPreferences(AppPreferences.SECRET_PREFS_NAME, Context.MODE_PRIVATE)
        val encryptedEntries = rawPrefs.all.keys.filterNot { it.startsWith("__androidx_security_crypto_") }
        assertTrue("precondition: encrypted entries exist", encryptedEntries.isNotEmpty())
        encryptedEntries.forEach { corruptStoredCiphertext(rawPrefs, it) }

        val sleeps = mutableListOf<Long>()
        val general = TestGeneralStore(generalPrefs())
        val result = newLegacyMigration(
            generalStore = general,
            delaysMs = listOf(1L, 2L),
            sleep = { sleeps += it }
        ).migrate()

        assertEquals(LegacyMigrationStatus.LEGACY_CORRUPT, result.status)
        assertTrue("confirmed corruption must not retry with waits", sleeps.isEmpty())
        assertFalse("legacy XML must be destroyed after confirmed corruption", encryptedContainerExists())
        assertFalse("legacy alias must be destroyed after confirmed corruption", masterKeyAliasExists())
        assertFalse(newSecretContainerFile(context.noBackupFilesDir).exists())
        assertFalse(newSecretKeyAliasExists())
        assertFalse(generalPrefs().getBoolean(PendingContainerWipe.LEGACY_CLEANUP_KEY, false))
        assertFalse(generalPrefs().getBoolean(PendingContainerWipe.KEY, false))

        val store = openProductionSecretStore(context, ResourceAppStrings(context.resources))
        assertNull(store.getString("zotero_api_key"))
        assertNull(store.getString("onedrive_refresh_token"))
        assertFalse(result.toString().contains("zotero_api_key"))
        assertFalse(result.toString().contains(API_KEY))
        assertFalse(result.toString().contains(REFRESH_TOKEN))
    }

    // ---------------------------------------------------------------------------------------
    // 19. Migration is idempotent and never resurrects cleared credentials
    // ---------------------------------------------------------------------------------------

    @Test
    fun migrationIsIdempotentAndDoesNotResurrectClearedNewStore() {
        writeLegacyContainer(
            strings = mapOf("zotero_api_key" to "legacy-idempotent-secret"),
            longs = emptyMap()
        )
        val general = TestGeneralStore(generalPrefs())
        var standInDeletes = 0
        val first = newLegacyMigration(
            generalStore = general,
            destroyer = {
                standInDeletes++
                ContainerDestruction(filesGone = true, keyDeleted = true)
            }
        ).migrate()

        assertEquals(LegacyMigrationStatus.MIGRATED, first.status)
        assertEquals(1, standInDeletes)
        assertEquals(
            "legacy-idempotent-secret",
            openProductionSecretStore(context, ResourceAppStrings(context.resources)).getString("zotero_api_key")
        )
        assertTrue("the stand-in deleter left old artifacts for the next run", encryptedContainerExists())
        assertTrue(masterKeyAliasExists())
        assertTrue(generalPrefs().getBoolean(VERIFIED_MARKER_KEY, false))
        assertFalse(generalPrefs().getBoolean(PendingContainerWipe.LEGACY_CLEANUP_KEY, false))

        val clearStore = openProductionSecretStore(context, ResourceAppStrings(context.resources))
        clearStore.clearAll()
        val container = newSecretContainerFile(context.noBackupFilesDir)
        val clearedBytes = container.readBytes()
        assertTrue(clearedBytes.isNotEmpty())

        val second = newLegacyMigration(generalStore = general).migrate()

        assertEquals(LegacyMigrationStatus.ALREADY_MIGRATED, second.status)
        assertEquals(0, second.migratedEntryCount)
        assertArrayEquals("a committed empty new container must not be rewritten", clearedBytes, container.readBytes())
        assertFalse("legacy cleanup finishes on the re-run", encryptedContainerExists())
        assertFalse(masterKeyAliasExists())
        val afterClear = openProductionSecretStore(context, ResourceAppStrings(context.resources))
        assertNull("cleared credentials must not be resurrected from legacy", afterClear.getString("zotero_api_key"))
        assertTrue(generalPrefs().getBoolean(VERIFIED_MARKER_KEY, false))

        // Unverified marker: the target has a stale value and the legacy container is intact. The
        // migration must overwrite + verify + commit the marker before deleting the old container.
        writeLegacyContainer(
            strings = mapOf("zotero_api_key" to "legacy-rewrite-secret"),
            longs = emptyMap()
        )
        assertTrue(generalPrefs().edit().putBoolean(VERIFIED_MARKER_KEY, false).commit())
        val staleStore = openProductionSecretStore(context, ResourceAppStrings(context.resources))
        staleStore.putString("zotero_api_key", "stale-v2-value")
        assertTrue(container.exists())

        val rewritten = newLegacyMigration(generalStore = general).migrate()

        assertEquals(LegacyMigrationStatus.MIGRATED, rewritten.status)
        assertEquals(
            "the unverified stale target is overwritten from the legacy container",
            "legacy-rewrite-secret",
            openProductionSecretStore(context, ResourceAppStrings(context.resources)).getString("zotero_api_key")
        )
        assertTrue(generalPrefs().getBoolean(VERIFIED_MARKER_KEY, false))
        assertFalse(encryptedContainerExists())
        assertFalse(masterKeyAliasExists())
        val rewrittenBytes = container.readBytes()
        assertFalse(containsUtf8(rewrittenBytes, "legacy-rewrite-secret"))
        assertFalse(containsUtf8(rewrittenBytes, "stale-v2-value"))
        assertFalse(containsUtf8(rewrittenBytes, "zotero_api_key"))
    }

    // ---------------------------------------------------------------------------------------
    // 20. An old pending-wipe record destroys legacy instead of migrating it
    // ---------------------------------------------------------------------------------------

    @Test
    fun oldLegacyWipeRecordIsHandledAsLegacyDestroyNotMigration() {
        writeLegacyContainer(
            strings = mapOf("zotero_api_key" to "legacy-old-wipe-secret"),
            longs = emptyMap()
        )
        assertTrue(secretContainerFile().exists())
        secretContainerBackupFile().writeBytes(secretContainerFile().readBytes())
        assertTrue(generalPrefs().edit().putBoolean(PendingContainerWipe.KEY, true).commit())
        val general = TestGeneralStore(generalPrefs())
        assertFalse(generalPrefs().getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false))
        assertFalse(newSecretContainerFile(context.noBackupFilesDir).exists())
        assertFalse(newSecretKeyAliasExists())

        val result = newLegacyMigration(generalStore = general).migrate()

        assertEquals(LegacyMigrationStatus.NO_LEGACY, result.status)
        assertFalse("the old wipe record is cleared on success", generalPrefs().getBoolean(PendingContainerWipe.KEY, false))
        assertFalse(generalPrefs().getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false))
        assertFalse(generalPrefs().getBoolean(PendingContainerWipe.LEGACY_CLEANUP_KEY, false))
        assertFalse("legacy XML and .bak are destroyed", encryptedContainerExists())
        assertFalse("the legacy alias is destroyed", masterKeyAliasExists())
        assertFalse("an old pending wipe must not create the new container", newSecretContainerFile(context.noBackupFilesDir).exists())
        assertFalse("an old pending wipe must not create the new alias", newSecretKeyAliasExists())
        assertFalse("production detection must see no legacy files", hasLegacyContainerFiles(context))
        assertFalse("production detection must see no legacy artifacts", legacySecretArtifactsPresent(context))
        assertFalse(
            "production detection must see no readable legacy container",
            legacySecretReadableContainerPresent(context)
        )

        val fresh = openProductionSecretStore(context, ResourceAppStrings(context.resources))
        assertNull("old credentials must not be migrated after an old pending wipe", fresh.getString("zotero_api_key"))
        fresh.putString("zotero_api_key", "fresh-new-value")
        val containerBytes = newSecretContainerFile(context.noBackupFilesDir).readBytes()
        assertFalse(containsUtf8(containerBytes, "fresh-new-value"))
        assertFalse(containsUtf8(containerBytes, "legacy-old-wipe-secret"))
        assertFalse(containsUtf8(containerBytes, "zotero_api_key"))
        val reopened = openProductionSecretStore(context, ResourceAppStrings(context.resources))
        assertEquals("fresh-new-value", reopened.getString("zotero_api_key"))
        assertFalse("the old wiped value must not come back", "legacy-old-wipe-secret" == reopened.getString("zotero_api_key"))
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private class TestGeneralStore(private val prefs: SharedPreferences) : GeneralPrefsStore {
        override fun getString(key: String): String? = prefs.getString(key, null)

        override fun putString(key: String, value: String?) {
            val editor = prefs.edit()
            if (value == null) editor.remove(key) else editor.putString(key, value)
            editor.apply()
        }

        override fun getLong(key: String, defaultValue: Long): Long = prefs.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) {
            prefs.edit().putLong(key, value).apply()
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = prefs.getBoolean(key, defaultValue)

        override fun putBoolean(key: String, value: Boolean) {
            prefs.edit().putBoolean(key, value).apply()
        }

        override fun putBooleanDurable(key: String, value: Boolean): Boolean =
            prefs.edit().putBoolean(key, value).commit()

        override fun removeKeys(vararg keys: String) {
            val editor = prefs.edit()
            keys.forEach { editor.remove(it) }
            editor.apply()
        }
    }

    private class WrappedLegacyReader(
        private val delegate: LegacySecretContainerReader,
        private val error: Throwable,
        var failuresLeft: Int
    ) : LegacySecretContainerReader {
        var readCalls: Int = 0

        override fun exists(): Boolean = delegate.exists()

        override fun readKnownEntries(): Map<String, SecretEntry> {
            readCalls++
            if (readCalls <= failuresLeft) throw error
            return delegate.readKnownEntries()
        }
    }

    private fun legacyStringsFixture(): Map<String, String> = linkedMapOf(
        "zotero_api_key" to "legacy-api-key-中文🔑",
        "onedrive_access_token" to "legacy-access-token-秘密",
        "onedrive_refresh_token" to "legacy-refresh-token-值",
        "onedrive_pkce_verifier" to "",
        "onedrive_oauth_state" to "legacy-oauth-state-value",
        "onedrive_account_email" to "legacy@example.com",
        "onedrive_account_display_name" to "Legacy 显示名"
    )

    private fun legacyLongsFixture(): Map<String, Long> = linkedMapOf(
        "onedrive_token_expires_at" to Long.MIN_VALUE,
        "onedrive_sign_in_attempt_at" to 0L,
        "onedrive_oauth_state_created_at" to Long.MAX_VALUE
    )

    private fun expectedLegacyEntries(): Map<String, SecretEntry> {
        val entries = LinkedHashMap<String, SecretEntry>()
        legacyStringsFixture().forEach { (key, value) -> entries[key] = SecretEntry.Text(value) }
        legacyLongsFixture().forEach { (key, value) -> entries[key] = SecretEntry.Number(value) }
        return entries
    }

    private fun rawLegacyPrefs(): SharedPreferences {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context,
            AppPreferences.SECRET_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    private fun writeLegacyContainer(
        strings: Map<String, String> = legacyStringsFixture(),
        longs: Map<String, Long> = legacyLongsFixture()
    ) {
        val editor = rawLegacyPrefs().edit()
        strings.forEach { (key, value) -> editor.putString(key, value) }
        longs.forEach { (key, value) -> editor.putLong(key, value) }
        assertTrue("precondition: the legacy container write must commit", editor.commit())
        flushEncryptedContainer()
    }

    private fun strongEncryptedKeysetHex(): String =
        "12300102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f202122232425262728292a2b2c2d2e2f301a4208959aef3a123b0a30747970652e676f6f676c65617069732e636f6d2f676f6f676c652e63727970746f2e74696e6b2e41657347636d4b6579100118959aef3a2001"

    private fun legacyKeysetXml(keyKeyset: String?, valueKeyset: String?): String {
        val builder = StringBuilder("<map>")
        if (keyKeyset != null) {
            builder.append("<string name=\"__androidx_security_crypto_encrypted_prefs_key_keyset__\">")
                .append(keyKeyset)
                .append("</string>")
        }
        if (valueKeyset != null) {
            builder.append("<string name=\"__androidx_security_crypto_encrypted_prefs_value_keyset__\">")
                .append(valueKeyset)
                .append("</string>")
        }
        builder.append("</map>")
        return builder.toString()
    }

    private fun newLegacyTarget(): KeystoreSecretMigrationTarget = KeystoreSecretMigrationTarget(
        AtomicFileContainerStorage(newSecretContainerFile(context.noBackupFilesDir)),
        AndroidKeystoreSecretKeyProvider(context, NEW_SECRET_KEY_ALIAS),
        rollbackGuard = SharedPrefsSecretRollbackGuard(context)
    )

    private fun newLegacyMigration(
        generalStore: GeneralPrefsStore,
        reader: LegacySecretContainerReader = AndroidLegacySecretContainerReader(context),
        target: SecretMigrationTarget = newLegacyTarget(),
        destroyer: () -> ContainerDestruction = { destroyLegacySecretContainer(context) },
        delaysMs: List<Long> = emptyList(),
        sleep: (Long) -> Unit = {},
        onRetry: (Throwable) -> Unit = {}
    ): LegacySecretMigration = LegacySecretMigration(
        reader,
        target,
        destroyer,
        PendingContainerWipe(generalStore, delaysMs, sleep, {}, PendingContainerWipe.KEY),
        PendingContainerWipe(generalStore, delaysMs, sleep, {}, PendingContainerWipe.LEGACY_CLEANUP_KEY),
        { generalStore.getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false) },
        generalStore,
        delaysMs,
        sleep,
        onRetry
    )

    private fun generalPrefs(): SharedPreferences =
        context.getSharedPreferences(AppPreferences.GENERAL_PREFS_NAME, Context.MODE_PRIVATE)

    /** The regular preferences as a new process reads them; the in-memory value can differ after a refused write. */
    private fun generalPrefsFile(): File = File(
        context.applicationInfo.dataDir,
        "shared_prefs/${AppPreferences.GENERAL_PREFS_NAME}.xml"
    )

    private fun newPreferences(): AppPreferences = AppPreferences(context, ResourceAppStrings(context.resources))

    /** Preferences whose active new container is destroyed by [standIn] instead of the real thing. */
    private fun newPreferences(standIn: (Context) -> ContainerDestruction): AppPreferences =
        AppPreferences(context, ResourceAppStrings(context.resources), standIn)

    private fun secretContainerFile(): File = File(
        context.applicationInfo.dataDir,
        "shared_prefs/${AppPreferences.SECRET_PREFS_NAME}.xml"
    )

    private fun secretContainerBackupFile(): File = File(secretContainerFile().path + ".bak")

    private fun encryptedContainerExists(): Boolean =
        secretContainerFile().exists() || secretContainerBackupFile().exists()

    /**
     * Removes the legacy preference files and general preferences; the new container and new
     * master key alias are removed by [deleteNewSecretArtifacts].
     */
    private fun deletePreferencesFiles() {
        // Remove the durable rollback floor from the cached instance before deleting its file so a
        // stale epoch cannot leak into the next test through an old SharedPreferences reference.
        context.getSharedPreferences(AppPreferences.GENERAL_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(SECRET_CONTAINER_WRITE_EPOCH_KEY)
            .commit()
        context.deleteSharedPreferences(AppPreferences.SECRET_PREFS_NAME)
        context.deleteSharedPreferences(AppPreferences.GENERAL_PREFS_NAME)
        for (file in listOf(secretContainerFile(), secretContainerBackupFile())) {
            if (file.exists()) file.delete()
        }
    }

    /**
     * Legacy `EncryptedSharedPreferences` writers use `apply()`; a `commit()` on the same
     * underlying instance waits for the queued disk write, so file assertions right after
     * [writeLegacyContainer] are not racy.
     */
    private fun flushEncryptedContainer() {
        context.getSharedPreferences(AppPreferences.SECRET_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .commit()
    }

    private fun deleteMasterKeyAlias() {
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
            }
        }
    }

    private fun masterKeyAliasExists(): Boolean = runCatching {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
    }.getOrDefault(false)

    /**
     * Deterministic simulation of "Keystore cannot serve the new master key anymore".
     *
     * [AndroidKeystoreSecretKeyProvider] expects an AES key at [NEW_SECRET_KEY_ALIAS]; a non-AES
     * RSA entry at that alias makes [KeystoreSecretStore] throw
     * `UnrecoverableKeyException` on every attempt, which drives the first-catch (reset files and
     * retry) and second-catch (memory-only + destroy container) branches in `initStores`.
     */
    private fun installIncompatibleNewMasterKey() {
        deleteNewSecretKeyAlias()

        val spec = KeyGenParameterSpec.Builder(
            NEW_SECRET_KEY_ALIAS,
            KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
        )
            .setKeySize(2048)
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
            .build()
        val generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_RSA,
            ANDROID_KEYSTORE
        )
        generator.initialize(spec)
        generator.generateKeyPair()

        assertTrue(
            "precondition: a non-AES key must occupy the new master-key alias",
            runCatching {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                keyStore.getKey(NEW_SECRET_KEY_ALIAS, null) !is SecretKey
            }.getOrDefault(false)
        )
    }

    /**
     * Replaces the stored ciphertext of one credential entry with bytes that cannot pass AEAD
     * authentication. Used by the legacy migration tests to corrupt the old container.
     */
    private fun corruptStoredCiphertext(
        rawPrefs: SharedPreferences,
        encryptedKey: String
    ) {
        assertTrue(
            "corrupting the encrypted entry must be persisted",
            rawPrefs.edit()
                .putString(encryptedKey, "corrupted-ciphertext-not-a-valid-aead-payload")
                .commit()
        )
    }

    private fun newSecretStore(): SecretStore =
        openProductionSecretStore(context, ResourceAppStrings(context.resources))

    private fun newSecretContainerTempFile(): File {
        val container = newSecretContainerFile(context.noBackupFilesDir)
        return File(context.noBackupFilesDir, container.name + ".tmp")
    }

    private fun newSecretKeyAliases(): List<String> =
        listOf(NEW_SECRET_KEY_ALIAS, NEW_SECRET_KEY_ROTATION_ALIAS)

    private fun newSecretKeyAliasExists(
        aliases: List<String> = newSecretKeyAliases()
    ): Boolean = runCatching {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        aliases.any { alias -> keyStore.containsAlias(alias) }
    }.getOrDefault(false)

    private fun deleteNewSecretKeyAlias() {
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            newSecretKeyAliases().forEach { alias ->
                if (keyStore.containsAlias(alias)) {
                    keyStore.deleteEntry(alias)
                }
            }
        }
    }

    private fun deleteNewSecretArtifacts() {
        runCatching { newSecretContainerFile(context.noBackupFilesDir).delete() }
        runCatching { newSecretContainerTempFile().delete() }
        deleteNewSecretKeyAlias()
    }

    private fun expectInstrumentedFailure(block: () -> Unit): Throwable {
        try {
            block()
        } catch (error: Throwable) {
            return error
        }
        throw AssertionError("Expected an exception")
    }

    private fun containsUtf8(haystack: ByteArray, text: String): Boolean {
        val needle = text.toByteArray(Charsets.UTF_8)
        if (needle.isEmpty()) return true
        if (needle.size > haystack.size) return false
        outer@ for (start in 0..haystack.size - needle.size) {
            for (offset in needle.indices) {
                if (haystack[start + offset] != needle[offset]) continue@outer
            }
            return true
        }
        return false
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val NEW_SECRET_KEY_ROTATION_ALIAS = NEW_SECRET_KEY_ALIAS + "_rotation"
        const val VERIFIED_MARKER_KEY = "secret_store_v2_verified"
        const val API_KEY = "instrumented-zotero-api-key-1234"
        const val ACCESS_TOKEN = "instrumented-access-token"
        const val REFRESH_TOKEN = "instrumented-refresh-token"
        const val ACCOUNT_EMAIL = "instrumented@example.com"
    }
}
