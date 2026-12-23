package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Behaviour of crash-safe master-key rotation over two Keystore key generations: the new
 * generation key is created separately, the new container is written and verified before the old
 * generation key is deleted, and any failure or crash point preserves the retained credentials.
 */
class SecretKeyRotationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private class FailableFileOps {
        @Volatile
        var failWrites: Boolean = false

        val ops: ContainerFileOps = object : ContainerFileOps {
            override fun writeTemp(temp: File, bytes: ByteArray) {
                if (failWrites) throw IOException("simulated temp write failure")
                FileOutputStream(temp).use { output ->
                    output.write(bytes)
                    output.flush()
                    output.fd.sync()
                }
            }

            override fun moveAtomically(temp: File, target: File) {
                if (failWrites) throw IOException("simulated move failure")
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        }
    }

    private class FlakyReadStorage(private val delegate: SecretContainerStorage) : SecretContainerStorage {
        @Volatile
        var failReadsAfterNextWrite: Int = 0

        @Volatile
        var failWritesAfterNextWrite: Boolean = false

        @Volatile
        var failDelete: Boolean = false

        @Volatile
        var returnNullOnNextRead: Boolean = false

        @Volatile
        private var readsToFail: Int = 0

        @Volatile
        private var writeFailureArmed: Boolean = false

        override fun exists(): Boolean = delegate.exists()

        override fun read(): ByteArray? {
            if (returnNullOnNextRead) {
                returnNullOnNextRead = false
                return null
            }
            if (readsToFail > 0) {
                readsToFail--
                throw IOException("simulated readback failure")
            }
            return delegate.read()
        }

        override fun writeAtomically(bytes: ByteArray) {
            if (writeFailureArmed) {
                throw IOException("simulated rollback write failure")
            }
            delegate.writeAtomically(bytes)
            if (failReadsAfterNextWrite > 0) {
                readsToFail = failReadsAfterNextWrite
                failReadsAfterNextWrite = 0
            }
            if (failWritesAfterNextWrite) {
                writeFailureArmed = true
            }
        }

        override fun delete(): Boolean = if (failDelete) false else delegate.delete()

        /** Resets the sticky rollback write failure so a later rotation can write normally. */
        fun clearWriteFailure() {
            writeFailureArmed = false
            failWritesAfterNextWrite = false
        }
    }

    private class GenerationTestKeyProvider : GenerationSecretKeyProvider {
        private val slots = arrayOfNulls<SecretKey>(2)

        var deleteFailure: (Int) -> Boolean = { false }
        var deleteThrows: (Int) -> Boolean = { false }
        var createFailure: Throwable? = null
        val deletedGenerations = mutableListOf<Int>()
        var hardwareStatusCalls = 0
        var createCalls: Int = 0
        val createdGenerations = mutableListOf<Int>()
        val loadExistingGenerations = mutableListOf<Int>()
        var loadOrCreateKeyForGenerationCalls: Int = 0
        var containsKeyForGenerationCalls: Int = 0
        var deleteKeyForGenerationCalls: Int = 0

        fun resetCounts() {
            createCalls = 0
            createdGenerations.clear()
            loadExistingGenerations.clear()
            loadOrCreateKeyForGenerationCalls = 0
            containsKeyForGenerationCalls = 0
            deleteKeyForGenerationCalls = 0
        }

        fun keyFor(generation: Int): SecretKey? = slots[generation % 2]

        fun hasKey(generation: Int): Boolean = slots[generation % 2] != null

        fun installKey(generation: Int, key: SecretKey) {
            slots[generation % 2] = key
        }

        override fun createKeyForGeneration(generation: Int): SecretKey {
            createFailure?.let { throw it }
            val created = newAesKey()
            slots[generation % 2] = created
            createCalls++
            createdGenerations += generation
            return created
        }

        override fun loadOrCreateKeyForGeneration(generation: Int): SecretKey {
            loadOrCreateKeyForGenerationCalls++
            return loadExistingKeyForGeneration(generation) ?: createKeyForGeneration(generation)
        }

        override fun loadExistingKeyForGeneration(generation: Int): SecretKey? {
            loadExistingGenerations += generation
            return slots[generation % 2]
        }

        override fun deleteKeyForGeneration(generation: Int): Boolean {
            deletedGenerations += generation
            deleteKeyForGenerationCalls++
            if (deleteThrows(generation)) throw ProviderException("simulated key deletion throw")
            if (deleteFailure(generation)) return false
            slots[generation % 2] = null
            return true
        }

        override fun containsKeyForGeneration(generation: Int): Boolean {
            containsKeyForGenerationCalls++
            return slots[generation % 2] != null
        }

        override fun loadOrCreateKey(): SecretKey = loadOrCreateKeyForGeneration(0)

        override fun loadExistingKey(): SecretKey? = loadExistingKeyForGeneration(0)

        override fun deleteKey(): Boolean {
            slots[0] = null
            slots[1] = null
            return true
        }

