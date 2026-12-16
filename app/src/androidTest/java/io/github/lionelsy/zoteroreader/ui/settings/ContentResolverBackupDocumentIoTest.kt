package io.github.lionelsy.zoteroreader.ui.settings

import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupDocumentWriter
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupExistingContent
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.PreferencesConfigBackup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The real SAF adapter behind backup export: a regular file written through the app's
 * FileProvider round-trips through [ConfigBackupDocumentWriter], and a streaming/pipe-backed
 * descriptor is written without an `fsync` failure rolling the export back.
 */
@RunWith(AndroidJUnit4::class)
class ContentResolverBackupDocumentIoTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    @Test
    fun theSafAdapterWritesSnapshotsAndReadsBackARegularFile() {
        val dir = File(app.filesDir, "pdf_cache").apply { mkdirs() }
        val file = File(dir, "backup-test-${System.nanoTime()}.zoterood").apply { createNewFile() }
        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
        val payload = ConfigBackupPayload(
            exportedAtEpochMillis = 1_700_000_000_000L,
            preferences = PreferencesConfigBackup(showAutoTags = true)
        )
        val passphrase = "correct horse battery staple".toCharArray()
        val encrypted = ConfigBackupManager.encode(payload, passphrase, app.strings)
        val io = ContentResolverBackupDocumentIo(app.contentResolver, uri)
        try {
            assertTrue(
                io.snapshot(ConfigBackupManager.MAX_BACKUP_BYTES) is ConfigBackupExistingContent.None
            )
            ConfigBackupDocumentWriter(io, app.strings).write(encrypted)
            assertArrayEquals(encrypted, file.readBytes())
            val snapshot = io.snapshot(ConfigBackupManager.MAX_BACKUP_BYTES)
            assertTrue(snapshot is ConfigBackupExistingContent.Content)
            assertArrayEquals(encrypted, (snapshot as ConfigBackupExistingContent.Content).bytes)
            val decoded = ConfigBackupManager.decode(
                io.readBack(ConfigBackupManager.MAX_BACKUP_BYTES),
                passphrase,
                app.strings
            )
            assertEquals(true, decoded.preferences?.showAutoTags)

            val shorter = "shorter".toByteArray()
            io.writeTruncating(shorter)
            assertArrayEquals("the wt open truncates the previous bytes", shorter, file.readBytes())
            assertArrayEquals(shorter, io.readBack(ConfigBackupManager.MAX_BACKUP_BYTES))
        } finally {
            file.delete()
        }
    }

    @Test
    fun writingAStreamBackedDescriptorDoesNotFsyncOrFail() {
        val bytes = "%PDF-1.7\nstreamed backup bytes".toByteArray()
        val pipe = ParcelFileDescriptor.createPipe()
        val collected = ByteArrayOutputStream()
        val readDone = CountDownLatch(1)
        val reader = Thread {
            try {
                ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { input ->
                    input.copyTo(collected)
                }
            } finally {
                readDone.countDown()
            }
        }
        reader.start()
        try {
            writeBackupDescriptor(pipe[1], bytes)
            assertTrue("the pipe reader finished", readDone.await(5, TimeUnit.SECONDS))
            assertArrayEquals(bytes, collected.toByteArray())
        } finally {
            runCatching { pipe[1].close() }
            runCatching { pipe[0].close() }
            reader.join(5_000L)
        }
    }
}
