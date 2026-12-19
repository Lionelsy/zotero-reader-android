package io.github.lionelsy.zoteroreader.data.prefs

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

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
 * Default disk operations: create the temp sibling exclusively without following a pre-existing
 * link, write it, flush it to the device (`fsync`), then replace the target with an atomic move.
 * A failure at any step leaves the old target untouched.
 */
internal object DefaultContainerFileOps : ContainerFileOps {
    override fun writeTemp(temp: File, bytes: ByteArray) {
        FileChannel.open(
            temp.toPath(),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS
        ).use { channel ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }
            channel.force(true)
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

private fun existsNoFollow(file: File): Boolean =
    try {
        Files.readAttributes(
            file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS
        )
        true
    } catch (_: NoSuchFileException) {
        false
    } catch (_: Throwable) {
        // Files.exists() reports I/O errors as false; without proof of absence treat the entry
        // as present so destruction and probes never fail open.
        true
    }

private fun isSymbolicLinkNoFollow(file: File): Boolean =
    runCatching {
        Files.readAttributes(
            file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS
        ).isSymbolicLink
    }.getOrDefault(false)

/**
 * Atomic file-backed [SecretContainerStorage].
 *
 * Writes go to [tempFile], are synced and then atomically moved over [file]; when any step
 * fails, the temp file is removed and the old target stays exactly as it was. Symbolic links at
 * the target or temp path and non-regular targets are refused without following them. Errors
 * carry fixed messages without paths or contents.
 */
internal class AtomicFileContainerStorage(
    private val file: File,
    private val tempFile: File = File(file.parentFile, file.name + ".tmp"),
    private val ops: ContainerFileOps = DefaultContainerFileOps
) : SecretContainerStorage {

    override fun exists(): Boolean = existsNoFollow(file)

    internal fun rollbackIdentity(): String? =
        runCatching { file.canonicalPath }.getOrNull()

    override fun read(): ByteArray? {
        val attributes = try {
            Files.readAttributes(
                file.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
        } catch (_: NoSuchFileException) {
            return null
        } catch (_: IOException) {
            throw IOException("Failed to read secret container")
        }
        if (attributes.isSymbolicLink || !attributes.isRegularFile) {
            throw SecretContainerCorruptedException(
                "Corrupted secret container: container is not a regular file"
            )
        }
        if (attributes.size() > MAX_CONTAINER_BYTES.toLong()) {
            throw SecretContainerCorruptedException("Corrupted secret container: container is too large")
        }
        try {
            Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_CONTAINER_BYTES) {
                        throw SecretContainerCorruptedException(
                            "Corrupted secret container: container is too large"
                        )
                    }
                    output.write(buffer, 0, read)
                }
                return output.toByteArray()
            }
        } catch (error: SecretContainerCorruptedException) {
            throw error
        } catch (_: NoSuchFileException) {
            return null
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
        if (isSymbolicLinkNoFollow(file) || isSymbolicLinkNoFollow(tempFile)) {
            throw IOException("Refusing to write secret container through a symbolic link")
        }
        val tempAttributes = try {
            Files.readAttributes(
                tempFile.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
        } catch (_: NoSuchFileException) {
            null
        } catch (_: IOException) {
            throw IOException("Failed to write secret container")
        }
        if (tempAttributes != null) {
            if (!tempAttributes.isRegularFile) {
                throw IOException("Failed to write secret container")
            }
            try {
                Files.deleteIfExists(tempFile.toPath())
            } catch (_: IOException) {
                throw IOException("Failed to write secret container")
            }
            if (existsNoFollow(tempFile)) {
                throw IOException("Failed to write secret container")
            }
        }
        try {
            ops.writeTemp(tempFile, bytes)
            if (isSymbolicLinkNoFollow(tempFile) || isSymbolicLinkNoFollow(file)) {
                throw IOException("Refusing to write secret container through a symbolic link")
            }
            ops.moveAtomically(tempFile, file)
        } catch (_: Throwable) {
            cleanupTempAfterFailure()
            throw IOException("Failed to write secret container")
        }
    }

    private fun cleanupTempAfterFailure() {
        runCatching {
            val attributes = Files.readAttributes(
                tempFile.toPath(),
                BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS
            )
            if (!attributes.isSymbolicLink) {
                Files.deleteIfExists(tempFile.toPath())
            }
        }
    }

    override fun delete(): Boolean {
        runCatching { Files.deleteIfExists(file.toPath()) }
        runCatching { Files.deleteIfExists(tempFile.toPath()) }
        return !existsNoFollow(file) && !existsNoFollow(tempFile)
    }
}

internal fun defaultSecretRollbackGuard(storage: SecretContainerStorage): SecretRollbackGuard {
    val identity = (storage as? AtomicFileContainerStorage)?.rollbackIdentity()
    return InProcessSecretRollbackGuard(identity)
}
