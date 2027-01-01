package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveClientIdBinding
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Degraded-store guard: attempts for one consistent OneDrive session snapshot before failing closed. */
private const val ONE_DRIVE_SNAPSHOT_ATTEMPTS = 3

/**
 * Observed Microsoft Graph OAuth scope posture for the active OneDrive token.
 */
enum class OneDriveScopeStatus(val persistedValue: String) {
    VERIFIED_READ_ONLY("VerifiedReadOnly"),
    WRITE_DETECTED("WriteDetected"),
    UNVERIFIED("Unverified");

    companion object {
        fun fromPersisted(raw: String?): OneDriveScopeStatus {
            val normalized = raw?.trim() ?: return UNVERIFIED
            return entries.firstOrNull {
                it.persistedValue.equals(normalized, ignoreCase = true) ||
                    it.name.equals(normalized, ignoreCase = true)
            } ?: UNVERIFIED
        }
    }
}

/**
 * Where a credential key stands in the active store when an import needs to know whether a write
 * reached disk: persisted, parked in memory awaiting replay, memory-only after a downgrade or on a
 * non-persistent store, or not persistent because this launch could not open the encrypted store.
 */
internal enum class CredentialWriteState {
    PERSISTED,
    PARKED,
    MEMORY_ONLY,
    NOT_PERSISTENT
}

/** Result of one atomic attempt to drop a parked write without touching the disk value. */
internal enum class ParkedDiscardResult {
    DISCARDED,
    NOT_PARKED,
    STILL_PARKED
}

/**
 * Strict snapshot of the credentials and backup-relevant preferences an import needs to roll back.
 * [complete] is false when the secret read was transient or degraded, or the store cannot persist.
 */
internal data class ImportCredentialSnapshot(
    val complete: Boolean,
    val zoteroApiKey: String?, val zoteroUserId: String?, val zoteroUsername: String?, val zoteroReadOnlyVerified: Boolean,
    val oneDriveAccessToken: String?, val oneDriveRefreshToken: String?, val oneDriveTokenExpiresAt: Long,
    val oneDriveAccountEmail: String?, val oneDriveAccountDisplayName: String?,
    val oneDriveClientId: String?, val oneDriveBasePath: String, val oneDriveScopeStatus: OneDriveScopeStatus,
    val cacheLimitBytes: Long, val showAutoTags: Boolean, val pdfNightInvert: Boolean,
    val pdfPaperTint: PdfPaperTint?, val pdfKeepScreenOn: Boolean, val pdfSmartFitEnabled: Boolean,
    val oneDriveIssuedClientId: String? = null, val oneDriveSessionCommitId: String? = null,
    val oneDriveSessionScopePresent: Boolean = false, val oneDriveLegacyScopePresent: Boolean = false,
    val oneDriveSessionCommitPending: String? = null,
    val zoteroIdentityApplyPending: String? = null, val oneDriveSessionApplyPending: String? = null
)

data class AppSettingsSnapshot(
    val zoteroUserId: String?,
    val zoteroUsername: String?,
    val hasZoteroApiKey: Boolean,
    val maskedZoteroApiKey: String,
    val zoteroReadOnlyVerified: Boolean,
    val oneDriveClientId: String?,
    val oneDriveBasePath: String,
    val localStorageMirrorPath: String,
    val oneDriveAccountEmail: String?,
    val oneDriveAccountDisplayName: String?,
    val hasOneDriveToken: Boolean,
    val cacheLimitBytes: Long,
    val showAutoTags: Boolean,
    val pdfNightInvert: Boolean,
    val isSecureStorageAvailable: Boolean,
    val isHardwareBackedKeystore: Boolean = false,
    val secureStorageError: String?,
    val oneDriveScopeStatus: OneDriveScopeStatus = OneDriveScopeStatus.UNVERIFIED,
    val isStrongBoxBackedKeystore: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** Optional foreground-only incremental sync; default off and not part of config backup. */
    val autoSyncEnabled: Boolean = false,
    /** Preferred translation format for batch downloads; UI preference, not part of config backup. */
    val translationPdfFormatPreference: TranslationFormatPreference =
        TranslationFormatPreference.MONO_FIRST,
    /**
     * Stored paper tint of the built-in reader; null means the user never chose one, so it is
     * derived from [pdfNightInvert] and the app theme by
     * [PdfReadingComfort.resolvePaperTint].
     */
    val pdfPaperTint: PdfPaperTint? = null,
    /** Keep the screen awake while the built-in reader shows a PDF. */
    val pdfKeepScreenOn: Boolean = PdfReadingComfort.DEFAULT_KEEP_SCREEN_ON,
    /** Double-tap smart fit in the built-in reader. */
    val pdfSmartFitEnabled: Boolean = PdfReadingComfort.DEFAULT_SMART_FIT_ENABLED,
    /**
     * Last light paper remembered for the legacy night-invert switch, or null when none was
     * remembered. The reader's night toggle returns to it so it agrees with the Settings switch.
     */
    val pdfLastLightPaperTint: PdfPaperTint? = null
)

/**
 * Derived, non-secret startup view of the OneDrive session. It carries only booleans and the
 * fields already exposed by [OneDriveAccountInfo]; it never keeps an access token, refresh token,
 * API key or PKCE value. [credentialRevision] must match the current secret revision before a
 * consumer may trust it, and [complete] must be true: a seed from an incomplete batch read is
 * untrusted and never cached.
 */
data class OneDriveStartupSeed(
    val credentialRevision: Long,
    val hasAccessToken: Boolean,
    val hasRefreshToken: Boolean,
    val hasAnySessionMaterial: Boolean,
    val account: OneDriveAccountInfo,
    /** False when the batch read was incomplete (transient failure or failed pending replay):
     *  missing keys were filled with defaults. Consumers must treat every field as untrusted
     *  and must not cache the seed; default true keeps legacy/test construction compatible. */
    val complete: Boolean = true,
    val oneDriveScopeStatus: OneDriveScopeStatus = OneDriveScopeStatus.UNVERIFIED
)

/**
 * Immutable non-sensitive digest of the secret store used to build settings snapshots without
 * decrypting the container. It carries only a masked key, booleans, the same account display
 * fields the settings snapshot exposes, and cached hardware placement flags; it never holds a raw
 * API key, access/refresh token, PKCE verifier or OAuth state, nor a [SecretBatchResult].
 */
internal data class SecretSnapshotSummary(
    val credentialRevision: Long,
    val hasZoteroApiKey: Boolean,
    val maskedZoteroApiKey: String,
    val hasOneDriveToken: Boolean,
    val oneDriveAccountEmail: String?,
    val oneDriveAccountDisplayName: String?,
    val isHardwareBackedKeystore: Boolean,
    val isStrongBoxBackedKeystore: Boolean,
    val oneDriveScopeStatus: OneDriveScopeStatus = OneDriveScopeStatus.UNVERIFIED,
    val oneDriveSessionQuarantined: Boolean = false,
    val zoteroIdentityMasked: Boolean = false
)

/**
 * Outcome of one snapshot batch read; [complete] is false when a transient failure filled the
 * missing keys with defaults, so the derived [SecretSnapshotSummary] must not be cached.
 */
internal data class SnapshotBatchRead(
    val result: SecretBatchResult,
    val complete: Boolean
)

/**
 * Outcome of a destructive credential wipe.
 *
 * A wipe only counts as [isSuccess] when the store the app reads from no longer exposes any
 * secret AND no recoverable credential copy remains on disk. Failures are reported to the caller
 * instead of being swallowed, so the clear-all flow can tell the user that credentials may still
 * exist on disk.
 */
data class SecretWipeResult(
    /** All secrets are gone from the store the app reads from (volatile memory or encrypted prefs). */
    val memoryCleared: Boolean,
    /** No recoverable credential copy remains on disk (container emptied or physically deleted). */
    val diskCleared: Boolean,
    /**
     * True when the encrypted disk container was destroyed (memory-only downgrade): its master key
     * is deleted, so whatever files are left on it cannot be read.
     */
    val diskContainerDeleted: Boolean = false,
    /** Sanitized failure description; null when everything succeeded. Never contains secret values. */
    val failure: String? = null,
    /**
     * Sanitized description of a step that failed but was fully remediated (for example an
     * encrypted commit that failed while the disk container was successfully destroyed). It does
     * not indicate residual risk, but it must stay visible for diagnostics.
     */
    val diagnostic: String? = null
) {
    val isSuccess: Boolean
        get() = memoryCleared && diskCleared && failure == null

    companion object {
        val Success: SecretWipeResult = SecretWipeResult(
            memoryCleared = true,
            diskCleared = true
        )
    }
}

/**
 * What came of deleting a credential the user asked to get rid of, see
 * [SecretStore.removeCredentials].
 */
enum class CredentialRemoval {
    /** The removal is on the disk, and the store goes on persisting. */
    PERSISTED,
    /**
     * The store was not persisting and nothing readable was left behind by an earlier launch
     * (see [SecretStore.savedSecretsMaySurviveWipe]), so this removal changed nothing that a later
     * launch could have read.
     */
    NOTHING_PERSISTED,
    /**
     * Every saved credential is gone and has to be entered again. Either the removal could not be
     * written and the store gave up on the disk and destroyed the container, or the store was
     * already memory-only and this call destroyed a container of an earlier launch that could
     * still be read. What was on it was not this launch's to read, and it is gone now.
     */
    SAVED_CREDENTIALS_CLEARED,
    /**
     * The removal could not be written and the store gave up on the disk, but the container could
     * not be destroyed. The record of that is on the disk, so each later launch destroys the
     * container before it opens anything. Until one succeeds the credential may still be read.
     */
    SAVED_CREDENTIALS_LEFT_BEHIND,
    /**
     * As [SAVED_CREDENTIALS_LEFT_BEHIND], and the disk refused the record as well. Nothing retries
     * by itself: a later launch opens the container and reads the credential back.
     */
    SAVED_CREDENTIALS_LEFT_UNRECORDED
}

/**
 * What the regular preferences say once an attempt to destroy the encrypted container is over.
 */
internal enum class WipeRecord {
    /** They agree with what happened: a record while the container can still be read, none once it cannot. */
    SETTLED,
    /** The container can still be read, and the disk refused the record: no launch retries by itself. */
    UNRECORDED,
    /**
     * Nothing can be read back any more, but the disk refused to drop the record. One that stays
     * has the next launch destroy the container again, whatever was saved into it by then.
     */
    STALE
}

/**
 * What one attempt to destroy the encrypted container on disk achieved.
 *
 * Only [keyDeleted] decides whether a saved credential can still come back: without the master key
 * whatever ciphertext is left cannot be decrypted, so a container file that refuses to go is a
 * leftover to clean up, not a risk. The other way round — the file gone but the key not deleted —
 * is the one to watch: a writer that still holds the old key can put the file back, readable.
 */
internal data class ContainerDestruction(
    /** No container file is left on disk. */
    val filesGone: Boolean,
    /** The Android Keystore master key is gone. */
    val keyDeleted: Boolean,
    /** Whether the regular preferences agree with this outcome; not [WipeRecord.SETTLED] only when the disk refused a write. */
    val record: WipeRecord = WipeRecord.SETTLED
) {
    /** False only while the master key survived, which is when a later launch could still read a secret. */
    val secretsGone: Boolean get() = keyDeleted

    /**
     * True when no launch has anything left to do on account of this wipe: nothing on the container
     * can be read, and the disk does not say it still has to be destroyed.
     */
    val finished: Boolean get() = secretsGone && record != WipeRecord.STALE
}

/**
 * What an attempt to clean up the legacy source container after a verified migration achieved.
 * Only flags and the sanitized [ContainerDestruction]; no key names or values.
 */
internal data class LegacyCleanupAttempt(
    val attempted: Boolean,
    val outcome: ContainerDestruction?,
    val residualReadable: Boolean,
    val retryRecorded: Boolean,
    /**
     * True when readable legacy artifacts were present before the attempt and none remain after it.
     */
    val destroyedReadableContainer: Boolean =
        attempted && !residualReadable && outcome?.secretsGone == true
)

/**
 * Cleanup seam for the legacy source container after a migration. The active store retries it on
 * user-visible clear/sign-out actions and reports a readable residual instead of success.
 */
internal interface LegacySecretCleanupHook {
    fun retryForUserAction(): LegacyCleanupAttempt
}

/**
 * Abstraction for secret persistence.
 * Production uses the Android Keystore AES-256-GCM versioned container ([KeystoreSecretStore]);
 * if Keystore fails on an anomalous device, fallback is STRICTLY volatile memory
 * (NEVER plaintext disk storage).
 */
interface SecretStore {
    /** Text source for user-facing failure diagnostics; handed in by the owner, never global. */
    val strings: AppStrings

    /** True when persistent AES-256 storage is active on disk. */
    val isHardwareBackedPersistent: Boolean

    /**
     * True ONLY when [KeyInfo] confirms the Android Keystore master key resides inside
     * dedicated secure hardware (TEE or StrongBox), rather than software-backed Keystore.
     */
    val isInsideSecureHardware: Boolean
        get() = false

    /**
     * True ONLY when [KeyInfo] (API 31+) confirms the master key is StrongBox-backed.
     */
    val isStrongBoxBacked: Boolean
        get() = false

    /** Non-null sanitized error description if runtime encryption/decryption failed and fell back. */
    val runtimeFailureError: String?
        get() = null

    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getLong(key: String, defaultValue: Long = 0L): Long
    fun putLong(key: String, value: Long)
    fun removeKeys(vararg keys: String)

    /**
     * True when [writeBatch] applies every mutation as one durable commit. Stores that cannot do
     * that keep the default false and run the batch mutation by mutation.
     */
    val supportsAtomicBatchWrites: Boolean get() = false

    /**
     * Applies every mutation of [batch] in order and reports how far it got. The default runs the
     * mutations one by one (`null` values and [SecretMutation.Remove] delete the key), answers
     * [SecretBatchCommitOutcome.PERSISTED] only when all succeeded, and turns any storage
     * exception into [SecretBatchCommitOutcome.PARTIAL_UNKNOWN] instead of throwing.
     */
    fun writeBatch(batch: SecretWriteBatch): SecretBatchCommitOutcome {
        return try {
            batch.mutations.forEach { mutation ->
                when (mutation) {
                    is SecretMutation.PutString -> if (mutation.value == null) {
                        removeKeys(mutation.key)
                    } else {
                        putString(mutation.key, mutation.value)
                    }
                    is SecretMutation.PutLong -> if (mutation.value == null) {
                        removeKeys(mutation.key)
                    } else {
                        putLong(mutation.key, mutation.value)
                    }
                    is SecretMutation.Remove -> removeKeys(mutation.key)
                }
            }
            SecretBatchCommitOutcome.PERSISTED
        } catch (e: Exception) {
            SecretBatchCommitOutcome.PARTIAL_UNKNOWN
        }
    }

    /**
     * Deletes a credential the user asked to get rid of; today that is only signing out of
     * OneDrive from Settings. It differs from [removeKeys] in two ways. The removal is written
     * through before returning, not queued. And it is not left in this process alone: a removal the
     * disk refuses is otherwise parked like any write, which is right for bookkeeping that may be
     * lost with the process and wrong for a credential the user believes deleted.
     * [ResilientSecretStore] then gives up on the disk instead, destroys the container with every
     * saved credential in it, and [CredentialRemoval] says what came of it.
     *
     * A store that persists throws when the removal did not reach the disk. One that only holds
     * values in memory deletes the keys and reports [CredentialRemoval.NOTHING_PERSISTED].
     */
    fun removeCredentials(vararg keys: String): CredentialRemoval {
        removeKeys(*keys)
        return if (isHardwareBackedPersistent) {
            CredentialRemoval.PERSISTED
        } else {
            CredentialRemoval.NOTHING_PERSISTED
        }
    }

    /**
     * True while the encrypted container was to be destroyed and its master key could not be
     * deleted: what is on it may still be read by a later launch. Cleared once a later attempt
     * succeeds.
     */
    val savedSecretsMaySurviveWipe: Boolean
        get() = false

    /**
     * False only while [savedSecretsMaySurviveWipe] and the disk refused the record that has the
     * next launch destroy the container: then nothing retries by itself, and only the next sign-out
     * or "Clear all data" tries the destruction again.
     */
    val wipeRetryIsRecorded: Boolean
        get() = true

    fun clearAll()

    /**
     * Destroys every secret and, when the store had to degrade to memory-only, the encrypted
     * container itself. Unlike [clearAll], failures are returned to the caller.
     *
     * Implementations must never throw: a failure means credentials may survive on disk, which
     * must reach the user instead of crashing the clear-all coroutine.
     */
    fun wipeAllSecrets(): SecretWipeResult {
        return try {
            clearAll()
            SecretWipeResult(memoryCleared = true, diskCleared = true)
        } catch (t: Throwable) {
            SecretWipeResult(
                memoryCleared = false,
                diskCleared = false,
                failure = strings.format(R.string.settings_secret_wipe_failed, secretErrorTypeName(t))
            )
        }
    }
}

/**
 * One short-lived request to read several secret keys from the same snapshot. Callers use this
 * instead of a sequence of per-key getters so a single container decryption can serve a whole
 * startup snapshot without keeping plaintext values alive afterwards.
 */
data class SecretBatchRequest(
    val stringKeys: Set<String> = emptySet(),
    val longKeys: Set<String> = emptySet(),
    val longDefaults: Map<String, Long> = emptyMap()
)

sealed interface SecretBatchValue {
    data class Text(val value: String?) : SecretBatchValue
    data class Number(val value: Long) : SecretBatchValue
}

data class SecretBatchResult(val values: Map<String, SecretBatchValue>)

/**
 * Optional capability implemented by stores that can serve several keys from one critical
 * section. Callers fall back to per-key reads when a store does not implement it, so existing
 * test doubles keep compiling unchanged.
 */
interface BatchSecretReader {
    fun readBatch(request: SecretBatchRequest): SecretBatchResult
}

/**
 * Memory-only secret store for Keystore-unavailable fallback or JVM unit tests.
 * Secrets kept here never touch disk and vanish when the process terminates.
 */
class InMemorySecretStore(
    override val strings: AppStrings
) : SecretStore, BatchSecretReader {
    override val isHardwareBackedPersistent: Boolean = false
    override val supportsAtomicBatchWrites: Boolean = true
    override val isInsideSecureHardware: Boolean = false
    override val isStrongBoxBacked: Boolean = false
    private val values = ConcurrentHashMap<String, String>()
    private val longs = ConcurrentHashMap<String, Long>()

    override fun getString(key: String): String? = values[key]

    override fun putString(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }

    override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue

    override fun putLong(key: String, value: Long) {
        longs[key] = value
    }

    override fun removeKeys(vararg keys: String) {
        keys.forEach {
            values.remove(it)
            longs.remove(it)
        }
    }

    override fun writeBatch(batch: SecretWriteBatch): SecretBatchCommitOutcome {
        synchronized(this) {
            batch.mutations.forEach { mutation ->
                when (mutation) {
                    is SecretMutation.PutString -> if (mutation.value == null) {
                        values.remove(mutation.key)
                        longs.remove(mutation.key)
                    } else {
                        values[mutation.key] = mutation.value
                    }
                    is SecretMutation.PutLong -> if (mutation.value == null) {
                        values.remove(mutation.key)
                        longs.remove(mutation.key)
                    } else {
                        longs[mutation.key] = mutation.value
                    }
                    is SecretMutation.Remove -> {
                        values.remove(mutation.key)
                        longs.remove(mutation.key)
                    }
                }
            }
        }
        return SecretBatchCommitOutcome.PERSISTED
    }

    override fun readBatch(request: SecretBatchRequest): SecretBatchResult {
        val result = LinkedHashMap<String, SecretBatchValue>(
            request.stringKeys.size + request.longKeys.size
        )
        request.stringKeys.forEach { key ->
            result[key] = SecretBatchValue.Text(values[key])
        }
        request.longKeys.forEach { key ->
            result[key] = SecretBatchValue.Number(longs[key] ?: request.longDefaults[key] ?: 0L)
        }
        return SecretBatchResult(result)
    }

    override fun clearAll() {
        values.clear()
        longs.clear()
    }
}

/**
 * Runtime-resilient wrapper around any [SecretStore].
 *
 * Failures are told apart by [SecretFailureClassifier]:
 *
 * - **Confirmed corrupt** (bad tag, invalidated or missing master key, garbage keyset): catches it
 *   without crashing the main thread, records a sanitized non-fatal diagnostic, permanently
 *   switches this process to volatile [InMemorySecretStore] (NEVER plaintext disk), and destroys
 *   the encrypted container on disk so stale ciphertext cannot outlive the downgrade.
 * - **Possibly transient** (everything else): the disk container and master key are never
 *   destroyed by such an error, however often it repeats. The operation is retried once at once
 *   (no waiting, this may run on the main thread). If it still fails, reads return null, writes
 *   and removals are parked in [pending] (visible to later reads in this process) and replayed
 *   in order by the next operation that reaches the store. The crash sanitizer's quiet read
 *   ([readBatchQuietly]) is an exception to both outcomes above: it answers from [pending]
 *   and the delegate, or from the in-memory store once this one is downgraded, without
 *   replaying, and on its own behalf records, downgrades and destroys nothing; a key it
 *   cannot read is reported as missing. A container that is really broken is found by the
 *   probe of the next cold start. A failure counts only when the delegate throws:
 *   [KeystoreSecretStore] writes atomically and throws a sanitized `IOException` when a write
 *   fails, so a refused save is parked and announced like any other transient failure and replayed
 *   once the store answers again; the branch is entered by any failing read or write.
 *
 * Deleting stays strict, but only for a credential the user removed ([removeCredentials]): that
 * removal goes straight to the disk store and is written through. If the disk still refuses it
 * after its retry, it is not left in this process, where it would die and the next launch would
 * read the credential again: the store is degraded to memory and the container destroyed, the other
 * saved credentials with it. Bookkeeping and the sessions the app ends on its own take the ordinary
 * [removeKeys], which may be parked like any write. An explicit wipe ([wipeAllSecrets]) that cannot
 * clear the store destroys the whole container for the same reason.
 */
