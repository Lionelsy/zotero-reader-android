package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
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
import java.io.File
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Behaviour of the existing-container cold start of [KeystoreSecretStore]: opening a container
 * whose bytes already exist on disk must only load the existing master key for the header
 * generation, must never create or overwrite a key, and must leave the container bytes alone.
 *
 * Every attempt that can throw (AEADBadTagException, UnrecoverableKeyException, ...) is captured
 * with `runCatching` so a baseline failure surfaces as one named assertion failure instead of an
 * unrelated uncaught fixture error.
 */
class ExistingContainerMasterKeyGuardTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()

    private val credentialSecrets: Array<String> = arrayOf(
        "zotero_api_key",
        "onedrive_refresh_token",
        "onedrive_access_token",
        "onedrive_token_expires_at",
        "TOP-SECRET-API-KEY",
        "TOP-SECRET-REFRESH-TOKEN",
        "TOP-SECRET-ACCESS-TOKEN"
    )

    @Before
    fun clearNonFatalHistory() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @After
    fun resetNonFatalHistory() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    private fun newFile(): File =
        File(tempFolder.newFolder(), "zotero_reader_secure_secrets_v2.bin")

    private fun newStore(file: File, provider: GenerationSecretKeyProvider): KeystoreSecretStore =
        KeystoreSecretStore(
            storage = AtomicFileContainerStorage(file),
            keyProvider = provider,
            strings = strings
        )

    private fun newSingleKeyStore(file: File, provider: SecretKeyProvider): KeystoreSecretStore =
        KeystoreSecretStore(
            storage = AtomicFileContainerStorage(file),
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

    private fun sealedGen(
        file: File,
        key: SecretKey,
        generation: Int,
        entries: Map<String, SecretEntry> = allEntries(),
        epoch: Long = 1L
    ) {
        file.writeBytes(SecretContainerFormat.sealVersioned(entries, key, generation, epoch = epoch))
    }

    private fun allEntries(): Map<String, SecretEntry> = linkedMapOf(
        "zotero_api_key" to SecretEntry.Text("TOP-SECRET-API-KEY"),
        "onedrive_refresh_token" to SecretEntry.Text("TOP-SECRET-REFRESH-TOKEN"),
        "onedrive_access_token" to SecretEntry.Text("TOP-SECRET-ACCESS-TOKEN"),
        "onedrive_token_expires_at" to SecretEntry.Number(1_700_000_000_000L)
    )

    private fun assertAllEntriesReadable(store: SecretStore) {
        assertEquals(
            "zotero_api_key must be readable",
            "TOP-SECRET-API-KEY",
            store.getString("zotero_api_key")
        )
        assertEquals(
            "onedrive_refresh_token must be readable",
            "TOP-SECRET-REFRESH-TOKEN",
            store.getString("onedrive_refresh_token")
        )
        assertEquals(
            "onedrive_access_token must be readable",
            "TOP-SECRET-ACCESS-TOKEN",
            store.getString("onedrive_access_token")
        )
        assertEquals(
            "onedrive_token_expires_at must be readable",
            1_700_000_000_000L,
            store.getLong("onedrive_token_expires_at", -1L)
        )
    }

    private fun assertSanitized(text: String?, vararg secrets: String) {
        val rendered = text ?: return
        secrets.forEach { secret ->
            assertFalse("leaked $secret in $rendered", rendered.contains(secret))
        }
    }

    @Test
    fun existingGen0ContainerWithTransientGetKeyFailureNeverCreatesKeyAndRetriesToFullRead() {
        val file = newFile()
        val key0 = newAesKey()
        sealedGen(file, key0, generation = 0)
        val originalBytes = file.readBytes()
        val provider = AospModelKeyProvider().apply {
            slots[0] = key0
            containsAliasResult = false
            getKeyFailuresRemaining = 1
        }
        val sleeps = mutableListOf<Long>()

        val attempt = runCatching {
            SecretInitRetry.run(
                delaysMs = listOf(150L, 400L, 1000L),
                sleep = { sleeps += it }
            ) { newStore(file, provider) }
        }
        val failure = attempt.exceptionOrNull()
        assertNull(
            "a transient getKey failure while opening an existing container must be retried to success: $failure",
            failure
        )
        val store = attempt.getOrNull()
        assertNotNull("the existing container must open after the retry", store)

        assertEquals(
            "the transient failure must consume exactly the first backoff delay",
            listOf(150L),
            sleeps
        )
        assertEquals(
            "an existing container must never create a master key",
            0,
            provider.createCalls
        )
        assertTrue("no generation key may be created", provider.createdGenerations.isEmpty())
        assertEquals(
            "init must not call loadOrCreateKeyForGeneration on the existing-container path",
            0,
            provider.loadOrCreateKeyForGenerationCalls
        )
        assertEquals(
            "the existing key must be loaded once per attempt with the header generation",
            listOf(0, 0),
            provider.loadExistingGenerations
        )
        assertSame("the retrieved key must still be the original key object", key0, provider.slots[0])
        assertTrue(
            "the existing container bytes must be untouched",
            file.readBytes().contentEquals(originalBytes)
        )
        assertTrue("the container file must still exist", file.exists())
        assertAllEntriesReadable(store!!)
    }

    @Test
    fun existingGen0ContainerWithContainsAliasFalseNegativeOpensWithoutCreating() {
        val file = newFile()
        val key0 = newAesKey()
        sealedGen(file, key0, generation = 0)
        val originalBytes = file.readBytes()
        val provider = AospModelKeyProvider().apply {
            slots[0] = key0
            containsAliasResult = false
        }

        val attempt = runCatching { newStore(file, provider) }
        val failure = attempt.exceptionOrNull()
        assertNull(
            "a containsAlias false negative must not trigger key creation or break opening: $failure",
            failure
        )
        val store = attempt.getOrNull()
        assertNotNull("the existing container must open", store)

        assertEquals(
            "a containsAlias false negative must not create a new key",
            0,
            provider.createCalls
        )
        assertTrue("no generation key may be created", provider.createdGenerations.isEmpty())
        assertEquals(
            "init must not call loadOrCreateKeyForGeneration on the existing-container path",
            0,
            provider.loadOrCreateKeyForGenerationCalls
        )
        assertSame(
            "the original key object must still occupy the gen-0 slot",
            key0,
            provider.slots[0]
        )
        assertTrue(
            "the existing container bytes must be untouched",
            file.readBytes().contentEquals(originalBytes)
        )
        assertAllEntriesReadable(store!!)
    }

    @Test
    fun existingGen1ContainerColdStartLoadsOnlyRotationAlias() {
        val file = newFile()
        val key1 = newAesKey()
        sealedGen(file, key1, generation = 1)
        val originalBytes = file.readBytes()
        val provider = AospModelKeyProvider().apply {
            slots[1] = key1
            containsAliasResult = true
        }

        val attempt = runCatching { newStore(file, provider) }
        val failure = attempt.exceptionOrNull()
        assertNull(
            "an existing gen-1 container must open from the rotation alias: $failure",
            failure
        )
        val store = attempt.getOrNull()

        assertEquals(
            "init must load the key for the header generation only",
            listOf(1),
            provider.loadExistingGenerations
        )
        assertEquals(
            "existing-container init must not call loadOrCreateKeyForGeneration",
            0,
            provider.loadOrCreateKeyForGenerationCalls
        )
        assertEquals(
            "existing-container init must not create a key",
            0,
            provider.createCalls
        )
        assertTrue("no generation key may be created", provider.createdGenerations.isEmpty())
        assertNull("the gen-0 slot must stay empty", provider.slots[0])
        assertTrue(
            "the existing container bytes must be untouched",
            file.readBytes().contentEquals(originalBytes)
        )
        assertAllEntriesReadable(store!!)
    }

    @Test
    fun existingContainerWithMissingKeyThrowsTransientUnrecoverableKeyExceptionWithoutCreating() {
        val file = newFile()
        val key0 = newAesKey()
        sealedGen(file, key0, generation = 0)
        val originalBytes = file.readBytes()
        val provider = AospModelKeyProvider().apply {
            containsAliasResult = false
        }

        val failure = runCatching { newStore(file, provider) }.exceptionOrNull()

        assertTrue(
            "an existing container whose master key is missing must fail with a plain " +
                "UnrecoverableKeyException: $failure",
            failure is UnrecoverableKeyException
        )
        val error = failure as UnrecoverableKeyException
        assertEquals(
            "the transient unavailable-key signal must be the plain type",
            "UnrecoverableKeyException",
            error.javaClass.simpleName
        )
        assertEquals(
            "the transient unavailable-key message is fixed",
            "Secret master key is unavailable",
            error.message
        )
        assertEquals(
            "a missing master key must be classified as possibly transient",
            SecretFailureKind.POSSIBLY_TRANSIENT,
            SecretFailureClassifier.classify(error)
        )
        assertFalse(
            "a missing master key must not be the permanent-unusable subclass",
            CredentialResilienceBridge.isPermanentlyUnusable(error)
        )
        assertEquals("a missing key must not cause creation", 0, provider.createCalls)
        assertTrue("no generation key may be created", provider.createdGenerations.isEmpty())
        assertEquals(
            "init must not call loadOrCreateKeyForGeneration on the existing-container path",
            0,
            provider.loadOrCreateKeyForGenerationCalls
        )
        assertTrue(
            "the existing container bytes must be untouched",
            file.readBytes().contentEquals(originalBytes)
        )
        assertSanitized(error.toString(), *credentialSecrets)
    }

    @Test
    fun existingGen1ContainerWithMissingKeyPassesHeaderGenerationToLoadExisting() {
        val file = newFile()
        val foreignKey = newAesKey()
        sealedGen(file, foreignKey, generation = 1)
        val originalBytes = file.readBytes()
        val provider = AospModelKeyProvider().apply {
            containsAliasResult = false
        }

        val failure = runCatching { newStore(file, provider) }.exceptionOrNull()

        assertTrue(
            "an existing gen-1 container whose key is missing must fail with a plain " +
                "UnrecoverableKeyException: $failure",
            failure is UnrecoverableKeyException
        )
        val error = failure as UnrecoverableKeyException
        assertEquals(
            "the transient unavailable-key signal must be the plain type",
            "UnrecoverableKeyException",
            error.javaClass.simpleName
        )
        assertEquals(
            "the transient unavailable-key message is fixed",
            "Secret master key is unavailable",
            error.message
        )
        assertEquals(
            "a missing master key must be classified as possibly transient",
            SecretFailureKind.POSSIBLY_TRANSIENT,
            SecretFailureClassifier.classify(error)
        )
        assertFalse(
            "a missing master key must not be the permanent-unusable subclass",
            CredentialResilienceBridge.isPermanentlyUnusable(error)
        )
        assertEquals(
            "a missing gen-1 key must be looked up with the header generation",
            listOf(1),
            provider.loadExistingGenerations
        )
        assertEquals("a missing gen-1 key must not create a key", 0, provider.createCalls)
        assertTrue("no generation key may be created", provider.createdGenerations.isEmpty())
        assertEquals(
            "init must not call loadOrCreateKeyForGeneration on the existing-container path",
            0,
            provider.loadOrCreateKeyForGenerationCalls
        )
        assertTrue(
            "the existing container bytes must be untouched",
            file.readBytes().contentEquals(originalBytes)
        )
        assertSanitized(error.toString(), *credentialSecrets)
    }

    @Test
    fun existingContainerWithTransientGetKeyThrowRetriesViaClassifierAndKeepsContainer() {
        val file = newFile()
        val key0 = newAesKey()
        sealedGen(file, key0, generation = 0)
        val originalBytes = file.readBytes()
        val provider = AospModelKeyProvider().apply {
            slots[0] = key0
            containsAliasResult = true
            getKeyFailuresRemaining = 1
        }
        val sleeps = mutableListOf<Long>()
        val messages = mutableListOf<String>()
        var resetCalls = 0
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

        val startup = SecretStartupBridge.createStartup(
            strings = strings,
            generalStore = InMemoryGeneralPrefsStore(),
            legacyReader = legacyReader,
            migrationTarget = migrationTarget,
            legacyDestroyer = { ContainerDestruction(filesGone = true, keyDeleted = true) },
            newDestroyer = { ContainerDestruction(filesGone = true, keyDeleted = true) },
            resetNewContainerFiles = {
                resetCalls += 1
                file.delete()
            },
            openNewStore = { newStore(file, provider) },
            legacyArtifactsPresent = { false },
            delaysMs = listOf(150L, 400L, 1000L),
            sleep = { sleeps += it },
            recordNonFatal = { tag, error -> messages += "$tag:${error.message}" }
        )
        val result = SecretStartupBridge.start(startup)

        assertEquals(
            "a transient getKey failure must be retried without resetting the existing container",
            0,
            resetCalls
        )
        assertEquals(
            "the transient failure must consume exactly the first backoff delay",
            listOf(150L),
            sleeps
        )
        assertEquals("the existing container must never create a master key", 0, provider.createCalls)
        assertTrue("no generation key may be created", provider.createdGenerations.isEmpty())
        assertEquals(
            "the existing key must be loaded once per attempt with the header generation",
            listOf(0, 0),
            provider.loadExistingGenerations
        )
        assertNull(
            "startup must succeed through the retry: $messages",
            SecretStartupBridge.resultInitFailure(result)
        )
        val store = SecretStartupBridge.resultSecretStore(result)
        assertAllEntriesReadable(store)
        assertTrue(
            "the existing container bytes must be untouched",
            file.readBytes().contentEquals(originalBytes)
        )
    }

    @Test
    fun existingContainerPathALoadsExistingKeyWithoutCallingLoadOrCreate() {
        val file = newFile()
        val key0 = newAesKey()
        sealedGen(file, key0, generation = 0)
        val originalBytes = file.readBytes()
        val provider = AospSingleKeyProvider(existingKey = key0, createKey = newAesKey())

        val attempt = runCatching { newSingleKeyStore(file, provider) }
        val failure = attempt.exceptionOrNull()
        assertNull(
            "a single-key provider must open an existing container through loadExistingKey: $failure",
            failure
        )
        val store = attempt.getOrNull()
        assertNotNull("the existing container must open", store)

        assertEquals(
            "an existing container must not call loadOrCreateKey",
            0,
            provider.loadOrCreateCalls
        )
        assertEquals(
            "an existing container must call loadExistingKey once",
            1,
            provider.loadExistingCalls
        )
        assertAllEntriesReadable(store!!)
        assertTrue(
            "the existing container bytes must be untouched",
            file.readBytes().contentEquals(originalBytes)
        )
    }

    @Test
    fun existingContainerPathANullExistingKeyThrowsTransientWithoutCreating() {
        val file = newFile()
        val key0 = newAesKey()
        sealedGen(file, key0, generation = 0)
        val originalBytes = file.readBytes()
        val provider = AospSingleKeyProvider(existingKey = null, createKey = newAesKey())

        val failure = runCatching { newSingleKeyStore(file, provider) }.exceptionOrNull()

        assertTrue(
            "an existing single-key container with no existing key must fail with a plain " +
                "UnrecoverableKeyException: $failure",
            failure is UnrecoverableKeyException
        )
        val error = failure as UnrecoverableKeyException
        assertEquals(
            "the transient unavailable-key signal must be the plain type",
            "UnrecoverableKeyException",
            error.javaClass.simpleName
        )
        assertEquals(
            "the transient unavailable-key message is fixed",
            "Secret master key is unavailable",
            error.message
        )
        assertEquals(
            "a missing master key must be classified as possibly transient",
            SecretFailureKind.POSSIBLY_TRANSIENT,
            SecretFailureClassifier.classify(error)
        )
        assertEquals(
            "a missing single key must not call loadOrCreateKey",
            0,
            provider.loadOrCreateCalls
        )
        assertEquals(
            "a missing single key must still be looked up through loadExistingKey",
            1,
            provider.loadExistingCalls
        )
        assertTrue(
            "the existing container bytes must be untouched",
            file.readBytes().contentEquals(originalBytes)
        )
        assertSanitized(error.toString(), *credentialSecrets)
    }

    @Test
    fun existingContainerPathAUsesLoadExistingKeyNotLoadOrCreateKeyResult() {
        val file = newFile()
        val key0 = newAesKey()
        sealedGen(file, key0, generation = 0)
        val provider = AospSingleKeyProvider(existingKey = key0, createKey = newAesKey())

        val attempt = runCatching { newSingleKeyStore(file, provider) }
        val failure = attempt.exceptionOrNull()
        assertNull(
            "the store must open with the key from loadExistingKey, not loadOrCreateKey: $failure",
            failure
        )
        val store = attempt.getOrNull()
        assertNotNull("the existing container must open", store)

        assertEquals(
            "an existing container must not call loadOrCreateKey",
            0,
            provider.loadOrCreateCalls
        )
        assertAllEntriesReadable(store!!)
    }

    @Test
    fun freshPathANoContainerCreationStillUsesLoadOrCreateKey() {
        val file = newFile()
        val key = newAesKey()
        val firstProvider = AospSingleKeyProvider(existingKey = null, createKey = key)

        val firstAttempt = runCatching { newSingleKeyStore(file, firstProvider) }
        val firstFailure = firstAttempt.exceptionOrNull()
        assertNull("a fresh single-key store must create its key: $firstFailure", firstFailure)
        val firstStore = firstAttempt.getOrNull()
        assertNotNull("a fresh single-key store must open", firstStore)

        assertEquals(
            "a fresh store must call loadOrCreateKey once",
            1,
            firstProvider.loadOrCreateCalls
        )
        assertEquals(
            "a fresh store must not call loadExistingKey",
            0,
            firstProvider.loadExistingCalls
        )
        firstStore!!.putString("zotero_api_key", "FRESH-VALUE")
        assertEquals("FRESH-VALUE", firstStore.getString("zotero_api_key"))

        val reopenedProvider = AospSingleKeyProvider(existingKey = key, createKey = key)
        val reopenedAttempt = runCatching { newSingleKeyStore(file, reopenedProvider) }
        val reopenedFailure = reopenedAttempt.exceptionOrNull()
        assertNull("reopening the fresh container must succeed: $reopenedFailure", reopenedFailure)
        val reopened = reopenedAttempt.getOrNull()
        assertNotNull("the reopened store must exist", reopened)

        assertEquals(
            "reopening an existing container must call loadExistingKey once",
            1,
            reopenedProvider.loadExistingCalls
        )
        assertEquals(
            "reopening an existing container must not call loadOrCreateKey",
            0,
            reopenedProvider.loadOrCreateCalls
        )
        assertEquals("FRESH-VALUE", reopened!!.getString("zotero_api_key"))
    }

    @Test
    fun existingPathALegacyZrscFileThrowsCorruptedExceptionBeforeLoadingKey() {
        val file = newFile()
        val zrscBytes = byteArrayOf(
            'Z'.code.toByte(),
            'R'.code.toByte(),
            'S'.code.toByte(),
            'C'.code.toByte(),
            1.toByte()
        ) + ByteArray(40)
        file.writeBytes(zrscBytes)
        val provider = AospSingleKeyProvider(existingKey = newAesKey(), createKey = newAesKey())

        val failure = runCatching { newSingleKeyStore(file, provider) }.exceptionOrNull()

        assertTrue(
            "a non-versioned legacy container must be rejected as corrupted: $failure",
            failure is SecretContainerCorruptedException
        )
        assertEquals(
            "the corrupted container message is fixed",
            "Corrupted secret container: unsupported format",
            failure!!.message
        )
        assertEquals(
            "an existing non-versioned container must be rejected before loadOrCreateKey",
            0,
            provider.loadOrCreateCalls
        )
        assertEquals(
            "an existing non-versioned container must be rejected before loadExistingKey",
            0,
            provider.loadExistingCalls
        )
        assertTrue(
            "the rejected container bytes must be unchanged",
            file.readBytes().contentEquals(zrscBytes)
        )
    }
}

