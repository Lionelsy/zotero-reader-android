package io.github.lionelsy.zoteroreader.data.prefs

import android.content.ContextWrapper
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyPairGenerator
import java.security.KeyStoreException
import java.security.Provider
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Behaviour of the production [AndroidKeystoreSecretKeyProvider] existing-key lookup over a
 * scripted `AndroidKeyStore`: the lookup must read `getKey` directly, map the four possible
 * `getKey` outcomes to return/null/permanent-unusable-signal/propagated-exception, and never
 * consult `containsAlias` (which lies on several Android releases).
 */
class KeystoreSecretKeyLoadingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()
    private lateinit var scriptedProvider: Provider
    private lateinit var provider: AndroidKeystoreSecretKeyProvider

    @Before
    fun installScriptedKeyStore() {
        ScriptedAndroidKeyStore.reset()
        scriptedProvider = ScriptedAndroidKeyStore.register()
        provider = AndroidKeystoreSecretKeyProvider(object : ContextWrapper(null) {})
    }

    @After
    fun removeScriptedKeyStore() {
        ScriptedAndroidKeyStore.unregister(scriptedProvider)
        ScriptedAndroidKeyStore.reset()
    }

    private fun expectThrows(block: () -> Unit): Throwable {
        try {
            block()
        } catch (error: Throwable) {
            return error
        }
        throw AssertionError("Expected an exception")
    }

    private fun assertSanitized(text: String?, vararg secrets: String) {
        val rendered = text ?: return
        secrets.forEach { secret ->
            assertFalse("leaked $secret in $rendered", rendered.contains(secret))
        }
    }

    private fun assertPermanent(error: Throwable) {
        assertTrue(
            "a non-AES alias must surface UnrecoverableKeyException: $error",
            error is UnrecoverableKeyException
        )
        assertTrue(
            "a non-AES alias must be the app's permanent-unusable signal: $error",
            CredentialResilienceBridge.isPermanentlyUnusable(error)
        )
        assertEquals(
            "a non-AES alias is confirmed corrupt and must not be retried",
            SecretFailureKind.CONFIRMED_CORRUPT,
            SecretFailureClassifier.classify(error)
        )
        assertEquals(
            "the permanent-unusable message is fixed",
            "Secret master key alias does not hold an AES key",
            error.message
        )
        assertSanitized(
            error.toString(),
            "zotero_api_key",
            "onedrive_refresh_token",
            "TOP-SECRET-API-KEY",
            "TOP-SECRET-REFRESH-TOKEN"
        )
    }

    @Test
    fun aesKeyIsReturnedForGenerationZeroAndOneAliasesIgnoringContainsAliasFalseNegative() {
        val aes0 = newAesKey()
        val aes1 = newAesKey()
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        ScriptedAndroidKeyStore.addKey(primary, aes0)
        ScriptedAndroidKeyStore.addKey(rotation, aes1)
        ScriptedAndroidKeyStore.containsAliasOverrides[primary] = false
        ScriptedAndroidKeyStore.containsAliasOverrides[rotation] = false

        assertSame(
            "generation 0 must load the primary alias directly through getKey",
            aes0,
            provider.loadExistingKeyForGeneration(0)
        )
        assertSame(
            "generation 1 must load the rotation alias directly through getKey",
            aes1,
            provider.loadExistingKeyForGeneration(1)
        )
        assertSame(
            "generation 2 must reuse the primary alias",
            aes0,
            provider.loadExistingKeyForGeneration(2)
        )
        assertEquals(
            "each generation lookup must read exactly its alias through getKey",
            listOf(primary, rotation, primary),
            ScriptedAndroidKeyStore.getKeyCalls
        )
        assertTrue(
            "loadExistingKeyForGeneration must not read containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
        assertEquals(
            "each lookup performs exactly one KeyStore load",
            3,
            ScriptedAndroidKeyStore.loadCalls
        )
    }

    @Test
    fun containsAliasFalsePositiveReturnsNullWhenGetKeyIsNull() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        ScriptedAndroidKeyStore.addAliasOnly(primary)
        ScriptedAndroidKeyStore.containsAliasOverrides[primary] = true

        val attempt = runCatching { provider.loadExistingKeyForGeneration(0) }
        val failure = attempt.exceptionOrNull()

        assertTrue(
            "a null getKey result must be returned as null even when containsAlias reports true; " +
                "failure: $failure",
            attempt.isSuccess
        )
        assertNull("a null getKey result means the alias holds no key", attempt.getOrNull())
        assertTrue(
            "loadExistingKeyForGeneration must not read containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
        assertEquals(
            "the lookup must read the primary alias through getKey",
            listOf(primary),
            ScriptedAndroidKeyStore.getKeyCalls
        )
    }

    @Test
    fun nonAesKeysThrowPermanentSubclassWithoutDeletingOrReplacingAlias() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        val rsa = KeyPairGenerator.getInstance("RSA")
            .apply { initialize(2048) }
            .generateKeyPair()
            .private
        val hmac = KeyGenerator.getInstance("HmacSHA256").generateKey()
        ScriptedAndroidKeyStore.addKey(primary, rsa)
        ScriptedAndroidKeyStore.addKey(rotation, hmac)

        val rsaError = expectThrows { provider.loadExistingKeyForGeneration(0) }
        assertPermanent(rsaError)
        assertSame(
            "the RSA key at the primary alias must not be replaced",
            rsa,
            ScriptedAndroidKeyStore.keys[primary]
        )

        val hmacError = expectThrows { provider.loadExistingKeyForGeneration(1) }
        assertPermanent(hmacError)
        assertSame(
            "the HMAC key at the rotation alias must not be replaced",
            hmac,
            ScriptedAndroidKeyStore.keys[rotation]
        )

        assertTrue(
            "a non-AES alias must not be deleted",
            ScriptedAndroidKeyStore.deleteEntryCalls.isEmpty()
        )
        assertTrue(
            "loading an existing key must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun getKeyFailurePropagatesUnchangedAndNeverCallsContainsAlias() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        ScriptedAndroidKeyStore.addKey(primary, newAesKey())
        ScriptedAndroidKeyStore.containsAliasOverrides[primary] = false
        val getKeyFailure = ureFailure(
            "Failed to obtain information about key",
            KeyStoreException("busy")
        )
        ScriptedAndroidKeyStore.getKeyFailure = getKeyFailure
        ScriptedAndroidKeyStore.getKeyFailuresRemaining = -1

        val thrown = expectThrows { provider.loadExistingKeyForGeneration(0) }

        assertSame("the getKey failure must propagate unchanged", getKeyFailure, thrown)
        assertTrue(
            "loading an existing key must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
        assertEquals(
            "the lookup must call getKey on the primary alias",
            listOf(primary),
            ScriptedAndroidKeyStore.getKeyCalls
        )
        assertTrue(
            "a failed key lookup must not delete the alias",
            ScriptedAndroidKeyStore.deleteEntryCalls.isEmpty()
        )
    }

    @Test
    fun loadFailurePropagatesUnchanged() {
        val loadFailure = ProviderException("keystore unavailable")
        ScriptedAndroidKeyStore.loadFailure = loadFailure

        val thrown = expectThrows { provider.loadExistingKeyForGeneration(0) }

        assertSame("a KeyStore load failure must propagate unchanged", loadFailure, thrown)
        assertTrue(
            "no key may be read after load failed",
            ScriptedAndroidKeyStore.getKeyCalls.isEmpty()
        )
        assertTrue(
            "containsAlias must not be called after load failed",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
        assertEquals(
            "the lookup must attempt exactly one load",
            1,
            ScriptedAndroidKeyStore.loadCalls
        )
    }

    @Test
    fun rsaKeyAtPrimaryAliasInExistingContainerInitIsConfirmedCorruptAndKeepsAlias() {
        val file = newSecretContainerFile(tempFolder.newFolder("rsa_existing_container"))
        val aes0 = newAesKey()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("TOP-SECRET-API-KEY")
        )
        val before = SecretContainerFormat.sealVersioned(entries, aes0, 0, epoch = 1L)
        file.writeBytes(before)
        val rsa = KeyPairGenerator.getInstance("RSA")
            .apply { initialize(2048) }
            .generateKeyPair()
            .private
        ScriptedAndroidKeyStore.addKey(ScriptedAndroidKeyStore.ALIAS_PRIMARY, rsa)

        val failure = runCatching {
            KeystoreSecretStore(
                storage = AtomicFileContainerStorage(file),
                keyProvider = provider,
                strings = strings
            )
        }.exceptionOrNull()

        assertNotNull("an RSA key at the master alias must fail the existing-container init", failure)
        assertPermanent(failure!!)
        assertSame(
            "the non-AES alias must be kept for diagnostics, not replaced",
            rsa,
            ScriptedAndroidKeyStore.keys[ScriptedAndroidKeyStore.ALIAS_PRIMARY]
        )
        assertTrue(
            "the non-AES alias must not be deleted",
            ScriptedAndroidKeyStore.deleteEntryCalls.isEmpty()
        )
        assertTrue(
            "existing-container init must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
        assertTrue(
            "the existing container bytes must be unchanged",
            file.readBytes().contentEquals(before)
        )
        assertSanitized(failure.toString(), "zotero_api_key", "TOP-SECRET-API-KEY")
    }

    @Test
    fun loadExistingKeyAndLoadOrCreateKeyAreGenerationZeroDelegates() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val aes0 = newAesKey()
        ScriptedAndroidKeyStore.addKey(primary, aes0)

        assertSame(
            "loadExistingKey must delegate to generation 0",
            aes0,
            provider.loadExistingKey()
        )
        assertSame(
            "loadExistingKeyForGeneration(0) must return the primary alias key",
            aes0,
            provider.loadExistingKeyForGeneration(0)
        )
        assertEquals(
            "both delegates must read the primary alias through getKey",
            listOf(primary, primary),
            ScriptedAndroidKeyStore.getKeyCalls
        )
    }

    @Test
    fun negativeGenerationIsRejectedBeforeTouchingKeyStore() {
        val loadError = expectThrows { provider.loadExistingKeyForGeneration(-1) }
        assertTrue(
            "negative generation must be rejected with IllegalArgumentException: $loadError",
            loadError is IllegalArgumentException
        )
        val deleteError = expectThrows { provider.deleteKeyForGeneration(-1) }
        assertTrue(
            "negative generation must be rejected with IllegalArgumentException: $deleteError",
            deleteError is IllegalArgumentException
        )
        val containsError = expectThrows { provider.containsKeyForGeneration(-1) }
        assertTrue(
            "negative generation must be rejected with IllegalArgumentException: $containsError",
            containsError is IllegalArgumentException
        )
        assertTrue(
            "negative generation must not read any key",
            ScriptedAndroidKeyStore.getKeyCalls.isEmpty()
        )
        assertTrue(
            "negative generation must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
        assertTrue(
            "negative generation must not delete any entry",
            ScriptedAndroidKeyStore.deleteEntryCalls.isEmpty()
        )
        assertEquals(
            "negative generation must be rejected before loading the KeyStore",
            0,
            ScriptedAndroidKeyStore.loadCalls
        )
    }
}

private fun newAesKey(): SecretKey =
    KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

private fun ureFailure(message: String, cause: Throwable): UnrecoverableKeyException =
    UnrecoverableKeyException(message).also { it.initCause(cause) }
