package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.SecretKey
import javax.xml.parsers.DocumentBuilderFactory

/** Ordinary-preference boolean saying the new container was written and verified. */
internal const val SECRET_STORE_V2_VERIFIED_KEY = "secret_store_v2_verified"

private const val ANDROID_KEYSTORE = "AndroidKeyStore"
private const val AES_ALGORITHM = "AES"
private const val LEGACY_KEY_KEYSET_NAME =
    "__androidx_security_crypto_encrypted_prefs_key_keyset__"
private const val LEGACY_VALUE_KEYSET_NAME =
    "__androidx_security_crypto_encrypted_prefs_value_keyset__"

/** Read-only access to the legacy EncryptedSharedPreferences container. */
internal interface LegacySecretContainerReader {
    fun exists(): Boolean

    fun readKnownEntries(): Map<String, SecretEntry>
}

/** The new Keystore-backed container as a migration target. */
internal interface SecretMigrationTarget {
    fun exists(): Boolean

    fun readAllEntries(): Map<String, SecretEntry>

    fun writeEntriesAtomically(entries: Map<String, SecretEntry>)

    fun deleteNewContainer(): Boolean
}

/** Outcome of a migration attempt; only status, counts and sanitized types. */
internal enum class LegacyMigrationStatus {
    NO_LEGACY,
    MIGRATED,
    ALREADY_MIGRATED,
    LEGACY_CLEANUP_PENDING,
    LEGACY_WIPE_UNFINISHED,
    BLOCKED_BY_PENDING_WIPE,
    LEGACY_CORRUPT,
    TRANSIENT_FAILURE,
    VERIFICATION_FAILED,
    NEW_CONTAINER_CORRUPT
}

/** Sanitized migration result: never a key name, value, path or ciphertext. */
internal data class LegacyMigrationResult(
    val status: LegacyMigrationStatus,
    val migratedEntryCount: Int = 0,
    val legacyCleanup: ContainerDestruction? = null,
    val legacyCleanupPending: Boolean = false,
    val errorType: String? = null,
    val rollbackSucceeded: Boolean = true,
    val verifiedMarkerSet: Boolean = false
)

private fun legacyPrefsFile(context: Context): File {
    val appContext = context.applicationContext ?: context
    return File(
        appContext.applicationInfo.dataDir,
        "shared_prefs/${AppPreferences.SECRET_PREFS_NAME}.xml"
    )
}

private fun legacyBackupFile(context: Context): File =
    File(legacyPrefsFile(context).path + ".bak")

/**
 * Read-only reader of the legacy `EncryptedSharedPreferences` container.
 *
 * It first checks the legacy XML file and its keysets without going through AndroidX/Tink, so a
 * missing or broken keyset is reported as confirmed corruption without opening the old container
 * (which could create or rewrite files). Only then does it reuse the existing legacy master key
 * and read the known keys of [AppPreferences.ALL_SECRET_KEYS] one by one; it never calls `getAll`
 * and never writes through the legacy API.
 */