internal class ResilientSecretStore(
    private val delegate: SecretStore,
    /**
     * Destroys the encrypted container on disk together with its Keystore master key, and says
     * what that achieved. Null only for test doubles that have no real disk container.
     */
    private val deleteDiskContainer: (() -> ContainerDestruction)? = null,
    /**
     * What the last attempt to destroy the container achieved, when [delegate] is already the
     * volatile fallback: Keystore init failed on this launch, or a recorded destruction did not
     * finish before it. A master key that survived means a container of an earlier launch may
     * still be on disk and readable; a record the disk refused means no launch retries by itself.
     */
    private val unfinishedDestruction: ContainerDestruction? = null,
    /**
     * Whether a complete clear-all on this store also covers the active new container. False only
     * for a launch that fell back to memory to finish a legacy container wipe, where clear-all
     * destroys the legacy container but never reaches the new one: such a launch must not withdraw
     * the import wipe marker that still tells the next launch to destroy the new container.
     */
    private val clearAllCoversActiveContainer: Boolean = true
) : SecretStore, BatchSecretReader {

    private val memoryFallback = InMemorySecretStore(delegate.strings)

    override val strings: AppStrings get() = delegate.strings

    /** Guards [pending] and every sequence of delegate calls, so replay never races a wipe. */
    private val lock = Any()

    /** Writes and removals the disk store could not take yet, newest operation per key. */
    private val pending = LinkedHashMap<String, PendingOp>()

    /** Number of keys in [pending]; equals pending.size whenever [lock] is not held for a mutation. */
    @Volatile
    private var parkedWriteCount: Int = 0

    private sealed interface PendingOp {
        data class PutString(val value: String?) : PendingOp
        data class PutLong(val value: Long) : PendingOp
        object Remove : PendingOp
    }

    private sealed interface Attempt<out T> {
        data class Ok<T>(val value: T) : Attempt<T>
        class Transient(val error: Throwable) : Attempt<Nothing>
        object Degraded : Attempt<Nothing>
    }

    @Volatile
    private var fallbackActive: Boolean = false

    /** Set while the disk store is failing transiently; cleared once every parked op was replayed. */
    @Volatile
    private var transientError: String? = null

    @Volatile
    private var lastWipeFailure: String? = null

    /**
     * The note of the latest attempt to destroy the container. A later attempt replaces it: two
     * attempts in one run can disagree about whether anything retries, and both at once contradict
     * each other.
     */
    @Volatile
    private var lastContainerNote: String? = null

    /**
     * Called after this store has given up on the disk, so that whoever displays its state can
     * re-read it. Null when no owner has attached: the store is usable on its own.
     */
    @Volatile
    internal var onDowngradedToMemory: (() -> Unit)? = null

    /**
     * Called after every parked write or removal was replayed successfully, while this store still
     * holds its monitor and without a degraded fallback active. The owner must not acquire
     * [AppPreferences.secretStateLock] here for the same reason as [onDowngradedToMemory]. Null when
     * no owner has attached.
     */
    @Volatile
    internal var onPendingDrained: (() -> Unit)? = null

    @Volatile
    private var activeSavedSecretsMaySurvive: Boolean = unfinishedDestruction?.secretsGone == false

    /** False while a readable container is left and the disk refused the record that has the next launch destroy it. */
    @Volatile
    private var activeWipeRetryIsRecorded: Boolean = unfinishedDestruction?.record != WipeRecord.UNRECORDED

    @Volatile
    private var legacyCleanupResidual: Boolean = false

    @Volatile
    private var legacyCleanupRetryRecorded: Boolean = true

    /**
     * Optional cleanup for the legacy source container after a verified migration. Attached by the
     * owner once the new active store is open; user clear/sign-out actions retry it and report a
     * readable residual instead of claiming success.
     */
    @Volatile
    internal var legacyCleanupHook: LegacySecretCleanupHook? = null

    /**
     * Seeds the legacy-cleanup state from a migration that already ran its cleanup step and left a
     * readable legacy residual (or a pending cleanup record). Uses the same flags and note as a
     * cleanup attempt on a user action, so Settings shows the residual immediately and a later
     * sign-out or clear-all retries it through [legacyCleanupHook].
     */
    internal fun seedLegacyCleanupOutcome(outcome: ContainerDestruction?) {
        val residualReadable = outcome?.secretsGone != true
        val retryRecorded = outcome?.record != WipeRecord.UNRECORDED
        applyLegacyCleanupResult(
            LegacyCleanupAttempt(
                attempted = outcome != null,
                outcome = outcome,
                residualReadable = residualReadable,
                retryRecorded = retryRecorded,
                destroyedReadableContainer = false
            )
        )
    }

    override val savedSecretsMaySurviveWipe: Boolean
        get() = activeSavedSecretsMaySurvive || legacyCleanupResidual

    /** False while a readable container is left and the disk refused the record that has the next launch destroy it. */
    override val wipeRetryIsRecorded: Boolean
        get() = activeWipeRetryIsRecorded && legacyCleanupRetryRecorded

    // Not read from [unfinishedDestruction]: as far as this store is concerned a launch that stayed
    // off the disk has destroyed nothing, and "Clear all data" in it must still try while a
    // container can be read. A record that stayed although its container is gone is left to the
    // next launch: nothing is at stake until then.
    @Volatile
    private var diskContainerDeleted: Boolean = false

    /**
     * Why the store gave up on the disk, if it did: the text of a runtime failure, or the error
     * type of a removal the disk refused.
     */
    @Volatile
    private var runtimeFallbackError: String? = null

    @Volatile
    private var forcedWipeType: String? = null

    override val isHardwareBackedPersistent: Boolean
        get() = !fallbackActive && delegate.isHardwareBackedPersistent

    override val supportsAtomicBatchWrites: Boolean = true

    override val isInsideSecureHardware: Boolean
        get() = !fallbackActive && delegate.isInsideSecureHardware

    override val isStrongBoxBacked: Boolean
        get() = !fallbackActive && delegate.isStrongBoxBacked

    override val runtimeFailureError: String?
        get() {
            // Whether the old credentials may still come back is said by the note of the last
            // destruction attempt, which follows each attempt; the line here is the same either way.
            val gaveUp = runtimeFallbackError ?: forcedWipeType?.let { type ->
                strings.format(R.string.settings_secret_removal_forced_wipe, type)
            }
            val temporarilyUnavailable = if (fallbackActive) null else transientError
            val messages = listOfNotNull(
                gaveUp,
                temporarilyUnavailable,
                lastWipeFailure,
                lastContainerNote
            )
            if (messages.isNotEmpty()) return messages.joinToString(strings[R.string.settings_secret_error_separator])
            return delegate.runtimeFailureError
        }

    override fun getString(key: String): String? = synchronized(lock) {
        replayPending()
        if (fallbackActive) return memoryFallback.getString(key)
        when (val op = pending[key]) {
            is PendingOp.PutString -> return op.value
            null -> Unit
            else -> return null
        }
        when (val attempt = attempt { delegate.getString(key) }) {
            is Attempt.Ok -> attempt.value
            is Attempt.Transient -> null
            Attempt.Degraded -> memoryFallback.getString(key)
        }
    }

    override fun putString(key: String, value: String?): Unit = synchronized(lock) {
        if (fallbackActive) {
            memoryFallback.putString(key, value)
            return
        }
        pending[key] = PendingOp.PutString(value)
        parkedWriteCount = pending.size
        replayPending()
    }

    override fun getLong(key: String, defaultValue: Long): Long = synchronized(lock) {
        replayPending()
        if (fallbackActive) return memoryFallback.getLong(key, defaultValue)
        when (val op = pending[key]) {
            is PendingOp.PutLong -> return op.value
            null -> Unit
            else -> return defaultValue
        }
        when (val attempt = attempt { delegate.getLong(key, defaultValue) }) {
            is Attempt.Ok -> attempt.value
            is Attempt.Transient -> defaultValue
            Attempt.Degraded -> memoryFallback.getLong(key, defaultValue)
        }
    }

    override fun putLong(key: String, value: Long): Unit = synchronized(lock) {
        if (fallbackActive) {
            memoryFallback.putLong(key, value)
            return
        }
        pending[key] = PendingOp.PutLong(value)
        parkedWriteCount = pending.size
        replayPending()
    }

    override fun removeKeys(vararg keys: String): Unit = synchronized(lock) {
        if (fallbackActive) {
            memoryFallback.removeKeys(*keys)
            return
        }
        keys.forEach { pending[it] = PendingOp.Remove }
        parkedWriteCount = pending.size
        replayPending()
    }

    override fun writeBatch(batch: SecretWriteBatch): SecretBatchCommitOutcome = synchronized(lock) {
        val wasFallback = fallbackActive
        val replayFailed = replayPending() != null
        if (wasFallback) {
            memoryFallback.writeBatch(batch)
            return SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY
        }
        if (fallbackActive) return SecretBatchCommitOutcome.STORAGE_DEGRADED
        if (pending.isNotEmpty() || replayFailed) return SecretBatchCommitOutcome.NOT_PERSISTED
        val outcome = if (delegate.supportsAtomicBatchWrites) {
            runAtomicBatch(batch)
        } else {
            runNonAtomicBatch(batch)
        }
        if (outcome == SecretBatchCommitOutcome.PERSISTED && !delegate.isHardwareBackedPersistent) {
            SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY
        } else {
            outcome
        }
    }

    private fun runAtomicBatch(batch: SecretWriteBatch): SecretBatchCommitOutcome {
        var failure: Exception
        try {
            val outcome = delegate.writeBatch(batch)
            if (outcome == SecretBatchCommitOutcome.PERSISTED && pending.isEmpty()) transientError = null
            return outcome
        } catch (e: Exception) {
            failure = e
        }
        if (SecretFailureClassifier.classify(failure) == SecretFailureKind.POSSIBLY_TRANSIENT) {
            try {
                val outcome = delegate.writeBatch(batch)
                if (outcome == SecretBatchCommitOutcome.PERSISTED && pending.isEmpty()) transientError = null
                return outcome
            } catch (e: Exception) {
                failure = e
            }
        }
        return if (SecretFailureClassifier.classify(failure) == SecretFailureKind.CONFIRMED_CORRUPT) {
            degradeToMemory(failure)
            SecretBatchCommitOutcome.STORAGE_DEGRADED
        } else {
            noteTransientFailure(failure)
            SecretBatchCommitOutcome.NOT_PERSISTED
        }
    }

    private data class BatchSnapshot(
        val key: String,
        val oldString: String?,
        val oldLong: Long
    )

    private fun runNonAtomicBatch(batch: SecretWriteBatch): SecretBatchCommitOutcome {
        val snapshots = LinkedHashMap<String, BatchSnapshot>()
        try {
            batch.mutations.forEach { mutation ->
                val key = when (mutation) {
                    is SecretMutation.PutString -> mutation.key
                    is SecretMutation.PutLong -> mutation.key
                    is SecretMutation.Remove -> mutation.key
                }
                if (key !in snapshots) {
                    val oldString = delegate.getString(key)
                    val oldLong = delegate.getLong(key, ABSENT_LONG)
                    if (oldString != null && oldLong != ABSENT_LONG) {
                        return SecretBatchCommitOutcome.PARTIAL_UNKNOWN
                    }
                    snapshots[key] = BatchSnapshot(key, oldString, oldLong)
                }
            }
        } catch (e: Exception) {
            return if (SecretFailureClassifier.classify(e) == SecretFailureKind.CONFIRMED_CORRUPT) {
                degradeToMemory(e)
                SecretBatchCommitOutcome.STORAGE_DEGRADED
            } else {
                noteTransientFailure(e)
                SecretBatchCommitOutcome.NOT_PERSISTED
            }
        }
        val applied = ArrayList<BatchSnapshot>(batch.mutations.size)
        try {
            batch.mutations.forEach { mutation ->
                when (mutation) {
                    is SecretMutation.PutString -> if (mutation.value == null) {
                        delegate.removeKeys(mutation.key)
                    } else {
                        delegate.putString(mutation.key, mutation.value)
                    }
                    is SecretMutation.PutLong -> if (mutation.value == null) {
                        delegate.removeKeys(mutation.key)
                    } else {
                        delegate.putLong(mutation.key, mutation.value)
                    }
                    is SecretMutation.Remove -> delegate.removeKeys(mutation.key)
                }
                val appliedKey = when (mutation) {
                    is SecretMutation.PutString -> mutation.key
                    is SecretMutation.PutLong -> mutation.key
                    is SecretMutation.Remove -> mutation.key
                }
                applied += snapshots.getValue(appliedKey)
            }
        } catch (e: Exception) {
            if (SecretFailureClassifier.classify(e) == SecretFailureKind.CONFIRMED_CORRUPT) {
                degradeToMemory(e)
                return SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            noteTransientFailure(e)
            return try {
                applied.asReversed().forEach { snapshot ->
                    when {
                        snapshot.oldString != null -> delegate.putString(snapshot.key, snapshot.oldString)
                        snapshot.oldLong != ABSENT_LONG -> delegate.putLong(snapshot.key, snapshot.oldLong)
                        else -> delegate.removeKeys(snapshot.key)
                    }
                }
                SecretBatchCommitOutcome.NOT_PERSISTED
            } catch (_: Exception) {
                SecretBatchCommitOutcome.PARTIAL_UNKNOWN
            }
        }
        if (pending.isEmpty()) transientError = null
        return SecretBatchCommitOutcome.PERSISTED
    }

    /** True while at least one write or removal is parked waiting for the disk to recover. */
    internal val hasParkedWrites: Boolean
        get() = parkedWriteCount > 0

    /** True once the store gave up on the disk for this process (runtime downgrade). */
    internal val hasDegradedFallback: Boolean
        get() = fallbackActive

    /** True while the disk store is failing transiently; cleared once every parked op was replayed. */
    internal val hasRecordedTransientFailure: Boolean
        get() = transientError != null

    /** False only when a complete clear-all cannot touch the active new container on this launch. */
    internal val isActiveContainerCoveredByClearAll: Boolean
        get() = clearAllCoversActiveContainer

    /** True while any of [keys] has a parked write or removal waiting for the disk. */
    internal fun hasParkedWritesAmong(keys: Collection<String>): Boolean = synchronized(lock) {
        keys.any { pending.containsKey(it) }
    }

    /** Write-time predicate: no transient error, nothing parked, not downgraded. Lock-free. */
    internal fun canPersistWritesNow(): Boolean =
        !fallbackActive && delegate.isHardwareBackedPersistent && parkedWriteCount == 0 && transientError == null

    /** Post-write predicate: deliberately ignores a transient read error. Lock-free. */
    internal fun allWritesPersisted(): Boolean =
        !fallbackActive && delegate.isHardwareBackedPersistent && parkedWriteCount == 0

    internal fun credentialWriteState(key: String): CredentialWriteState = synchronized(lock) {
        when {
            fallbackActive -> CredentialWriteState.MEMORY_ONLY
            pending.containsKey(key) -> CredentialWriteState.PARKED
            else -> CredentialWriteState.PERSISTED
        }
    }

    /** Atomically distinguishes a discard from a key that was never parked or can never be dropped. */
    internal fun discardParkedWriteResult(key: String): ParkedDiscardResult = synchronized(lock) {
        if (fallbackActive) return ParkedDiscardResult.NOT_PARKED
        val removed = pending.remove(key) != null
        if (removed) {
            parkedWriteCount = pending.size
            ParkedDiscardResult.DISCARDED
        } else if (pending.containsKey(key)) {
            // A pending map that refuses to remove the key (test seam) still counts as parked.
            ParkedDiscardResult.STILL_PARKED
        } else {
            ParkedDiscardResult.NOT_PARKED
        }
    }

    internal fun discardParkedWrite(key: String): Boolean =
        discardParkedWriteResult(key) == ParkedDiscardResult.DISCARDED

    internal fun readBatchForSnapshot(request: SecretBatchRequest): SnapshotBatchRead =
        synchronized(lock) { readBatchLocked(request) }

    override fun readBatch(request: SecretBatchRequest): SecretBatchResult =
        synchronized(lock) { readBatchLocked(request).result }

    private fun readBatchLocked(request: SecretBatchRequest): SnapshotBatchRead {
        val replayFailed = replayPending() != null
        if (fallbackActive) {
            return SnapshotBatchRead(memoryFallback.readBatch(request), complete = true)
        }

        val parked = parkedAnswersLocked(request)
        val values = parked.values
        if (parked.nothingLeftForTheDelegate) {
            return SnapshotBatchRead(SecretBatchResult(values), complete = !replayFailed)
        }

        var complete = !replayFailed
        when (val attempt = attempt { readFrom(delegate, parked.delegated) }) {
            is Attempt.Ok -> values.putAll(attempt.value.values)
            is Attempt.Transient -> {
                complete = false
                fillBatchDefaults(values, request)
            }
            Attempt.Degraded -> {
                values.putAll(memoryFallback.readBatch(request).values)
                complete = true // the memory fallback is authoritative, not a partial read
            }
        }
        fillBatchDefaults(values, request)
        return SnapshotBatchRead(SecretBatchResult(values), complete)
    }

    /** What the parked operations answer themselves, and what is left to the delegate. */
    private class ParkedAnswers(
        val values: MutableMap<String, SecretBatchValue>,
        val delegated: SecretBatchRequest
    ) {
        val nothingLeftForTheDelegate: Boolean
            get() = delegated.stringKeys.isEmpty() && delegated.longKeys.isEmpty()
    }

    /** The values the parked operations answer, and the request they leave to the delegate. */
    private fun parkedAnswersLocked(request: SecretBatchRequest): ParkedAnswers {
        val values = LinkedHashMap<String, SecretBatchValue>(
            request.stringKeys.size + request.longKeys.size
        )
        val unresolvedStrings = ArrayList<String>(request.stringKeys.size)
        val unresolvedLongs = ArrayList<String>(request.longKeys.size)

        request.stringKeys.forEach { key ->
            when (val op = pending[key]) {
                is PendingOp.PutString -> values[key] = SecretBatchValue.Text(op.value)
                PendingOp.Remove -> values[key] = SecretBatchValue.Text(null)
                null -> unresolvedStrings += key
                is PendingOp.PutLong -> values[key] = SecretBatchValue.Text(null)
            }
        }
        request.longKeys.forEach { key ->
            when (val op = pending[key]) {
                is PendingOp.PutLong -> values[key] = SecretBatchValue.Number(op.value)
                PendingOp.Remove -> values[key] = SecretBatchValue.Number(request.longDefaults[key] ?: 0L)
                null -> unresolvedLongs += key
                is PendingOp.PutString -> values[key] = SecretBatchValue.Number(request.longDefaults[key] ?: 0L)
            }
        }
        return ParkedAnswers(
            values,
            SecretBatchRequest(
                stringKeys = unresolvedStrings.toSet(),
                longKeys = unresolvedLongs.toSet(),
                longDefaults = request.longDefaults
            )
        )
    }

    /** Reads through the batch interface when the store has one, key by key otherwise. */
    private fun readFrom(target: SecretStore, batch: SecretBatchRequest): SecretBatchResult {
        val reader = target as? BatchSecretReader
        if (reader != null) return reader.readBatch(batch)
        val copied = LinkedHashMap<String, SecretBatchValue>(
            batch.stringKeys.size + batch.longKeys.size
        )
        batch.stringKeys.forEach { key ->
            copied[key] = SecretBatchValue.Text(target.getString(key))
        }
        batch.longKeys.forEach { key ->
            copied[key] = SecretBatchValue.Number(
                target.getLong(key, batch.longDefaults[key] ?: 0L)
            )
        }
        return SecretBatchResult(copied)
    }

    /**
     * For the crash sanitizer: the values a [readBatch] call covers, except that parked
     * operations answer from [pending] without being replayed and a failing delegate read never
     * downgrades the store. It adds no lock beyond this store's monitor; a delegate read takes
     * the delegate's own locks as any read does. On its own behalf this store records nothing
     * and degrades nothing: the first failure of a delegate read is classified only to decide
     * whether to retry it once at once, and that classification is not recorded. A key that
     * still cannot be read is reported as missing, with no note of its own. The delegate's own
     * read runs as any read does, its housekeeping included, so whatever it records for
     * itself it still records.
     *
     * That is what makes it safe from any thread. The sanitizer is asked for secrets by whichever
     * thread records a failure, and that thread may hold this lock while a mutation holds the
     * owner's state lock and waits for this one; a read that needed the state lock closed that
     * cycle. It may also be asked while this very thread is inside a delegate call, so it must
     * not replay, which would re-enter the caller's own iteration. Parked writes answer here even
     * when a [readBatch] call would have replayed them first and then failed its own read.
     */
    internal fun readBatchQuietly(request: SecretBatchRequest): SecretBatchResult =
        synchronized(lock) {
            if (fallbackActive) return memoryFallback.readBatch(request)
            val parked = parkedAnswersLocked(request)
            val values = parked.values
            if (!parked.nothingLeftForTheDelegate) {
                readDelegateQuietly(parked.delegated)?.let { values.putAll(it.values) }
            }
            fillBatchDefaults(values, request)
            SecretBatchResult(values)
        }

    /**
     * One read, plus the single immediate retry every read gets when the first failure looks
     * transient. A second failure is not classified again: the delegated keys are left to
     * [fillBatchDefaults] and reported as missing.
     */
    private fun readDelegateQuietly(batch: SecretBatchRequest): SecretBatchResult? =
        try {
            readFrom(delegate, batch)
        } catch (first: Throwable) {
            if (SecretFailureClassifier.classify(first) != SecretFailureKind.POSSIBLY_TRANSIENT) {
                null
            } else {
                try { readFrom(delegate, batch) } catch (_: Throwable) { null }
            }
        }

    private fun fillBatchDefaults(
        values: MutableMap<String, SecretBatchValue>,
        request: SecretBatchRequest
    ) {
        request.stringKeys.forEach { key ->
            if (key !in values) values[key] = SecretBatchValue.Text(null)
        }
        request.longKeys.forEach { key ->
            if (key !in values) {
                values[key] = SecretBatchValue.Number(request.longDefaults[key] ?: 0L)
            }
        }
    }

    override fun removeCredentials(vararg keys: String): CredentialRemoval {
        return synchronized(lock) {
            val wasPersisting = isHardwareBackedPersistent
            // Read before anything is touched: whether this call destroyed a container a later
            // launch could still have read is what decides between "nothing changed" and
            // "credentials gone".
            val wasSurviving = activeSavedSecretsMaySurvive
            if (wasPersisting) {
                // Parked operations on these keys are void: the credential is to be gone, and one
                // of them replayed later would put it back.
                keys.forEach { pending.remove(it) }
                parkedWriteCount = pending.size
                // Straight to the disk store, not through the replay: that stops at the first
                // operation the disk refuses, and a removal queued behind it would not even be
                // tried.
                when (val outcome = attempt { delegate.removeCredentials(*keys) }) {
                    // The removal was written and the disk still refused it. Left in this process
                    // it would die there, and the next launch would read the credential again.
                    // Something the user deleted must not come back: stop persisting, destroy
                    // what is persisted.
                    is Attempt.Transient -> degradeToMemory(outcome.error, removalForcedIt = true)
                    // A confirmed-corrupt failure has made the store give up inside `attempt`
                    // already.
                    Attempt.Degraded -> Unit
                    is Attempt.Ok -> Unit
                }
            } else if (fallbackActive) {
                memoryFallback.removeKeys(*keys)
            } else {
                delegate.removeKeys(*keys)
            }
            // A container this store does not use may still hold the credential: one a launch
            // that fell back to memory could not destroy, or one whose master key an earlier
            // destruction did not get. The session being signed out of is the one in it, so the
            // destruction is tried again here. (A store that gave up just above has made its own
            // attempt.)
            if (!wasPersisting && activeSavedSecretsMaySurvive && !destroyDiskContainerSafely()) {
                noteContainerSurvived()
            }
            val activeOutcome = when {
                // Judged by the store's state around the call, not by what the removal alone
                // returned: this first branch needs what a later launch could read before it, the
                // others what is left after.
                !wasPersisting && !wasSurviving -> CredentialRemoval.NOTHING_PERSISTED
                // The container survived. A later launch destroys it before it opens anything,
                // but only when the disk took the record that says so; without it the session is
                // simply back.
                activeSavedSecretsMaySurvive && activeWipeRetryIsRecorded ->
                    CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND
                activeSavedSecretsMaySurvive -> CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED
                // A store that gave up here, or a container that could still be read until this
                // call destroyed it: the saved credentials are gone either way.
                !wasPersisting || !isHardwareBackedPersistent ->
                    CredentialRemoval.SAVED_CREDENTIALS_CLEARED
                else -> CredentialRemoval.PERSISTED
            }
            val hook = legacyCleanupHook
            if (hook == null) {
                activeOutcome
            } else {
                val attempt = retryLegacyCleanup(hook)
                if (applyLegacyCleanupResult(attempt)) {
                    // The active removal did not make the legacy copy go away; a readable legacy
                    // container still holds saved credentials, so this must not be reported as
                    // persisted.
                    when {
                        activeOutcome == CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED ->
                            CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED
                        attempt.retryRecorded -> CredentialRemoval.SAVED_CREDENTIALS_LEFT_BEHIND
                        else -> CredentialRemoval.SAVED_CREDENTIALS_LEFT_UNRECORDED
                    }
                } else if (
                    activeOutcome == CredentialRemoval.NOTHING_PERSISTED &&
                    attempt.destroyedReadableContainer
                ) {
                    // The active store changed nothing, but this call destroyed a readable
                    // container of an earlier launch: every saved credential is gone now.
                    CredentialRemoval.SAVED_CREDENTIALS_CLEARED
                } else {
                    activeOutcome
                }
            }
        }
    }

    override fun clearAll() {
        // Never return early when fallback is active: the encrypted container may still be on
        // disk and must be destroyed, and a failed attempt must be recorded (see wipeAllSecrets).
        wipeAllSecrets()
    }

    override fun wipeAllSecrets(): SecretWipeResult = synchronized(lock) {
        memoryFallback.clearAll()
        // Parked values are credentials too: they must not be replayed after the wipe.
        pending.clear()
        parkedWriteCount = 0
        // Reflect only the latest wipe attempt in the error surface.
        lastWipeFailure = null
        lastContainerNote = null

        var delegateCleared = true
        var delegateError: String? = null
        // A delegated clear may recreate an empty encrypted container. If this wipe must destroy
        // the container below, do not let a successful earlier destruction hide the fresh file.
        diskContainerDeleted = false
        try {
            // Always attempt the real encrypted store, even after the runtime fallback was
            // activated. Skipping it would leave ciphertext on disk while the UI reports the
            // credentials as cleared.
            delegate.clearAll()
            transientError = null
        } catch (t: Throwable) {
            delegateCleared = false
            delegateError = strings.format(R.string.settings_secret_delegate_clear_failed, secretErrorTypeName(t))
            SafeCrashRecorder.recordNonFatal("encrypted_prefs_clear_all", t)
            if (!fallbackActive) {
                // An explicit wipe that cannot reach the disk must not report success, whatever
                // the cause: switch to memory and destroy the disk container below.
                degradeToMemory(t)
            }
        }

        // Deleting the container is mandatory whenever the app is (or just became) memory-only,
        // when a container of an earlier session is still readable, or when the delegate is a
        // detached in-memory store left behind by a failed init.
        val mustDestroyContainer = fallbackActive || activeSavedSecretsMaySurvive || !delegateCleared
        var containerDeleted = false
        var deletionError: String? = null
        if (mustDestroyContainer) {
            containerDeleted = destroyDiskContainerSafely()
            if (!containerDeleted) {
                deletionError = containerSurvivedNote()
            }
        }

        val activeDiskCleared = when {
            containerDeleted -> true
            mustDestroyContainer -> false
            else -> delegateCleared
        }

        // Only an outcome that leaves recoverable credentials behind is reported as a failure.
        // A failed encrypted commit followed by a successful container delete is fully remediated
        // and is still logged through SafeCrashRecorder above.
        val activeFailure = when {
            deletionError != null -> appendFailure(delegateError, deletionError)
            delegateCleared -> null
            containerDeleted -> null
            else -> delegateError
        }

        var legacyFailure: String? = null
        val hook = legacyCleanupHook
        if (hook != null) {
            val attempt = retryLegacyCleanup(hook)
            if (applyLegacyCleanupResult(attempt)) {
                legacyFailure = lastContainerNote ?: containerSurvivedNote()
            } else if (deletionError != null) {
                lastContainerNote = containerSurvivedNote()
            }
        }

        val failure = if (legacyFailure != null) {
            appendFailure(activeFailure, legacyFailure)
        } else {
            activeFailure
        }
        val diskCleared = activeDiskCleared && legacyFailure == null

        // A failed encrypted commit followed by a successful container delete is fully remediated:
        // it must not be reported as residual risk, but the diagnostic must stay visible.
        val remediatedDiagnostic = if (failure == null && delegateError != null) {
            strings.format(R.string.settings_secret_remediated_diagnostic, delegateError)
        } else {
            null
        }

        val result = SecretWipeResult(
            // When fallbackActive the app only ever reads memoryFallback, which was just cleared.
            memoryCleared = fallbackActive || delegateCleared,
            diskCleared = diskCleared,
            diskContainerDeleted = containerDeleted,
            failure = failure,
            diagnostic = remediatedDiagnostic
        )
        // The two kinds are kept apart so that each shows only what its latest attempt said.
        lastWipeFailure = if (failure == null) remediatedDiagnostic else delegateError
        lastContainerNote = when {
            legacyFailure != null -> legacyFailure
            deletionError != null -> containerSurvivedNote()
            activeSavedSecretsMaySurvive || legacyCleanupResidual -> containerSurvivedNote()
            else -> null
        }
        result
    }

    /**
     * Runs one delegate operation with one immediate retry (no sleeping). A confirmed-corrupt
     * failure degrades the store; a transient one is recorded and reported to the caller.
     */
    private fun <T> attempt(op: () -> T): Attempt<T> {
        var failure: Throwable
        try {
            return Attempt.Ok(op()).also { if (pending.isEmpty()) transientError = null }
        } catch (t: Throwable) {
            failure = t
        }
        if (SecretFailureClassifier.classify(failure) == SecretFailureKind.POSSIBLY_TRANSIENT) {
            try {
                return Attempt.Ok(op()).also { if (pending.isEmpty()) transientError = null }
            } catch (t: Throwable) {
                failure = t
            }
        }
        return if (SecretFailureClassifier.classify(failure) == SecretFailureKind.CONFIRMED_CORRUPT) {
            degradeToMemory(failure)
            Attempt.Degraded
        } else {
            noteTransientFailure(failure)
            Attempt.Transient(failure)
        }
    }

    /**
     * Replays parked writes and removals in order. Stops at the first one the disk store still
     * refuses and returns its error (null when nothing is left or the store was degraded); a
     * confirmed-corrupt failure moves everything left into memory instead.
     */
    private fun replayPending(): Throwable? {
        if (pending.isEmpty() || fallbackActive) return null
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val (key, op) = iterator.next()
            when (val outcome = attempt { applyToDelegate(key, op) }) {
                is Attempt.Ok -> {
                    iterator.remove()
                    parkedWriteCount = pending.size
                }
                is Attempt.Transient -> return outcome.error
                Attempt.Degraded -> return null
            }
        }
        transientError = null
        if (pending.isEmpty() && !fallbackActive) {
            // The store is fully drained again: the owner may withdraw a marker it recorded for
            // these parked writes. A throwing callback must not turn a successful replay into a
            // failure; the delegate operations have already landed.
            runCatching { onPendingDrained?.invoke() }
        }
        return null
    }

    private fun applyToDelegate(key: String, op: PendingOp) {
        when (op) {
            is PendingOp.PutString -> delegate.putString(key, op.value)
            is PendingOp.PutLong -> delegate.putLong(key, op.value)
            PendingOp.Remove -> delegate.removeKeys(key)
        }
    }

    private fun applyToMemory(key: String, op: PendingOp) {
        when (op) {
            is PendingOp.PutString -> memoryFallback.putString(key, op.value)
            is PendingOp.PutLong -> memoryFallback.putLong(key, op.value)
            PendingOp.Remove -> memoryFallback.removeKeys(key)
        }
    }

    private fun noteTransientFailure(error: Throwable) {
        SafeCrashRecorder.recordNonFatal("encrypted_prefs_transient", error)
        transientError = strings.format(
            R.string.settings_secret_temporarily_unavailable,
            secretErrorTypeName(error)
        )
        runCatching {
            Log.w(TAG, "Encrypted secret store transient failure (${secretErrorTypeName(error)}); keeping container, retrying later")
        }
    }

    /**
     * Tries to destroy the disk container; true when nothing on it can be read back any more.
     * [savedSecretsMaySurviveWipe] follows the attempt: a master key that is still there is what
     * keeps a later launch able to read the credential.
     */
    private fun destroyDiskContainerSafely(): Boolean {
        if (diskContainerDeleted) return true
        val deleter = deleteDiskContainer ?: return false
        val outcome = try {
            deleter()
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("encrypted_prefs_disk_wipe", t)
            // Not known, so assumed: whatever was on the container may still be read, and no
            // record of it is known to be on the disk.
            activeSavedSecretsMaySurvive = true
            activeWipeRetryIsRecorded = false
            return false
        }
        activeSavedSecretsMaySurvive = !outcome.secretsGone
        // Only a record that is known to be missing makes this false: the status then says that
        // no launch retries by itself, and the sign-out is reported as one that may come back.
        activeWipeRetryIsRecorded = outcome.record != WipeRecord.UNRECORDED
        if (outcome.secretsGone) {
            diskContainerDeleted = true
            lastWipeFailure = null
            lastContainerNote = if (legacyCleanupResidual) containerSurvivedNote() else null
        }
        return outcome.secretsGone
    }

    /** Runs the attached legacy-cleanup hook; a throwing hook is an unrecorded readable residual. */
    private fun retryLegacyCleanup(hook: LegacySecretCleanupHook): LegacyCleanupAttempt {
        return try {
            hook.retryForUserAction()
        } catch (t: Throwable) {
            SafeCrashRecorder.recordNonFatal("secret_container_legacy_cleanup", t)
            LegacyCleanupAttempt(
                attempted = true,
                outcome = null,
                residualReadable = true,
                retryRecorded = false
            )
        }
    }

    /**
     * Applies the outcome of a legacy-cleanup attempt. Returns true while a readable legacy
     * container is left; only then does it keep the residual flags and the retry note.
     */
    private fun applyLegacyCleanupResult(attempt: LegacyCleanupAttempt): Boolean {
        if (attempt.residualReadable) {
            legacyCleanupResidual = true
            legacyCleanupRetryRecorded = attempt.retryRecorded
            lastContainerNote = containerSurvivedNote()
            return true
        }
        legacyCleanupResidual = false
        legacyCleanupRetryRecorded = true
        if (activeSavedSecretsMaySurvive) {
            lastContainerNote = containerSurvivedNote()
        } else if (lastContainerNote != null) {
            lastContainerNote = null
        }
        return false
    }

    /**
     * The note for a container that survived its destruction. It promises a retry at the next
     * launch or on clear-all only while the record of the wipe is on the disk: without it, only a
     * sign-out or clear-all tries again.
     */
    private fun containerSurvivedNote(): String =
        if (wipeRetryIsRecorded) {
            strings[R.string.settings_secret_container_destroy_failed_retry]
        } else {
            strings[R.string.settings_secret_container_destroy_failed_unrecorded]
        }

    private fun noteContainerSurvived() {
        // Replaced, not appended: the later attempt is the one that says what is left to do.
        lastContainerNote = containerSurvivedNote()
    }

    private fun appendFailure(existing: String?, addition: String): String =
        if (existing.isNullOrBlank()) addition else strings.format(
            R.string.settings_secret_failure_join,
            existing,
            addition
        )

    /**
     * Gives up on the disk for the rest of this process. [removalForcedIt] tells whether a
     * credential the user deleted is the reason; the status then says so instead of blaming a
     * runtime error, and the non-fatal record can be told apart from a corruption downgrade.
     */
    private fun degradeToMemory(error: Throwable, removalForcedIt: Boolean = false) {
        fallbackActive = true
        transientError = null
        // Whatever was parked belongs to the user's current state; it survives in memory only.
        pending.forEach { (key, op) -> applyToMemory(key, op) }
        pending.clear()
        parkedWriteCount = 0
        val typeName = secretErrorTypeName(error)
        if (runtimeFallbackError == null && forcedWipeType == null) {
            if (removalForcedIt) {
                forcedWipeType = typeName
            } else {
                runtimeFallbackError = strings.format(R.string.settings_secret_runtime_fallback, typeName)
            }
        }
        SafeCrashRecorder.recordNonFatal(
            if (removalForcedIt) "encrypted_prefs_removal_wipe" else "encrypted_prefs",
            error
        )
        // Once decryption/encryption is no longer trustworthy, ciphertext must not outlive the
        // downgrade: otherwise credentials the UI reports as cleared stay recoverable on disk.
        if (!destroyDiskContainerSafely()) {
            noteContainerSurvived()
        }
        runCatching {
            Log.w(
                TAG,
                if (removalForcedIt) {
                    "Encrypted secret store refused a removed credential ($typeName); switched to memory-only"
                } else {
                    "Encrypted secret store runtime failure ($typeName); switched to memory-only fallback"
                }
            )
        }
        // The state Settings shows was read before this; without this it would go on saying the
        // encrypted store is in use. Guarded by the lock, but the monitor is reentrant and the
        // reads it triggers take the memory fallback, so nothing is attempted again here. A refresh
        // that fails must not turn the downgrade itself into a thrown error.
        runCatching { onDowngradedToMemory?.invoke() }
    }

    companion object {
        private const val TAG = "ResilientSecretStore"
        private const val ABSENT_LONG = Long.MIN_VALUE
    }
}

