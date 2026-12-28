package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.io.IOException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory

/** Android Keystore alias of the new master key, separate from the legacy Tink alias. */
internal const val NEW_SECRET_KEY_ALIAS = "zoteroreader_secret_master_v2"

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val AES_ALGORITHM = "AES"

/** Hardware placement of the master key as reported by the Keystore. */
internal data class SecretKeyHardwareStatus(
    val insideSecureHardware: Boolean,
    val strongBoxBacked: Boolean
)

/** Key management seam so store behaviour can be tested on the JVM with software AES keys. */
internal interface SecretKeyProvider {
    fun loadOrCreateKey(): SecretKey

    /**
     * Loads the existing master key without creating an alias when none exists. Read-only
     * inspection paths use this so checking a container never changes Keystore state. Providers
     * with side effects or without a reliable alias-presence check must override this; the production
     * provider does (generation 0).
     */
    fun loadExistingKey(): SecretKey? = if (containsKey()) loadOrCreateKey() else null

    fun deleteKey(): Boolean

    fun containsKey(): Boolean

    fun hardwareStatus(): SecretKeyHardwareStatus
}

/**
 * Optional capability for providers that keep one Keystore alias per key generation. The
 * production [AndroidKeystoreSecretKeyProvider] implements it so master-key rotation can create
 * the next generation key without destroying the current one first: the new container is sealed,
 * atomically written and verified before the previous generation key is deleted. Providers that
 * only implement the single-key seam keep the legacy two-pass rotation path.
 */
internal interface GenerationSecretKeyProvider : SecretKeyProvider {
    fun createKeyForGeneration(generation: Int): SecretKey

    fun loadOrCreateKeyForGeneration(generation: Int): SecretKey

    fun loadExistingKeyForGeneration(generation: Int): SecretKey?

    fun deleteKeyForGeneration(generation: Int): Boolean

    fun containsKeyForGeneration(generation: Int): Boolean

    fun hardwareStatusForGeneration(generation: Int): SecretKeyHardwareStatus
}

/**
 * Requests a StrongBox-backed key when the device advertises StrongBox, falling back to a regular
 * Android Keystore key only when key creation fails. Errors bubble up without credential data.
 */
internal object StrongBoxKeyPolicy {
    fun createKey(supportsStrongBox: Boolean, generate: (Boolean) -> SecretKey): SecretKey {
        if (supportsStrongBox) {
            return try {
                generate(true)
            } catch (_: Exception) {
                generate(false)
            }
        }
        return generate(false)
    }
}

/**
 * Production [SecretKeyProvider] backed by Android Keystore.
 *
 * The AES-256-GCM master key keeps randomized encryption required: callers encrypt without
 * supplying an IV and [AndroidGcmCipher] takes the generated nonce from the cipher.
 */
