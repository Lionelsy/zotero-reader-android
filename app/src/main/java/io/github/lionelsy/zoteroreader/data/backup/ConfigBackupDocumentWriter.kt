package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import java.io.IOException
import java.security.MessageDigest

/** What the export target held before the writer touched it. */
internal sealed interface ConfigBackupExistingContent {
    data object None : ConfigBackupExistingContent
    data class Content(val bytes: ByteArray) : ConfigBackupExistingContent
    data object TooLarge : ConfigBackupExistingContent
}

/**
 * The document operations the export writer needs. Implementations touch only the selected
 * document; the writer owns the ordering, the verification and the rollback decisions.
 */
internal interface ConfigBackupDocumentIo {
    fun snapshot(maxBytes: Int): ConfigBackupExistingContent
    fun writeTruncating(bytes: ByteArray)
    fun readBack(maxBytes: Int): ByteArray
}

/**
 * The target could not be opened for a truncating write, so its previous content was not changed
 * (for example a provider that rejects the `"wt"` mode). The writer reports the failure without
 * attempting a restore.
 */
internal class ConfigBackupTargetUntouchedException(cause: Throwable) :
    IOException(cause.message, cause)

/**
 * Writes an encrypted backup without letting a truncated or corrupted write silently destroy the
 * previous file: snapshots the target, writes with a truncating open and an fsync, reads the file
 * back for length, SHA-256 and container-header checks, and restores the previous bytes when the
 * write or the verification fails.
 */
internal class ConfigBackupDocumentWriter(
    private val io: ConfigBackupDocumentIo,
    private val strings: AppStrings,
    private val maxBytes: Int = ConfigBackupManager.MAX_BACKUP_BYTES
) {
    fun write(bytes: ByteArray) {
        if (bytes.isEmpty()) {
            throw ConfigBackupException(strings[R.string.settings_backup_write_selected_failed])
        }
        if (bytes.size > maxBytes) {
            throw ConfigBackupException(strings[R.string.settings_backup_export_too_large])
        }

        val previous = snapshotPrevious()

        val writeFailure: Exception? = try {
            io.writeTruncating(bytes)
            null
        } catch (e: ConfigBackupTargetUntouchedException) {
            throw ConfigBackupException(
                strings.format(R.string.settings_backup_export_failed, reasonOf(e)),
                e
            )
        } catch (e: Exception) {
            e
        }
        if (writeFailure != null) {
            failAfterTargetTouched(previous, reasonOf(writeFailure), writeFailure)
        }

        val verificationFailure = verifyWritten(bytes)
        if (verificationFailure != null) {
            failAfterTargetTouched(
                previous,
                strings[R.string.settings_backup_export_verify_failed],
                verificationFailure
            )
        }
    }

    private fun snapshotPrevious(): ByteArray? {
        val snapshot = try {
            io.snapshot(maxBytes)
        } catch (e: Exception) {
            throw ConfigBackupException(
                strings[R.string.settings_backup_export_target_unreadable],
                e
            )
        }
        return when (snapshot) {
            ConfigBackupExistingContent.None -> null
            ConfigBackupExistingContent.TooLarge -> throw ConfigBackupException(
                strings[R.string.settings_backup_export_target_too_large]
            )
            is ConfigBackupExistingContent.Content ->
                snapshot.bytes.takeIf { it.isNotEmpty() }
        }
    }

    /** Returns the failure that makes the written file untrusted, or null when it is verified. */
    private fun verifyWritten(bytes: ByteArray): Throwable? {
        val readBack = try {
            io.readBack(maxBytes)
        } catch (e: Exception) {
            return e
        }
        if (readBack.size != bytes.size) {
            return ConfigBackupException(strings[R.string.settings_backup_export_verify_failed])
        }
        if (!MessageDigest.isEqual(sha256(bytes), sha256(readBack))) {
            return ConfigBackupException(strings[R.string.settings_backup_export_verify_failed])
        }
        return try {
            ConfigBackupCrypto.validateContainer(readBack, strings)
            null
        } catch (e: ConfigBackupException) {
            e
        }
    }

    private fun failAfterTargetTouched(
        previous: ByteArray?,
        reason: String,
        cause: Throwable
    ): Nothing {
        if (previous == null) {
            throw ConfigBackupException(
                strings.format(R.string.settings_backup_export_failed, reason),
                cause
            )
        }
        val restored = try {
            io.writeTruncating(previous)
            io.readBack(maxBytes).contentEquals(previous)
        } catch (e: Exception) {
            false
        }
        val message = if (restored) {
            strings.format(R.string.settings_backup_export_failed_restored, reason)
        } else {
            strings.format(R.string.settings_backup_export_failed_damaged, reason)
        }
        throw ConfigBackupException(message, cause)
    }

    private fun reasonOf(error: Throwable): String =
        error.message?.takeIf { it.isNotBlank() }
            ?: strings[R.string.settings_backup_write_failed_fallback]

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)
}
