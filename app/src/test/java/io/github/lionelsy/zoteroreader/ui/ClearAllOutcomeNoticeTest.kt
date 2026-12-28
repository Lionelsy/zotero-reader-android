package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.SecretWipeResult
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.sync.ClearAllAbort
import io.github.lionelsy.zoteroreader.sync.ClearAllDataController
import io.github.lionelsy.zoteroreader.sync.ClearAllPendingMarker
import io.github.lionelsy.zoteroreader.sync.ClearAllStart
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeTargets
import io.github.lionelsy.zoteroreader.sync.runClearAllWipe
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for [clearAllOutcomeNotice] and [clearAllUnsettledNoteNotice] (H2-04).
 *
 * Every clear-all outcome that leaves its on-disk note behind (aborted, unexpected failure, resumed,
 * incomplete or complete) must carry the persistent, must-read "the next launch wipes again"
 * warning under one fixed topic, so the ViewModel can withdraw a stale warning when the note is gone
 * or a new result arrives.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClearAllOutcomeNoticeTest {

    private val strings = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private class TestMarker(
        var flag: Boolean = false,
        var writable: Boolean = true
    ) : ClearAllPendingMarker {
        val writes = mutableListOf<String>()

        override val isSet: Boolean get() = flag

        override fun mark(): Boolean {
            writes += "mark"
            if (!writable) return false
            flag = true
            return true
        }

        override fun clear(): Boolean {
            writes += "clear"
            if (!writable) return false
            flag = false
            return true
        }
    }

    private fun abortedText(abort: ClearAllAbort, localized: AppStrings): String = when (abort) {
        ClearAllAbort.WRITERS -> localized[R.string.viewmodel_clear_aborted_writers]
        ClearAllAbort.TRANSFERS -> localized[R.string.viewmodel_clear_aborted_transfers]
        ClearAllAbort.SYNC -> localized[R.string.viewmodel_clear_aborted_sync]
        ClearAllAbort.OAUTH_CALLBACKS -> localized[R.string.viewmodel_clear_aborted_oauth]
        ClearAllAbort.MAINTENANCE -> localized[R.string.viewmodel_clear_aborted_maintenance]
    }

    @Test
    fun abortedOutcomes_withNoteRemains_arePersistentWarningsForEveryAbortReason() {
        for (localized in listOf<AppStrings>(strings, english)) {
            val note = localized[R.string.viewmodel_clear_note_remains]
            for (abort in ClearAllAbort.values()) {
                val notice = clearAllOutcomeNotice(
                    ClearAllWipeOutcome(aborted = abort, noteRemains = true),
                    localized
                )
                assertEquals(abortedText(abort, localized) + "\n\n" + note, notice.message)
                assertTrue(notice.persistent)
                assertTrue(notice.mustRead)
                assertFalse(notice.refreshStats)
                assertEquals(CLEAR_ALL_NOTE_REMAINS_TOPIC, notice.topic)
            }

            val combo = clearAllOutcomeNotice(
                ClearAllWipeOutcome(
                    aborted = ClearAllAbort.WRITERS,
                    resumed = true,
                    noteRemains = true
                ),
                localized
            )
            assertEquals(
                localized[R.string.viewmodel_clear_aborted_writers] + "\n\n" + note,
                combo.message
            )
            assertTrue(combo.persistent)
            assertTrue(combo.mustRead)
            assertFalse(combo.refreshStats)
            assertEquals(CLEAR_ALL_NOTE_REMAINS_TOPIC, combo.topic)
        }
    }

    @Test
    fun unexpectedFailureWithNoteRemains_isPersistentAndKeepsTheRecoveredBase() {
        for (localized in listOf<AppStrings>(strings, english)) {
            val notice = clearAllOutcomeNotice(
                ClearAllWipeOutcome(unexpectedFailure = true, noteRemains = true),
                localized
            )
            assertEquals(
                localized[R.string.viewmodel_coroutine_recovered] + "\n\n" +
                    localized[R.string.viewmodel_clear_note_remains],
                notice.message
            )
            assertTrue(notice.persistent)
            assertTrue(notice.mustRead)
            assertFalse(notice.refreshStats)
            assertEquals(CLEAR_ALL_NOTE_REMAINS_TOPIC, notice.topic)
        }
    }

    @Test
    fun resumedCompleteAndIncompleteWithNoteRemains_appendNoteAndStayPersistent() {
        for (localized in listOf<AppStrings>(strings, english)) {
            val note = localized[R.string.viewmodel_clear_note_remains]

            val resumed = clearAllOutcomeNotice(
                ClearAllWipeOutcome(resumed = true, noteRemains = true),
                localized
            )
            assertEquals(
                localized[R.string.viewmodel_clear_resumed_complete] + "\n\n" + note,
                resumed.message
            )
            assertTrue(resumed.persistent)
            assertTrue(resumed.mustRead)
            assertTrue(resumed.refreshStats)
            assertEquals(CLEAR_ALL_NOTE_REMAINS_TOPIC, resumed.topic)

            val cleared = clearAllOutcomeNotice(
                ClearAllWipeOutcome(clearedFiles = 3, noteRemains = true),
                localized
            )
            assertEquals(
                localized.format(
                    R.string.viewmodel_clear_success,
                    localized.plural(R.plurals.viewmodel_clear_suffix_pdfs, 3, 3)
                ) + "\n\n" + note,
                cleared.message
            )
            assertTrue(cleared.persistent)
            assertTrue(cleared.mustRead)
            assertTrue(cleared.refreshStats)
            assertEquals(CLEAR_ALL_NOTE_REMAINS_TOPIC, cleared.topic)

            val problems = listOf(
                "step",
                localized.format(R.string.viewmodel_clear_problem_credentials, "reason")
            ).joinToString(localized[R.string.viewmodel_clear_problem_separator])
            val incomplete = clearAllOutcomeNotice(
                ClearAllWipeOutcome(
                    failedSteps = listOf("step"),
                    credentialFailure = "reason",
                    noteRemains = true
                ),
                localized
            )
            assertEquals(
                localized.format(R.string.viewmodel_clear_incomplete, problems) + "\n\n" + note,
                incomplete.message
            )
            assertTrue(incomplete.persistent)
            assertTrue(incomplete.mustRead)
            assertTrue(incomplete.refreshStats)
            assertEquals(CLEAR_ALL_NOTE_REMAINS_TOPIC, incomplete.topic)
        }
    }

    @Test
    fun withoutNoteRemains_everyOutcomeKeepsExistingMessageAndTiming() {
        for (localized in listOf<AppStrings>(strings, english)) {
            val note = localized[R.string.viewmodel_clear_note_remains]

            val unexpected = clearAllOutcomeNotice(
                ClearAllWipeOutcome(unexpectedFailure = true),
                localized
            )
            assertEquals(localized[R.string.viewmodel_coroutine_recovered], unexpected.message)
            assertFalse(unexpected.persistent)
            assertFalse(unexpected.mustRead)
            assertFalse(unexpected.refreshStats)
            assertNull(unexpected.topic)
            assertFalse(unexpected.message.contains(note))

            for (abort in ClearAllAbort.values()) {
                val aborted = clearAllOutcomeNotice(
                    ClearAllWipeOutcome(aborted = abort),
                    localized
                )
                assertEquals(abortedText(abort, localized), aborted.message)
                assertFalse(aborted.persistent)
                assertFalse(aborted.mustRead)
                assertFalse(aborted.refreshStats)
                assertNull(aborted.topic)
                assertFalse(aborted.message.contains(note))
            }

            val failed = clearAllOutcomeNotice(
                ClearAllWipeOutcome(failedSteps = listOf("step")),
                localized
            )
            assertEquals(
                localized.format(R.string.viewmodel_clear_incomplete, "step"),
                failed.message
            )
            assertTrue(failed.persistent)
            assertTrue(failed.mustRead)
            assertTrue(failed.refreshStats)
            assertNull(failed.topic)
            assertFalse(failed.message.contains(note))

            val credentialFailed = clearAllOutcomeNotice(
                ClearAllWipeOutcome(credentialFailure = "reason"),
                localized
            )
            assertEquals(
                localized.format(
                    R.string.viewmodel_clear_incomplete,
                    localized.format(R.string.viewmodel_clear_problem_credentials, "reason")
                ),
                credentialFailed.message
            )
            assertTrue(credentialFailed.persistent)
            assertTrue(credentialFailed.mustRead)
            assertTrue(credentialFailed.refreshStats)
            assertNull(credentialFailed.topic)
            assertFalse(credentialFailed.message.contains(note))

            val resumed = clearAllOutcomeNotice(
                ClearAllWipeOutcome(resumed = true),
                localized
            )
            assertEquals(localized[R.string.viewmodel_clear_resumed_complete], resumed.message)
            assertFalse(resumed.persistent)
            assertFalse(resumed.mustRead)
            assertTrue(resumed.refreshStats)
            assertNull(resumed.topic)
            assertFalse(resumed.message.contains(note))

            val noFiles = clearAllOutcomeNotice(
                ClearAllWipeOutcome(clearedFiles = 0),
                localized
            )
            assertEquals(
                localized.format(R.string.viewmodel_clear_success, ""),
                noFiles.message
            )
            assertFalse(noFiles.persistent)
            assertFalse(noFiles.mustRead)
            assertTrue(noFiles.refreshStats)
            assertNull(noFiles.topic)
            assertFalse(noFiles.message.contains(note))

            val twoFiles = clearAllOutcomeNotice(
                ClearAllWipeOutcome(clearedFiles = 2),
                localized
            )
            assertEquals(
                localized.format(
                    R.string.viewmodel_clear_success,
                    localized.plural(R.plurals.viewmodel_clear_suffix_pdfs, 2, 2)
                ),
                twoFiles.message
            )
            assertFalse(twoFiles.persistent)
            assertFalse(twoFiles.mustRead)
            assertTrue(twoFiles.refreshStats)
            assertNull(twoFiles.topic)
            assertFalse(twoFiles.message.contains(note))
        }
    }

    @Test
    fun realAbortedWipeWithUnremovableNote_reportsPersistentNoticeAndUnresolved() = runTest {
        val marker = TestMarker()
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                marker.writable = false
                runClearAllWipe(
                    targets = ClearAllWipeTargets(
                        joinSync = {},
                        awaitOAuthCallbacks = {},
                        releaseFolderGrants = {},
                        clearPdfCache = { 0 },
                        clearLibrary = {},
                        signOutOneDrive = {},
                        clearCredentials = { SecretWipeResult.Success }
                    ),
                    stopWriters = { throw IllegalStateException("writers stuck") },
                    strings = strings,
                    recordNonFatal = { _, _ -> }
                )
            }
        )

        assertEquals(ClearAllStart.STARTED, controller.start())
        runCurrent()

        val outcome = controller.takeUnreportedOutcome()
        assertNotNull(outcome)
        assertEquals(ClearAllAbort.WRITERS, outcome?.aborted)
        assertTrue(outcome?.noteRemains == true)
        assertTrue(marker.flag)
        assertTrue(controller.pendingNoteUnresolved.value)

        val notice = clearAllOutcomeNotice(outcome!!, strings)
        assertTrue(notice.persistent)
        assertTrue(notice.mustRead)
        assertTrue(notice.message.contains(strings[R.string.viewmodel_clear_aborted_writers]))
        assertTrue(notice.message.contains(strings[R.string.viewmodel_clear_note_remains]))
        assertFalse(notice.refreshStats)
        assertEquals(CLEAR_ALL_NOTE_REMAINS_TOPIC, notice.topic)
    }

    @Test
    fun clearAllUnsettledNoteNotice_isAPersistentMustReadWarningWithTheNoteTopic() {
        for (localized in listOf<AppStrings>(strings, english)) {
            val notice = clearAllUnsettledNoteNotice(localized)
            assertEquals(localized[R.string.viewmodel_clear_note_remains], notice.message)
            assertTrue(notice.persistent)
            assertTrue(notice.mustRead)
            assertFalse(notice.refreshStats)
            assertEquals(CLEAR_ALL_NOTE_REMAINS_TOPIC, notice.topic)
        }
    }

    @Test
    fun noteRemainsWarningTopicIsWithdrawnSoTheNextResultIsNotBlocked() = runBlocking {
        fun showOn(queue: SnackbarQueue, notice: ClearAllOutcomeNotice) {
            queue.removeTopic(CLEAR_ALL_NOTE_REMAINS_TOPIC)
            queue.enqueue(
                UiSnackbar(
                    message = notice.message,
                    persistent = notice.persistent,
                    mustRead = notice.mustRead,
                    topic = notice.topic
                )
            )
        }

        val warning = clearAllOutcomeNotice(
            ClearAllWipeOutcome(aborted = ClearAllAbort.WRITERS, noteRemains = true),
            strings
        )
        val success = clearAllOutcomeNotice(ClearAllWipeOutcome(clearedFiles = 2), strings)

        // 1. The warning takes its own topic in the queue.
        val queue1 = SnackbarQueue()
        showOn(queue1, warning)
        assertEquals(
            CLEAR_ALL_NOTE_REMAINS_TOPIC,
            queue1.entries.value.single().snackbar.topic
        )

        // 2. A later result withdraws the warning first and then presents its own notice.
        showOn(queue1, success)
        assertEquals(listOf(success.message), queue1.entries.value.map { it.snackbar.message })
        assertEquals(success.message, queue1.current.first()?.snackbar?.message)
        assertNull(queue1.entries.value.single().snackbar.topic)

        // 3. The note being gone withdraws the warning without any new outcome.
        val queue2 = SnackbarQueue()
        showOn(queue2, warning)
        queue2.removeTopic(CLEAR_ALL_NOTE_REMAINS_TOPIC)
        assertTrue(queue2.entries.value.isEmpty())

        // 4. Withdrawing the topic leaves later messages alone.
        val queue3 = SnackbarQueue()
        showOn(queue3, warning)
        queue3.enqueue(UiSnackbar(message = "other"))
        queue3.removeTopic(CLEAR_ALL_NOTE_REMAINS_TOPIC)
        assertEquals(listOf("other"), queue3.entries.value.map { it.snackbar.message })
    }
}
