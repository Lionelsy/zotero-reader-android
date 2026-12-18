package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.security.crypto.MasterKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.After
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
import javax.crypto.SecretKey

/**
 * Device-level acceptance tests for the real encrypted credential store.
 *
 * Unlike `AppPreferencesClearTest` (JVM, fake stores), every test here drives the production
 * [AppPreferences] constructor, so it exercises Android Keystore, Tink and the real
 * `shared_prefs/zotero_od_secure_secrets.xml` container.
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
 *     this device: the container is rebuilt at once instead of being retried first.
 *  6. A sign-out the **disk refuses** makes the store give up on the disk and destroy the
 *     container's master key, and the next launch finds neither the session nor the Zotero Key.
 *  7. The record of a container destruction an earlier process did **not finish** is acted on
 *     before the next launch opens anything: the container is destroyed, not read.
 *  8. A recorded wipe that **cannot be finished** keeps that launch off the disk: the deleted
 *     session is not read back, and the launch after it finishes the wipe and starts over.
 *  9. A degraded launch that could **not destroy** the container it left behind reports the
 *     deleted session as left behind on sign-out, and destroys the container when all data is
 *     cleared.
 * 10. A record of a destruction that the disk **refuses to drop** keeps the launches after it off
 *     the disk: nothing is saved where the record would have it destroyed, and once the disk
 *     takes the write the store starts over.
 *
 * Implementation boundaries (see also [installIncompatibleMasterKey] and
 * [corruptStoredCiphertext]):
 *
 *  - A device whose AndroidKeyStore provider is missing or crashes at the framework level cannot
 *    be created from inside an instrumentation test. The degraded-init test instead reproduces the
 *    exact observable failure: it occupies `MasterKey.DEFAULT_MASTER_KEY_ALIAS` with an RSA key,
 *    so `EncryptedSharedPreferences.create` throws (Tink casts the alias to `SecretKey`) on both
 *    init attempts. That drives the production `initStores` first-catch / second-catch path.
 *  - An already-open `EncryptedSharedPreferences` keeps its Tink data keys in memory after the
 *    Keystore master key is removed, so deleting the alias mid-test does *not* simulate a runtime
 *    failure. The runtime test corrupts an encrypted entry instead, which is the runtime failure
 *    the production wrapper is written for.
 *  - For the same reason no test makes a *removal* fail through the Keystore: in
 *    security-crypto 1.1.0-alpha06 `Editor.remove` only encrypts the key name, with a data key the
 *    open instance holds in memory, and never goes back to the Keystore. What a removal can really
 *    be refused by is the disk, so test 6 makes the `shared_prefs` directory unwritable and gets
 *    the `commit()` that reports failure. A master key that survives its deletion cannot be
 *    produced either; tests 8 and 9 stand in for the destruction through the constructor that
 *    takes one, and document the stand-in where they use it. Test 10 needs no stand-in: with the
 *    directory unwritable the real destruction gets the master key deleted, and only its record is
 *    refused.
 *
 * These tests deliberately delete the process-wide default master key between cases. Run this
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
        // Force the Application's lazy preferences singleton to open before the master key is
        // removed. Otherwise its background warm-up could race this class and consume (and
        // destroy) the incompatible key planted by the degraded-init test.
        val application = context.applicationContext as? ZoteroOdApplication
        runCatching { application?.prefs }

        deletePreferencesFiles()
        deleteMasterKeyAlias()
        deleteNewSecretArtifacts()
    }

    @After
    fun removePersistentArtifacts() {
        // In case a test died with the directory unwritable: every later test writes there.
        File(context.applicationInfo.dataDir, "shared_prefs").setWritable(true, true)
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
            "the real EncryptedSharedPreferences container must be active on this device",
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
        // Build a real container with real ciphertext first, so the degraded init has something
        // recoverable on disk that must not survive.
        val healthy = newPreferences()
        assertTrue(healthy.isSecureStorageAvailable)
        healthy.zoteroApiKey = API_KEY
        healthy.oneDriveRefreshToken = REFRESH_TOKEN
        flushEncryptedContainer()

        val container = secretContainerFile()
        assertTrue("precondition: the encrypted container must exist on disk", container.exists())

        // Make every further EncryptedSharedPreferences.create fail, exactly as a Keystore that
        // can no longer serve the master key would.
        installIncompatibleMasterKey()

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
        assertFalse("the container must not survive a degraded init", encryptedContainerExists())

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
        assertFalse("no encrypted container may remain after the wipe", encryptedContainerExists())
        assertFalse(
            "the crypto-erase must also remove the Keystore master key",
            masterKeyAliasExists()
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

        val rawPrefs = context.getSharedPreferences(
            AppPreferences.SECRET_PREFS_NAME,
            Context.MODE_PRIVATE
        )
        val keysBeforeWrite = rawPrefs.all.keys.toSet()

        prefs.oneDriveAccessToken = ACCESS_TOKEN
        flushEncryptedContainer()

        val addedKeys = rawPrefs.all.keys - keysBeforeWrite
        assertEquals("exactly one encrypted credential entry should be added", 1, addedKeys.size)

        corruptStoredCiphertext(rawPrefs, addedKeys.single())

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
        assertFalse(
            "ciphertext must not outlive the downgrade",
            encryptedContainerExists()
        )

        prefs.oneDriveAccessToken = "memory-only-token"
        val result = prefs.clearAllSecrets()

        assertTrue(result.isSuccess)
        assertTrue(result.diskCleared)
        assertTrue("clear-all must confirm the container was destroyed", result.diskContainerDeleted)
        assertNull(result.failure)
        assertNull(prefs.oneDriveAccessToken)
        assertFalse("no container may remain after the wipe", encryptedContainerExists())
        assertFalse("the master key must be gone as well", masterKeyAliasExists())
    }

    // ---------------------------------------------------------------------------------------
    // 5. Corrupted ciphertext found at init: confirmed corruption is not retried
    // ---------------------------------------------------------------------------------------

    @Test
    fun corruptedEntryAtInit_isRebuiltWithoutRetrying() {
        val healthy = newPreferences()
        assertTrue(healthy.isSecureStorageAvailable)
        healthy.oneDriveAccessToken = ACCESS_TOKEN
        flushEncryptedContainer()

        val rawPrefs = context.getSharedPreferences(
            AppPreferences.SECRET_PREFS_NAME,
            Context.MODE_PRIVATE
        )
        val encryptedEntries = rawPrefs.all.keys.filterNot { it.startsWith("__androidx_security_crypto_") }
        assertEquals("precondition: exactly one encrypted credential entry", 1, encryptedEntries.size)
        corruptStoredCiphertext(rawPrefs, encryptedEntries.single())

        val rebuilt = newPreferences()

        assertTrue("the rebuilt container is usable again", rebuilt.isSecureStorageAvailable)
        assertNull("the corrupted credential is gone, not surfaced", rebuilt.oneDriveAccessToken)
        // The exception this device really throws is the one SecretFailureClassifier has to
        // recognise; a retry would mean it was taken for a transient failure.
        val recent = SafeCrashRecorder.getRecentNonFatals()
        assertTrue(
            "the corrupt read must be recorded as the init failure: $recent",
            recent.any { it.contains("[keystore_init_first]") && it.contains("Could not decrypt") }
        )
        assertTrue(
            "a confirmed-corrupt container is rebuilt at once, not retried: $recent",
            recent.none { it.contains("[keystore_init_retry]") && it.contains("Could not decrypt") }
        )
    }

    // ---------------------------------------------------------------------------------------
    // 6. A sign-out the disk refuses: the store gives up, the master key goes, nothing comes back
    // ---------------------------------------------------------------------------------------

    @Test
    fun aSignOutTheDiskRefuses_destroysTheMasterKey_andTheNextLaunchFindsNothing() {
        val prefs = newPreferences()
        assertTrue(
            "the real EncryptedSharedPreferences container must be active on this device",
            prefs.isSecureStorageAvailable
        )
        prefs.zoteroApiKey = API_KEY
        prefs.oneDriveAccessToken = ACCESS_TOKEN
        prefs.oneDriveRefreshToken = REFRESH_TOKEN
        flushEncryptedContainer()
        assertTrue("precondition: the credential is on disk", encryptedContainerExists())

        val sharedPrefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        assertTrue(
            "precondition: the disk takes a write to begin with",
            generalPrefs().edit().putBoolean("probe", true).commit()
        )
        assertTrue(sharedPrefsDir.setWritable(false, false))
        val removal = try {
            assertFalse(
                "precondition: the disk now refuses writes",
                generalPrefs().edit().putBoolean("probe", false).commit()
            )
            prefs.signOutOneDriveSession()
        } finally {
            sharedPrefsDir.setWritable(true, true)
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
            masterKeyAliasExists()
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
        flushEncryptedContainer()

        // What a process leaves behind when it decided to destroy the container and then died, or
        // could not get the master key deleted, before finishing.
        assertTrue(
            "precondition: the record is on disk",
            generalPrefs().edit().putBoolean(PendingContainerWipe.KEY, true).commit()
        )
        assertTrue("precondition: the container is still on disk and readable", encryptedContainerExists())

        val nextLaunch = newPreferences()

        assertNull(
            "the container is destroyed, not opened: the session is not read back",
            nextLaunch.oneDriveRefreshToken
        )
        assertNull("nor is anything else that was in it", nextLaunch.zoteroApiKey)
        // The store that then opens writes its own keysets into a new file, so the file being back
        // says nothing; what was in the old one is gone.
        assertFalse(
            "the record goes once the container is gone",
            generalPrefs().getBoolean(PendingContainerWipe.KEY, true)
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
        flushEncryptedContainer()
        assertTrue(
            "precondition: the record is on disk",
            generalPrefs().edit().putBoolean(PendingContainerWipe.KEY, true).commit()
        )

        // A master key that survives its deletion cannot be produced on a real Keystore, so the
        // destruction achieves nothing here, until the test lets it. Opening the container now
        // would read the session back.
        var destructionAchievesNothing = true
        val launch = newPreferences(
            standIn = { context ->
                if (destructionAchievesNothing) ContainerDestruction(filesGone = false, keyDeleted = false)
                else destroyContainerForReal(context)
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
        assertTrue("the record stays for the next launch", generalPrefs().getBoolean(PendingContainerWipe.KEY, false))
        assertTrue("the container is untouched, so the next launch still has something to finish", encryptedContainerExists())

        // The container the launch could not destroy is the one holding the session. Signing out
        // destroys it as soon as the destruction can achieve anything, and that is a loss.
        destructionAchievesNothing = false

        assertEquals(
            "the launch knew the container was still there",
            CredentialRemoval.SAVED_CREDENTIALS_CLEARED,
            launch.signOutOneDriveSession()
        )

        assertFalse("the container is gone", encryptedContainerExists())
        assertFalse("and so is the master key", masterKeyAliasExists())
        assertFalse("the record goes with it", generalPrefs().getBoolean(PendingContainerWipe.KEY, true))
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
        flushEncryptedContainer()
        // Every further attempt to open the container fails, as with a Keystore that can no longer
        // serve the master key ...
        installIncompatibleMasterKey()
        // ... and the destruction that launch attempts does not get the master key deleted, until
        // the test lets it. The retry before it has already removed the file; the master key is
        // what is left, and with it whatever ciphertext a failed removal or a stale writer puts back.
        var destructionAchievesNothing = true
        val degraded = newPreferences(
            standIn = { context ->
                if (destructionAchievesNothing) ContainerDestruction(filesGone = true, keyDeleted = false)
                else destroyContainerForReal(context)
            }
        )
        assertFalse(degraded.isSecureStorageAvailable)
        assertTrue("precondition: the master key survived, so the container can still be read", masterKeyAliasExists())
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
        assertFalse("the container is gone", encryptedContainerExists())
        assertFalse("and so is the master key", masterKeyAliasExists())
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
        flushEncryptedContainer()
        assertTrue(
            "precondition: the record is on disk",
            generalPrefs().edit().putBoolean(PendingContainerWipe.KEY, true).commit()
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
            masterKeyAliasExists()
        )
        assertTrue(
            "the reason is on the error surface: ${launch.secureStorageError}",
            launch.secureStorageError.orEmpty()
                .contains(context.getString(R.string.settings_secret_pending_wipe_record_stuck))
        )
        assertTrue(
            "the file on disk still carries the record",
            generalPrefsFile().readText().contains("""name="${PendingContainerWipe.KEY}" value="true"""")
        )

        // What a new process reads is the record in the file, not the value this process keeps in
        // memory (the refused write changed only that one).
        assertTrue(generalPrefs().edit().putBoolean(PendingContainerWipe.KEY, true).commit())
        val next = newPreferences()

        assertTrue("with the record dropped, the store starts over on the disk", next.isSecureStorageAvailable)
        assertNull(next.oneDriveRefreshToken)
        assertNull(next.zoteroApiKey)
        assertFalse(
            "the record goes once the disk takes the write",
            generalPrefs().getBoolean(PendingContainerWipe.KEY, true)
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
    // 13. Production destruction removes only the new container and new alias
    // ---------------------------------------------------------------------------------------

    @Test
    fun destroyProductionSecretContainerRemovesOnlyNewArtifacts() {
        val legacy = newPreferences()
        assertTrue("precondition: the legacy container opens", legacy.isSecureStorageAvailable)
        legacy.zoteroApiKey = API_KEY
        flushEncryptedContainer()
        assertTrue("precondition: legacy container exists", encryptedContainerExists())
        assertTrue("precondition: legacy master key exists", masterKeyAliasExists())

        val store = newSecretStore()
        store.putString("new_container_probe", ACCESS_TOKEN)
        val newContainer = newSecretContainerFile(context.noBackupFilesDir)
        assertTrue("precondition: new container exists", newContainer.exists())
        assertTrue("precondition: new master key exists", newSecretKeyAliasExists())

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

        val legacyReopened = newPreferences()
        assertTrue("the legacy store must still open", legacyReopened.isSecureStorageAvailable)
        assertEquals("the legacy credential must still be readable", API_KEY, legacyReopened.zoteroApiKey)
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
    // Helpers
    // ---------------------------------------------------------------------------------------

    private fun generalPrefs(): SharedPreferences =
        context.getSharedPreferences(AppPreferences.GENERAL_PREFS_NAME, Context.MODE_PRIVATE)

    /** The regular preferences as a new process reads them; the in-memory value can differ after a refused write. */
    private fun generalPrefsFile(): File = File(
        context.applicationInfo.dataDir,
        "shared_prefs/${AppPreferences.GENERAL_PREFS_NAME}.xml"
    )

    private fun newPreferences(): AppPreferences = AppPreferences(context, ResourceAppStrings(context.resources))

    /** Preferences whose encrypted container is destroyed by [standIn] instead of the real thing. */
    private fun newPreferences(standIn: (Context) -> ContainerDestruction): AppPreferences =
        AppPreferences(context, ResourceAppStrings(context.resources), standIn)

    /** What the production destruction does, with this class's own helpers. */
    private fun destroyContainerForReal(context: Context): ContainerDestruction {
        context.deleteSharedPreferences(AppPreferences.SECRET_PREFS_NAME)
        secretContainerFile().delete()
        secretContainerBackupFile().delete()
        val filesGone = !encryptedContainerExists()
        deleteMasterKeyAlias()
        return ContainerDestruction(filesGone = filesGone, keyDeleted = !masterKeyAliasExists())
    }

    private fun secretContainerFile(): File = File(
        context.applicationInfo.dataDir,
        "shared_prefs/${AppPreferences.SECRET_PREFS_NAME}.xml"
    )

    private fun secretContainerBackupFile(): File = File(secretContainerFile().path + ".bak")

    private fun encryptedContainerExists(): Boolean =
        secretContainerFile().exists() || secretContainerBackupFile().exists()

    /**
     * Removes both preference files and the encrypted container (plus its `.bak` sibling), the
     * same artifacts [AppPreferences] destroys in `destroyEncryptedContainer`.
     */
    private fun deletePreferencesFiles() {
        context.deleteSharedPreferences(AppPreferences.SECRET_PREFS_NAME)
        context.deleteSharedPreferences(AppPreferences.GENERAL_PREFS_NAME)
        for (file in listOf(secretContainerFile(), secretContainerBackupFile())) {
            if (file.exists()) file.delete()
        }
    }

    /**
     * EncryptedSharedPreferences writers use `apply()`; a `commit()` on the same underlying
     * instance waits for the queued disk write, so file assertions right after a write are not
     * racy.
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
     * Deterministic simulation of "Keystore cannot serve the master key anymore".
     *
     * The production code always uses `MasterKey.DEFAULT_MASTER_KEY_ALIAS`. `MasterKeys.getOrCreate`
     * (used by `MasterKey.Builder.build()`) returns an existing alias without type-checking it, and
     * Tink's `AndroidKeystoreAesGcm` then casts the entry to `SecretKey`. An RSA entry at that alias
     * therefore makes `EncryptedSharedPreferences.create` throw on every attempt, which drives the
     * first-catch (delete + retry) and second-catch (memory-only + destroy container) branches in
     * `AppPreferences.initStores`.
     */
    private fun installIncompatibleMasterKey() {
        deleteMasterKeyAlias()

        val spec = KeyGenParameterSpec.Builder(
            MasterKey.DEFAULT_MASTER_KEY_ALIAS,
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
            "precondition: a non-AES key must occupy the master-key alias",
            runCatching {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                keyStore.getKey(MasterKey.DEFAULT_MASTER_KEY_ALIAS, null) !is SecretKey
            }.getOrDefault(false)
        )
    }

    /**
     * Replaces the stored ciphertext of one credential entry with bytes that cannot pass AEAD
     * authentication. An already-open `EncryptedSharedPreferences` keeps its data keys in memory,
     * so this is the failure mode that actually reaches `ResilientSecretStore` at runtime.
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

    private fun newSecretKeyAliasExists(): Boolean = runCatching {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        keyStore.containsAlias(NEW_SECRET_KEY_ALIAS)
    }.getOrDefault(false)

    private fun deleteNewSecretKeyAlias() {
        runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(NEW_SECRET_KEY_ALIAS)) {
                keyStore.deleteEntry(NEW_SECRET_KEY_ALIAS)
            }
        }
    }

    private fun deleteNewSecretArtifacts() {
        runCatching { newSecretContainerFile(context.noBackupFilesDir).delete() }
        runCatching { newSecretContainerTempFile().delete() }
        deleteNewSecretKeyAlias()
    }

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
        const val API_KEY = "instrumented-zotero-api-key-1234"
        const val ACCESS_TOKEN = "instrumented-access-token"
        const val REFRESH_TOKEN = "instrumented-refresh-token"
        const val ACCOUNT_EMAIL = "instrumented@example.com"
    }
}