private fun newAesKey(): SecretKey =
    KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

private fun ureFailure(message: String, cause: Throwable): UnrecoverableKeyException =
    UnrecoverableKeyException(message).also { it.initCause(cause) }

/**
 * Models the AOSP Keystore behaviour the production provider sees across API levels: generation
 * `g` maps to slot `g % 2` (primary/rotation aliases), `containsKeyForGeneration` returns a
 * scripted `containsAlias` answer that may be a false negative, and `getKey` can throw transient
 * failures. `loadOrCreateKeyForGeneration` deliberately mirrors the baseline production provider's
 * `containsAlias` precondition so the pre-fix overwrite reproduces on the baseline; the fixed init
 * path calls `loadExistingKeyForGeneration` directly and never touches `containsAlias`.
 */
private class AospModelKeyProvider : GenerationSecretKeyProvider {
    val slots = arrayOfNulls<SecretKey>(2)
    var containsAliasResult: Boolean = false
    var getKeyFailuresRemaining: Int = 0
    var getKeyFailureSupplier: () -> Throwable = {
        ureFailure(
            "Failed to obtain information about key",
            KeyStoreException("transient keystore service error")
        )
    }
    val createdGenerations = mutableListOf<Int>()
    val loadExistingGenerations = mutableListOf<Int>()
    var loadOrCreateKeyForGenerationCalls = 0
    var createCalls = 0
    val deletedGenerations = mutableListOf<Int>()
    var deleteKeyForGenerationCalls = 0
    var containsKeyForGenerationCalls = 0

