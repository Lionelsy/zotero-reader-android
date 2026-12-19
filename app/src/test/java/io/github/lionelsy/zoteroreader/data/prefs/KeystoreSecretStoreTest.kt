package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Behaviour of the Keystore-backed secret store over the real [AtomicFileContainerStorage], a
 * temporary directory and a JVM AES key provider: persistence, type mapping, fresh nonce per
 * write, write-through credential removal, observable wipe failures, atomic-write rollback with
 * no temp leftovers or plaintext, corruption classification, ResilientSecretStore integration,
 * isolation from the legacy container/alias, and StrongBox preference/fallback.
 *
 * Every production access goes through [SecretV2], which resolves the new production types at run
 * time; on the branch before the implementation every test fails naming the missing behaviour.
 */
class KeystoreSecretStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    private val key: SecretKey = newAesKey()

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun newFile(): File = File(tempFolder.newFolder(), "zotero_reader_secure_secrets_v2.bin")

    private class FakeKeyProvider(
        private val key: SecretKey,
        var insideSecureHardware: Boolean = true,
        var strongBoxBacked: Boolean = true,
        var deletionSucceeds: Boolean = true
    ) {
        var loadCalls = 0
        var deleteCalls = 0
        var containsCalls = 0
        var keyPresent = true

        val proxy: Any = SecretV2.keyProvider(
            loadOrCreateKey = {
                loadCalls++
                key
            },
            deleteKey = {
                deleteCalls++
                if (deletionSucceeds) {
                    keyPresent = false
                    true
                } else {
                    false
                }
            },
            containsKey = {
                containsCalls++
                keyPresent
            },
            hardwareStatus = { SecretV2.hardwareStatus(insideSecureHardware, strongBoxBacked) }
        )
    }

    private inner class RotatingKeyProvider(initialKey: SecretKey) {
        var currentKey: SecretKey = initialKey
        var keyPresent: Boolean = true
        var loadCalls = 0
        var deleteCalls = 0
        var containsCalls = 0

        val proxy: Any = SecretV2.keyProvider(
            loadOrCreateKey = {
                loadCalls++
                if (!keyPresent) {
                    currentKey = newAesKey()
                    keyPresent = true
                }
                currentKey
            },
            deleteKey = {
                deleteCalls++
                keyPresent = false
                true
            },
            containsKey = {
                containsCalls++
                keyPresent
            },
            hardwareStatus = { SecretV2.hardwareStatus(true, false) },
            loadExistingKey = { if (keyPresent) currentKey else null }
        )
    }

    private class ControllableFileOps {
        @Volatile
        var failWrites: Boolean = false

        @Volatile
        var failWriteTemp: Boolean = false

        @Volatile
        var failMove: Boolean = false

        @Volatile
        var partialWriteBeforeTempFailure: Boolean = false

        val ops: Any = SecretV2.fileOps(
            writeTemp = { temp, bytes ->
                if (failWrites || failWriteTemp) {
                    if (partialWriteBeforeTempFailure) {
                        temp.writeBytes(bytes.copyOf(minOf(bytes.size, 5)))
                    }
                    throw IOException("simulated temp write failure")
                }
                FileOutputStream(temp).use { output ->
                    output.write(bytes)
                    output.flush()
                    output.fd.sync()
                }
            },
            moveAtomically = { temp, target ->
                if (failWrites || failMove) throw IOException("simulated atomic move failure")
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        )
    }

    private fun newStore(file: File, provider: FakeKeyProvider = FakeKeyProvider(key)): SecretStore =
        SecretV2.store(SecretV2.atomicStorage(file), provider.proxy, strings)

    private fun newStoreWithOps(
        file: File,
        provider: FakeKeyProvider,
        ops: ControllableFileOps
    ): SecretStore = SecretV2.store(
        SecretV2.atomicStorage(file, SecretV2.defaultTempFile(file), ops.ops),
        provider.proxy,
        strings
    )

    private fun expectThrows(block: () -> Unit): Throwable {
        try {
            block()
        } catch (error: Throwable) {
            return error
        }
        throw AssertionError("Expected an exception")
    }

    private fun containsBytes(haystack: ByteArray, text: String): Boolean {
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

    private fun assertNoPlaintext(bytes: ByteArray, vararg secrets: String) {
        secrets.forEach { secret ->
            assertFalse("leaked plaintext $secret in container bytes", containsBytes(bytes, secret))
        }
    }

    private fun assertNoPlaintext(text: String?, vararg secrets: String) {
        val rendered = text ?: return
        secrets.forEach { secret ->
            assertFalse("leaked plaintext $secret in $rendered", rendered.contains(secret))
        }
    }

    private fun headerNonce(bytes: ByteArray): ByteArray = bytes.copyOfRange(5, 17)

    // ---- empty store / flags / CRUD ----

    @Test
    fun emptyStoreReadsDefaultsAndForwardsHardwareFlags() {
        val file = newFile()
        val provider = FakeKeyProvider(key, insideSecureHardware = true, strongBoxBacked = false)
        val store = newStore(file, provider)

        assertTrue("the store persists to the encrypted container", store.isHardwareBackedPersistent)
        assertTrue("insideSecureHardware must be forwarded", store.isInsideSecureHardware)
        assertFalse("strongBoxBacked must be forwarded", store.isStrongBoxBacked)
        assertNull(store.runtimeFailureError)
        assertNull(store.getString("missing"))
        assertEquals(42L, store.getLong("missing", 42L))
        assertFalse("reading an empty store must not create a container", file.exists())

        val otherProvider = FakeKeyProvider(key, insideSecureHardware = false, strongBoxBacked = true)
        val otherStore = newStore(file, otherProvider)
        assertTrue(otherStore.isHardwareBackedPersistent)
        assertFalse("insideSecureHardware must be forwarded", otherStore.isInsideSecureHardware)
        assertTrue("strongBoxBacked must be forwarded", otherStore.isStrongBoxBacked)
    }

    @Test
    fun putGetOverwriteTypeSwitchRemoveAndReopenPersist() {
        val file = newFile()
        val first = newStore(file)
        first.putString("api_key", "秘密🔑 value")
        first.putString("empty_value", "")
        first.putLong("expires_at", -1_234_567_890_123L)
        first.putLong("max_long", Long.MAX_VALUE)

        assertEquals("秘密🔑 value", first.getString("api_key"))
        assertEquals("", first.getString("empty_value"))
        assertEquals(-1_234_567_890_123L, first.getLong("expires_at", 0L))
        assertEquals(Long.MAX_VALUE, first.getLong("max_long", 0L))
        assertNull("a long entry must read as a null string", first.getString("expires_at"))
        assertEquals("a text entry must fall back to the long default", 77L, first.getLong("api_key", 77L))

        first.putString("temp_string", "delete-me")
        first.putString("temp_string", null)
        assertNull("putString(null) must delete the key", first.getString("temp_string"))

        first.putString("typed", "as-text")
        assertEquals("as-text", first.getString("typed"))
        assertEquals(5L, first.getLong("typed", 5L))
        first.putLong("typed", 99L)
        assertNull(first.getString("typed"))
        assertEquals(99L, first.getLong("typed", 5L))
        first.putString("typed", "back-to-text")
        assertEquals("back-to-text", first.getString("typed"))
        assertEquals(5L, first.getLong("typed", 5L))

        first.putString("remove_string", "gone")
        first.putLong("remove_long", 12L)
        first.removeKeys("remove_string", "remove_long", "not_there")
        assertNull(first.getString("remove_string"))
        assertEquals(0L, first.getLong("remove_long", 0L))
        assertEquals(Long.MAX_VALUE, first.getLong("max_long", 0L))

        val reopened = newStore(file)
        assertEquals("秘密🔑 value", reopened.getString("api_key"))
        assertEquals("", reopened.getString("empty_value"))
        assertEquals(-1_234_567_890_123L, reopened.getLong("expires_at", 0L))
        assertEquals(Long.MAX_VALUE, reopened.getLong("max_long", 0L))
        assertEquals("back-to-text", reopened.getString("typed"))
        assertNull(reopened.getString("temp_string"))
        assertNull(reopened.getString("remove_string"))
        assertEquals(0L, reopened.getLong("remove_long", 0L))

        assertTrue(file.exists())
        val raw = file.readBytes()
        assertNoPlaintext(
            raw,
            "api_key",
            "秘密🔑 value",
            "expires_at",
            "max_long",
            "back-to-text",
            "-1234567890123",
            "9223372036854775807"
        )
    }

    @Test
    fun everyWriteUsesFreshNonceEvenForSameKeyAndValue() {
        val file = newFile()
        val store = newStore(file)
        store.putString("same_key", "same_value")
        val firstBytes = file.readBytes()
        store.putString("same_key", "same_value")
        val secondBytes = file.readBytes()
        store.putLong("a_long", 5L)
        val thirdBytes = file.readBytes()

        val nonces = listOf(firstBytes, secondBytes, thirdBytes).map { headerNonce(it) }
        nonces.forEach { assertEquals("each header nonce must be 12 bytes", 12, it.size) }
        assertFalse("the same value must be sealed with a fresh nonce", nonces[0].contentEquals(nonces[1]))
        assertFalse("each write must use a fresh nonce", nonces[1].contentEquals(nonces[2]))
        assertFalse("each write must use a fresh nonce", nonces[0].contentEquals(nonces[2]))
        assertFalse("ciphertext must change with the nonce", firstBytes.contentEquals(secondBytes))
    }

    // ---- removeCredentials ----

    @Test
    fun removeCredentialsWritesThroughAndPersists() {
        val file = newFile()
        val store = newStore(file)
        store.putString("credential_token", "secret-token-value")
        store.putString("other_credential", "keep-me-value")

        assertEquals(CredentialRemoval.PERSISTED, store.removeCredentials("credential_token"))
        assertNull(store.getString("credential_token"))
        assertEquals("keep-me-value", store.getString("other_credential"))

        val reopened = newStore(file)
        assertNull(reopened.getString("credential_token"))
        assertEquals("keep-me-value", reopened.getString("other_credential"))

        val beforeFailure = file.readBytes()
        val ops = ControllableFileOps().apply { failWrites = true }
        val failingStore = newStoreWithOps(file, FakeKeyProvider(key), ops)

        val thrown = expectThrows { failingStore.removeCredentials("other_credential") }
        assertTrue("a refused removal must throw IOException: $thrown", thrown is IOException)
        assertNoPlaintext(thrown.toString(), "keep-me-value", "secret-token-value", "other_credential", "credential_token")
        assertArrayEquals("the old container must stay byte-identical", beforeFailure, file.readBytes())
        assertFalse("no temp file may remain", SecretV2.defaultTempFile(file).exists())

        assertEquals("the old container must stay readable", "keep-me-value", store.getString("other_credential"))
        assertNoPlaintext(file.readBytes(), "keep-me-value", "secret-token-value")
        assertEquals(
            "keep-me-value",
            newStore(file).getString("other_credential")
        )
    }

    // ---- clearAll / wipeAllSecrets ----

    @Test
    fun clearAllEmptiesContainerAndReportsWipeFailureWithoutLeaking() {
        val file = newFile()
        val store = newStore(file)
        store.putString("clear_key", "TOP-SECRET-CLEAR-VALUE")
        store.putLong("clear_long", 123456789L)

        store.clearAll()
        val reopened = newStore(file)
        assertNull(reopened.getString("clear_key"))
        assertEquals(0L, reopened.getLong("clear_long", 0L))
        reopened.putString("after_clear", "still-works")
        assertEquals("still-works", reopened.getString("after_clear"))

        val failFile = newFile()
        val seed = newStore(failFile)
        seed.putString("secret_clear_key", "TOP-SECRET-FAIL-VALUE")
        val beforeFailure = failFile.readBytes()
        val ops = ControllableFileOps().apply { failWrites = true }
        val failingStore = newStoreWithOps(failFile, FakeKeyProvider(key), ops)

        val thrown = expectThrows { failingStore.clearAll() }
        assertTrue("a failed clearAll must throw IOException: $thrown", thrown is IOException)
        assertNoPlaintext(thrown.toString(), "TOP-SECRET-FAIL-VALUE", "secret_clear_key")
        assertArrayEquals("a failed clearAll must keep the old container", beforeFailure, failFile.readBytes())

        val wipe = failingStore.wipeAllSecrets()
        assertFalse(wipe.isSuccess)
        assertFalse(wipe.memoryCleared)
        assertFalse(wipe.diskCleared)
        val expected = strings.format(R.string.settings_secret_container_clear_failed, thrown.javaClass.simpleName)
        assertEquals("wipe failure must use the existing resource wording", expected, wipe.failure)
        assertNoPlaintext(wipe.failure, "TOP-SECRET-FAIL-VALUE", "secret_clear_key")
        assertEquals("TOP-SECRET-FAIL-VALUE", seed.getString("secret_clear_key"))
    }

    // ---- atomic write failure ----

    @Test
    fun atomicWriteFailureKeepsOldContainerAndLeavesNoTempOrPlaintext() {
        for (failureMode in listOf("temp-write", "move")) {
            val file = newFile()
            val seed = newStore(file)
            seed.putString("OLD_KEY", "OLD-SECRET")
            val oldBytes = file.readBytes()
            assertTrue(file.exists())

            val ops = ControllableFileOps()
            if (failureMode == "temp-write") {
                ops.failWriteTemp = true
                ops.partialWriteBeforeTempFailure = true
            } else {
                ops.failMove = true
            }
            val failingStore = newStoreWithOps(file, FakeKeyProvider(key), ops)

            val thrown = expectThrows { failingStore.putString("NEW_KEY", "NEW-SECRET") }
            assertTrue("$failureMode must fail with IOException: $thrown", thrown is IOException)
            assertNoPlaintext(thrown.toString(), "NEW-SECRET", "NEW_KEY", "OLD-SECRET", "OLD_KEY")

            assertArrayEquals("$failureMode must keep the old container byte-identical", oldBytes, file.readBytes())
            assertEquals(
                "$failureMode must not leave a temp file",
                setOf(file.name),
                file.parentFile!!.listFiles()!!.map { it.name }.toSet()
            )
            assertFalse(SecretV2.defaultTempFile(file).exists())

            val reopened = newStore(file)
            assertEquals("OLD-SECRET", reopened.getString("OLD_KEY"))
            assertNull(reopened.getString("NEW_KEY"))
            assertNoPlaintext(file.readBytes(), "NEW-SECRET", "NEW_KEY", "OLD-SECRET", "OLD_KEY")
        }

        for (failureMode in listOf("temp-write", "move")) {
            val file = newFile()
            val ops = ControllableFileOps()
            if (failureMode == "temp-write") {
                ops.failWriteTemp = true
                ops.partialWriteBeforeTempFailure = true
            } else {
                ops.failMove = true
            }
            val failingStore = newStoreWithOps(file, FakeKeyProvider(key), ops)

            val thrown = expectThrows { failingStore.putString("NEW_KEY", "NEW-SECRET") }
            assertTrue("$failureMode must fail with IOException: $thrown", thrown is IOException)
            assertFalse("$failureMode must not create the target file", file.exists())
            assertFalse("$failureMode must not leave a temp file", SecretV2.defaultTempFile(file).exists())
            assertTrue(
                "$failureMode must leave the directory empty: ${file.parentFile!!.listFiles()?.map { it.name }}",
                file.parentFile!!.listFiles()!!.size == 0
            )
            assertNoPlaintext(thrown.toString(), "NEW-SECRET", "NEW_KEY")
        }
    }

    // ---- corruption classification ----

    @Test
    fun corruptedContainerIsConfirmedCorruptAndNeverLeaksSecrets() {
        val file = newFile()
        val provider = FakeKeyProvider(key)
        val store = newStore(file, provider)
        val secretKey = "corrupt_credential_key"
        val secretValue = "TOP-SECRET-CORRUPT-VALUE"
        store.putString(secretKey, secretValue)
        val original = file.readBytes()

        val truncate = original.copyOf(10)
        val badVersion = original.copyOf().also { it[4] = 3 }
        val badTag = original.copyOf().also {
            it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte()
        }

        for (case in listOf("truncated" to truncate, "bad-version" to badVersion, "bad-tag" to badTag)) {
            file.writeBytes(case.second)

            val readFailure = expectThrows { store.getString(secretKey) }
            assertEquals(
                "${case.first}: read classification",
                SecretFailureKind.CONFIRMED_CORRUPT,
                SecretFailureClassifier.classify(readFailure)
            )
            if (case.first == "bad-tag") {
                assertTrue(
                    "${case.first} must surface AEADBadTagException: $readFailure",
                    readFailure is AEADBadTagException
                )
            } else {
                assertTrue(
                    "${case.first} must raise SecretContainerCorruptedException: $readFailure",
                    SecretV2.isCorruption(readFailure)
                )
            }
            assertNoPlaintext(readFailure.message, secretKey, secretValue)
            assertNoPlaintext(readFailure.toString(), secretKey, secretValue)

            val openFailure = expectThrows {
                SecretV2.store(SecretV2.atomicStorage(file), FakeKeyProvider(key).proxy, strings)
            }
            assertEquals(
                "${case.first}: open classification",
                SecretFailureKind.CONFIRMED_CORRUPT,
                SecretFailureClassifier.classify(openFailure)
            )
            if (case.first == "bad-tag") {
                assertTrue(
                    "${case.first} open must surface AEADBadTagException: $openFailure",
                    openFailure is AEADBadTagException
                )
            } else {
                assertTrue(
                    "${case.first} open must raise SecretContainerCorruptedException: $openFailure",
                    SecretV2.isCorruption(openFailure)
                )
            }
            assertNoPlaintext(openFailure.message, secretKey, secretValue)
            assertNoPlaintext(openFailure.toString(), secretKey, secretValue)
        }

        val failFile = newFile()
        val seeded = newStore(failFile)
        seeded.putString(secretKey, secretValue)
        val ops = ControllableFileOps().apply { failMove = true }
        val failingStore = newStoreWithOps(failFile, FakeKeyProvider(key), ops)
        val writeFailure = expectThrows { failingStore.putString("new_credential_key", "NEW-SECRET-VALUE") }
        assertTrue("a write failure must be IOException: $writeFailure", writeFailure is IOException)
        assertEquals(
            "a write failure must stay possibly transient",
            SecretFailureKind.POSSIBLY_TRANSIENT,
            SecretFailureClassifier.classify(writeFailure)
        )
        assertNoPlaintext(writeFailure.toString(), secretValue, "NEW-SECRET-VALUE")
    }

    // ---- ResilientSecretStore integration ----

    @Test
    fun resilientStoreTransientWriteFailureParksPendingAndReplaysAfterRecovery() {
        val file = newFile()
        val provider = FakeKeyProvider(key)
        val ops = ControllableFileOps()
        val storage = SecretV2.atomicStorage(file, SecretV2.defaultTempFile(file), ops.ops)
        val delegate = SecretV2.store(storage, provider.proxy, strings)
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                destroyCalls++
                SecretV2.destroySecretContainer(storage, provider.proxy)
            }
        )

        resilient.putString("old_key", "old-value")
        assertTrue(file.exists())
        assertEquals("old-value", resilient.getString("old_key"))

        ops.failWrites = true
        resilient.putString("pending_key", "pending-value")
        assertEquals(
            "a parked write must stay visible in this process",
            "pending-value",
            resilient.getString("pending_key")
        )
        assertEquals(
            "an old value must stay readable through a transient failure",
            "old-value",
            resilient.getString("old_key")
        )
        assertEquals("a transient failure must not destroy the container", 0, destroyCalls)
        assertTrue("the container file must survive a transient failure", file.exists())
        assertNoPlaintext(file.readBytes(), "pending-value", "pending_key")

        val whileFailing = newStore(file)
        assertEquals("old-value", whileFailing.getString("old_key"))
        assertNull("the pending write must not be on disk yet", whileFailing.getString("pending_key"))

        ops.failWrites = false
        assertEquals(
            "the pending write must replay once the disk recovers",
            "pending-value",
            resilient.getString("pending_key")
        )
        assertEquals("old-value", resilient.getString("old_key"))
        assertEquals(0, destroyCalls)

        val recovered = newStore(file)
        assertEquals("pending-value", recovered.getString("pending_key"))
        assertEquals("old-value", recovered.getString("old_key"))
        assertNoPlaintext(file.readBytes(), "pending-value", "pending_key", "old-value", "old_key")
    }

    @Test
    fun resilientStoreConfirmedCorruptionFallsBackToMemoryAndDestroysNewContainerOnce() {
        val file = newFile()
        val provider = FakeKeyProvider(key)
        val storage = SecretV2.atomicStorage(file)
        val delegate = SecretV2.store(storage, provider.proxy, strings)
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                destroyCalls++
                SecretV2.destroySecretContainer(storage, provider.proxy)
            }
        )
        val secretKey = "resilient_corrupt_key"
        val secretValue = "TOP-SECRET-RESILIENT-VALUE"
        resilient.putString(secretKey, secretValue)
        assertTrue(file.exists())

        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        file.writeBytes(bytes)

        assertNull(resilient.getString(secretKey))
        assertEquals("confirmed corruption must destroy the container once", 1, destroyCalls)
        assertFalse("the new container file must be deleted", file.exists())
        assertFalse("no temp file may remain", SecretV2.defaultTempFile(file).exists())
        assertFalse("the new master alias must be deleted", provider.keyPresent)
        assertEquals(1, provider.deleteCalls)
        assertFalse("the store must switch to memory-only", resilient.isHardwareBackedPersistent)
        assertFalse(resilient.isInsideSecureHardware)
        assertFalse(resilient.isStrongBoxBacked)
        val error = resilient.runtimeFailureError
        assertNotNull("the downgrade must be on the error surface", error)
        assertNoPlaintext(error, secretValue, secretKey)

        resilient.putString("memory_key", "memory-value")
        assertEquals("memory-value", resilient.getString("memory_key"))
        assertNull(resilient.getString(secretKey))
        assertFalse("memory fallback must not write a new container", file.exists())
        assertEquals("the destroy callback must not run again", 1, destroyCalls)
    }

    @Test
    fun resilientStoreFailedRemoveCredentialsDegradesAndClearsSavedCredentials() {
        val file = newFile()
        val provider = FakeKeyProvider(key)
        val ops = ControllableFileOps()
        val storage = SecretV2.atomicStorage(file, SecretV2.defaultTempFile(file), ops.ops)
        val delegate = SecretV2.store(storage, provider.proxy, strings)
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                destroyCalls++
                SecretV2.destroySecretContainer(storage, provider.proxy)
            }
        )
        resilient.putString("removed_secret_key", "TOP-SECRET-REMOVED-VALUE")
        resilient.putString("other_secret_key", "TOP-SECRET-OTHER-VALUE")
        assertTrue(file.exists())

        ops.failWrites = true
        val outcome = resilient.removeCredentials("removed_secret_key")

        assertEquals(CredentialRemoval.SAVED_CREDENTIALS_CLEARED, outcome)
        assertEquals("a refused removal must destroy the container", 1, destroyCalls)
        assertFalse("the container file must be gone", file.exists())
        assertFalse(SecretV2.defaultTempFile(file).exists())
        assertFalse("the new alias must be deleted", provider.keyPresent)
        assertFalse(resilient.isHardwareBackedPersistent)
        assertNull("the removed credential must not be readable", resilient.getString("removed_secret_key"))
        assertNull("the surviving container was destroyed too", resilient.getString("other_secret_key"))
        val error = resilient.runtimeFailureError
        assertNotNull(error)
        assertNoPlaintext(
            error,
            "TOP-SECRET-REMOVED-VALUE",
            "TOP-SECRET-OTHER-VALUE",
            "removed_secret_key",
            "other_secret_key"
        )
    }

    @Test
    fun resilientStoreSurvivingMasterKeyKeepsSavedSecretsMaySurviveWipe() {
        val file = newFile()
        val provider = FakeKeyProvider(key, deletionSucceeds = false)
        val storage = SecretV2.atomicStorage(file)
        val delegate = SecretV2.store(storage, provider.proxy, strings)
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                destroyCalls++
                SecretV2.destroySecretContainer(storage, provider.proxy)
            }
        )
        val secretKey = "persisted_secret_key"
        resilient.putString(secretKey, "TOP-SECRET-SURVIVES-VALUE")
        val bytes = file.readBytes()
        file.writeBytes(bytes.copyOf(10))

        assertNull(resilient.getString(secretKey))
        assertEquals(1, destroyCalls)
        assertTrue(
            "a master key that survived means saved secrets may come back",
            resilient.savedSecretsMaySurviveWipe
        )
        assertFalse("the file was deleted even though the key survived", file.exists())
        assertTrue(provider.keyPresent)
        assertFalse(resilient.isHardwareBackedPersistent)
    }

    // ---- isolation / no plaintext ----

    @Test
    fun newContainerPathAndAliasAreSeparatedFromLegacyStorage() {
        val noBackupDir = tempFolder.newFolder("no_backup")
        val file = SecretV2.newSecretContainerFile(noBackupDir)

        assertEquals(noBackupDir.canonicalPath, file.parentFile?.canonicalPath)
        assertEquals("zotero_reader_secure_secrets_v2.bin", file.name)
        assertEquals(
            "zotero_reader_secure_secrets_v2.bin",
            SecretV2.constantString("NEW_SECRET_CONTAINER_FILE_NAME")
        )
        assertFalse(file.name == "zotero_od_secure_secrets.xml")
        assertFalse(file.name == "${AppPreferences.SECRET_PREFS_NAME}.xml")
        assertFalse("the new container must not live under shared_prefs", file.path.contains("shared_prefs"))

        val alias = SecretV2.constantString("NEW_SECRET_KEY_ALIAS")
        assertEquals("zoteroreader_secret_master_v2", alias)
        assertFalse(
            "the new alias must not reuse the legacy master key alias",
            alias == "_androidx_security_master_key_"
        )
        assertFalse(alias.contains("androidx"))
    }

    @Test
    fun destroySecretContainerRemovesOnlyNewFileAndNewAlias() {
        val newDir = tempFolder.newFolder("new_no_backup")
        val file = SecretV2.newSecretContainerFile(newDir)
        val provider = FakeKeyProvider(key)
        val storage = SecretV2.atomicStorage(file)
        val store = SecretV2.store(storage, provider.proxy, strings)
        store.putString("new_container_secret_key", "TOP-SECRET-NEW-CONTAINER")
        assertTrue(file.exists())
        val temp = SecretV2.defaultTempFile(file)
        temp.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(temp.exists())

        val oldDir = tempFolder.newFolder("legacy_shared_prefs")
        val oldFile = File(oldDir, "zotero_od_secure_secrets.xml").apply { writeText("<map/>") }
        val oldAliasProvider = FakeKeyProvider(newAesKey())
        val oldKeyStillPresent = oldAliasProvider.keyPresent

        val destruction = SecretV2.destroySecretContainer(storage, provider.proxy)

        assertTrue("filesGone must be true", destruction.filesGone)
        assertTrue("keyDeleted must be true", destruction.keyDeleted)
        assertTrue("secretsGone must be true", destruction.secretsGone)
        assertFalse("the new container must be deleted", file.exists())
        assertFalse("the new temp file must be deleted", temp.exists())
        assertFalse("the new alias must be deleted", provider.keyPresent)
        assertEquals(1, provider.deleteCalls)
        assertEquals("the legacy alias fake must be untouched", 0, oldAliasProvider.deleteCalls)
        assertEquals("the legacy alias fake state must be untouched", oldKeyStillPresent, oldAliasProvider.keyPresent)
        assertTrue("the legacy file must be untouched", oldFile.exists())
        assertEquals("<map/>", oldFile.readText())
    }

    // ---- StrongBox policy ----

    @Test
    fun strongBoxPolicyRequestsStrongBoxAndFallsBackOnProviderFailure() {
        val strongBoxKey = newAesKey()
        val regularKey = newAesKey()

        val firstCalls = mutableListOf<Boolean>()
        val first = SecretV2.strongBoxCreateKey(supportsStrongBox = true) { request ->
            firstCalls += request
            strongBoxKey
        }
        assertSame(strongBoxKey, first)
        assertEquals(
            "StrongBox must be requested first and only once when it succeeds",
            listOf(true),
            firstCalls
        )

        val fallbackCalls = mutableListOf<Boolean>()
        val fallback = SecretV2.strongBoxCreateKey(supportsStrongBox = true) { request ->
            fallbackCalls += request
            if (request) throw ProviderException("StrongBox unavailable")
            regularKey
        }
        assertSame(regularKey, fallback)
        assertEquals(
            "a StrongBox failure must fall back to the regular Keystore",
            listOf(true, false),
            fallbackCalls
        )

        val noStrongBoxCalls = mutableListOf<Boolean>()
        val regular = SecretV2.strongBoxCreateKey(supportsStrongBox = false) { request ->
            noStrongBoxCalls += request
            if (request) throw AssertionError("StrongBox must not be requested")
            regularKey
        }
        assertSame(regularKey, regular)
        assertEquals(
            "without StrongBox support only the regular Keystore is requested",
            listOf(false),
            noStrongBoxCalls
        )

        val secretKeyName = "zotero_api_key"
        val secretValue = "TOP-SECRET-VALUE"
        val firstError = ProviderException("StrongBox unavailable")
        val secondError = ProviderException("regular Keystore unavailable")
        val failures = mutableListOf<Boolean>()
        val thrown = expectThrows {
            SecretV2.strongBoxCreateKey(supportsStrongBox = true) { request ->
                failures += request
                if (request) throw firstError else throw secondError
            }
        }
        assertSame("both failing must throw the last failure", secondError, thrown)
        assertEquals(listOf(true, false), failures)
        assertNoPlaintext(thrown.toString(), secretKeyName, secretValue)
    }

    // ---- master key rotation against old container snapshots ----

    private fun assertOldSnapshotCannotBeReplayed(
        operation: String,
        afterRemoval: (SecretStore) -> Unit = {}
    ) {
        val file = newFile()
        val provider = RotatingKeyProvider(newAesKey())
        val store = SecretV2.store(SecretV2.atomicStorage(file), provider.proxy, strings)
        store.putString("credential_key", "OLD-SECRET-VALUE")
        store.putString("other_key", "OTHER-SECRET-VALUE")
        val oldBytes = file.readBytes()
        val oldKey = provider.currentKey

        when (operation) {
            "removeCredentials" -> assertEquals(
                CredentialRemoval.PERSISTED,
                store.removeCredentials("credential_key")
            )
            "clearAll" -> store.clearAll()
            else -> throw AssertionError("unknown operation $operation")
        }
        afterRemoval(store)

        assertTrue("$operation must delete the old master key", provider.deleteCalls >= 1)
        assertFalse("$operation must replace the master key material", provider.currentKey === oldKey)
        assertFalse(
            "$operation must reseal the container with the new key",
            oldBytes.contentEquals(file.readBytes())
        )

        file.writeBytes(oldBytes)
        val replayError = expectThrows { store.getString("credential_key") }
        assertTrue(
            "$operation: replaying an old snapshot must fail authentication: $replayError",
            replayError is AEADBadTagException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(replayError))
        assertNoPlaintext(replayError.toString(), "OLD-SECRET-VALUE", "credential_key")

        val reopenError = expectThrows {
            SecretV2.store(SecretV2.atomicStorage(file), provider.proxy, strings)
        }
        assertTrue(
            "$operation: reopening a replayed old snapshot must fail authentication: $reopenError",
            reopenError is AEADBadTagException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(reopenError))
    }

    @Test
    fun removeCredentialsRotatesMasterKeySoOldSnapshotCannotBeReplayed() {
        assertOldSnapshotCannotBeReplayed("removeCredentials") { store ->
            assertNull(store.getString("credential_key"))
            assertEquals("OTHER-SECRET-VALUE", store.getString("other_key"))
        }
    }

    @Test
    fun clearAllRotatesMasterKeySoOldSnapshotCannotBeReplayed() {
        assertOldSnapshotCannotBeReplayed("clearAll") { store ->
            assertNull(store.getString("credential_key"))
            assertNull(store.getString("other_key"))
        }
    }

    // Regression: the first persist fails before rotation on the previous implementation too;
    // the rotation path must still keep the old bytes and the key alias intact.
    @Test
    fun failedFirstPersistDuringRemovalOrClearKeepsOldBytesAndKeyIntact() {
        for (operation in listOf("removeCredentials", "clearAll")) {
            val file = newFile()
            val provider = RotatingKeyProvider(newAesKey())
            val seed = SecretV2.store(SecretV2.atomicStorage(file), provider.proxy, strings)
            seed.putString("credential_key", "OLD-SECRET-VALUE")
            val oldBytes = file.readBytes()
            val oldKey = provider.currentKey
            val deleteCallsBefore = provider.deleteCalls
            val ops = ControllableFileOps().apply { failWrites = true }
            val failingStore = SecretV2.store(
                SecretV2.atomicStorage(file, SecretV2.defaultTempFile(file), ops.ops),
                provider.proxy,
                strings
            )

            val thrown = expectThrows {
                if (operation == "removeCredentials") {
                    failingStore.removeCredentials("credential_key")
                } else {
                    failingStore.clearAll()
                }
            }

            assertTrue("$operation must throw IOException on the failed persist: $thrown", thrown is IOException)
            assertNoPlaintext(thrown.toString(), "OLD-SECRET-VALUE", "credential_key")
            assertArrayEquals("$operation must keep the old container byte-identical", oldBytes, file.readBytes())
            assertEquals(
                "$operation must not delete the master key before the first persist succeeds",
                deleteCallsBefore,
                provider.deleteCalls
            )
            assertSame("$operation must keep the current master key", oldKey, provider.currentKey)
            assertTrue("$operation must keep the key alias present", provider.keyPresent)
            assertFalse("$operation must not leave a temp file", SecretV2.defaultTempFile(file).exists())
            assertEquals("OLD-SECRET-VALUE", seed.getString("credential_key"))
        }
    }
}
