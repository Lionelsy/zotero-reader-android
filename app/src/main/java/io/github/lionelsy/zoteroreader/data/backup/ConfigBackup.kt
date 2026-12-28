package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveClientIdBinding
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.CredentialWriteState
import io.github.lionelsy.zoteroreader.data.prefs.ImportCredentialSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.ParkedDiscardResult
import io.github.lionelsy.zoteroreader.data.prefs.SecretBatchCommitOutcome
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchPolicy
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.theme.PdfPaperTint
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Portable, passphrase-encrypted backup of the credentials and settings that cannot be recovered
 * by syncing. The library itself (items, notes, annotations) lives in Zotero and the PDFs live in
 * OneDrive/local storage, so they are deliberately excluded: they can be re-synced or re-downloaded.
 *
 * The backup contains long-lived secrets (Zotero API Key, OneDrive refresh token). It is therefore
 * never written as plaintext: [ConfigBackupCrypto] uses PBKDF2-HMAC-SHA256 and AES-256-GCM, and the
 * app only writes the ciphertext to a user-selected SAF document.
 *
 * A decrypted payload is still all credentials, so none of the payload classes prints those from
 * `toString()`: that is the road by which an object reaches logs, crash breadcrumbs and error text.
 */
@Serializable
data class ConfigBackupPayload(
    val schemaVersion: Int = ConfigBackupManager.SCHEMA_VERSION,
    val exportedAtEpochMillis: Long = 0L,
    val appPackage: String = ConfigBackupManager.APP_PACKAGE,
    val zotero: ZoteroConfigBackup? = null,
    val oneDrive: OneDriveConfigBackup? = null,
    val preferences: PreferencesConfigBackup? = null,
    /**
     * Local reading progress, written since schema version 2 and only when the user asked for it
     * at export. Absent from a version 1 backup and from an export that left the option unchecked.
     * The import restores it after the configuration is written ([ReadingProgressRestore]).
     *
     * [EncodeDefault] keeps this one key out of the file when it is null; every other null field
     * still serializes as `null`, so an export without progress carries exactly what a version 1
     * export did, apart from the schema version.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val progress: ReadingProgressConfigBackup? = null
) {
    override fun toString(): String =
        "ConfigBackupPayload(schemaVersion=$schemaVersion, exportedAtEpochMillis=$exportedAtEpochMillis, " +
            "appPackage=$appPackage, zotero=$zotero, oneDrive=$oneDrive, preferences=$preferences, " +
            "progress=$progress)"
}

@Serializable
data class ZoteroConfigBackup(
    val apiKey: String? = null,
    val userId: String? = null,
    val username: String? = null,
    val readOnlyVerified: Boolean = false
) {
    override fun toString(): String =
        "ZoteroConfigBackup(hasApiKey=${!apiKey.isNullOrBlank()}, userId=$userId, " +
            "username=$username, readOnlyVerified=$readOnlyVerified)"
}

@Serializable
data class OneDriveConfigBackup(
    val clientId: String? = null,
    val basePath: String = "Zotero/storage",
    /**
     * Long-lived OAuth refresh token. The short-lived access token and its expiry are intentionally
     * not exported: the first Graph call after a restore obtains a fresh access token.
     */
    val refreshToken: String? = null,
    val accountEmail: String? = null,
    val accountDisplayName: String? = null
) {
    override fun toString(): String =
        "OneDriveConfigBackup(clientId=$clientId, basePath=$basePath, " +
            "hasRefreshToken=${!refreshToken.isNullOrBlank()}, " +
            "hasAccount=${!(accountEmail.isNullOrBlank() && accountDisplayName.isNullOrBlank())})"
}

/**
 * Preferences carried by a configuration backup. Backups written by 1.2.0/1.3.0 may contain the
 * removed `screenProtectionEnabled` key; `Json` decodes with `ignoreUnknownKeys = true`, so that
 * key is dropped silently on import and new exports never write it.
 */
@Serializable
data class PreferencesConfigBackup(
    val cacheLimitBytes: Long? = null,
    val showAutoTags: Boolean? = null,
    val pdfNightInvert: Boolean? = null,
    /**
     * v1.3.0 reader comfort preferences. Optional appended fields: backups written before them
     * decode them as null and leave the device's values untouched, and the backup format version
     * does not change. [pdfPaperTint] is the [PdfPaperTint] enum name, null when the user never
     * chose a tint so the restore side keeps resolving the theme default and legacy migration.
     */
    val pdfPaperTint: String? = null,
    val pdfKeepScreenOn: Boolean? = null,
    val pdfSmartFitEnabled: Boolean? = null
)

/**
 * The local reading progress: read marks, PDF page positions and the sidebar's collapsed/pinned
 * group keys. Optional since schema version 2 and only written when the user asked for it.
 *
 * The rows carry item/attachment keys, numbers and booleans only — no titles, file names or note
 * text — so a backup never contains library content. Field names are one character and rows are
 * sorted by key because a large library has thousands of them and the same data has to serialize
 * to the same bytes (the encryption itself is randomized by its salt and IV).
 *
 * - [items]: `k` = `items.key`, `r` = `items.isRead`, `t` = `items.lastReadAt` (only `t > 0`)
 * - [attachments]: `k` = `attachments.key`, `p` = `attachments.lastReadPage`, `n` = `totalPages`
 *   (only `p > 0`)
 */
@Serializable
data class ReadingProgressConfigBackup(
    val items: List<ReadingProgressItem> = emptyList(),
    val attachments: List<ReadingProgressAttachment> = emptyList(),
    val collapsedCollectionKeys: List<String> = emptyList(),
    val pinnedCollectionKeys: List<String> = emptyList()
) {
    /** Counts only: the keys of a large library would flood a log through here. */
    override fun toString(): String =
        "ReadingProgressConfigBackup(items=${items.size}, attachments=${attachments.size}, " +
            "collapsedGroups=${collapsedCollectionKeys.size}, pinnedGroups=${pinnedCollectionKeys.size})"
}

/** One read mark: [k] is the Zotero item key, [r] `items.isRead`, [t] `items.lastReadAt`. */
@Serializable
data class ReadingProgressItem(val k: String, val r: Boolean, val t: Long)

/** One page position: [k] is the Zotero attachment key, [p] `lastReadPage`, [n] `totalPages`. */
@Serializable
data class ReadingProgressAttachment(val k: String, val p: Int, val n: Int)

/**
 * What an import did with the optional [ConfigBackupPayload.progress] section.
 *
 * Rows the local library does not have yet cannot be written now: they are staged in the app's
 * private files directory (not a database table) until a successful sync has added them.
 */
sealed interface ReadingProgressRestoreReport {
    /** The backup carried no progress: the import says nothing about it. */
    data object NotIncluded : ReadingProgressRestoreReport

    /**
     * The progress belonged to the configured Zotero account and was applied: the group state to
     * the preferences, the rows the library already has to their rows.
     */
    data class Applied(val pendingItems: Int = 0, val pendingAttachments: Int = 0) :
        ReadingProgressRestoreReport {
        /** Some rows are staged and will be filled in once a sync has added them. */
        val pendingSync: Boolean get() = pendingItems > 0 || pendingAttachments > 0
    }

    /**
     * The progress belongs to another Zotero account than the one configured now: nothing was
     * applied and no staging was written for it.
     */
    data object ForeignAccount : ReadingProgressRestoreReport

    /**
     * The restore failed on its own (a file or a library write). The configuration import still
     * succeeded; the result says the progress was not restored.
     */
    data object Failed : ReadingProgressRestoreReport
}