    override fun createKeyForGeneration(generation: Int): SecretKey {
        createCalls++
        createdGenerations += generation
        val created = newAesKey()
        slots[generation % 2] = created
        return created
    }

    override fun loadExistingKeyForGeneration(generation: Int): SecretKey? {
        loadExistingGenerations += generation
        if (getKeyFailuresRemaining > 0) {
            getKeyFailuresRemaining--
            throw getKeyFailureSupplier()
        }
        return slots[generation % 2]
    }

    override fun loadOrCreateKeyForGeneration(generation: Int): SecretKey {
        loadOrCreateKeyForGenerationCalls++
        if (!containsAliasResult) return createKeyForGeneration(generation)
        return loadExistingKeyForGeneration(generation) ?: createKeyForGeneration(generation)
    }

    override fun deleteKeyForGeneration(generation: Int): Boolean {
        deleteKeyForGenerationCalls++
        deletedGenerations += generation
        slots[generation % 2] = null
        return true
    }

    override fun containsKeyForGeneration(generation: Int): Boolean {
        containsKeyForGenerationCalls++
        return containsAliasResult
    }

    override fun loadExistingKey(): SecretKey? = loadExistingKeyForGeneration(0)

    override fun loadOrCreateKey(): SecretKey = loadOrCreateKeyForGeneration(0)

