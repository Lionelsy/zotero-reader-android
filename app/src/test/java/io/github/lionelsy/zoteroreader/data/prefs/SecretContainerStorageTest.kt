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
import java.io.RandomAccessFile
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
}