internal class AndroidLegacySecretContainerReader(
    private val context: Context
) : LegacySecretContainerReader {

    override fun exists(): Boolean = legacyPrefsFile(context).exists()

    override fun readKnownEntries(): Map<String, SecretEntry> {
        if (!exists()) return emptyMap()
        val bytes = legacyPrefsFile(context).readBytes()
        precheckLegacyKeysets(bytes)
        requireLegacyMasterKey(context)
        val prefs = try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                AppPreferences.SECRET_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (t: Throwable) {
            throw mapLegacyReadError(t, "Corrupted secret container: legacy container cannot be opened")
        }
        val entries = LinkedHashMap<String, SecretEntry>()
        try {
            for (key in AppPreferences.ALL_SECRET_KEYS) {
                if (!prefs.contains(key)) continue
                if (key in LONG_SECRET_KEYS) {
                    val value = prefs.getLong(key, 0L)
                    entries[key] = SecretEntry.Number(value)
                } else {
                    val value = prefs.getString(key, null)
                        ?: throw SecretContainerCorruptedException(
                            "Corrupted secret container: legacy entry value is missing"
                        )
                    entries[key] = SecretEntry.Text(value)
                }
            }
        } catch (t: Throwable) {
            throw mapLegacyReadError(t, "Corrupted secret container: legacy entry cannot be read")
        }
        return entries
    }

    private fun requireLegacyMasterKey(context: Context) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val alias = MasterKey.DEFAULT_MASTER_KEY_ALIAS
        if (!keyStore.containsAlias(alias)) {
            throw UnrecoverableKeyException("Legacy secret master key is missing")
        }
        val key = keyStore.getKey(alias, null)
        if (key !is SecretKey || !key.algorithm.equals(AES_ALGORITHM, ignoreCase = true)) {
            throw UnrecoverableKeyException("Legacy secret master key is not an AES key")
        }
    }

    private fun mapLegacyReadError(error: Throwable, message: String): Throwable {
        if (error is SecretContainerCorruptedException) return error
        val corrupt = SecretFailureClassifier.classify(error) == SecretFailureKind.CONFIRMED_CORRUPT ||
            error is NumberFormatException ||
            error is ClassCastException ||
            error is IllegalArgumentException
        return if (corrupt) {
            SecretContainerCorruptedException(message)
        } else {
            error
        }
    }

    private fun precheckLegacyKeysets(bytes: ByteArray) {
        val document = try {
            val factory = DocumentBuilderFactory.newInstance()
            runCatching {
                factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            runCatching {
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
            }
            runCatching {
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
            runCatching { factory.isExpandEntityReferences = false }
            factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        } catch (_: Throwable) {
            throw legacyCorruptedKeysets()
        }
        val root = document.documentElement ?: throw legacyCorruptedKeysets()
        if (root.tagName != "map") throw legacyCorruptedKeysets()
        val keysets = HashMap<String, String>()
        val children = root.childNodes
        for (index in 0 until children.length) {
            val node = children.item(index)
            if (node !is Element) continue
            if (node.tagName != "string") continue
            val name = node.getAttribute("name")
            if (name != LEGACY_KEY_KEYSET_NAME && name != LEGACY_VALUE_KEYSET_NAME) continue
            keysets[name] = node.textContent.orEmpty()
        }
        val keyKeyset = keysets[LEGACY_KEY_KEYSET_NAME]
        val valueKeyset = keysets[LEGACY_VALUE_KEYSET_NAME]
        if (keyKeyset == null || valueKeyset == null) throw legacyCorruptedKeysets()
        if (!looksStructurallyValidKeyset(keyKeyset) || !looksStructurallyValidKeyset(valueKeyset)) {
            throw legacyCorruptedKeysets()
        }
    }

    private fun looksStructurallyValidKeyset(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            return trimmed.contains("\"primaryKeyId\"") && trimmed.contains("\"key\"")
        }
        val decoded = try {
            Base64.getDecoder().decode(trimmed)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return decoded.isNotEmpty()
    }

    private fun legacyCorruptedKeysets(): SecretContainerCorruptedException =
        SecretContainerCorruptedException(
            "Corrupted secret container: legacy keysets are missing or invalid"
        )

    private companion object {
        val LONG_SECRET_KEYS = setOf(
            AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            AppPreferences.SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT,
            AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT
        )
    }
}

/**
 * Destroys only the legacy EncryptedSharedPreferences container (XML, its `.bak` sibling) and the
 * legacy master key alias. The new container file and the new key alias are never touched.
 */
internal fun destroyLegacySecretContainer(context: Context): ContainerDestruction {
    val appContext = context.applicationContext ?: context
    val prefsFile = File(
        appContext.applicationInfo.dataDir,
        "shared_prefs/${AppPreferences.SECRET_PREFS_NAME}.xml"
    )
    val backupFile = File(prefsFile.path + ".bak")

    try {
        appContext.deleteSharedPreferences(AppPreferences.SECRET_PREFS_NAME)
    } catch (t: Throwable) {
        SafeCrashRecorder.recordNonFatal("encrypted_prefs_container_delete", t)
    }
    // deleteSharedPreferences can return without removing a file recreated by a stale
    // SharedPreferences writer; delete directly as a fallback.
    if (prefsFile.exists()) runCatching { prefsFile.delete() }
    if (backupFile.exists()) runCatching { backupFile.delete() }
    val filesGone = !prefsFile.exists() && !backupFile.exists()
    if (!filesGone) {
        SafeCrashRecorder.recordNonFatal(
            "encrypted_prefs_container_delete",
            IllegalStateException("Encrypted preferences file still present on disk")
        )
    }

    val keyDeleted = try {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
            keyStore.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
        }
        !keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
    } catch (t: Throwable) {
        SafeCrashRecorder.recordNonFatal("encrypted_prefs_master_key_delete", t)
        false
    }

    return ContainerDestruction(filesGone = filesGone, keyDeleted = keyDeleted)
}