        override fun containsKey(): Boolean = slots.any { it != null }

        override fun hardwareStatus(): SecretKeyHardwareStatus =
            hardwareStatusForGeneration(0)

        override fun hardwareStatusForGeneration(generation: Int): SecretKeyHardwareStatus {
            hardwareStatusCalls++
            return if (generation % 2 == 0) {
                SecretKeyHardwareStatus(insideSecureHardware = true, strongBoxBacked = true)
            } else {
                SecretKeyHardwareStatus(insideSecureHardware = true, strongBoxBacked = false)
            }
        }

        private fun newAesKey(): SecretKey =
            KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }

    private fun newFile(): File =
        File(tempFolder.newFolder(), "zotero_reader_secure_secrets_v2.bin")

    private fun newStore(file: File, provider: GenerationSecretKeyProvider): KeystoreSecretStore =
        KeystoreSecretStore(
            storage = AtomicFileContainerStorage(file),
            keyProvider = provider,
            strings = strings
        )

    private fun newStore(
        file: File,
        provider: GenerationSecretKeyProvider,
        ops: ContainerFileOps
    ): KeystoreSecretStore = KeystoreSecretStore(
        storage = AtomicFileContainerStorage(
            file,
            File(file.parentFile, file.name + ".tmp"),
            ops
        ),
        keyProvider = provider,
        strings = strings
    )

    private fun newStore(
        storage: SecretContainerStorage,
        provider: GenerationSecretKeyProvider
    ): KeystoreSecretStore = KeystoreSecretStore(
        storage = storage,
        keyProvider = provider,
        strings = strings
    )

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

    private fun seed(store: SecretStore) {
        store.putString("zotero_api_key", "TOP-SECRET-KEEP-VALUE")
        store.putString("onedrive_refresh_token", "TOP-SECRET-REMOVE-VALUE")
    }

    @Test
    fun generationRotationPersistsRetainedCredentialAndRejectsOldSnapshot() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val store = newStore(file, provider)
        seed(store)
        val oldBytes = file.readBytes()
        val oldKey = provider.keyFor(0)
        assertNotNull(oldKey)
        assertTrue(SecretContainerFormat.inspectHeader(oldBytes).versioned)

        assertEquals(
            CredentialRemoval.PERSISTED,
            store.removeCredentials("onedrive_refresh_token")
        )

        assertNull(store.getString("onedrive_refresh_token"))
        assertEquals("TOP-SECRET-KEEP-VALUE", store.getString("zotero_api_key"))
        assertFalse("the old generation key must be deleted", provider.hasKey(0))
        assertTrue("the new generation key must exist", provider.hasKey(1))
        assertFalse("rotation must replace key material", provider.keyFor(1) === oldKey)
        assertFalse("rotation must reseal the container", oldBytes.contentEquals(file.readBytes()))
        val header = SecretContainerFormat.inspectHeader(file.readBytes())
        assertTrue(header.versioned)
        assertEquals(1, header.generation)
        assertSanitized(
            String(file.readBytes(), Charsets.ISO_8859_1),
            "TOP-SECRET-KEEP-VALUE",
            "TOP-SECRET-REMOVE-VALUE",
            "zotero_api_key",
            "onedrive_refresh_token"
        )

        val reopened = newStore(file, provider)
        assertEquals("TOP-SECRET-KEEP-VALUE", reopened.getString("zotero_api_key"))
        assertNull(reopened.getString("onedrive_refresh_token"))

        file.writeBytes(oldBytes)
        val replayError = expectThrows { store.getString("zotero_api_key") }
        assertTrue(
            "replaying an old snapshot must fail authentication: $replayError",
            replayError is AEADBadTagException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(replayError))
        assertSanitized(
            replayError.toString(),
            "TOP-SECRET-KEEP-VALUE",
            "zotero_api_key"
        )

