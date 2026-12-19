package io.github.lionelsy.zoteroreader.data.prefs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Behaviour of the atomic container file storage and the sanitized destruction report. */
class SecretContainerStorageTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun atomicStorageRoundTripsReplacesDeletesAndLeavesNoTempFile() {
        val dir = tempFolder.newFolder("no_backup")
        val file = newSecretContainerFile(dir)
        val temp = File(dir, file.name + ".tmp")
        val storage = AtomicFileContainerStorage(file)

        assertFalse(storage.exists())
        assertNull(storage.read())
        assertTrue("deleting a missing container reports nothing left", storage.delete())

        val first = byteArrayOf(1, 2, 3, 4)
        storage.writeAtomically(first)
        assertTrue(storage.exists())
        assertArrayEquals(first, storage.read())
        assertFalse("the temp file must be moved away", temp.exists())

        val second = byteArrayOf(9, 8, 7)
        storage.writeAtomically(second)
        assertArrayEquals(second, storage.read())
        assertFalse(temp.exists())

        temp.writeBytes(byteArrayOf(5, 6))
        assertTrue(storage.delete())
        assertFalse(file.exists())
        assertFalse(temp.exists())
    }

    @Test
    fun resetNewSecretContainerFilesDeletesContainerAndTempSiblingOnly() {
        val dir = tempFolder.newFolder("reset_new")
        val file = newSecretContainerFile(dir)
        val temp = File(dir, file.name + ".tmp")
        val unrelated = File(dir, "keep-me.txt")
        file.writeBytes(byteArrayOf(1, 2, 3))
        temp.writeBytes(byteArrayOf(4, 5))
        unrelated.writeText("keep")

        assertTrue(resetNewSecretContainerFiles(dir))

        assertFalse("the new container file is gone", file.exists())
        assertFalse("the temp sibling is gone", temp.exists())
        assertTrue("nothing else in the directory is touched", unrelated.exists())
        assertTrue("resetting an absent container reports nothing left", resetNewSecretContainerFiles(dir))
    }

    @Test
    fun oversizedContainerFileReadIsConfirmedCorruption() {
        val dir = tempFolder.newFolder("oversized")
        val file = newSecretContainerFile(dir)
        RandomAccessFile(file, "rw").use { it.setLength(4L * 1024 * 1024 + 1) }
        val storage = AtomicFileContainerStorage(file)

        val failure = try {
            storage.read()
            throw AssertionError("Expected an exception")
        } catch (error: Throwable) {
            error
        }

        assertTrue(
            "oversized containers must be format corruption: $failure",
            failure is SecretContainerCorruptedException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(failure))
        assertFalse("the failure must not leak filesystem paths", failure.toString().contains(dir.absolutePath))
    }

    @Test
    fun destroyReportsFailedFileAndKeyDeletionWithoutThrowing() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val refusingStorage = object : SecretContainerStorage {
            override fun exists(): Boolean = true
            override fun read(): ByteArray? = null
            override fun writeAtomically(bytes: ByteArray) = Unit
            override fun delete(): Boolean = false
        }
        val refusingProvider = object : SecretKeyProvider {
            override fun loadOrCreateKey(): SecretKey = key
            override fun deleteKey(): Boolean = false
            override fun containsKey(): Boolean = true
            override fun hardwareStatus(): SecretKeyHardwareStatus =
                SecretKeyHardwareStatus(insideSecureHardware = true, strongBoxBacked = false)
        }
        val refused = destroySecretContainer(refusingStorage, refusingProvider)
        assertFalse(refused.filesGone)
        assertFalse(refused.keyDeleted)
        assertFalse(refused.secretsGone)

        val failingStorage = object : SecretContainerStorage {
            override fun exists(): Boolean = true
            override fun read(): ByteArray? = null
            override fun writeAtomically(bytes: ByteArray) = Unit
            override fun delete(): Boolean = throw IllegalStateException("simulated delete failure")
        }
        val failingProvider = object : SecretKeyProvider {
            override fun loadOrCreateKey(): SecretKey = key
            override fun deleteKey(): Boolean = throw IllegalStateException("simulated key deletion failure")
            override fun containsKey(): Boolean = true
            override fun hardwareStatus(): SecretKeyHardwareStatus =
                SecretKeyHardwareStatus(insideSecureHardware = false, strongBoxBacked = false)
        }
        val failed = destroySecretContainer(failingStorage, failingProvider)
        assertFalse(failed.filesGone)
        assertFalse(failed.keyDeleted)
        assertFalse(failed.secretsGone)
    }

    @Test
    fun readOfSymlinkTargetThrowsCorruptionWithoutReturningVictimBytes() {
        val dir = tempFolder.newFolder("read_symlink")
        val victim = File(dir, "victim.bin")
        val victimBytes = byteArrayOf(9, 8, 7, 6, 5)
        victim.writeBytes(victimBytes)
        val file = newSecretContainerFile(dir)
        Files.createSymbolicLink(file.toPath(), victim.toPath())
        val storage = AtomicFileContainerStorage(file)

        val failure = try {
            storage.read()
            throw AssertionError("Expected an exception")
        } catch (error: Throwable) {
            error
        }

        assertTrue(
            "reading a symlinked container must be corruption: $failure",
            failure is SecretContainerCorruptedException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(failure))
        assertArrayEquals("the victim file must stay unchanged", victimBytes, victim.readBytes())
        assertFalse("the failure must not leak filesystem paths", failure.toString().contains(dir.absolutePath))
    }

    @Test
    fun writeAtomicallyRejectsSymlinkTempWithoutOverwritingVictimAndKeepsTheLink() {
        val dir = tempFolder.newFolder("write_symlink_temp")
        val victim = File(dir, "victim-target.bin")
        val victimBytes = byteArrayOf(4, 4, 4, 4)
        victim.writeBytes(victimBytes)
        val file = newSecretContainerFile(dir)
        val temp = File(dir, file.name + ".tmp")
        Files.createSymbolicLink(temp.toPath(), victim.toPath())
        val storage = AtomicFileContainerStorage(file)

        val failure = try {
            storage.writeAtomically(byteArrayOf(1, 2, 3, 4))
            throw AssertionError("Expected an exception")
        } catch (error: Throwable) {
            error
        }

        assertTrue("a symlink temp must fail the write with IOException: $failure", failure is IOException)
        assertArrayEquals("the victim file must not be overwritten", victimBytes, victim.readBytes())
        assertTrue("the temp path must remain a symlink", Files.isSymbolicLink(temp.toPath()))
        assertTrue("the link entry must still exist", Files.exists(temp.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertFalse("the target container must not be created", Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun deleteOfDanglingSymlinkRemovesTheLinkItself() {
        val dir = tempFolder.newFolder("delete_dangling")
        val file = newSecretContainerFile(dir)
        val missingTarget = File(dir, "does-not-exist.bin")
        Files.createSymbolicLink(file.toPath(), missingTarget.toPath())
        assertTrue("precondition: dangling link exists", Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertFalse("precondition: target is missing", Files.exists(file.toPath()))
        val storage = AtomicFileContainerStorage(file)

        assertTrue("deleting a dangling symlink reports nothing left", storage.delete())

        assertFalse(
            "the dangling symlink itself must be removed",
            Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
        )
    }

    @Test
    fun readOfDirectoryTargetThrowsConfirmedCorruption() {
        val dir = tempFolder.newFolder("directory_target")
        val file = newSecretContainerFile(dir)
        file.mkdirs()
        val storage = AtomicFileContainerStorage(file)

        val failure = try {
            storage.read()
            throw AssertionError("Expected an exception")
        } catch (error: Throwable) {
            error
        }

        assertTrue(
            "a directory at the container path must be format corruption: $failure",
            failure is SecretContainerCorruptedException
        )
        assertEquals(SecretFailureKind.CONFIRMED_CORRUPT, SecretFailureClassifier.classify(failure))
    }

    @Test
    fun writeAtomicallyRejectsSymlinkTargetWithoutFollowingOrReplacingIt() {
        val dir = tempFolder.newFolder("write_symlink_target")
        val victim = File(dir, "victim-target.bin")
        val victimBytes = byteArrayOf(6, 6, 6, 6)
        victim.writeBytes(victimBytes)
        val file = newSecretContainerFile(dir)
        Files.createSymbolicLink(file.toPath(), victim.toPath())
        val storage = AtomicFileContainerStorage(file)

        val failure = try {
            storage.writeAtomically(byteArrayOf(1, 2, 3, 4))
            throw AssertionError("Expected an exception")
        } catch (error: Throwable) {
            error
        }

        assertTrue("a symlink target must fail the write with IOException: $failure", failure is IOException)
        assertArrayEquals("the victim file must not be overwritten", victimBytes, victim.readBytes())
        assertTrue("the target path must remain a symlink", Files.isSymbolicLink(file.toPath()))
        assertFalse("no temp file may remain", File(dir, file.name + ".tmp").exists())
    }

    @Test
    fun existsProbeTreatsStatErrorAsPresentAndDoesNotClaimDeletion() {
        val root = tempFolder.newFolder("exists_probe_error")
        val blocker = File(root, "blocker").apply { writeText("not a directory") }
        val blockedContainer = File(blocker, NEW_SECRET_CONTAINER_FILE_NAME)
        assertFalse(
            "precondition: Files.exists hides the stat error as absent",
            Files.exists(blockedContainer.toPath(), LinkOption.NOFOLLOW_LINKS)
        )
        val storage = AtomicFileContainerStorage(blockedContainer)

        assertTrue(
            "an unreadable stat result must be treated conservatively as present",
            storage.exists()
        )

        val readFailure = try {
            storage.read()
            throw AssertionError("Expected an exception")
        } catch (error: Throwable) {
            error
        }
        assertTrue("a stat error on read must be transient: $readFailure", readFailure is IOException)
        assertEquals(SecretFailureKind.POSSIBLY_TRANSIENT, SecretFailureClassifier.classify(readFailure))

        assertFalse("a failed delete must not claim the container is gone", storage.delete())
        assertFalse(
            "resetting must not report success when absence cannot be proven",
            resetNewSecretContainerFiles(blocker)
        )
        assertTrue("the blocked path is left untouched", blocker.isFile)
    }

    @Test
    fun writeAtomicallyReplacesAStaleRegularTempSiblingAndLeavesNoTemp() {
        val dir = tempFolder.newFolder("write_stale_temp")
        val file = newSecretContainerFile(dir)
        val temp = File(dir, file.name + ".tmp")
        temp.writeBytes(byteArrayOf(9, 9, 9))
        val storage = AtomicFileContainerStorage(file)

        storage.writeAtomically(byteArrayOf(1, 2, 3))

        assertArrayEquals(byteArrayOf(1, 2, 3), storage.read())
        assertFalse("the stale temp must not remain", temp.exists())
    }
}