data class ConfigBackupApplyReport(
    val restoredZotero: Boolean,
    val restoredOneDrive: Boolean,
    val restoredPreferences: Boolean,
    /**
     * The backup carried a cache limit. PDFs above the restored limit are evicted on the next
     * pass, so "downloaded PDFs are untouched" alone would not be strictly true.
     */
    val restoredCacheLimit: Boolean = false,
    /**
     * The import moved the device to another Zotero account and deleted the previous account's
     * local library (with its read marks and reading positions) and downloaded PDFs first.
     *
     * Only [ConfigBackupImportStep.apply] sets this. [ConfigBackupManager.apply] never touches the
     * library, so a report straight from it leaves the flag false, and its summary then correctly
     * says the library was not modified.
     */
    val clearedPreviousAccountData: Boolean = false,
    /**
     * What the optional progress section did. [ConfigBackupManager.apply] only writes the
     * configuration, so it leaves this [ReadingProgressRestoreReport.NotIncluded].
     */
    val readingProgress: ReadingProgressRestoreReport = ReadingProgressRestoreReport.NotIncluded
) {
    /** What was restored, e.g. `Zotero Key、阅读偏好`; null when the backup held nothing to restore. */
    fun restoredSummary(strings: AppStrings): String? =
        restoredParts(
            restoredZotero = restoredZotero,
            restoredOneDrive = restoredOneDrive,
            restoredPreferences = restoredPreferences,
            // Named in the list only when nothing is left for a sync: a partly restored progress
            // is described by the sentence that says the rest comes after the sync.
            restoredReadingProgress =
                readingProgress is ReadingProgressRestoreReport.Applied &&
                    !readingProgress.pendingSync,
            strings = strings
        )

    /**
     * Result line shown after an import. It states what happened to the local library and the
     * downloaded PDFs instead of assuming: a backup from another Zotero account clears both, and
     * the progress section either was applied now, waits for a sync, or was not restored.
     */
    fun summary(strings: AppStrings): String {
        val restored = restoredSummary(strings)
            ?: return strings[R.string.settings_backup_nothing_to_restore]
        // A restore that ran (or tried to) may have written read marks, so the sentence that says
        // they were not modified must not be used for it.
        val progressTouched = readingProgress is ReadingProgressRestoreReport.Applied ||
            readingProgress is ReadingProgressRestoreReport.Failed
        val base = when {
            clearedPreviousAccountData ->
                ZoteroAccountSwitchCopy.importSwitchedAccount(
                    restored = restored,
                    strings = strings,
                    readingProgressCarried =
                        readingProgress !is ReadingProgressRestoreReport.NotIncluded
                )
            restoredCacheLimit ->
                strings.format(
                    if (progressTouched) {
                        R.string.settings_backup_summary_restored_with_progress_with_cache_limit
                    } else {
                        R.string.settings_backup_summary_restored_with_cache_limit
                    },
                    restored
                )
            else -> strings.format(
                if (progressTouched) {
                    R.string.settings_backup_summary_restored_with_progress
                } else {
                    R.string.settings_backup_summary_restored
                },
                restored
            )
        }
        val note = when (readingProgress) {
            is ReadingProgressRestoreReport.Applied ->
                if (readingProgress.pendingSync) {
                    strings[R.string.settings_backup_progress_pending_sync]
                } else {
                    null
                }
            ReadingProgressRestoreReport.ForeignAccount,
            ReadingProgressRestoreReport.Failed ->
                strings[R.string.settings_backup_progress_not_restored]
            ReadingProgressRestoreReport.NotIncluded -> null
        }
        return note?.let {
            strings.format(R.string.settings_backup_summary_with_note, base, it)
        } ?: base
    }
}

/** The restored parts as one list, e.g. `Zotero Key、OneDrive 登录、阅读偏好`; null when there is none. */
internal fun restoredParts(
    restoredZotero: Boolean,
    restoredOneDrive: Boolean,
    restoredPreferences: Boolean,
    restoredReadingProgress: Boolean,
    strings: AppStrings
): String? = buildList {
    if (restoredZotero) add("Zotero Key")
    if (restoredOneDrive) add(strings[R.string.settings_backup_restored_one_drive_login])
    if (restoredPreferences) add(strings[R.string.settings_backup_restored_preferences])
    if (restoredReadingProgress) add(strings[R.string.settings_backup_restored_reading_progress])
}.takeIf { it.isNotEmpty() }?.joinToString(strings[R.string.settings_backup_restored_separator])

/**
 * Step 1 of an import ("decrypt and decide"): what the decrypted backup would change, decided
 * against the device's Zotero account. Nothing has been written when this exists.
 *
 * [decidedAgainstUserId] is the account the decision was made for. A confirmation the user gives
 * for [accountSwitchConfirmation] is only honoured while that is still the configured account
 * ([ConfigBackupImportStep.apply]), so it can never clear the local data of an account the user
 * was not told about.
 */
data class ConfigBackupImportPlan(
    val payload: ConfigBackupPayload,
    val restoresZotero: Boolean,
    val restoresOneDrive: Boolean,
    val restoresPreferences: Boolean,
    /** True when applying this backup moves the device to another Zotero account. */
    val switchesZoteroAccount: Boolean,
    /** The device's Zotero account this plan was decided against; null when none was configured. */
    val decidedAgainstUserId: String?,
    /** What the user must agree to before the account switch may happen; null when nothing is asked. */
    val accountSwitchConfirmation: String? = null
) {
    /** Holds the decrypted backup, so this must not print it. */
    override fun toString(): String =
        "ConfigBackupImportPlan(restoresZotero=$restoresZotero, restoresOneDrive=$restoresOneDrive, " +
            "restoresPreferences=$restoresPreferences, switchesZoteroAccount=$switchesZoteroAccount, " +
            "decidedAgainstUserId=$decidedAgainstUserId, " +
            "confirmationPending=${accountSwitchConfirmation != null})"
}

open class ConfigBackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

internal class ConfigBackupStorageLostException(message: String) : ConfigBackupException(message)

internal class ConfigBackupCaptureIncompleteException : ConfigBackupException("Saved credentials could not be read completely")

object ConfigBackupManager {
    /** Version 2 adds the optional [ConfigBackupPayload.progress] section. */
    const val SCHEMA_VERSION = 2
    /** A version 1 backup has no progress section; it stays importable exactly as before. */
    private const val MIN_SCHEMA_VERSION = 1
    const val APP_PACKAGE = "io.github.lionelsy.zoteroreader"
    const val MIME_TYPE = "application/octet-stream"
    const val FILE_EXTENSION = "zoterood"
    /** Minimum passphrase length for a new export. */
    const val EXPORT_MIN_PASSPHRASE_LENGTH = 12
    /** Minimum passphrase length accepted on import, so older 8-character backups still open. */
    const val IMPORT_MIN_PASSPHRASE_LENGTH = 8
    const val MAX_BACKUP_BYTES = ConfigBackupCrypto.MAX_BACKUP_BYTES

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    /**
     * What an export writes: credentials, preferences and — when the user asked for it — the
     * local reading progress. The library rows behind [progress] are read by the caller so this
     * stays a pure read of the preferences.
     */
    fun capture(
        prefs: AppPreferences,
        nowMillis: Long = System.currentTimeMillis(),
        progress: ReadingProgressConfigBackup? = null
    ): ConfigBackupPayload {
        val zoteroSnapshot = prefs.readZoteroIdentitySnapshot()
        val oneDriveSnapshot = prefs.readOneDriveSessionSnapshot()
        if (!zoteroSnapshot.complete || !oneDriveSnapshot.complete) throw ConfigBackupCaptureIncompleteException()
        val oneDriveClientId = prefs.oneDriveClientId?.takeIf { it.isNotBlank() }
        val issued = oneDriveSnapshot.issuerClientId
        return ConfigBackupPayload(
            schemaVersion = SCHEMA_VERSION,
            exportedAtEpochMillis = nowMillis,
            appPackage = APP_PACKAGE,
            zotero = ZoteroConfigBackup(
                apiKey = zoteroSnapshot.apiKey?.takeIf { it.isNotBlank() },
                userId = zoteroSnapshot.userId?.takeIf { it.isNotBlank() },
                username = zoteroSnapshot.username?.takeIf { it.isNotBlank() },
                readOnlyVerified = zoteroSnapshot.readOnlyVerified
            ),
            oneDrive = OneDriveConfigBackup(
                clientId = prefs.oneDriveClientId?.takeIf { it.isNotBlank() },
                basePath = prefs.oneDriveBasePath,
                refreshToken = OneDriveClientIdBinding.sessionValueIfConsistent(issued, oneDriveClientId, oneDriveSnapshot.refreshToken)?.takeIf { it.isNotBlank() },
                accountEmail = OneDriveClientIdBinding.sessionValueIfConsistent(issued, oneDriveClientId, oneDriveSnapshot.accountEmail)?.takeIf { it.isNotBlank() },
                accountDisplayName = OneDriveClientIdBinding.sessionValueIfConsistent(issued, oneDriveClientId, oneDriveSnapshot.accountDisplayName)?.takeIf { it.isNotBlank() }
            ),
            preferences = PreferencesConfigBackup(
                cacheLimitBytes = prefs.cacheLimitBytes,
                showAutoTags = prefs.showAutoTags,
                // An unchosen tint keeps the legacy flag out of the file when it is only the default,
                // so the restoring device keeps deriving the paper from its own theme default.
                pdfNightInvert = if (prefs.pdfPaperTint == null && !prefs.pdfNightInvert) {
                    null
                } else {
                    prefs.pdfNightInvert
                },
                pdfPaperTint = prefs.pdfPaperTint?.name,
                pdfKeepScreenOn = prefs.pdfKeepScreenOn,
                pdfSmartFitEnabled = prefs.pdfSmartFitEnabled
            ),
            progress = progress
        )
    }

