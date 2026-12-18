package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.pdf.BilingualPairAssignOutcome
import io.github.lionelsy.zoteroreader.ui.pdf.BilingualPairSide
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the manual bilingual pair seams: the selection/reader flows read one stored
 * row per item, writer updates keep the other side while dropping dead sides, liveness and clear
 * epochs gate persistence, clearing removes only an existing row, and outcomes map to copy.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BilingualPairFlowTest {

    private val strings = ResourceFileAppStrings()

    private fun attachment(
        key: String,
        parentItemKey: String = "ITEM",
        filename: String = "$key.pdf",
        contentType: String = "application/pdf",
        deleted: Boolean = false
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = parentItemKey,
        filename = filename,
        contentType = contentType,
        isDeleted = deleted
    )

    @Test
    fun pairFlowFollowsSelectionAndFallsBackToNullOnError() = runTest {
        val pairA = BilingualPairEntity("ITEM_A", "ORIG_A", "BI_A")
        val pairB = BilingualPairEntity("ITEM_B", null, "BI_B")
        val itemKeys = MutableStateFlow<String?>(null)
        val observedKeys = mutableListOf<String>()
        val errors = mutableListOf<Pair<String, Throwable>>()
        val values = mutableListOf<BilingualPairEntity?>()

        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            bilingualPairForItemKeys(
                itemKeys = itemKeys,
                observe = { itemKey ->
                    observedKeys += itemKey
                    when (itemKey) {
                        "ITEM_A" -> MutableStateFlow<BilingualPairEntity?>(pairA)
                        "ITEM_B" -> flowOf<BilingualPairEntity?>(pairB)
                        "ITEM_BAD" -> flow<BilingualPairEntity?> { throw IllegalStateException("pair read failed") }
                        else -> flowOf<BilingualPairEntity?>(null)
                    }
                },
                onError = { itemKey, error -> errors += itemKey to error }
            ).collect { values += it }
        }
        advanceUntilIdle()
        assertEquals(listOf<BilingualPairEntity?>(null), values)
        assertTrue("a null selection never observes the database", observedKeys.isEmpty())

        itemKeys.value = "ITEM_A"
        advanceUntilIdle()
        assertEquals(pairA, values.last())
        assertEquals(listOf("ITEM_A"), observedKeys)

        // The same key does not restart the observation.
        itemKeys.value = "ITEM_A"
        advanceUntilIdle()
        assertEquals(listOf("ITEM_A"), observedKeys)

        itemKeys.value = "ITEM_BAD"
        advanceUntilIdle()
        assertNull("a failing observation must fall back to no manual pair", values.last())
        assertEquals(1, errors.size)
        assertEquals("ITEM_BAD", errors.single().first)
        assertTrue(errors.single().second is IllegalStateException)

        itemKeys.value = "ITEM_B"
        advanceUntilIdle()
        assertEquals(pairB, values.last())

        itemKeys.value = null
        advanceUntilIdle()
        assertNull("clearing the selection clears the pair", values.last())
        job.cancel()
    }

    @Test
    fun openReaderStateCarriesTheStoredPairAndSwitchProgress() {
        val originalAttachment = attachment("ORIG")
        val session = PdfDocumentSession(
            itemKey = "ITEM",
            itemTitle = "Paper",
            activeAttachment = originalAttachment,
            filePath = "/ORIG.pdf"
        )
        val notes = listOf(NoteSummaryRow(key = "NOTE_1", title = "Note"))
        val annotations = listOf(AnnotationEntity(key = "ANN_1", parentAttachmentKey = "ORIG"))
        val progress = PdfSwitchProgress(targetAttachment = originalAttachment, targetPageIndex = 3)
        val pair = BilingualPairEntity("ITEM", "ORIG", "TRANS")

        val state = openPdfReaderStateFor(
            session = session,
            noteSummaries = notes,
            annotations = annotations,
            switchProgress = progress,
            bilingualPair = pair
        )

        assertEquals(session, state?.session)
        assertEquals(notes, state?.noteSummaries)
        assertEquals(annotations, state?.annotations)
        assertEquals(progress, state?.switchingProgress)
        assertEquals("the reader state must carry the stored manual pair", pair, state?.bilingualPair)
        assertNull(
            "no open session has no reader state",
            openPdfReaderStateFor(
                session = null,
                noteSummaries = notes,
                annotations = annotations,
                switchProgress = progress,
                bilingualPair = pair
            )
        )
    }

    @Test
    fun persistAssignmentKeepsTheOtherSideAndDropsMissingSides() = runTest {
        val original = attachment("ORIG")
        val translation = attachment("TRANS")
        val live = listOf(original, translation)
        val writes = mutableListOf<BilingualPairEntity>()

        val paired = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = translation.key,
            side = BilingualPairSide.BILINGUAL,
            startedEpoch = 5L,
            liveAttachments = { live },
            readCurrent = { BilingualPairEntity("ITEM", originalAttachmentKey = original.key) },
            isStaleEpoch = { false },
            writeIfLive = { pair ->
                writes += pair
                true
            }
        )
        assertEquals(BilingualPairAssignOutcome.PAIRED, paired)
        assertEquals(
            listOf(BilingualPairEntity("ITEM", original.key, translation.key)),
            writes
        )

        writes.clear()
        val droppedDeadSide = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = translation.key,
            side = BilingualPairSide.BILINGUAL,
            startedEpoch = 5L,
            liveAttachments = { live },
            readCurrent = { BilingualPairEntity("ITEM", original.key, "GONE") },
            isStaleEpoch = { false },
            writeIfLive = { pair ->
                writes += pair
                true
            }
        )
        assertEquals(BilingualPairAssignOutcome.PAIRED, droppedDeadSide)
        assertEquals(
            "a deleted side must be dropped while the live side survives",
            listOf(BilingualPairEntity("ITEM", original.key, translation.key)),
            writes
        )

        writes.clear()
        val originalOnly = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = original.key,
            side = BilingualPairSide.ORIGINAL,
            startedEpoch = 5L,
            liveAttachments = { live },
            readCurrent = { null },
            isStaleEpoch = { false },
            writeIfLive = { pair ->
                writes += pair
                true
            }
        )
        assertEquals(BilingualPairAssignOutcome.ORIGINAL_ONLY, originalOnly)
        assertEquals(listOf(BilingualPairEntity("ITEM", original.key, null)), writes)

        writes.clear()
        val translationOnly = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = translation.key,
            side = BilingualPairSide.BILINGUAL,
            startedEpoch = 5L,
            liveAttachments = { live },
            readCurrent = { null },
            isStaleEpoch = { false },
            writeIfLive = { pair ->
                writes += pair
                true
            }
        )
        assertEquals(BilingualPairAssignOutcome.BILINGUAL_ONLY, translationOnly)
        assertEquals(listOf(BilingualPairEntity("ITEM", null, translation.key)), writes)
    }

    @Test
    fun persistAssignmentRejectsNonLiveAndSameAttachmentsAndHonorsEpochAndLiveness() = runTest {
        val original = attachment("ORIG")
        val translation = attachment("TRANS")
        val deleted = attachment("DEL", deleted = true)
        val nonPdf = attachment("HTML", filename = "note.html", contentType = "text/html")
        val live = listOf(original, translation, deleted, nonPdf)

        var reads = 0
        var writes = 0
        val notLive = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = "MISSING",
            side = BilingualPairSide.ORIGINAL,
            startedEpoch = 1L,
            liveAttachments = { live },
            readCurrent = { reads++; null },
            isStaleEpoch = { false },
            writeIfLive = { writes++; true }
        )
        assertNull("a file that is no longer a live PDF must not be stored", notLive)
        assertEquals(0, reads)
        assertEquals(0, writes)

        val deletedPdf = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = deleted.key,
            side = BilingualPairSide.ORIGINAL,
            startedEpoch = 1L,
            liveAttachments = { live },
            readCurrent = { reads++; null },
            isStaleEpoch = { false },
            writeIfLive = { writes++; true }
        )
        assertNull(deletedPdf)
        val html = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = nonPdf.key,
            side = BilingualPairSide.ORIGINAL,
            startedEpoch = 1L,
            liveAttachments = { live },
            readCurrent = { reads++; null },
            isStaleEpoch = { false },
            writeIfLive = { writes++; true }
        )
        assertNull(html)
        assertEquals(0, writes)

        val sameFile = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = translation.key,
            side = BilingualPairSide.BILINGUAL,
            startedEpoch = 1L,
            liveAttachments = { live },
            readCurrent = { BilingualPairEntity("ITEM", translation.key, null) },
            isStaleEpoch = { false },
            writeIfLive = { writes++; true }
        )
        assertEquals(BilingualPairAssignOutcome.REJECTED_SAME_ATTACHMENT, sameFile)
        assertEquals("one PDF cannot play both sides, so nothing is written", 0, writes)

        val staleBeforeWrite = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = translation.key,
            side = BilingualPairSide.BILINGUAL,
            startedEpoch = 7L,
            liveAttachments = { live },
            readCurrent = { null },
            isStaleEpoch = { true },
            writeIfLive = { writes++; true }
        )
        assertNull("a clear epoch change before the write discards the assignment", staleBeforeWrite)
        assertEquals(0, writes)

        var epochChecks = 0
        val staleAfterWrite = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = translation.key,
            side = BilingualPairSide.BILINGUAL,
            startedEpoch = 7L,
            liveAttachments = { live },
            readCurrent = { null },
            isStaleEpoch = {
                epochChecks++
                epochChecks > 1
            },
            writeIfLive = { writes++; true }
        )
        assertNull("a clear epoch change after the write hides the outcome", staleAfterWrite)
        assertEquals(1, writes)

        writes = 0
        val failedLiveness = persistBilingualPairAssignment(
            itemKey = "ITEM",
            attachmentKey = translation.key,
            side = BilingualPairSide.BILINGUAL,
            startedEpoch = 7L,
            liveAttachments = { live },
            readCurrent = { null },
            isStaleEpoch = { false },
            writeIfLive = { writes++; false }
        )
        assertNull("a refused transactional write must not report success", failedLiveness)
        assertEquals(1, writes)
    }

    @Test
    fun clearRemovesOnlyAnExistingRowAndHonorsTheClearEpoch() = runTest {
        val stored = BilingualPairEntity("ITEM", "ORIG", "TRANS")
        var reads = 0
        var deletes = 0

        val existed = clearStoredBilingualPair(
            startedEpoch = 3L,
            isStaleEpoch = { false },
            readCurrent = {
                reads++
                stored
            },
            deleteStored = { deletes++ }
        )
        assertTrue(existed == true)
        assertEquals(1, reads)
        assertEquals(1, deletes)

        val absent = clearStoredBilingualPair(
            startedEpoch = 3L,
            isStaleEpoch = { false },
            readCurrent = {
                reads++
                null
            },
            deleteStored = { deletes++ }
        )
        assertTrue(absent == false)
        assertEquals(2, reads)
        assertEquals("an absent row is not deleted again", 1, deletes)

        val stale = clearStoredBilingualPair(
            startedEpoch = 3L,
            isStaleEpoch = { true },
            readCurrent = {
                reads++
                stored
            },
            deleteStored = { deletes++ }
        )
        assertNull("a stale clear epoch skips reading and deleting", stale)
        assertEquals(2, reads)
        assertEquals(1, deletes)
    }

    @Test
    fun assignmentOutcomeMapsToItsResourceNotice() {
        assertEquals(
            R.string.reader_bilingual_pair_active_notice,
            bilingualPairSnackbar(BilingualPairAssignOutcome.PAIRED)
        )
        assertEquals(
            R.string.reader_bilingual_pair_original_only_hint,
            bilingualPairSnackbar(BilingualPairAssignOutcome.ORIGINAL_ONLY)
        )
        assertEquals(
            R.string.reader_bilingual_pair_translation_only_hint,
            bilingualPairSnackbar(BilingualPairAssignOutcome.BILINGUAL_ONLY)
        )
        assertEquals(
            R.string.reader_bilingual_pair_same_file_rejected,
            bilingualPairSnackbar(BilingualPairAssignOutcome.REJECTED_SAME_ATTACHMENT)
        )
        assertEquals(
            "双语配对已生效，切换原版与译文时会迁移阅读页码",
            strings[R.string.reader_bilingual_pair_active_notice]
        )
        assertEquals(
            "已设为原版，请到译文那份的菜单里选择「设为双语配对的译文」",
            strings[R.string.reader_bilingual_pair_original_only_hint]
        )
        assertEquals(
            "已设为译文，请到原版那份的菜单里选择「设为双语配对的原版」",
            strings[R.string.reader_bilingual_pair_translation_only_hint]
        )
        assertEquals(
            "同一份 PDF 不能同时作为原版和译文，请选择另一份 PDF",
            strings[R.string.reader_bilingual_pair_same_file_rejected]
        )
        assertFalse(strings[R.string.reader_bilingual_pair_clear].isBlank())
        assertFalse(strings[R.string.reader_bilingual_pair_cleared_notice].isBlank())
        assertFalse(strings[R.string.reader_bilingual_pair_none_to_clear].isBlank())
    }
}