/** True when any legacy container artifact may still be on disk or in the Keystore. */
internal fun legacySecretArtifactsPresent(context: Context): Boolean {
    val appContext = context.applicationContext ?: context
    val prefsFile = legacyPrefsFile(appContext)
    val backupFile = legacyBackupFile(appContext)
    if (prefsFile.exists() || backupFile.exists()) return true
    return try {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        keyStore.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
    } catch (t: Throwable) {
        SafeCrashRecorder.recordNonFatal("encrypted_prefs_master_key_check", t)
        true
    }
}

/**
 * Migration target over the versioned AES-256-GCM container. The master key is loaded/created
 * lazily, so checking or inspecting does not create the new alias; writes seal the whole map with
 * a fresh nonce and replace the file atomically.
 */
internal class KeystoreSecretMigrationTarget(
    private val storage: SecretContainerStorage,
    private val keyProvider: SecretKeyProvider,
    private val cipher: GcmCipher = AndroidGcmCipher
) : SecretMigrationTarget {

    private val lock = Any()
    private var cachedKey: SecretKey? = null

    private fun key(): SecretKey {
        cachedKey?.let { return it }
        return keyProvider.loadOrCreateKey().also { cachedKey = it }
    }

    override fun exists(): Boolean = storage.exists()

    override fun readAllEntries(): Map<String, SecretEntry> = synchronized(lock) {
        val bytes = storage.read()
        if (bytes == null) emptyMap() else SecretContainerFormat.open(bytes, key(), cipher)
    }

    override fun writeEntriesAtomically(entries: Map<String, SecretEntry>): Unit = synchronized(lock) {
        val container = SecretContainerFormat.seal(entries, key(), cipher)
        storage.writeAtomically(container)
    }

    override fun deleteNewContainer(): Boolean = synchronized(lock) {
        storage.delete()
    }
}

/**
 * Performs the one-time lossless migration from the legacy container into the new container.
 *
 * Commit protocol for `verified == false`: read known legacy entries (with retries) -> durably
 * record marker=false -> write the whole batch atomically -> read back and compare every entry ->
 * durably record marker=true -> only then destroy the legacy source through the last cleanup
 * record. Verification failure rolls the new target back and never touches the legacy container
 * or the marker. Any failure leaves the legacy container intact for a later launch.
 */