        val reopenReplayError = expectThrows { newStore(file, provider) }
        assertTrue(
            "opening a replayed old snapshot whose generation key was deleted must fail with a " +
                "plain UnrecoverableKeyException: $reopenReplayError",
            reopenReplayError is UnrecoverableKeyException
        )
        val reopenError = reopenReplayError as UnrecoverableKeyException
        assertEquals(
            "the transient unavailable-key signal must be the plain type",
            "UnrecoverableKeyException",
            reopenError.javaClass.simpleName
        )
        assertEquals(
            "the transient unavailable-key message is fixed",
            "Secret master key is unavailable",
            reopenError.message
        )
        assertEquals(
            "a missing master key must be classified as possibly transient",
            SecretFailureKind.POSSIBLY_TRANSIENT,
            SecretFailureClassifier.classify(reopenError)
        )
        assertFalse(
            "a missing master key must not be the permanent-unusable subclass",
            CredentialResilienceBridge.isPermanentlyUnusable(reopenError)
        )
    }

    @Test
    fun deleteKeyFailureAfterVerifiedWriteKeepsRetainedCredentialAndRetriesCleanup() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val delegate = newStore(file, provider)
        seed(delegate)
        val oldBytes = file.readBytes()
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                destroyCalls++
                destroySecretContainer(AtomicFileContainerStorage(file), provider)
            }
        )
        provider.deleteFailure = { true }

        val removal = resilient.removeCredentials("onedrive_refresh_token")

        assertEquals(CredentialRemoval.PERSISTED, removal)
        assertEquals("a failed old-key cleanup must not destroy the new container", 0, destroyCalls)
        assertTrue("the store must stay on the disk", resilient.isHardwareBackedPersistent)
        assertNull(resilient.runtimeFailureError)
        assertEquals("TOP-SECRET-KEEP-VALUE", resilient.getString("zotero_api_key"))
        assertNull(resilient.getString("onedrive_refresh_token"))
        assertTrue("the old generation key is still pending cleanup", provider.hasKey(0))
        assertTrue("the new generation key stays readable", provider.hasKey(1))

        provider.deleteFailure = { false }
        assertEquals("TOP-SECRET-KEEP-VALUE", resilient.getString("zotero_api_key"))
        assertFalse("the next operation finishes the old-key cleanup", provider.hasKey(0))
        assertTrue(provider.hasKey(1))
        assertEquals("TOP-SECRET-KEEP-VALUE", newStore(file, provider).getString("zotero_api_key"))

        file.writeBytes(oldBytes)
        val replayError = expectThrows { delegate.getString("zotero_api_key") }
        assertTrue(
            "an old snapshot must be rejected after cleanup: $replayError",
            replayError is AEADBadTagException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(replayError))
    }

    @Test
    fun deleteKeyExceptionAfterVerifiedWriteIsPendingCleanupWithoutDestroyingContainer() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val delegate = newStore(file, provider)
        seed(delegate)
        var destroyCalls = 0
        val resilient = ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                destroyCalls++
                destroySecretContainer(AtomicFileContainerStorage(file), provider)
            }
        )
        provider.deleteThrows = { true }

        val removal = resilient.removeCredentials("onedrive_refresh_token")

        assertEquals(CredentialRemoval.PERSISTED, removal)
        assertEquals(0, destroyCalls)
        assertTrue(resilient.isHardwareBackedPersistent)
        assertEquals("TOP-SECRET-KEEP-VALUE", resilient.getString("zotero_api_key"))
        assertNull(resilient.getString("onedrive_refresh_token"))
        assertTrue(provider.hasKey(0))
        assertTrue(provider.hasKey(1))

        provider.deleteThrows = { false }
        assertEquals("TOP-SECRET-KEEP-VALUE", resilient.getString("zotero_api_key"))
        assertFalse(provider.hasKey(0))
        assertTrue(provider.hasKey(1))
    }

    @Test
    fun crashBetweenNewContainerWriteAndOldKeyDeleteRecoversOnNextLaunch() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val store = newStore(file, provider)
        seed(store)
        val oldBytes = file.readBytes()
        provider.deleteFailure = { true }

        assertEquals(
            CredentialRemoval.PERSISTED,
            store.removeCredentials("onedrive_refresh_token")
        )
        assertTrue("old key survived the simulated crash window", provider.hasKey(0))
        assertTrue(provider.hasKey(1))

        // Next launch: the old alias is cleaned up and the retained credential is readable.
        provider.deleteFailure = { false }
        val nextLaunch = newStore(file, provider)
        assertEquals("TOP-SECRET-KEEP-VALUE", nextLaunch.getString("zotero_api_key"))
        assertNull(nextLaunch.getString("onedrive_refresh_token"))
        assertFalse("the next launch removes the old generation alias", provider.hasKey(0))
        assertTrue(provider.hasKey(1))

        file.writeBytes(oldBytes)
        val replayError = expectThrows { nextLaunch.getString("zotero_api_key") }
        assertTrue(replayError is AEADBadTagException)
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(replayError))
    }

    @Test
    fun crashAfterNewKeyCreationBeforeWriteCleansOrphanAndKeepsOldContainer() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val store = newStore(file, provider)
        seed(store)
        val oldBytes = file.readBytes()

        // Simulate a crash after the next generation key exists but before the container is written.
        provider.createKeyForGeneration(1)
        assertTrue(provider.hasKey(1))

        val nextLaunch = newStore(file, provider)

        assertEquals("TOP-SECRET-KEEP-VALUE", nextLaunch.getString("zotero_api_key"))
        assertEquals("TOP-SECRET-REMOVE-VALUE", nextLaunch.getString("onedrive_refresh_token"))
        assertTrue("the active generation key stays", provider.hasKey(0))
        assertFalse("the orphan target-generation key is cleaned up", provider.hasKey(1))
        assertArrayEquals("the old container stays byte-identical", oldBytes, file.readBytes())
    }

    @Test
    fun rotationWriteFailureKeepsOldBytesAndKeyAndRetrySucceeds() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val ops = FailableFileOps()
        val store = newStore(file, provider, ops.ops)
        seed(store)
        val oldBytes = file.readBytes()
        val oldKey = provider.keyFor(0)
        ops.failWrites = true

        val thrown = expectThrows { store.removeCredentials("onedrive_refresh_token") }

        assertTrue("a refused write must throw IOException: $thrown", thrown is IOException)
        assertSanitized(
            thrown.toString(),
            "TOP-SECRET-KEEP-VALUE",
            "TOP-SECRET-REMOVE-VALUE",
            "zotero_api_key",
            "onedrive_refresh_token"
        )
        assertArrayEquals("the old container must stay byte-identical", oldBytes, file.readBytes())
        assertTrue("the old generation key must stay", provider.hasKey(0))
        assertFalse("the unused new generation key must be cleaned up", provider.hasKey(1))
        assertNotNull(oldKey)
        assertFalse(File(file.parentFile, file.name + ".tmp").exists())
        assertEquals("TOP-SECRET-KEEP-VALUE", store.getString("zotero_api_key"))
        assertEquals("TOP-SECRET-REMOVE-VALUE", store.getString("onedrive_refresh_token"))
        val reopened = newStore(file, provider)
        assertEquals("TOP-SECRET-KEEP-VALUE", reopened.getString("zotero_api_key"))
        assertEquals("TOP-SECRET-REMOVE-VALUE", reopened.getString("onedrive_refresh_token"))

        ops.failWrites = false
        assertEquals(
            CredentialRemoval.PERSISTED,
            store.removeCredentials("onedrive_refresh_token")
        )
        assertNull(store.getString("onedrive_refresh_token"))
        assertEquals("TOP-SECRET-KEEP-VALUE", store.getString("zotero_api_key"))
        assertFalse(provider.hasKey(0))
        assertTrue(provider.hasKey(1))
    }

    @Test
    fun rotationReadbackFailureRollsBackAndKeepsRetainedCredentialReadable() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val storage = FlakyReadStorage(AtomicFileContainerStorage(file))
        val store = newStore(storage, provider)
        seed(store)
        val oldBytes = file.readBytes()
        storage.failReadsAfterNextWrite = 2

        val thrown = expectThrows { store.removeCredentials("onedrive_refresh_token") }

        assertTrue("a failed readback must throw IOException: $thrown", thrown is IOException)
        assertSanitized(
            thrown.toString(),
            "TOP-SECRET-KEEP-VALUE",
            "TOP-SECRET-REMOVE-VALUE",
            "zotero_api_key",
            "onedrive_refresh_token"
        )
        assertArrayEquals("the previous container must be restored", oldBytes, file.readBytes())
        assertTrue("the old generation key must stay", provider.hasKey(0))
        assertFalse("the unused new generation key must be cleaned up", provider.hasKey(1))
        assertEquals("TOP-SECRET-KEEP-VALUE", store.getString("zotero_api_key"))
        assertEquals("TOP-SECRET-REMOVE-VALUE", store.getString("onedrive_refresh_token"))
        assertEquals(
            "TOP-SECRET-KEEP-VALUE",
            newStore(file, provider).getString("zotero_api_key")
        )

        assertEquals(
            CredentialRemoval.PERSISTED,
            store.removeCredentials("onedrive_refresh_token")
        )
        assertNull(store.getString("onedrive_refresh_token"))
        assertEquals("TOP-SECRET-KEEP-VALUE", store.getString("zotero_api_key"))
        assertFalse(provider.hasKey(0))
        assertTrue(provider.hasKey(1))
    }

    @Test
    fun readbackTransientFailureRecoversByReverifyingWithoutRollingBackRemoval() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val storage = FlakyReadStorage(AtomicFileContainerStorage(file))
        val store = newStore(storage, provider)
        seed(store)
        val oldBytes = file.readBytes()
        storage.failReadsAfterNextWrite = 1

        assertEquals(
            CredentialRemoval.PERSISTED,
            store.removeCredentials("onedrive_refresh_token")
        )

        assertNull(store.getString("onedrive_refresh_token"))
        assertEquals("TOP-SECRET-KEEP-VALUE", store.getString("zotero_api_key"))
        assertFalse("the old generation key must be cleaned after re-verification", provider.hasKey(0))
        assertTrue(provider.hasKey(1))
        assertEquals(1, SecretContainerFormat.inspectHeader(file.readBytes()).generation)
        assertFalse("the removal must not be rolled back", oldBytes.contentEquals(file.readBytes()))
        assertEquals("TOP-SECRET-KEEP-VALUE", newStore(file, provider).getString("zotero_api_key"))
    }

    @Test
    fun rollbackWriteFailureAfterFailedReadbackKeepsNewContainerAndRetainedCredential() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val storage = FlakyReadStorage(AtomicFileContainerStorage(file))
        val store = newStore(storage, provider)
        seed(store)
        val oldBytes = file.readBytes()
        storage.failReadsAfterNextWrite = 2
        storage.failWritesAfterNextWrite = true

        val removal = store.removeCredentials("onedrive_refresh_token")

        assertEquals(
            "a failed rollback write must not discard the persisted removal",
            CredentialRemoval.PERSISTED,
            removal
        )
        assertFalse("the old snapshot must not be restored", oldBytes.contentEquals(file.readBytes()))
        assertEquals(1, SecretContainerFormat.inspectHeader(file.readBytes()).generation)
        assertTrue("the old key waits for a verified read", provider.hasKey(0))
        assertTrue("the new key must be kept", provider.hasKey(1))
        assertEquals("TOP-SECRET-KEEP-VALUE", store.getString("zotero_api_key"))
        assertNull(store.getString("onedrive_refresh_token"))
        assertFalse("the verified read finishes the old-key cleanup", provider.hasKey(0))
        assertTrue(provider.hasKey(1))
        val reopened = newStore(file, provider)
        assertEquals("TOP-SECRET-KEEP-VALUE", reopened.getString("zotero_api_key"))
        assertNull(reopened.getString("onedrive_refresh_token"))
        assertSanitized(
            String(file.readBytes(), Charsets.ISO_8859_1),
            "TOP-SECRET-KEEP-VALUE",
            "TOP-SECRET-REMOVE-VALUE",
            "zotero_api_key",
            "onedrive_refresh_token"
        )
    }

    @Test
    fun rotationKeyCreationFailureKeepsOldContainerAndRetainedCredential() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val store = newStore(file, provider)
        seed(store)
        val oldBytes = file.readBytes()
        provider.createFailure = ProviderException("simulated key creation failure")

        val thrown = expectThrows { store.removeCredentials("onedrive_refresh_token") }

        assertTrue("a failed key creation must throw IOException: $thrown", thrown is IOException)
        assertSanitized(
            thrown.toString(),
            "TOP-SECRET-KEEP-VALUE",
            "TOP-SECRET-REMOVE-VALUE",
            "zotero_api_key",
            "onedrive_refresh_token"
        )
        assertArrayEquals(oldBytes, file.readBytes())
        assertTrue(provider.hasKey(0))
        assertFalse(provider.hasKey(1))
        assertEquals("TOP-SECRET-KEEP-VALUE", store.getString("zotero_api_key"))
        assertEquals("TOP-SECRET-REMOVE-VALUE", store.getString("onedrive_refresh_token"))

        provider.createFailure = null
        assertEquals(
            CredentialRemoval.PERSISTED,
            store.removeCredentials("onedrive_refresh_token")
        )
        assertEquals("TOP-SECRET-KEEP-VALUE", store.getString("zotero_api_key"))
    }

    @Test
    fun clearAllDeleteFailureThrowsSanitizedAndRetriesCleanupOnNextLaunch() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val store = newStore(file, provider)
        seed(store)
        provider.deleteFailure = { true }

        val thrown = expectThrows { store.clearAll() }

        assertTrue("a failed old-key cleanup must throw IOException: $thrown", thrown is IOException)
        assertSanitized(
            thrown.toString(),
            "TOP-SECRET-KEEP-VALUE",
            "TOP-SECRET-REMOVE-VALUE",
            "zotero_api_key",
            "onedrive_refresh_token"
        )
        assertNull(store.getString("zotero_api_key"))
        assertNull(store.getString("onedrive_refresh_token"))
        assertTrue("the old key is still pending cleanup", provider.hasKey(0))
        assertTrue(provider.hasKey(1))

        provider.deleteFailure = { false }
        val nextLaunch = newStore(file, provider)
        assertNull(nextLaunch.getString("zotero_api_key"))
        assertNull(nextLaunch.getString("onedrive_refresh_token"))
        assertFalse("the next launch finishes the cleanup", provider.hasKey(0))
        assertTrue(provider.hasKey(1))
    }

    @Test
    fun rollbackDeleteFailureAfterFailedReadbackKeepsNewContainerAndNewKey() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val storage = FlakyReadStorage(AtomicFileContainerStorage(file))
        val store = newStore(storage, provider)
        storage.failReadsAfterNextWrite = 2
        storage.failDelete = true

        val removal = store.removeCredentials("zotero_api_key")

        assertEquals(
            "a failed rollback delete must not discard the new container state",
            CredentialRemoval.PERSISTED,
            removal
        )
        assertTrue("the new container must remain on disk", file.exists())
        assertEquals(1, SecretContainerFormat.inspectHeader(file.readBytes()).generation)
        assertTrue("the new generation key must be kept", provider.hasKey(1))
        assertTrue("the old generation key waits for a verified read", provider.hasKey(0))

        assertNull(store.getString("zotero_api_key"))
        assertFalse("the verified read finishes the old-key cleanup", provider.hasKey(0))
        assertTrue("the container must still be decryptable", provider.hasKey(1))
        val reopened = newStore(file, provider)
        assertNull(reopened.getString("zotero_api_key"))
        assertTrue(provider.hasKey(1))
    }

    @Test
    fun sameGenerationReplayOfRemovedOrReplacedCredentialIsRejected() {
        val removedFile = newFile()
        val removedProvider = GenerationTestKeyProvider()
        val removedStore = newStore(removedFile, removedProvider)
        seed(removedStore)
        val beforeRemoval = removedFile.readBytes()
        assertEquals(0, SecretContainerFormat.inspectHeader(beforeRemoval).generation)

        removedStore.removeKeys("onedrive_refresh_token")

        assertEquals(
            "removeKeys must not rotate the key generation",
            0,
            SecretContainerFormat.inspectHeader(removedFile.readBytes()).generation
        )
        assertNull(removedStore.getString("onedrive_refresh_token"))
        removedFile.writeBytes(beforeRemoval)
        val removalReplay = expectThrows { removedStore.getString("zotero_api_key") }
        assertTrue(
            "a same-generation removal snapshot must be rejected: $removalReplay",
            removalReplay is SecretContainerCorruptedException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(removalReplay))
        assertSanitized(removalReplay.toString(), "TOP-SECRET-KEEP-VALUE", "zotero_api_key")
        val reopenRemovalReplay = expectThrows { newStore(removedFile, removedProvider) }
        assertTrue(
            "reopening a same-generation removed snapshot must be rejected: $reopenRemovalReplay",
            reopenRemovalReplay is SecretContainerCorruptedException
        )
        assertEquals(
            SecretFailureKind.CONFIRMED_CORRUPT,
            SecretFailureClassifier.classify(reopenRemovalReplay)
        )

        val replacedFile = newFile()
        val replacedProvider = GenerationTestKeyProvider()
        val replacedStore = newStore(replacedFile, replacedProvider)
        seed(replacedStore)
        val beforeReplacement = replacedFile.readBytes()
        replacedStore.putString("onedrive_refresh_token", "TOP-SECRET-NEW-VALUE")
        assertEquals(
            "a replaced credential stays in the same key generation",
            0,
            SecretContainerFormat.inspectHeader(replacedFile.readBytes()).generation
        )
        assertEquals("TOP-SECRET-NEW-VALUE", replacedStore.getString("onedrive_refresh_token"))
        replacedFile.writeBytes(beforeReplacement)
        val replacementReplay = expectThrows { replacedStore.getString("onedrive_refresh_token") }
        assertTrue(
            "a same-generation replaced snapshot must be rejected: $replacementReplay",
            replacementReplay is SecretContainerCorruptedException
        )
        assertEquals(
            SecretFailureKind.CONFIRMED_CORRUPT,
            SecretFailureClassifier.classify(replacementReplay)
        )
        assertSanitized(replacementReplay.toString(), "TOP-SECRET-REMOVE-VALUE", "onedrive_refresh_token")
    }

    @Test
    fun legacyUnversionedContainerIsRejectedByActiveStore() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val key = provider.loadOrCreateKey()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("legacy-v1-rejected")
        )
        val legacyBytes = SecretContainerFormat.seal(entries, key)
        file.writeBytes(legacyBytes)
        val headerBefore = SecretContainerFormat.inspectHeader(file.readBytes())
        assertFalse(headerBefore.versioned)
        assertEquals(0, headerBefore.generation)

        val failure = expectThrows { newStore(file, provider) }

        assertTrue(
            "an unversioned ZRSC container must be rejected: $failure",
            failure is SecretContainerCorruptedException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(failure))
        assertArrayEquals("rejection must leave the file unchanged", legacyBytes, file.readBytes())
    }

    @Test
    fun hardwareStatusFollowsActiveKeyGeneration() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val store = newStore(file, provider)
        seed(store)
        assertTrue("generation 0 reports StrongBox from the provider", store.isStrongBoxBacked)
        assertTrue(store.isInsideSecureHardware)

        assertEquals(
            CredentialRemoval.PERSISTED,
            store.removeCredentials("onedrive_refresh_token")
        )

        assertFalse("the rotated generation reports its own hardware status", store.isStrongBoxBacked)
        assertTrue(store.isInsideSecureHardware)
    }

    @Test
    fun generationLimitRefusesRotationWithoutWrappingOrCollidingAliases() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val limit = 1_000_000_000
        val key = provider.createKeyForGeneration(limit)
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("limit-retained-value")
        )
        file.writeBytes(SecretContainerFormat.sealVersioned(entries, key, limit))
        val store = newStore(file, provider)
        val oldBytes = file.readBytes()

        val thrown = expectThrows { store.removeCredentials("zotero_api_key") }

        assertTrue("rotation at the generation limit must fail transiently: $thrown", thrown is IOException)
        assertSanitized(thrown.toString(), "limit-retained-value", "zotero_api_key")
        assertArrayEquals(oldBytes, file.readBytes())
        assertTrue("the active generation alias must stay", provider.hasKey(limit))
        assertFalse("no wrapped generation alias may be created", provider.hasKey(limit + 1))
        assertEquals("limit-retained-value", store.getString("zotero_api_key"))
    }

    @Test
    fun hardwareStatusIsCachedPerActiveGeneration() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val store = newStore(file, provider)
        store.putString("zotero_api_key", "cache-value")

        assertTrue(store.isInsideSecureHardware)
        assertTrue(store.isStrongBoxBacked)
        assertEquals("both flags on one generation share one KeyInfo probe", 1, provider.hardwareStatusCalls)

        assertTrue(store.isInsideSecureHardware)
        assertTrue(store.isStrongBoxBacked)
        assertEquals("later reads reuse the cached status", 1, provider.hardwareStatusCalls)

        store.removeCredentials("some_other_key")
        assertTrue("rotation moves the active generation", provider.hasKey(1))
        assertTrue(store.isInsideSecureHardware)
        assertFalse(store.isStrongBoxBacked)
        assertEquals("a new generation must be probed again", 2, provider.hardwareStatusCalls)
    }

    @Test
    fun migrationTargetReadsGenerationContainerWithoutCreatingMissingAlias() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("migration-generation-value")
        )
        val foreignKey = newAesKey()
        file.writeBytes(SecretContainerFormat.sealVersioned(entries, foreignKey, 1))
        val missingTarget = KeystoreSecretMigrationTarget(
            storage = AtomicFileContainerStorage(file),
            keyProvider = provider
        )

        val missingError = expectThrows { missingTarget.readAllEntries() }

        assertTrue(
            "a missing generation key must be reported unrecoverable: $missingError",
            missingError is java.security.UnrecoverableKeyException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(missingError))
        assertFalse("reading must not create the missing generation key", provider.hasKey(0))
        assertFalse("reading must not create the missing generation key", provider.hasKey(1))

        val realKey = provider.createKeyForGeneration(1)
        file.writeBytes(SecretContainerFormat.sealVersioned(entries, realKey, 1))
        val existingTarget = KeystoreSecretMigrationTarget(
            storage = AtomicFileContainerStorage(file),
            keyProvider = provider
        )
        assertEquals(entries, existingTarget.readAllEntries())
        assertTrue(provider.hasKey(1))
    }

    @Test
    fun versionedContainerBindsGenerationInAadAndRejectsTampering() {
        val key = newAesKey()
        val entries: Map<String, SecretEntry> = linkedMapOf(
            "zotero_api_key" to SecretEntry.Text("TOP-SECRET-V2-VALUE"),
            "onedrive_token_expires_at" to SecretEntry.Number(42L)
        )
        val first = SecretContainerFormat.sealVersioned(entries, key, 3, epoch = 7L)
        val second = SecretContainerFormat.sealVersioned(entries, key, 3, epoch = 7L)
        val header = SecretContainerFormat.inspectHeader(first)
        assertTrue(header.versioned)
        assertEquals(3, header.generation)
        assertEquals(7L, header.epoch)
        assertEquals(entries, SecretContainerFormat.openVersioned(first, key))
        assertFalse("each versioned seal must use a fresh nonce", first.copyOfRange(5, 17).contentEquals(second.copyOfRange(5, 17)))
        assertSanitized(
            String(first, Charsets.ISO_8859_1),
            "TOP-SECRET-V2-VALUE",
            "zotero_api_key",
            "onedrive_token_expires_at"
        )

        val badGeneration = first.copyOf().also { it[20] = (it[20].toInt() xor 1).toByte() }
        val generationFailure = expectThrows { SecretContainerFormat.openVersioned(badGeneration, key) }
        assertTrue(
            "tampered generation must fail authentication: $generationFailure",
            generationFailure is AEADBadTagException
        )

        val badEpoch = first.copyOf().also { it[28] = (it[28].toInt() xor 1).toByte() }
        val epochFailure = expectThrows { SecretContainerFormat.openVersioned(badEpoch, key) }
        assertTrue(
            "tampered write epoch must fail authentication: $epochFailure",
            epochFailure is AEADBadTagException
        )

        val negativeEpoch = first.copyOf().also { it[21] = (it[21].toInt() or 0x80).toByte() }
        val negativeEpochFailure = expectThrows {
            SecretContainerFormat.openVersioned(negativeEpoch, key)
        }
        assertTrue(negativeEpochFailure is SecretContainerCorruptedException)

        val badTag = first.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        val tagFailure = expectThrows { SecretContainerFormat.openVersioned(badTag, key) }
        assertTrue(tagFailure is AEADBadTagException)

        val badNonce = first.copyOf().also { it[5] = (it[5].toInt() xor 1).toByte() }
        val nonceFailure = expectThrows { SecretContainerFormat.openVersioned(badNonce, key) }
        assertTrue(nonceFailure is AEADBadTagException)

        val wrongKeyFailure = expectThrows { SecretContainerFormat.openVersioned(first, newAesKey()) }
        assertTrue(wrongKeyFailure is AEADBadTagException)

        val badVersion = first.copyOf().also { it[4] = 3 }
        val versionFailure = expectThrows { SecretContainerFormat.openVersioned(badVersion, key) }
        assertTrue(versionFailure is SecretContainerCorruptedException)

        val truncated = first.copyOfRange(0, 10)
        val truncatedFailure = expectThrows { SecretContainerFormat.openVersioned(truncated, key) }
        assertTrue(truncatedFailure is SecretContainerCorruptedException)

        val badMagic = first.copyOf().also { it[0] = 'X'.code.toByte() }
        val magicFailure = expectThrows { SecretContainerFormat.inspectHeader(badMagic) }
        assertTrue(magicFailure is SecretContainerCorruptedException)
    }

    @Test
    fun sameParityRotationAfterRetainedPendingCleanupKeepsNewActiveKey() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val storage = FlakyReadStorage(AtomicFileContainerStorage(file))
        val store = newStore(storage, provider)
        seed(store)
        val oldBytes = file.readBytes()

        storage.failReadsAfterNextWrite = 2
        storage.failWritesAfterNextWrite = true

        val removal = store.removeCredentials("onedrive_refresh_token")

        assertEquals(CredentialRemoval.PERSISTED, removal)
        assertEquals(
            "the retained rotation must publish the gen-1 container",
            1,
            SecretContainerFormat.inspectHeader(file.readBytes()).generation
        )
        assertTrue(
            "both the old and the new generation keys must exist before cleanup",
            provider.hasKey(0)
        )
        assertTrue("the rotation key must exist", provider.hasKey(1))
        assertFalse(
            "the retained branch must have written the gen-1 container",
            oldBytes.contentEquals(file.readBytes())
        )

        storage.clearWriteFailure()
        storage.returnNullOnNextRead = true

        store.clearAll()

        assertEquals(
            "clearAll must rotate to the next generation",
            2,
            SecretContainerFormat.inspectHeader(file.readBytes()).generation
        )
        assertTrue("the gen-2 key must occupy the even slot", provider.hasKey(2))
        assertFalse(
            "the gen-1 key must be deleted after the verified gen-2 write",
            provider.hasKey(1)
        )
        assertTrue(
            "the old gen-1 key must be cleaned up",
            provider.deletedGenerations.contains(1)
        )
        assertFalse(
            "same-parity pending cleanup must not delete generation 0 yet",
            provider.deletedGenerations.contains(0)
        )

        assertNull("the cleared container has no entries", store.getString("zotero_api_key"))
        assertTrue(
            "same-parity pending cleanup must not delete the active generation key",
            provider.hasKey(2)
        )
        assertFalse(
            "same-parity pending cleanup must not delete the active generation slot",
            provider.deletedGenerations.contains(0)
        )

        val reopenedAttempt = runCatching { newStore(file, provider) }
        assertTrue(
            "reopening after same-parity rotation must not fail: " +
                reopenedAttempt.exceptionOrNull(),
            reopenedAttempt.isSuccess
        )
        val reopened = reopenedAttempt.getOrNull()
        assertNotNull("reopening must produce a store", reopened)
        assertNull(
            "the cleared container is still empty after reopening",
            reopened!!.getString("zotero_api_key")
        )
        assertTrue("the gen-2 key must survive reopening", provider.hasKey(2))
        assertSanitized(
            String(file.readBytes(), Charsets.ISO_8859_1),
            "TOP-SECRET-KEEP-VALUE",
            "TOP-SECRET-REMOVE-VALUE",
            "zotero_api_key",
            "onedrive_refresh_token"
        )
        assertTrue(
            "the gen-2 key must still be active after the secure read",
            provider.hasKey(2)
        )
    }

    @Test
    fun rotationCreatesOnlyNextGenerationKeyAndReopensWithoutCreatingCounts() {
        val file = newFile()
        val provider = GenerationTestKeyProvider()
        val store = newStore(file, provider)

        seed(store)

        assertEquals(
            "a fresh container creates only the gen-0 key",
            listOf(0),
            provider.createdGenerations
        )
        assertEquals(
            "exactly one generation key was created for the fresh store",
            1,
            provider.createCalls
        )

        store.removeCredentials("some_key")

        assertEquals(
            "rotation creates exactly the next generation key",
            listOf(0, 1),
            provider.createdGenerations
        )
        assertEquals("two generation keys were created in total", 2, provider.createCalls)
        assertEquals(
            "rotation must publish the next generation container",
            1,
            SecretContainerFormat.inspectHeader(file.readBytes()).generation
        )

        provider.resetCounts()

        val reopened = newStore(file, provider)

        assertEquals("reopening an existing container must not create a key", 0, provider.createCalls)
        assertTrue(
            "reopening an existing container must not create a key",
            provider.createdGenerations.isEmpty()
        )
        assertEquals(
            "reopening must load the key for the header generation",
            listOf(1),
            provider.loadExistingGenerations
        )
        assertEquals("TOP-SECRET-KEEP-VALUE", reopened.getString("zotero_api_key"))
    }
}
