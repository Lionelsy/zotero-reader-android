package io.github.lionelsy.zoteroreader.ui.settings

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupDocumentIo
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupExistingContent
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupTargetUntouchedException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * SAF adapter for [ConfigBackupDocumentIo]: bounded reads through `openInputStream` and a
 * truncating write through `openFileDescriptor("wt")` whose regular-file descriptor is fsynced
 * before close. Stream or pipe backed providers are not fsynced: their descriptors reject
 * `fsync`, which would turn a completed export into a failed one. A provider that cannot open
 * `"wt"` is reported as untouched instead of falling back to `"w"`.
 */
internal class ContentResolverBackupDocumentIo(
    private val resolver: ContentResolver,
    private val uri: Uri
) : ConfigBackupDocumentIo {

    override fun snapshot(maxBytes: Int): ConfigBackupExistingContent {
        val bytes = readAtMost(maxBytes) ?: return ConfigBackupExistingContent.TooLarge
        return if (bytes.isEmpty()) {
            ConfigBackupExistingContent.None
        } else {
            ConfigBackupExistingContent.Content(bytes)
        }
    }

    override fun writeTruncating(bytes: ByteArray) {
        val descriptor = try {
            resolver.openFileDescriptor(uri, "wt")
        } catch (e: Exception) {
            throw ConfigBackupTargetUntouchedException(e)
        } ?: throw ConfigBackupTargetUntouchedException(IOException())
        writeBackupDescriptor(descriptor, bytes)
    }

    override fun readBack(maxBytes: Int): ByteArray =
        readAtMost(maxBytes) ?: throw IOException("The written file exceeds $maxBytes bytes")

    /** Reads the whole document, or returns null as soon as it would exceed [maxBytes]. */
    private fun readAtMost(maxBytes: Int): ByteArray? {
        val input = openInput()
        return input.use { stream ->
            val buffer = ByteArray(BUFFER_BYTES)
            val collected = ByteArrayOutputStream()
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                if (collected.size().toLong() + count > maxBytes) {
                    return null
                }
                collected.write(buffer, 0, count)
            }
            collected.toByteArray()
        }
    }

    private fun openInput(): InputStream {
        val stream = try {
            resolver.openInputStream(uri)
        } catch (e: SecurityException) {
            throw IOException(e.message, e)
        }
        return stream ?: throw IOException("Cannot open the selected document for reading")
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
    }
}

/**
 * Writes [bytes] through a descriptor opened for truncating writes. Only a regular file descriptor
 * is fsynced: providers that back a document with a pipe or stream reject `fsync` with
 * `SyncFailedException`, although all bytes were written.
 */
internal fun writeBackupDescriptor(descriptor: ParcelFileDescriptor, bytes: ByteArray) {
    ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { output ->
        output.write(bytes)
        output.flush()
        val fileDescriptor = descriptor.fileDescriptor
        val mode = runCatching { Os.fstat(fileDescriptor).st_mode }.getOrNull() ?: return
        if (OsConstants.S_ISREG(mode.toInt())) {
            fileDescriptor.sync()
        }
    }
}