    /**
     * The optional progress section, built from the local library rows. Rows and key sets are
     * sorted rather than passed through: a library whose rows only changed order must still
     * produce the same payload for the same data.
     */
    fun readingProgress(
        items: List<ReadingProgressItemRow>,
        attachments: List<ReadingProgressAttachmentRow>,
        collapsedCollectionKeys: Set<String>,
        pinnedCollectionKeys: Set<String>
    ): ReadingProgressConfigBackup = ReadingProgressConfigBackup(
        items = items
            .map { ReadingProgressItem(k = it.key, r = it.isRead, t = it.lastReadAt) }
            .sortedBy { it.k },
        attachments = attachments
            .map { ReadingProgressAttachment(k = it.key, p = it.lastReadPage, n = it.totalPages) }
            .sortedBy { it.k },
        collapsedCollectionKeys = collapsedCollectionKeys.filter { it.isNotBlank() }.sorted(),
        pinnedCollectionKeys = pinnedCollectionKeys.filter { it.isNotBlank() }.sorted()
    )

    /**
     * The progress section for an export: the local rows plus the same-account staged rows an
     * earlier import still owes. Local rows with effective values win per key; staged rows fill
     * the keys the library has no effective progress for. Pure; [pending] is expected to have
     * passed `pendingForExport`, and the filters below are defensive for direct callers.
     */
    internal fun mergeReadingProgress(
        items: List<ReadingProgressItemRow>,
        attachments: List<ReadingProgressAttachmentRow>,
        collapsedCollectionKeys: Set<String>,
        pinnedCollectionKeys: Set<String>,
        pending: ReadingProgressConfigBackup? = null
    ): ReadingProgressConfigBackup {
        val local = readingProgress(items, attachments, collapsedCollectionKeys, pinnedCollectionKeys)
        if (pending == null || (pending.items.isEmpty() && pending.attachments.isEmpty())) {
            return local
        }
        val mergedItems = LinkedHashMap<String, ReadingProgressItem>()
        pending.items
            .filter { it.k.isNotBlank() && it.t > 0L }
            .distinctBy { it.k }
            .forEach { mergedItems[it.k] = it }
        local.items
            .filter { it.t > 0L }
            .forEach { mergedItems[it.k] = it }
        val mergedAttachments = LinkedHashMap<String, ReadingProgressAttachment>()
        pending.attachments
            .filter { it.k.isNotBlank() && it.p > 0 && it.n >= 0 }
            .distinctBy { it.k }
            .forEach { mergedAttachments[it.k] = it }
        local.attachments
            .filter { it.p > 0 }
            .forEach { mergedAttachments[it.k] = it }
        return ReadingProgressConfigBackup(
            items = mergedItems.values.sortedBy { it.k },
            attachments = mergedAttachments.values.sortedBy { it.k },
            collapsedCollectionKeys = local.collapsedCollectionKeys,
            pinnedCollectionKeys = local.pinnedCollectionKeys
        )
    }

    fun encode(
        payload: ConfigBackupPayload,
        passphrase: CharArray,
        strings: AppStrings
    ): ByteArray {
        validatePayload(payload, strings)
        val plaintext = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
        val encrypted = try {
            ConfigBackupCrypto.encrypt(plaintext, passphrase, strings)
        } finally {
            plaintext.fill(0)
        }
        // The UI writes the array it gets back to the chosen document, so an oversized backup has
        // to be refused here: otherwise a file the import will reject would be written first.
        if (encrypted.size > MAX_BACKUP_BYTES) {
            encrypted.fill(0)
            throw ConfigBackupException(strings[R.string.settings_backup_export_too_large])
        }
        return encrypted
    }

    fun decode(
        encrypted: ByteArray,
        passphrase: CharArray,
        strings: AppStrings
    ): ConfigBackupPayload {
        if (encrypted.isEmpty()) {
            throw ConfigBackupException(strings[R.string.settings_backup_file_empty])
        }
        if (encrypted.size > ConfigBackupCrypto.MAX_BACKUP_BYTES) {
            throw ConfigBackupException(strings[R.string.settings_backup_file_too_large])
        }
        val plaintext = ConfigBackupCrypto.decrypt(encrypted, passphrase, strings)
        val text = try {
            plaintext.toString(Charsets.UTF_8)
        } finally {
            plaintext.fill(0)
        }
        val payload = try {
            val root = json.parseToJsonElement(text)
            if (root is JsonObject) {
                val schemaVersion = root["schemaVersion"]
                if (schemaVersion == null || schemaVersion is JsonNull) {
                    throw ConfigBackupException(strings[R.string.settings_backup_schema_missing])
                }
                val appPackage = root["appPackage"]
                if (appPackage == null || appPackage is JsonNull) {
                    throw ConfigBackupException(strings[R.string.settings_backup_package_missing])
                }
                if (appPackage is JsonPrimitive && appPackage.isString && appPackage.content.isBlank()) {
                    throw ConfigBackupException(strings[R.string.settings_backup_package_missing])
                }
            }
            json.decodeFromString<ConfigBackupPayload>(text)
        } catch (e: ConfigBackupException) {
            throw e
        } catch (e: SerializationException) {
            throw ConfigBackupException(strings[R.string.settings_backup_unparsable], e)
        } catch (e: IllegalArgumentException) {
            throw ConfigBackupException(
                strings[R.string.settings_backup_unparsable_invalid_payload],
                e
            )
        }
        validatePayload(payload, strings)
        return payload
    }

