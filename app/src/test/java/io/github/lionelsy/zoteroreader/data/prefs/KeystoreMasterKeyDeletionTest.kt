package io.github.lionelsy.zoteroreader.data.prefs

import android.content.ContextWrapper
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Provider
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Behaviour of the production [AndroidKeystoreSecretKeyProvider] deletion and presence checks plus
 * the pure alias-deletion-proof rule.
 *
 * `deleteKey`/`deleteKeyForGeneration` must delete unconditionally and prove deletion by a
 * `getKey`-based check (never by `containsAlias`, which lies on several Android releases);
 * `containsKey*` must rely on `getKey` and treat a throwing check conservatively as present.
 * The tests run against the scripted `AndroidKeyStore` and assert the recorded calls.
 */
class KeystoreMasterKeyDeletionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var scriptedProvider: Provider
    private lateinit var provider: AndroidKeystoreSecretKeyProvider

    @Before
    fun installScriptedKeyStore() {
        ScriptedAndroidKeyStore.reset()
        scriptedProvider = ScriptedAndroidKeyStore.register()
        provider = AndroidKeystoreSecretKeyProvider(object : ContextWrapper(null) {})
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @After
    fun removeScriptedKeyStore() {
        ScriptedAndroidKeyStore.unregister(scriptedProvider)
        ScriptedAndroidKeyStore.reset()
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun rsaKey(): PrivateKey =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private

    @Test
    fun deleteKeyDeletesBothAliasesEvenWhenContainsAliasFalseNegative() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        ScriptedAndroidKeyStore.addKey(primary, newAesKey())
        ScriptedAndroidKeyStore.addKey(rotation, newAesKey())
        ScriptedAndroidKeyStore.containsAliasOverrides[primary] = false
        ScriptedAndroidKeyStore.containsAliasOverrides[rotation] = false

        val deleted = provider.deleteKey()

        assertTrue("both aliases are provably deleted even when containsAlias lies", deleted)
        assertEquals(
            "deleteKey must attempt deleteEntry for both aliases without consulting containsAlias",
            listOf(primary, rotation),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
        assertTrue("both keys must be removed from the keystore", ScriptedAndroidKeyStore.keys.isEmpty())
        assertEquals(
            "each alias must be verified through getKey",
            listOf(primary, rotation),
            ScriptedAndroidKeyStore.getKeyCalls
        )
        assertTrue(
            "deleteKey must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun deleteKeyReturnsFalseWhenDeleteEntryThrowsAndGetKeyIsNullOnOldApis() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        ScriptedAndroidKeyStore.deleteEntryFailure = ProviderException("delete failed")
        ScriptedAndroidKeyStore.deleteEntryFailuresRemaining = -1

        val deleted = provider.deleteKey()

        assertFalse(
            "a throwing deleteEntry with a null getKey check proves nothing on API <= 30",
            deleted
        )
        assertEquals(
            "both aliases must still be attempted without short-circuiting",
            listOf(primary, rotation),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
        assertEquals(
            "both aliases must be verified through getKey",
            listOf(primary, rotation),
            ScriptedAndroidKeyStore.getKeyCalls
        )
        assertTrue(
            "deleteKey must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun deleteKeyReturnsFalseWhenGetKeyStillReturnsKeyAfterDelete() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        val aes0 = newAesKey()
        ScriptedAndroidKeyStore.addKey(primary, aes0)
        ScriptedAndroidKeyStore.deleteEntryRemovesKey = false
        ScriptedAndroidKeyStore.containsAliasOverrides[primary] = false

        val deleted = provider.deleteKey()

        assertFalse("a getKey that still returns a key never proves deletion", deleted)
        assertEquals(
            "both aliases must still be attempted",
            listOf(primary, rotation),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
        assertSame(
            "the surviving key must still be the original object",
            aes0,
            ScriptedAndroidKeyStore.keys[primary]
        )
        assertEquals(
            "both aliases must be verified through getKey",
            listOf(primary, rotation),
            ScriptedAndroidKeyStore.getKeyCalls
        )
    }

    @Test
    fun deleteKeyForGenerationOnlyTargetsItsOwnAliasAndIgnoresContainsAlias() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        val aes0 = newAesKey()
        val aes1 = newAesKey()
        ScriptedAndroidKeyStore.addKey(primary, aes0)
        ScriptedAndroidKeyStore.addKey(rotation, aes1)
        ScriptedAndroidKeyStore.containsAliasOverrides[rotation] = false

        val deleted = provider.deleteKeyForGeneration(1)

        assertTrue("generation 1's alias is deleted even when containsAlias lies", deleted)
        assertEquals(
            "only the generation-1 alias may be deleted",
            listOf(rotation),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
        assertSame(
            "the gen-0 alias must be untouched",
            aes0,
            ScriptedAndroidKeyStore.keys[primary]
        )
        assertNull("the gen-1 alias must be gone", ScriptedAndroidKeyStore.keys[rotation])
        assertEquals(
            "only the generation-1 alias is verified",
            listOf(rotation),
            ScriptedAndroidKeyStore.getKeyCalls
        )
        assertTrue(
            "deleteKeyForGeneration must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun deleteKeyForGenerationReturnsFalseWhenDeleteThrowsAndGetKeyNullOnOldApis() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        ScriptedAndroidKeyStore.deleteEntryFailure = ProviderException("delete failed")
        ScriptedAndroidKeyStore.deleteEntryFailuresRemaining = -1

        val deleted = provider.deleteKeyForGeneration(0)

        assertFalse(
            "a throwing deleteEntry with a null getKey check proves nothing on API <= 30",
            deleted
        )
        assertEquals(
            "the gen-0 alias deleteEntry must still be attempted",
            listOf(primary),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
        assertEquals(
            "the gen-0 alias must be verified through getKey",
            listOf(primary),
            ScriptedAndroidKeyStore.getKeyCalls
        )
        assertTrue(
            "deleteKeyForGeneration must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun containsKeyIsTrueForNonAesEntriesEvenWhenContainsAliasIsFalse() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        ScriptedAndroidKeyStore.addKey(primary, rsaKey())
        ScriptedAndroidKeyStore.containsAliasOverrides[primary] = false

        assertTrue(
            "containsKey must treat any getKey entry, including a non-AES key, as present",
            provider.containsKey()
        )
        assertTrue(
            "containsKeyForGeneration(0) must see the primary alias entry",
            provider.containsKeyForGeneration(0)
        )
        assertFalse(
            "containsKeyForGeneration(1) must be false when the rotation alias has no key",
            provider.containsKeyForGeneration(1)
        )
        assertTrue(
            "containsKey* must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun containsKeyTreatsGetKeyFailureAsPresentAndRecords() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        ScriptedAndroidKeyStore.addKey(primary, newAesKey())
        ScriptedAndroidKeyStore.containsAliasOverrides[primary] = false
        ScriptedAndroidKeyStore.getKeyFailure = ProviderException("busy")
        ScriptedAndroidKeyStore.getKeyFailuresRemaining = -1

        assertTrue(
            "a getKey failure must conservatively report the key as present",
            provider.containsKey()
        )
        assertTrue(
            "a getKey failure must conservatively report gen 0 as present",
            provider.containsKeyForGeneration(0)
        )
        assertTrue(
            "a getKey failure must conservatively report gen 1 as present",
            provider.containsKeyForGeneration(1)
        )
        assertTrue(
            "containsKey* must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
        assertTrue(
            "a getKey failure during a presence check must be recorded as " +
                "secret_container_master_key_check: ${SafeCrashRecorder.getRecentNonFatals()}",
            SafeCrashRecorder.getRecentNonFatals().any { it.contains("[secret_container_master_key_check]") }
        )
    }

    @Test
    fun containsKeyReturnsFalseOnlyWhenBothGetKeysAreNull() {
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        ScriptedAndroidKeyStore.containsAliasOverrides[primary] = true
        ScriptedAndroidKeyStore.containsAliasOverrides[rotation] = true

        assertFalse(
            "containsAlias false positives must not make containsKey report a key",
            provider.containsKey()
        )
        assertFalse(
            "containsKeyForGeneration(0) must rely on getKey",
            provider.containsKeyForGeneration(0)
        )
        assertFalse(
            "containsKeyForGeneration(1) must rely on getKey",
            provider.containsKeyForGeneration(1)
        )
        assertEquals(
            "each presence check must verify through getKey for its alias",
            listOf(primary, rotation, primary, rotation),
            ScriptedAndroidKeyStore.getKeyCalls
        )
        assertTrue(
            "containsKey* must not call containsAlias",
            ScriptedAndroidKeyStore.containsAliasCalls.isEmpty()
        )
    }

    @Test
    fun destroySecretContainerWithContainsAliasFalseNegativeActuallyDeletesMasterKeys() {
        val file = newSecretContainerFile(tempFolder.newFolder("destroy_false_negative"))
        file.writeText("existing container")
        val storage = AtomicFileContainerStorage(file)
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        ScriptedAndroidKeyStore.addKey(primary, newAesKey())
        ScriptedAndroidKeyStore.addKey(rotation, newAesKey())
        ScriptedAndroidKeyStore.containsAliasOverrides[primary] = false
        ScriptedAndroidKeyStore.containsAliasOverrides[rotation] = false

        val destruction = destroySecretContainer(storage, provider)

        assertTrue("the container file must be deleted", destruction.filesGone)
        assertTrue("the master keys must be proven deleted", destruction.keyDeleted)
        assertTrue(
            "both master key entries must actually be removed",
            ScriptedAndroidKeyStore.keys.isEmpty()
        )
        assertEquals(
            "both aliases must be attempted directly without containsAlias",
            listOf(primary, rotation),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
        assertTrue(
            "a destroyed container must report secrets gone",
            destruction.secretsGone
        )
        assertFalse(
            "the key provider must report no remaining master key",
            provider.containsKey()
        )
    }

    @Test
    fun destroySecretContainerReportsKeyDeletedFalseWhenDeleteThrowsOnOldApis() {
        val file = newSecretContainerFile(tempFolder.newFolder("destroy_delete_throws"))
        file.writeText("existing container")
        val storage = AtomicFileContainerStorage(file)
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        ScriptedAndroidKeyStore.deleteEntryFailure = ProviderException("delete failed")
        ScriptedAndroidKeyStore.deleteEntryFailuresRemaining = -1

        val destruction = destroySecretContainer(storage, provider)

        assertTrue("the container file must be deleted", destruction.filesGone)
        assertFalse(
            "a throwing deleteEntry with a null getKey check must not claim the key is deleted on API <= 30",
            destruction.keyDeleted
        )
        assertFalse(
            "secrets are not gone while the key claim is unproven",
            destruction.secretsGone
        )
        assertEquals(
            "both aliases must still be attempted",
            listOf(primary, rotation),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
    }

    @Test
    fun destroySecretContainerReportsKeyDeletedFalseWhenGetKeyThrowsAfterDelete() {
        val file = newSecretContainerFile(tempFolder.newFolder("destroy_getkey_throws"))
        file.writeText("existing container")
        val storage = AtomicFileContainerStorage(file)
        val primary = ScriptedAndroidKeyStore.ALIAS_PRIMARY
        val rotation = ScriptedAndroidKeyStore.ALIAS_ROTATION
        ScriptedAndroidKeyStore.addKey(primary, newAesKey())
        ScriptedAndroidKeyStore.addKey(rotation, newAesKey())
        ScriptedAndroidKeyStore.getKeyThrowsWhenAliasAbsent = true
        ScriptedAndroidKeyStore.getKeyFailure = ProviderException("check failed")
        ScriptedAndroidKeyStore.getKeyFailuresRemaining = -1
        ScriptedAndroidKeyStore.deleteEntryRemovesKey = true

        val destruction = destroySecretContainer(storage, provider)

        assertFalse(
            "a throwing getKey check after delete must not claim the key is deleted",
            destruction.keyDeleted
        )
        assertTrue("the container file must be deleted", destruction.filesGone)
        assertEquals(
            "both aliases must still be attempted",
            listOf(primary, rotation),
            ScriptedAndroidKeyStore.deleteEntryCalls
        )
        assertTrue(
            "both key entries must be removed by the successful deleteEntry calls",
            ScriptedAndroidKeyStore.keys.isEmpty()
        )
    }

    @Test
    fun isAliasDeletionProvenTruthTable() {
        val cases: List<Pair<Triple<Boolean, Boolean?, Int>, Boolean>> = listOf(
            Triple(true, false, 0) to true,
            Triple(true, false, 25) to true,
            Triple(true, false, 30) to true,
            Triple(true, false, 31) to true,
            Triple(true, false, 32) to true,
            Triple(true, false, 35) to true,
            Triple(false, false, 0) to false,
            Triple(false, false, 25) to false,
            Triple(false, false, 30) to false,
            Triple(false, false, 31) to true,
            Triple(false, false, 32) to true,
            Triple(false, false, 35) to true,
            Triple(true, true, 0) to false,
            Triple(true, true, 30) to false,
            Triple(true, true, 31) to false,
            Triple(true, true, 35) to false,
            Triple(false, true, 0) to false,
            Triple(false, true, 30) to false,
            Triple(false, true, 31) to false,
            Triple(false, true, 35) to false,
            Triple(true, null, 0) to false,
            Triple(true, null, 30) to false,
            Triple(true, null, 31) to false,
            Triple(true, null, 35) to false,
            Triple(false, null, 0) to false,
            Triple(false, null, 30) to false,
            Triple(false, null, 31) to false
        )

        cases.forEach { (input, expected) ->
            val (deleteReturnedNormally, stillPresent, sdkInt) = input
            val actual = CredentialResilienceBridge.isAliasDeletionProven(
                deleteReturnedNormally,
                stillPresent,
                sdkInt
            )
            assertEquals(
                "isAliasDeletionProven(deleteReturnedNormally=$deleteReturnedNormally, " +
                    "stillPresent=$stillPresent, sdkInt=$sdkInt)",
                expected,
                actual
            )
        }
    }
}
