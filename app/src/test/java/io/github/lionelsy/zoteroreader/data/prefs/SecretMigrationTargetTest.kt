package io.github.lionelsy.zoteroreader.data.prefs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * JVM behaviour of the migration target's read path: inspecting or reading an existing new
 * container must load the existing master key only, never create an alias as a side effect.
 * A missing key alias is reported as [UnrecoverableKeyException] (confirmed corruption), and an
 * existing alias reads the container normally.
 */
class SecretMigrationTargetTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun expectThrows(block: () -> Unit): Throwable {
        try {
            block()
        } catch (error: Throwable) {
            return error
        }
        throw AssertionError("Expected an exception")
    }

    private fun replacementEntries(): Map<String, SecretEntry> = mapOf(
        "zotero_api_key" to SecretEntry.Text("updated-secret-value"),
        "onedrive_token_expires_at" to SecretEntry.Number(99L)
    )

    private class FakeKeyProvider(
        private val realKey: SecretKey,
        private val decoyKey: SecretKey,
        var keyPresent: Boolean
    ) {
        var loadOrCreateCalls: Int = 0
        var deleteCalls: Int = 0

        val proxy: SecretKeyProvider = SecretV2.keyProvider(
            loadOrCreateKey = {
                loadOrCreateCalls++
                decoyKey
            },
            deleteKey = {
                deleteCalls++
                keyPresent = false
                true
            },
            containsKey = { keyPresent },
            hardwareStatus = { SecretV2.hardwareStatus(true, false) },
            loadExistingKey = { if (keyPresent) realKey else null }
        ) as SecretKeyProvider
    }

    /**
     * Slots-based generation provider: generation `g` maps to slot `g % 2`, mirroring the
     * production primary/rotation alias pair. Creating a key overwrites its slot, so the counts
     * and the surviving key object show whether an existing container's key was protected.
     */
    private inner class GenerationKeyProvider(
        private val slots: Array<SecretKey?> = arrayOfNulls<SecretKey>(2)
    ) : GenerationSecretKeyProvider {
        val slotKeys: Array<SecretKey?> get() = slots
        var createCalls: Int = 0
            private set
        val createdGenerations = mutableListOf<Int>()
        val loadExistingGenerations = mutableListOf<Int>()
        var loadOrCreateKeyForGenerationCalls: Int = 0
            private set
        var loadOrCreateKeyCalls: Int = 0
            private set
        var loadExistingKeyCalls: Int = 0
            private set
        var deleteKeyCalls: Int = 0
            private set
        val deletedGenerations = mutableListOf<Int>()

        private fun slotIndex(generation: Int): Int {
            require(generation >= 0) { "Invalid secret key generation" }
            return generation % 2
        }

        fun installKey(generation: Int, key: SecretKey) {
            slots[slotIndex(generation)] = key
        }

        fun slot(generation: Int): SecretKey? = slots[slotIndex(generation)]

        override fun createKeyForGeneration(generation: Int): SecretKey {
            val generated = newAesKey()
            slots[slotIndex(generation)] = generated
            createCalls++
            createdGenerations += generation
            return generated
        }

        override fun loadOrCreateKeyForGeneration(generation: Int): SecretKey {
            loadOrCreateKeyForGenerationCalls++
            return loadExistingKeyForGeneration(generation) ?: createKeyForGeneration(generation)
        }

        override fun loadExistingKeyForGeneration(generation: Int): SecretKey? {
            val index = slotIndex(generation)
            loadExistingGenerations += generation
            return slots[index]
        }

        override fun deleteKeyForGeneration(generation: Int): Boolean {
            deletedGenerations += generation
            slots[slotIndex(generation)] = null
            return true
        }

        override fun containsKeyForGeneration(generation: Int): Boolean =
            slots[slotIndex(generation)] != null

        override fun hardwareStatusForGeneration(generation: Int): SecretKeyHardwareStatus =
            SecretKeyHardwareStatus(insideSecureHardware = false, strongBoxBacked = false)

        override fun loadOrCreateKey(): SecretKey {
            loadOrCreateKeyCalls++
            return loadExistingKey() ?: createKeyForGeneration(0)
        }

        override fun loadExistingKey(): SecretKey? {
            loadExistingKeyCalls++
            return slots[0]
        }

        override fun deleteKey(): Boolean {
            deleteKeyCalls++
            slots[0] = null
            slots[1] = null
            return true
        }

        override fun containsKey(): Boolean = slots[0] != null || slots[1] != null

        override fun hardwareStatus(): SecretKeyHardwareStatus = hardwareStatusForGeneration(0)
    }

    @Test
    fun readingExistingTargetWithMissingKeyAliasFailsUnrecoverableWithoutCreatingAlias() {
        val dir = tempFolder.newFolder("missing_key_target")
        val file = newSecretContainerFile(dir)
        val realKey = newAesKey()
        val decoyKey = newAesKey()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("existing-secret-value")
        )
        file.writeBytes(SecretContainerFormat.sealVersioned(entries, realKey, 0, epoch = 1L))
        val provider = FakeKeyProvider(realKey, decoyKey, keyPresent = false)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider.proxy)

        assertTrue("the target file exists", target.exists())
        assertEquals("exists() must not load or create the master key", 0, provider.loadOrCreateCalls)

        val error = try {
            target.readAllEntries()
            throw AssertionError("Expected an exception")
        } catch (e: Throwable) {
            e
        }

        assertTrue(
            "a missing master key must surface UnrecoverableKeyException: $error",
            error is UnrecoverableKeyException
        )
        assertTrue(
            "a missing master key must be the app's permanent-unusable signal: $error",
            CredentialResilienceBridge.isPermanentlyUnusable(error)
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
        assertEquals("Secret master key is missing", error.message)
        assertEquals("reading an existing target must not create an alias", 0, provider.loadOrCreateCalls)
        assertEquals("no key alias may be deleted on a read", 0, provider.deleteCalls)
        assertFalse("the failure must not leak a credential key name", error.toString().contains("zotero_api_key"))
        assertFalse("the failure must not leak a credential value", error.toString().contains("existing-secret-value"))
    }

    @Test
    fun readingExistingTargetWithPresentKeyReturnsEntriesWithoutCreatingAlias() {
        val dir = tempFolder.newFolder("present_key_target")
        val file = newSecretContainerFile(dir)
        val realKey = newAesKey()
        val decoyKey = newAesKey()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("existing-secret-value"),
            "onedrive_token_expires_at" to SecretEntry.Number(42L)
        )
        file.writeBytes(SecretContainerFormat.sealVersioned(entries, realKey, 0, epoch = 1L))
        val provider = FakeKeyProvider(realKey, decoyKey, keyPresent = true)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider.proxy)

        assertTrue("the target file exists", target.exists())
        assertEquals(0, provider.loadOrCreateCalls)
        assertEquals("the existing key must read the container", entries, target.readAllEntries())
        assertEquals("an existing alias must not trigger key creation", 0, provider.loadOrCreateCalls)
    }

    @Test
    fun targetExistsTreatsStatErrorAsPresentWithoutLoadingOrCreatingKey() {
        val dir = tempFolder.newFolder("target_probe_error")
        val blocker = File(dir, "blocker").apply { writeText("not a directory") }
        val blockedContainer = File(blocker, NEW_SECRET_CONTAINER_FILE_NAME)
        assertFalse(
            "precondition: Files.exists hides the stat error as absent",
            Files.exists(blockedContainer.toPath(), LinkOption.NOFOLLOW_LINKS)
        )
        val provider = FakeKeyProvider(newAesKey(), newAesKey(), keyPresent = false)
        val target = KeystoreSecretMigrationTarget(
            AtomicFileContainerStorage(blockedContainer),
            provider.proxy
        )

        assertTrue("a target stat error must be treated as present", target.exists())
        assertEquals("probing must not load or create a key", 0, provider.loadOrCreateCalls)

        val error = try {
            target.readAllEntries()
            throw AssertionError("Expected an exception")
        } catch (e: Throwable) {
            e
        }
        assertTrue("a stat error on read must be transient: $error", error is IOException)
        assertEquals(SecretFailureKind.POSSIBLY_TRANSIENT, SecretFailureClassifier.classify(error))
        assertEquals("reading must not create a missing key", 0, provider.loadOrCreateCalls)
    }

    @Test
    fun migrationTargetWritesVersionedContainerWithGenerationAndEpoch() {
        val dir = tempFolder.newFolder("write_target")
        val file = newSecretContainerFile(dir)
        val realKey = newAesKey()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("migrated-secret-value")
        )
        val provider = FakeKeyProvider(realKey, realKey, keyPresent = true)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider.proxy)

        target.writeEntriesAtomically(entries)

        val bytes = file.readBytes()
        val header = SecretContainerFormat.inspectHeader(bytes)
        assertTrue("migration must write the versioned store format", header.versioned)
        assertEquals(0, header.generation)
        assertTrue("migration must record a positive write epoch", header.epoch >= 1L)
        assertEquals(entries, SecretContainerFormat.openVersioned(bytes, realKey))
    }

    @Test
    fun readingExistingGen1TargetWithMissingGenerationKeyIsPermanentSubclassWithoutCreating() {
        val dir = tempFolder.newFolder("missing_gen1_key_target")
        val file = newSecretContainerFile(dir)
        val foreignKey = newAesKey()
        val entries: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("gen1-secret-value")
        )
        val before = SecretContainerFormat.sealVersioned(entries, foreignKey, 1, epoch = 5L)
        file.writeBytes(before)
        val provider = GenerationKeyProvider()
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider)

        val error = expectThrows { target.readAllEntries() }

        assertTrue(
            "a missing generation-1 key must surface UnrecoverableKeyException: $error",
            error is UnrecoverableKeyException
        )
        assertTrue(
            "a gen-1 target whose key is gone must be the app's permanent-unusable signal: $error",
            CredentialResilienceBridge.isPermanentlyUnusable(error)
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
        assertEquals("Secret master key is missing", error.message)
        assertEquals(
            "a gen-1 target must load its key through the header generation",
            listOf(1),
            provider.loadExistingGenerations
        )
        assertEquals("reading a gen-1 target must not create a gen-0 key", 0, provider.createCalls)
        assertEquals(0, provider.loadOrCreateKeyForGenerationCalls)
        assertEquals(0, provider.loadOrCreateKeyCalls)
        assertEquals("reading must not delete any generation key", 0, provider.deleteKeyCalls)
        assertTrue("reading must not delete a generation key", provider.deletedGenerations.isEmpty())
        assertTrue("no key slot may be populated by a read", provider.slotKeys.all { it == null })
        assertArrayEquals("a failed read must leave the container bytes unchanged", before, file.readBytes())
        assertFalse("the failure must not leak a credential key name", error.toString().contains("zotero_api_key"))
        assertFalse("the failure must not leak a credential value", error.toString().contains("gen1-secret-value"))
    }

    @Test
    fun writingExistingGen0TargetLoadsExistingKeyWithoutCreating() {
        val dir = tempFolder.newFolder("write_existing_gen0_target")
        val file = newSecretContainerFile(dir)
        val realKey = newAesKey()
        val decoyKey = newAesKey()
        val original: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("original-secret-value")
        )
        file.writeBytes(SecretContainerFormat.sealVersioned(original, realKey, 0, epoch = 3L))
        val provider = FakeKeyProvider(realKey, decoyKey, keyPresent = true)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider.proxy)
        val newEntries = replacementEntries()

        target.writeEntriesAtomically(newEntries)

        assertEquals(
            "writing an existing gen-0 target must load its key, not call loadOrCreateKey",
            0,
            provider.loadOrCreateCalls
        )
        val bytes = file.readBytes()
        val header = SecretContainerFormat.inspectHeader(bytes)
        assertTrue("the rewritten target must stay versioned", header.versioned)
        assertEquals(0, header.generation)
        assertEquals("the write epoch must continue after the existing epoch", 4L, header.epoch)
        assertEquals(
            "the rewrite must be sealed with the existing key",
            newEntries,
            SecretContainerFormat.openVersioned(bytes, realKey)
        )
        assertEquals(newEntries, target.readAllEntries())
        assertEquals("writing must not delete any key alias", 0, provider.deleteCalls)
    }

    @Test
    fun writingExistingGen1TargetKeepsGenerationOneAndUsesGen1KeyWithoutCreating() {
        val dir = tempFolder.newFolder("write_existing_gen1_target")
        val file = newSecretContainerFile(dir)
        val key1 = newAesKey()
        val original: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("gen1-original-value")
        )
        file.writeBytes(SecretContainerFormat.sealVersioned(original, key1, 1, epoch = 5L))
        val provider = GenerationKeyProvider()
        provider.installKey(1, key1)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider)
        val newEntries = replacementEntries()

        target.writeEntriesAtomically(newEntries)

        assertEquals(
            "writing an existing gen-1 target must not create a gen-0 key",
            0,
            provider.createCalls
        )
        assertEquals(0, provider.loadOrCreateKeyForGenerationCalls)
        assertTrue(
            "a gen-1 write must only load the gen-1 key: ${provider.loadExistingGenerations}",
            provider.loadExistingGenerations.isNotEmpty() && provider.loadExistingGenerations.all { it == 1 }
        )
        val bytes = file.readBytes()
        val header = SecretContainerFormat.inspectHeader(bytes)
        assertTrue("the rewritten target must stay versioned", header.versioned)
        assertEquals("the write must keep the header generation", 1, header.generation)
        assertEquals("the write epoch must continue after the existing epoch", 6L, header.epoch)
        assertEquals(
            "the rewrite must be sealed with the gen-1 key",
            newEntries,
            SecretContainerFormat.openVersioned(bytes, key1)
        )
        assertEquals(newEntries, target.readAllEntries())
        assertNull("no gen-0 key may be installed by the write", provider.slot(0))
        assertTrue("no key may be created by the write", provider.createdGenerations.isEmpty())
    }

    @Test
    fun cachedKeyFromNewTargetIsNotReusedForDifferentGeneration() {
        val dir = tempFolder.newFolder("cached_key_generation_switch")
        val file = newSecretContainerFile(dir)
        val provider = GenerationKeyProvider()
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider)
        val entriesA: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("generation-zero-value")
        )
        val entriesB: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("generation-one-value")
        )
        val entriesC: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("generation-one-rewrite-value")
        )

        target.writeEntriesAtomically(entriesA)
        val key0 = requireNotNull(provider.slot(0)) { "the fresh target must create a gen-0 key" }
        val firstHeader = SecretContainerFormat.inspectHeader(file.readBytes())
        assertEquals(0, firstHeader.generation)
        assertEquals(entriesA, SecretContainerFormat.openVersioned(file.readBytes(), key0))

        val key1 = newAesKey()
        file.writeBytes(SecretContainerFormat.sealVersioned(entriesB, key1, 1, epoch = 10L))
        provider.installKey(1, key1)

        target.writeEntriesAtomically(entriesC)

        val bytes = file.readBytes()
        val header = SecretContainerFormat.inspectHeader(bytes)
        assertTrue("the rewritten target must stay versioned", header.versioned)
        assertEquals("the cached gen-0 key must not be reused to write a gen-1 header", 1, header.generation)
        assertEquals("the write epoch must continue after the replaced container", 11L, header.epoch)
        assertEquals(
            "the rewrite must be sealed with the gen-1 key",
            entriesC,
            SecretContainerFormat.openVersioned(bytes, key1)
        )
        assertTrue(
            "the gen-1 write must load the gen-1 key: ${provider.loadExistingGenerations}",
            provider.loadExistingGenerations.contains(1)
        )
        assertEquals(entriesC, target.readAllEntries())
    }

    @Test
    fun writingExistingGen1TargetWithMissingKeyFailsPermanentlyWithoutCreatingOrOverwriting() {
        val dir = tempFolder.newFolder("write_missing_gen1_key_target")
        val file = newSecretContainerFile(dir)
        val foreignKey = newAesKey()
        val original: Map<String, SecretEntry> = mapOf(
            "zotero_api_key" to SecretEntry.Text("gen1-foreign-value")
        )
        val before = SecretContainerFormat.sealVersioned(original, foreignKey, 1, epoch = 5L)
        file.writeBytes(before)
        val provider = GenerationKeyProvider()
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider)
        val newEntries = replacementEntries()

        val error = expectThrows { target.writeEntriesAtomically(newEntries) }

        assertTrue(
            "a missing gen-1 key must surface UnrecoverableKeyException: $error",
            error is UnrecoverableKeyException
        )
        assertTrue(
            "a missing gen-1 key on an existing target must be the app's permanent-unusable signal: $error",
            CredentialResilienceBridge.isPermanentlyUnusable(error)
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
        assertEquals("Secret master key is missing", error.message)
        assertEquals("the write must not create a replacement key", 0, provider.createCalls)
        assertEquals(0, provider.loadOrCreateKeyForGenerationCalls)
        assertEquals(0, provider.loadOrCreateKeyCalls)
        assertEquals(
            "the write must look up the key for the header generation",
            listOf(1),
            provider.loadExistingGenerations
        )
        assertArrayEquals("a failed write must leave the gen-1 bytes unchanged", before, file.readBytes())
        assertTrue("a failed write must not populate any key slot", provider.slotKeys.all { it == null })
        assertFalse("the failure must not leak a credential key name", error.toString().contains("zotero_api_key"))
        assertFalse("the failure must not leak a credential value", error.toString().contains("updated-secret-value"))
    }

    @Test
    fun writingOverCorruptExistingTargetThrowsCorruptedExceptionWithoutSwallowing() {
        val dir = tempFolder.newFolder("write_corrupt_target")
        val file = newSecretContainerFile(dir)
        val corruptBytes = "not-a-zrs2-container".toByteArray() + ByteArray(64)
        file.writeBytes(corruptBytes)
        val realKey = newAesKey()
        val provider = FakeKeyProvider(realKey, realKey, keyPresent = true)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider.proxy)
        val newEntries = replacementEntries()

        val error = expectThrows { target.writeEntriesAtomically(newEntries) }

        assertTrue(
            "a corrupt existing target must be reported as container corruption: $error",
            error is SecretContainerCorruptedException
        )
        assertEquals("Corrupted secret container: bad magic", error.message)
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
        assertArrayEquals("a refused write must leave the corrupt bytes unchanged", corruptBytes, file.readBytes())
        assertEquals("a corrupt target must not trigger key loading or creation", 0, provider.loadOrCreateCalls)
        assertEquals("a corrupt target must not trigger key deletion", 0, provider.deleteCalls)
        assertFalse("the failure must not leak a credential key name", error.toString().contains("zotero_api_key"))
        assertFalse("the failure must not leak a credential value", error.toString().contains("updated-secret-value"))
    }

    @Test
    fun writingOverZrscLegacyHeaderTargetThrowsCorruptedExceptionWithoutSwallowing() {
        val dir = tempFolder.newFolder("write_zrsc_target")
        val file = newSecretContainerFile(dir)
        val legacyHeader = byteArrayOf(
            'Z'.code.toByte(),
            'R'.code.toByte(),
            'S'.code.toByte(),
            'C'.code.toByte(),
            1.toByte()
        ) + ByteArray(40)
        file.writeBytes(legacyHeader)
        val realKey = newAesKey()
        val provider = FakeKeyProvider(realKey, realKey, keyPresent = true)
        val target = KeystoreSecretMigrationTarget(AtomicFileContainerStorage(file), provider.proxy)
        val newEntries = replacementEntries()

        val error = expectThrows { target.writeEntriesAtomically(newEntries) }

        assertTrue(
            "an unversioned ZRSC target must be reported as container corruption: $error",
            error is SecretContainerCorruptedException
        )
        assertEquals("Corrupted secret container: unsupported format", error.message)
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(error))
        assertArrayEquals("a refused write must leave the legacy header bytes unchanged", legacyHeader, file.readBytes())
        assertEquals("an unversioned target must not trigger key loading or creation", 0, provider.loadOrCreateCalls)
        assertEquals("an unversioned target must not trigger key deletion", 0, provider.deleteCalls)
        assertFalse("the failure must not leak a credential key name", error.toString().contains("zotero_api_key"))
        assertFalse("the failure must not leak a credential value", error.toString().contains("updated-secret-value"))
    }
}