    fun apply(
        prefs: AppPreferences,
        payload: ConfigBackupPayload,
        strings: AppStrings
    ): ConfigBackupApplyReport {
        validatePayload(payload, strings)
        val lostMessage = strings[R.string.settings_backup_import_storage_lost]
        // CP0: refuse before any read of the snapshot or write of a field when the credential
        // store cannot persist writes right now.
        if (!prefs.canPersistCredentials) throw ConfigBackupStorageLostException(lostMessage)
        // A strict snapshot: a partial or transient read must not roll back with fake nulls.
        val snap = prefs.readImportCredentialSnapshot()
        if (!snap.complete || !prefs.canPersistCredentials) {
            throw ConfigBackupStorageLostException(lostMessage)
        }

        val journal = ImportWriteJournal()
        try {
            val zotero = payload.zotero
            val restoredZotero = !zotero?.apiKey.isNullOrBlank()
            if (restoredZotero) {
                // The Key is the identity anchor, but a new Key must never be paired with the
                // previous account's userId: the next sync would run as the new account against
                // the old account's watermark and rows. Clear the old account fields first, write
                // the new Key and prove it reached durable storage (CP-Z1), then write the new
                // identity with userId last (CP-Z2).
                journal.zoteroApplyPendingTouched = true
                journal.zoteroApplyPendingTrue = prefs.setZoteroIdentityApplyPendingDurably("true")
                if (!journal.zoteroApplyPendingTrue) throw ConfigBackupStorageLostException(lostMessage)
                journal.identityFields += IdentityField.USER_ID
                prefs.zoteroUserId = null
                journal.identityFields += IdentityField.USERNAME
                prefs.zoteroUsername = null
                journal.credentialKeys += AppPreferences.SECRET_ZOTERO_API_KEY
                prefs.zoteroApiKey = zotero?.apiKey
                if (
                    prefs.credentialWriteState(AppPreferences.SECRET_ZOTERO_API_KEY) !=
                        CredentialWriteState.PERSISTED ||
                    !prefs.allCredentialWritesPersisted
                ) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
                // The Key is the identity anchor. Clear stale account fields when the backup does
                // not carry them, otherwise a restored Key could be paired with the previous
                // account name.
                journal.identityFields += IdentityField.USERNAME
                prefs.zoteroUsername = zotero?.username
                journal.identityFields += IdentityField.READ_ONLY
                prefs.zoteroReadOnlyVerified = zotero?.readOnlyVerified == true
                journal.identityFields += IdentityField.USER_ID
                prefs.zoteroUserId = zotero?.userId
                if (!prefs.allCredentialWritesPersisted) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
            }

            val oneDrive = payload.oneDrive
            val restoredOneDrive = !oneDrive?.refreshToken.isNullOrBlank()
            if (restoredOneDrive) {
                // CP-O1: the Zotero block must have landed on disk before the session changes.
                if (!prefs.allCredentialWritesPersisted) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
                journal.oneDriveApplyPendingTouched = true
                journal.oneDriveApplyPendingTrue = prefs.setOneDriveSessionApplyPendingDurably("true")
                if (!journal.oneDriveApplyPendingTrue) throw ConfigBackupStorageLostException(lostMessage)
                journal.oneDriveGeneral += OneDriveGeneralField.CLIENT_ID
                prefs.oneDriveClientId = oneDrive?.clientId
                journal.oneDriveGeneral += OneDriveGeneralField.BASE_PATH
                prefs.oneDriveBasePath = oneDrive?.basePath.orEmpty()
                // Drop the old access token/expiry; the refresh token is the portable credential.
                journal.credentialKeys += AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN
                prefs.oneDriveAccessToken = null
                requirePersisted(prefs, AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, lostMessage)
                journal.credentialKeys += AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT
                prefs.oneDriveTokenExpiresAt = 0L
                requirePersisted(prefs, AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, lostMessage)
                journal.credentialKeys += AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN
                prefs.oneDriveRefreshToken = oneDrive?.refreshToken
                requirePersisted(prefs, AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, lostMessage)
                journal.credentialKeys += AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS
                prefs.oneDriveScopeStatus = OneDriveScopeStatus.UNVERIFIED
                requirePersisted(prefs, AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS, lostMessage)
                journal.credentialKeys += AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL
                prefs.oneDriveAccountEmail = oneDrive?.accountEmail
                requirePersisted(prefs, AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, lostMessage)
                journal.credentialKeys += AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
                prefs.oneDriveAccountDisplayName = oneDrive?.accountDisplayName
                requirePersisted(prefs, AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, lostMessage)
                // CP-O2: every restored OneDrive credential must be on disk.
                if (!prefs.allCredentialWritesPersisted) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
                journal.oneDriveOrigin = true
                val origin = prefs.sealOneDriveSessionOrigin(oneDrive?.clientId)
                if (origin != SecretBatchCommitOutcome.PERSISTED || !prefs.allCredentialWritesPersisted) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
            } else if (
                oneDrive != null &&
                snap.oneDriveAccessToken.isNullOrBlank() &&
                snap.oneDriveRefreshToken.isNullOrBlank() &&
                snap.oneDriveAccountEmail.isNullOrBlank() &&
                snap.oneDriveAccountDisplayName.isNullOrBlank()
            ) {
                // CP-O1': a signed-out backup can still carry the Azure app ID/path. Only apply it
                // when there is no live session: changing the Client ID under an existing refresh
                // token would pair credentials issued by another Azure application. The decision
                // reads the strict snapshot taken before any write, never the live getter: a
                // transient read failure there returns null and would misread a live session as
                // signed out while the post-write predicate ignores transient errors.
                if (!prefs.allCredentialWritesPersisted) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
                oneDrive.clientId?.takeIf { it.isNotBlank() }?.let {
                    journal.oneDriveGeneral += OneDriveGeneralField.CLIENT_ID
                    prefs.oneDriveClientId = it
                }
                if (oneDrive.basePath.isNotBlank()) {
                    journal.oneDriveGeneral += OneDriveGeneralField.BASE_PATH
                    prefs.oneDriveBasePath = oneDrive.basePath
                }
                // CP-O2'.
                if (!prefs.allCredentialWritesPersisted) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
            }

            val preferences = payload.preferences
            val restoredPreferences = preferences != null
            if (preferences != null) {
                // CP-PRE: no preference write may start while a credential write is unpresisted.
                if (!prefs.allCredentialWritesPersisted) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
                preferences.cacheLimitBytes?.let {
                    journal.preferenceFields += PreferenceField.CACHE_LIMIT
                    prefs.cacheLimitBytes = it
                }
                preferences.showAutoTags?.let {
                    journal.preferenceFields += PreferenceField.SHOW_AUTO_TAGS
                    prefs.showAutoTags = it
                }
                // The stored tint wins over a conflicting legacy flag and writes the legacy flag
                // back through the setter, so both settings stay coherent.
                val storedTint = preferences.pdfPaperTint?.let { name ->
                    PdfPaperTint.entries.firstOrNull { it.name == name }
                }
                if (storedTint != null) {
                    journal.preferenceFields += PreferenceField.PDF
                    prefs.pdfPaperTint = storedTint
                } else {
                    // Legacy-only backup (or an unknown tint name): migrate the legacy night flag.
                    // A night-off flag with no chosen tint restores a remembered light paper, or
                    // clears the stored choice so the restoring device keeps its theme default
                    // instead of freezing warm paper onto a dark-theme install.
                    preferences.pdfNightInvert?.let {
                        journal.preferenceFields += PreferenceField.PDF
                        prefs.restoreLegacyNightInvert(it)
                    }
                }
                preferences.pdfKeepScreenOn?.let {
                    journal.preferenceFields += PreferenceField.KEEP_SCREEN_ON
                    prefs.pdfKeepScreenOn = it
                }
                preferences.pdfSmartFitEnabled?.let {
                    journal.preferenceFields += PreferenceField.SMART_FIT
                    prefs.pdfSmartFitEnabled = it
                }
            }

            // CP-Final: never report the backup as restored once a write did not persist.
            if (!prefs.allCredentialWritesPersisted) {
                throw ConfigBackupStorageLostException(lostMessage)
            }
            if (journal.zoteroApplyPendingTouched) {
                journal.zoteroApplyPendingTrue = false
                if (!prefs.setZoteroIdentityApplyPendingDurably(snap.zoteroIdentityApplyPending)) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
                journal.zoteroApplyPendingTrue = snap.zoteroIdentityApplyPending != null
            }
            if (journal.oneDriveApplyPendingTouched) {
                journal.oneDriveApplyPendingTrue = false
                if (!prefs.setOneDriveSessionApplyPendingDurably(snap.oneDriveSessionApplyPending)) {
                    throw ConfigBackupStorageLostException(lostMessage)
                }
                journal.oneDriveApplyPendingTrue = snap.oneDriveSessionApplyPending != null
            }
            return ConfigBackupApplyReport(
                restoredZotero = restoredZotero,
                restoredOneDrive = restoredOneDrive,
                restoredPreferences = restoredPreferences,
                restoredCacheLimit = preferences?.cacheLimitBytes != null
            )
        } catch (t: Throwable) {
            val failures = mutableListOf<Throwable>()
            rollbackImport(prefs, snap, journal, failures)
            val lostAfterRollback = !prefs.allCredentialWritesPersisted
            val primary = if (lostAfterRollback) {
                (t as? ConfigBackupStorageLostException)
                    ?: ConfigBackupStorageLostException(lostMessage).also { it.addSuppressed(t) }
            } else {
                t
            }
            failures.forEach { primary.addSuppressed(it) }
            throw primary
        }
    }

    private const val PARKED_CREDENTIAL_MESSAGE =
        "config backup rollback: a credential write is still parked"
    private const val PENDING_WIPE_RECORD_MESSAGE =
        "config backup rollback: pending container wipe record was not written"

    private val CREDENTIAL_ROLLBACK_ORDER = listOf(
        AppPreferences.SECRET_ZOTERO_API_KEY,
        AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
        AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
        AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN,
        AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS,
        AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
        AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME
    )

    private enum class IdentityField { USERNAME, READ_ONLY, USER_ID }

    private enum class OneDriveGeneralField { CLIENT_ID, BASE_PATH }

    private enum class PreferenceField { CACHE_LIMIT, SHOW_AUTO_TAGS, PDF, KEEP_SCREEN_ON, SMART_FIT }

    /** Field names an import may have written, recorded before each setter call; no values. */
    private class ImportWriteJournal {
        val credentialKeys: LinkedHashSet<String> = LinkedHashSet()
        val identityFields: LinkedHashSet<IdentityField> = LinkedHashSet()
        val oneDriveGeneral: LinkedHashSet<OneDriveGeneralField> = LinkedHashSet()
        val preferenceFields: LinkedHashSet<PreferenceField> = LinkedHashSet()
        var oneDriveOrigin = false
        var zoteroApplyPendingTouched = false
        var oneDriveApplyPendingTouched = false
        var zoteroApplyPendingTrue = false
        var oneDriveApplyPendingTrue = false
    }

    private fun requirePersisted(prefs: AppPreferences, key: String, lostMessage: String) {
        if (prefs.credentialWriteState(key) != CredentialWriteState.PERSISTED) {
            throw ConfigBackupStorageLostException(lostMessage)
        }
    }

    private fun restorePersistedCredential(
        prefs: AppPreferences,
        key: String,
        snap: ImportCredentialSnapshot,
        legacyFormat: Boolean
    ) {
        when (key) {
            AppPreferences.SECRET_ZOTERO_API_KEY -> prefs.zoteroApiKey = snap.zoteroApiKey
            AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN ->
                prefs.oneDriveAccessToken = snap.oneDriveAccessToken
            AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT ->
                prefs.oneDriveTokenExpiresAt = snap.oneDriveTokenExpiresAt
            AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN ->
                prefs.oneDriveRefreshToken = snap.oneDriveRefreshToken
            AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS -> {
                if (!prefs.restoreOneDriveScopeForRollback(snap.oneDriveScopeStatus, legacyFormat)) {
                    throw IllegalStateException("config backup rollback: oneDrive scope restore failed")
                }
            }
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL ->
                prefs.oneDriveAccountEmail = snap.oneDriveAccountEmail
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME ->
                prefs.oneDriveAccountDisplayName = snap.oneDriveAccountDisplayName
        }
    }