internal class AndroidKeystoreSecretKeyProvider(
    private val context: Context,
    private val alias: String = NEW_SECRET_KEY_ALIAS
) : GenerationSecretKeyProvider {

    /** Even generations use the primary alias, odd generations the separate rotation alias. */
    private fun aliasForGeneration(generation: Int): String {
        require(generation >= 0) { "Invalid secret key generation" }
        return if (generation % 2 == 0) alias else "${alias}_rotation"
    }

    override fun loadOrCreateKey(): SecretKey = loadOrCreateKeyForGeneration(0)

    override fun loadExistingKey(): SecretKey? = loadExistingKeyForGeneration(0)

    override fun loadOrCreateKeyForGeneration(generation: Int): SecretKey {
        loadExistingKeyForGeneration(generation)?.let { return it }
        return createKeyForGeneration(generation)
    }

    override fun loadExistingKeyForGeneration(generation: Int): SecretKey? {
        val targetAlias = aliasForGeneration(generation)
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(targetAlias, null)
        if (existing is SecretKey && existing.algorithm.equals(AES_ALGORITHM, ignoreCase = true)) {
            return existing
        }
        if (existing == null) return null
        throw SecretKeyPermanentlyUnusableException(SecretFailureMessages.MASTER_KEY_NOT_AES)
    }

    override fun createKeyForGeneration(generation: Int): SecretKey {
        val targetAlias = aliasForGeneration(generation)
        val supportsStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        }.getOrDefault(false)
        return StrongBoxKeyPolicy.createKey(supportsStrongBox) { requestStrongBox ->
            generateAesKey(targetAlias, requestStrongBox)
        }
    }

    private fun generateAesKey(targetAlias: String, requestStrongBox: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            targetAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
        if (requestStrongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            builder.setIsStrongBoxBacked(true)
        }
        generator.init(builder.build())
        return generator.generateKey()
    }

    /** Deletes both generation aliases so a destroyed container cannot be opened by either. */
    override fun deleteKey(): Boolean {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            var allDeleted = true
            for (generation in 0..1) {
                val generationAlias = aliasForGeneration(generation)
                if (!deleteAliasAndVerify(keyStore, generationAlias)) {
                    allDeleted = false
                }
            }
            allDeleted
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("secret_container_master_key_delete", t)
            false
        }
    }

    override fun deleteKeyForGeneration(generation: Int): Boolean {
        val targetAlias = aliasForGeneration(generation)
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            deleteAliasAndVerify(keyStore, targetAlias)
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("secret_container_master_key_delete", t)
            false
        }
    }

    override fun containsKey(): Boolean {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (0..1).any { generation -> keyStore.getKey(aliasForGeneration(generation), null) != null }
        } catch (t: Throwable) {
            // Conservative: without proof the alias is gone, assume the key may still exist.
            SafeCrashRecorder.recordNonFatal("secret_container_master_key_check", t)
            true
        }
    }

    override fun containsKeyForGeneration(generation: Int): Boolean {
        val targetAlias = aliasForGeneration(generation)
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            keyStore.getKey(targetAlias, null) != null
        } catch (t: Throwable) {
            // Conservative: without proof the alias is gone, assume the key may still exist.
            SafeCrashRecorder.recordNonFatal("secret_container_master_key_check", t)
            true
        }
    }

    private fun deleteAliasAndVerify(keyStore: KeyStore, targetAlias: String): Boolean {
        var deleteReturnedNormally = false
        try {
            keyStore.deleteEntry(targetAlias)
            deleteReturnedNormally = true
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("secret_container_master_key_delete", t)
        }
        val stillPresent: Boolean? = try {
            keyStore.getKey(targetAlias, null) != null
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("secret_container_master_key_check", t)
            null
        }
        return isAliasDeletionProven(deleteReturnedNormally, stillPresent, Build.VERSION.SDK_INT)
    }

    override fun hardwareStatus(): SecretKeyHardwareStatus = hardwareStatusForGeneration(0)

    override fun hardwareStatusForGeneration(generation: Int): SecretKeyHardwareStatus {
        val targetAlias = aliasForGeneration(generation)
        return runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val secretKey = keyStore.getKey(targetAlias, null) as? SecretKey
                ?: return@runCatching SecretKeyHardwareStatus(
                    insideSecureHardware = false,
                    strongBoxBacked = false
                )
            val factory = SecretKeyFactory.getInstance(secretKey.algorithm, ANDROID_KEYSTORE)
            val keyInfo = factory.getKeySpec(secretKey, KeyInfo::class.java) as? KeyInfo
                ?: return@runCatching SecretKeyHardwareStatus(
                    insideSecureHardware = false,
                    strongBoxBacked = false
                )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val isStrongBox = keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
                val isHardware = isStrongBox ||
                    keyInfo.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT
                SecretKeyHardwareStatus(
                    insideSecureHardware = isHardware,
                    strongBoxBacked = isStrongBox
                )
            } else {
                @Suppress("DEPRECATION")
                SecretKeyHardwareStatus(
                    insideSecureHardware = keyInfo.isInsideSecureHardware,
                    strongBoxBacked = false
                )
            }
        }.getOrDefault(SecretKeyHardwareStatus(insideSecureHardware = false, strongBoxBacked = false))
    }
}

