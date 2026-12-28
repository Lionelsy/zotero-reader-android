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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The rules of the optional reading-progress section, driven against a fake library, a temporary
 * "filesDir" and mutable group preferences instead of Room, Android and the application.
 *
 * The import writes progress only for the account that made the backup, applies the group state
 * immediately, writes what the library already has and stages the rest in a private JSON file.
 * A successful sync runs the pass again, writes the rows it just added and drops exactly the keys
 * it matched. The file is the only copy of the staged rows, so a corrupt one must read as "no
 * staging" and a changed account must drop it rather than write it into another library.
 */
class ReadingProgressRestoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var store: FakeStore
    private lateinit var pendingFile: File
    private lateinit var restore: ReadingProgressRestore
    private var currentUserId: String? = "111"
    private var collapsed = emptySet<String>()
    private var pinned = emptySet<String>()
    private var groupSaves = 0

    @Before
    fun setUp() {
        store = FakeStore()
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
    fun healthReexportPending() = runBlocking {
        val original = sampleProgress(collapsedKeys = emptyList(), pinnedKeys = emptyList())
        restore.restore(original, "111")
        assertTrue(pendingFile.isFile)
        val stagedBefore = pendingFile.readBytes()
        val exported = ConfigBackupManager.readingProgress(emptyList(), emptyList(), collapsed, pinned)
        println("inPending=${original.items.size}+${original.attachments.size} inExport=${exported.items.size}+${exported.attachments.size}")
        restore.restore(exported, "111")
        assertTrue("staging lost after reimporting an empty export", pendingFile.isFile)
        assertArrayEquals(stagedBefore, pendingFile.readBytes())
        val staged = stagedProgress()
        assertEquals("111", staged.userId)
        assertEquals(listOf("ITEM_A", "ITEM_B", "ITEM_C"), staged.itemKeys)
        assertEquals(listOf("ATT_A", "ATT_B"), staged.attachmentKeys)
    }

    @Test
    fun emptyProgressSectionFromTheSameAccountKeepsTheExistingStaging() = runBlocking {
        restore.restore(sampleProgress(), "111")
        val savesBefore = groupSaves
        val stagedBefore = pendingFile.readBytes()

        val report = restore.restore(
            ReadingProgressConfigBackup(collapsedCollectionKeys = listOf("C3")),
            "111"
        )

        assertEquals(ReadingProgressRestoreReport.Applied(0, 0), report)
        assertTrue("staging must survive an empty progress section", pendingFile.isFile)
        assertArrayEquals(stagedBefore, pendingFile.readBytes())
        assertEquals("the empty section still saves the group state once", savesBefore + 1, groupSaves)
        assertEquals(setOf("C2", "C3"), collapsed)
        assertEquals(setOf("P2"), pinned)
        assertTrue(store.itemWrites.isEmpty())
        assertTrue(store.attachmentWrites.isEmpty())
    }

    @Test
    fun emptyProgressSectionWithThrowingGroupSaveReportsFailedAndKeepsTheStaging() = runBlocking {
        restore.restore(sampleProgress(), "111")
        val before = pendingFile.readBytes()
        val failing = ReadingProgressRestore(
            pendingFile = pendingFile,
            currentUserId = { "111" },
            library = store,
            groups = ReadingProgressGroups(
                collapsed = { collapsed },
                pinned = { pinned },
                save = { _, _ -> throw IllegalStateException("group store failed") }
            )
        )
        var applied = 0

        val report = failing.restore(
            ReadingProgressConfigBackup(collapsedCollectionKeys = listOf("C3")),
            "111"
        ) { _, _ -> applied++ }

        assertEquals(ReadingProgressRestoreReport.Failed, report)
        assertTrue(pendingFile.isFile)
        assertArrayEquals(before, pendingFile.readBytes())
        assertEquals(1, groupSaves)
        assertEquals(0, applied)
        assertEquals(setOf("C2"), collapsed)
        assertEquals(setOf("P2"), pinned)
    }

    @Test
    fun aNewImportWithRowsStillReplacesTheStaging_andMatchingEveryLocalRowClearsIt() = runBlocking {
        restore.restore(sampleProgress(), "111")
        val newer = sampleProgress(
            items = listOf(ReadingProgressItem(k = "ITEM_NEW", r = true, t = 42L)),
            attachments = emptyList()
        )

        restore.restore(newer, "111")

        val staged = stagedProgress()
        assertEquals(listOf("ITEM_NEW"), staged.itemKeys)
        assertEquals(emptyList<String>(), staged.attachmentKeys)

        store.items["ITEM_NEW"] = ReadingProgressItemRow("ITEM_NEW", isRead = false, lastReadAt = 0L)
        val report = restore.restore(newer, "111")

        assertFalse("everything matched: the staging goes away", pendingFile.exists())
        assertEquals(
            ReadingProgressItemRow("ITEM_NEW", isRead = true, lastReadAt = 42L),
            store.items["ITEM_NEW"]
        )
        assertEquals(ReadingProgressRestoreReport.Applied(), report)
    }

    // -------------------------------------------------------------------------
    // Import: the group state and the rows the library already has
    // -------------------------------------------------------------------------

    @Test
    fun afterAClearAll_theGroupUnionIsAppliedImmediately() = runBlocking {
        var flows: Pair<Set<String>, Set<String>>? = null

        val report = restore.restore(
            progress = sampleProgress(
                collapsedKeys = listOf("C1", "C2"),
                pinnedKeys = listOf("P2")
            ),
            backupUserId = "111",
            onGroupsApplied = { newCollapsed, newPinned -> flows = newCollapsed to newPinned }
        )

        assertEquals(setOf("C1", "C2"), collapsed)
        assertEquals(setOf("P2"), pinned)
        assertEquals(1, groupSaves)
        assertEquals(setOf("C1", "C2") to setOf("P2"), flows)
        assertEquals(ReadingProgressRestoreReport.Applied(pendingItems = 3, pendingAttachments = 2), report)
    }

    @Test
    fun theGroupUnionKeepsTheLocalEntriesWhenTheBackupBringsItsOwn() = runBlocking {
        collapsed = setOf("LOCAL_C")
        pinned = setOf("LOCAL_P")

        restore.restore(
            progress = sampleProgress(
                collapsedKeys = listOf("C2"),
                pinnedKeys = listOf("P2")
            ),
            backupUserId = "111"
        )

        assertEquals("an import adds to the local group state, it does not replace it", setOf("LOCAL_C", "C2"), collapsed)
        assertEquals(setOf("LOCAL_P", "P2"), pinned)
    }

    @Test
    fun aMatchingImportWritesTheRowsItFound_andStagesTheRestInAPrivateFile() = runBlocking {
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.attachments["ATT_A"] = ReadingProgressAttachmentRow("ATT_A", lastReadPage = 0, totalPages = 0)

        val report = restore.restore(sampleProgress(), backupUserId = "111")

        assertEquals(ReadingProgressRestoreReport.Applied(pendingItems = 2, pendingAttachments = 1), report)
        assertEquals(ReadingProgressItemRow("ITEM_A", isRead = true, lastReadAt = 1_000L), store.items["ITEM_A"])
        assertEquals(ReadingProgressAttachmentRow("ATT_A", 3, 10), store.attachments["ATT_A"])
        assertEquals(listOf("ITEM_A"), store.itemWrites.map { it.k })
        assertEquals(listOf("ATT_A"), store.attachmentWrites.map { it.k })

        assertTrue("the rest stays beside the app's files", pendingFile.isFile)
        assertEquals(tempFolder.root, pendingFile.parentFile)
        assertFalse("the atomic write must not leave its temporary file behind", tempFile().exists())

        val staged = stagedProgress()
        assertEquals("111", staged.userId)
        assertEquals(listOf("ITEM_B", "ITEM_C"), staged.itemKeys)
        assertEquals(listOf("ATT_B"), staged.attachmentKeys)
    }

    @Test
    fun aSuccessfulSyncFillsInTheStagedRowsAndDeletesTheFile() = runBlocking {
        assertEquals(
            ReadingProgressRestoreReport.Applied(pendingItems = 3, pendingAttachments = 2),
            restore.restore(sampleProgress(), backupUserId = "111")
        )
        assertTrue(pendingFile.isFile)

        // What a successful sync leaves behind: the rows the backup named now exist.
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.items["ITEM_B"] = ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 0L)
        store.items["ITEM_C"] = ReadingProgressItemRow("ITEM_C", isRead = false, lastReadAt = 0L)
        store.attachments["ATT_A"] = ReadingProgressAttachmentRow("ATT_A", 0, 0)
        store.attachments["ATT_B"] = ReadingProgressAttachmentRow("ATT_B", 0, 0)
        store.itemWrites.clear()
        store.attachmentWrites.clear()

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
        assertEquals(listOf("ITEM_A", "ITEM_B", "ITEM_C"), store.itemWrites.map { it.k })
        assertEquals(listOf("ATT_A", "ATT_B"), store.attachmentWrites.map { it.k })
        assertFalse("nothing is left to stage", pendingFile.exists())
    }

    @Test
    fun localProgressIsKeptAndCountsAsMatched_ratherThanBeingOverwritten() = runBlocking {
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 9_999L)
        store.attachments["ATT_A"] = ReadingProgressAttachmentRow("ATT_A", lastReadPage = 5, totalPages = 42)

        val report = restore.restore(sampleProgress(), backupUserId = "111")

        assertEquals(ReadingProgressRestoreReport.Applied(pendingItems = 2, pendingAttachments = 1), report)
        assertEquals("a local read mark always wins", 9_999L, store.items.getValue("ITEM_A").lastReadAt)
        assertFalse(store.items.getValue("ITEM_A").isRead)
        assertEquals("a local page always wins", 5, store.attachments.getValue("ATT_A").lastReadPage)
        assertEquals(42, store.attachments.getValue("ATT_A").totalPages)
        assertEquals("matched rows are not written at all", emptyList<String>(), store.itemWrites.map { it.k })
        assertEquals(emptyList<String>(), store.attachmentWrites.map { it.k })

        val staged = stagedProgress()
        assertEquals(listOf("ITEM_B", "ITEM_C"), staged.itemKeys)
        assertEquals(listOf("ATT_B"), staged.attachmentKeys)
    }

    // -------------------------------------------------------------------------
    // The account rule
    // -------------------------------------------------------------------------

    @Test
    fun aNewImportReplacesTheStagingOfThePreviousOne() = runBlocking {
        restore.restore(sampleProgress(), backupUserId = "111")

        // A second import for the same account carries a different set of rows.
        restore.restore(
            progress = sampleProgress(
                items = listOf(ReadingProgressItem(k = "ITEM_NEW", r = true, t = 42L)),
                attachments = emptyList()
            ),
            backupUserId = "111"
        )

        val staged = stagedProgress()
        assertEquals("the new import's rows replace the old ones", listOf("ITEM_NEW"), staged.itemKeys)
        assertEquals(emptyList<String>(), staged.attachmentKeys)
    }

    @Test
    fun aBackupWithoutProgressNeverTouchesTheStaging() = runBlocking {
        restore.restore(sampleProgress(), backupUserId = "111")
        val staged = pendingFile.readText()
        store.itemWrites.clear()
        store.attachmentWrites.clear()
        val savesBefore = groupSaves

        assertEquals(
            ReadingProgressRestoreReport.NotIncluded,
            restore.restore(progress = null, backupUserId = "111")
        )

        assertEquals("a version 1 or opted-out backup says nothing about progress", staged, pendingFile.readText())
        assertEquals(emptyList<String>(), store.itemWrites.map { it.k })
        assertEquals(emptyList<String>(), store.attachmentWrites.map { it.k })
        assertEquals(savesBefore, groupSaves)
    }

    @Test
    fun anotherAccountOrNoOwner_isNeitherAppliedNorStaged_andLeavesAnOlderStagingAlone() = runBlocking {
        // An earlier import staged rows for account 111.
        restore.restore(sampleProgress(), backupUserId = "111")
        val older = pendingFile.readText()
        val groupsBefore = collapsed to pinned
        val savesBefore = groupSaves

        currentUserId = "222"
        assertEquals(
            ReadingProgressRestoreReport.ForeignAccount,
            restore.restore(sampleProgress(), backupUserId = "111")
        )
        assertEquals("another account's progress must not be applied", emptyList<String>(), store.itemWrites.map { it.k })
        assertEquals("its group state must not be applied either", groupsBefore, collapsed to pinned)
        assertEquals(savesBefore, groupSaves)
        assertEquals("the older staging is not replaced", older, pendingFile.readText())

        // A backup that names no account at all is refused the same way.
        pendingFile.delete()
        currentUserId = "111"
        assertEquals(
            ReadingProgressRestoreReport.ForeignAccount,
            restore.restore(sampleProgress(), backupUserId = "   ")
        )
        assertEquals("no staging is written without an owner", false, pendingFile.exists())
    }

    @Test
    fun aChangedAccountBeforeTheBackfillDropsTheStagingInsteadOfWritingIt() = runBlocking {
        restore.restore(sampleProgress(), backupUserId = "111")
        assertTrue(pendingFile.isFile)

        currentUserId = "222"
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.attachments["ATT_A"] = ReadingProgressAttachmentRow("ATT_A", 0, 0)

        restore.restorePendingAfterSync()

        assertEquals("nothing may be written into another account's library", emptyList<String>(), store.itemWrites.map { it.k })
        assertEquals(emptyList<String>(), store.attachmentWrites.map { it.k })
        assertFalse("the staging belongs to a library this device no longer has", pendingFile.exists())
    }

    // -------------------------------------------------------------------------
    // A staging file is the only copy: damage and partial matches must not lose it
    // -------------------------------------------------------------------------

    @Test
    fun aCorruptStagingFileCountsAsNoStaging_andDoesNotThrow() = runBlocking {
        pendingFile.writeText("{ this is not the staged progress")

        restore.restorePendingAfterSync()

        assertEquals(emptyList<String>(), store.itemWrites.map { it.k })
        assertEquals(emptyList<String>(), store.attachmentWrites.map { it.k })
    }

    @Test
    fun discardingTheStagingAlsoRemovesAStaleTemporaryFile() = runBlocking {
        pendingFile.writeText("""{"userId":"111"}""")
        tempFile().writeText("half a write")

        restore.discardPending()

        assertFalse("the staging is gone", pendingFile.exists())
        assertFalse("a temporary file left by a failed write goes with it", tempFile().exists())
    }

    @Test
    fun aCompletedBackfillAlsoRemovesAStaleTemporaryFile() = runBlocking {
        restore.restore(
            progress = sampleProgress(
                items = listOf(ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L)),
                attachments = emptyList()
            ),
            backupUserId = "111"
        )
        tempFile().writeText("half a write")

        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        restore.restorePendingAfterSync()

        assertFalse("everything matched: the staging goes away", pendingFile.exists())
        assertFalse("and so does a temporary file left behind by an earlier write", tempFile().exists())
    }

    @Test
    fun theBackfillDropsOnlyTheKeysItMatched() = runBlocking {
        restore.restore(sampleProgress(), backupUserId = "111")

        // The sync added only some of the rows.
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.attachments["ATT_B"] = ReadingProgressAttachmentRow("ATT_B", 0, 0)

        restore.restorePendingAfterSync()

        assertTrue("a sync that added some rows must not empty the staging", pendingFile.isFile)
        val partlyStaged = stagedProgress()
        assertEquals("111", partlyStaged.userId)
        assertEquals(listOf("ITEM_B", "ITEM_C"), partlyStaged.itemKeys)
        assertEquals(listOf("ATT_A"), partlyStaged.attachmentKeys)
        assertEquals(listOf("ITEM_A"), store.itemWrites.map { it.k })
        assertEquals(listOf("ATT_B"), store.attachmentWrites.map { it.k })

        // The next successful sync added the rest.
        store.items["ITEM_B"] = ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 0L)
        store.items["ITEM_C"] = ReadingProgressItemRow("ITEM_C", isRead = false, lastReadAt = 0L)
        store.attachments["ATT_A"] = ReadingProgressAttachmentRow("ATT_A", 0, 0)
        restore.restorePendingAfterSync()

        assertEquals(2_000L, store.items.getValue("ITEM_B").lastReadAt)
        assertEquals(3_000L, store.items.getValue("ITEM_C").lastReadAt)
        assertEquals(3, store.attachments.getValue("ATT_A").lastReadPage)
        assertFalse("everything matched: the file goes away", pendingFile.exists())
    }

    @Test
    fun aClearAllFollowedByAReimportStillRoundTrips() = runBlocking {
        // First import on a library that already has every row: applied, nothing staged.
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.items["ITEM_B"] = ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 0L)
        store.items["ITEM_C"] = ReadingProgressItemRow("ITEM_C", isRead = false, lastReadAt = 0L)
        store.attachments["ATT_A"] = ReadingProgressAttachmentRow("ATT_A", 0, 0)
        store.attachments["ATT_B"] = ReadingProgressAttachmentRow("ATT_B", 0, 0)
        assertEquals(
            ReadingProgressRestoreReport.Applied(),
            restore.restore(sampleProgress(), backupUserId = "111")
        )
        assertFalse(pendingFile.exists())

        // Clear all data: the library, the group state and the staging go.
        store.items.clear()
        store.attachments.clear()
        collapsed = emptySet()
        pinned = emptySet()
        restore.discardPending()

        // Import the same backup again: the groups come back and every row is staged.
        assertEquals(
            ReadingProgressRestoreReport.Applied(pendingItems = 3, pendingAttachments = 2),
            restore.restore(sampleProgress(), backupUserId = "111")
        )
        assertEquals(setOf("C2"), collapsed)
        assertEquals(setOf("P2"), pinned)

        // A sync re-adds the rows and the backfill completes the round trip.
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.items["ITEM_B"] = ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 0L)
        store.items["ITEM_C"] = ReadingProgressItemRow("ITEM_C", isRead = false, lastReadAt = 0L)
        store.attachments["ATT_A"] = ReadingProgressAttachmentRow("ATT_A", 0, 0)
        store.attachments["ATT_B"] = ReadingProgressAttachmentRow("ATT_B", 0, 0)
        restore.restorePendingAfterSync()

        assertEquals(1_000L, store.items.getValue("ITEM_A").lastReadAt)
        assertEquals(2_000L, store.items.getValue("ITEM_B").lastReadAt)
        assertEquals(3_000L, store.items.getValue("ITEM_C").lastReadAt)
        assertEquals(3, store.attachments.getValue("ATT_A").lastReadPage)
        assertEquals(7, store.attachments.getValue("ATT_B").lastReadPage)
        assertFalse(pendingFile.exists())
    }

    // -------------------------------------------------------------------------
    // Failures stay in the report
    // -------------------------------------------------------------------------

    @Test
    fun aLibraryReadFailureIsReportedAsFailed_andKeepsEveryRowStaged() = runBlocking {
        collapsed = setOf("LOCAL_C")
        pinned = setOf("LOCAL_P")
        store.failReadsWith = IllegalStateException("database unavailable")
        var groupsApplied = false

        val report = restore.restore(
            progress = sampleProgress(),
            backupUserId = "111",
            onGroupsApplied = { _, _ -> groupsApplied = true }
        )

        assertEquals(ReadingProgressRestoreReport.Failed, report)
        assertEquals(emptyList<String>(), store.itemWrites.map { it.k })
        // The rows were staged before the library was read: a failure must not lose the only copy
        // of the progress the next successful sync would write.
        assertTrue("a failed pass keeps the staged rows", pendingFile.isFile)
        val staged = stagedProgress()
        assertEquals(listOf("ITEM_A", "ITEM_B", "ITEM_C"), staged.itemKeys)
        assertEquals(listOf("ATT_A", "ATT_B"), staged.attachmentKeys)
        assertGroupStateUnchanged(groupsApplied)
    }

    @Test
    fun aFailedLibraryWriteIsReportedAsFailed_andLeavesTheGroupStateAlone() = runBlocking {
        collapsed = setOf("LOCAL_C")
        pinned = setOf("LOCAL_P")
        // ITEM_A exists locally and is still unread, so applyRows reaches writeItem.
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.failWritesWith = IllegalStateException("database write failed")
        var groupsApplied = false

        val report = restore.restore(
            progress = sampleProgress(),
            backupUserId = "111",
            onGroupsApplied = { _, _ -> groupsApplied = true }
        )

        assertEquals(ReadingProgressRestoreReport.Failed, report)
        assertEquals("the failed write must be the only row attempted", listOf("ITEM_A"), store.itemWrites.map { it.k })
        assertGroupStateUnchanged(groupsApplied)
        assertTrue("the rows staged before the failed write are kept", pendingFile.isFile)
    }

    @Test
    fun aFailureWhileRestagingTheRemainingRowsLeavesTheGroupStateAlone() = runBlocking {
        collapsed = setOf("LOCAL_C")
        pinned = setOf("LOCAL_P")
        // Let every item write succeed, then make the second staging write fail: the first staging
        // succeeded before applyRows, the remaining rows are written back after it.
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        store.items["ITEM_B"] = ReadingProgressItemRow("ITEM_B", isRead = false, lastReadAt = 0L)
        store.onItemWrite = {
            // An empty directory at the temporary file's path makes FileOutputStream fail while
            // the remaining rows still need staging.
            tempFile().mkdirs()
        }
        var groupsApplied = false

        val report = restore.restore(
            progress = sampleProgress(),
            backupUserId = "111",
            onGroupsApplied = { _, _ -> groupsApplied = true }
        )

        assertEquals(ReadingProgressRestoreReport.Failed, report)
        assertEquals("both local rows were written before the restaging", listOf("ITEM_A", "ITEM_B"), store.itemWrites.map { it.k })
        assertGroupStateUnchanged(groupsApplied)
    }

    @Test
    fun aFailedStagingWriteIsReportedAsFailed_andLeavesTheGroupStateAlone() = runBlocking {
        collapsed = setOf("LOCAL_C")
        pinned = setOf("LOCAL_P")
        // A directory on the temporary path makes the staging write fail before any row is
        // applied; the group state is saved last, so the failure must leave it as it was.
        assertTrue("the fixture must block the temporary file", tempFile().mkdirs())
        store.items["ITEM_A"] = ReadingProgressItemRow("ITEM_A", isRead = false, lastReadAt = 0L)
        var groupsApplied = false

        val report = restore.restore(
            progress = sampleProgress(),
            backupUserId = "111",
            onGroupsApplied = { _, _ -> groupsApplied = true }
        )

        assertEquals(ReadingProgressRestoreReport.Failed, report)
        assertEquals("a failed restore must not change the collapsed groups", setOf("LOCAL_C"), collapsed)
        assertEquals("a failed restore must not change the pinned groups", setOf("LOCAL_P"), pinned)
        assertEquals("the preferences must not be saved either", 0, groupSaves)
        assertFalse("the ViewModel's flows must not publish groups the import did not keep", groupsApplied)
        assertEquals("a failed staging write must not write any row", emptyList<String>(), store.itemWrites.map { it.k })
        assertEquals(emptyList<String>(), store.attachmentWrites.map { it.k })
    }

    @Test
    fun aBackfillAfterALibraryFailureLeavesTheStagingForTheNextSync() = runBlocking {
        restore.restore(sampleProgress(), backupUserId = "111")
        val stagedBefore = pendingFile.readText()

        store.failReadsWith = IllegalStateException("database unavailable")
        restore.restorePendingAfterSync()

        assertEquals("the next successful sync must still find the rows", stagedBefore, pendingFile.readText())
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    /** Every failure path must leave the sidebar exactly as the import found it. */
    private fun assertGroupStateUnchanged(groupsApplied: Boolean) {
        assertEquals("a failed restore must not change the collapsed groups", setOf("LOCAL_C"), collapsed)
        assertEquals("a failed restore must not change the pinned groups", setOf("LOCAL_P"), pinned)
        assertEquals("the preferences must not be saved either", 0, groupSaves)
        assertFalse("the ViewModel's flows must not publish groups the import did not keep", groupsApplied)
    }

    private fun sampleProgress(
        items: List<ReadingProgressItem> = listOf(
            ReadingProgressItem(k = "ITEM_A", r = true, t = 1_000L),
            ReadingProgressItem(k = "ITEM_B", r = true, t = 2_000L),
            ReadingProgressItem(k = "ITEM_C", r = false, t = 3_000L)
        ),
        attachments: List<ReadingProgressAttachment> = listOf(
            ReadingProgressAttachment(k = "ATT_A", p = 3, n = 10),
            ReadingProgressAttachment(k = "ATT_B", p = 7, n = 20)
        ),
        collapsedKeys: List<String> = listOf("C2"),
        pinnedKeys: List<String> = listOf("P2")
    ) = ReadingProgressConfigBackup(
        items = items,
        attachments = attachments,
        collapsedCollectionKeys = collapsedKeys,
        pinnedCollectionKeys = pinnedKeys
    )

    private fun tempFile() = File(tempFolder.root, pendingFile.name + ".tmp")

    /** What the staging file says, read through the same JSON shape the app writes. */
    private fun stagedProgress(): StagedProgress {
        val root = Json.parseToJsonElement(pendingFile.readText()).jsonObject
        // The encoder omits fields that still hold their default (an empty list), so an absent
        // key means "no rows" exactly as the app's decoder reads it.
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

    /**
     * A library whose reads and writes follow the production statements: a row that is absent is
     * not created, and a local timestamp/page is never overwritten.
     */
    private class FakeStore : ReadingProgressStore {
        val items = LinkedHashMap<String, ReadingProgressItemRow>()
        val attachments = LinkedHashMap<String, ReadingProgressAttachmentRow>()

        /** Every write the restore attempted, including the ones the guards below refuse. */
        val itemWrites = mutableListOf<ReadingProgressItem>()
        val attachmentWrites = mutableListOf<ReadingProgressAttachment>()

        /** When set, the next and every following read fails with it; cleared by the test. */
        var failReadsWith: Throwable? = null

        /** When set, every item or attachment write fails with it; cleared by the test. */
        var failWritesWith: Throwable? = null

        /** Runs after an item write is recorded, e.g. to make the next staging write fail. */
        var onItemWrite: (() -> Unit)? = null

        override suspend fun itemRows(keys: List<String>): Map<String, ReadingProgressItemRow> {
            failReadsWith?.let { throw it }
            return keys.mapNotNull { key -> items[key]?.let { key to it } }.toMap()
        }

        override suspend fun attachmentRows(keys: List<String>): Map<String, ReadingProgressAttachmentRow> {
            failReadsWith?.let { throw it }
            return keys.mapNotNull { key -> attachments[key]?.let { key to it } }.toMap()
        }

        override suspend fun writeItem(item: ReadingProgressItem) {
            // Record the attempt before enforcing the production guard: a caller that writes an
            // already-read row must show up here even though the fake refuses to overwrite it.
            itemWrites += item
            failWritesWith?.let { throw it }
            onItemWrite?.invoke()
            val local = items[item.k] ?: return
            if (local.lastReadAt != 0L) return
            items[item.k] = local.copy(isRead = item.r, lastReadAt = item.t)
        }

        override suspend fun writeAttachment(attachment: ReadingProgressAttachment) {
            attachmentWrites += attachment
            failWritesWith?.let { throw it }
            val local = attachments[attachment.k] ?: return
            if (local.lastReadPage != 0) return
            attachments[attachment.k] = local.copy(
                lastReadPage = attachment.p,
                totalPages = if (attachment.n > 0) attachment.n else local.totalPages
            )
        }
    }
}