    private fun clearMemoryCredential(prefs: AppPreferences, key: String) {
        when (key) {
            AppPreferences.SECRET_ZOTERO_API_KEY -> prefs.zoteroApiKey = null
            AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN -> prefs.oneDriveAccessToken = null
            AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT -> prefs.oneDriveTokenExpiresAt = 0L
            AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN -> prefs.oneDriveRefreshToken = null
            AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS -> prefs.clearOneDriveScopeForRollback()
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL -> prefs.oneDriveAccountEmail = null
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME ->
                prefs.oneDriveAccountDisplayName = null
        }
    }

    private fun isDegradedState(state: CredentialWriteState): Boolean =
        state == CredentialWriteState.MEMORY_ONLY || state == CredentialWriteState.NOT_PERSISTENT

    private fun isDegradedNow(prefs: AppPreferences, touched: List<String>): Boolean =
        isDegradedState(prefs.credentialWriteState(AppPreferences.SECRET_ZOTERO_API_KEY)) ||
            touched.any { isDegradedState(prefs.credentialWriteState(it)) }

    private fun rollbackImport(
        prefs: AppPreferences,
        snap: ImportCredentialSnapshot,
        journal: ImportWriteJournal,
        failures: MutableList<Throwable>
    ) {
        fun step(@Suppress("UNUSED_PARAMETER") label: String, block: () -> Unit): Boolean {
            try {
                block()
            } catch (t: Throwable) {
                failures += t
                return false
            }
            return true
        }

        val touched = CREDENTIAL_ROLLBACK_ORDER.filter { it in journal.credentialKeys }
        val discarded = mutableSetOf<String>()
        val unremovableParked = mutableSetOf<String>()

        // Rollback starts by making sure both apply-pending markers are durably "true": a
        // half-rolled-back identity must never look healthy to the next launch. A marker apply
        // already set to "true" is left untouched.
        if (journal.zoteroApplyPendingTouched && !journal.zoteroApplyPendingTrue) {
            val restored = step("rollback:applyMarker#1") {
                if (!prefs.setZoteroIdentityApplyPendingDurably("true")) {
                    throw IllegalStateException("config backup rollback: apply marker restore failed")
                }
            }
            if (restored) journal.zoteroApplyPendingTrue = true
        }
        if (journal.oneDriveApplyPendingTouched && !journal.oneDriveApplyPendingTrue) {
            val restored = step("rollback:applyMarker#2") {
                if (!prefs.setOneDriveSessionApplyPendingDurably("true")) {
                    throw IllegalStateException("config backup rollback: apply marker restore failed")
                }
            }
            if (restored) journal.oneDriveApplyPendingTrue = true
        }

        // Phase 1a: discard every parked write first, so a later restore setter's replay cannot
        // push another touched key's parked removal or new value onto the disk. Discarding only
        // removes the pending operation; the disk keeps its old value.
        for (key in touched) {
            if (prefs.credentialWriteState(key) == CredentialWriteState.PARKED) {
                var attempts = 0
                while (attempts < 3) {
                    attempts++
                    when (prefs.discardParkedCredentialWriteForRollback(key)) {
                        ParkedDiscardResult.DISCARDED -> {
                            discarded += key
                            break
                        }
                        // A concurrent replay drained the key to disk (not a failed discard):
                        // Phase 1b restores the old snapshot value below instead.
                        ParkedDiscardResult.NOT_PARKED -> break
                        ParkedDiscardResult.STILL_PARKED -> Unit
                    }
                }
                if (key !in discarded && prefs.credentialWriteState(key) == CredentialWriteState.PARKED) {
                    unremovableParked += key
                }
            }
        }

        // Phase 1b: per-key rollback by the key's current write state.
        val legacyFormat = !snap.oneDriveSessionScopePresent && snap.oneDriveSessionCommitId == null
        touched.forEachIndexed { index, key ->
            val number = index + 1
            val state = prefs.credentialWriteState(key)
            when {
                key in discarded && state == CredentialWriteState.PERSISTED -> Unit
                state == CredentialWriteState.PARKED -> step("parked:credential#$number") {
                    throw IllegalStateException(PARKED_CREDENTIAL_MESSAGE)
                }
                state == CredentialWriteState.PERSISTED &&
                    !isDegradedNow(prefs, touched) -> step("restore:credential#$number") {
                    restorePersistedCredential(prefs, key, snap, legacyFormat)
                }
                // PERSISTED while degraded: do not write the snapshot back into memory or disk;
                // the unified memory clear below removes every touched credential.
                state == CredentialWriteState.PERSISTED -> Unit
                // MEMORY_ONLY / NOT_PERSISTENT: cleared below for all touched keys at once, so a
                // downgrade that happened during Phase 1b is covered too.
                else -> Unit
            }
        }

        // Unified memory clear when the store is degraded: no snapshot credential may be left in
        // memory or replayed later. Under fallbackActive the setters only write the memory
        // fallback and never touch the disk.
        var degraded = isDegradedNow(prefs, touched)
        if (degraded) {
            touched.forEachIndexed { index, key ->
                step("clear:credential#${index + 1}") {
                    clearMemoryCredential(prefs, key)
                }
            }
            degraded = isDegradedNow(prefs, touched)
        }

        // OneDrive general fields: client id and base path return to the snapshot. The session
        // scope is restored through the snapshot credential branch in Phase 1b (or cleared with
        // the credentials when degraded), so it no longer has a general-field branch here.
        if (OneDriveGeneralField.CLIENT_ID in journal.oneDriveGeneral) {
            step("restore:oneDriveGeneral#1") { prefs.oneDriveClientId = snap.oneDriveClientId }
        }
        if (OneDriveGeneralField.BASE_PATH in journal.oneDriveGeneral) {
            step("restore:oneDriveGeneral#2") { prefs.oneDriveBasePath = snap.oneDriveBasePath }
        }

        // The session's issuer record returns to the snapshot after the general fields. Only a
        // fully persisted restore proves the origin is back; when degraded the old session is gone,
        // so only the plain issued record is restored best effort.
        if (journal.oneDriveOrigin) {
            if (!degraded) {
                step("restore:oneDriveOrigin#1") {
                    val origin = prefs.restoreOneDriveSessionOrigin(
                        snap.oneDriveIssuedClientId,
                        snap.oneDriveSessionCommitId,
                        snap.oneDriveSessionCommitPending
                    )
                    if (origin != SecretBatchCommitOutcome.PERSISTED) {
                        throw IllegalStateException("config backup rollback: oneDrive origin restore failed")
                    }
                }
            } else {
                runCatching { prefs.oneDriveIssuedClientId = snap.oneDriveIssuedClientId }
            }
        }

        // Preferences are restored the same way whether or not the store degraded.
        if (PreferenceField.CACHE_LIMIT in journal.preferenceFields) {
            step("restore:preference#1") { prefs.cacheLimitBytes = snap.cacheLimitBytes }
        }
        if (PreferenceField.SHOW_AUTO_TAGS in journal.preferenceFields) {
            step("restore:preference#2") { prefs.showAutoTags = snap.showAutoTags }
        }
        if (PreferenceField.PDF in journal.preferenceFields) {
            step("restore:preference#3") {
                val tint = snap.pdfPaperTint
                if (tint != null) {
                    prefs.pdfPaperTint = tint
                } else {
                    prefs.restoreLegacyNightInvert(snap.pdfNightInvert)
                }
            }
        }
        if (PreferenceField.KEEP_SCREEN_ON in journal.preferenceFields) {
            step("restore:preference#4") { prefs.pdfKeepScreenOn = snap.pdfKeepScreenOn }
        }
        if (PreferenceField.SMART_FIT in journal.preferenceFields) {
            step("restore:preference#5") { prefs.pdfSmartFitEnabled = snap.pdfSmartFitEnabled }
        }

        // Zotero identity is restored last, whether or not the store degraded: it keeps the
        // local library and watermarks in line with the account, and userId is written last.
        if (IdentityField.USERNAME in journal.identityFields) {
            step("restore:identity#1") { prefs.zoteroUsername = snap.zoteroUsername }
        }
        if (IdentityField.READ_ONLY in journal.identityFields) {
            step("restore:identity#2") { prefs.zoteroReadOnlyVerified = snap.zoteroReadOnlyVerified }
        }
        if (IdentityField.USER_ID in journal.identityFields) {
            step("restore:identity#3") { prefs.zoteroUserId = snap.zoteroUserId }
        }

        // A restore setter publishes a snapshot, whose replay can hit a confirmed-corrupt store and
        // degrade it after the first clear decision above; that replay also moves the parked
        // restored value into the memory fallback. Reconcile once more after every setter: clear
        // the touched credentials from the memory fallback and drop the old scope, which must not
        // claim verified access once the old tokens are gone.
        val degradedAfterRestore = degraded || isDegradedNow(prefs, touched)
        if (degradedAfterRestore) {
            // The unified clear above already ran when the store was degraded before any setter;
            // only a degradation that happened during the restores can have moved a parked old
            // value into the memory fallback after that first clear. The touched scope credential
            // is cleared by the same pass (clearOneDriveScopeForRollback), so no old scope remains.
            if (!degraded) {
                touched.forEachIndexed { index, key ->
                    step("clear:credential#${index + 1}") {
                        clearMemoryCredential(prefs, key)
                    }
                }
            }
        }

        // Only a rollback that fully succeeded without degrading may restore the apply-pending
        // markers to their snapshot values. Otherwise both stay "true" so the next launch enters
        // Zotero recovery / OneDrive quarantine instead of trusting a half-rolled-back identity.
        val rollbackClean = failures.isEmpty() && !degradedAfterRestore
        if (journal.zoteroApplyPendingTouched && rollbackClean) {
            step("rollback:applyMarker#3") {
                if (!prefs.setZoteroIdentityApplyPendingDurably(snap.zoteroIdentityApplyPending)) {
                    throw IllegalStateException("config backup rollback: apply marker restore failed")
                }
            }
        }
        if (journal.oneDriveApplyPendingTouched && rollbackClean) {
            step("rollback:applyMarker#4") {
                if (!prefs.setOneDriveSessionApplyPendingDurably(snap.oneDriveSessionApplyPending)) {
                    throw IllegalStateException("config backup rollback: apply marker restore failed")
                }
            }
        }

        // A restored credential write that is still parked may replay the new value after a
        // restart. Record the existing durable container-wipe marker so that, when the durable
        // record succeeds, the next launch destroys the new container before opening anything;
        // stores no credential key or value. Once every parked write is the restored old snapshot
        // value (Phase 1a discarded every forward parked write), a successful replay in this process
        // makes the marker unnecessary, so it is withdrawn when the store drains; a write that
        // could not be discarded may still carry a forward value and keeps the marker and the
        // fail-closed block in place. If the record itself cannot be written, only this process
        // stays blocked and records the fixed diagnostic config_backup_rollback_wipe_record; if the
        // process ends before the durable write completes, no diagnostic can be left and the next
        // launch is not guaranteed to destroy the container.
        if (touched.any { prefs.credentialWriteState(it) == CredentialWriteState.PARKED }) {
            val recorded = runCatching {
                prefs.recordPendingImportRollbackWipe(armAutoClear = unremovableParked.isEmpty())
            }.getOrDefault(false)
            if (!recorded) {
                val error = IllegalStateException(PENDING_WIPE_RECORD_MESSAGE)
                failures += error
                SafeCrashRecorder.recordNonFatal("config_backup_rollback_wipe_record", error)
            }
        }

        // Record these failures last: the general and identity setters above may each have
        // recorded a transient failure, and the small ring buffer must still hold the rollback
        // failures for the user-facing diagnostics.
        failures.forEach { SafeCrashRecorder.recordNonFatal("config_backup_rollback_failed", it) }
    }