/**
 * Persistent [SecretStore] over the versioned AES-256-GCM container.
 *
 * Every write reads the current container, applies the change to a copy, seals the whole map with
 * a fresh nonce and atomically replaces the file; a failed write leaves the old file untouched and
 * throws a sanitized IOException. Reads decrypt the container each time, so no plaintext is kept in
 * memory between operations and corruption surfaces on the call that touches it. The constructor
 * loads/creates the key and probes an existing container so initialization failures can be
 * classified by [SecretInitRetry] before use.
 *
 * With a [GenerationSecretKeyProvider] the container header records the key generation and the AAD
 * binds it. Rotating the master key creates the next generation key in its own Keystore alias,
 * writes and verifies the re-sealed container atomically, and only then deletes the previous
 * generation key. A crash or write failure before that point leaves the previous container and its
 * key intact, and a failed old-key deletion leaves the verified new container readable while the
 * cleanup is retried on the next operation or launch.
 */
internal class KeystoreSecretStore @JvmOverloads constructor(
    private val storage: SecretContainerStorage,
    private val keyProvider: SecretKeyProvider,
    override val strings: AppStrings,
    private val cipher: GcmCipher = AndroidGcmCipher,
    private val lock: Any = Any(),
    private val rollbackGuard: SecretRollbackGuard = defaultSecretRollbackGuard(storage)
) : SecretStore, BatchSecretReader {

    private val generationProvider: GenerationSecretKeyProvider? =
        keyProvider as? GenerationSecretKeyProvider

    private var masterKey: SecretKey

    @Volatile
    private var activeGeneration: Int = 0

    @Volatile
    private var activeEpoch: Long = 0L

    @Volatile
    private var pendingStaleGenerationCleanup: Int? = null

    @Volatile
    private var pendingPostReadOldKeyCleanup: Int? = null

    private var pendingCleanupReported: Boolean = false

    private val legacyHardwareStatus: SecretKeyHardwareStatus by lazy(LazyThreadSafetyMode.NONE) {
        keyProvider.hardwareStatus()
    }

    private data class HardwareStatusCache(
        val generation: Int,
        val status: SecretKeyHardwareStatus
    )

    @Volatile
    private var hardwareStatusCache: HardwareStatusCache? = null

    init {
        val provider = generationProvider
        if (provider == null) {
            val bytes = if (storage.exists()) storage.read() else null
            if (bytes == null) {
                masterKey = keyProvider.loadOrCreateKey()
            } else {
                val header = SecretContainerFormat.inspectHeader(bytes)
                if (!header.versioned) {
                    throw SecretContainerCorruptedException(
                        "Corrupted secret container: unsupported format"
                    )
                }
                masterKey = keyProvider.loadExistingKey()
                    ?: throw UnrecoverableKeyException(SecretFailureMessages.MASTER_KEY_UNAVAILABLE)
                openVersionedContainer(bytes, masterKey)
            }
        } else {
            val bytes = if (storage.exists()) storage.read() else null
            if (bytes == null) {
                // The only init path allowed to create a generation-0 key: no container exists.
                activeGeneration = 0
                activeEpoch = 0L
                masterKey = provider.loadOrCreateKeyForGeneration(0)
            } else {
                val header = SecretContainerFormat.inspectHeader(bytes)
                if (!header.versioned) {
                    throw SecretContainerCorruptedException(
                        "Corrupted secret container: unsupported format"
                    )
                }
                activeGeneration = header.generation
                masterKey = provider.loadExistingKeyForGeneration(header.generation)
                    ?: throw UnrecoverableKeyException(SecretFailureMessages.MASTER_KEY_UNAVAILABLE)
                openVersionedContainer(bytes, masterKey)
            }
            cleanupStaleGenerationKeysAfterOpen(provider)
        }
    }

    private fun openVersionedContainer(
        bytes: ByteArray,
        key: SecretKey
    ): Map<String, SecretEntry> {
        val header = SecretContainerFormat.inspectHeader(bytes)
        if (!header.versioned) {
            throw SecretContainerCorruptedException(
                "Corrupted secret container: unsupported format"
            )
        }
        val entries = SecretContainerFormat.openVersioned(bytes, key, cipher)
        validateContainerEpoch(header)
        activeEpoch = maxOf(activeEpoch, header.epoch)
        recordEpochFloor(activeEpoch)
        return entries
    }

    private fun validateContainerEpoch(header: SecretContainerHeader) {
        val floor = rollbackGuard.floor() ?: 0L
        if (header.epoch < floor) {
            throw SecretContainerCorruptedException(
                "Corrupted secret container: replayed container"
            )
        }
    }

    private fun nextEpoch(): Long {
        val floor = rollbackGuard.floor() ?: 0L
        val base = maxOf(activeEpoch, floor)
        if (base >= Long.MAX_VALUE) {
            throw IOException("Secret container write epoch exhausted")
        }
        return base + 1
    }

    private fun recordEpochFloor(epoch: Long) {
        val recorded = try {
            rollbackGuard.record(epoch)
        } catch (t: Throwable) {
            recordRotationFailure("epoch", t)
            false
        }
        if (!recorded) {
            recordRotationFailure(
                "epoch",
                IllegalStateException("Secret container epoch floor was not recorded")
            )
        }
    }

    override val isHardwareBackedPersistent: Boolean = true

    override val supportsAtomicBatchWrites: Boolean = true

    override val isInsideSecureHardware: Boolean
        get() = currentHardwareStatus().insideSecureHardware

    override val isStrongBoxBacked: Boolean
        get() = currentHardwareStatus().strongBoxBacked

    override val runtimeFailureError: String? = null

    private fun currentHardwareStatus(): SecretKeyHardwareStatus {
        val provider = generationProvider ?: return legacyHardwareStatus
        val generation = activeGeneration
        hardwareStatusCache?.takeIf { it.generation == generation }?.let { return it.status }
        val status = provider.hardwareStatusForGeneration(generation)
        if (activeGeneration == generation) {
            hardwareStatusCache = HardwareStatusCache(generation, status)
        }
        return status
    }

    override fun readBatch(request: SecretBatchRequest): SecretBatchResult {
        return synchronized(lock) {
            cleanupPendingGenerationKey()
            val entries = loadEntries()
            val values = LinkedHashMap<String, SecretBatchValue>(
                request.stringKeys.size + request.longKeys.size
            )
            request.stringKeys.forEach { key ->
                val value = (entries[key] as? SecretEntry.Text)?.value
                values[key] = SecretBatchValue.Text(value)
            }
            request.longKeys.forEach { key ->
                val value = (entries[key] as? SecretEntry.Number)?.value
                    ?: request.longDefaults[key]
                    ?: 0L
                values[key] = SecretBatchValue.Number(value)
            }
            SecretBatchResult(values)
        }
    }

    override fun writeBatch(batch: SecretWriteBatch): SecretBatchCommitOutcome {
        return synchronized(lock) {
            cleanupPendingGenerationKey()
            val entries = loadEntries().toMutableMap()
            applyMutations(entries, batch.mutations)
            persist(entries)
            SecretBatchCommitOutcome.PERSISTED
        }
    }

    private fun applyMutations(entries: MutableMap<String, SecretEntry>, mutations: List<SecretMutation>) {
        mutations.forEach { mutation ->
            when (mutation) {
                is SecretMutation.PutString -> when (val value = mutation.value) {
                    null -> entries.remove(mutation.key)
                    else -> entries[mutation.key] = SecretEntry.Text(value)
                }
                is SecretMutation.PutLong -> when (val value = mutation.value) {
                    null -> entries.remove(mutation.key)
                    else -> entries[mutation.key] = SecretEntry.Number(value)
                }
                is SecretMutation.Remove -> entries.remove(mutation.key)
            }
        }
    }

    override fun getString(key: String): String? = synchronized(lock) {
        cleanupPendingGenerationKey()
        when (val entry = loadEntries()[key]) {
            is SecretEntry.Text -> entry.value
            else -> null
        }
    }

    override fun putString(key: String, value: String?) {
        synchronized(lock) {
            cleanupPendingGenerationKey()
            val entries = loadEntries().toMutableMap()
            if (value == null) {
                entries.remove(key)
            } else {
                entries[key] = SecretEntry.Text(value)
            }
            persist(entries)
        }
    }

    override fun getLong(key: String, defaultValue: Long): Long = synchronized(lock) {
        cleanupPendingGenerationKey()
        when (val entry = loadEntries()[key]) {
            is SecretEntry.Number -> entry.value
            else -> defaultValue
        }
    }

    override fun putLong(key: String, value: Long) {
        synchronized(lock) {
            cleanupPendingGenerationKey()
            val entries = loadEntries().toMutableMap()
            entries[key] = SecretEntry.Number(value)
            persist(entries)
        }
    }

    override fun removeKeys(vararg keys: String) {
        synchronized(lock) {
            cleanupPendingGenerationKey()
            val entries = loadEntries().toMutableMap()
            keys.forEach { entries.remove(it) }
            persist(entries)
        }
    }

    override fun removeCredentials(vararg keys: String): CredentialRemoval {
        synchronized(lock) {
            cleanupPendingGenerationKey()
            val provider = generationProvider
            if (provider == null) {
                val entries = loadEntries().toMutableMap()
                keys.forEach { entries.remove(it) }
                persist(entries)
                rotateMasterKeyAndPersistLegacy(entries)
                return CredentialRemoval.PERSISTED
            }
            val (current, previousBytes) = loadEntriesAndBytes()
            val entries = current.toMutableMap()
            keys.forEach { entries.remove(it) }
            rotateGenerationAndPersist(
                provider = provider,
                entries = entries,
                previousBytes = previousBytes,
                failOnCleanup = false
            )
        }
        return CredentialRemoval.PERSISTED
    }

    override fun clearAll() {
        synchronized(lock) {
            cleanupPendingGenerationKey()
            val provider = generationProvider
            if (provider == null) {
                val entries = emptyMap<String, SecretEntry>()
                persist(entries)
                rotateMasterKeyAndPersistLegacy(entries)
                return
            }
            val (_, previousBytes) = loadEntriesAndBytes()
            rotateGenerationAndPersist(
                provider = provider,
                entries = emptyMap(),
                previousBytes = previousBytes,
                failOnCleanup = true
            )
        }
    }

    override fun wipeAllSecrets(): SecretWipeResult {
        return try {
            clearAll()
            SecretWipeResult(memoryCleared = true, diskCleared = true)
        } catch (t: Throwable) {
            SecretWipeResult(
                memoryCleared = false,
                diskCleared = false,
                failure = strings.format(
                    R.string.settings_secret_container_clear_failed,
                    secretErrorTypeName(t)
                )
            )
        }
    }

    private fun loadEntries(): Map<String, SecretEntry> = loadEntriesAndBytes().first

    private fun loadEntriesAndBytes(): Pair<Map<String, SecretEntry>, ByteArray?> {
        val bytes = storage.read() ?: return emptyMap<String, SecretEntry>() to null
        val header = SecretContainerFormat.inspectHeader(bytes)
        if (!header.versioned) {
            throw SecretContainerCorruptedException(
                "Corrupted secret container: unsupported format"
            )
        }
        val provider = generationProvider
        if (provider != null && header.generation != activeGeneration) {
            throw AEADBadTagException("Secret container key generation mismatch")
        }
        val entries = SecretContainerFormat.openVersioned(bytes, masterKey, cipher)
        validateContainerEpoch(header)
        if (header.epoch > activeEpoch) {
            activeEpoch = header.epoch
            recordEpochFloor(activeEpoch)
        }
        val postReadCleanup = pendingPostReadOldKeyCleanup
        if (postReadCleanup != null) {
            pendingPostReadOldKeyCleanup = null
            if (postReadCleanup % 2 != activeGeneration % 2) {
                deleteGenerationKeyBestEffort(provider!!, postReadCleanup)
            }
        }
        return entries to bytes
    }

    private fun persist(entries: Map<String, SecretEntry>) {
        val epoch = nextEpoch()
        val container = SecretContainerFormat.sealVersioned(
            entries,
            masterKey,
            activeGeneration,
            cipher,
            epoch
        )
        storage.writeAtomically(container)
        activeEpoch = epoch
        recordEpochFloor(epoch)
    }

    /**
     * Legacy single-key rotation for providers without [GenerationSecretKeyProvider]: persist
     * the new state with the old key, then replace the single key and reseal. Production uses
     * [rotateGenerationAndPersist] instead.
     */
    private fun rotateMasterKeyAndPersistLegacy(entries: Map<String, SecretEntry>) {
        val deleted = try {
            keyProvider.deleteKey()
        } catch (_: Throwable) {
            false
        }
        val stillPresent = if (!deleted) {
            true
        } else {
            try {
                keyProvider.containsKey()
            } catch (_: Throwable) {
                true
            }
        }
        if (!deleted || stillPresent) {
            throw IOException("Failed to rotate secret master key")
        }
        val rotatedKey = try {
            keyProvider.loadOrCreateKey()
        } catch (_: Throwable) {
            throw IOException("Failed to rotate secret master key")
        }
        masterKey = rotatedKey
        persist(entries)
    }

    /**
     * Crash-safe restart-free rotation over two key generations:
     * 1. create the next generation key in a separate Keystore alias while the old key stays;
     * 2. seal the new state with the new key and generation, write it atomically and read it back;
     * 3. switch in-memory state, then delete the old generation key. If that last deletion fails,
     *    the verified new container stays readable and the cleanup is retried later.
     * A failure while creating, sealing or writing leaves the previous container and its key
     * intact. A verification failure is retried once, then rolls back to the previous bytes; if
     * the rollback write also fails, the new key stays active and the old key is only cleaned up
     * after a later verified read.
     */
    private fun rotateGenerationAndPersist(
        provider: GenerationSecretKeyProvider,
        entries: Map<String, SecretEntry>,
        previousBytes: ByteArray?,
        failOnCleanup: Boolean
    ) {
        val oldGeneration = activeGeneration
        if (oldGeneration >= MAX_SECRET_KEY_GENERATION) {
            recordRotationFailure("create", IllegalStateException("Generation limit reached"))
            throw IOException("Failed to rotate secret master key")
        }
        val nextGeneration = oldGeneration + 1
        val newKey = try {
            provider.createKeyForGeneration(nextGeneration)
        } catch (t: Throwable) {
            recordRotationFailure("create", t)
            throw IOException("Failed to rotate secret master key")
        }
        // Creating the target generation key replaces any orphan in that alias slot, resolving a
        // previously pending cleanup of the same slot.
        pendingStaleGenerationCleanup = null
        pendingCleanupReported = false
        val pending = pendingPostReadOldKeyCleanup
        if (pending != null && pending % 2 == nextGeneration % 2) {
            pendingPostReadOldKeyCleanup = null
        }
        val nextEpoch = try {
            nextEpoch()
        } catch (t: Throwable) {
            deleteGenerationKeyBestEffort(provider, nextGeneration)
            recordRotationFailure("seal", t)
            throw IOException("Failed to rotate secret master key")
        }
        val sealed = try {
            SecretContainerFormat.sealVersioned(
                entries,
                newKey,
                nextGeneration,
                cipher,
                nextEpoch
            )
        } catch (t: Throwable) {
            deleteGenerationKeyBestEffort(provider, nextGeneration)
            recordRotationFailure("seal", t)
            throw IOException("Failed to rotate secret master key")
        }
        var written = false
        try {
            storage.writeAtomically(sealed)
            written = true
            verifyWrittenContainer(storage, newKey, entries)
        } catch (t: Throwable) {
            if (!written) {
                deleteGenerationKeyBestEffort(provider, nextGeneration)
                recordRotationFailure("write", t)
                throw IOException("Failed to rotate secret master key")
            }
            // The atomic write returned success; retry a read and authentication once in case
            // the readback failure was transient rather than rolling the removal back.
            if (tryAdoptWrittenContainer(newKey, entries)) {
                masterKey = newKey
                activeGeneration = nextGeneration
                activeEpoch = nextEpoch
                recordEpochFloor(nextEpoch)
                deleteOldGenerationAfterCommit(provider, oldGeneration, failOnCleanup)
                return
            }
            if (restorePreviousContainer(previousBytes)) {
                deleteGenerationKeyBestEffort(provider, nextGeneration)
                recordRotationFailure("verify", t)
                throw IOException("Failed to rotate secret master key")
            }
            // The new container write succeeded atomically, but both verification and restoring
            // the previous bytes failed. Keep the new key and active generation so the written
            // container stays readable once reads recover; keep the old key until a verified read
            // succeeds, then clean it up.
            recordRotationFailure("verify", t)
            masterKey = newKey
            activeGeneration = nextGeneration
            activeEpoch = nextEpoch
            recordEpochFloor(nextEpoch)
            pendingPostReadOldKeyCleanup = oldGeneration
            if (failOnCleanup) {
                throw IOException("Failed to rotate secret master key")
            }
            return
        }
        masterKey = newKey
        activeGeneration = nextGeneration
        activeEpoch = nextEpoch
        recordEpochFloor(nextEpoch)
        deleteOldGenerationAfterCommit(provider, oldGeneration, failOnCleanup)
    }

    private fun deleteOldGenerationAfterCommit(
        provider: GenerationSecretKeyProvider,
        oldGeneration: Int,
        failOnCleanup: Boolean
    ) {
        val cleaned = deleteGenerationKeyBestEffort(provider, oldGeneration)
        if (!cleaned && failOnCleanup) {
            throw IOException("Failed to rotate secret master key")
        }
    }

    private fun restorePreviousContainer(previousBytes: ByteArray?): Boolean {
        return try {
            if (previousBytes != null) {
                storage.writeAtomically(previousBytes)
                true
            } else {
                val deleted = storage.delete()
                if (!deleted) {
                    recordRotationFailure(
                        "rollback",
                        IllegalStateException("Secret container rollback deletion failed")
                    )
                }
                deleted
            }
        } catch (t: Throwable) {
            recordRotationFailure("rollback", t)
            false
        }
    }

    private fun verifyWrittenContainer(
        storage: SecretContainerStorage,
        newKey: SecretKey,
        entries: Map<String, SecretEntry>
    ) {
        val readBack = storage.read()
            ?: throw IOException("Secret container verification failed")
        val opened = SecretContainerFormat.openVersioned(readBack, newKey, cipher)
        if (opened != entries) {
            throw IOException("Secret container verification failed")
        }
    }

    private fun tryAdoptWrittenContainer(
        newKey: SecretKey,
        entries: Map<String, SecretEntry>
    ): Boolean {
        return try {
            verifyWrittenContainer(storage, newKey, entries)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun cleanupStaleGenerationKeysAfterOpen(provider: GenerationSecretKeyProvider) {
        val otherGeneration = if (activeGeneration % 2 == 0) 1 else 0
        val present = try {
            provider.containsKeyForGeneration(otherGeneration)
        } catch (t: Throwable) {
            recordRotationFailure("check", t)
            pendingStaleGenerationCleanup = otherGeneration
            pendingCleanupReported = false
            reportPendingCleanup()
            return
        }
        if (!present) {
            clearPendingCleanupMatching(otherGeneration)
            return
        }
        deleteGenerationKeyBestEffort(provider, otherGeneration)
    }

    private fun cleanupPendingGenerationKey() {
        val provider = generationProvider ?: return
        val pending = pendingStaleGenerationCleanup ?: return
        val deleted = try {
            provider.deleteKeyForGeneration(pending)
        } catch (_: Throwable) {
            false
        }
        val stillPresent = if (!deleted) {
            true
        } else {
            try {
                provider.containsKeyForGeneration(pending)
            } catch (_: Throwable) {
                true
            }
        }
        if (!stillPresent) {
            pendingStaleGenerationCleanup = null
            pendingCleanupReported = false
        }
    }

    private fun deleteGenerationKeyBestEffort(
        provider: GenerationSecretKeyProvider,
        generation: Int
    ): Boolean {
        val deleted = try {
            provider.deleteKeyForGeneration(generation)
        } catch (t: Throwable) {
            recordRotationFailure("delete", t)
            false
        }
        val stillPresent = if (!deleted) {
            true
        } else {
            try {
                provider.containsKeyForGeneration(generation)
            } catch (t: Throwable) {
                recordRotationFailure("check", t)
                true
            }
        }
        if (!deleted || stillPresent) {
            pendingStaleGenerationCleanup = generation
            reportPendingCleanup()
            return false
        }
        clearPendingCleanupMatching(generation)
        return true
    }

    private fun clearPendingCleanupMatching(generation: Int) {
        val pending = pendingStaleGenerationCleanup
        if (pending != null && pending % 2 == generation % 2) {
            pendingStaleGenerationCleanup = null
            pendingCleanupReported = false
        }
    }

    private fun reportPendingCleanup() {
        if (pendingCleanupReported) return
        pendingCleanupReported = true
        SafeCrashRecorder.recordNonFatal(
            "secret_container_old_key_cleanup",
            IllegalStateException("Old secret container master key cleanup is pending")
        )
    }

    private fun recordRotationFailure(stage: String, error: Throwable) {
        val type = secretErrorTypeName(error)
        SafeCrashRecorder.recordNonFatal(
            "secret_container_key_rotation",
            IllegalStateException("Secret container key rotation failed ($stage, $type)")
        )
    }

    private companion object {
        const val MAX_SECRET_KEY_GENERATION = 1_000_000_000
    }
}

/**
 * True only when a master-key alias is provably deleted: `getKey` returned null and either
 * `deleteEntry` returned normally or the device runs API 31 (S) or later, where a missing alias
 * maps to a successful deletion. A surviving key or a throwing `getKey` never proves deletion.
 */
internal fun isAliasDeletionProven(
    deleteReturnedNormally: Boolean,
    stillPresent: Boolean?,
    sdkInt: Int = Build.VERSION.SDK_INT
): Boolean = stillPresent == false && (deleteReturnedNormally || sdkInt >= Build.VERSION_CODES.S)

/**
 * Destroys the new container file (including its temp sibling) and its master key alias. Only the
 * new artifacts are touched; the legacy container and legacy alias are left alone. Failures are
 * reported in the returned [ContainerDestruction] and recorded sanitized, never with credential
 * contents.
 */
internal fun destroySecretContainer(
    storage: SecretContainerStorage,
    keyProvider: SecretKeyProvider
): ContainerDestruction {
    var filesGone = false
    try {
        filesGone = storage.delete()
        if (!filesGone) {
            SafeCrashRecorder.recordNonFatal(
                "secret_container_file_delete",
                IllegalStateException("Secret container file still present on disk")
            )
        }
    } catch (t: Throwable) {
        SafeCrashRecorder.recordNonFatal("secret_container_file_delete", t)
        filesGone = false
    }

    var keyDeleted = false
    try {
        val deleted = keyProvider.deleteKey()
        val stillPresent = keyProvider.containsKey()
        keyDeleted = deleted && !stillPresent
        if (!keyDeleted) {
            SafeCrashRecorder.recordNonFatal(
                "secret_container_master_key_delete",
                IllegalStateException("Secret container master key could not be deleted")
            )
        }
    } catch (t: Throwable) {
        SafeCrashRecorder.recordNonFatal("secret_container_master_key_delete", t)
        keyDeleted = false
    }

    return ContainerDestruction(filesGone = filesGone, keyDeleted = keyDeleted)
}

/** Opens the production store backed by the new container in `noBackupFilesDir`. */
internal fun openProductionSecretStore(
    context: Context,
    strings: AppStrings
): KeystoreSecretStore {
    val appContext = context.applicationContext ?: context
    return KeystoreSecretStore(
        storage = AtomicFileContainerStorage(newSecretContainerFile(appContext.noBackupFilesDir)),
        keyProvider = AndroidKeystoreSecretKeyProvider(appContext, NEW_SECRET_KEY_ALIAS),
        strings = strings,
        cipher = AndroidGcmCipher,
        lock = Any(),
        rollbackGuard = SharedPrefsSecretRollbackGuard(appContext)
    )
}

/** Destroys only the production new container and its new master key alias. */
internal fun destroyProductionSecretContainer(context: Context): ContainerDestruction {
    val appContext = context.applicationContext ?: context
    return destroySecretContainer(
        storage = AtomicFileContainerStorage(newSecretContainerFile(appContext.noBackupFilesDir)),
        keyProvider = AndroidKeystoreSecretKeyProvider(appContext, NEW_SECRET_KEY_ALIAS)
    )
}
