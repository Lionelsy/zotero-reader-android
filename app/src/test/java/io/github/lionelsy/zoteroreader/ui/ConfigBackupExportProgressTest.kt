package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressAttachment
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressConfigBackup
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressGroups
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressItem
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestore
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestoreReport
import io.github.lionelsy.zoteroreader.data.backup.StagedProgressReadException
import io.github.lionelsy.zoteroreader.data.backup.StagedProgressReadFailure
import io.github.lionelsy.zoteroreader.data.backup.TestProgressStore
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.coroutines.CoroutineContext

/**
 * What reaches the backup when the export reads reading progress through
 * [ReadingProgressRestore.exportProgress]: the staged rows join the backup on the IO dispatcher,
 * a strict staging failure stops the export before capture and encode with the user-facing
 * message, and an export that leaves the option unchecked never touches the staging.
 */
class ConfigBackupExportProgressTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val strings = ResourceFileAppStrings()
    private val passphrase = "correct horse battery staple".toCharArray()

    private lateinit var prefs: AppPreferences
    private lateinit var store: TestProgressStore
    private lateinit var pendingFile: File
    private lateinit var restore: ReadingProgressRestore
    private var currentUserId: String? = "111"
    private var collapsed = emptySet<String>()
    private var pinned = emptySet<String>()
    private var groupSaves = 0

    @Before
    fun setUp() {
        prefs = AppPreferences.createForTesting(strings = strings)
        store = TestProgressStore()
        pendingFile = File(tempFolder.root, ReadingProgressRestore.PENDING_FILE_NAME)
        currentUserId = "111"
        collapsed = emptySet()
        pinned = emptySet()
        groupSaves = 0
        restore = ReadingProgressRestore(
            pendingFile = pendingFile,
            currentUserId = { currentUserId },
            library = store,
            groups = ReadingProgressGroups(
                collapsed = { collapsed },
                pinned = { pinned },
                save = { newCollapsed, newPinned ->
                    collapsed = newCollapsed
                    pinned = newPinned
                    groupSaves++
                }
            )
        )
    }

    @Test
    fun exportWithStagedProgressEncodesTheUnionAndReimportKeepsTheStaging() = runBlocking {
        assertEquals(
            ReadingProgressRestoreReport.Applied(pendingItems = 3, pendingAttachments = 2),
            restore.restore(sampleProgress(), "111")
        )
        val harness = harness {
            restore.exportProgress(
                items = { emptyList() },
                attachments = { emptyList() },
                collapsedCollectionKeys = setOf("COLL_B", "COLL_A"),
                pinnedCollectionKeys = setOf("COLL_P")
            )
        }

        val encrypted = harness.export.export(includeReadingProgress = true).getOrThrow()

        val decoded = ConfigBackupManager.decode(encrypted, passphrase, strings)
        val progress = decoded.progress
        assertNotNull("the exported backup carries the progress section", progress)
        val progressSection = progress!!
        assertEquals(sampleProgress().items, progressSection.items)
        assertEquals(sampleProgress().attachments, progressSection.attachments)
        assertEquals(listOf("COLL_A", "COLL_B"), progressSection.collapsedCollectionKeys)
        assertEquals(listOf("COLL_P"), progressSection.pinnedCollectionKeys)

        val report = restore.restore(progressSection, "111")

        assertEquals(ReadingProgressRestoreReport.Applied(pendingItems = 3, pendingAttachments = 2), report)
        assertTrue("re-importing the union keeps the staging", pendingFile.isFile)
        val staged = stagedProgress()
        assertEquals("111", staged.userId)
        assertEquals(listOf("ITEM_A", "ITEM_B", "ITEM_C"), staged.itemKeys)
        assertEquals(listOf("ATT_A", "ATT_B"), staged.attachmentKeys)
    }

    @Test
    fun exportWithCorruptStagingFailsBeforeCaptureAndEncodeWithProgressReadFailedMessage() = runBlocking {
        pendingFile.writeText("{ this is not the staged progress")
        val before = pendingFile.readBytes()
        var itemsCalled = false
        var attachmentsCalled = false
        val events = mutableListOf<String>()
        val harness = harness(events) {
            events += "read-progress"
            restore.exportProgress(
                items = {
                    itemsCalled = true
                    emptyList()
                },
                attachments = {
                    attachmentsCalled = true
                    emptyList()
                },
                collapsedCollectionKeys = emptySet(),
                pinnedCollectionKeys = emptySet()
            )
        }

        val result = harness.export.export(includeReadingProgress = true)

        assertTrue("the export must fail instead of writing without progress", result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue("expected ConfigBackupException, got $failure", failure is ConfigBackupException)
        val error = failure as ConfigBackupException
        assertEquals(strings[R.string.settings_backup_progress_read_failed], error.message)
        val cause = error.cause
        assertTrue("expected StagedProgressReadException, got $cause", cause is StagedProgressReadException)
        assertEquals(StagedProgressReadFailure.MALFORMED, (cause as StagedProgressReadException).failure)
        assertTrue(harness.captured.isEmpty())
        assertTrue(harness.encoded.isEmpty())
        assertFalse(harness.events.contains("capture"))
        assertFalse(harness.events.contains("encode"))
        assertTrue("the progress read must run on the IO dispatcher", harness.events.contains("io-dispatch"))
        assertTrue(harness.events.indexOf("io-dispatch") < harness.events.indexOf("read-progress"))
        assertFalse(itemsCalled)
        assertFalse(attachmentsCalled)
        assertTrue(pendingFile.isFile)
        assertArrayEquals(before, pendingFile.readBytes())
    }

    @Test
    fun exportWithOversizedStagingFailsWithProgressReadFailedMessage() = runBlocking {
        RandomAccessFile(pendingFile, "rw").use { file ->
            file.setLength(ConfigBackupManager.MAX_BACKUP_BYTES.toLong() + 1L)
        }
        var itemsCalled = false
        var attachmentsCalled = false
        val harness = harness {
            restore.exportProgress(
                items = {
                    itemsCalled = true
                    emptyList()
                },
                attachments = {
                    attachmentsCalled = true
                    emptyList()
                },
                collapsedCollectionKeys = emptySet(),
                pinnedCollectionKeys = emptySet()
            )
        }

        val result = harness.export.export(includeReadingProgress = true)

        assertTrue("the export must fail for an oversized staging", result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue("expected ConfigBackupException, got $failure", failure is ConfigBackupException)
        val error = failure as ConfigBackupException
        assertEquals(strings[R.string.settings_backup_progress_read_failed], error.message)
        val cause = error.cause
        assertTrue("expected StagedProgressReadException, got $cause", cause is StagedProgressReadException)
        assertEquals(StagedProgressReadFailure.TOO_LARGE, (cause as StagedProgressReadException).failure)
        assertTrue(harness.captured.isEmpty())
        assertTrue(harness.encoded.isEmpty())
        assertFalse(itemsCalled)
        assertFalse(attachmentsCalled)
    }

    @Test
    fun exportWithoutProgressSkipsStagingEvenWhenItIsCorrupt() = runBlocking {
        pendingFile.writeText("{ this is not the staged progress")
        val before = pendingFile.readBytes()
        var readerCalled = false
        val events = mutableListOf<String>()
        val harness = harness(events) {
            events += "read-progress"
            readerCalled = true
            restore.exportProgress(
                items = { emptyList() },
                attachments = { emptyList() },
                collapsedCollectionKeys = emptySet(),
                pinnedCollectionKeys = emptySet()
            )
        }

        val encrypted = harness.export.export(includeReadingProgress = false).getOrThrow()

        assertFalse("an export without progress never reads the staging", readerCalled)
        assertFalse(harness.events.contains("read-progress"))
        assertEquals(listOf<ReadingProgressConfigBackup?>(null), harness.captured)
        assertNull(ConfigBackupManager.decode(encrypted, passphrase, strings).progress)
        assertTrue(pendingFile.isFile)
        assertArrayEquals(before, pendingFile.readBytes())
    }

    @Test
    fun exportWithUnreadableStagingLengthFailsBeforeCaptureAndEncodeWithProgressReadFailedMessage() = runBlocking {
        pendingFile.writeText("""{"userId":"111","items":[{"k":"ITEM_A","r":true,"t":5}]}""")
        val before = pendingFile.readBytes()
        val boom = IOException("staged length failed")
        val restore = ReadingProgressRestore(
            pendingFile = pendingFile,
            currentUserId = { "111" },
            library = store,
            groups = ReadingProgressGroups(
                collapsed = { emptySet() },
                pinned = { emptySet() },
                save = { _, _ -> }
            ),
            stagedLength = { throw boom }
        )
        val loaders = mutableListOf<String>()
        val harness = harness {
            restore.exportProgress(
                items = {
                    loaders += "items"
                    emptyList()
                },
                attachments = {
                    loaders += "attachments"
                    emptyList()
                },
                collapsedCollectionKeys = emptySet(),
                pinnedCollectionKeys = emptySet()
            )
        }

        val result = harness.export.export(includeReadingProgress = true)

        assertTrue("the export must fail when the staging length cannot be read", result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue("expected ConfigBackupException, got $failure", failure is ConfigBackupException)
        val error = failure as ConfigBackupException
        assertEquals(strings[R.string.settings_backup_progress_read_failed], error.message)
        val cause = error.cause
        assertTrue("expected StagedProgressReadException, got $cause", cause is StagedProgressReadException)
        val stagedError = cause as StagedProgressReadException
        assertEquals(StagedProgressReadFailure.UNREADABLE, stagedError.failure)
        assertSame(boom, stagedError.cause)
        assertFalse(
            "the message must not disclose the staging file name",
            stagedError.message.orEmpty().contains(pendingFile.name)
        )
        assertTrue(loaders.isEmpty())
        assertTrue(harness.captured.isEmpty())
        assertTrue(harness.encoded.isEmpty())
        assertFalse(harness.events.contains("capture"))
        assertFalse(harness.events.contains("encode"))
        assertTrue(pendingFile.isFile)
        assertArrayEquals(before, pendingFile.readBytes())
    }

    @Test
    fun exportWithUnreadableStagingReadFailsBeforeCaptureAndEncodeWithProgressReadFailedMessage() = runBlocking {
        pendingFile.writeText("""{"userId":"111","items":[{"k":"ITEM_A","r":true,"t":5}]}""")
        val before = pendingFile.readBytes()
        val boom = IOException("staged text read failed")
        val restore = ReadingProgressRestore(
            pendingFile = pendingFile,
            currentUserId = { "111" },
            library = store,
            groups = ReadingProgressGroups(
                collapsed = { emptySet() },
                pinned = { emptySet() },
                save = { _, _ -> }
            ),
            stagedText = { throw boom }
        )
        val loaders = mutableListOf<String>()
        val harness = harness {
            restore.exportProgress(
                items = {
                    loaders += "items"
                    emptyList()
                },
                attachments = {
                    loaders += "attachments"
                    emptyList()
                },
                collapsedCollectionKeys = emptySet(),
                pinnedCollectionKeys = emptySet()
            )
        }

        val result = harness.export.export(includeReadingProgress = true)

        assertTrue("the export must fail when the staging text cannot be read", result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue("expected ConfigBackupException, got $failure", failure is ConfigBackupException)
        val error = failure as ConfigBackupException
        assertEquals(strings[R.string.settings_backup_progress_read_failed], error.message)
        val cause = error.cause
        assertTrue("expected StagedProgressReadException, got $cause", cause is StagedProgressReadException)
        val stagedError = cause as StagedProgressReadException
        assertEquals(StagedProgressReadFailure.UNREADABLE, stagedError.failure)
        assertSame(boom, stagedError.cause)
        assertFalse(
            "the message must not disclose the staging file name",
            stagedError.message.orEmpty().contains(pendingFile.name)
        )
        assertTrue(loaders.isEmpty())
        assertTrue(harness.captured.isEmpty())
        assertTrue(harness.encoded.isEmpty())
        assertFalse(harness.events.contains("capture"))
        assertFalse(harness.events.contains("encode"))
        assertTrue(pendingFile.isFile)
        assertArrayEquals(before, pendingFile.readBytes())
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun harness(
        events: MutableList<String> = mutableListOf(),
        readProgress: suspend () -> ReadingProgressConfigBackup
    ): ExportHarness = ExportHarness(strings, prefs, passphrase, events, readProgress)

    private fun sampleProgress() = ReadingProgressConfigBackup(
        items = listOf(
            ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L),
            ReadingProgressItem(k = "ITEM_B", r = true, t = 2_000L),
            ReadingProgressItem(k = "ITEM_C", r = false, t = 3_000L)
        ),
        attachments = listOf(
            ReadingProgressAttachment(k = "ATT_A", p = 3, n = 10),
            ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20)
        )
    )

    private fun stagedProgress(): StagedProgress {
        val root = Json.parseToJsonElement(pendingFile.readText()).jsonObject
        return StagedProgress(
            userId = root.getValue("userId").jsonPrimitive.content,
            itemKeys = root["items"]?.jsonArray
                ?.map { it.jsonObject.getValue("k").jsonPrimitive.content }
                .orEmpty(),
            attachmentKeys = root["attachments"]?.jsonArray
                ?.map { it.jsonObject.getValue("k").jsonPrimitive.content }
                .orEmpty()
        )
    }

    private data class StagedProgress(
        val userId: String,
        val itemKeys: List<String>,
        val attachmentKeys: List<String>
    )

    private class ExportHarness(
        private val strings: AppStrings,
        private val prefs: AppPreferences,
        private val passphrase: CharArray,
        val events: MutableList<String>,
        private val readProgress: suspend () -> ReadingProgressConfigBackup
    ) {
        val captured = mutableListOf<ReadingProgressConfigBackup?>()
        val encoded = mutableListOf<ConfigBackupPayload>()
        val export = ConfigBackupExport(
            capture = { progress ->
                events += "capture"
                captured += progress
                ConfigBackupManager.capture(prefs, nowMillis = 1L, progress = progress)
            },
            encode = { payload ->
                events += "encode"
                encoded += payload
                ConfigBackupManager.encode(payload, passphrase, strings)
            },
            readProgress = { readProgress() },
            strings = strings,
            ioDispatcher = RecordingDispatcher(events, "io-dispatch"),
            workDispatcher = Dispatchers.Unconfined
        )
    }

    private class RecordingDispatcher(
        private val events: MutableList<String>,
        private val label: String
    ) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            events += label
            block.run()
        }
    }
}