    /**
     * Step 1 of an import: validates an already decrypted backup and decides whether applying it
     * moves the device to another Zotero account. Apart from the two account labels passed in it
     * reads nothing, and it writes nothing — clearing the previous account's data is left to
     * [ConfigBackupImportStep], which only runs after the user agreed.
     *
     * The plan remembers the account it was decided against, so that a confirmation given for it
     * cannot later be spent on another account.
     */
    fun planImport(
        currentUserId: String?,
        currentUsername: String?,
        payload: ConfigBackupPayload,
        strings: AppStrings
    ): ConfigBackupImportPlan {
        validatePayload(payload, strings)
        val restoresZotero = !payload.zotero?.apiKey.isNullOrBlank()
        val restoresOneDrive = !payload.oneDrive?.refreshToken.isNullOrBlank()
        val restoresPreferences = payload.preferences != null
        // The decision is made again when the step applies the backup; here this only keeps the
        // dialog from promising progress the payload's account rules will refuse.
        val restoresProgress = payload.progress != null &&
            readingProgressAppliesToAccount(payload, currentUserId)
        // Compared trimmed, like [ZoteroAccountSwitchPolicy] compares the incoming ID.
        val decidedAgainstUserId = currentUserId?.trim()?.ifEmpty { null }
        // Only a backup that brings its own Key can change the account.
        val accountSwitch = if (restoresZotero) {
            ZoteroAccountSwitchPolicy.between(
                currentUserId = currentUserId,
                currentUsername = currentUsername,
                incomingUserId = payload.zotero?.userId,
                incomingUsername = payload.zotero?.username
            )
        } else {
            null
        }
        return ConfigBackupImportPlan(
            payload = payload,
            restoresZotero = restoresZotero,
            restoresOneDrive = restoresOneDrive,
            restoresPreferences = restoresPreferences,
            switchesZoteroAccount = accountSwitch != null,
            decidedAgainstUserId = decidedAgainstUserId,
            accountSwitchConfirmation = accountSwitch?.let { switch ->
                // The Key is always part of it here (that is what makes it a switch).
                ZoteroAccountSwitchCopy.importConfirmation(
                    switch,
                    restored = requireNotNull(
                        restoredParts(
                            restoredZotero = true,
                            restoredOneDrive = restoresOneDrive,
                            restoredPreferences = restoresPreferences,
                            restoredReadingProgress = restoresProgress,
                            strings = strings
                        )
                    ),
                    strings = strings,
                    readingProgressCarried = restoresProgress
                )
            }
        )
    }

    private fun validatePayload(payload: ConfigBackupPayload, strings: AppStrings) {
        // Version 1 (no progress section) and version 2 (optional progress) are both readable;
        // anything else may carry fields this build would silently drop, so it is refused.
        if (payload.schemaVersion !in MIN_SCHEMA_VERSION..SCHEMA_VERSION) {
            throw ConfigBackupException(
                strings.format(R.string.settings_backup_schema_unsupported, payload.schemaVersion)
            )
        }
        if (payload.appPackage.isBlank()) {
            throw ConfigBackupException(strings[R.string.settings_backup_package_missing])
        }
        if (payload.appPackage != APP_PACKAGE) {
            throw ConfigBackupException(strings[R.string.settings_backup_foreign_package])
        }
        // The export writes an item only when it has a read time and an attachment only when it has
        // a page. A non-positive value would pass the import's `== 0` guard once and then never
        // match the export's `> 0` filter again, leaving an unreadable row in the library.
        payload.progress?.let { progress ->
            val invalidTimestamp = progress.items.any { it.t <= 0L }
            val invalidPage = progress.attachments.any { it.p <= 0 || it.n < 0 }
            if (invalidTimestamp || invalidPage) {
                throw ConfigBackupException(strings[R.string.settings_backup_progress_invalid])
            }
        }
        payload.zotero?.apiKey?.let {
            if (it.length > MAX_SECRET_CHARS) {
                throw ConfigBackupException(strings[R.string.settings_backup_zotero_key_length_invalid])
            }
        }
        payload.oneDrive?.refreshToken?.let {
            if (it.length > MAX_SECRET_CHARS) {
                throw ConfigBackupException(
                    strings[R.string.settings_backup_one_drive_token_length_invalid]
                )
            }
            if (payload.oneDrive.clientId.isNullOrBlank()) {
                throw ConfigBackupException(
                    strings[R.string.settings_backup_one_drive_client_id_missing]
                )
            }
        }
        payload.oneDrive?.clientId?.let {
            if (it.length > 256) {
                throw ConfigBackupException(
                    strings[R.string.settings_backup_one_drive_client_id_length_invalid]
                )
            }
        }
        payload.oneDrive?.let { oneDrive ->
            val segments = oneDrive.basePath.trim().trim('/').split('/').filter { it.isNotEmpty() }
            if (
                oneDrive.basePath.contains('\u0000') ||
                    oneDrive.basePath.contains('\\') ||
                    segments.any { it == "." || it == ".." }
            ) {
                // The Graph path encoder rejects these on the first request, which would leave the
                // restored configuration unable to resolve any file until the user edits the path.
                throw ConfigBackupException(strings[R.string.settings_backup_base_path_invalid])
            }
            if (!oneDrive.refreshToken.isNullOrBlank() && segments.isEmpty()) {
                throw ConfigBackupException(strings[R.string.settings_backup_base_path_empty])
            }
        }
    }

    private const val MAX_SECRET_CHARS = 16_384
}

/** What [ConfigBackupImportStep.apply] did. */
internal sealed interface ConfigBackupImportOutcome {
    /** The backup is applied; [report] says what was restored and whether local data was cleared. */
    data class Applied(val report: ConfigBackupApplyReport) : ConfigBackupImportOutcome

