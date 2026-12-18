package io.github.lionelsy.zoteroreader.data.prefs

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal const val NEW_SECRET_CONTAINER_FILE_NAME = "zotero_reader_secure_secrets_v2.bin"

private const val MAX_CONTAINER_BYTES = 4 * 1024 * 1024

/** Container file for the new Keystore-backed secret store, kept separate from legacy prefs. */
internal fun newSecretContainerFile(noBackupFilesDir: File): File =
    File(noBackupFilesDir, NEW_SECRET_CONTAINER_FILE_NAME)

/**
 * Deletes only the new active container file and its temp sibling, leaving the new master key
 * alias untouched so a corrupt container can be rebuilt without discarding a working key.
 */
internal fun resetNewSecretContainerFiles(noBackupFilesDir: File): Boolean =
    AtomicFileContainerStorage(newSecretContainerFile(noBackupFilesDir)).delete()

/** Storage seam for the encrypted secret container. */
internal interface SecretContainerStorage {
    fun exists(): Boolean

    fun read(): ByteArray?

    fun writeAtomically(bytes: ByteArray)

    fun delete(): Boolean
}

/** Low-level file operations injected by tests to simulate denied writes or moves. */
internal interface ContainerFileOps {
    fun writeTemp(temp: File, bytes: ByteArray)

    fun moveAtomically(temp: File, target: File)
}

/**
 * Default disk operations: write the temp sibling, flush it to the device (`fsync`), then replace
 * the target with an atomic move. A failure at any step leaves the old target untouched.
 */
internal object DefaultContainerFileOps : ContainerFileOps {
    override fun writeTemp(temp: File, bytes: ByteArray) {
        FileOutputStream(temp).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
    }

    override fun moveAtomically(temp: File, target: File) {
        Files.move(
            temp.toPath(),
            target.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING
        )
    }
}

/**
 * Atomic file-backed [SecretContainerStorage].
 *
 * Writes go to [tempFile], are synced and then atomically moved over [file]; when any step
 * fails, the temp file is removed and the old target stays exactly as it was. Errors carry fixed
 * messages without paths or contents.
 */
internal class AtomicFileContainerStorage(
    private val file: File,
    private val tempFile: File = File(file.parentFile, file.name + ".tmp"),
    private val ops: ContainerFileOps = DefaultContainerFileOps
) : SecretContainerStorage {

    override fun exists(): Boolean = file.exists()

    override fun read(): ByteArray? {
        if (!file.exists()) return null
        try {
            if (file.length() > MAX_CONTAINER_BYTES) {
                throw SecretContainerCorruptedException("Corrupted secret container: container is too large")
            }
            val bytes = file.readBytes()
            if (bytes.size > MAX_CONTAINER_BYTES) {
                throw SecretContainerCorruptedException("Corrupted secret container: container is too large")
            }
            return bytes
        } catch (e: SecretContainerCorruptedException) {
            throw e
        } catch (_: IOException) {
            throw IOException("Failed to read secret container")
        }
    }

    override fun writeAtomically(bytes: ByteArray) {
        if (bytes.size > MAX_CONTAINER_BYTES) {
            throw IOException("Secret container is too large")
        }
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            val created = parent.mkdirs()
            if (!created && !parent.isDirectory) {
                throw IOException("Secret container directory is unavailable")
            }
        }
        try {
            ops.writeTemp(tempFile, bytes)
            ops.moveAtomically(tempFile, file)
        } catch (_: Throwable) {
            runCatching {
                if (tempFile.exists()) tempFile.delete()
            }
            throw IOException("Failed to write secret container")
        }
    }

    override fun delete(): Boolean {
        runCatching {
            if (file.exists()) file.delete()
        }
        runCatching {
            if (tempFile.exists()) tempFile.delete()
        }
        return !file.exists() && !tempFile.exists()
    }
}
