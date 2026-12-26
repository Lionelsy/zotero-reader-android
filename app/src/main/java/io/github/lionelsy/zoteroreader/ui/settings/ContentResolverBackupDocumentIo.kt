package io.github.lionelsy.zoteroreader.ui.settings

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupDocumentIo
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupExistingContent
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupTargetUntouchedException
import kotlinx.coroutines.CancellationException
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

/**
 * Thin Android adapter around [deleteCreatedEmptyBackupDocumentCore]: maps platform calls
 * (`DocumentsContract.isDocumentUri`, a metadata query returning [BackupDocumentMetadata], and
 * `DocumentsContract.deleteDocument`) to the pure-JVM core, which owns every decision/exception
 * rule. Blocking: call only on an IO dispatcher (e.g. inside `withContext(Dispatchers.IO)`),
 * never on the main thread. Never logs the URI, file name or exception message. Returns true only
 * when the document looked like a freshly created empty document and
 * `DocumentsContract.deleteDocument` reported success; every other case returns false.
 */
internal fun deleteCreatedEmptyBackupDocument(
    context: Context,
    uri: Uri,
    nowMillis: Long = System.currentTimeMillis()
): Boolean {
    return try {
        val resolver = context.contentResolver
        deleteCreatedEmptyBackupDocumentCore(
            isDocumentUri = DocumentsContract.isDocumentUri(context, uri),
            queryMetadata = {
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                    DocumentsContract.Document.COLUMN_FLAGS
                )
                val cursor = resolver.query(uri, projection, null, null, null)
                if (cursor == null) {
                    null
                } else {
                    cursor.use { c ->
                        if (!c.moveToFirst()) {
                            null
                        } else {
                            val sizeIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                            val modifiedIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                            val flagsIndex = c.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                            val flags = if (flagsIndex >= 0 && !c.isNull(flagsIndex)) c.getInt(flagsIndex) else null
                            BackupDocumentMetadata(
                                sizeBytes = if (sizeIndex >= 0 && !c.isNull(sizeIndex)) c.getLong(sizeIndex) else null,
                                lastModifiedMillis = if (modifiedIndex >= 0 && !c.isNull(modifiedIndex)) c.getLong(modifiedIndex) else null,
                                supportsDelete = flags?.let {
                                    (it and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) != 0
                                }
                            )
                        }
                    }
                }
            },
            deleteDocument = { DocumentsContract.deleteDocument(resolver, uri) },
            nowMillis = nowMillis
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Error) {
        throw e
    } catch (_: Exception) {
        false
    }
}