    /**
     * Nothing was touched: applying the backup would move the device to another Zotero account, and
     * the user has not agreed to clear that account's local data — or agreed for another account
     * than the one configured now.
     */
    data object NeedsAccountSwitchConfirmation : ConfigBackupImportOutcome
}

/**
 * The side effects the apply step needs from the app. Injected as functions so the step carries no
 * Android, Room or file dependency and a JVM test can drive it with an event log.
 */
internal class ConfigBackupImportEffects(
    /** Deletes the previous account's library, parse-failure counts and downloaded PDFs. */
    val clearPreviousAccountData: suspend () -> Unit,
    /**
     * Signs the device's OneDrive session out before the backup's token is written, so a refresh
     * that is already on the wire cannot overwrite the imported token.
     */
    val signOutOneDrive: suspend () -> Unit,
    /** Writes the whole payload to the preferences: `ConfigBackupManager.apply(prefs, payload)`. */
    val writeConfiguration: () -> ConfigBackupApplyReport,
    /**
     * Runs the given write and rebinds the OneDrive auth manager to the restored Client ID without
     * letting a token request in between (`OneDriveAuthService.adoptRestoredSession`); returns what
     * the write produced.
     */
    val adoptRestoredOneDriveSession:
        suspend (writeConfiguration: () -> ConfigBackupApplyReport) -> ConfigBackupApplyReport,
    /**
     * Restores the optional progress section after the configuration is written. Runs after the
     * previous account's data was cleared on a switch, so the staging it writes is not deleted with
     * that library. Its own failures are reported and never fail the import.
     */
    val restoreReadingProgress: suspend () -> ReadingProgressRestoreReport,
    /**
     * Called by the import step at CP-S1b or when a sign-out cancellation finds the store not
     * persistable (`!canPersist()`); the step itself does not inspect parked keys, so a healthy
     * cancellation (still persistable) never calls this effect. The production wiring is the
     * filter: it records only while the preferences have parked OneDrive session removals
     * (access/refresh tokens or account identity) and otherwise returns true without recording.
     * A bookkeeping-only park (the sign-in attempt timestamp or PKCE state) and a
     * confirmed-corruption downgrade reach the effect, and the wiring returns true without
     * recording through it. The downgrade goes straight to container destruction, whose wipe
     * protocol still writes its own pending-container-wipe record first and clears it only after
     * successful destruction. When the durable record is written, a process that ends before the
     * parked removals replay destroys the container (and the old OneDrive session with it) on the
     * next launch instead of reading that session back. If the durable record cannot be written,
     * a later launch is not guaranteed to destroy the container and may read the old session back,
     * this process stays blocked, and the step records the fixed sanitized diagnostic; if the
     * process ends before that write completes, no diagnostic is left and a later launch is not
     * guaranteed to destroy the container. Returns whether the durable record was written.
     * Defaults to a no-op success for isolated step tests.
     */
    val recordPendingImportRollbackWipe: () -> Boolean = { true }
)

/**
 * Step 2 of an import ("apply"): the destructive half, in one fixed order, behind one decision.
 *
 * Kept free of Android/Room/files so the rules that matter are tested directly rather than read
 * out of the ViewModel source:
 *
 * - the decision is made again here, against the account configured at apply time and from the
 *   plan's decrypted backup alone: a backup from another Zotero account clears the previous
 *   account's local data **only** after the user confirmed it; unconfirmed, nothing is cleared and
 *   nothing is written;
 * - a confirmation only counts for the switch that was described to the user. The plan remembers
 *   the account it was decided against; once another account is configured, the same consent would
 *   clear that account's data instead, so it is refused rather than reinterpreted;
 * - a cancelled import stops after the wipe and writes nothing: a clear-all that gave up waiting
 *   for it is about to erase the credentials, and the backup's must not reappear after that;
 * - the old OneDrive session is signed out before the new token exists, and the auth manager is
 *   rebound to the restored Client ID in the same critical section as the write.
 */
internal class ConfigBackupImportStep(
    private val currentUserId: () -> String?,
    private val currentUsername: () -> String?,
    private val effects: ConfigBackupImportEffects,
    private val strings: AppStrings,
    /** Write-time persistence predicate. Fail-closed: default { false } blocks before any side effect. Production Flow injects { prefs.canPersistCredentials }. */
    private val canPersist: () -> Boolean = { false },
    /** Post-write persistence predicate. Fail-closed. Production Flow injects { prefs.allCredentialWritesPersisted }. */
    private val allCredentialWritesPersisted: () -> Boolean = { false }
) {
    suspend fun apply(
        plan: ConfigBackupImportPlan,
        confirmedAccountSwitch: Boolean
    ): ConfigBackupImportOutcome {
        // Decided again now: what applies is the account configured at this moment, not the one
        // step 1 happened to see.
        val live = ConfigBackupManager.planImport(
            currentUserId(),
            currentUsername(),
            plan.payload,
            strings
        )
        val consentCoversThisSwitch = confirmedAccountSwitch &&
            plan.switchesZoteroAccount &&
            plan.decidedAgainstUserId == live.decidedAgainstUserId
        if (live.switchesZoteroAccount && !consentCoversThisSwitch) {
            return ConfigBackupImportOutcome.NeedsAccountSwitchConfirmation
        }
        // CP-S0: consent is settled and nothing has been cleared, signed out, written or restored
        // yet. A store that cannot persist credentials now fails closed before any side effect.
        if (!canPersist()) {
            throw ConfigBackupException(strings[R.string.viewmodel_config_import_blocked_secure_storage])
        }
        fun storageLostText(cleared: Boolean): String = strings[
            if (cleared) {
                R.string.settings_backup_import_storage_lost_after_clear
            } else {
                R.string.settings_backup_import_storage_lost
            }
        ]
        var cleared = false
        if (live.switchesZoteroAccount) {
            effects.clearPreviousAccountData()
            // A clear-all that cancelled this import while the wipe ran is about to erase the
            // credentials too: do not write the backup's back in after its generation.
            currentCoroutineContext().ensureActive()
            cleared = true
            // CP-S1: the old account's local data is gone; tell the user truthfully if the store
            // cannot persist the rest of the import.
            if (!canPersist()) {
                throw ConfigBackupException(
                    strings[R.string.settings_backup_import_storage_lost_after_clear]
                )
            }
        }
        val report = if (live.restoresOneDrive) {
            try {
                effects.signOutOneDrive()
            } catch (ce: CancellationException) {
                // Cancelling a sign-out can still leave its session removals parked in memory; a
                // later launch would read the old session back unless the marker is recorded. The
                // production effect records only when session credentials are parked, so a healthy
                // cancellation or a bookkeeping-only park leaves the container alone.
                if (!canPersist()) recordSignOutWipeMarker()
                throw ce
            }
            // CP-S1b: signing out may have forced the store into memory-only fallback, or left the
            // removal of the old session parked. When it is not persistable now, record the durable
            // container-wipe marker so that, when that durable record succeeds, a process that ends
            // before the parked removal replays destroys the container on the next launch instead
            // of reading the old OneDrive session back. If the record cannot be written, only this
            // process stays blocked and records the fixed diagnostic config_backup_sign_out_wipe_record;
            // if the process ends before the durable write completes, no diagnostic is left and the
            // old session may come back on a later launch.
            if (!canPersist()) {
                recordSignOutWipeMarker()
                throw ConfigBackupException(storageLostText(cleared))
            }
            val written = try {
                effects.adoptRestoredOneDriveSession(effects.writeConfiguration)
            } catch (e: ConfigBackupStorageLostException) {
                // Manager already rolled its writes back; report the storage loss in the text
                // that matches whether the old account's local data was cleared.
                throw ConfigBackupException(storageLostText(cleared), e)
            }
            // CP-S2: a post-write check may only look at whether writes reached disk.
            if (!allCredentialWritesPersisted()) {
                throw ConfigBackupException(storageLostText(cleared))
            }
            written
        } else {
            val written = try {
                effects.writeConfiguration()
            } catch (e: ConfigBackupStorageLostException) {
                throw ConfigBackupException(storageLostText(cleared), e)
            }
            // CP-S2'.
            if (!allCredentialWritesPersisted()) {
                throw ConfigBackupException(storageLostText(cleared))
            }
            written
        }
        // Only after the write (and, on a switch, after the wipe): restoring earlier would leave
        // the staged progress of the new account inside the library the wipe is about to drop.
        val progress = try {
            effects.restoreReadingProgress()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A restore failure is part of the result, never of the import: the configuration is
            // already written and must not be reported as a failed import because of it.
            ReadingProgressRestoreReport.Failed
        }
        // CP-S3: never report "restored" once the store stopped persisting writes.
        if (!allCredentialWritesPersisted()) {
            throw ConfigBackupException(storageLostText(cleared))
        }
        return ConfigBackupImportOutcome.Applied(
            report.copy(
                clearedPreviousAccountData = live.switchesZoteroAccount,
                readingProgress = progress
            )
        )
    }

    private fun recordSignOutWipeMarker() {
        val recorded = runCatching { effects.recordPendingImportRollbackWipe() }
            .getOrDefault(false)
        if (!recorded) {
            SafeCrashRecorder.recordNonFatal(
                "config_backup_sign_out_wipe_record",
                IllegalStateException(SIGN_OUT_WIPE_RECORD_MESSAGE)
            )
        }
    }

    private companion object {
        const val SIGN_OUT_WIPE_RECORD_MESSAGE =
            "config backup import: pending container wipe record was not written"
    }
}

