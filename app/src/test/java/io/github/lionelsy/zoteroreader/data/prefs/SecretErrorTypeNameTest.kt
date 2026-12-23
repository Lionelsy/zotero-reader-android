package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Behaviour of the sanitized error type name shown to users and recorded in diagnostics when the
 * permanent-unusable signal or a blank-simple-name exception reaches a user-visible slot.
 *
 * The permanent-unusable subclass must be normalized to `UnrecoverableKeyException` at every
 * slot (startup init failure/diagnostics, runtime memory-only degrade, wipe failure), and an
 * exception whose simple name is blank must fall back to `Exception` instead of the old
 * misleading `KeystoreException`.
 */
class SecretErrorTypeNameTest {

    private val strings = ResourceFileAppStrings()

    @Before
    fun clearNonFatalHistory() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @After
    fun resetNonFatalHistory() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    private fun assertSanitized(text: String?, vararg secrets: String) {
        val rendered = text ?: return
        secrets.forEach { secret ->
            assertFalse("leaked $secret in $rendered", rendered.contains(secret))
        }
    }

    private fun createStartup(
        openNewStore: () -> SecretStore,
        delaysMs: List<Long>,
        recordNonFatal: (String, Throwable) -> Unit
    ): Any {
        val legacyReader = SecretMigrationBridge.legacyReaderProxy(
            exists = { false },
            readKnownEntries = { emptyMap() },
            artifactsPresent = { false },
            readableArtifactsPresent = { false }
        ) as LegacySecretContainerReader
        val migrationTarget = SecretMigrationBridge.migrationTargetProxy(
            exists = { false },
            readAllEntries = { emptyMap() },
            writeEntriesAtomically = { _ -> },
            deleteNewContainer = { false }
        ) as SecretMigrationTarget
        return SecretStartupBridge.createStartup(
            strings = strings,
            generalStore = InMemoryGeneralPrefsStore(),
            legacyReader = legacyReader,
            migrationTarget = migrationTarget,
            legacyDestroyer = { ContainerDestruction(filesGone = true, keyDeleted = true) },
            newDestroyer = { ContainerDestruction(filesGone = true, keyDeleted = true) },
            resetNewContainerFiles = { true },
            openNewStore = openNewStore,
            legacyArtifactsPresent = { false },
            delaysMs = delaysMs,
            sleep = {},
            recordNonFatal = recordNonFatal
        )
    }

    @Test
    fun secretErrorTypeNameNormalizesPermanentSubclassToUnrecoverableKeyException() {
        val permanent = CredentialResilienceBridge.newPermanentlyUnusable("x")

        assertTrue(
            "the permanent signal must extend UnrecoverableKeyException: $permanent",
            permanent is UnrecoverableKeyException
        )
        assertEquals(
            "the permanent subclass must be normalized to its public type name",
            "UnrecoverableKeyException",
            CredentialResilienceBridge.secretErrorTypeName(permanent)
        )
        assertEquals(
            "a plain UnrecoverableKeyException keeps its own type name",
            "UnrecoverableKeyException",
            CredentialResilienceBridge.secretErrorTypeName(UnrecoverableKeyException("x"))
        )
        assertEquals(
            "AEADBadTagException keeps its type name",
            "AEADBadTagException",
            CredentialResilienceBridge.secretErrorTypeName(AEADBadTagException("x"))
        )
        assertEquals(
            "IOException keeps its type name",
            "IOException",
            CredentialResilienceBridge.secretErrorTypeName(IOException("x"))
        )
        assertEquals(
            "an anonymous exception with a blank simple name falls back to Exception",
            "Exception",
            CredentialResilienceBridge.secretErrorTypeName(object : RuntimeException("x") {})
        )
    }

    @Test
    fun startupInitFallbackUsesNormalizedTypeForPermanentSignal() {
        val messages = mutableListOf<String>()
        val startup = createStartup(
            openNewStore = {
                throw CredentialResilienceBridge.newPermanentlyUnusable(
                    "Secret master key alias does not hold an AES key"
                )
            },
            delaysMs = emptyList(),
            recordNonFatal = { tag, error -> messages += "$tag:${error.message}" }
        )

        val result = SecretStartupBridge.start(startup)

        val initFailure = SecretStartupBridge.resultInitFailure(result)
        assertNotNull("both open attempts failed, so startup must report an init failure", initFailure)
        val resolvedFailure = initFailure!!
        val errorType = SecretStartupBridge.initFailureErrorType(resolvedFailure)
        assertEquals(
            "the permanent-unusable subclass must be normalized in the reported error type",
            "UnrecoverableKeyException",
            errorType
        )
        assertTrue(
            "the first-attempt diagnostic must carry the normalized type: $messages",
            messages.any { it.startsWith("keystore_init_first") && it.contains("(UnrecoverableKeyException)") }
        )
        assertTrue(
            "the fallback diagnostic must carry the normalized type: $messages",
            messages.any { it.startsWith("keystore_init_fallback") && it.contains("(UnrecoverableKeyException)") }
        )
        val rendered = messages.joinToString(" | ") + " | " + errorType
        assertSanitized(
            rendered,
            "SecretKeyPermanentlyUnusableException",
            "zotero_api_key",
            "onedrive_refresh_token",
            "onedrive_token_expires_at",
            "TOP-SECRET",
            "does not hold an AES key"
        )
    }