    override fun deleteKey(): Boolean {
        slots[0] = null
        slots[1] = null
        return true
    }

    override fun containsKey(): Boolean = containsKeyForGeneration(0)

    override fun hardwareStatus(): SecretKeyHardwareStatus =
        SecretKeyHardwareStatus(insideSecureHardware = false, strongBoxBacked = false)

    override fun hardwareStatusForGeneration(generation: Int): SecretKeyHardwareStatus =
        SecretKeyHardwareStatus(insideSecureHardware = false, strongBoxBacked = false)
}

/** Models the single-key [SecretKeyProvider] seam, which keeps separate load and create results. */
private class AospSingleKeyProvider(
    private val existingKey: SecretKey?,
    private val createKey: SecretKey
) : SecretKeyProvider {
    var loadExistingCalls = 0
    var loadOrCreateCalls = 0

    override fun loadExistingKey(): SecretKey? {
        loadExistingCalls++
        return existingKey
    }

    override fun loadOrCreateKey(): SecretKey {
        loadOrCreateCalls++
        return createKey
    }

    override fun deleteKey(): Boolean = true

    override fun containsKey(): Boolean = existingKey != null

    override fun hardwareStatus(): SecretKeyHardwareStatus =
        SecretKeyHardwareStatus(insideSecureHardware = false, strongBoxBacked = false)
}