/**
 * Abstraction for non-sensitive preferences to allow clean JVM unit testing.
 */
interface GeneralPrefsStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
    fun getLong(key: String, defaultValue: Long = 0L): Long
    fun putLong(key: String, value: Long)
    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean
    fun putBoolean(key: String, value: Boolean)

    /**
     * [putBoolean] for a value whose whole purpose is to outlive the process: on disk before it
     * returns, not queued for later. Answers whether it was written.
     */
    fun putBooleanDurable(key: String, value: Boolean): Boolean {
        putBoolean(key, value)
        return true
    }

    fun putLongDurable(key: String, value: Long): Boolean { putLong(key, value); return true }

    fun writeDurably(write: GeneralPrefsWrite): Boolean {
        return try {
            write.strings.forEach { (k, v) -> if (v == null) removeKeys(k) else putString(k, v) }
            write.booleans.forEach { (k, v) -> if (v == null) removeKeys(k) else putBoolean(k, v) }
            write.longs.forEach { (k, v) -> if (v == null) removeKeys(k) else putLong(k, v) }
            true
        } catch (e: Exception) { false }
    }

    fun removeKeys(vararg keys: String)
}

class InMemoryGeneralPrefsStore : GeneralPrefsStore {
    private val strings = ConcurrentHashMap<String, String>()
    private val longs = ConcurrentHashMap<String, Long>()
    private val booleans = ConcurrentHashMap<String, Boolean>()

    override fun getString(key: String): String? = strings[key]

    override fun putString(key: String, value: String?) {
        if (value == null) strings.remove(key) else strings[key] = value
    }

    override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue

    override fun putLong(key: String, value: Long) {
        longs[key] = value
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        booleans[key] ?: defaultValue

    override fun putBoolean(key: String, value: Boolean) {
        booleans[key] = value
    }

    override fun removeKeys(vararg keys: String) {
        keys.forEach {
            strings.remove(it)
            longs.remove(it)
            booleans.remove(it)
        }
    }
}

private class SharedPrefsGeneralStore(
    private val prefs: SharedPreferences
) : GeneralPrefsStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String?) {
        val editor = prefs.edit()
        if (value == null) editor.remove(key) else editor.putString(key, value)
        editor.apply()
    }

    override fun getLong(key: String, defaultValue: Long): Long =
        prefs.getLong(key, defaultValue)

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    // commit(), not apply(): apply() only queues the write and flushes it when an Activity stops.
    // A process that is killed instead (force-stop, a crash, power loss) takes the queue with it,
    // and the one thing this value exists for is to be read by the next process.
    override fun putBooleanDurable(key: String, value: Boolean): Boolean =
        prefs.edit().putBoolean(key, value).commit()

    override fun putLongDurable(key: String, value: Long): Boolean = prefs.edit().putLong(key, value).commit()

    override fun writeDurably(write: GeneralPrefsWrite): Boolean {
        val editor = prefs.edit()
        write.strings.forEach { (k, v) -> if (v == null) editor.remove(k) else editor.putString(k, v) }
        write.booleans.forEach { (k, v) -> if (v == null) editor.remove(k) else editor.putBoolean(k, v) }
        write.longs.forEach { (k, v) -> if (v == null) editor.remove(k) else editor.putLong(k, v) }
        return editor.commit()
    }

    override fun removeKeys(vararg keys: String) {
        val editor = prefs.edit()
        keys.forEach { editor.remove(it) }
        editor.apply()
    }
}

/**
 * Defense-in-depth preference & credential manager.
 *
 * Security separation:
 * - Sensitive secrets (`zoteroApiKey`, `oneDriveAccessToken`, `oneDriveRefreshToken`,
 *   `oneDriveTokenExpiresAt`, `oneDrivePkceCodeVerifier`, `oneDriveOAuthState`,
 *   `oneDriveOAuthStateCreatedAt`, account email/display name) are stored EXCLUSIVELY in the
 *   Android Keystore AES-256-GCM versioned container (`noBackupFilesDir/zotero_reader_secure_secrets_v2.bin`,
 *   master key alias `zoteroreader_secret_master_v2`, see [KeystoreSecretStore]). The master key
 *   resides in secure hardware only when the device provides it, which is what
 *   [SecretStore.isInsideSecureHardware] reports. The legacy `EncryptedSharedPreferences`
 *   container is only read during the one-time migration ([LegacySecretMigration]) and is never
 *   the active store again.
 *   They are NEVER downgraded to plaintext SharedPreferences. If Keystore initialization or
 *   runtime decryption fails in a way that proves the container is lost (see
 *   [SecretFailureClassifier]), secrets stay in volatile memory only and
 *   [isSecureStorageAvailable] becomes `false`; the encrypted container on disk is destroyed so
 *   stale ciphertext cannot outlive the downgrade. A possibly transient failure is retried instead
 *   and does not cost the container, with one exception: a credential the user deleted that the
 *   disk still refuses after that retry (see [SecretStore.removeCredentials]). Every destruction
 *   is recorded in the regular preferences before it starts ([PendingContainerWipe]), so a launch
 *   that finds the record destroys what is left before it opens anything, and opens nothing until
 *   the disk has dropped the record.
 * - Non-sensitive preferences (`zoteroUserId`, `zoteroUsername`, `oneDriveClientId`,
 *   `oneDriveBasePath`, `localStorageMirrorPath`, `oneDriveScopeStatus`, `itemSortOrder`,
 *   `themeMode`, `cacheLimitBytes`, `showAutoTags`, `pdfNightInvert`) live in a separate standard
 *   SharedPreferences file.
 *
 * Snapshot reads and lock ordering:
 * - Non-sensitive preference writes build [AppSettingsSnapshot] from [generalStore] plus the
 *   cached [SecretSnapshotSummary] when its `credentialRevision` matches the current secret
 *   revision. This fast path does not acquire `secretStateLock`, does not enter the resilient
 *   store monitor, and performs no Keystore IPC or container decryption (`readBatch`, `getString`
 *   and `getLong` are not called).
 * - The summary is rebuilt only when the secret revision moves (a secret mutation or a runtime
 *   downgrade) or from the downgrade callback. It never contains a raw API key, access/refresh
 *   token, PKCE verifier or OAuth state, and a summary derived from an incomplete (transient
 *   failure) batch is never cached.
 * - The startup OneDrive seed is cached only when its batch read was complete and is stamped with
 *   the revision captured before the read; an incomplete read is returned once and never cached.
 *   The first complete read after an incomplete initial read also stores and publishes the full
 *   summary from that same batch (one-shot, outside `secretStateLock`); lock order is unchanged.
 * - `isSecureStorageAvailable` and `secureStorageError` stay live reads (lock-free/volatile), so
 *   availability and transient error text follow the current state on the next snapshot without
 *   another ciphertext read. The hardware placement flags are cached with the summary because
 *   the Keystore getters are lazily cached per key generation.
 * - Summary replacement is monotonic: a summary replaces the cached one only when
 *   `new.credentialRevision >= cached.credentialRevision`.
 * - Every publisher (non-sensitive writes and `onSecretStoreDowngraded`) builds the snapshot
 *   outside `snapshotPublishLock` and atomically checks the summary revision against the current
 *   revision plus the general-store epoch before assigning `_settingsFlow`. The leaf lock is held
 *   only for those scalar checks and the assignment; no storage, secret-store or
 *   `secretStateLock` call is made while it is held. Among the locks this class owns, the order is
 *   `secretStateLock` / resilient monitor -> `pendingImportRollbackWipeLock` (a leaf lock that may
 *   run up to two synchronous general-store durable writes: a `false` withdrawal and, when a
 *   concurrent downgrade is detected, a `true` re-write) and `secretStateLock` / resilient monitor ->
 *   `snapshotPublishLock`; neither leaf lock ever acquires another lock or calls into
 *   [AppPreferences]. `onPendingDrained` runs under the resilient monitor and takes only the leaf
 *   `pendingImportRollbackWipeLock`, performing at most one synchronous durable commit on the
 *   replaying thread.
 * - `onSecretStoreDowngraded` runs while [ResilientSecretStore] holds its own monitor, so it must
 *   never acquire `secretStateLock`: that would ABBA-deadlock with a secret mutation waiting for
 *   the resilient lock. It increments the revision, re-enters the resilient monitor on the same
 *   thread to read the memory fallback, stores the new summary and publishes through the same
 *   atomic check. If only the secret revision moved (a concurrent mutation that finished its
 *   store call before the downgrade but bumped the revision afterwards, and whose setter never
 *   publishes), it rebuilds the summary from the stable fallback at the current revision and
 *   retries the publish once; a newer general-store epoch is left to the writer that owns it.
 * - `diagnosticsSecretValues()` runs on whichever thread records a failure, so it never takes
 *   `secretStateLock`: the resilient store is read through `readBatchQuietly` under its own
 *   monitor without replaying parked operations or downgrading, and the in-memory store is read
 *   without a lock. Provider callers therefore never wait for `secretStateLock`; the read can
 *   still wait for the resilient monitor and, under it, the delegate's monitor and platform locks.
 */