internal class LegacySecretMigration(
    private val legacyReader: LegacySecretContainerReader,
    private val target: SecretMigrationTarget,
    private val destroyLegacyContainer: () -> ContainerDestruction,
    private val legacyWipe: PendingContainerWipe,
    private val legacyCleanup: PendingContainerWipe,
    private val newActiveWipeRecorded: () -> Boolean,
    private val generalStore: GeneralPrefsStore,
    private val delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
    private val sleep: (Long) -> Unit = SecretInitRetry::sleepKeepingInterrupt,
    private val onRetry: (Throwable) -> Unit = {},
    private val recordNonFatal: (Throwable) -> Unit = {}
) {

    private data class CleanupOutcome(
        val destruction: ContainerDestruction?,
        val pending: Boolean
    )

    @Synchronized
    fun migrate(): LegacyMigrationResult {
        return try {
            migrateInternal()
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            LegacyMigrationResult(
                status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                    LegacyMigrationStatus.LEGACY_CORRUPT
                } else {
                    LegacyMigrationStatus.TRANSIENT_FAILURE
                },
                errorType = t.javaClass.simpleName.ifBlank { "Exception" },
                verifiedMarkerSet = false
            )
        }
    }

    private fun migrateInternal(): LegacyMigrationResult {
        // 0. An old release's pending-wipe record belongs to the legacy container alone: finish
        // destroying it (never migrate its values) before any new-container work.
        if (legacyWipe.isRecorded) {
            val unfinished = legacyWipe.finishBeforeOpening(destroyLegacyContainer)
            if (unfinished != null) {
                report(recordNonFatal, IOException("Legacy container wipe unfinished"))
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.LEGACY_WIPE_UNFINISHED,
                    legacyCleanup = unfinished,
                    legacyCleanupPending = true,
                    errorType = null,
                    verifiedMarkerSet = false
                )
            }
        }

        // 1. A pending wipe of the new active container blocks migration completely.
        if (newActiveWipeRecorded()) {
            return LegacyMigrationResult(status = LegacyMigrationStatus.BLOCKED_BY_PENDING_WIPE)
        }

        // 2. A pending post-migration legacy cleanup is retried before anything else.
        if (legacyCleanup.isRecorded) {
            val unfinished = legacyCleanup.finishBeforeOpening(destroyLegacyContainer)
            if (unfinished != null) {
                report(recordNonFatal, IOException("Legacy container cleanup pending"))
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.LEGACY_CLEANUP_PENDING,
                    legacyCleanup = unfinished,
                    legacyCleanupPending = true,
                    errorType = null,
                    verifiedMarkerSet = false
                )
            }
        }

        // 3. No legacy container: nothing to migrate. The marker is best-effort for an app that
        // never had one; a failure here does not block opening the new store.
        val legacyExists = try {
            legacyReader.exists()
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            return LegacyMigrationResult(
                status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                    LegacyMigrationStatus.LEGACY_CORRUPT
                } else {
                    LegacyMigrationStatus.TRANSIENT_FAILURE
                },
                errorType = t.javaClass.simpleName.ifBlank { "Exception" },
                verifiedMarkerSet = false
            )
        }
        if (!legacyExists) {
            return when (val marker = readMarker()) {
                is MarkerRead.Failed -> LegacyMigrationResult(
                    status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                    errorType = marker.error.javaClass.simpleName.ifBlank { "Exception" },
                    verifiedMarkerSet = false
                )
                is MarkerRead.Value -> {
                    val markerAlreadySet = marker.verified
                    val markerSet = if (markerAlreadySet) true else writeMarker(true)
                    LegacyMigrationResult(
                        status = LegacyMigrationStatus.NO_LEGACY,
                        migratedEntryCount = 0,
                        verifiedMarkerSet = markerSet
                    )
                }
            }
        }

        // 4. Decide between the committed new container and a fresh migration. A marker that
        // cannot be read is treated as a transient failure: guessing "unverified" would let old
        // values overwrite the committed new container.
        val marker = when (val read = readMarker()) {
            is MarkerRead.Failed -> return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                errorType = read.error.javaClass.simpleName.ifBlank { "Exception" },
                verifiedMarkerSet = false
            )
            is MarkerRead.Value -> read
        }
        val targetExists = try {
            target.exists()
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                errorType = t.javaClass.simpleName.ifBlank { "Exception" },
                verifiedMarkerSet = false
            )
        }

        if (marker.verified) {
            return handleVerifiedExisting(targetExists)
        }
        return handleUnverifiedMigration(targetExists)
    }

    private fun handleVerifiedExisting(targetExists: Boolean): LegacyMigrationResult {
        if (targetExists) {
            try {
                SecretInitRetry.run(
                    delaysMs = delaysMs,
                    sleep = sleep,
                    onRetry = { report(onRetry, it) }
                ) {
                    target.readAllEntries()
                }
            } catch (t: Throwable) {
                report(recordNonFatal, t)
                val status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                    LegacyMigrationStatus.NEW_CONTAINER_CORRUPT
                } else {
                    LegacyMigrationStatus.TRANSIENT_FAILURE
                }
                return LegacyMigrationResult(
                    status = status,
                    errorType = t.javaClass.simpleName.ifBlank { "Exception" },
                    verifiedMarkerSet = false
                )
            }
        }
        // The committed new container is authoritative (even when empty or missing): old values
        // are never read back into it. Only a recorded cleanup of the old source is done.
        val cleanup = runLegacyCleanupRecorded()
        return LegacyMigrationResult(
            status = LegacyMigrationStatus.ALREADY_MIGRATED,
            migratedEntryCount = 0,
            legacyCleanup = cleanup.destruction,
            legacyCleanupPending = cleanup.pending,
            verifiedMarkerSet = true
        )
    }

    private fun handleUnverifiedMigration(targetExists: Boolean): LegacyMigrationResult {
        val entries = try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { report(onRetry, it) }
            ) {
                legacyReader.readKnownEntries()
            }
        } catch (t: Throwable) {
            if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                // Confirmed corruption: no retry, destroy the old container through the recorded
                // cleanup path, never write the new target and never touch existing new values.
                report(recordNonFatal, t)
                val cleanup = runLegacyCleanupRecorded()
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.LEGACY_CORRUPT,
                    migratedEntryCount = 0,
                    legacyCleanup = cleanup.destruction,
                    legacyCleanupPending = cleanup.pending,
                    errorType = t.javaClass.simpleName.ifBlank { "Exception" },
                    verifiedMarkerSet = false
                )
            }
            report(recordNonFatal, t)
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                errorType = t.javaClass.simpleName.ifBlank { "Exception" },
                verifiedMarkerSet = false
            )
        }

        if (entries.isEmpty()) {
            if (targetExists) {
                try {
                    SecretInitRetry.run(
                        delaysMs = delaysMs,
                        sleep = sleep,
                        onRetry = { report(onRetry, it) }
                    ) {
                        target.readAllEntries()
                    }
                } catch (t: Throwable) {
                    report(recordNonFatal, t)
                    val status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                        LegacyMigrationStatus.NEW_CONTAINER_CORRUPT
                    } else {
                        LegacyMigrationStatus.TRANSIENT_FAILURE
                    }
                    return LegacyMigrationResult(
                        status = status,
                        errorType = t.javaClass.simpleName.ifBlank { "Exception" },
                        verifiedMarkerSet = false
                    )
                }
            }
            if (!writeMarker(false)) {
                report(recordNonFatal, IOException("Secret migration marker could not be written"))
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                    verifiedMarkerSet = false
                )
            }
            if (!writeMarker(true)) {
                report(recordNonFatal, IOException("Secret migration marker could not be committed"))
                return LegacyMigrationResult(
                    status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                    verifiedMarkerSet = false
                )
            }
            val cleanup = runLegacyCleanupRecorded()
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.MIGRATED,
                migratedEntryCount = 0,
                legacyCleanup = cleanup.destruction,
                legacyCleanupPending = cleanup.pending,
                verifiedMarkerSet = true
            )
        }

        // Marker must be durably false before the target is touched.
        if (!writeMarker(false)) {
            report(recordNonFatal, IOException("Secret migration marker could not be cleared"))
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                verifiedMarkerSet = false
            )
        }

        // Write the whole batch atomically (a fresh nonce for the whole map).
        try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { report(onRetry, it) }
            ) {
                target.writeEntriesAtomically(entries)
            }
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            val rollback = if (!targetExists) rollbackNewContainer() else true
            val status = if (SecretFailureClassifier.classify(t) == SecretFailureKind.CONFIRMED_CORRUPT) {
                LegacyMigrationStatus.NEW_CONTAINER_CORRUPT
            } else {
                LegacyMigrationStatus.TRANSIENT_FAILURE
            }
            return LegacyMigrationResult(
                status = status,
                errorType = t.javaClass.simpleName.ifBlank { "Exception" },
                rollbackSucceeded = rollback,
                verifiedMarkerSet = false
            )
        }

        // Independent readback and exact per-entry comparison.
        val readback = try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { report(onRetry, it) }
            ) {
                target.readAllEntries()
            }
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            val rollback = rollbackNewContainer()
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.VERIFICATION_FAILED,
                errorType = t.javaClass.simpleName.ifBlank { "Exception" },
                rollbackSucceeded = rollback,
                verifiedMarkerSet = false
            )
        }
        if (readback != entries) {
            report(recordNonFatal, IllegalStateException("Secret migration readback mismatch"))
            val rollback = rollbackNewContainer()
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.VERIFICATION_FAILED,
                rollbackSucceeded = rollback,
                verifiedMarkerSet = false
            )
        }

        // Only after a verified readback may the marker commit, which in turn is the only thing
        // that allows the legacy source to be deleted.
        if (!writeMarker(true)) {
            report(recordNonFatal, IOException("Secret migration marker could not be committed"))
            val rollback = rollbackNewContainer()
            return LegacyMigrationResult(
                status = LegacyMigrationStatus.TRANSIENT_FAILURE,
                rollbackSucceeded = rollback,
                verifiedMarkerSet = false
            )
        }

        val cleanup = runLegacyCleanupRecorded()
        return LegacyMigrationResult(
            status = LegacyMigrationStatus.MIGRATED,
            migratedEntryCount = entries.size,
            legacyCleanup = cleanup.destruction,
            legacyCleanupPending = cleanup.pending,
            verifiedMarkerSet = true
        )
    }

    private fun rollbackNewContainer(): Boolean {
        return try {
            target.deleteNewContainer()
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            false
        }
    }

    private fun runLegacyCleanupRecorded(): CleanupOutcome {
        var last: ContainerDestruction? = null
        try {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = { report(onRetry, it) }
            ) {
                val outcome = try {
                    legacyCleanup.recorded(destroyLegacyContainer)
                } catch (t: Throwable) {
                    last = ContainerDestruction(
                        filesGone = false,
                        keyDeleted = false,
                        record = WipeRecord.UNRECORDED
                    )
                    throw t
                }
                last = outcome
                if (!outcome.finished) {
                    throw IOException("Legacy secret container cleanup incomplete")
                }
            }
        } catch (t: Throwable) {
            if (SecretFailureClassifier.classify(t) != SecretFailureKind.CONFIRMED_CORRUPT) {
                report(recordNonFatal, t)
            }
        }
        val outcome = last
        return CleanupOutcome(
            destruction = outcome,
            pending = outcome == null || !outcome.finished
        )
    }

    private sealed interface MarkerRead {
        data class Value(val verified: Boolean) : MarkerRead
        data class Failed(val error: Throwable) : MarkerRead
    }

    private fun readMarker(): MarkerRead {
        return try {
            MarkerRead.Value(generalStore.getBoolean(SECRET_STORE_V2_VERIFIED_KEY, false))
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            MarkerRead.Failed(t)
        }
    }

    private fun writeMarker(value: Boolean): Boolean {
        return try {
            generalStore.putBooleanDurable(SECRET_STORE_V2_VERIFIED_KEY, value)
        } catch (t: Throwable) {
            report(recordNonFatal, t)
            false
        }
    }

    private fun report(callback: (Throwable) -> Unit, error: Throwable) {
        runCatching { callback(sanitizedError(error)) }
    }

    private fun sanitizedError(error: Throwable): Throwable =
        IllegalStateException(
            "Secret migration failed (${error.javaClass.simpleName.ifBlank { "Exception" }})"
        )
}

