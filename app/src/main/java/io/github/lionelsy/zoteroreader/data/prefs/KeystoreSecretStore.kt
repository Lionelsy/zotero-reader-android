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
     * inspection paths use this so checking a container never changes Keystore state.
     */
    fun loadExistingKey(): SecretKey? = if (containsKey()) loadOrCreateKey() else null

    fun deleteKey(): Boolean

    fun containsKey(): Boolean

    fun hardwareStatus(): SecretKeyHardwareStatus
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
) : SecretKeyProvider {

    override fun loadOrCreateKey(): SecretKey {
        loadExistingKey()?.let { return it }
        val supportsStrongBox = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        }.getOrDefault(false)
        return StrongBoxKeyPolicy.createKey(supportsStrongBox) { requestStrongBox ->
            generateAesKey(requestStrongBox)
        }
    }

    override fun loadExistingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!keyStore.containsAlias(alias)) return null
        val existing = keyStore.getKey(alias, null)
        if (existing is SecretKey && existing.algorithm.equals(AES_ALGORITHM, ignoreCase = true)) {
            return existing
        }
        throw UnrecoverableKeyException("Secret master key alias does not hold an AES key")
    }

    private fun generateAesKey(requestStrongBox: Boolean): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            alias,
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

    override fun deleteKey(): Boolean {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
            !keyStore.containsAlias(alias)
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("secret_container_master_key_delete", t)
            false
        }
    }

    override fun containsKey(): Boolean {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            keyStore.containsAlias(alias)
        } catch (t: Throwable) {
            // Conservative: without proof the alias is gone, assume the key may still exist.
            SafeCrashRecorder.recordNonFatal("secret_container_master_key_check", t)
            true
        }
    }

    override fun hardwareStatus(): SecretKeyHardwareStatus {
        return runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val secretKey = keyStore.getKey(alias, null) as? SecretKey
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
 */
internal class KeystoreSecretStore(
    private val storage: SecretContainerStorage,
    private val keyProvider: SecretKeyProvider,
    override val strings: AppStrings,
    private val cipher: GcmCipher = AndroidGcmCipher,
    private val lock: Any = Any()
) : SecretStore {

    private var masterKey: SecretKey = keyProvider.loadOrCreateKey()
    private val hardwareStatus: SecretKeyHardwareStatus by lazy(LazyThreadSafetyMode.NONE) {
        keyProvider.hardwareStatus()
    }

    init {
        if (storage.exists()) {
            val bytes = storage.read()
            if (bytes != null) {
                SecretContainerFormat.open(bytes, masterKey, cipher)
            }
        }
    }

    override val isHardwareBackedPersistent: Boolean = true

    override val isInsideSecureHardware: Boolean
        get() = hardwareStatus.insideSecureHardware

    override val isStrongBoxBacked: Boolean
        get() = hardwareStatus.strongBoxBacked

    override val runtimeFailureError: String? = null

    override fun getString(key: String): String? = synchronized(lock) {
        when (val entry = loadEntries()[key]) {
            is SecretEntry.Text -> entry.value
            else -> null
        }
    }

    override fun putString(key: String, value: String?) {
        synchronized(lock) {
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
        when (val entry = loadEntries()[key]) {
            is SecretEntry.Number -> entry.value
            else -> defaultValue
        }
    }

    override fun putLong(key: String, value: Long) {
        synchronized(lock) {
            val entries = loadEntries().toMutableMap()
            entries[key] = SecretEntry.Number(value)
            persist(entries)
        }
    }

    override fun removeKeys(vararg keys: String) {
        synchronized(lock) {
            val entries = loadEntries().toMutableMap()
            keys.forEach { entries.remove(it) }
            persist(entries)
        }
    }

    override fun removeCredentials(vararg keys: String): CredentialRemoval {
        synchronized(lock) {
            val entries = loadEntries().toMutableMap()
            keys.forEach { entries.remove(it) }
            persist(entries)
            rotateMasterKeyAndPersist(entries)
        }
        return CredentialRemoval.PERSISTED
    }

    override fun clearAll() {
        synchronized(lock) {
            val entries = emptyMap<String, SecretEntry>()
            persist(entries)
            rotateMasterKeyAndPersist(entries)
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
                    t.javaClass.simpleName
                )
            )
        }
    }

    private fun loadEntries(): Map<String, SecretEntry> {
        val bytes = storage.read() ?: return emptyMap()
        return SecretContainerFormat.open(bytes, masterKey, cipher)
    }

    private fun persist(entries: Map<String, SecretEntry>) {
        val container = SecretContainerFormat.seal(entries, masterKey, cipher)
        storage.writeAtomically(container)
    }

    /**
     * Destroying a credential also retires the master key once the new state is on disk, so an
     * older container snapshot copied back cannot be decrypted again. A failed first persist
     * leaves the previous container bytes and key untouched.
     */
    private fun rotateMasterKeyAndPersist(entries: Map<String, SecretEntry>) {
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
}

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
        strings = strings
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