    @Test
    fun startupInitFallbackBlankSimpleNameFallsBackToException() {
        val messages = mutableListOf<String>()
        var openAttempts = 0
        val startup = createStartup(
            openNewStore = {
                openAttempts++
                if (openAttempts == 1) throw AEADBadTagException("corrupt")
                throw object : IllegalStateException("blank") {}
            },
            delaysMs = emptyList(),
            recordNonFatal = { tag, error -> messages += "$tag:${error.message}" }
        )

        val result = SecretStartupBridge.start(startup)

        val initFailure = SecretStartupBridge.resultInitFailure(result)
        assertNotNull("both open attempts failed, so startup must report an init failure", initFailure)
        val resolvedFailure = initFailure!!
        assertEquals(
            "a blank simple name must fall back to Exception",
            "Exception",
            SecretStartupBridge.initFailureErrorType(resolvedFailure)
        )
        assertEquals(
            "a confirmed-corrupt first failure must not be retried; only the post-reset open follows",
            2,
            openAttempts
        )
        assertTrue(
            "the first-attempt diagnostic must carry the AEADBadTagException type: $messages",
            messages.any { it.startsWith("keystore_init_first") && it.contains("(AEADBadTagException)") }
        )
        assertTrue(
            "the fallback diagnostic must carry the Exception type: $messages",
            messages.any { it.contains("keystore_init_fallback") && it.contains("(Exception)") }
        )
        assertTrue(
            "no diagnostic may mention KeystoreException: $messages",
            messages.none { it.contains("KeystoreException") }
        )
        assertTrue(
            "no diagnostic may mention SecurityException: $messages",
            messages.none { it.contains("SecurityException") }
        )
    }

    @Test
    fun runtimeDegradeAndWipeFailureUseNormalizedPermanentTypeName() {
        val perm = CredentialResilienceBridge.newPermanentlyUnusable("boom")
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

        // (a) ResilientSecretStore degrades to memory-only when an existing store read throws the
        // permanent signal, and reports the normalized type in runtimeFailureError.
        val readStorage = TestSecretStorage(readFailure = perm)
        val delegate = KeystoreSecretStore(
            storage = readStorage,
            keyProvider = FixedKeyProvider(key),
            strings = strings
        )
        val resilient = ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        )

        val value = resilient.getString("zotero_api_key")

        assertNull("a degraded store serves reads from empty volatile memory", value)
        assertFalse(
            "a confirmed-corrupt runtime failure must switch the store to memory-only mode",
            resilient.isHardwareBackedPersistent
        )
        val runtimeFailureError = resilient.runtimeFailureError
        assertTrue(
            "the runtime fallback diagnostic must use the normalized type name: $runtimeFailureError",
            runtimeFailureError?.contains("UnrecoverableKeyException") == true
        )
        assertSanitized(
            runtimeFailureError,
            "SecretKeyPermanentlyUnusableException",
            "zotero_api_key",
            "onedrive_refresh_token",
            "onedrive_token_expires_at",
            "TOP-SECRET"
        )

        // (b) KeystoreSecretStore.wipeAllSecrets reports the normalized type name when the
        // clearing write throws the permanent signal.
        val wipeStorage = TestSecretStorage(writeFailure = perm)
        val wipeStore = KeystoreSecretStore(
            storage = wipeStorage,
            keyProvider = FixedKeyProvider(key),
            strings = strings
        )

        val wipeResult = wipeStore.wipeAllSecrets()

        val failure = wipeResult.failure
        assertNotNull("a failed wipe must report a sanitized failure", failure)
        assertTrue(
            "the wipe failure text must use the normalized type name: $failure",
            failure!!.contains("UnrecoverableKeyException")
        )
        assertSanitized(
            failure,
            "SecretKeyPermanentlyUnusableException",
            "zotero_api_key",
            "onedrive_refresh_token",
            "TOP-SECRET"
        )
    }

    /** In-memory [SecretContainerStorage] whose reads or writes throw a scripted failure. */
    private class TestSecretStorage(
        private val readFailure: Throwable? = null,
        private val writeFailure: Throwable? = null
    ) : SecretContainerStorage {
        override fun exists(): Boolean = false

        override fun read(): ByteArray? {
            readFailure?.let { throw it }
            return null
        }

        override fun writeAtomically(bytes: ByteArray) {
            writeFailure?.let { throw it }
        }

        override fun delete(): Boolean = true
    }

    /** Single-key provider that always returns the given software key. */
    private class FixedKeyProvider(private val key: SecretKey) : SecretKeyProvider {
        override fun loadOrCreateKey(): SecretKey = key

        override fun loadExistingKey(): SecretKey? = key

        override fun deleteKey(): Boolean = true

        override fun containsKey(): Boolean = true

        override fun hardwareStatus(): SecretKeyHardwareStatus =
            SecretKeyHardwareStatus(insideSecureHardware = false, strongBoxBacked = false)
    }
}
