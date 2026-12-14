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
 *     memory-only, and `clearAllSecrets()` destroys the now-untrustworthy disk container.
 *  5. A corrupted ciphertext entry found at **init** is recognised as confirmed corruption on
 *     this device: the container is rebuilt at once instead of being retried first.
 *  6. A sign-out the **disk refuses** makes the store give up on the disk and destroy the
 *     container's master key, and the next launch finds neither the session nor the Zotero Key.
 *  7. The record of a container destruction an earlier process did **not finish** is acted on
 *     before the next launch opens anything: the container is destroyed, not read.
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
 *    the `commit()` that reports failure.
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
    }

    @After
    fun removePersistentArtifacts() {
        deletePreferencesFiles()
        deleteMasterKeyAlias()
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
    // 4. Runtime decryption failure: downgrade, then the container must not survive clear-all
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
        assertTrue("precondition: the directory is writable to begin with", sharedPrefsDir.setWritable(false, false))
        val removal = try {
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
    // Helpers
    // ---------------------------------------------------------------------------------------

    private fun generalPrefs(): SharedPreferences =
        context.getSharedPreferences(AppPreferences.GENERAL_PREFS_NAME, Context.MODE_PRIVATE)
    // ---------------------------------------------------------------------------------------

    private fun newPreferences(): AppPreferences = AppPreferences(context, ResourceAppStrings(context.resources))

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

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val API_KEY = "instrumented-zotero-api-key-1234"
        const val ACCESS_TOKEN = "instrumented-access-token"
        const val REFRESH_TOKEN = "instrumented-refresh-token"
        const val ACCOUNT_EMAIL = "instrumented@example.com"
    }
}