/** How strong a new export passphrase looks before it is accepted. */
internal enum class BackupPassphraseStrength { WEAK, FAIR, STRONG }

/**
 * Rules for choosing a new export passphrase. They apply to exports only: imports still accept
 * older backups made under the former 8-character minimum and never reject a passphrase by its
 * character make-up, so the user can still unlock a backup they already wrote.
 */
internal object ConfigBackupPassphrasePolicy {
    private const val STRONG_LENGTH = 16
    private const val STRONG_LENGTH_CLASSES = 2
    private const val STRONG_MIN_LENGTH = 12
    private const val STRONG_MIN_LENGTH_CLASSES = 3

    /** True for an empty or blank passphrase, or one made of a single repeated character. */
    fun isDegenerate(passphrase: CharSequence): Boolean {
        if (passphrase.isBlank()) return true
        val first = passphrase[0]
        return passphrase.all { it == first }
    }

    fun isDegenerate(passphrase: CharArray): Boolean {
        if (passphrase.isEmpty()) return true
        var allWhitespace = true
        var allSame = true
        val first = passphrase[0]
        for (c in passphrase) {
            if (!c.isWhitespace()) allWhitespace = false
            if (c != first) allSame = false
            if (!allWhitespace && !allSame) return false
        }
        return allWhitespace || allSame
    }

    fun strength(passphrase: CharSequence): BackupPassphraseStrength {
        if (passphrase.length < ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH ||
            isDegenerate(passphrase)
        ) {
            return BackupPassphraseStrength.WEAK
        }
        var lower = false
        var upper = false
        var digit = false
        var other = false
        for (c in passphrase) {
            when {
                c.isLowerCase() -> lower = true
                c.isUpperCase() -> upper = true
                c.isDigit() -> digit = true
                else -> other = true
            }
        }
        val classes = listOf(lower, upper, digit, other).count { it }
        val strong = (passphrase.length >= STRONG_LENGTH && classes >= STRONG_LENGTH_CLASSES) ||
            (passphrase.length >= STRONG_MIN_LENGTH && classes >= STRONG_MIN_LENGTH_CLASSES)
        return if (strong) BackupPassphraseStrength.STRONG else BackupPassphraseStrength.FAIR
    }
}

/**
 * Self-contained encrypted container:
 *
 *     magic(15) | version(1) | iterations(4, big-endian) | salt(16) | iv(12) | ciphertext+tag
 *
 * The passphrase is never stored. PBKDF2-HMAC-SHA256 derives a 256-bit key; new exports use
 * 600,000 iterations, while imports read the count from the header and accept 10,000-1,000,000 so
 * older backups stay importable. AES-GCM authenticates the ciphertext, so a wrong passphrase and a
 * modified file both fail before any JSON is parsed.
 */
internal object ConfigBackupCrypto {
    private const val MAGIC = "ZOTEROOD-BACKUP"
    private const val FORMAT_VERSION: Byte = 1
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    private const val KEY_BITS = 256
    private const val PBKDF2_ITERATIONS = 600_000
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 1_000_000
    private const val MAX_PASSPHRASE_LENGTH = 1024
    internal const val MAX_BACKUP_BYTES = 1_048_576

    private val secureRandom = SecureRandom()

    fun encrypt(plaintext: ByteArray, passphrase: CharArray, strings: AppStrings): ByteArray {
        requireExportPassphrase(passphrase, strings)
        val salt = ByteArray(SALT_BYTES).also(secureRandom::nextBytes)
        val iv = ByteArray(IV_BYTES).also(secureRandom::nextBytes)
        val key = deriveKey(passphrase, salt, PBKDF2_ITERATIONS, strings)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            val ciphertext = cipher.doFinal(plaintext)
            ByteBuffer.allocate(
                MAGIC.length + 1 + 4 + SALT_BYTES + IV_BYTES + ciphertext.size
            ).apply {
                put(MAGIC.toByteArray(Charsets.US_ASCII))
                put(FORMAT_VERSION)
                putInt(PBKDF2_ITERATIONS)
                put(salt)
                put(iv)
                put(ciphertext)
            }.array()
        } finally {
            key.fill(0)
        }
    }

    fun decrypt(encrypted: ByteArray, passphrase: CharArray, strings: AppStrings): ByteArray {
        requireImportPassphrase(passphrase, strings)
        val header = parseHeader(encrypted, strings)
        val buffer = header.buffer
        val salt = ByteArray(SALT_BYTES).also(buffer::get)
        val iv = ByteArray(IV_BYTES).also(buffer::get)
        val ciphertext = ByteArray(buffer.remaining()).also(buffer::get)
        val key = deriveKey(passphrase, salt, header.iterations, strings)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            cipher.doFinal(ciphertext)
        } catch (e: GeneralSecurityException) {
            // AEADBadTagException is the normal wrong-passphrase/corruption path. Do not expose
            // crypto details or distinguish "wrong password" from "modified file".
            throw ConfigBackupException(strings[R.string.settings_backup_wrong_passphrase_or_corrupt], e)
        } finally {
            key.fill(0)
        }
    }

    /**
     * Checks the container header (size, magic, format version and iteration range) without
     * deriving a key, so a written file can be validated before it is reported as exported.
     */
    fun validateContainer(encrypted: ByteArray, strings: AppStrings) {
        parseHeader(encrypted, strings)
    }

    private class ParsedHeader(val buffer: ByteBuffer, val iterations: Int)

    /** Returns the buffer positioned at the salt; throws a user-facing header error first. */
    private fun parseHeader(encrypted: ByteArray, strings: AppStrings): ParsedHeader {
        val headerSize = MAGIC.length + 1 + 4 + SALT_BYTES + IV_BYTES
        if (encrypted.size <= headerSize) {
            throw ConfigBackupException(strings[R.string.settings_backup_container_incomplete])
        }
        val buffer = ByteBuffer.wrap(encrypted)
        val magic = ByteArray(MAGIC.length).also(buffer::get)
        if (String(magic, Charsets.US_ASCII) != MAGIC) {
            throw ConfigBackupException(strings[R.string.settings_backup_magic_mismatch])
        }
        val version = buffer.get()
        if (version != FORMAT_VERSION) {
            throw ConfigBackupException(strings[R.string.settings_backup_format_version_unsupported])
        }
        val iterations = buffer.int
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            throw ConfigBackupException(strings[R.string.settings_backup_header_invalid])
        }
        return ParsedHeader(buffer, iterations)
    }

    private fun requireExportPassphrase(passphrase: CharArray, strings: AppStrings) {
        requirePassphraseLength(
            passphrase,
            ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH,
            strings
        )
        if (ConfigBackupPassphrasePolicy.isDegenerate(passphrase)) {
            throw ConfigBackupException(strings[R.string.settings_backup_passphrase_too_weak])
        }
    }

    private fun requireImportPassphrase(passphrase: CharArray, strings: AppStrings) {
        // Only the length is checked here: older backups may use the former 8-character minimum and
        // passphrases that the export strength rules would reject today.
        requirePassphraseLength(
            passphrase,
            ConfigBackupManager.IMPORT_MIN_PASSPHRASE_LENGTH,
            strings
        )
    }

    private fun requirePassphraseLength(
        passphrase: CharArray,
        minLength: Int,
        strings: AppStrings
    ) {
        if (passphrase.size < minLength) {
            throw ConfigBackupException(
                strings.format(R.string.settings_backup_passphrase_too_short, minLength)
            )
        }
        if (passphrase.size > MAX_PASSPHRASE_LENGTH) {
            throw ConfigBackupException(strings[R.string.settings_backup_passphrase_too_long])
        }
    }

    private fun deriveKey(
        passphrase: CharArray,
        salt: ByteArray,
        iterations: Int,
        strings: AppStrings
    ): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec)
                .encoded
        } catch (e: GeneralSecurityException) {
            throw ConfigBackupException(strings[R.string.settings_backup_key_derivation_failed], e)
        } finally {
            spec.clearPassword()
        }
    }
}