/**
 * Cleanup hook for the legacy source container, driven by user clear-all and sign-out actions.
 * It writes [PendingContainerWipe.LEGACY_CLEANUP_KEY] before each destruction attempt and reports
 * a readable residual instead of pretending success; it never touches the other wipe records.
 */
internal class LegacySecretCleanupCoordinator(
    private val generalStore: GeneralPrefsStore,
    private val destroyLegacyContainer: () -> ContainerDestruction,
    private val legacyArtifactsPresent: () -> Boolean,
    private val delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
    private val sleep: (Long) -> Unit = SecretInitRetry::sleepKeepingInterrupt,
    private val onRetry: (Throwable) -> Unit = {}
) : LegacySecretCleanupHook {

    private val cleanupWipe = PendingContainerWipe(
        generalStore = generalStore,
        delaysMs = delaysMs,
        sleep = sleep,
        onRetry = onRetry,
        recordKey = PendingContainerWipe.LEGACY_CLEANUP_KEY
    )

    override fun retryForUserAction(): LegacyCleanupAttempt {
        val artifactsPresent = legacyArtifactsPresent()
        if (!cleanupWipe.isRecorded && !artifactsPresent) {
            return LegacyCleanupAttempt(
                attempted = false,
                outcome = null,
                residualReadable = false,
                retryRecorded = true,
                destroyedReadableContainer = false
            )
        }
        var last: ContainerDestruction? = null
        runCatching {
            SecretInitRetry.run(
                delaysMs = delaysMs,
                sleep = sleep,
                onRetry = onRetry
            ) {
                val outcome = try {
                    cleanupWipe.recorded(destroyLegacyContainer)
                } catch (t: Throwable) {
                    last = ContainerDestruction(
                        filesGone = false,
                        keyDeleted = false,
                        record = WipeRecord.UNRECORDED
                    )
                    throw t
                }
                last = outcome
                if (!outcome.finished) {
                    throw IOException("Legacy secret container cleanup incomplete")
                }
            }
        }
        val outcome = last
        val residualReadable = outcome?.let { !it.secretsGone } ?: true
        return LegacyCleanupAttempt(
            attempted = true,
            outcome = outcome,
            residualReadable = residualReadable,
            retryRecorded = outcome?.record != WipeRecord.UNRECORDED,
            destroyedReadableContainer = artifactsPresent && !residualReadable
        )
    }
}