class AppPreferences internal constructor(
    secretStore: SecretStore,
    private val generalStore: GeneralPrefsStore,
    secureStorageError: String? = null,
    private val initFailure: StoreInitFailure? = null
) {

    private val initialSecureStorageError: String? = secureStorageError

    /** Serialises secret mutations with startup snapshot/seed reads so a revision is atomic. */
    private val secretStateLock = Any()
    private val secretRevisionCounter = AtomicLong(0L)

    internal val secretRevision: Long
        get() = secretRevisionCounter.get()

    private val activeSecretStore: SecretStore = when (secretStore) {
        is InMemorySecretStore -> secretStore
        is ResilientSecretStore -> secretStore
        else -> ResilientSecretStore(secretStore)
    }

    /**
     * True while the durable pending-container-wipe marker was written by this process's import
     * path (a rollback or an import sign-out whose credential writes stayed parked) and has not been
     * withdrawn yet. The store is blocked from persisting credentials while it is set, so a second
     * import cannot report success into a container the next launch would destroy.
     */
    @Volatile
    private var pendingImportRollbackWipe: Boolean =
        runCatching {
            generalStore.getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false)
        }.getOrDefault(false)

    /** True when a successful replay of every parked write may withdraw [pendingImportRollbackWipe]. */
    @Volatile
    private var pendingImportRollbackWipeAutoClear: Boolean = false

    /** Serialises recording, arming and withdrawing the import wipe marker and its flags. */
    private val pendingImportRollbackWipeLock = Any()

    @Volatile
    private var oneDriveSessionQuarantinedFlag: Boolean = false

    @Volatile
    private var zoteroIdentityRecoveryRequiredFlag: Boolean = false

    @Volatile
    private var zoteroIdentityCommitInProgressFlag: Boolean = false

    /** True while saved OneDrive session evidence could not be reconciled and awaits a fresh PERSISTED commit. */
    internal val oneDriveSessionQuarantined: Boolean
        get() = oneDriveSessionQuarantinedFlag

    /** True while a failed Zotero identity commit or unresolved import left evidence to reconcile. */
    internal val zoteroIdentityRecoveryRequired: Boolean
        get() = zoteroIdentityRecoveryRequiredFlag

    /** True between the durable intent write and the end of a [commitZoteroIdentity] call. */
    private val zoteroIdentityCommitInProgress: Boolean
        get() = zoteroIdentityCommitInProgressFlag

    init {
        // One-time migration: account email/display name are PII and must not stay in plaintext
        // SharedPreferences. Runs before `_settingsFlow` is first read, so the snapshot already
        // sees the encrypted copies.
        migrateLegacyAccountEmail()
        migrateLegacyAccountDisplayName()
        synchronized(secretStateLock) { reconcileStartupCommitsLocked() }
    }

    private data class InitialSecretRead(
        val seed: OneDriveStartupSeed,
        val summary: SecretSnapshotSummary,
        val complete: Boolean
    )

    private val initialSecretRead: InitialSecretRead = synchronized(secretStateLock) {
        val read = readSnapshotBatchLocked()
        reconcileLegacyScopeMigrationLocked(read)
        val revision = secretRevisionCounter.get()
        InitialSecretRead(
            seed = buildOneDriveStartupSeed(revision, read.result, read.complete),
            summary = buildSecretSnapshotSummary(revision, read.result),
            complete = read.complete
        )
    }

    @Volatile
    private var cachedStartupSeed: OneDriveStartupSeed? =
        initialSecretRead.seed.takeIf { it.complete }

    private val cachedSecretSummary =
        AtomicReference<SecretSnapshotSummary?>(null).apply {
            if (initialSecretRead.complete) set(initialSecretRead.summary)
        }

    /** Serialises only the final scalar check and publication; no storage calls while held. */
    private val snapshotPublishLock = Any()
    private var publishedSecretRevision: Long =
        initialSecretRead.summary.credentialRevision

    /** Sequence for all snapshot publishers (non-sensitive writes and runtime downgrade). */
    private val generalSnapshotEpoch = AtomicLong(0L)
    private var publishedGeneralEpoch: Long = generalSnapshotEpoch.get()

    private fun readSnapshotBatchLocked(): SnapshotBatchRead {
        val reader = activeSecretStore as? BatchSecretReader
        if (reader is ResilientSecretStore) {
            return reader.readBatchForSnapshot(STARTUP_SECRET_BATCH)
        }
        if (reader != null) {
            return SnapshotBatchRead(reader.readBatch(STARTUP_SECRET_BATCH), complete = true)
        }
        val values = LinkedHashMap<String, SecretBatchValue>(
            STARTUP_SECRET_BATCH.stringKeys.size + STARTUP_SECRET_BATCH.longKeys.size
        )
        STARTUP_SECRET_BATCH.stringKeys.forEach { key ->
            values[key] = SecretBatchValue.Text(activeSecretStore.getString(key))
        }
        STARTUP_SECRET_BATCH.longKeys.forEach { key ->
            values[key] = SecretBatchValue.Number(
                activeSecretStore.getLong(key, STARTUP_SECRET_BATCH.longDefaults[key] ?: 0L)
            )
        }
        return SnapshotBatchRead(SecretBatchResult(values), complete = true)
    }

    constructor(context: Context, strings: AppStrings) : this(
        initStores(context.applicationContext, strings)
    )

    /**
     * For device tests. [newContainerDestruction] stands in for destroying the active new
     * container (and its master key alias), so that a test can produce what none can produce on a
     * real Keystore: a master key that survives its deletion. The legacy container destruction
     * always runs the production path. Production only uses the constructor above.
     */
    internal constructor(
        context: Context,
        strings: AppStrings,
        newContainerDestruction: (Context) -> ContainerDestruction
    ) : this(initStores(context.applicationContext, strings, newContainerDestruction))

    private constructor(initResult: StoreInitResult) : this(
        secretStore = initResult.secretStore,
        generalStore = initResult.generalStore,
        secureStorageError = initResult.error,
        initFailure = initResult.initFailure
    )

    val secureStorageError: String?
        get() = listOfNotNull(
            activeSecretStore.runtimeFailureError,
            initialSecureStorageError,
            initFailureText()
        ).takeIf { it.isNotEmpty() }
            ?.joinToString(activeSecretStore.strings[R.string.settings_secret_error_separator])

    /** The reason this launch could not open the encrypted store, worded as the situation is now. */
    private fun initFailureText(): String? {
        val failure = initFailure ?: return null
        val strings = activeSecretStore.strings
        val containerNote = when {
            !activeSecretStore.savedSecretsMaySurviveWipe -> strings[R.string.settings_secret_container_deleted_note]
            // A retry is promised only while the record of it is on the disk.
            activeSecretStore.wipeRetryIsRecorded -> strings[R.string.settings_secret_container_delete_failed_note]
            else -> strings[R.string.settings_secret_container_delete_failed_unrecorded_note]
        }
        return when {
            failure.pendingWipe == PendingWipe.CONTAINER_STILL_READABLE ->
                strings.format(R.string.settings_secret_pending_wipe_failed, containerNote)
            failure.pendingWipe == PendingWipe.RECORD_STUCK ->
                strings[R.string.settings_secret_pending_wipe_record_stuck]
            failure.migrationPending -> strings.format(
                R.string.settings_secret_migration_unavailable_init,
                failure.errorType ?: "Exception",
                containerNote
            )
            else -> strings.format(R.string.settings_secret_unavailable_init, failure.errorType, containerNote)
        }
    }

    val isSecureStorageAvailable: Boolean
        get() = activeSecretStore.isHardwareBackedPersistent

    val isHardwareBackedKeystore: Boolean
        get() = activeSecretStore.isInsideSecureHardware

    val isStrongBoxBackedKeystore: Boolean
        get() = activeSecretStore.isStrongBoxBacked

    internal val hasParkedSecretWrites: Boolean
        get() = (activeSecretStore as? ResilientSecretStore)?.hasParkedWrites ?: false

    private val hasDegradedSecretFallback: Boolean
        get() = (activeSecretStore as? ResilientSecretStore)?.hasDegradedFallback ?: false

    /**
     * True while a credential that makes up the OneDrive session (tokens or account identity) is
     * parked. Bookkeeping removals such as the sign-in attempt timestamp or PKCE state are not
     * included: losing them with the process cannot bring the old session back.
     */
    internal val hasParkedOneDriveSessionWrites: Boolean
        get() = (activeSecretStore as? ResilientSecretStore)
            ?.hasParkedWritesAmong(ONEDRIVE_SESSION_GUARD_KEYS) ?: false

    /**
     * Write-time predicate: lock-free and safe on the main thread, built from volatile fields only.
     * False for an init-failed launch, a non-persistent store, a runtime downgrade, a parked write,
     * a recorded transient error, or a pending import wipe marker this process has not withdrawn.
     */
    internal val canPersistCredentials: Boolean
        get() = initFailure == null &&
            !pendingImportRollbackWipe &&
            activeSecretStore.isHardwareBackedPersistent &&
            ((activeSecretStore as? ResilientSecretStore)?.canPersistWritesNow() ?: true)

    /** Post-write predicate: ignores a transient read error so it cannot hide persisted writes. */
    internal val allCredentialWritesPersisted: Boolean
        get() = initFailure == null &&
            activeSecretStore.isHardwareBackedPersistent &&
            ((activeSecretStore as? ResilientSecretStore)?.allWritesPersisted() ?: true)

    /** Per-key state, for the rollback decision: persisted, parked, memory-only or not persistent. */
    internal fun credentialWriteState(key: String): CredentialWriteState {
        if (initFailure != null) return CredentialWriteState.NOT_PERSISTENT
        val store = activeSecretStore
        if (!store.isHardwareBackedPersistent) return CredentialWriteState.MEMORY_ONLY
        return (store as? ResilientSecretStore)?.credentialWriteState(key) ?: CredentialWriteState.PERSISTED
    }

    /** Drops a parked write of this import without touching the delegate or the old disk value. */
    internal fun discardParkedCredentialWrite(key: String): Boolean =
        (activeSecretStore as? ResilientSecretStore)?.discardParkedWrite(key) ?: false

    /** Phase-1a rollback decision: DISCARDED, NOT_PARKED (e.g. a concurrent replay drained it) or STILL_PARKED. */
    internal fun discardParkedCredentialWriteForRollback(key: String): ParkedDiscardResult =
        (activeSecretStore as? ResilientSecretStore)?.discardParkedWriteResult(key)
            ?: ParkedDiscardResult.NOT_PARKED

    /**
     * Records, in ordinary preferences, that an import left parked credential work whose outcome
     * cannot be trusted to survive a process death: the existing PendingContainerWipe protocol
     * destroys the new secret container on the next launch before anything is opened. Stores no
     * credential key or value.
     *
     * While the marker is in effect [canPersistCredentials] stays false until it is withdrawn by a
     * successful replay of every parked write (only when [armAutoClear] was requested for restored
     * old values), by a complete successful clear-all only when the active store covers the active
     * new container (a legacy pending-wipe fallback does not; a degraded or fallback store stays
     * blocked for this run), or by the next launch. Sets the in-process
     * flag even when the durable write failed, so an unrecorded marker cannot let another import
     * report success.
     */
    internal fun recordPendingImportRollbackWipe(): Boolean =
        recordPendingImportRollbackWipe(armAutoClear = false)

    private enum class SafeWithdrawal {
        WITHDRAWN,
        KEPT,
        REWRITTEN,
        REWRITE_FAILED
    }

    internal fun recordPendingImportRollbackWipe(armAutoClear: Boolean): Boolean {
        val recorded = runCatching {
            generalStore.putBooleanDurable(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
        }.getOrDefault(false)
        var rewriteFailed = false
        synchronized(pendingImportRollbackWipeLock) {
            pendingImportRollbackWipe = true
            if (recorded && armAutoClear) pendingImportRollbackWipeAutoClear = true
            // A concurrent replay may have drained every parked write before the flag became
            // visible to it; in that case its callback saw the flag false and skipped the marker.
            // A downgrade clears pending too, but that is not a safe replay drain: keep the marker.
            if (recorded && armAutoClear && !hasParkedSecretWrites && !hasDegradedSecretFallback) {
                // The condition above just proved the store healthy; a downgrade that starts
                // after it is caught by the post-write re-check inside the safe withdrawal.
                rewriteFailed =
                    withdrawPendingImportRollbackWipeSafelyLocked(degradedBefore = false) ==
                    SafeWithdrawal.REWRITE_FAILED
            }
        }
        if (rewriteFailed) recordWipeMarkerRewriteFailed()
        return recorded
    }

    /**
     * Called by [ResilientSecretStore] after every parked write or removal replayed successfully.
     * Only a marker this process recorded with [recordPendingImportRollbackWipe] auto-clear is
     * withdrawn; a marker from a sign-out destruction or a startup wipe is never cleared here.
     */
    private fun onResilientPendingDrained() {
        synchronized(pendingImportRollbackWipeLock) {
            if (!pendingImportRollbackWipe || !pendingImportRollbackWipeAutoClear) return
            withdrawPendingImportRollbackWipeLocked()
        }
    }

    private fun withdrawPendingImportRollbackWipeLocked(): Boolean {
        val cleared = runCatching {
            generalStore.putBooleanDurable(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false)
        }.getOrDefault(false)
        if (cleared) {
            pendingImportRollbackWipe = false
            pendingImportRollbackWipeAutoClear = false
        }
        return cleared
    }

    /**
     * Withdraws the marker after a safe drain or a complete clear-all, then re-checks whether a
     * concurrent downgrade took over while the false write was in flight. A downgrade records its
     * own wipe record and may have left it behind when destruction failed; our false must not
     * erase that record, so the marker is written back and the in-process block stays fail-closed.
     * Returns [SafeWithdrawal.REWRITE_FAILED] when the write-back could not be written; the caller
     * records the fixed sanitized diagnostic outside this leaf lock. The re-check only runs when
     * the store was healthy at sampling time: a store already degraded then keeps the false write
     * without a write-back (the clear-all already proved the container and memory gone; the
     * fallback keeps this process blocked and the next launch does not retry the destroy).
     */
    private fun withdrawPendingImportRollbackWipeSafelyLocked(degradedBefore: Boolean): SafeWithdrawal {
        val cleared = withdrawPendingImportRollbackWipeLocked()
        if (cleared && !degradedBefore && hasDegradedSecretFallback) {
            val restored = runCatching {
                generalStore.putBooleanDurable(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, true)
            }.getOrDefault(false)
            pendingImportRollbackWipe = true
            pendingImportRollbackWipeAutoClear = false
            return if (restored) SafeWithdrawal.REWRITTEN else SafeWithdrawal.REWRITE_FAILED
        }
        return if (cleared) SafeWithdrawal.WITHDRAWN else SafeWithdrawal.KEPT
    }

    /**
     * Records the fixed sanitized diagnostic for a failed downgrade write-back. Must be called
     * outside [pendingImportRollbackWipeLock]: the production provider for [SafeCrashRecorder]
     * reads diagnostics through the resilient store monitor.
     */
    private fun recordWipeMarkerRewriteFailed() {
        runCatching {
            SafeCrashRecorder.recordNonFatal(
                "config_backup_wipe_marker_rewrite_failed",
                IllegalStateException(
                    "config backup import: pending container wipe marker could not be restored after downgrade"
                )
            )
        }
    }

    /**
     * A complete clear-all wiped every credential and cleared or destroyed the container: a
     * pending import marker has no basis left. Withdraw it durably (or, if the record cannot be
     * cleared, keep the fail-closed in-process block so another import cannot write into a
     * container the next launch destroys).
     */
    private fun withdrawPendingImportRollbackWipeAfterSuccessfulWipe() {
        var rewriteFailed = false
        synchronized(pendingImportRollbackWipeLock) {
            val markerPresent = pendingImportRollbackWipe || runCatching {
                generalStore.getBoolean(PendingContainerWipe.NEW_CONTAINER_WIPE_KEY, false)
            }.getOrDefault(false)
            if (markerPresent) {
                // A store that had already degraded by the time this clear-all finished may still
                // withdraw: the caller only gets here when the wipe proved the container and memory
                // gone. If a concurrent downgrade wrote its own true after the wipe but before this
                // sample, degradedBefore is true: a successful false write overwrites it with no
                // write-back and no rewrite diagnostic (accepted narrow residual: the container is
                // already cleared, fallbackActive keeps this process blocked, and the next launch
                // does not retry the destroy). A store that is healthy at this sample and degrades
                // while the false write is in flight is caught by the re-check, which writes true
                // back or reports REWRITE_FAILED when that write-back fails.
                val outcome = withdrawPendingImportRollbackWipeSafelyLocked(hasDegradedSecretFallback)
                if (outcome != SafeWithdrawal.WITHDRAWN) {
                    pendingImportRollbackWipe = true
                    pendingImportRollbackWipeAutoClear = false
                    rewriteFailed = outcome == SafeWithdrawal.REWRITE_FAILED
                }
            }
        }
        if (rewriteFailed) recordWipeMarkerRewriteFailed()
    }

    /**
     * Strict snapshot of what an import needs to roll back. On the resilient store the secret keys
     * are read in one batch under its lock; [ImportCredentialSnapshot.complete] is false when that
     * read was transient or the store cannot persist. Non-sensitive preferences are read one by one.
     */
    internal fun readImportCredentialSnapshot(): ImportCredentialSnapshot {
        val store = activeSecretStore
        val resilient = store as? ResilientSecretStore
        val read = resilient?.readBatchForSnapshot(IMPORT_CREDENTIAL_SNAPSHOT_BATCH)
        val baseComplete: Boolean
        val stringValue: (String) -> String?
        val longValue: (String) -> Long
        if (read != null) {
            val values = read.result.values
            baseComplete = read.complete && canPersistCredentials
            stringValue = { key -> (values[key] as? SecretBatchValue.Text)?.value }
            longValue = { key -> (values[key] as? SecretBatchValue.Number)?.value ?: 0L }
        } else {
            baseComplete = true
            stringValue = { key -> runCatching { store.getString(key) }.getOrNull() }
            longValue = { key -> runCatching { store.getLong(key, 0L) }.getOrDefault(0L) }
        }
        val quarantined = oneDriveSessionQuarantined
        val degraded = hasDegradedSecretFallback
        val issued = readGeneralControl(KEY_ONEDRIVE_ISSUED_CLIENT_ID)
        val marker = readGeneralControl(KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
        val odApply = readGeneralControl(KEY_ONEDRIVE_SESSION_APPLY_PENDING)
        val pending = readZoteroPendingSnapshot()
        val zApply = readGeneralControl(KEY_ZOTERO_IDENTITY_APPLY_PENDING)
        val activeId = readGeneralControl(KEY_ZOTERO_IDENTITY_COMMIT_ID)
        val zApiKey = stringValue(SECRET_ZOTERO_API_KEY)
        val zCommitId = stringValue(SECRET_ZOTERO_IDENTITY_COMMIT_ID)
        val zoteroMetaOk = activeId.ok && (
            (activeId.value == null && zCommitId == null) ||
                (activeId.value != null && activeId.value == zCommitId && !zApiKey.isNullOrBlank())
            )
        val complete = baseComplete &&
            secretReadHealth() == SecretReadHealth.HEALTHY &&
            initFailure == null &&
            !pendingImportRollbackWipe &&
            !degraded &&
            !hasParkedSecretWrites &&
            !quarantined &&
            !zoteroIdentityRecoveryRequired &&
            !zoteroIdentityCommitInProgress &&
            issued.ok &&
            marker.ok && marker.value == null &&
            odApply.ok && odApply.value == null &&
            zApply.ok && zApply.value == null &&
            pending.ok && !pending.present &&
            zoteroMetaOk
        val scopeRaw = stringValue(SECRET_ONEDRIVE_SCOPE_STATUS)
        val commitIdRaw = stringValue(SECRET_ONEDRIVE_SESSION_COMMIT_ID)
        val legacyScope = runCatching { generalStore.getString(KEY_ONEDRIVE_SCOPE_STATUS) }.getOrNull()
        val scope = when {
            quarantined || degraded -> OneDriveScopeStatus.UNVERIFIED
            scopeRaw != null -> OneDriveScopeStatus.fromPersisted(scopeRaw)
            else -> OneDriveScopeStatus.fromPersisted(legacyScope)
        }
        return ImportCredentialSnapshot(
            complete = complete,
            zoteroApiKey = zApiKey,
            zoteroUserId = zoteroUserId,
            zoteroUsername = zoteroUsername,
            zoteroReadOnlyVerified = zoteroReadOnlyVerified,
            oneDriveAccessToken = stringValue(SECRET_ONEDRIVE_ACCESS_TOKEN),
            oneDriveRefreshToken = stringValue(SECRET_ONEDRIVE_REFRESH_TOKEN),
            oneDriveTokenExpiresAt = longValue(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT),
            oneDriveAccountEmail = stringValue(SECRET_ONEDRIVE_ACCOUNT_EMAIL),
            oneDriveAccountDisplayName = stringValue(SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME),
            oneDriveClientId = oneDriveClientId,
            oneDriveBasePath = oneDriveBasePath,
            oneDriveScopeStatus = scope,
            cacheLimitBytes = cacheLimitBytes,
            showAutoTags = showAutoTags,
            pdfNightInvert = pdfNightInvert,
            pdfPaperTint = pdfPaperTint,
            pdfKeepScreenOn = pdfKeepScreenOn,
            pdfSmartFitEnabled = pdfSmartFitEnabled,
            oneDriveIssuedClientId = if (quarantined) null else OneDriveClientIdBinding.normalize(issued.value),
            oneDriveSessionCommitId = if (quarantined) null else commitIdRaw,
            oneDriveSessionScopePresent = scopeRaw != null,
            oneDriveLegacyScopePresent = legacyScope != null,
            oneDriveSessionCommitPending = if (marker.ok) marker.value else null,
            zoteroIdentityApplyPending = if (zApply.ok) zApply.value else null,
            oneDriveSessionApplyPending = if (odApply.ok) odApply.value else null
        )
    }

    private val _settingsFlow = MutableStateFlow(readSnapshot(initialSecretRead.summary))
    val settingsFlow: StateFlow<AppSettingsSnapshot> = _settingsFlow.asStateFlow()

    init {
        // A runtime downgrade usually happens inside a getter, which does not emit by itself:
        // without this Settings would keep showing the encrypted store as in use. Registered only
        // after [_settingsFlow] exists: a downgrade while the first snapshot is being read is
        // already reflected in that snapshot, which is built after the reads.
        (activeSecretStore as? ResilientSecretStore)?.let { store ->
            store.onDowngradedToMemory = ::onSecretStoreDowngraded
            store.onPendingDrained = ::onResilientPendingDrained
        }
    }

    // -------------------------------------------------------------------------
    // Sensitive Credentials (Android Keystore Container / Memory-Only Fallback)
    // -------------------------------------------------------------------------

    var zoteroApiKey: String?
        get() = if (zoteroIdentityCommitInProgress || zoteroIdentityRecoveryRequired) {
            null
        } else {
            activeSecretStore.getString(SECRET_ZOTERO_API_KEY)
        }
        set(value) {
            mutateSecrets {
                activeSecretStore.putString(SECRET_ZOTERO_API_KEY, value?.trim()?.ifEmpty { null })
            }
            emitSnapshot()
        }

    var oneDriveAccessToken: String?
        get() = if (oneDriveSessionQuarantined) null else activeSecretStore.getString(SECRET_ONEDRIVE_ACCESS_TOKEN)
        set(value) {
            mutateSecrets { activeSecretStore.putString(SECRET_ONEDRIVE_ACCESS_TOKEN, value?.ifBlank { null }) }
            emitSnapshot()
        }

    var oneDriveRefreshToken: String?
        get() = if (oneDriveSessionQuarantined) null else activeSecretStore.getString(SECRET_ONEDRIVE_REFRESH_TOKEN)
        set(value) {
            mutateSecrets { activeSecretStore.putString(SECRET_ONEDRIVE_REFRESH_TOKEN, value?.ifBlank { null }) }
            emitSnapshot()
        }

    var oneDriveTokenExpiresAt: Long
        get() = if (oneDriveSessionQuarantined) 0L else activeSecretStore.getLong(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, 0L)
        set(value) {
            mutateSecrets { activeSecretStore.putLong(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, value) }
            emitSnapshot()
        }

    /**
     * Wall-clock timestamp of the last user-initiated OneDrive authorize launch.
     *
     * The exported redirect activity consults it before surfacing a NO_SESSION/EXPIRED message, so
     * another app cannot pull MainActivity to the foreground with a forged custom-scheme intent
     * outside a real sign-in attempt. It carries no secret and is cleared on completion/cancel.
     */
    var oneDriveSignInAttemptAt: Long
        get() = activeSecretStore.getLong(SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT, 0L)
        set(value) {
            mutateSecrets {
                if (value <= 0L) {
                    activeSecretStore.removeKeys(SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT)
                } else {
                    activeSecretStore.putLong(SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT, value)
                }
            }
        }

    var oneDrivePkceCodeVerifier: String?
        get() = activeSecretStore.getString(SECRET_ONEDRIVE_PKCE_VERIFIER)
        set(value) {
            mutateSecrets {
                activeSecretStore.putString(SECRET_ONEDRIVE_PKCE_VERIFIER, value?.ifBlank { null })
            }
        }

    var oneDriveOAuthState: String?
        get() = activeSecretStore.getString(SECRET_ONEDRIVE_OAUTH_STATE)
        set(value) {
            mutateSecrets {
                activeSecretStore.putString(SECRET_ONEDRIVE_OAUTH_STATE, value?.ifBlank { null })
            }
        }

    var oneDriveOAuthStateCreatedAt: Long
        get() = activeSecretStore.getLong(SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT, 0L)
        set(value) {
            mutateSecrets {
                if (value <= 0L) {
                    activeSecretStore.removeKeys(SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT)
                } else {
                    activeSecretStore.putLong(SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT, value)
                }
            }
        }

    /**
     * Every stored credential that the generic crash sanitizer cannot recognise by shape. Handed
     * to [io.github.lionelsy.zoteroreader.util.SafeCrashRecorder] so recorded and displayed
     * diagnostics strip the exact values, including access tokens and pending OAuth material.
     *
     * Takes no [secretStateLock]: the crash sanitizer asks on whichever thread records a failure,
     * and that thread may already hold the secret store's lock while a mutation holds
     * [secretStateLock] and waits for the store.
     */
    internal fun diagnosticsSecretValues(): List<String> {
        val batch = when (val store = activeSecretStore) {
            is ResilientSecretStore -> store.readBatchQuietly(DIAGNOSTICS_SECRET_BATCH)
            // Only the in-memory store gets here; it needs no lock.
            else -> readSecretBatchLocked(DIAGNOSTICS_SECRET_BATCH)
        }
        return listOf(
            SECRET_ZOTERO_API_KEY,
            SECRET_ONEDRIVE_ACCESS_TOKEN,
            SECRET_ONEDRIVE_REFRESH_TOKEN,
            SECRET_ONEDRIVE_PKCE_VERIFIER,
            SECRET_ONEDRIVE_OAUTH_STATE,
            SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
            SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT
        ).mapNotNull { key -> batch.text(key)?.takeIf { it.isNotBlank() } }
    }

    // -------------------------------------------------------------------------
    // Non-Sensitive User Preferences (Standard SharedPreferences)
    // -------------------------------------------------------------------------

    var zoteroUserId: String?
        get() = generalStore.getString(KEY_ZOTERO_USER_ID)
        set(value) {
            generalStore.putString(KEY_ZOTERO_USER_ID, value?.trim()?.ifEmpty { null })
            emitSnapshot()
        }

    var zoteroUsername: String?
        get() = generalStore.getString(KEY_ZOTERO_USERNAME)
        set(value) {
            generalStore.putString(KEY_ZOTERO_USERNAME, value?.trim()?.ifEmpty { null })
            emitSnapshot()
        }

    var zoteroReadOnlyVerified: Boolean
        get() = generalStore.getBoolean(KEY_ZOTERO_READ_ONLY_VERIFIED, false)
        set(value) {
            generalStore.putBoolean(KEY_ZOTERO_READ_ONLY_VERIFIED, value)
            emitSnapshot()
        }

    var oneDriveClientId: String?
        get() = generalStore.getString(KEY_ONEDRIVE_CLIENT_ID)
        set(value) {
            generalStore.putString(KEY_ONEDRIVE_CLIENT_ID, value?.trim()?.ifEmpty { null })
            emitSnapshot()
        }

    internal var oneDriveIssuedClientId: String?
        get() = OneDriveClientIdBinding.normalize(generalStore.getString(KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        set(value) {
            generalStore.putString(KEY_ONEDRIVE_ISSUED_CLIENT_ID, OneDriveClientIdBinding.normalize(value))
        }

    /**
     * Durably records (or removes) the issued Client ID. Answers false when the durable write
     * could not be confirmed; callers must then fail closed (no config/PKCE advance).
     */
    internal fun persistOneDriveIssuedClientIdDurably(value: String?): Boolean =
        synchronized(secretStateLock) {
            val normalized = OneDriveClientIdBinding.normalize(value)
            runCatching {
                generalStore.writeDurably(
                    GeneralPrefsWrite(strings = mapOf(KEY_ONEDRIVE_ISSUED_CLIENT_ID to normalized))
                )
            }.getOrDefault(false)
        }

    internal val oneDriveSessionIssuerClientId: String?
        get() = if (oneDriveSessionQuarantined) null else oneDriveIssuedClientId

    internal val oneDriveSessionCommitId: String?
        get() {
            if (oneDriveSessionQuarantined) return null
            return runCatching { activeSecretStore.getString(SECRET_ONEDRIVE_SESSION_COMMIT_ID) }.getOrNull()
        }

    var oneDriveBasePath: String
        get() = generalStore.getString(KEY_ONEDRIVE_BASE_PATH)
            ?.trim()
            ?.trim('/')
            ?.ifEmpty { DEFAULT_ONEDRIVE_BASE_PATH }
            ?: DEFAULT_ONEDRIVE_BASE_PATH
        set(value) {
            val normalized = value.trim().trim('/').ifEmpty { DEFAULT_ONEDRIVE_BASE_PATH }
            generalStore.putString(KEY_ONEDRIVE_BASE_PATH, normalized)
            emitSnapshot()
        }

    /**
     * Optional local mirrored Zotero storage path (e.g. synced externally by FolderSync/Syncthing).
     * Defaults to empty string (disabled).
     */
    var localStorageMirrorPath: String
        get() = generalStore.getString(KEY_LOCAL_STORAGE_MIRROR_PATH)?.trim().orEmpty()
        set(value) {
            generalStore.putString(KEY_LOCAL_STORAGE_MIRROR_PATH, value.trim())
            emitSnapshot()
        }

    /**
     * Microsoft account email (PII): stored in the encrypted secret store, never in plaintext
     * prefs. The legacy plaintext key is migrated and deleted on first construction.
     */
    var oneDriveAccountEmail: String?
        get() = if (oneDriveSessionQuarantined) null else activeSecretStore.getString(SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        set(value) {
            mutateSecrets {
                activeSecretStore.putString(SECRET_ONEDRIVE_ACCOUNT_EMAIL, value?.trim()?.ifEmpty { null })
            }
            // Scrub any value written by an older build even if the setter is never called again.
            generalStore.removeKeys(KEY_ONEDRIVE_ACCOUNT_EMAIL)
            emitSnapshot()
        }

    /**
     * Microsoft account display name (PII): encrypted at rest like the email. The legacy plaintext
     * key is migrated and deleted on first construction.
     */
    var oneDriveAccountDisplayName: String?
        get() = if (oneDriveSessionQuarantined) null else activeSecretStore.getString(SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME)
        set(value) {
            mutateSecrets {
                activeSecretStore.putString(
                    SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                    value?.trim()?.ifEmpty { null }
                )
            }
            generalStore.removeKeys(KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME)
            emitSnapshot()
        }

    var oneDriveScopeStatus: OneDriveScopeStatus
        get() {
            if (oneDriveSessionQuarantined) return OneDriveScopeStatus.UNVERIFIED
            val secret = runCatching { activeSecretStore.getString(SECRET_ONEDRIVE_SCOPE_STATUS) }.getOrNull()
            if (secret != null) return OneDriveScopeStatus.fromPersisted(secret)
            if (hasDegradedSecretFallback) return OneDriveScopeStatus.UNVERIFIED
            return OneDriveScopeStatus.fromPersisted(runCatching { generalStore.getString(KEY_ONEDRIVE_SCOPE_STATUS) }.getOrNull())
        }
        set(value) {
            mutateSecrets { activeSecretStore.putString(SECRET_ONEDRIVE_SCOPE_STATUS, value.persistedValue) }
            if (secretWriteIsDurable(SECRET_ONEDRIVE_SCOPE_STATUS) &&
                runCatching { generalStore.getString(KEY_ONEDRIVE_SCOPE_STATUS) }.getOrNull() != null
            ) {
                runCatching { generalStore.removeKeys(KEY_ONEDRIVE_SCOPE_STATUS) }
            }
            emitSnapshot()
        }

    var cacheLimitBytes: Long
        get() = generalStore.getLong(KEY_CACHE_LIMIT_BYTES, DEFAULT_CACHE_LIMIT_BYTES)
            .coerceAtLeast(MIN_CACHE_LIMIT_BYTES)
        set(value) {
            generalStore.putLong(KEY_CACHE_LIMIT_BYTES, value.coerceAtLeast(MIN_CACHE_LIMIT_BYTES))
            emitSnapshot()
        }

    var showAutoTags: Boolean
        get() = generalStore.getBoolean(KEY_SHOW_AUTO_TAGS, DEFAULT_SHOW_AUTO_TAGS)
        set(value) {
            generalStore.putBoolean(KEY_SHOW_AUTO_TAGS, value)
            emitSnapshot()
        }

    /**
     * The order the item list is shown in, stored by enum name so the read does not depend on the
     * enum's ordinal. A missing or unrecognized name reads as [ItemSortOrder.DATE_ADDED_DESC],
     * the order the list has always started in.
     */
    var itemSortOrder: ItemSortOrder
        get() {
            val persisted = generalStore.getString(KEY_ITEM_SORT_ORDER)
            return ItemSortOrder.entries.firstOrNull { it.name == persisted }
                ?: ItemSortOrder.DATE_ADDED_DESC
        }
        set(value) {
            generalStore.putString(KEY_ITEM_SORT_ORDER, value.name)
        }

    /**
     * The three-way theme mode, stored by enum name so the read does not depend on the enum's
     * ordinal. A missing or unrecognized name reads as [ThemeMode.SYSTEM]. This is a local UI
     * preference, so it lives in the ordinary preferences and survives [clearAllSecrets].
     */
    var themeMode: ThemeMode
        get() = ThemeMode.fromPersisted(generalStore.getString(KEY_THEME_MODE))
        set(value) {
            generalStore.putString(KEY_THEME_MODE, value.name)
            emitSnapshot()
        }

    /**
     * True once the one-time full FTS rebuild that fills `item_fts.creatorsText` has run after the
     * v4 schema upgrade. Written durably after a successful rebuild (or when there is no library
     * to rebuild, which is the fresh-install case: the first sync indexes creatorsText itself), so
     * later launches do not repeat it. Clear-all removes it with the library it described.
     */
    var ftsCreatorsRebuiltForV4: Boolean
        get() = generalStore.getBoolean(KEY_FTS_CREATORS_REBUILT_V4, false)
        set(value) {
            generalStore.putBooleanDurable(KEY_FTS_CREATORS_REBUILT_V4, value)
        }

    /**
     * Collection-tree keys the user explicitly collapsed. Persisted (general, non-sensitive
     * prefs) so the sidebar expansion state survives process death; effective expansion is
     * `defaults - collapsed + pinned` (see `CollectionExpansion`).
     */
    var collapsedCollectionKeys: Set<String>
        get() = decodeKeySet(generalStore.getString(KEY_COLLAPSED_COLLECTION_KEYS))
        set(value) {
            generalStore.putString(KEY_COLLAPSED_COLLECTION_KEYS, encodeKeySet(value))
        }

    /** Collection keys explicitly pinned open by the user (survives process death). */
    var pinnedCollectionKeys: Set<String>
        get() = decodeKeySet(generalStore.getString(KEY_PINNED_COLLECTION_KEYS))
        set(value) {
            generalStore.putString(KEY_PINNED_COLLECTION_KEYS, encodeKeySet(value))
        }

    /**
     * Consecutive parse-failure count per Zotero item key. After three consecutive runs the key
     * is quarantined and the watermark may move past it, so one permanently malformed record can
     * no longer pin the entire library to a full re-fetch on every incremental sync. Cleared when
     * the record parses again or the Zotero account changes.
     */
    var parseFailureCounts: Map<String, Int>
        get() = decodeFailureCounts(generalStore.getString(KEY_PARSE_FAILURE_COUNTS))
        set(value) {
            generalStore.putString(KEY_PARSE_FAILURE_COUNTS, encodeFailureCounts(value))
        }

    /** Highest applied version kept while a parse failure still pins the watermark. */
    var parseFailureAppliedThroughVersion: Long
        get() = generalStore.getLong(KEY_PARSE_FAILURE_APPLIED_THROUGH_VERSION, 0L)
        set(value) {
            generalStore.putLong(KEY_PARSE_FAILURE_APPLIED_THROUGH_VERSION, value.coerceAtLeast(0L))
        }

    /**
     * True while the error in `sync_state.lastError` was left by an explicit "re-fetch everything"
     * that did not complete, so "Retry" can replay it as a full pull after the process that started
     * it is gone. A full pull never resumes: its batches sit below the watermark and are no
     * checkpoint, so a retry starts over from version 0, which is also what its failure message
     * says.
     *
     * The sync repository writes it only together with that error and clears it whenever the error
     * goes: the pull completing on a retry, the user dropping it, or the library being cleared. A
     * routine sync that runs meanwhile is still incremental and leaves both in place, so its
     * completing is not the pull's. A failed *first* sync is not recorded; it is requested
     * incrementally and a retry of it is still a full pull on the server.
     */
    var lastSyncFailureWasFullRefetch: Boolean
        get() = generalStore.getBoolean(KEY_LAST_SYNC_FAILURE_WAS_FULL_REFETCH, false)
        set(value) {
            // Written through the durable path: the record is read after the process that wrote
            // it is gone, which is exactly what a queued write is not guaranteed to survive.
            generalStore.putBooleanDurable(KEY_LAST_SYNC_FAILURE_WAS_FULL_REFETCH, value)
        }

    var cacheGeneration: Long
        get() = generalStore.getLong(KEY_CACHE_GENERATION, 0L).coerceAtLeast(0L)
        set(value) { generalStore.putLongDurable(KEY_CACHE_GENERATION, value.coerceAtLeast(0L)) }

    /** The last light paper the user chose, or null when none was remembered. */
    private fun rememberedLastLightPaperTint(): PdfPaperTint? {
        val stored = generalStore.getString(KEY_PDF_LAST_LIGHT_PAPER_TINT)
        return PdfPaperTint.entries.firstOrNull { it.name == stored && !it.isNight }
    }

    /**
     * The last light paper the user chose, remembered so turning the legacy night-invert switch
     * back off restores it instead of jumping to a theme default. A missing or night value falls
     * back to the light-theme default (warm paper).
     */
    private val lastLightPaperTint: PdfPaperTint
        get() = rememberedLastLightPaperTint()
            ?: PdfReadingComfort.defaultPaperTint(appDarkTheme = false)

    /**
     * Applies the legacy `pdfNightInvert` field of a config backup that carries no chosen tint.
     * Night on migrates to [PdfPaperTint.NIGHT]. Night off restores the remembered light paper,
     * or clears the stored tint when none was remembered, so the restoring device keeps resolving
     * the paper from its theme default (warm paper in a light app, night in a dark one) instead
     * of pinning warm paper onto it.
     */
    internal fun restoreLegacyNightInvert(legacyNightInvert: Boolean) {
        if (legacyNightInvert) {
            generalStore.putBoolean(KEY_PDF_NIGHT_INVERT, true)
            generalStore.putString(KEY_PDF_PAPER_TINT, PdfPaperTint.NIGHT.name)
        } else {
            val rememberedLight = rememberedLastLightPaperTint()
            generalStore.putBoolean(KEY_PDF_NIGHT_INVERT, false)
            if (rememberedLight != null) {
                generalStore.putString(KEY_PDF_PAPER_TINT, rememberedLight.name)
            } else {
                generalStore.removeKeys(KEY_PDF_PAPER_TINT)
            }
        }
        emitSnapshot()
    }

    /**
     * Paper tint of the built-in reader, stored by enum name in general preferences. A missing or
     * unrecognized name reads as null, leaving the reader to derive the tint from
     * [pdfNightInvert] and the app theme. Choosing a tint keeps the legacy night-invert
     * preference in sync and remembers the last light paper; both survive [clearAllSecrets].
     */
    var pdfPaperTint: PdfPaperTint?
        get() = generalStore.getString(KEY_PDF_PAPER_TINT)?.let { name ->
            PdfPaperTint.entries.firstOrNull { it.name == name }
        }
        set(value) {
            if (value == null) {
                generalStore.removeKeys(KEY_PDF_PAPER_TINT)
            } else {
                generalStore.putString(KEY_PDF_PAPER_TINT, value.name)
                generalStore.putBoolean(KEY_PDF_NIGHT_INVERT, PdfReadingComfort.legacyNightInvertValue(value))
                if (!value.isNight) {
                    generalStore.putString(KEY_PDF_LAST_LIGHT_PAPER_TINT, value.name)
                }
            }
            emitSnapshot()
        }

    /**
     * Legacy night-invert switch. Setting it keeps [pdfPaperTint] coherent: on selects the night
     * paper, off restores the last light paper (or warm paper when none was remembered).
     */
    var pdfNightInvert: Boolean
        get() = generalStore.getBoolean(KEY_PDF_NIGHT_INVERT, DEFAULT_PDF_NIGHT_INVERT)
        set(value) {
            val tint = if (value) PdfPaperTint.NIGHT else lastLightPaperTint
            generalStore.putBoolean(KEY_PDF_NIGHT_INVERT, value)
            generalStore.putString(KEY_PDF_PAPER_TINT, tint.name)
            emitSnapshot()
        }

    /** Keep the screen awake while the built-in reader shows a PDF; a UI preference that survives clear-all. */
    var pdfKeepScreenOn: Boolean
        get() = generalStore.getBoolean(KEY_PDF_KEEP_SCREEN_ON, PdfReadingComfort.DEFAULT_KEEP_SCREEN_ON)
        set(value) {
            generalStore.putBoolean(KEY_PDF_KEEP_SCREEN_ON, value)
            emitSnapshot()
        }

    /** Double-tap smart fit in the built-in reader; a UI preference that survives clear-all. */
    var pdfSmartFitEnabled: Boolean
        get() = generalStore.getBoolean(KEY_PDF_SMART_FIT_ENABLED, PdfReadingComfort.DEFAULT_SMART_FIT_ENABLED)
        set(value) {
            generalStore.putBoolean(KEY_PDF_SMART_FIT_ENABLED, value)
            emitSnapshot()
        }

    /**
     * Last reading session remembered for the list-top "continue reading" card, stored as JSON in
     * the ordinary preferences. Contains the item title, so it is library data: it is never part
     * of [AppSettingsSnapshot] and goes with [clearAllSecrets] and library/account resets.
     * Reading and writing never emit a settings snapshot, so a page flip does not re-read the
     * whole settings snapshot.
     */
    fun readContinueReadingSession(): ContinueReadingSession? =
        ContinueReadingSessionCodec.decodeSession(generalStore.getString(KEY_CONTINUE_READING_SESSION))

    fun writeContinueReadingSession(session: ContinueReadingSession?) {
        if (session == null) {
            generalStore.removeKeys(KEY_CONTINUE_READING_SESSION)
        } else {
            generalStore.putString(
                KEY_CONTINUE_READING_SESSION,
                ContinueReadingSessionCodec.encodeSession(session)
            )
        }
    }

    /** The closed continue-reading card record; see [readContinueReadingSession]. */
    fun readContinueReadingDismissal(): StoredContinueReadingDismissal? =
        ContinueReadingSessionCodec.decodeDismissal(generalStore.getString(KEY_CONTINUE_READING_DISMISSAL))

    fun writeContinueReadingDismissal(dismissal: StoredContinueReadingDismissal?) {
        if (dismissal == null) {
            generalStore.removeKeys(KEY_CONTINUE_READING_DISMISSAL)
        } else {
            generalStore.putString(
                KEY_CONTINUE_READING_DISMISSAL,
                ContinueReadingSessionCodec.encodeDismissal(dismissal)
            )
        }
    }

    /** Drops both continue-reading records; called on clear-all, account switch and invalid records. */
    fun clearContinueReading() {
        generalStore.removeKeys(KEY_CONTINUE_READING_SESSION, KEY_CONTINUE_READING_DISMISSAL)
    }

    /**
     * Optional A-tier foreground-only incremental sync. Kept as a general UI preference across
     * credential wipes (default off) and never triggers a full sync.
     */
    var autoSyncEnabled: Boolean
        get() = generalStore.getBoolean(KEY_AUTO_SYNC_ENABLED, false)
        set(value) {
            generalStore.putBoolean(KEY_AUTO_SYNC_ENABLED, value)
            emitSnapshot()
        }

    /**
     * Preferred translation PDF layout for batch downloads. Stored by enum name in general
     * preferences; an unknown value reads as mono-first (the product default).
     */
    var translationPdfFormatPreference: TranslationFormatPreference
        get() {
            val raw = generalStore.getString(KEY_TRANSLATION_PDF_FORMAT_PREFERENCE)
            return TranslationFormatPreference.entries.firstOrNull { it.name == raw }
                ?: TranslationFormatPreference.MONO_FIRST
        }
        set(value) {
            generalStore.putString(KEY_TRANSLATION_PDF_FORMAT_PREFERENCE, value.name)
            emitSnapshot()
        }

    /** General-state bookkeeping for auto-sync backoff; reset with the library on clear-all. */
    internal var autoSyncLastAttemptAt: Long
        get() = generalStore.getLong(KEY_AUTO_SYNC_LAST_ATTEMPT_AT, 0L)
        set(value) {
            if (value <= 0L) {
                generalStore.removeKeys(KEY_AUTO_SYNC_LAST_ATTEMPT_AT)
            } else {
                generalStore.putLong(KEY_AUTO_SYNC_LAST_ATTEMPT_AT, value)
            }
        }

    internal var autoSyncFailureStreak: Int
        get() = generalStore.getLong(KEY_AUTO_SYNC_FAILURE_STREAK, 0L)
            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        set(value) {
            if (value <= 0) {
                generalStore.removeKeys(KEY_AUTO_SYNC_FAILURE_STREAK)
            } else {
                generalStore.putLong(KEY_AUTO_SYNC_FAILURE_STREAK, value.toLong())
            }
        }

    // -------------------------------------------------------------------------
    // Security & Session Helpers
    // -------------------------------------------------------------------------

    /**
     * Returns a masked API key such as `"••••••abcd"` so plaintext keys are never echoed in UI.
     */
    fun maskedZoteroApiKey(): String {
        val raw = zoteroApiKey.orEmpty()
        if (raw.isEmpty()) return ""
        if (raw.length <= 4) return "••••"
        return "••••••${raw.takeLast(4)}"
    }

    fun clearTransientPkceState() {
        mutateSecrets {
            activeSecretStore.removeKeys(
                SECRET_ONEDRIVE_PKCE_VERIFIER,
                SECRET_ONEDRIVE_OAUTH_STATE,
                SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT
            )
        }
    }

    fun clearZoteroCredentials() {
        mutateSecrets {
            activeSecretStore.removeKeys(
                SECRET_ZOTERO_API_KEY,
                SECRET_ZOTERO_IDENTITY_COMMIT_ID,
                SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT
            )
        }
        generalStore.removeKeys(
            KEY_ZOTERO_USER_ID,
            KEY_ZOTERO_USERNAME,
            KEY_ZOTERO_READ_ONLY_VERIFIED,
            KEY_ZOTERO_IDENTITY_COMMIT_ID,
            KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID,
            KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID,
            KEY_ZOTERO_IDENTITY_PENDING_USER_ID,
            KEY_ZOTERO_IDENTITY_PENDING_USERNAME,
            KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY,
            KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY,
            KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY,
            KEY_ZOTERO_IDENTITY_APPLY_PENDING
        )
        synchronized(secretStateLock) {
            zoteroIdentityRecoveryRequiredFlag = false
            zoteroIdentityCommitInProgressFlag = false
            bumpSecretRevision()
        }
        emitSnapshot()
    }

    /** Ends the session the way the app itself does; see [signOutOneDriveSession] for the user's way. */
    fun clearOneDriveSession() {
        mutateSecrets {
            activeSecretStore.removeKeys(
                SECRET_ONEDRIVE_ACCESS_TOKEN,
                SECRET_ONEDRIVE_REFRESH_TOKEN,
                SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
                SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT,
                SECRET_ONEDRIVE_PKCE_VERIFIER,
                SECRET_ONEDRIVE_OAUTH_STATE,
                SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT,
                SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                SECRET_ONEDRIVE_SCOPE_STATUS,
                SECRET_ONEDRIVE_SESSION_COMMIT_ID
            )
        }
        try {
            generalStore.removeKeys(
                // Legacy plaintext location from before the encrypted-email migration.
                KEY_ONEDRIVE_ACCOUNT_EMAIL,
                KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                KEY_ONEDRIVE_SCOPE_STATUS,
                KEY_ONEDRIVE_ISSUED_CLIENT_ID
            )
            val controlWriteOk = clearOneDriveCommitControlKeysDurably()
            synchronized(secretStateLock) {
                oneDriveSessionQuarantinedFlag = !controlWriteOk
                if (!controlWriteOk) bumpSecretRevision()
            }
        } finally {
            emitSnapshot()
        }
    }

    /**
     * Clears only persisted OneDrive tokens and account identity (the token half of
     * [clearOneDriveSession]), leaving pending PKCE material, the sign-in attempt marker,
     * Client ID/base path configuration and timestamp bookkeeping untouched.
     *
     * Keep the key lists in step with the token half of [clearOneDriveSession]: any secret token
     * key added there must be added to both methods.
     */
    fun clearOneDriveTokens() {
        mutateSecrets {
            activeSecretStore.removeKeys(
                SECRET_ONEDRIVE_ACCESS_TOKEN,
                SECRET_ONEDRIVE_REFRESH_TOKEN,
                SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
                SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                SECRET_ONEDRIVE_SCOPE_STATUS,
                SECRET_ONEDRIVE_SESSION_COMMIT_ID
            )
        }
        try {
            generalStore.removeKeys(
                KEY_ONEDRIVE_ACCOUNT_EMAIL,
                KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                KEY_ONEDRIVE_SCOPE_STATUS
            )
            val controlWriteOk = clearOneDriveCommitControlKeysDurably()
            synchronized(secretStateLock) {
                oneDriveSessionQuarantinedFlag = !controlWriteOk
                if (!controlWriteOk) bumpSecretRevision()
            }
        } finally {
            emitSnapshot()
        }
    }

    /**
     * The user's own sign-out: the session must not be left in this process alone. When the disk
     * refuses the removal, the store gives up on the container instead of keeping the removal for
     * itself, and [CredentialRemoval] says whether a later launch could still read the session
     * back. The tokens and the account identity go through [SecretStore.removeCredentials]; the
     * expiry and the sign-in bookkeeping are ordinary removals, which may be parked, because
     * losing them with the process costs nothing.
     */
    fun signOutOneDriveSession(): CredentialRemoval {
        val removal = mutateSecrets {
            activeSecretStore.removeCredentials(
                SECRET_ONEDRIVE_ACCESS_TOKEN,
                SECRET_ONEDRIVE_REFRESH_TOKEN,
                SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
            )
        }
        try {
            mutateSecrets {
                activeSecretStore.removeKeys(
                    SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
                    SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT,
                    SECRET_ONEDRIVE_PKCE_VERIFIER,
                    SECRET_ONEDRIVE_OAUTH_STATE,
                    SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT,
                    SECRET_ONEDRIVE_SCOPE_STATUS,
                    SECRET_ONEDRIVE_SESSION_COMMIT_ID
                )
            }
            generalStore.removeKeys(
                // Legacy plaintext location from before the encrypted-email migration.
                KEY_ONEDRIVE_ACCOUNT_EMAIL,
                KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                KEY_ONEDRIVE_SCOPE_STATUS,
                KEY_ONEDRIVE_ISSUED_CLIENT_ID
            )
            val controlWriteOk = clearOneDriveCommitControlKeysDurably()
            synchronized(secretStateLock) {
                oneDriveSessionQuarantinedFlag = !controlWriteOk
                if (!controlWriteOk) bumpSecretRevision()
            }
        } finally {
            // Settings shows the snapshot, not the store. The session has ended by now, whoever
            // objects to the bookkeeping, and Settings must not go on showing the account.
            emitSnapshot()
        }
        return removal
    }

    /** See [SecretStore.savedSecretsMaySurviveWipe]. */
    val savedSecretsMaySurviveWipe: Boolean
        get() = activeSecretStore.savedSecretsMaySurviveWipe

    /** See [SecretStore.wipeRetryIsRecorded]. */
    val wipeRetryIsRecorded: Boolean
        get() = activeSecretStore.wipeRetryIsRecorded

    /**
     * Immediately wipes every sensitive credential (Zotero API Key, OneDrive OAuth tokens,
     * PKCE/CSRF transient state, account profile PII), cloud/mirror path pointers, and associated
     * account identifiers. Local UI preferences (theme mode, cache limit, auto tags, night
     * invert, and the reader comfort preferences: paper tint, keep screen on,
     * smart fit) are preserved. The continue-reading record carries an item title and a page
     * position of the deleted library, so it is removed with the library data.
     *
     * Every sensitive key is deleted explicitly first, then the whole secret store is wiped. When
     * the store has degraded to memory-only the on-disk encrypted container is destroyed as well;
     * any failure to do so is returned in [SecretWipeResult] instead of being reported as success.
     *
     * The encrypted commit and the container deletion are synchronous, so callers should invoke
     * this off the main thread.
     */
    fun clearAllSecrets(): SecretWipeResult {
        val wipeResult = mutateSecrets {
            activeSecretStore.removeKeys(*ALL_SECRET_KEYS)
            activeSecretStore.wipeAllSecrets()
        }
        generalStore.removeKeys(
            KEY_ZOTERO_USER_ID,
            KEY_ZOTERO_USERNAME,
            KEY_ZOTERO_READ_ONLY_VERIFIED,
            KEY_PARSE_FAILURE_COUNTS,
            KEY_PARSE_FAILURE_APPLIED_THROUGH_VERSION,
            // Describes the sync error of the library this wipe deletes; it must not outlive it.
            KEY_LAST_SYNC_FAILURE_WAS_FULL_REFETCH,
            // The list order belongs to the library being deleted; the next one starts default.
            KEY_ITEM_SORT_ORDER,
            // Likewise the record that says the v4 creator index was already rebuilt: a fresh
            // library is indexed from scratch by its first sync, and a later upgrade must not be
            // skipped because the old library's marker survived.
            KEY_FTS_CREATORS_REBUILT_V4,
            KEY_ONEDRIVE_CLIENT_ID,
            KEY_ONEDRIVE_BASE_PATH,
            KEY_LOCAL_STORAGE_MIRROR_PATH,
            KEY_ONEDRIVE_ACCOUNT_EMAIL,
            KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
            KEY_ONEDRIVE_SCOPE_STATUS,
            KEY_ONEDRIVE_ISSUED_CLIENT_ID,
            KEY_ONEDRIVE_SESSION_COMMIT_PENDING,
            KEY_ONEDRIVE_SESSION_APPLY_PENDING,
            KEY_ZOTERO_IDENTITY_COMMIT_ID,
            KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID,
            KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID,
            KEY_ZOTERO_IDENTITY_PENDING_USER_ID,
            KEY_ZOTERO_IDENTITY_PENDING_USERNAME,
            KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY,
            KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY,
            KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY,
            KEY_ZOTERO_IDENTITY_APPLY_PENDING,
            // Auto-sync backoff belongs to the deleted library; the on/off UI preference stays.
            KEY_AUTO_SYNC_LAST_ATTEMPT_AT,
            KEY_AUTO_SYNC_FAILURE_STREAK,
            // The continue-reading record carries an item title and a page position of the
            // deleted library; it must not outlive it.
            KEY_CONTINUE_READING_SESSION,
            KEY_CONTINUE_READING_DISMISSAL,
            // Leftover key of a removed feature; clear-all drops it as well.
            LEGACY_KEY_SCREEN_PROTECTION_ENABLED
        )
        val activeStoreCoversClearAll =
            (activeSecretStore as? ResilientSecretStore)?.isActiveContainerCoveredByClearAll ?: true
        if (wipeResult.memoryCleared && wipeResult.diskCleared && activeStoreCoversClearAll) {
            withdrawPendingImportRollbackWipeAfterSuccessfulWipe()
        }
        synchronized(secretStateLock) {
            oneDriveSessionQuarantinedFlag = false
            zoteroIdentityRecoveryRequiredFlag = false
            zoteroIdentityCommitInProgressFlag = false
            bumpSecretRevision()
        }
        lastSecretWipeResult = wipeResult
        emitSnapshot()
        return wipeResult
    }

    /** Outcome of the last [clearAllSecrets] call; null before the first wipe. */
    @Volatile
    var lastSecretWipeResult: SecretWipeResult? = null
        private set

    /**
     * Non-null when the last credential wipe either could not guarantee that disk secrets were
     * destroyed ([SecretWipeResult.failure]) or had to remediate a failed step by deleting the
     * container ([SecretWipeResult.diagnostic]).
     */
    val lastSecretWipeFailure: String?
        get() = lastSecretWipeResult?.failure ?: lastSecretWipeResult?.diagnostic

    private fun storeSecretSummary(summary: SecretSnapshotSummary) {
        while (true) {
            val current = cachedSecretSummary.get()
            if (current != null &&
                summary.credentialRevision < current.credentialRevision
            ) {
                return
            }
            if (cachedSecretSummary.compareAndSet(current, summary)) return
        }
    }

    private fun currentSecretSummary(): SecretSnapshotSummary {
        val revision = secretRevisionCounter.get()
        val cached = cachedSecretSummary.get()
        if (cached != null &&
            cached.credentialRevision == revision &&
            cached.oneDriveSessionQuarantined == oneDriveSessionQuarantined &&
            cached.zoteroIdentityMasked == (zoteroIdentityCommitInProgress || zoteroIdentityRecoveryRequired) &&
            (!secretsUntrustedForPublishedAccount() ||
                (!cached.hasOneDriveToken && cached.oneDriveAccountEmail == null && cached.oneDriveAccountDisplayName == null))
        ) {
            return cached
        }
        return synchronized(secretStateLock) {
            val lockedRevision = secretRevisionCounter.get()
            val lockedCached = cachedSecretSummary.get()
            if (lockedCached != null &&
                lockedCached.credentialRevision == lockedRevision &&
                lockedCached.oneDriveSessionQuarantined == oneDriveSessionQuarantined &&
                lockedCached.zoteroIdentityMasked == (zoteroIdentityCommitInProgress || zoteroIdentityRecoveryRequired) &&
                (!secretsUntrustedForPublishedAccount() ||
                    (!lockedCached.hasOneDriveToken && lockedCached.oneDriveAccountEmail == null && lockedCached.oneDriveAccountDisplayName == null))
            ) {
                lockedCached
            } else {
                val read = readSnapshotBatchLocked()
                val summary = buildSecretSnapshotSummary(lockedRevision, read.result)
                // A transient batch read (ResilientSecretStore fills missing keys with defaults)
                // is shown for this publish but never cached: after recovery the next emit takes
                // the slow path again and replaces it with the complete summary.
                if (read.complete) storeSecretSummary(summary)
                summary
            }
        }
    }

    /**
     * Builds the snapshot outside the leaf lock, then atomically re-checks the secret revision,
     * the general-store epoch (both current and >= published) and the published secret revision
     * before assigning [_settingsFlow]. No storage call is made while holding the leaf lock.
     */
    private fun publishSnapshotIfCurrent(
        summary: SecretSnapshotSummary,
        generalEpoch: Long
    ): Boolean {
        val snapshot = readSnapshot(summary)
        synchronized(snapshotPublishLock) {
            if (summary.credentialRevision != secretRevisionCounter.get()) return false
            if (generalEpoch != generalSnapshotEpoch.get()) return false
            if (summary.credentialRevision < publishedSecretRevision) return false
            if (generalEpoch < publishedGeneralEpoch) return false
            publishedSecretRevision = summary.credentialRevision
            publishedGeneralEpoch = generalEpoch
            _settingsFlow.value = snapshot
            return true
        }
    }

    private fun emitSnapshot() {
        val epoch = generalSnapshotEpoch.incrementAndGet()
        while (true) {
            val summary = currentSecretSummary()
            if (publishSnapshotIfCurrent(summary, epoch)) return
            // A newer non-sensitive write started after this one; it reads generalStore after this
            // write, so let it (or its retry) publish instead of overwriting with this older state.
            if (generalSnapshotEpoch.get() != epoch) return
            // Secret revision moved: fetch the newer summary and retry.
        }
    }

    /**
     * Rebuilds and publishes the snapshot after secret bookkeeping that intentionally does not
     * emit by itself (pending PKCE/OAuth material, the OneDrive sign-in attempt marker). Keeps the
     * cached non-secret summary aligned with the new secret revision so the next preference write
     * stays on the cached fast path. Reads the encrypted store once: call it off the main thread.
     */
    internal fun publishSnapshotAfterBookkeeping() {
        emitSnapshot()
    }

    /**
     * A runtime downgrade happens while [ResilientSecretStore] still holds its own monitor. Taking
     * [secretStateLock] here would invert the normal secretStateLock -> resilient-lock order and
     * can deadlock with a concurrent secret mutation. Publish the downgraded snapshot by re-entering
     * the same monitor on this thread instead; also move the revision so cached startup/auth seeds
     * and the cached summary cannot keep describing the pre-downgrade session.
     */
    private fun onSecretStoreDowngraded() {
        val revision = secretRevisionCounter.incrementAndGet()
        // Capture before building the snapshot (readSnapshot below reads generalStore): a
        // concurrent non-sensitive write advances this epoch, and its snapshot must win.
        val generalEpoch = generalSnapshotEpoch.get()
        // The caller holds ResilientSecretStore.lock; taking secretStateLock here would invert the
        // lock order and ABBA-deadlock with a concurrent secret mutation. Re-entering the same
        // resilient monitor on this thread reads the memory-only fallback safely.
        var summary = buildSecretSnapshotSummary(
            revision,
            readSecretBatchLocked(STARTUP_SECRET_BATCH)
        )
        storeSecretSummary(summary)
        // Same atomic publication as emitSnapshot (including the epoch checks). If false, a newer
        // epoch owns the next snapshot, so this callback must not wait or retry for that writer
        // while holding the resilient monitor.
        if (publishSnapshotIfCurrent(summary, generalEpoch)) return
        if (generalSnapshotEpoch.get() != generalEpoch) return
        // A secret mutation that returned from its store call before the downgrade but bumped the
        // revision afterwards leaves this summary stale. When that setter does not call
        // emitSnapshot (PKCE/OAuth bookkeeping), nothing else would ever publish the downgraded
        // state: rebuild from the authoritative fallback, still stable under the monitor, at the
        // current revision and retry once. Only one mutation can sit between its store call and
        // its revision bump (mutateSecrets holds secretStateLock across both), and any mutation
        // still inside its block is waiting for this monitor, so the revision cannot move again.
        val currentRevision = secretRevisionCounter.get()
        if (currentRevision == summary.credentialRevision) return
        summary = buildSecretSnapshotSummary(
            currentRevision,
            readSecretBatchLocked(STARTUP_SECRET_BATCH)
        )
        storeSecretSummary(summary)
        publishSnapshotIfCurrent(summary, generalEpoch)
    }

    // -------------------------------------------------------------------------
    // Commit, quarantine, strict snapshots and startup reconciliation
    // -------------------------------------------------------------------------

    private data class GeneralControlRead(val ok: Boolean, val value: String?)

    private data class ZoteroPendingSnapshot(
        val ok: Boolean,
        val complete: Boolean,
        val present: Boolean,
        val commitId: String?,
        val ready: String?,
        val oldCommitId: String?,
        val userId: String?,
        val username: String?,
        val readOnly: String?,
        val hadPreviousKey: String?
    )

    private fun newCommitToken(): String = UUID.randomUUID().toString()

    private fun normalizeClientId(value: String?): String? = value?.trim()?.ifEmpty { null }

    private fun writeGeneralDurably(write: GeneralPrefsWrite): Boolean =
        runCatching { generalStore.writeDurably(write) }.getOrDefault(false)

    private fun readGeneralControl(key: String): GeneralControlRead =
        runCatching {
            val raw = generalStore.getString(key)
            val value = if (key == KEY_ONEDRIVE_SESSION_COMMIT_PENDING) raw?.takeIf { it.isNotBlank() } else raw
            GeneralControlRead(ok = true, value = value)
        }.getOrElse { GeneralControlRead(ok = false, value = null) }

    private fun bumpSecretRevision(): Long = secretRevisionCounter.incrementAndGet()

    private fun secretWriteIsDurable(key: String): Boolean =
        initFailure == null &&
            !pendingImportRollbackWipe &&
            !hasDegradedSecretFallback &&
            !hasParkedSecretWrites &&
            (activeSecretStore is InMemorySecretStore ||
                credentialWriteState(key) == CredentialWriteState.PERSISTED)

    private fun secretsUntrustedForPublishedAccount(): Boolean =
        oneDriveSessionQuarantined ||
            initFailure != null ||
            hasDegradedSecretFallback ||
            pendingImportRollbackWipe ||
            savedSecretsMaySurviveWipe

    private fun commitGateBlocked(): Boolean =
        !(activeSecretStore is InMemorySecretStore && initFailure == null && !pendingImportRollbackWipe) &&
            (secretReadHealth() == SecretReadHealth.UNKNOWN || !canPersistCredentials)

    private fun readBatchForSummary(request: SecretBatchRequest): SnapshotBatchRead {
        val store = activeSecretStore
        if (store is ResilientSecretStore) return store.readBatchForSnapshot(request)
        val reader = store as? BatchSecretReader
        if (reader != null) return SnapshotBatchRead(reader.readBatch(request), complete = true)
        val values = LinkedHashMap<String, SecretBatchValue>(
            request.stringKeys.size + request.longKeys.size
        )
        var complete = true
        request.stringKeys.forEach { key ->
            values[key] = SecretBatchValue.Text(
                runCatching { store.getString(key) }.getOrElse { complete = false; null }
            )
        }
        request.longKeys.forEach { key ->
            val default = request.longDefaults[key] ?: 0L
            values[key] = SecretBatchValue.Number(
                runCatching { store.getLong(key, default) }.getOrElse { complete = false; default }
            )
        }
        return SnapshotBatchRead(SecretBatchResult(values), complete)
    }

    internal fun secretReadHealth(): SecretReadHealth {
        if (initFailure != null || pendingImportRollbackWipe) return SecretReadHealth.UNKNOWN
        val store = activeSecretStore
        if (store is InMemorySecretStore) return SecretReadHealth.HEALTHY
        if (store is ResilientSecretStore) {
            if (store.hasParkedWrites || store.hasRecordedTransientFailure) {
                runCatching { store.getString(SECRET_ONEDRIVE_ACCESS_TOKEN) }
            }
            val unhealthy = !store.isHardwareBackedPersistent ||
                store.hasDegradedFallback ||
                store.hasParkedWrites ||
                store.hasRecordedTransientFailure ||
                savedSecretsMaySurviveWipe
            return if (unhealthy) SecretReadHealth.UNKNOWN else SecretReadHealth.HEALTHY
        }
        val unhealthy = !store.isHardwareBackedPersistent ||
            hasParkedSecretWrites ||
            savedSecretsMaySurviveWipe
        return if (unhealthy) SecretReadHealth.UNKNOWN else SecretReadHealth.HEALTHY
    }

    internal fun oneDriveSessionMaterialState(): OneDriveSessionMaterialState {
        if (secretReadHealth() == SecretReadHealth.UNKNOWN ||
            hasParkedSecretWrites ||
            oneDriveSessionQuarantined
        ) {
            return OneDriveSessionMaterialState.UNKNOWN
        }
        val read = readBatchForSummary(ONEDRIVE_MATERIAL_SECRET_BATCH)
        if (!read.complete) return OneDriveSessionMaterialState.UNKNOWN
        val values = read.result
        val hasStringMaterial = listOf(
            SECRET_ONEDRIVE_ACCESS_TOKEN,
            SECRET_ONEDRIVE_REFRESH_TOKEN,
            SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
            SECRET_ONEDRIVE_PKCE_VERIFIER,
            SECRET_ONEDRIVE_OAUTH_STATE
        ).any { !values.text(it).isNullOrBlank() }
        val hasLongMaterial = listOf(
            SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT,
            SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT
        ).any { values.number(it) > 0L }
        if (hasParkedSecretWrites ||
            oneDriveSessionQuarantined ||
            secretReadHealth() == SecretReadHealth.UNKNOWN
        ) {
            return OneDriveSessionMaterialState.UNKNOWN
        }
        return if (hasStringMaterial || hasLongMaterial) {
            OneDriveSessionMaterialState.PRESENT
        } else {
            OneDriveSessionMaterialState.NONE
        }
    }

    internal fun setZoteroIdentityApplyPendingDurably(value: String?): Boolean =
        synchronized(secretStateLock) {
            writeGeneralDurably(
                GeneralPrefsWrite(strings = mapOf(KEY_ZOTERO_IDENTITY_APPLY_PENDING to value))
            )
        }

    internal fun setOneDriveSessionApplyPendingDurably(value: String?): Boolean =
        synchronized(secretStateLock) {
            writeGeneralDurably(
                GeneralPrefsWrite(strings = mapOf(KEY_ONEDRIVE_SESSION_APPLY_PENDING to value))
            )
        }

    private fun readZoteroPendingSnapshot(): ZoteroPendingSnapshot {
        var ok = true
        fun read(key: String): String? = try {
            generalStore.getString(key)
        } catch (e: Exception) {
            ok = false
            null
        }
        val commitId = read(KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID)
        val ready = read(KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY)
        val oldCommitId = read(KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID)
        val userId = read(KEY_ZOTERO_IDENTITY_PENDING_USER_ID)
        val username = read(KEY_ZOTERO_IDENTITY_PENDING_USERNAME)
        val readOnly = read(KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY)
        val hadPreviousKey = read(KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY)
        val present = commitId != null
        val complete = present &&
            ready == commitId &&
            (readOnly == "true" || readOnly == "false") &&
            (hadPreviousKey == "true" || hadPreviousKey == "false")
        return ZoteroPendingSnapshot(
            ok = ok,
            complete = complete,
            present = present,
            commitId = commitId,
            ready = ready,
            oldCommitId = oldCommitId,
            userId = userId,
            username = username,
            readOnly = readOnly,
            hadPreviousKey = hadPreviousKey
        )
    }

    private fun pendingFieldsMap(prior: ZoteroPendingSnapshot): LinkedHashMap<String, String?> = linkedMapOf(
        KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID to prior.oldCommitId,
        KEY_ZOTERO_IDENTITY_PENDING_USER_ID to prior.userId,
        KEY_ZOTERO_IDENTITY_PENDING_USERNAME to prior.username,
        KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY to prior.readOnly,
        KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY to prior.hadPreviousKey,
        KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID to prior.commitId,
        KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY to prior.ready
    )

    private fun clearedZoteroPendingFields(): LinkedHashMap<String, String?> = linkedMapOf(
        KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID to null,
        KEY_ZOTERO_IDENTITY_PENDING_USER_ID to null,
        KEY_ZOTERO_IDENTITY_PENDING_USERNAME to null,
        KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY to null,
        KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY to null,
        KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID to null,
        KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY to null
    )

    private fun restoreZoteroPendingFields(prior: ZoteroPendingSnapshot): Boolean =
        writeGeneralDurably(GeneralPrefsWrite(strings = pendingFieldsMap(prior)))

    private fun clearOneDriveCommitControlKeysDurably(): Boolean {
        val marker = readGeneralControl(KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
        val applyPending = readGeneralControl(KEY_ONEDRIVE_SESSION_APPLY_PENDING)
        val clearing = linkedMapOf<String, String?>()
        if (!marker.ok || marker.value != null) clearing[KEY_ONEDRIVE_SESSION_COMMIT_PENDING] = null
        if (!applyPending.ok || applyPending.value != null) clearing[KEY_ONEDRIVE_SESSION_APPLY_PENDING] = null
        if (clearing.isEmpty()) return true
        return writeGeneralDurably(GeneralPrefsWrite(strings = clearing))
    }

    private fun restoreOneDriveCommitControl(
        ownedToken: String,
        oldMarker: String?,
        oldIssued: String?,
        newIssued: String
    ): Boolean {
        val curMarker = readGeneralControl(KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
        val curIssued = readGeneralControl(KEY_ONEDRIVE_ISSUED_CLIENT_ID)
        val patch = linkedMapOf<String, String?>()
        if (curMarker.ok && curMarker.value == ownedToken) {
            patch[KEY_ONEDRIVE_SESSION_COMMIT_PENDING] = oldMarker
            patch[KEY_ONEDRIVE_ISSUED_CLIENT_ID] = oldIssued
        } else if (!curMarker.ok) {
            patch[KEY_ONEDRIVE_SESSION_COMMIT_PENDING] = oldMarker
            if (curIssued.ok) patch[KEY_ONEDRIVE_ISSUED_CLIENT_ID] = oldIssued
        } else if (curIssued.ok && curIssued.value == newIssued && newIssued != oldIssued) {
            patch[KEY_ONEDRIVE_ISSUED_CLIENT_ID] = oldIssued
        }
        if (patch.isEmpty()) return true
        return writeGeneralDurably(GeneralPrefsWrite(strings = patch))
    }

    internal fun commitOneDriveAuthorization(
        accessToken: String,
        refreshToken: String?,
        expiresAtMillis: Long,
        scopeStatus: OneDriveScopeStatus,
        accountEmail: String?,
        accountDisplayName: String?,
        issuerClientId: String?
    ): SecretBatchCommitOutcome {
        if (accessToken.isBlank()) return SecretBatchCommitOutcome.NOT_PERSISTED
        val normalizedIssuer = normalizeClientId(issuerClientId) ?: return SecretBatchCommitOutcome.NOT_PERSISTED
        val normalizedRefresh = refreshToken?.takeIf { it.isNotBlank() }
        val normalizedEmail = accountEmail?.trim()?.ifEmpty { null }
        val normalizedDisplayName = accountDisplayName?.trim()?.ifEmpty { null }
        return commitOneDriveSessionBatch(normalizedIssuer) { token ->
            SecretWriteBatch(
                listOf(
                    SecretMutation.PutString(SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, normalizedDisplayName),
                    SecretMutation.PutString(SECRET_ONEDRIVE_ACCOUNT_EMAIL, normalizedEmail),
                    SecretMutation.PutString(SECRET_ONEDRIVE_ACCESS_TOKEN, accessToken),
                    SecretMutation.PutString(SECRET_ONEDRIVE_REFRESH_TOKEN, normalizedRefresh),
                    SecretMutation.PutLong(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, expiresAtMillis),
                    SecretMutation.PutString(SECRET_ONEDRIVE_SCOPE_STATUS, scopeStatus.persistedValue),
                    SecretMutation.PutString(SECRET_ONEDRIVE_SESSION_COMMIT_ID, token)
                )
            )
        }
    }

    internal fun commitOneDriveRefresh(
        accessToken: String,
        refreshToken: String?,
        expiresAtMillis: Long,
        scopeStatus: OneDriveScopeStatus,
        issuerClientId: String?
    ): SecretBatchCommitOutcome {
        if (accessToken.isBlank()) return SecretBatchCommitOutcome.NOT_PERSISTED
        val normalizedIssuer = normalizeClientId(issuerClientId) ?: return SecretBatchCommitOutcome.NOT_PERSISTED
        val normalizedRefresh = refreshToken?.takeIf { it.isNotBlank() }
        return commitOneDriveSessionBatch(normalizedIssuer) { token ->
            val mutations = ArrayList<SecretMutation>(5)
            mutations += SecretMutation.PutString(SECRET_ONEDRIVE_ACCESS_TOKEN, accessToken)
            if (normalizedRefresh != null) {
                mutations += SecretMutation.PutString(SECRET_ONEDRIVE_REFRESH_TOKEN, normalizedRefresh)
            }
            mutations += SecretMutation.PutLong(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, expiresAtMillis)
            mutations += SecretMutation.PutString(SECRET_ONEDRIVE_SCOPE_STATUS, scopeStatus.persistedValue)
            mutations += SecretMutation.PutString(SECRET_ONEDRIVE_SESSION_COMMIT_ID, token)
            SecretWriteBatch(mutations)
        }
    }

    private fun commitOneDriveSessionBatch(
        normalizedIssuer: String,
        buildBatch: (token: String) -> SecretWriteBatch
    ): SecretBatchCommitOutcome {
        var emit = false
        val result = synchronized(secretStateLock) {
            if (commitGateBlocked()) {
                return@synchronized SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            val oldMarkerRead = readGeneralControl(KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
            val oldIssuedRead = readGeneralControl(KEY_ONEDRIVE_ISSUED_CLIENT_ID)
            if (!oldMarkerRead.ok || !oldIssuedRead.ok) {
                return@synchronized SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            val oldMarker = oldMarkerRead.value?.takeIf { it.isNotBlank() }
            val oldIssued = oldIssuedRead.value
            val token = newCommitToken()
            val priorQuarantine = oneDriveSessionQuarantined
            val priorEvidence = oldMarker != null || priorQuarantine
            val stepA = writeGeneralDurably(
                GeneralPrefsWrite(
                    strings = linkedMapOf(
                        KEY_ONEDRIVE_SESSION_COMMIT_PENDING to token,
                        KEY_ONEDRIVE_ISSUED_CLIENT_ID to normalizedIssuer
                    )
                )
            )
            if (!stepA) {
                val restored = restoreOneDriveCommitControl(token, oldMarker, oldIssued, normalizedIssuer)
                return@synchronized if (restored) {
                    SecretBatchCommitOutcome.NOT_PERSISTED
                } else {
                    oneDriveSessionQuarantinedFlag = true
                    bumpSecretRevision()
                    emit = true
                    SecretBatchCommitOutcome.PARTIAL_UNKNOWN
                }
            }
            val secretOutcome = activeSecretStore.writeBatch(buildBatch(token))
            val outcome = when (secretOutcome) {
                SecretBatchCommitOutcome.PERSISTED -> {
                    oneDriveSessionQuarantinedFlag = false
                    bumpSecretRevision()
                    val cleanup = linkedMapOf<String, String?>(
                        KEY_ONEDRIVE_SESSION_COMMIT_PENDING to null
                    )
                    val legacyScope = readGeneralControl(KEY_ONEDRIVE_SCOPE_STATUS)
                    if (!legacyScope.ok || legacyScope.value != null) {
                        cleanup[KEY_ONEDRIVE_SCOPE_STATUS] = null
                    }
                    val applyPending = readGeneralControl(KEY_ONEDRIVE_SESSION_APPLY_PENDING)
                    if (!applyPending.ok || applyPending.value != null) {
                        cleanup[KEY_ONEDRIVE_SESSION_APPLY_PENDING] = null
                    }
                    writeGeneralDurably(GeneralPrefsWrite(strings = cleanup))
                    emit = true
                    SecretBatchCommitOutcome.PERSISTED
                }
                SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY -> {
                    oneDriveSessionQuarantinedFlag = true
                    restoreOneDriveCommitControl(token, oldMarker, oldIssued, normalizedIssuer)
                    bumpSecretRevision()
                    emit = true
                    SecretBatchCommitOutcome.STORAGE_DEGRADED
                }
                SecretBatchCommitOutcome.NOT_PERSISTED,
                SecretBatchCommitOutcome.STORAGE_DEGRADED -> {
                    val restored = restoreOneDriveCommitControl(token, oldMarker, oldIssued, normalizedIssuer)
                    if (!restored) {
                        oneDriveSessionQuarantinedFlag = true
                        bumpSecretRevision()
                        emit = true
                        SecretBatchCommitOutcome.PARTIAL_UNKNOWN
                    } else {
                        oneDriveSessionQuarantinedFlag = priorQuarantine
                        bumpSecretRevision()
                        emit = true
                        secretOutcome
                    }
                }
                SecretBatchCommitOutcome.PARTIAL_UNKNOWN -> {
                    if (priorEvidence) {
                        restoreOneDriveCommitControl(token, oldMarker, oldIssued, normalizedIssuer)
                    }
                    oneDriveSessionQuarantinedFlag = true
                    bumpSecretRevision()
                    emit = true
                    SecretBatchCommitOutcome.PARTIAL_UNKNOWN
                }
            }
            outcome
        }
        if (emit) emitSnapshot()
        return result
    }

    internal fun sealOneDriveSessionOrigin(issuerClientId: String?): SecretBatchCommitOutcome {
        var emit = false
        val result = synchronized(secretStateLock) {
            if (commitGateBlocked()) {
                return@synchronized SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            val issuer = normalizeClientId(issuerClientId)
            val oldCommitId = try {
                activeSecretStore.getString(SECRET_ONEDRIVE_SESSION_COMMIT_ID)
            } catch (e: Exception) {
                return@synchronized SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            val oldMarker = readGeneralControl(KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
            val oldIssued = readGeneralControl(KEY_ONEDRIVE_ISSUED_CLIENT_ID)
            val legacy = readGeneralControl(KEY_ONEDRIVE_SCOPE_STATUS)
            if (!oldMarker.ok || !oldIssued.ok) {
                return@synchronized SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            if (oldMarker.value != null && oldMarker.value != oldCommitId) {
                return@synchronized SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            val token = newCommitToken()
            val control = linkedMapOf<String, String?>(
                KEY_ONEDRIVE_SESSION_COMMIT_PENDING to null,
                KEY_ONEDRIVE_ISSUED_CLIENT_ID to issuer
            )
            if ((legacy.ok && legacy.value != null) || !legacy.ok) {
                control[KEY_ONEDRIVE_SCOPE_STATUS] = null
            }
            val stepOne = writeGeneralDurably(GeneralPrefsWrite(strings = control))
            if (!stepOne) {
                val generalRestored = writeGeneralDurably(
                    GeneralPrefsWrite(
                        strings = linkedMapOf(
                            KEY_ONEDRIVE_SESSION_COMMIT_PENDING to oldMarker.value,
                            KEY_ONEDRIVE_ISSUED_CLIENT_ID to oldIssued.value
                        )
                    )
                )
                return@synchronized if (generalRestored) {
                    SecretBatchCommitOutcome.NOT_PERSISTED
                } else {
                    oneDriveSessionQuarantinedFlag = true
                    bumpSecretRevision()
                    emit = true
                    SecretBatchCommitOutcome.PARTIAL_UNKNOWN
                }
            }
            val secretOutcome = activeSecretStore.writeBatch(
                SecretWriteBatch(listOf(SecretMutation.PutString(SECRET_ONEDRIVE_SESSION_COMMIT_ID, token)))
            )
            val outcome = when (secretOutcome) {
                SecretBatchCommitOutcome.PERSISTED -> {
                    oneDriveSessionQuarantinedFlag = false
                    bumpSecretRevision()
                    emit = true
                    SecretBatchCommitOutcome.PERSISTED
                }
                SecretBatchCommitOutcome.PARTIAL_UNKNOWN,
                SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY -> {
                    val reverseOk = try {
                        activeSecretStore.writeBatch(
                            SecretWriteBatch(
                                listOf(SecretMutation.PutString(SECRET_ONEDRIVE_SESSION_COMMIT_ID, oldCommitId))
                            )
                        ) == SecretBatchCommitOutcome.PERSISTED
                    } catch (e: Exception) {
                        false
                    }
                    val generalRestored = writeGeneralDurably(
                        GeneralPrefsWrite(
                            strings = linkedMapOf(
                                KEY_ONEDRIVE_SESSION_COMMIT_PENDING to oldMarker.value,
                                KEY_ONEDRIVE_ISSUED_CLIENT_ID to oldIssued.value
                            )
                        )
                    )
                    oneDriveSessionQuarantinedFlag = true
                    bumpSecretRevision()
                    emit = true
                    if (secretOutcome == SecretBatchCommitOutcome.PARTIAL_UNKNOWN || !reverseOk || !generalRestored) {
                        SecretBatchCommitOutcome.PARTIAL_UNKNOWN
                    } else {
                        SecretBatchCommitOutcome.STORAGE_DEGRADED
                    }
                }
                SecretBatchCommitOutcome.NOT_PERSISTED,
                SecretBatchCommitOutcome.STORAGE_DEGRADED -> {
                    val generalRestored = writeGeneralDurably(
                        GeneralPrefsWrite(
                            strings = linkedMapOf(
                                KEY_ONEDRIVE_SESSION_COMMIT_PENDING to oldMarker.value,
                                KEY_ONEDRIVE_ISSUED_CLIENT_ID to oldIssued.value
                            )
                        )
                    )
                    if (generalRestored) {
                        secretOutcome
                    } else {
                        oneDriveSessionQuarantinedFlag = true
                        bumpSecretRevision()
                        emit = true
                        SecretBatchCommitOutcome.PARTIAL_UNKNOWN
                    }
                }
            }
            outcome
        }
        if (emit) emitSnapshot()
        return result
    }

    internal fun restoreOneDriveSessionOrigin(
        issuerClientId: String?,
        commitId: String?,
        originalMarker: String? = null
    ): SecretBatchCommitOutcome {
        var emit = false
        val result = synchronized(secretStateLock) {
            if (commitGateBlocked()) {
                return@synchronized SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            val issuer = normalizeClientId(issuerClientId)
            val targetCommitId = commitId?.trim()?.ifEmpty { null }
            val targetMarker = originalMarker?.trim()?.ifEmpty { null }
            val curCommitId = try {
                activeSecretStore.getString(SECRET_ONEDRIVE_SESSION_COMMIT_ID)
            } catch (e: Exception) {
                return@synchronized SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            val curMarker = readGeneralControl(KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
            val curIssued = readGeneralControl(KEY_ONEDRIVE_ISSUED_CLIENT_ID)
            if (!curMarker.ok || !curIssued.ok) {
                return@synchronized SecretBatchCommitOutcome.STORAGE_DEGRADED
            }
            val secretOutcome = activeSecretStore.writeBatch(
                SecretWriteBatch(
                    listOf(SecretMutation.PutString(SECRET_ONEDRIVE_SESSION_COMMIT_ID, targetCommitId))
                )
            )
            when (secretOutcome) {
                SecretBatchCommitOutcome.PERSISTED -> Unit
                SecretBatchCommitOutcome.PARTIAL_UNKNOWN,
                SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY -> {
                    val reverseOk = try {
                        activeSecretStore.writeBatch(
                            SecretWriteBatch(
                                listOf(SecretMutation.PutString(SECRET_ONEDRIVE_SESSION_COMMIT_ID, curCommitId))
                            )
                        ) == SecretBatchCommitOutcome.PERSISTED
                    } catch (e: Exception) {
                        false
                    }
                    oneDriveSessionQuarantinedFlag = true
                    bumpSecretRevision()
                    emit = true
                    return@synchronized if (secretOutcome == SecretBatchCommitOutcome.PARTIAL_UNKNOWN || !reverseOk) {
                        SecretBatchCommitOutcome.PARTIAL_UNKNOWN
                    } else {
                        SecretBatchCommitOutcome.STORAGE_DEGRADED
                    }
                }
                SecretBatchCommitOutcome.NOT_PERSISTED,
                SecretBatchCommitOutcome.STORAGE_DEGRADED -> return@synchronized secretOutcome
            }
            val generalCommit = writeGeneralDurably(
                GeneralPrefsWrite(
                    strings = linkedMapOf(
                        KEY_ONEDRIVE_SESSION_COMMIT_PENDING to targetMarker,
                        KEY_ONEDRIVE_ISSUED_CLIENT_ID to issuer
                    )
                )
            )
            if (generalCommit) {
                bumpSecretRevision()
                emit = true
                SecretBatchCommitOutcome.PERSISTED
            } else {
                val reverseOk = try {
                    activeSecretStore.writeBatch(
                        SecretWriteBatch(
                            listOf(SecretMutation.PutString(SECRET_ONEDRIVE_SESSION_COMMIT_ID, curCommitId))
                        )
                    ) == SecretBatchCommitOutcome.PERSISTED
                } catch (e: Exception) {
                    false
                }
                val generalRestored = writeGeneralDurably(
                    GeneralPrefsWrite(
                        strings = linkedMapOf(
                            KEY_ONEDRIVE_SESSION_COMMIT_PENDING to curMarker.value,
                            KEY_ONEDRIVE_ISSUED_CLIENT_ID to curIssued.value
                        )
                    )
                )
                if (reverseOk && generalRestored) {
                    SecretBatchCommitOutcome.STORAGE_DEGRADED
                } else {
                    oneDriveSessionQuarantinedFlag = true
                    bumpSecretRevision()
                    emit = true
                    SecretBatchCommitOutcome.PARTIAL_UNKNOWN
                }
            }
        }
        if (emit) emitSnapshot()
        return result
    }

    /**
     * Control-plane fields read around the secret batch so the snapshot cannot mix a session
     * issued for one Client ID with a configuration/issuer record written for another. Every
     * field is compared before and after the secret batch; any change (including an issued-only
     * general write that does not move a revision counter) makes the attempt restart and
     * eventually fail closed with `complete = false`.
     */
    private data class OneDriveControlSnapshot(
        val issuedOk: Boolean,
        val issued: String?,
        val configuredOk: Boolean,
        val configured: String?,
        val marker: GeneralControlRead,
        val applyPending: GeneralControlRead,
        val legacyScopeOk: Boolean,
        val legacyScope: String?,
        val quarantined: Boolean,
        val degraded: Boolean,
        val parked: Boolean,
        val rollbackWipe: Boolean,
        val secretsMaySurviveWipe: Boolean
    )

    private fun readOneDriveControlSnapshot(): OneDriveControlSnapshot {
        val issuedRead = runCatching {
            OneDriveClientIdBinding.normalize(generalStore.getString(KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        }
        val configuredRead = runCatching { generalStore.getString(KEY_ONEDRIVE_CLIENT_ID) }
        val marker = readGeneralControl(KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
        val applyPending = readGeneralControl(KEY_ONEDRIVE_SESSION_APPLY_PENDING)
        val legacyScopeRead = runCatching { generalStore.getString(KEY_ONEDRIVE_SCOPE_STATUS) }
        return OneDriveControlSnapshot(
            issuedOk = issuedRead.isSuccess,
            issued = issuedRead.getOrNull(),
            configuredOk = configuredRead.isSuccess,
            configured = configuredRead.getOrNull(),
            marker = marker,
            applyPending = applyPending,
            legacyScopeOk = legacyScopeRead.isSuccess,
            legacyScope = legacyScopeRead.getOrNull(),
            quarantined = oneDriveSessionQuarantined,
            degraded = hasDegradedSecretFallback,
            parked = hasParkedSecretWrites,
            rollbackWipe = pendingImportRollbackWipe,
            secretsMaySurviveWipe = savedSecretsMaySurviveWipe
        )
    }

    private fun buildOneDriveSessionSnapshot(
        batchRead: SnapshotBatchRead,
        control: OneDriveControlSnapshot
    ): OneDriveSessionSnapshot {
        val batch = batchRead.result
        val issued = control.issued
        val configured = control.configured
        val marker = control.marker
        val applyPending = control.applyPending
        val quarantined = control.quarantined
        val degraded = control.degraded
        val scopeRaw = batch.text(SECRET_ONEDRIVE_SCOPE_STATUS)
        val commitIdRaw = batch.text(SECRET_ONEDRIVE_SESSION_COMMIT_ID)
        val metadataPresent = scopeRaw != null || commitIdRaw != null
        val newFormatOk = !metadataPresent ||
            (!scopeRaw.isNullOrBlank() && !commitIdRaw.isNullOrBlank() && issued != null)
        val healthy = batchRead.complete &&
            control.issuedOk &&
            control.configuredOk &&
            !degraded &&
            !control.parked &&
            initFailure == null &&
            !control.rollbackWipe &&
            secretReadHealth() == SecretReadHealth.HEALTHY &&
            !quarantined &&
            marker.ok && marker.value == null &&
            applyPending.ok && applyPending.value == null &&
            newFormatOk
        val access = batch.text(SECRET_ONEDRIVE_ACCESS_TOKEN)
        val refresh = batch.text(SECRET_ONEDRIVE_REFRESH_TOKEN)
        val email = batch.text(SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        val displayName = batch.text(SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME)
        val expiresAt = batch.number(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT)
        val scope = when {
            quarantined || degraded -> OneDriveScopeStatus.UNVERIFIED
            metadataPresent -> OneDriveScopeStatus.fromPersisted(scopeRaw)
            else -> OneDriveScopeStatus.fromPersisted(
                if (control.legacyScopeOk) control.legacyScope else null
            )
        }
        val hasMaterial = !access.isNullOrBlank() || !refresh.isNullOrBlank() ||
            !email.isNullOrBlank() || !displayName.isNullOrBlank()
        val issuerMismatch = !quarantined && hasMaterial && issued != null &&
            (configured.isNullOrBlank() || !issued.equals(configured.trim(), ignoreCase = true))
        return OneDriveSessionSnapshot(
            complete = healthy,
            accessToken = if (quarantined || degraded) null else access,
            refreshToken = if (quarantined || degraded) null else refresh,
            expiresAtMillis = if (quarantined || degraded) 0L else expiresAt,
            accountEmail = if (quarantined || degraded) null else email,
            accountDisplayName = if (quarantined || degraded) null else displayName,
            scopeStatus = scope,
            issuerClientId = if (quarantined || degraded) null else issued,
            commitId = if (quarantined || degraded) null else commitIdRaw,
            configuredClientId = configured,
            issuerMismatch = issuerMismatch,
            commitPendingMarker = if (marker.ok) marker.value else null
        )
    }

    internal fun readOneDriveSessionSnapshot(): OneDriveSessionSnapshot {
        val request = SecretBatchRequest(
            stringKeys = setOf(
                SECRET_ONEDRIVE_ACCESS_TOKEN,
                SECRET_ONEDRIVE_REFRESH_TOKEN,
                SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                SECRET_ONEDRIVE_SCOPE_STATUS,
                SECRET_ONEDRIVE_SESSION_COMMIT_ID
            ),
            longKeys = setOf(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT)
        )
        repeat(ONE_DRIVE_SNAPSHOT_ATTEMPTS) {
            val beforeControl = readOneDriveControlSnapshot()
            val beforeRevision = secretRevisionCounter.get()
            val batchRead = readBatchForSummary(request)
            val afterRevision = secretRevisionCounter.get()
            val afterControl = readOneDriveControlSnapshot()
            if (beforeControl == afterControl && beforeRevision == afterRevision) {
                return buildOneDriveSessionSnapshot(batchRead, afterControl)
            }
        }
        return OneDriveSessionSnapshot(
            complete = false,
            accessToken = null,
            refreshToken = null,
            expiresAtMillis = 0L,
            accountEmail = null,
            accountDisplayName = null,
            scopeStatus = OneDriveScopeStatus.UNVERIFIED,
            issuerClientId = null,
            commitId = null,
            configuredClientId = null,
            issuerMismatch = false,
            commitPendingMarker = null
        )
    }

    internal fun readZoteroIdentitySnapshot(): ZoteroIdentitySnapshot {
        val request = SecretBatchRequest(
            stringKeys = setOf(SECRET_ZOTERO_API_KEY, SECRET_ZOTERO_IDENTITY_COMMIT_ID)
        )
        val batchRead = if (activeSecretStore is ResilientSecretStore) {
            (activeSecretStore as ResilientSecretStore).readBatchForSnapshot(request)
        } else {
            readBatchForSummary(request)
        }
        val batch = batchRead.result
        val apiKey = batch.text(SECRET_ZOTERO_API_KEY)
        val secretCommitId = batch.text(SECRET_ZOTERO_IDENTITY_COMMIT_ID)
        val activeIdRead = runCatching { generalStore.getString(KEY_ZOTERO_IDENTITY_COMMIT_ID) }
        val activeIdOk = activeIdRead.isSuccess
        val activeId = activeIdRead.getOrNull()
        val pending = readZoteroPendingSnapshot()
        val applyPending = readGeneralControl(KEY_ZOTERO_IDENTITY_APPLY_PENDING)
        val activeUserId = runCatching { generalStore.getString(KEY_ZOTERO_USER_ID) }.getOrNull()
        val activeUsername = runCatching { generalStore.getString(KEY_ZOTERO_USERNAME) }.getOrNull()
        val activeReadOnly = runCatching { generalStore.getBoolean(KEY_ZOTERO_READ_ONLY_VERIFIED, false) }
            .getOrDefault(false)
        val mask = zoteroIdentityCommitInProgress || zoteroIdentityRecoveryRequired
        val metaOk = activeIdOk && (
            (activeId == null && secretCommitId == null) ||
                (activeId != null && activeId == secretCommitId && !apiKey.isNullOrBlank())
            )
        val complete = batchRead.complete &&
            !hasDegradedSecretFallback &&
            !hasParkedSecretWrites &&
            initFailure == null &&
            !pendingImportRollbackWipe &&
            secretReadHealth() == SecretReadHealth.HEALTHY &&
            !mask &&
            pending.ok && !pending.present &&
            applyPending.ok && applyPending.value == null &&
            metaOk
        return ZoteroIdentitySnapshot(
            complete = complete,
            apiKey = if (mask) null else apiKey,
            userId = activeUserId,
            username = activeUsername,
            readOnlyVerified = activeReadOnly,
            pendingCommitId = if (pending.ok) pending.commitId else null,
            recoveryRequired = zoteroIdentityRecoveryRequired,
            applyPending = !(applyPending.ok && applyPending.value == null)
        )
    }

    internal fun commitZoteroIdentity(
        apiKey: String,
        userId: String?,
        username: String?,
        readOnlyVerified: Boolean
    ): ZoteroIdentityCommitOutcome {
        val normApiKey = apiKey.trim()
        if (normApiKey.isEmpty()) return ZoteroIdentityCommitOutcome.NOT_COMMITTED
        val normUserId = userId?.trim()?.ifEmpty { null }
        val normUsername = username?.trim()?.ifEmpty { null }
        var emit = false
        val result = synchronized(secretStateLock) {
            var inProgressSet = false
            try {
                if (commitGateBlocked() || zoteroIdentityCommitInProgress) {
                    return@synchronized ZoteroIdentityCommitOutcome.NOT_COMMITTED
                }
                val pendingSnapshot = readZoteroPendingSnapshot()
                if (!pendingSnapshot.ok) {
                    return@synchronized ZoteroIdentityCommitOutcome.NOT_COMMITTED
                }
                val oldUserIdRead = runCatching { generalStore.getString(KEY_ZOTERO_USER_ID) }
                val oldUsernameRead = runCatching { generalStore.getString(KEY_ZOTERO_USERNAME) }
                val oldReadOnlyRead = runCatching { generalStore.getBoolean(KEY_ZOTERO_READ_ONLY_VERIFIED, false) }
                val oldActiveIdRead = runCatching { generalStore.getString(KEY_ZOTERO_IDENTITY_COMMIT_ID) }
                if (oldUserIdRead.isFailure || oldUsernameRead.isFailure ||
                    oldReadOnlyRead.isFailure || oldActiveIdRead.isFailure
                ) {
                    return@synchronized ZoteroIdentityCommitOutcome.NOT_COMMITTED
                }
                val oldUserId = oldUserIdRead.getOrNull()
                val oldUsername = oldUsernameRead.getOrNull()
                val oldReadOnly = oldReadOnlyRead.getOrDefault(false)
                val oldActiveId = oldActiveIdRead.getOrNull()
                val oldApiKeyRead = runCatching {
                    activeSecretStore.getString(SECRET_ZOTERO_API_KEY)?.takeIf { it.isNotBlank() }
                }
                val oldSecretCommitIdRead = runCatching {
                    activeSecretStore.getString(SECRET_ZOTERO_IDENTITY_COMMIT_ID)
                }
                if (oldApiKeyRead.isFailure || oldSecretCommitIdRead.isFailure) {
                    return@synchronized ZoteroIdentityCommitOutcome.NOT_COMMITTED
                }
                val oldApiKey = oldApiKeyRead.getOrNull()
                val oldSecretCommitId = oldSecretCommitIdRead.getOrNull()
                val priorPending = pendingSnapshot
                val priorRecovery = zoteroIdentityRecoveryRequired
                val priorPendingPresent = pendingSnapshot.present
                val priorHealthy = (oldActiveId == null && oldSecretCommitId == null) ||
                    (oldActiveId != null && oldActiveId == oldSecretCommitId && oldApiKey != null)
                val priorHasLiveEvidence = priorPendingPresent || priorRecovery
                val priorPrevious: String?
                if (priorHasLiveEvidence) {
                    val priorPreviousRead = runCatching {
                        activeSecretStore.getString(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
                    }
                    if (priorPreviousRead.isFailure) {
                        return@synchronized ZoteroIdentityCommitOutcome.NOT_COMMITTED
                    }
                    priorPrevious = priorPreviousRead.getOrNull()?.takeIf { it.isNotBlank() }
                } else {
                    val removed = runCatching {
                        activeSecretStore.removeKeys(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
                    }
                    val verified = if (removed.isSuccess) {
                        runCatching { activeSecretStore.getString(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT) }
                    } else {
                        null
                    }
                    val preDeleteOk = !hasParkedSecretWrites &&
                        removed.isSuccess &&
                        verified != null &&
                        verified.isSuccess &&
                        verified.getOrNull() == null
                    if (!preDeleteOk) {
                        return@synchronized ZoteroIdentityCommitOutcome.NOT_COMMITTED
                    }
                    priorPrevious = null
                }

                zoteroIdentityCommitInProgressFlag = true
                inProgressSet = true
                bumpSecretRevision()

                val commitId = newCommitToken()
                val intent = linkedMapOf(
                    KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID to oldSecretCommitId,
                    KEY_ZOTERO_IDENTITY_PENDING_USER_ID to normUserId,
                    KEY_ZOTERO_IDENTITY_PENDING_USERNAME to normUsername,
                    KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY to readOnlyVerified.toString(),
                    KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY to (oldApiKey != null).toString(),
                    KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID to commitId,
                    KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY to commitId
                )
                val intentWritten = writeGeneralDurably(GeneralPrefsWrite(strings = intent))
                if (!intentWritten) {
                    val cleanupOk = restoreZoteroPendingFields(priorPending)
                    zoteroIdentityRecoveryRequiredFlag = if (!cleanupOk) {
                        true
                    } else {
                        priorRecovery || !priorHealthy || priorPendingPresent
                    }
                    emit = true
                    return@synchronized if (zoteroIdentityRecoveryRequiredFlag) {
                        ZoteroIdentityCommitOutcome.RECOVERY_REQUIRED
                    } else {
                        ZoteroIdentityCommitOutcome.NOT_COMMITTED
                    }
                }

                val batch = SecretWriteBatch(
                    listOf(
                        SecretMutation.PutString(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT, oldApiKey),
                        SecretMutation.PutString(SECRET_ZOTERO_API_KEY, normApiKey),
                        SecretMutation.PutString(SECRET_ZOTERO_IDENTITY_COMMIT_ID, commitId)
                    )
                )
                val secretOutcome = activeSecretStore.writeBatch(batch)
                bumpSecretRevision()
                val restorableRecovery = priorHealthy && !priorRecovery && !priorPendingPresent
                fun finishFailure(cleanupOk: Boolean): ZoteroIdentityCommitOutcome {
                    zoteroIdentityRecoveryRequiredFlag = !(cleanupOk && restorableRecovery)
                    emit = true
                    return if (zoteroIdentityRecoveryRequiredFlag) {
                        ZoteroIdentityCommitOutcome.RECOVERY_REQUIRED
                    } else {
                        ZoteroIdentityCommitOutcome.NOT_COMMITTED
                    }
                }
                val previousRestore: SecretMutation = if (priorPrevious != null) {
                    SecretMutation.PutString(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT, priorPrevious)
                } else {
                    SecretMutation.Remove(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
                }
                when (secretOutcome) {
                    SecretBatchCommitOutcome.PERSISTED -> {
                        val commitGeneral = linkedMapOf<String, String?>(
                            KEY_ZOTERO_USER_ID to normUserId,
                            KEY_ZOTERO_USERNAME to normUsername,
                            KEY_ZOTERO_IDENTITY_COMMIT_ID to commitId,
                            KEY_ZOTERO_IDENTITY_APPLY_PENDING to null
                        )
                        commitGeneral.putAll(clearedZoteroPendingFields())
                        val committed = writeGeneralDurably(
                            GeneralPrefsWrite(
                                strings = commitGeneral,
                                booleans = mapOf(KEY_ZOTERO_READ_ONLY_VERIFIED to readOnlyVerified)
                            )
                        )
                        if (committed) {
                            runCatching {
                                activeSecretStore.removeKeys(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
                            }
                            zoteroIdentityRecoveryRequiredFlag = false
                            bumpSecretRevision()
                            emit = true
                            ZoteroIdentityCommitOutcome.COMMITTED
                        } else {
                            val restoreActive = linkedMapOf<String, String?>(
                                KEY_ZOTERO_USER_ID to oldUserId,
                                KEY_ZOTERO_USERNAME to oldUsername,
                                KEY_ZOTERO_IDENTITY_COMMIT_ID to oldActiveId
                            )
                            restoreActive.putAll(pendingFieldsMap(priorPending))
                            val generalRestored = writeGeneralDurably(
                                GeneralPrefsWrite(
                                    strings = restoreActive,
                                    booleans = mapOf(KEY_ZOTERO_READ_ONLY_VERIFIED to oldReadOnly)
                                )
                            )
                            val secretRestored = try {
                                activeSecretStore.writeBatch(
                                    SecretWriteBatch(
                                        listOf(
                                            SecretMutation.PutString(SECRET_ZOTERO_API_KEY, oldApiKey),
                                            SecretMutation.PutString(SECRET_ZOTERO_IDENTITY_COMMIT_ID, oldSecretCommitId),
                                            previousRestore
                                        )
                                    )
                                ) == SecretBatchCommitOutcome.PERSISTED
                            } catch (e: Exception) {
                                false
                            }
                            val pendingRestored = if (generalRestored) {
                                true
                            } else {
                                restoreZoteroPendingFields(priorPending)
                            }
                            finishFailure(generalRestored && secretRestored && pendingRestored)
                        }
                    }
                    SecretBatchCommitOutcome.NOT_PERSISTED -> {
                        val cleanupOk = restoreZoteroPendingFields(priorPending)
                        finishFailure(cleanupOk)
                    }
                    SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY -> {
                        val secretReverseOk = try {
                            val reverseOutcome = activeSecretStore.writeBatch(
                                SecretWriteBatch(
                                    listOf(
                                        SecretMutation.PutString(SECRET_ZOTERO_API_KEY, oldApiKey),
                                        SecretMutation.PutString(SECRET_ZOTERO_IDENTITY_COMMIT_ID, oldSecretCommitId),
                                        previousRestore
                                    )
                                )
                            )
                            reverseOutcome == SecretBatchCommitOutcome.PERSISTED ||
                                reverseOutcome == SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY
                        } catch (e: Exception) {
                            false
                        }
                        val pendingRestoreOk = restoreZoteroPendingFields(priorPending)
                        finishFailure(secretReverseOk && pendingRestoreOk)
                    }
                    SecretBatchCommitOutcome.STORAGE_DEGRADED -> {
                        restoreZoteroPendingFields(priorPending)
                        zoteroIdentityRecoveryRequiredFlag = true
                        emit = true
                        ZoteroIdentityCommitOutcome.RECOVERY_REQUIRED
                    }
                    SecretBatchCommitOutcome.PARTIAL_UNKNOWN -> {
                        val secretRestoreOk = try {
                            activeSecretStore.writeBatch(
                                SecretWriteBatch(
                                    listOf(
                                        SecretMutation.PutString(SECRET_ZOTERO_API_KEY, oldApiKey),
                                        SecretMutation.PutString(SECRET_ZOTERO_IDENTITY_COMMIT_ID, oldSecretCommitId),
                                        previousRestore
                                    )
                                )
                            ) == SecretBatchCommitOutcome.PERSISTED
                        } catch (e: Exception) {
                            false
                        }
                        val pendingRestoreOk = restoreZoteroPendingFields(priorPending)
                        finishFailure(secretRestoreOk && pendingRestoreOk)
                    }
                }
            } finally {
                if (inProgressSet) {
                    zoteroIdentityCommitInProgressFlag = false
                    bumpSecretRevision()
                    emit = true
                }
            }
        }
        if (emit) emitSnapshot()
        return result
    }

    private fun reconcileStartupCommitsLocked() {
        val odApply = readGeneralControl(KEY_ONEDRIVE_SESSION_APPLY_PENDING)
        if (!odApply.ok || odApply.value != null) {
            oneDriveSessionQuarantinedFlag = true
        } else {
            reconcileOneDriveCommitMarkerLocked()
        }
        val zApply = readGeneralControl(KEY_ZOTERO_IDENTITY_APPLY_PENDING)
        if (!zApply.ok || zApply.value != null) {
            zoteroIdentityRecoveryRequiredFlag = true
        } else {
            reconcileZoteroIdentityLocked()
        }
    }

    private fun readbackEmpty(sessionKeys: Array<String>): Boolean {
        val longKeys = setOf(
            SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT,
            SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT
        )
        val stringKeys = sessionKeys.filter { it !in longKeys }.toSet()
        val read = readBatchForSummary(
            SecretBatchRequest(stringKeys = stringKeys, longKeys = longKeys)
        )
        if (!read.complete) return false
        return read.result.values.all { (key, value) ->
            when (value) {
                is SecretBatchValue.Text -> value.value == null
                is SecretBatchValue.Number -> key in longKeys && value.value == 0L
            }
        }
    }

    private fun reconcileOneDriveCommitMarkerLocked() {
        val marker = readGeneralControl(KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
        if (!marker.ok) {
            oneDriveSessionQuarantinedFlag = true
            return
        }
        if (marker.value == null) return
        if (secretReadHealth() == SecretReadHealth.UNKNOWN || initFailure != null) {
            oneDriveSessionQuarantinedFlag = true
            return
        }
        val read = readBatchForSummary(RECONCILE_ONEDRIVE_SESSION_BATCH)
        if (!read.complete || hasDegradedSecretFallback || hasParkedSecretWrites) {
            oneDriveSessionQuarantinedFlag = true
            return
        }
        val batch = read.result
        val commitIdRaw = batch.text(SECRET_ONEDRIVE_SESSION_COMMIT_ID)
        val legacy = readGeneralControl(KEY_ONEDRIVE_SCOPE_STATUS)
        val applyPending = readGeneralControl(KEY_ONEDRIVE_SESSION_APPLY_PENDING)
        if (commitIdRaw == marker.value) {
            val cleanup = linkedMapOf<String, String?>(
                KEY_ONEDRIVE_SESSION_COMMIT_PENDING to null
            )
            if (!legacy.ok || legacy.value != null) cleanup[KEY_ONEDRIVE_SCOPE_STATUS] = null
            if (!applyPending.ok || applyPending.value != null) {
                cleanup[KEY_ONEDRIVE_SESSION_APPLY_PENDING] = null
            }
            writeGeneralDurably(GeneralPrefsWrite(strings = cleanup))
            oneDriveSessionQuarantinedFlag = false
            return
        }
        val access = batch.text(SECRET_ONEDRIVE_ACCESS_TOKEN)
        val refresh = batch.text(SECRET_ONEDRIVE_REFRESH_TOKEN)
        val email = batch.text(SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        val displayName = batch.text(SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME)
        val expires = batch.number(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT)
        val scopeRaw = batch.text(SECRET_ONEDRIVE_SCOPE_STATUS)
        val materialAbsent = access.isNullOrBlank() && refresh.isNullOrBlank() &&
            email.isNullOrBlank() && displayName.isNullOrBlank() && expires == 0L
        val metadataResidue = commitIdRaw != null || scopeRaw != null
        if (materialAbsent && !metadataResidue) {
            val cleanup = linkedMapOf<String, String?>(
                KEY_ONEDRIVE_SESSION_COMMIT_PENDING to null
            )
            if (!applyPending.ok || applyPending.value != null) {
                cleanup[KEY_ONEDRIVE_SESSION_APPLY_PENDING] = null
            }
            val ok = writeGeneralDurably(GeneralPrefsWrite(strings = cleanup))
            oneDriveSessionQuarantinedFlag = !ok
            return
        }
        val sessionKeys = arrayOf(
            SECRET_ONEDRIVE_ACCESS_TOKEN,
            SECRET_ONEDRIVE_REFRESH_TOKEN,
            SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT,
            SECRET_ONEDRIVE_PKCE_VERIFIER,
            SECRET_ONEDRIVE_OAUTH_STATE,
            SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT,
            SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
            SECRET_ONEDRIVE_SCOPE_STATUS,
            SECRET_ONEDRIVE_SESSION_COMMIT_ID
        )
        val removed = runCatching { activeSecretStore.removeKeys(*sessionKeys) }
        val secretCleanupOk = removed.isSuccess &&
            initFailure == null &&
            !hasParkedSecretWrites &&
            !hasDegradedSecretFallback &&
            readbackEmpty(sessionKeys)
        if (!secretCleanupOk) {
            oneDriveSessionQuarantinedFlag = true
            return
        }
        bumpSecretRevision()
        val cleared = writeGeneralDurably(
            GeneralPrefsWrite(
                strings = linkedMapOf(
                    KEY_ONEDRIVE_SESSION_COMMIT_PENDING to null,
                    KEY_ONEDRIVE_ISSUED_CLIENT_ID to null,
                    KEY_ONEDRIVE_ACCOUNT_EMAIL to null,
                    KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME to null,
                    KEY_ONEDRIVE_SCOPE_STATUS to null,
                    KEY_ONEDRIVE_SESSION_APPLY_PENDING to null
                )
            )
        )
        oneDriveSessionQuarantinedFlag = !cleared
    }

    private fun reconcileZoteroIdentityLocked() {
        val pending = readZoteroPendingSnapshot()
        if (!pending.ok) {
            zoteroIdentityRecoveryRequiredFlag = true
            return
        }
        if (pending.present) {
            if (!pending.complete) {
                zoteroIdentityRecoveryRequiredFlag = true
                return
            }
            if (initFailure != null) {
                zoteroIdentityRecoveryRequiredFlag = true
                return
            }
            val secretRead = readBatchForSummary(ZOTERO_RECONCILE_SECRET_BATCH)
            if (!secretRead.complete || hasDegradedSecretFallback || hasParkedSecretWrites) {
                zoteroIdentityRecoveryRequiredFlag = true
                return
            }
            val apiKey = secretRead.result.text(SECRET_ZOTERO_API_KEY)
            val previousKey = secretRead.result.text(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
            val secretCommitId = secretRead.result.text(SECRET_ZOTERO_IDENTITY_COMMIT_ID)
            if (secretCommitId == pending.commitId && !apiKey.isNullOrBlank()) {
                val promote = linkedMapOf<String, String?>(
                    KEY_ZOTERO_USER_ID to pending.userId,
                    KEY_ZOTERO_USERNAME to pending.username,
                    KEY_ZOTERO_IDENTITY_COMMIT_ID to pending.commitId,
                    KEY_ZOTERO_IDENTITY_APPLY_PENDING to null
                )
                promote.putAll(clearedZoteroPendingFields())
                val promoted = writeGeneralDurably(
                    GeneralPrefsWrite(
                        strings = promote,
                        booleans = mapOf(KEY_ZOTERO_READ_ONLY_VERIFIED to (pending.readOnly == "true"))
                    )
                )
                if (promoted) {
                    runCatching { activeSecretStore.removeKeys(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT) }
                    zoteroIdentityRecoveryRequiredFlag = false
                } else {
                    zoteroIdentityRecoveryRequiredFlag = true
                }
                return
            }
            if (pending.hadPreviousKey == "true") {
                if (previousKey == null) {
                    zoteroIdentityRecoveryRequiredFlag = true
                    return
                }
                val restoreOutcome = try {
                    activeSecretStore.writeBatch(
                        SecretWriteBatch(
                            listOf(
                                SecretMutation.PutString(SECRET_ZOTERO_API_KEY, previousKey),
                                SecretMutation.PutString(SECRET_ZOTERO_IDENTITY_COMMIT_ID, pending.oldCommitId),
                                SecretMutation.Remove(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
                            )
                        )
                    )
                } catch (e: Exception) {
                    null
                }
                if (restoreOutcome == SecretBatchCommitOutcome.PERSISTED &&
                    writeGeneralDurably(GeneralPrefsWrite(strings = clearedZoteroPendingFields()))
                ) {
                    zoteroIdentityRecoveryRequiredFlag = false
                } else {
                    zoteroIdentityRecoveryRequiredFlag = true
                }
                return
            }
            val activeIdRead = readGeneralControl(KEY_ZOTERO_IDENTITY_COMMIT_ID)
            val currentActiveId = activeIdRead.value
            val gateOk = activeIdRead.ok &&
                pending.oldCommitId == null &&
                currentActiveId == null &&
                (secretCommitId == null || secretCommitId == pending.commitId)
            if (!gateOk) {
                zoteroIdentityRecoveryRequiredFlag = true
                return
            }
            val clearOutcome = try {
                activeSecretStore.writeBatch(
                    SecretWriteBatch(
                        listOf(
                            SecretMutation.PutString(SECRET_ZOTERO_API_KEY, null),
                            SecretMutation.PutString(SECRET_ZOTERO_IDENTITY_COMMIT_ID, null),
                            SecretMutation.Remove(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
                        )
                    )
                )
            } catch (e: Exception) {
                null
            }
            if (clearOutcome == SecretBatchCommitOutcome.PERSISTED &&
                writeGeneralDurably(GeneralPrefsWrite(strings = clearedZoteroPendingFields()))
            ) {
                zoteroIdentityRecoveryRequiredFlag = false
            } else {
                zoteroIdentityRecoveryRequiredFlag = true
            }
            return
        }
        val activeIdRead = readGeneralControl(KEY_ZOTERO_IDENTITY_COMMIT_ID)
        if (!activeIdRead.ok) {
            zoteroIdentityRecoveryRequiredFlag = true
            return
        }
        val currentActiveId = activeIdRead.value ?: return
        if (initFailure != null) {
            zoteroIdentityRecoveryRequiredFlag = true
            return
        }
        val secretRead = readBatchForSummary(ZOTERO_RECONCILE_SECRET_BATCH)
        if (!secretRead.complete || hasDegradedSecretFallback || hasParkedSecretWrites) {
            zoteroIdentityRecoveryRequiredFlag = true
            return
        }
        val apiKey = secretRead.result.text(SECRET_ZOTERO_API_KEY)
        val secretCommitId = secretRead.result.text(SECRET_ZOTERO_IDENTITY_COMMIT_ID)
        val previousKey = secretRead.result.text(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT)
        if (secretCommitId == currentActiveId && !apiKey.isNullOrBlank()) {
            if (previousKey != null) {
                runCatching { activeSecretStore.removeKeys(SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT) }
            }
            zoteroIdentityRecoveryRequiredFlag = false
        } else {
            zoteroIdentityRecoveryRequiredFlag = true
        }
    }

    private fun reconcileLegacyScopeMigrationLocked(read: SnapshotBatchRead) {
        if (!read.complete || oneDriveSessionQuarantined) return
        val odApply = readGeneralControl(KEY_ONEDRIVE_SESSION_APPLY_PENDING)
        if (!odApply.ok || odApply.value != null) return
        val marker = readGeneralControl(KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
        if (!marker.ok || marker.value != null) return
        val scopeRaw = read.result.text(SECRET_ONEDRIVE_SCOPE_STATUS)
        val commitIdRaw = read.result.text(SECRET_ONEDRIVE_SESSION_COMMIT_ID)
        if (scopeRaw == null || commitIdRaw != null) return
        val prevLegacy = runCatching { generalStore.getString(KEY_ONEDRIVE_SCOPE_STATUS) }.getOrNull()
        val legacyWritten = writeGeneralDurably(
            GeneralPrefsWrite(strings = mapOf(KEY_ONEDRIVE_SCOPE_STATUS to scopeRaw))
        )
        if (!legacyWritten) {
            writeGeneralDurably(GeneralPrefsWrite(strings = mapOf(KEY_ONEDRIVE_SCOPE_STATUS to prevLegacy)))
            oneDriveSessionQuarantinedFlag = true
            return
        }
        val removed = runCatching { activeSecretStore.removeKeys(SECRET_ONEDRIVE_SCOPE_STATUS) }
        val verified = if (removed.isSuccess) {
            runCatching { activeSecretStore.getString(SECRET_ONEDRIVE_SCOPE_STATUS) }
        } else {
            null
        }
        val migrated = removed.isSuccess &&
            !hasParkedSecretWrites &&
            verified != null &&
            verified.isSuccess &&
            verified.getOrNull() == null
        if (migrated) {
            bumpSecretRevision()
        } else {
            writeGeneralDurably(GeneralPrefsWrite(strings = mapOf(KEY_ONEDRIVE_SCOPE_STATUS to prevLegacy)))
            oneDriveSessionQuarantinedFlag = true
        }
    }

    internal fun clearOneDriveScopeForRollback() {
        synchronized(secretStateLock) {
            activeSecretStore.removeKeys(SECRET_ONEDRIVE_SCOPE_STATUS)
        }
        writeGeneralDurably(GeneralPrefsWrite(strings = mapOf(KEY_ONEDRIVE_SCOPE_STATUS to null)))
        bumpSecretRevision()
    }

    internal fun restoreOneDriveScopeForRollback(status: OneDriveScopeStatus, legacyFormat: Boolean): Boolean {
        return if (legacyFormat) {
            val legacyWritten = writeGeneralDurably(
                GeneralPrefsWrite(strings = mapOf(KEY_ONEDRIVE_SCOPE_STATUS to status.persistedValue))
            )
            synchronized(secretStateLock) {
                runCatching { activeSecretStore.removeKeys(SECRET_ONEDRIVE_SCOPE_STATUS) }
            }
            if (legacyWritten) {
                bumpSecretRevision()
                emitSnapshot()
            }
            legacyWritten
        } else {
            oneDriveScopeStatus = status
            true
        }
    }

    private fun migrateLegacyAccountEmail() {
        val legacy = generalStore.getString(KEY_ONEDRIVE_ACCOUNT_EMAIL) ?: return
        if (activeSecretStore.getString(SECRET_ONEDRIVE_ACCOUNT_EMAIL).isNullOrBlank()) {
            mutateSecrets {
                activeSecretStore.putString(
                    SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                    legacy.trim().ifEmpty { null }
                )
            }
        }
        generalStore.removeKeys(KEY_ONEDRIVE_ACCOUNT_EMAIL)
    }

    private fun migrateLegacyAccountDisplayName() {
        val legacy = generalStore.getString(KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME) ?: return
        if (activeSecretStore.getString(SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME).isNullOrBlank()) {
            mutateSecrets {
                activeSecretStore.putString(
                    SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                    legacy.trim().ifEmpty { null }
                )
            }
        }
        generalStore.removeKeys(KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME)
    }

    private fun decodeKeySet(raw: String?): Set<String> =
        raw?.split('\n')
            ?.asSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()

    /** Null when empty so the preference key disappears instead of storing `""`. */
    private fun encodeKeySet(keys: Set<String>): String? =
        keys.asSequence()
            .filter { it.isNotBlank() }
            .sorted()
            .joinToString("\n")
            .ifEmpty { null }

    private fun decodeFailureCounts(raw: String?): Map<String, Int> =
        raw?.lineSequence()
            ?.mapNotNull { line ->
                val separator = line.lastIndexOf('=')
                if (separator <= 0) return@mapNotNull null
                val key = line.substring(0, separator).trim()
                val count = line.substring(separator + 1).trim().toIntOrNull()
                if (key.isEmpty() || count == null || count <= 0) null else key to count
            }
            ?.toMap()
            .orEmpty()

    private fun encodeFailureCounts(counts: Map<String, Int>): String? =
        counts.asSequence()
            .filter { (key, count) -> key.isNotBlank() && count > 0 }
            .sortedBy { it.key }
            .joinToString("\n") { (key, count) -> "$key=$count" }
            .ifEmpty { null }

    private inline fun <T> mutateSecrets(block: () -> T): T = synchronized(secretStateLock) {
        try {
            block()
        } finally {
            secretRevisionCounter.incrementAndGet()
        }
    }

    private fun readSecretBatchLocked(request: SecretBatchRequest): SecretBatchResult {
        val reader = activeSecretStore as? BatchSecretReader
        if (reader != null) return reader.readBatch(request)
        val values = LinkedHashMap<String, SecretBatchValue>(
            request.stringKeys.size + request.longKeys.size
        )
        request.stringKeys.forEach { key ->
            values[key] = SecretBatchValue.Text(activeSecretStore.getString(key))
        }
        request.longKeys.forEach { key ->
            values[key] = SecretBatchValue.Number(
                activeSecretStore.getLong(key, request.longDefaults[key] ?: 0L)
            )
        }
        return SecretBatchResult(values)
    }

    /**
     * A batch read under [secretStateLock]. Production code no longer calls it: the crash
     * sanitizer reads through the resilient store's quiet read from [diagnosticsSecretValues],
     * and this method stays as the seam that pins the secretStateLock -> resilient monitor order
     * in tests.
     */
    internal fun readSecretBatch(request: SecretBatchRequest): SecretBatchResult =
        synchronized(secretStateLock) { readSecretBatchLocked(request) }

    private fun SecretBatchResult.text(key: String): String? =
        (values[key] as? SecretBatchValue.Text)?.value

    private fun SecretBatchResult.number(key: String): Long =
        (values[key] as? SecretBatchValue.Number)?.value ?: 0L

    /**
     * Derived startup seed for [OneDriveAuthManager]. Reuses the startup snapshot while no
     * secret changed; after any secret mutation the revision moved and one fresh batch read
     * rebuilds it. An incomplete read is returned as a `complete = false` placeholder and is never
     * cached, so the next call reads again; only a complete seed is cached, stamped with the
     * revision captured before its read. The return value contains no raw credential material.
     */
    internal fun oneDriveStartupSeedIfCurrent(): OneDriveStartupSeed {
        var publishRecoverySummary = false
        val seed = synchronized(secretStateLock) {
            val beforeRevision = secretRevisionCounter.get()
            cachedStartupSeed?.let { cached ->
                if (cached.complete && cached.credentialRevision == beforeRevision) {
                    return@synchronized cached
                }
            }
            val recoveringFromIncompleteInitialRead = cachedStartupSeed == null
            val read = readSnapshotBatchLocked()
            // A seed is only ever paired with the revision captured BEFORE its read. A downgrade
            // callback (onSecretStoreDowngraded) can run on this or another thread during the read
            // and bump the revision without taking secretStateLock; stamping the read-after revision
            // would let a pre-downgrade signed-in snapshot pass the currentStartupSeed() guard.
            val rebuilt = buildOneDriveStartupSeed(beforeRevision, read.result, read.complete)
            if (read.complete) {
                cachedStartupSeed = rebuilt
                // One-shot bounded self-heal after an incomplete initial read: publish the complete
                // summary from this same batch read so settingsFlow/gates recover without waiting
                // for an unrelated preference write. Skip when a concurrent downgrade already moved
                // the revision (that callback published its own fallback summary).
                if (recoveringFromIncompleteInitialRead &&
                    secretRevisionCounter.get() == beforeRevision
                ) {
                    storeSecretSummary(buildSecretSnapshotSummary(beforeRevision, read.result))
                    publishRecoverySummary = true
                }
            }
            rebuilt
        }
        if (publishRecoverySummary) {
            // Outside secretStateLock: emitSnapshot() reads generalStore. The summary stored above
            // makes currentSecretSummary() take its fast path (no extra secret-store batch read).
            // A publication failure must never turn a successful seed read into a throw: catch
            // RuntimeException only (Error still propagates); settingsFlow catches up later.
            try {
                publishSnapshotAfterBookkeeping()
            } catch (_: RuntimeException) {
                // Best-effort publish; the seed read and its cache already succeeded.
            }
        }
        return seed
    }

    private fun buildOneDriveStartupSeed(
        revision: Long,
        batch: SecretBatchResult,
        complete: Boolean
    ): OneDriveStartupSeed {
        val access = batch.text(SECRET_ONEDRIVE_ACCESS_TOKEN)
        val refresh = batch.text(SECRET_ONEDRIVE_REFRESH_TOKEN)
        val email = batch.text(SECRET_ONEDRIVE_ACCOUNT_EMAIL)
        val displayName = batch.text(SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME)
        val pkce = batch.text(SECRET_ONEDRIVE_PKCE_VERIFIER)
        val oauthState = batch.text(SECRET_ONEDRIVE_OAUTH_STATE)
        val oauthStateCreatedAt = batch.number(SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT)
        val hasAccess = !access.isNullOrBlank()
        val hasRefresh = !refresh.isNullOrBlank()
        val hasTokens = hasAccess || hasRefresh
        val scope = startupScopeStatus(batch)
        // A seed stamped with an older revision (a downgrade raced this read) can never pass
        // OneDriveAuthManager.currentStartupSeed(): keep its pre-downgrade account snapshot for the
        // in-memory seed only, while every current/published seed of an untrusted store signs out.
        val account = if (secretsUntrustedForPublishedAccount() && secretRevisionCounter.get() == revision) {
            OneDriveAccountInfo(isSignedIn = false)
        } else {
            OneDriveAccountInfo(
                isSignedIn = hasTokens,
                displayName = if (hasTokens) displayName else null,
                email = if (hasTokens) email else null,
                expiresAtMillis = if (hasTokens) batch.number(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT) else 0L
            )
        }
        return OneDriveStartupSeed(
            credentialRevision = revision,
            hasAccessToken = hasAccess,
            hasRefreshToken = hasRefresh,
            hasAnySessionMaterial = hasTokens ||
                !displayName.isNullOrBlank() ||
                !email.isNullOrBlank() ||
                !pkce.isNullOrBlank() ||
                !oauthState.isNullOrBlank() ||
                oauthStateCreatedAt > 0L,
            account = account,
            complete = complete,
            oneDriveScopeStatus = scope
        )
    }

    private fun startupScopeStatus(batch: SecretBatchResult): OneDriveScopeStatus {
        if (oneDriveSessionQuarantined || hasDegradedSecretFallback) {
            return OneDriveScopeStatus.UNVERIFIED
        }
        val scopeRaw = batch.text(SECRET_ONEDRIVE_SCOPE_STATUS)
        if (scopeRaw != null) return OneDriveScopeStatus.fromPersisted(scopeRaw)
        return OneDriveScopeStatus.fromPersisted(
            runCatching { generalStore.getString(KEY_ONEDRIVE_SCOPE_STATUS) }.getOrNull()
        )
    }

    private fun buildSecretSnapshotSummary(
        revision: Long,
        batch: SecretBatchResult
    ): SecretSnapshotSummary {
        val apiKey = batch.text(SECRET_ZOTERO_API_KEY)
        val quarantined = oneDriveSessionQuarantined
        val accountUntrusted = secretsUntrustedForPublishedAccount()
        val zoteroMasked = zoteroIdentityCommitInProgress || zoteroIdentityRecoveryRequired
        val maskedKey = when {
            zoteroMasked -> ""
            apiKey.isNullOrEmpty() -> ""
            apiKey.length <= 4 -> "••••"
            else -> "••••••${apiKey.takeLast(4)}"
        }
        val access = batch.text(SECRET_ONEDRIVE_ACCESS_TOKEN)
        val refresh = batch.text(SECRET_ONEDRIVE_REFRESH_TOKEN)
        return SecretSnapshotSummary(
            credentialRevision = revision,
            hasZoteroApiKey = !zoteroMasked && !apiKey.isNullOrBlank(),
            maskedZoteroApiKey = maskedKey,
            hasOneDriveToken = if (accountUntrusted) false else (!access.isNullOrBlank() || !refresh.isNullOrBlank()),
            oneDriveAccountEmail = if (accountUntrusted) null else batch.text(SECRET_ONEDRIVE_ACCOUNT_EMAIL),
            oneDriveAccountDisplayName = if (accountUntrusted) null else batch.text(SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME),
            // Read activeSecretStore directly to avoid a forward property-initializer reference.
            isHardwareBackedKeystore = activeSecretStore.isInsideSecureHardware,
            isStrongBoxBackedKeystore = activeSecretStore.isStrongBoxBacked,
            oneDriveScopeStatus = startupScopeStatus(batch),
            oneDriveSessionQuarantined = quarantined,
            zoteroIdentityMasked = zoteroMasked
        )
    }

    private fun readSnapshot(summary: SecretSnapshotSummary): AppSettingsSnapshot {
        // The summary carries the secret-derived fields and cached hardware placement. Storage
        // availability and error text are read live: they are lock-free/volatile and must follow
        // transient failures and container notes without another container read.
        return AppSettingsSnapshot(
            zoteroUserId = zoteroUserId,
            zoteroUsername = zoteroUsername,
            hasZoteroApiKey = summary.hasZoteroApiKey,
            maskedZoteroApiKey = summary.maskedZoteroApiKey,
            zoteroReadOnlyVerified = zoteroReadOnlyVerified,
            oneDriveClientId = oneDriveClientId,
            oneDriveBasePath = oneDriveBasePath,
            localStorageMirrorPath = localStorageMirrorPath,
            oneDriveAccountEmail = summary.oneDriveAccountEmail,
            oneDriveAccountDisplayName = summary.oneDriveAccountDisplayName,
            hasOneDriveToken = summary.hasOneDriveToken,
            cacheLimitBytes = cacheLimitBytes,
            showAutoTags = showAutoTags,
            pdfNightInvert = pdfNightInvert,
            isSecureStorageAvailable = isSecureStorageAvailable,
            isHardwareBackedKeystore = summary.isHardwareBackedKeystore,
            secureStorageError = secureStorageError,
            oneDriveScopeStatus = summary.oneDriveScopeStatus,
            isStrongBoxBackedKeystore = summary.isStrongBoxBackedKeystore,
            themeMode = themeMode,
            autoSyncEnabled = autoSyncEnabled,
            translationPdfFormatPreference = translationPdfFormatPreference,
            pdfPaperTint = pdfPaperTint,
            pdfKeepScreenOn = pdfKeepScreenOn,
            pdfSmartFitEnabled = pdfSmartFitEnabled,
            pdfLastLightPaperTint = rememberedLastLightPaperTint()
        )
    }

    private data class StoreInitResult(
        val secretStore: SecretStore,
        val generalStore: GeneralPrefsStore,
        val error: String?,
        /** Why this launch could not open the encrypted store, when it could not. */
        val initFailure: StoreInitFailure? = null
    )

    /**
     * A launch that could not open the encrypted store or finish migrating the legacy container.
     * Its text is built each time it is read: whether the container on disk was made unreadable can
     * still change while the app runs (a sign-out or a clear-all retries the destruction), and the
     * note has to follow.
     */
    internal data class StoreInitFailure(
        /**
         * The launch stayed off the disk because a recorded container destruction did not finish;
         * null when the Keystore init or a pending migration is the reason.
         */
        val pendingWipe: PendingWipe?,
        /** Exception type the Keystore init failed with; null when [pendingWipe] is the reason. */
        val errorType: String?,
        /**
         * True when the legacy container could not be migrated and may still hold saved
         * credentials; the launch stayed in memory without opening the new store.
         */
        val migrationPending: Boolean = false
    )

    /** Why a recorded container destruction kept a launch off the disk, see [PendingContainerWipe]. */
    internal enum class PendingWipe {
        /** The container can still be read: opening it would read back the credential that was deleted. */
        CONTAINER_STILL_READABLE,

        /**
         * Nothing can be read back any more, but the disk refused to drop the record. Opening a
         * container now would put new credentials where the launch that finds the record deletes
         * them.
         */
        RECORD_STUCK
    }

    companion object {
        private const val TAG = "AppPreferences"
        const val SECRET_PREFS_NAME = "zotero_od_secure_secrets"
        const val GENERAL_PREFS_NAME = "zotero_od_general_prefs"

        const val DEFAULT_ONEDRIVE_BASE_PATH = "Zotero/storage"
        const val DEFAULT_CACHE_LIMIT_BYTES = 2L * 1024L * 1024L * 1024L // 2 GB
        const val MIN_CACHE_LIMIT_BYTES = 100L * 1024L * 1024L // 100 MB
        const val DEFAULT_SHOW_AUTO_TAGS = false
        const val DEFAULT_PDF_NIGHT_INVERT = false

        internal const val SECRET_ZOTERO_API_KEY = "zotero_api_key"
        internal const val SECRET_ONEDRIVE_ACCESS_TOKEN = "onedrive_access_token"
        internal const val SECRET_ONEDRIVE_REFRESH_TOKEN = "onedrive_refresh_token"
        internal const val SECRET_ONEDRIVE_TOKEN_EXPIRES_AT = "onedrive_token_expires_at"
        internal const val SECRET_ONEDRIVE_PKCE_VERIFIER = "onedrive_pkce_verifier"
        internal const val SECRET_ONEDRIVE_OAUTH_STATE = "onedrive_oauth_state"
        internal const val SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT = "onedrive_oauth_state_created_at"
        internal const val SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT = "onedrive_sign_in_attempt_at"
        internal const val SECRET_ONEDRIVE_ACCOUNT_EMAIL = "onedrive_account_email"
        internal const val SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME = "onedrive_account_display_name"
        internal const val SECRET_ONEDRIVE_SCOPE_STATUS = "onedrive_scope_status"
        internal const val SECRET_ONEDRIVE_SESSION_COMMIT_ID = "onedrive_session_commit_id"
        internal const val SECRET_ZOTERO_IDENTITY_COMMIT_ID = "zotero_identity_commit_id"
        internal const val SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT = "zotero_api_key_previous_commit"

        /**
         * Exhaustive list of secret keys used by [clearAllSecrets]. The blanket store wipe also
         * removes unknown keys, but every new secret must be added here so the explicit deletion
         * step stays auditable and a regression is caught during review.
         */
        internal val ALL_SECRET_KEYS = arrayOf(
            SECRET_ZOTERO_API_KEY,
            SECRET_ONEDRIVE_ACCESS_TOKEN,
            SECRET_ONEDRIVE_REFRESH_TOKEN,
            SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT,
            SECRET_ONEDRIVE_PKCE_VERIFIER,
            SECRET_ONEDRIVE_OAUTH_STATE,
            SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT,
            SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
            SECRET_ONEDRIVE_SCOPE_STATUS,
            SECRET_ONEDRIVE_SESSION_COMMIT_ID,
            SECRET_ZOTERO_IDENTITY_COMMIT_ID,
            SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT
        )

        /**
         * Secret keys the legacy `EncryptedSharedPreferences` container may still hold. The
         * legacy reader only reads these, so new-format keys never change the migrated count.
         */
        internal val LEGACY_SECRET_KEYS = arrayOf(
            SECRET_ZOTERO_API_KEY,
            SECRET_ONEDRIVE_ACCESS_TOKEN,
            SECRET_ONEDRIVE_REFRESH_TOKEN,
            SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT,
            SECRET_ONEDRIVE_PKCE_VERIFIER,
            SECRET_ONEDRIVE_OAUTH_STATE,
            SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT,
            SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
        )

        /**
         * Secret keys whose parked removal means the old OneDrive session could come back: the
         * tokens and account identity, the same four the user's own sign-out removes as
         * credentials. Expiry, PKCE and the sign-in attempt timestamp are bookkeeping.
         */
        internal val ONEDRIVE_SESSION_SECRET_KEYS = setOf(
            SECRET_ONEDRIVE_ACCESS_TOKEN,
            SECRET_ONEDRIVE_REFRESH_TOKEN,
            SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
        )

        internal val ONEDRIVE_SESSION_GUARD_KEYS: Set<String> =
            ONEDRIVE_SESSION_SECRET_KEYS + SECRET_ONEDRIVE_SCOPE_STATUS

        private val ONEDRIVE_MATERIAL_SECRET_BATCH = SecretBatchRequest(
            stringKeys = setOf(
                SECRET_ONEDRIVE_ACCESS_TOKEN,
                SECRET_ONEDRIVE_REFRESH_TOKEN,
                SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                SECRET_ONEDRIVE_PKCE_VERIFIER,
                SECRET_ONEDRIVE_OAUTH_STATE
            ),
            longKeys = setOf(
                SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
                SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT,
                SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT
            )
        )

        private val RECONCILE_ONEDRIVE_SESSION_BATCH = SecretBatchRequest(
            stringKeys = setOf(
                SECRET_ONEDRIVE_ACCESS_TOKEN,
                SECRET_ONEDRIVE_REFRESH_TOKEN,
                SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                SECRET_ONEDRIVE_PKCE_VERIFIER,
                SECRET_ONEDRIVE_OAUTH_STATE,
                SECRET_ONEDRIVE_SCOPE_STATUS,
                SECRET_ONEDRIVE_SESSION_COMMIT_ID
            ),
            longKeys = setOf(
                SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
                SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT,
                SECRET_ONEDRIVE_SIGN_IN_ATTEMPT_AT
            )
        )

        private val ZOTERO_RECONCILE_SECRET_BATCH = SecretBatchRequest(
            stringKeys = setOf(
                SECRET_ZOTERO_API_KEY,
                SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT,
                SECRET_ZOTERO_IDENTITY_COMMIT_ID
            )
        )

        internal val STARTUP_SECRET_BATCH = SecretBatchRequest(
            stringKeys = setOf(
                SECRET_ZOTERO_API_KEY,
                SECRET_ONEDRIVE_ACCESS_TOKEN,
                SECRET_ONEDRIVE_REFRESH_TOKEN,
                SECRET_ONEDRIVE_PKCE_VERIFIER,
                SECRET_ONEDRIVE_OAUTH_STATE,
                SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                SECRET_ONEDRIVE_SCOPE_STATUS,
                SECRET_ONEDRIVE_SESSION_COMMIT_ID
            ),
            longKeys = setOf(
                SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
                SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT
            )
        )

        internal val DIAGNOSTICS_SECRET_BATCH = SecretBatchRequest(
            stringKeys = setOf(
                SECRET_ZOTERO_API_KEY,
                SECRET_ONEDRIVE_ACCESS_TOKEN,
                SECRET_ONEDRIVE_REFRESH_TOKEN,
                SECRET_ONEDRIVE_PKCE_VERIFIER,
                SECRET_ONEDRIVE_OAUTH_STATE,
                SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                SECRET_ZOTERO_API_KEY_PREVIOUS_COMMIT
            )
        )

        internal val IMPORT_CREDENTIAL_SNAPSHOT_BATCH = SecretBatchRequest(
            stringKeys = setOf(
                SECRET_ZOTERO_API_KEY,
                SECRET_ONEDRIVE_ACCESS_TOKEN,
                SECRET_ONEDRIVE_REFRESH_TOKEN,
                SECRET_ONEDRIVE_ACCOUNT_EMAIL,
                SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
                SECRET_ONEDRIVE_SCOPE_STATUS,
                SECRET_ONEDRIVE_SESSION_COMMIT_ID,
                SECRET_ZOTERO_IDENTITY_COMMIT_ID
            ),
            longKeys = setOf(SECRET_ONEDRIVE_TOKEN_EXPIRES_AT)
        )

        internal const val KEY_ZOTERO_USER_ID = "zotero_user_id"
        internal const val KEY_ZOTERO_USERNAME = "zotero_username"
        internal const val KEY_ZOTERO_READ_ONLY_VERIFIED = "zotero_read_only_verified"
        internal const val KEY_ZOTERO_IDENTITY_COMMIT_ID = "zotero_identity_commit_id"
        internal const val KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID = "zotero_identity_pending_commit_id"
        internal const val KEY_ZOTERO_IDENTITY_PENDING_OLD_COMMIT_ID = "zotero_identity_pending_old_commit_id"
        internal const val KEY_ZOTERO_IDENTITY_PENDING_USER_ID = "zotero_identity_pending_user_id"
        internal const val KEY_ZOTERO_IDENTITY_PENDING_USERNAME = "zotero_identity_pending_username"
        internal const val KEY_ZOTERO_IDENTITY_PENDING_READ_ONLY = "zotero_identity_pending_read_only"
        internal const val KEY_ZOTERO_IDENTITY_PENDING_HAD_PREVIOUS_KEY = "zotero_identity_pending_had_previous_key"
        internal const val KEY_ZOTERO_IDENTITY_PENDING_INTENT_READY = "zotero_identity_pending_intent_ready"
        internal const val KEY_ZOTERO_IDENTITY_APPLY_PENDING = "zotero_identity_apply_pending"
        internal const val KEY_PARSE_FAILURE_COUNTS = "zotero_parse_failure_counts"
        internal const val KEY_PARSE_FAILURE_APPLIED_THROUGH_VERSION =
            "zotero_parse_failure_applied_through_version"
        internal const val KEY_LAST_SYNC_FAILURE_WAS_FULL_REFETCH = "zotero_last_sync_failure_was_full_refetch"
        internal const val KEY_CACHE_GENERATION = "zotero_cache_generation"
        internal const val KEY_ONEDRIVE_CLIENT_ID = "onedrive_client_id"
        internal const val KEY_ONEDRIVE_ISSUED_CLIENT_ID = "onedrive_issued_client_id"
        internal const val KEY_ONEDRIVE_BASE_PATH = "onedrive_base_path"
        internal const val KEY_ONEDRIVE_SESSION_COMMIT_PENDING = "onedrive_session_commit_pending"
        internal const val KEY_ONEDRIVE_SESSION_APPLY_PENDING = "onedrive_session_apply_pending"
        internal const val KEY_LOCAL_STORAGE_MIRROR_PATH = "local_storage_mirror_path"
        internal const val KEY_ONEDRIVE_ACCOUNT_EMAIL = "onedrive_account_email"
        internal const val KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME = "onedrive_account_display_name"
        internal const val KEY_ONEDRIVE_SCOPE_STATUS = "onedrive_scope_status"
        internal const val KEY_CACHE_LIMIT_BYTES = "cache_limit_bytes"
        internal const val KEY_SHOW_AUTO_TAGS = "show_auto_tags"
        internal const val KEY_ITEM_SORT_ORDER = "item_sort_order"
        internal const val KEY_THEME_MODE = "theme_mode"
        internal const val KEY_FTS_CREATORS_REBUILT_V4 = "fts_creators_rebuilt_v4"
        internal const val KEY_PDF_NIGHT_INVERT = "pdf_night_invert"
        internal const val KEY_PDF_PAPER_TINT = "pdf_paper_tint"
        internal const val KEY_PDF_LAST_LIGHT_PAPER_TINT = "pdf_last_light_paper_tint"
        internal const val KEY_PDF_KEEP_SCREEN_ON = "pdf_keep_screen_on"
        internal const val KEY_PDF_SMART_FIT_ENABLED = "pdf_smart_fit_enabled"
        /** Legacy key left by a removed feature; never read or written except by clear-all. */
        internal const val LEGACY_KEY_SCREEN_PROTECTION_ENABLED = "screen_protection_enabled"
        internal const val KEY_COLLAPSED_COLLECTION_KEYS = "collapsed_collection_keys"
        internal const val KEY_PINNED_COLLECTION_KEYS = "pinned_collection_keys"
        internal const val KEY_AUTO_SYNC_ENABLED = "auto_sync_enabled"
        internal const val KEY_AUTO_SYNC_LAST_ATTEMPT_AT = "auto_sync_last_attempt_at"
        internal const val KEY_AUTO_SYNC_FAILURE_STREAK = "auto_sync_failure_streak"
        internal const val KEY_CONTINUE_READING_SESSION = "continue_reading_session"
        internal const val KEY_CONTINUE_READING_DISMISSAL = "continue_reading_dismissal"
        internal const val KEY_TRANSLATION_PDF_FORMAT_PREFERENCE = "translation_pdf_format_preference"

        /**
         * Factory for JVM unit tests using isolated in-memory stores.
         */
        fun createForTesting(
            secretStore: SecretStore? = null,
            generalStore: GeneralPrefsStore = InMemoryGeneralPrefsStore(),
            strings: AppStrings
        ): AppPreferences = AppPreferences(
            secretStore = secretStore ?: InMemorySecretStore(strings),
            generalStore = generalStore,
            secureStorageError = null
        )

        private fun initStores(
            appContext: Context,
            strings: AppStrings,
            newContainerDestruction: (Context) -> ContainerDestruction = ::destroyProductionSecretContainer
        ): StoreInitResult {
            val generalPrefs = appContext.getSharedPreferences(GENERAL_PREFS_NAME, Context.MODE_PRIVATE)
            val generalStore = SharedPrefsGeneralStore(generalPrefs)
            val noBackupFilesDir = appContext.noBackupFilesDir
            val startup = SecretStoreStartup(
                strings = strings,
                generalStore = generalStore,
                legacyReader = AndroidLegacySecretContainerReader(appContext),
                migrationTarget = KeystoreSecretMigrationTarget(
                    storage = AtomicFileContainerStorage(newSecretContainerFile(noBackupFilesDir)),
                    keyProvider = AndroidKeystoreSecretKeyProvider(appContext, NEW_SECRET_KEY_ALIAS),
                    cipher = AndroidGcmCipher,
                    rollbackGuard = SharedPrefsSecretRollbackGuard(appContext)
                ),
                legacyDestroyer = { destroyLegacySecretContainer(appContext) },
                newDestroyer = { newContainerDestruction(appContext) },
                resetNewContainerFiles = { resetNewSecretContainerFiles(noBackupFilesDir) },
                openNewStore = { openProductionSecretStore(appContext, strings) },
                legacyArtifactsPresent = { legacySecretArtifactsPresent(appContext) }
            )
            val result = startup.start()
            return StoreInitResult(
                secretStore = result.secretStore,
                generalStore = generalStore,
                error = result.error,
                initFailure = result.initFailure
            )
        }
    }
}
