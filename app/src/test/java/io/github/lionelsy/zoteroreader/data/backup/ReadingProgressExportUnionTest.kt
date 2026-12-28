package io.github.lionelsy.zoteroreader.data.backup

import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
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

/**
 * The export side of the optional reading-progress section: the rows an earlier import still owes
 * are read strictly and only for the configured account, then merged with the local rows. Every
 * export is read-only: the staging file and its `.tmp` sibling stay byte-for-byte untouched.
 */
class ReadingProgressExportUnionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var store: TestProgressStore
    private lateinit var pendingFile: File
    private lateinit var restore: ReadingProgressRestore
    private var currentUserId: String? = "111"
    private var collapsed = emptySet<String>()
    private var pinned = emptySet<String>()
    private var groupSaves = 0

    @Before
    fun setUp() {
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

    // -------------------------------------------------------------------------
    // Reading the staging for an export
    // -------------------------------------------------------------------------

    @Test
    fun pendingForExportIsReadOnlySortsRowsAndIgnoresTemporaryFile() = runBlocking {
        currentUserId = "111"
        pendingFile.writeText(
            """
            {"userId":"111",
             "items":[{"k":"ITEM_B","r":true,"t":2000},{"k":"ITEM_A","r":true,"t":1000}],
             "attachments":[{"k":"ATT_B","p":7,"n":20},{"k":"ATT_A","p":3,"n":10}]}
            """.trimIndent()
        )
        val tempFile = File(tempFolder.root, pendingFile.name + ".tmp")
        tempFile.writeText("garbage left behind by a failed write")
        val pendingBefore = pendingFile.readBytes()
        val tempBefore = tempFile.readBytes()

        val exported = restore.pendingForExport()

        assertNotNull("a readable same-account staging is returned", exported)
        val progress = exported!!
        assertEquals(
            listOf(
                ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L),
                ReadingProgressItem(k = "ITEM_B", r = true, t = 2_000L)
            ),
            progress.items
        )
        assertEquals(
            listOf(
                ReadingProgressAttachment(k = "ATT_A", p = 3, n = 10),
                ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20)
            ),
            progress.attachments
        )
        assertEquals(emptyList<String>(), progress.collapsedCollectionKeys)
        assertEquals(emptyList<String>(), progress.pinnedCollectionKeys)
        assertArrayEquals("the staging must not be rewritten", pendingBefore, pendingFile.readBytes())
        assertArrayEquals("the .tmp sibling must be ignored", tempBefore, tempFile.readBytes())

        assertTrue(pendingFile.delete())
        assertNull("without the main file there is no staging", restore.pendingForExport())
    }

    @Test
    fun exportProgressWithNoStagingReturnsLocalRowsAndSortedGroups() = runBlocking {
        val result = export(
            items = {
                listOf(
                    ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 2_000L),
                    ReadingProgressItemRow("ITEM_A", isRead = true, lastReadAt = 1_000L)
                )
            },
            attachments = {
                listOf(
                    ReadingProgressAttachmentRow("ATT_B", lastReadPage = 7, totalPages = 20),
                    ReadingProgressAttachmentRow("ATT_A", lastReadPage = 3, totalPages = 12)
                )
            },
            collapsed = setOf("COLL_B", "COLL_A", " "),
            pinned = setOf("COLL_C")
        )

        assertEquals(
            listOf(
                ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L),
                ReadingProgressItem(k = "ITEM_B", r = false, t = 2_000L)
            ),
            result.items
        )
        assertEquals(
            listOf(
                ReadingProgressAttachment(k = "ATT_A", p = 3, n = 12),
                ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20)
            ),
            result.attachments
        )
        assertEquals(listOf("COLL_A", "COLL_B"), result.collapsedCollectionKeys)
        assertEquals(listOf("COLL_C"), result.pinnedCollectionKeys)
        assertFalse("an export must not create a staging file", pendingFile.exists())
        assertEquals(0, groupSaves)
    }

    @Test
    fun exportProgressIncludesSameAccountStagedRowsWhenTheLibraryIsEmpty() = runBlocking {
        stageSample()
        val before = pendingFile.readBytes()

        val result = export(
            items = { emptyList() },
            attachments = { emptyList() },
            collapsed = setOf("LOCAL_C"),
            pinned = setOf("LOCAL_P")
        )

        assertEquals(sampleItems(), result.items)
        assertEquals(sampleAttachments(), result.attachments)
        assertEquals(listOf("LOCAL_C"), result.collapsedCollectionKeys)
        assertEquals(listOf("LOCAL_P"), result.pinnedCollectionKeys)
        assertArrayEquals("the export must read the staging without rewriting it", before, pendingFile.readBytes())
        assertFalse(
            "an export must not leave a temporary file behind",
            File(tempFolder.root, pendingFile.name + ".tmp").exists()
        )
        assertEquals("only the restore saves the group state", 1, groupSaves)
    }

    @Test
    fun exportProgressMergesPartialLocalProgressWithStagedRows_localWins() = runBlocking {
        stageSample()
        val localItems: suspend () -> List<ReadingProgressItemRow> = {
            listOf(
                ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 9_999L),
                ReadingProgressItemRow("ITEM_D", isRead = true, lastReadAt = 4_000L)
            )
        }
        val localAttachments: suspend () -> List<ReadingProgressAttachmentRow> = {
            listOf(ReadingProgressAttachmentRow("ATT_A", lastReadPage = 5, totalPages = 42))
        }

        val first = export(items = localItems, attachments = localAttachments)
        val second = export(items = localItems, attachments = localAttachments)

        assertEquals(
            listOf(
                ReadingProgressItem(k = "ITEM_A", r = false, t = 9_999L),
                ReadingProgressItem(k = "ITEM_B", r = true, t = 2_000L),
                ReadingProgressItem(k = "ITEM_C", r = false, t = 3_000L),
                ReadingProgressItem(k = "ITEM_D", r = true, t = 4_000L)
            ),
            first.items
        )
        assertEquals(
            listOf(
                ReadingProgressAttachment(k = "ATT_A", p = 5, n = 42),
                ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20)
            ),
            first.attachments
        )
        assertEquals("no item key may be repeated", first.items.size, first.items.map { it.k }.toSet().size)
        assertEquals(
            "no attachment key may be repeated",
            first.attachments.size,
            first.attachments.map { it.k }.toSet().size
        )
        assertEquals("the same rows must always merge to the same section", first, second)
    }

    @Test
    fun exportProgressIgnoresNonPositiveLocalRowsSoStagedProgressSurvives() = runBlocking {
        stageSample()

        val result = export(
            items = {
                listOf(
                    ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L),
                    ReadingProgressItemRow("ITEM_B", isRead = true, lastReadAt = 0L)
                )
            },
            attachments = {
                listOf(ReadingProgressAttachmentRow("ATT_A", lastReadPage = 0, totalPages = 0))
            }
        )

        assertEquals(sampleItems(), result.items)
        assertEquals(sampleAttachments(), result.attachments)
    }

    @Test
    fun exportProgressIgnoresForeignOrOwnerlessStagingWithoutTouchingTheFile() = runBlocking {
        val localItems: suspend () -> List<ReadingProgressItemRow> = {
            listOf(ReadingProgressItemRow("ITEM_LOCAL", isRead = true, lastReadAt = 50L))
        }
        val noAttachments: suspend () -> List<ReadingProgressAttachmentRow> = { emptyList() }

        // ① The staging belongs to another account than the one the export runs for.
        currentUserId = "222"
        restore.restore(sampleProgress(), "222")
        currentUserId = "111"
        assertTrue(pendingFile.isFile)
        val foreignBefore = pendingFile.readBytes()

        val foreignResult = export(items = localItems, attachments = noAttachments)

        assertEquals(listOf(ReadingProgressItem(k = "ITEM_LOCAL", r = true, t = 50L)), foreignResult.items)
        assertEquals(emptyList<ReadingProgressAttachment>(), foreignResult.attachments)
        assertTrue(pendingFile.isFile)
        assertArrayEquals(foreignBefore, pendingFile.readBytes())
        assertFalse(foreignResult.items.any { it.k == "ITEM_X" || it.k == "ITEM_A" })

        // ② The staging names no owner at all.
        pendingFile.writeText("""{"userId":"   ","items":[{"k":"ITEM_X","r":true,"t":5}]}""")
        val ownerlessBefore = pendingFile.readBytes()

        val ownerlessResult = export(items = localItems, attachments = noAttachments)

        assertEquals(listOf(ReadingProgressItem(k = "ITEM_LOCAL", r = true, t = 50L)), ownerlessResult.items)
        assertEquals(emptyList<ReadingProgressAttachment>(), ownerlessResult.attachments)
        assertTrue(pendingFile.isFile)
        assertArrayEquals(ownerlessBefore, pendingFile.readBytes())
        assertFalse(ownerlessResult.items.any { it.k == "ITEM_X" || it.k == "ITEM_A" })
    }

    @Test
    fun exportProgressMatchesTrimmedAccountIds() = runBlocking {
        pendingFile.writeText("""{"userId":" 111 ","items":[{"k":"ITEM_T","r":true,"t":7}]}""")
        val before = pendingFile.readBytes()

        val result = export(items = { emptyList() }, attachments = { emptyList() })

        assertEquals(listOf(ReadingProgressItem(k = "ITEM_T", r = true, t = 7L)), result.items)
        assertEquals(emptyList<ReadingProgressAttachment>(), result.attachments)
        assertArrayEquals(before, pendingFile.readBytes())
    }

    // -------------------------------------------------------------------------
    // Strict failures stop the export before the library is queried
    // -------------------------------------------------------------------------

    @Test
    fun exportProgressRejectsCorruptStagingBeforeQueryingTheLibrary() = runBlocking {
        var itemsCalled = false
        var attachmentsCalled = false
        val items: suspend () -> List<ReadingProgressItemRow> = {
            itemsCalled = true
            emptyList()
        }
        val attachments: suspend () -> List<ReadingProgressAttachmentRow> = {
            attachmentsCalled = true
            emptyList()
        }

        pendingFile.writeText("{ this is not the staged progress")
        val truncatedBefore = pendingFile.readBytes()
        val truncated = stagedFailure(items = items, attachments = attachments)
        assertEquals(StagedProgressReadFailure.MALFORMED, truncated.failure)
        assertNotNull("the decode failure is kept as the cause", truncated.cause)
        assertFalse(itemsCalled)
        assertFalse(attachmentsCalled)
        assertTrue(pendingFile.isFile)
        assertArrayEquals(truncatedBefore, pendingFile.readBytes())

        pendingFile.writeText("""{"items":[]}""")
        val ownerlessBefore = pendingFile.readBytes()
        val missingOwner = stagedFailure(items = items, attachments = attachments)
        assertEquals(StagedProgressReadFailure.MALFORMED, missingOwner.failure)
        assertNotNull("the decode failure is kept as the cause", missingOwner.cause)
        assertFalse(itemsCalled)
        assertFalse(attachmentsCalled)
        assertTrue(pendingFile.isFile)
        assertArrayEquals(ownerlessBefore, pendingFile.readBytes())
    }

    @Test
    fun exportProgressRejectsNonRegularStagingPath() = runBlocking {
        assertTrue(pendingFile.mkdirs())
        var itemsCalled = false
        var attachmentsCalled = false

        val thrown = stagedFailure(
            items = {
                itemsCalled = true
                emptyList()
            },
            attachments = {
                attachmentsCalled = true
                emptyList()
            }
        )

        assertEquals(StagedProgressReadFailure.NOT_REGULAR_FILE, thrown.failure)
        assertFalse(itemsCalled)
        assertFalse(attachmentsCalled)
        assertTrue("a directory on the staging path must be left alone", pendingFile.isDirectory)
    }

    @Test
    fun exportProgressEnforcesTheBackupSizeLimitExactly() = runBlocking {
        var itemsCalled = false
        var attachmentsCalled = false
        val items: suspend () -> List<ReadingProgressItemRow> = {
            itemsCalled = true
            emptyList()
        }
        val attachments: suspend () -> List<ReadingProgressAttachmentRow> = {
            attachmentsCalled = true
            emptyList()
        }

        RandomAccessFile(pendingFile, "rw").use { file ->
            file.setLength(ConfigBackupManager.MAX_BACKUP_BYTES.toLong() + 1L)
        }
        val tooLarge = stagedFailure(items = items, attachments = attachments)
        assertEquals(StagedProgressReadFailure.TOO_LARGE, tooLarge.failure)
        assertFalse(itemsCalled)
        assertFalse(attachmentsCalled)

        assertTrue(pendingFile.delete())
        RandomAccessFile(pendingFile, "rw").use { file ->
            file.setLength(ConfigBackupManager.MAX_BACKUP_BYTES.toLong())
        }
        val atLimit = stagedFailure(items = items, attachments = attachments)
        assertEquals(
            "a staging exactly at the backup size limit is parsed, not refused as too large",
            StagedProgressReadFailure.MALFORMED,
            atLimit.failure
        )
        assertFalse(itemsCalled)
        assertFalse(attachmentsCalled)
    }

    @Test
    fun exportProgressRejectsStagingRowsThatTheBackupSchemaWouldReject() = runBlocking {
        var itemsCalled = false
        var attachmentsCalled = false
        val items: suspend () -> List<ReadingProgressItemRow> = {
            itemsCalled = true
            emptyList()
        }
        val attachments: suspend () -> List<ReadingProgressAttachmentRow> = {
            attachmentsCalled = true
            emptyList()
        }
        val invalidJson = listOf(
            """{"userId":"111","items":[{"k":"","r":true,"t":5}]}""",
            """{"userId":"111","items":[{"k":"ITEM_A","r":true,"t":0}]}""",
            """{"userId":"111","items":[{"k":"ITEM_A","r":true,"t":-1}]}""",
            """{"userId":"111","attachments":[{"k":"","p":1,"n":2}]}""",
            """{"userId":"111","attachments":[{"k":"ATT_A","p":0,"n":2}]}""",
            """{"userId":"111","attachments":[{"k":"ATT_A","p":1,"n":-1}]}""",
            """{"userId":"111","items":[{"k":"ITEM_A","r":true,"t":5},{"k":"ITEM_A","r":false,"t":6}]}""",
            """{"userId":"111","attachments":[{"k":"ATT_A","p":1,"n":2},{"k":"ATT_A","p":2,"n":3}]}"""
        )

        for (json in invalidJson) {
            pendingFile.writeText(json)
            val before = pendingFile.readBytes()
            val thrown = stagedFailure(items = items, attachments = attachments)

            assertEquals(
                "the boundary must reject the whole section strictly: $json",
                StagedProgressReadFailure.INVALID_ROWS,
                thrown.failure
            )
            assertFalse(itemsCalled)
            assertFalse(attachmentsCalled)
            assertArrayEquals("the staging file must stay untouched: $json", before, pendingFile.readBytes())
        }
    }

    // -------------------------------------------------------------------------
    // Ordering, round trip and merge rules
    // -------------------------------------------------------------------------

    @Test
    fun exportProgressReadsStagingBeforeQueryingTheLibrary() = runBlocking {
        stageSample()

        val result = export(
            items = {
                pendingFile.delete()
                listOf(ReadingProgressItemRow("ITEM_LOCAL", isRead = true, lastReadAt = 50L))
            },
            attachments = { emptyList() }
        )

        assertEquals(
            listOf(
                ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L),
                ReadingProgressItem(k = "ITEM_B", r = true, t = 2_000L),
                ReadingProgressItem(k = "ITEM_C", r = false, t = 3_000L),
                ReadingProgressItem(k = "ITEM_LOCAL", r = true, t = 50L)
            ),
            result.items
        )
        assertEquals(sampleAttachments(), result.attachments)
        assertFalse("the loader's deletion took effect after the snapshot", pendingFile.exists())
    }

    @Test
    fun reimportingTheExportedUnionThenBackfillRestoresEveryField() = runBlocking {
        stageSample()
        val exported = export(items = { emptyList() }, attachments = { emptyList() })
        assertEquals(sampleItems(), exported.items)
        assertEquals(sampleAttachments(), exported.attachments)

        val report = restore.restore(exported, "111")

        assertEquals(ReadingProgressRestoreReport.Applied(pendingItems = 3, pendingAttachments = 2), report)
        assertTrue(pendingFile.isFile)
        val staged = stagedProgress()
        assertEquals("111", staged.userId)
        assertEquals(listOf("ITEM_A", "ITEM_B", "ITEM_C"), staged.itemKeys)
        assertEquals(listOf("ATT_A", "ATT_B"), staged.attachmentKeys)

        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.items["ITEM_B"] = ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 0L)
        store.items["ITEM_C"] = ReadingProgressItemRow("ITEM_C", isRead = false, lastReadAt = 0L)
        store.attachments["ATT_A"] = ReadingProgressAttachmentRow("ATT_A", lastReadPage = 0, totalPages = 0)
        store.attachments["ATT_B"] = ReadingProgressAttachmentRow("ATT_B", lastReadPage = 0, totalPages = 0)
        restore.restorePendingAfterSync()

        assertEquals(
            listOf(
                ReadingProgressItemRow("ITEM_A", isRead = true, lastReadAt = 1_000L),
                ReadingProgressItemRow("ITEM_B", isRead = true, lastReadAt = 2_000L),
                ReadingProgressItemRow("ITEM_C", isRead = false, lastReadAt = 3_000L)
            ),
            listOf(store.items.getValue("ITEM_A"), store.items.getValue("ITEM_B"), store.items.getValue("ITEM_C"))
        )
        assertEquals(ReadingProgressAttachmentRow("ATT_A", 3, 10), store.attachments["ATT_A"])
        assertEquals(ReadingProgressAttachmentRow("ATT_B", 7, 20), store.attachments["ATT_B"])
        assertFalse("everything matched: the staging goes away", pendingFile.exists())
    }

    @Test
    fun mergeReadingProgressMatchesTheFourArgumentOutputWithoutPending() {
        val localItems = listOf(
            ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 2_000L),
            ReadingProgressItemRow("ITEM_A", isRead = true, lastReadAt = 1_000L)
        )
        val localAttachments = listOf(
            ReadingProgressAttachmentRow("ATT_B", lastReadPage = 7, totalPages = 20),
            ReadingProgressAttachmentRow("ATT_A", lastReadPage = 3, totalPages = 12)
        )
        val collapsedKeys = setOf("COLL_B", "COLL_A", " ")
        val pinnedKeys = setOf("COLL_C")

        val expected = ConfigBackupManager.readingProgress(localItems, localAttachments, collapsedKeys, pinnedKeys)
        assertEquals(
            "pending=null must reproduce the four-argument section exactly",
            expected,
            ConfigBackupManager.mergeReadingProgress(
                items = localItems,
                attachments = localAttachments,
                collapsedCollectionKeys = collapsedKeys,
                pinnedCollectionKeys = pinnedKeys,
                pending = null
            )
        )
        assertEquals(
            "omitting pending must use the null default",
            expected,
            ConfigBackupManager.mergeReadingProgress(
                items = localItems,
                attachments = localAttachments,
                collapsedCollectionKeys = collapsedKeys,
                pinnedCollectionKeys = pinnedKeys
            )
        )

        val pending = ReadingProgressConfigBackup(
            items = listOf(
                ReadingProgressItem(k = "ITEM_C", r = false, t = 3_000L),
                ReadingProgressItem(k = "ITEM_A", r = false, t = 1_000L)
            ),
            attachments = listOf(
                ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20),
                ReadingProgressAttachment(k = "ATT_A", p = 3, n = 10)
            )
        )
        val mergedLocalItems = listOf(
            ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 9_999L),
            ReadingProgressItemRow("ITEM_D", isRead = true, lastReadAt = 4_000L)
        )
        val mergedLocalAttachments = listOf(
            ReadingProgressAttachmentRow("ATT_A", lastReadPage = 5, totalPages = 42)
        )

        val merged = ConfigBackupManager.mergeReadingProgress(
            items = mergedLocalItems,
            attachments = mergedLocalAttachments,
            collapsedCollectionKeys = collapsedKeys,
            pinnedCollectionKeys = pinnedKeys,
            pending = pending
        )

        assertEquals(
            listOf(
                ReadingProgressItem(k = "ITEM_A", r = false, t = 9_999L),
                ReadingProgressItem(k = "ITEM_C", r = false, t = 3_000L),
                ReadingProgressItem(k = "ITEM_D", r = true, t = 4_000L)
            ),
            merged.items
        )
        assertEquals(
            listOf(
                ReadingProgressAttachment(k = "ATT_A", p = 5, n = 42),
                ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20)
            ),
            merged.attachments
        )
        assertEquals(listOf("COLL_A", "COLL_B"), merged.collapsedCollectionKeys)
        assertEquals(listOf("COLL_C"), merged.pinnedCollectionKeys)

        val reversed = ConfigBackupManager.mergeReadingProgress(
            items = mergedLocalItems.reversed(),
            attachments = mergedLocalAttachments.reversed(),
            collapsedCollectionKeys = collapsedKeys,
            pinnedCollectionKeys = pinnedKeys,
            pending = pending.copy(
                items = pending.items.reversed(),
                attachments = pending.attachments.reversed()
            )
        )
        assertEquals("the input order must not change the merged section", merged, reversed)
    }

    @Test
    fun mergeReadingProgressDropsInvalidAndDuplicatePendingRows() {
        val pending = ReadingProgressConfigBackup(
            items = listOf(
                ReadingProgressItem(k = "ITEM_C", r = false, t = 3_000L),
                ReadingProgressItem(k = "ITEM_C", r = true, t = 4_000L),
                ReadingProgressItem(k = "ITEM_A", r = false, t = 1_000L),
                ReadingProgressItem(k = "ITEM_A", r = true, t = 1_111L),
                ReadingProgressItem(k = "ITEM_B", r = true, t = 2_222L),
                ReadingProgressItem(k = " ", r = true, t = 5L),
                ReadingProgressItem(k = "ITEM_ZERO", r = true, t = 0L)
            ),
            attachments = listOf(
                ReadingProgressAttachment(k = "ATT_A", p = 3, n = 10),
                ReadingProgressAttachment(k = "ATT_A", p = 4, n = 40),
                ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20),
                ReadingProgressAttachment(k = "ATT_NEG", p = 1, n = -1),
                ReadingProgressAttachment(k = "ATT_ZERO", p = 0, n = 0),
                ReadingProgressAttachment(k = "", p = 1, n = 1)
            )
        )
        val localItems = listOf(
            ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 9_999L),
            ReadingProgressItemRow("ITEM_B", isRead = true, lastReadAt = 0L)
        )
        val localAttachments = listOf(
            ReadingProgressAttachmentRow("ATT_A", lastReadPage = 5, totalPages = 42)
        )

        val merged = ConfigBackupManager.mergeReadingProgress(
            items = localItems,
            attachments = localAttachments,
            collapsedCollectionKeys = setOf("COLL_B", " ", "COLL_A"),
            pinnedCollectionKeys = setOf("P2", " ", "P1"),
            pending = pending
        )

        assertEquals(
            listOf(
                ReadingProgressItem(k = "ITEM_A", r = false, t = 9_999L),
                ReadingProgressItem(k = "ITEM_B", r = true, t = 2_222L),
                ReadingProgressItem(k = "ITEM_C", r = false, t = 3_000L)
            ),
            merged.items
        )
        assertEquals(
            listOf(
                ReadingProgressAttachment(k = "ATT_A", p = 5, n = 42),
                ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20)
            ),
            merged.attachments
        )
        assertEquals(listOf("COLL_A", "COLL_B"), merged.collapsedCollectionKeys)
        assertEquals(listOf("P1", "P2"), merged.pinnedCollectionKeys)
        assertTrue("every exported item must keep a positive read time", merged.items.all { it.t > 0L })
        assertTrue(
            "every exported attachment must keep a positive page and a non-negative total",
            merged.attachments.all { it.p > 0 && it.n >= 0 }
        )
    }

    @Test
    fun exportProgressPropagatesALoaderFailureWithoutTouchingTheStaging() = runBlocking {
        stageSample()
        val before = pendingFile.readBytes()
        val boom = IOException("library read failed")

        var thrown: Exception? = null
        try {
            export(
                items = { throw boom },
                attachments = { emptyList() },
                collapsed = emptySet(),
                pinned = emptySet()
            )
        } catch (e: Exception) {
            thrown = e
        }

        assertSame(boom, thrown)
        assertArrayEquals(before, pendingFile.readBytes())
        assertTrue(pendingFile.isFile)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun sampleProgress() = ReadingProgressConfigBackup(
        items = sampleItems(),
        attachments = sampleAttachments()
    )

    private fun sampleItems() = listOf(
        ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L),
        ReadingProgressItem(k = "ITEM_B", r = true, t = 2_000L),
        ReadingProgressItem(k = "ITEM_C", r = false, t = 3_000L)
    )

    private fun sampleAttachments() = listOf(
        ReadingProgressAttachment(k = "ATT_A", p = 3, n = 10),
        ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20)
    )

    private suspend fun stageSample() {
        restore.restore(sampleProgress(), "111")
    }

    private suspend fun export(
        items: suspend () -> List<ReadingProgressItemRow> = { emptyList() },
        attachments: suspend () -> List<ReadingProgressAttachmentRow> = { emptyList() },
        collapsed: Set<String> = emptySet(),
        pinned: Set<String> = emptySet()
    ): ReadingProgressConfigBackup = restore.exportProgress(
        items = items,
        attachments = attachments,
        collapsedCollectionKeys = collapsed,
        pinnedCollectionKeys = pinned
    )

    private suspend fun stagedFailure(
        items: suspend () -> List<ReadingProgressItemRow> = { emptyList() },
        attachments: suspend () -> List<ReadingProgressAttachmentRow> = { emptyList() }
    ): StagedProgressReadException {
        val thrown = try {
            export(items = items, attachments = attachments)
            null
        } catch (e: StagedProgressReadException) {
            e
        }
        assertNotNull("expected StagedProgressReadException", thrown)
        return thrown!!
    }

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
}