/**
 * Production wiring for the migration step. The launch order is:
 * 1. finish a recorded legacy wipe (`PendingContainerWipe.KEY`) with the legacy destroyer;
 * 2. finish a recorded new-container wipe (`NEW_CONTAINER_WIPE_KEY`) with the new destroyer;
 * 3. run [LegacySecretMigration.migrate] (which performs the read/write/verify/cleanup protocol);
 * 4. open the new store and attach [LegacySecretCleanupCoordinator] as its cleanup hook.
 */
internal fun openProductionSecretMigration(
    context: Context,
    generalStore: GeneralPrefsStore,
    delaysMs: List<Long> = SecretInitRetry.DEFAULT_DELAYS_MS,
    sleep: (Long) -> Unit = SecretInitRetry::sleepKeepingInterrupt,
    onRetry: (Throwable) -> Unit = {},
    recordNonFatal: (Throwable) -> Unit = {}
): LegacySecretMigration {
    val appContext = context.applicationContext ?: context
    return LegacySecretMigration(
        legacyReader = AndroidLegacySecretContainerReader(appContext),
        target = KeystoreSecretMigrationTarget(
            storage = AtomicFileContainerStorage(newSecretContainerFile(appContext.noBackupFilesDir)),
            keyProvider = AndroidKeystoreSecretKeyProvider(appContext, NEW_SECRET_KEY_ALIAS)
        ),
        destroyLegacyContainer = { destroyLegacySecretContainer(appContext) },
        legacyWipe = PendingContainerWipe(
            generalStore = generalStore,
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = onRetry,
            recordKey = PendingContainerWipe.KEY
        ),
        legacyCleanup = PendingContainerWipe(
            generalStore = generalStore,
            delaysMs = delaysMs,
            sleep = sleep,
            onRetry = onRetry,
            recordKey = PendingContainerWipe.LEGACY_CLEANUP_KEY
        ),
        newActiveWipeRecorded = {
            generalStore.getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false)
        },
        generalStore = generalStore,
        delaysMs = delaysMs,
        sleep = sleep,
        onRetry = onRetry,
        recordNonFatal = recordNonFatal
    )
}
