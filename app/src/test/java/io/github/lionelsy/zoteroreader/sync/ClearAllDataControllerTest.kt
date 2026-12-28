package io.github.lionelsy.zoteroreader.sync

import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the owner of the "clear all data" wipe (quality backlog `lifecycle-2`).
 *
 * The bug: the wipe ran in the ViewModel's scope, so it was cancelled between two steps whenever
 * the Activity went away (back press on Android 11 and below, "don't keep activities", a process
 * death). What it left behind was half a wipe, with nobody told and nothing left to finish it.
 *
 * [ClearAllDataController] is free of Android types: the scope, the on-disk note and the wipe
 * itself are injected, so "the Activity goes away" is a cancelled scope and "the process dies" is
 * a second controller over the same note. The order of the steps is `ClearAllWipeOrderTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClearAllDataControllerTest {

    /** The note as a process finds it: nothing here survives the test, which is the point. */
    private class FakeMarker : ClearAllPendingMarker {
        var flag = false
        var writable = true

        /** How many removals the disk refuses before it accepts one. */
        var clearRefusals = 0

        /** How many removals throw before the store behaves again. */
        var clearThrows: Int = 0

        /** When true, reading the note throws, like a corrupted preferences file. */
        var isSetThrows = false

        /** Every write, in order: proves the note exists before the wipe starts. */
        val writes = mutableListOf<String>()

        override val isSet: Boolean
            get() {
                if (isSetThrows) throw IllegalStateException("marker store unreadable")
                return flag
            }

        override fun mark(): Boolean {
            writes += "mark"
            if (!writable) return false
            flag = true
            return true
        }

        override fun clear(): Boolean {
            writes += "clear"
            if (clearThrows > 0) {
                clearThrows--
                throw IllegalStateException("marker store failed")
            }
            if (!writable) return false
            // As with the real store, a refused write leaves the note as it was on disk.
            if (clearRefusals > 0) {
                clearRefusals--
                return false
            }
            flag = false
            return true
        }
    }

    @Test
    fun theNoteIsWrittenBeforeAnythingRuns_andRemovedOnceTheWipeHasRunToItsEnd() = runTest {
        val marker = FakeMarker()
        val seen = mutableListOf<String>()
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = { stopWriters ->
                seen += if (marker.flag) "wipe:note set" else "wipe:note missing"
                ClearAllWipeOutcome(clearedFiles = 2)
            }
        )

        val start = controller.start()

        assertEquals(ClearAllStart.STARTED, start)
        assertEquals("the note is on disk by the time the caller gets control back", listOf("mark"), marker.writes)
        assertTrue(controller.isRunning.value)
        assertTrue("nothing has run yet", seen.isEmpty())

        runCurrent()

        assertEquals(listOf("wipe:note set"), seen)
        assertEquals(listOf("mark", "clear"), marker.writes)
        assertFalse(marker.flag)
        assertFalse(controller.isRunning.value)
        assertEquals(ClearAllWipeOutcome(clearedFiles = 2), controller.takeUnreportedOutcome())
        assertNull("an outcome is handed out once", controller.takeUnreportedOutcome())
    }

    @Test
    fun theWipeOutlivesTheScopeThatAskedForIt() = runTest {
        val marker = FakeMarker()
        var finished = false
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                // The wipe takes a while (its steps run on IO).
                delay(1_000)
                finished = true
                ClearAllWipeOutcome()
            }
        )
        val viewModelScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        viewModelScope.launch { controller.start() }
        runCurrent()
        assertTrue(controller.isRunning.value)

        // The Activity goes away mid-wipe, and with it the ViewModel and its scope.
        viewModelScope.cancel()
        runCurrent()

        assertTrue("the wipe is not cancelled with the scope that asked for it", controller.isRunning.value)
        advanceTimeBy(1_000)
        runCurrent()

        assertTrue("the wipe ran to its end", finished)
        assertFalse(marker.flag)
        assertFalse(controller.isRunning.value)
        assertEquals(ClearAllWipeOutcome(), controller.takeUnreportedOutcome())
    }

    @Test
    fun aWipeCutShortByTheProcessLeavesTheNote_andTheNextProcessFinishesIt() = runTest {
        val marker = FakeMarker()
        val firstProcess = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val first = ClearAllDataController(
            scope = firstProcess,
            pending = marker,
            wipe = { awaitCancellation() }
        )
        assertEquals(ClearAllStart.STARTED, first.start())
        runCurrent()
        assertTrue(first.isRunning.value)

        // The process dies between two steps.
        firstProcess.cancel()
        runCurrent()

        assertTrue("the note survives: that wipe did not run to its end", marker.flag)
        assertFalse(first.isRunning.value)
        assertNull("nobody is left to tell", first.takeUnreportedOutcome())

        // Next launch: the same note, a new process.
        val secondProcess = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var noteSeenByResumedWipe = false
        val second = ClearAllDataController(
            scope = secondProcess,
            pending = marker,
            wipe = {
                noteSeenByResumedWipe = marker.flag
                ClearAllWipeOutcome()
            }
        )
        assertTrue("constructing the owner resumes the wipe", second.isRunning.value)
        runCurrent()

        assertTrue("the resumed wipe finds the note its predecessor left", noteSeenByResumedWipe)
        assertFalse(marker.flag)
        val outcome = second.takeUnreportedOutcome()
        assertTrue("the user is told that this was the earlier wipe, not a new one", outcome?.resumed == true)
        assertEquals(listOf("mark", "mark", "clear"), marker.writes)
    }

    @Test
    fun aRemovalTheDiskRefusesOnceIsRetried_andLeavesNoWarning() = runTest {
        val marker = FakeMarker().apply { clearRefusals = 1 }
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = { ClearAllWipeOutcome(clearedFiles = 1) }
        )
        controller.start()
        runCurrent()

        assertFalse("the second attempt removed the note", marker.flag)
        assertEquals(listOf("mark", "clear", "clear"), marker.writes)
        assertEquals(
            "a note that is gone is not worth a word to the user",
            ClearAllWipeOutcome(clearedFiles = 1),
            controller.takeUnreportedOutcome()
        )
    }

    @Test
    fun aNoteThatCannotBeRemovedIsReported_andRunsTheWipeAgainAtTheNextLaunch() = runTest {
        val marker = FakeMarker()
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                // From here on the disk refuses every write.
                marker.writable = false
                ClearAllWipeOutcome()
            }
        )
        controller.start()
        runCurrent()

        assertTrue("the note is still what the next launch will read", marker.flag)
        assertEquals(
            "every attempt was made",
            CLEAR_ALL_NOTE_CLEAR_ATTEMPTS,
            marker.writes.count { it == "clear" }
        )
        assertFalse(controller.isRunning.value)
        val outcome = controller.takeUnreportedOutcome()
        assertTrue("the user must be told, because the next launch wipes again", outcome?.noteRemains == true)
        assertTrue("the data itself was wiped; only the note is wrong", outcome?.isComplete == true)

        // Next launch: the note reads exactly like the one an interrupted wipe leaves.
        marker.writable = true
        val nextProcess = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var wipes = 0
        val next = ClearAllDataController(
            scope = nextProcess,
            pending = marker,
            wipe = {
                wipes++
                ClearAllWipeOutcome()
            }
        )
        assertTrue("it resumes, and the user was warned that it would", next.isRunning.value)
        runCurrent()
        assertEquals(1, wipes)
        assertFalse(marker.flag)
    }

    @Test
    fun aSecondRequestWhileAWipeRunsStartsNothing() = runTest {
        var wipes = 0
        val controller = ClearAllDataController(
            scope = this,
            pending = FakeMarker(),
            wipe = {
                delay(1_000)
                wipes++
                ClearAllWipeOutcome()
            }
        )
        assertEquals(ClearAllStart.STARTED, controller.start())
        runCurrent()

        assertEquals("a second tap, or a ViewModel recreated mid-wipe, must not start another", ClearAllStart.ALREADY_RUNNING, controller.start())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, wipes)

        assertEquals("once it has ended, asking again is a new wipe", ClearAllStart.STARTED, controller.start())
    }

    @Test
    fun maintenanceBusyRefusesBeforeTheNoteOrWipeAndReleasesNoLease() = runTest {
        val marker = FakeMarker()
        var wipes = 0
        var releaseCalls = 0
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                wipes++
                ClearAllWipeOutcome()
            },
            acquireStartLease = { null }
        )
        assertEquals(ClearAllStart.BUSY_MAINTENANCE, controller.start())
        runCurrent()
        assertEquals(0, wipes)
        assertTrue("no note is written before the lease is admitted", marker.writes.isEmpty())
        assertFalse(controller.isRunning.value)
        assertNull(controller.takeUnreportedOutcome())

        val secondController = ClearAllDataController(
            scope = this,
            pending = FakeMarker(),
            wipe = { ClearAllWipeOutcome() },
            acquireStartLease = {
                releaseCalls++
                { releaseCalls++ }
            }
        )
        assertEquals(ClearAllStart.STARTED, secondController.start())
        runCurrent()
        assertEquals("the lease release runs after a completed wipe", 2, releaseCalls)
    }

    @Test
    fun aNoteThatCannotBeWrittenRefusesTheWipe() = runTest {
        val marker = FakeMarker().apply { writable = false }
        var wipes = 0
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                wipes++
                ClearAllWipeOutcome()
            }
        )

        assertEquals(ClearAllStart.PENDING_FLAG_NOT_SAVED, controller.start())
        runCurrent()

        assertEquals("nothing is wiped without the note", 0, wipes)
        assertFalse(controller.isRunning.value)
        assertNull(controller.takeUnreportedOutcome())
    }

    @Test
    fun aFaultInsideTheWipeIsRecorded_andNeitherCrashesTheProcessNorLeavesTheNote() = runTest {
        val marker = FakeMarker()
        val failures = mutableListOf<Throwable>()
        val fault = IllegalStateException("a bug in the wipe")
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = { throw fault },
            onUnexpectedFailure = { failures += it }
        )

        controller.start()
        runCurrent()

        assertEquals(listOf(fault), failures)
        assertFalse("the wipe reported, so it is not owed any more", marker.flag)
        assertFalse(controller.isRunning.value)
        val outcome = controller.takeUnreportedOutcome()
        assertTrue(outcome?.unexpectedFailure == true)
        assertTrue("it must not look like a success", outcome?.isComplete == false)
    }

    @Test
    fun aProcessThatStartsWithoutANoteWipesNothing() = runTest {
        val marker = FakeMarker()
        var wipes = 0
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                wipes++
                ClearAllWipeOutcome()
            }
        )
        runCurrent()

        assertEquals(0, wipes)
        assertFalse(controller.isRunning.value)
        assertTrue("nothing was ever written", marker.writes.isEmpty())
    }

    @Test
    fun theMarkerWritesSynchronously_andAnswersFalseWhenTheDiskRefuses() {
        val prefs = RecordingPrefs()
        val marker = SharedPrefsClearAllPendingMarker(prefs)

        assertFalse(marker.isSet)
        assertTrue(marker.mark())
        assertTrue("read back from the same store, as the next process will read it", marker.isSet)
        assertTrue(marker.clear())
        assertFalse(marker.isSet)

        prefs.commitAnswer = false
        assertFalse("a note that did not reach the disk must not pass as written", marker.mark())
        assertFalse(marker.isSet)
    }

    @Test
    fun theMarkerWritesThroughCommit_andAnApplyCallNeverCountsAsWritten() {
        val prefs = RecordingPrefs()
        val marker = SharedPrefsClearAllPendingMarker(prefs)

        assertTrue(marker.mark())
        assertEquals("mark() must reach the disk before start() returns", 1, prefs.commitCount)
        assertEquals("apply() only queues the write and must not be used", 0, prefs.applyCount)
        assertTrue("the note reads back from the same store", marker.isSet)

        assertTrue(marker.clear())
        assertEquals(2, prefs.commitCount)
        assertEquals(0, prefs.applyCount)
        assertFalse(marker.isSet)

        prefs.commitAnswer = false
        assertFalse("a refused commit must answer false", marker.mark())
        assertFalse("a refused commit must leave the note unwritten", marker.isSet)
        assertEquals(3, prefs.commitCount)
        assertEquals(0, prefs.applyCount)
    }

    /** The smallest in-memory SharedPreferences: a map, and a `commit()` the test can make fail. */
    private class RecordingPrefs : SharedPreferences {
        private val values = HashMap<String, Any?>()

        /** What a `commit()` answers; false models a disk that cannot be written. */
        var commitAnswer = true

        /** Calls to `commit()`, the only write that is on disk when `mark()` returns. */
        var commitCount = 0

        /** `apply()` calls: the real one defers the write, so it is never a written note here. */
        var applyCount = 0

        override fun getAll(): MutableMap<String, *> = HashMap(values)

        override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
            (values[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue

        override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue

        override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue

        override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue

        override fun contains(key: String): Boolean = values.containsKey(key)

        override fun edit(): SharedPreferences.Editor = RecordingEditor()

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) = Unit

        private inner class RecordingEditor : SharedPreferences.Editor {
            private val puts = HashMap<String, Any?>()
            private val removals = HashSet<String>()

            override fun putString(key: String, value: String?): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor {
                puts[key] = values
                return this
            }

            override fun putInt(key: String, value: Int): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putLong(key: String, value: Long): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putFloat(key: String, value: Float): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor {
                puts[key] = value
                return this
            }

            override fun remove(key: String): SharedPreferences.Editor {
                removals += key
                return this
            }

            override fun clear(): SharedPreferences.Editor {
                removals += this@RecordingPrefs.values.keys
                return this
            }

            override fun commit(): Boolean {
                commitCount++
                if (!commitAnswer) return false
                this@RecordingPrefs.values.keys.removeAll(removals)
                this@RecordingPrefs.values.putAll(puts)
                return true
            }

            override fun apply() {
                // The real apply() writes in the background, so the note is not readable when
                // mark()/clear() return. This fake must not report such a write as on disk.
                applyCount++
            }
        }
    }

    @Test
    fun pendingNoteUnresolvedTracksRunning_andClearsOnlyAfterNoteRemoved() = runTest {
        val marker = FakeMarker()
        val gate = CompletableDeferred<Unit>()
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                gate.await()
                ClearAllWipeOutcome()
            }
        )

        assertFalse(controller.pendingNoteUnresolved.value)
        assertFalse(controller.blocksNewWork)
        assertNull(controller.startupResumeResult.value)

        assertEquals(ClearAllStart.STARTED, controller.start())
        assertTrue("the note is owed the moment the wipe starts", controller.pendingNoteUnresolved.value)

        runCurrent()
        assertTrue(controller.isRunning.value)
        assertTrue(controller.pendingNoteUnresolved.value)
        assertTrue(controller.blocksNewWork)

        gate.complete(Unit)
        runCurrent()
        assertFalse(controller.isRunning.value)
        assertFalse(controller.pendingNoteUnresolved.value)
        assertFalse(controller.blocksNewWork)
        val outcome = controller.takeUnreportedOutcome()
        assertTrue("the outcome reports the note is gone", outcome?.noteRemains == false)
    }

    @Test
    fun abortedWipeWithUnremovableNote_keepsUnresolved_andNextProcessResumesOnce() = runTest {
        val marker = FakeMarker()
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                marker.writable = false
                ClearAllWipeOutcome(aborted = ClearAllAbort.WRITERS)
            }
        )
        controller.start()
        runCurrent()

        assertFalse(controller.isRunning.value)
        assertTrue(controller.pendingNoteUnresolved.value)
        assertTrue(controller.blocksNewWork)
        assertTrue(marker.flag)
        val outcome = controller.takeUnreportedOutcome()
        assertEquals(ClearAllAbort.WRITERS, outcome?.aborted)
        assertTrue(outcome?.noteRemains == true)

        marker.writable = true
        val nextProcess = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val second = ClearAllDataController(
            scope = nextProcess,
            pending = marker,
            wipe = { ClearAllWipeOutcome() }
        )
        assertTrue(second.pendingNoteUnresolved.value)
        assertTrue(second.isRunning.value)
        assertEquals(ClearAllStart.STARTED, second.startupResumeResult.value)
        assertFalse(second.startupResumeRefused)

        runCurrent()
        assertFalse(second.pendingNoteUnresolved.value)
        assertFalse(marker.flag)
        val secondOutcome = second.takeUnreportedOutcome()
        assertTrue(secondOutcome?.resumed == true)
        assertTrue(secondOutcome?.noteRemains == false)
    }

    @Test
    fun resumeRefusedByMaintenanceBusy_leavesUnresolvedTrueWithoutOutcome_andExposesTheRefusal() = runTest {
        val marker = FakeMarker().apply { flag = true }
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = { ClearAllWipeOutcome() },
            acquireStartLease = { null }
        )

        assertFalse(controller.isRunning.value)
        assertTrue(controller.pendingNoteUnresolved.value)
        assertTrue(controller.blocksNewWork)
        assertEquals(ClearAllStart.BUSY_MAINTENANCE, controller.startupResumeResult.value)
        assertTrue(controller.startupResumeRefused)
        assertNull(controller.takeUnreportedOutcome())
        assertTrue(marker.flag)
        assertTrue(marker.writes.isEmpty())
    }

    @Test
    fun resumeRefusedWhenNoteCannotBeRewritten_leavesUnresolvedTrue() = runTest {
        val marker = FakeMarker().apply {
            flag = true
            writable = false
        }
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = { ClearAllWipeOutcome() }
        )

        assertFalse(controller.isRunning.value)
        assertTrue(controller.pendingNoteUnresolved.value)
        assertEquals(ClearAllStart.PENDING_FLAG_NOT_SAVED, controller.startupResumeResult.value)
        assertTrue(controller.startupResumeRefused)
        assertNull(controller.takeUnreportedOutcome())
        assertTrue(marker.flag)
        assertEquals(listOf("mark"), marker.writes)
    }

    @Test
    fun normalAbortWithNoteRemoved_leavesUnresolvedFalse_andNextProcessWipesNothing() = runTest {
        val marker = FakeMarker()
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = { ClearAllWipeOutcome(aborted = ClearAllAbort.SYNC) }
        )
        controller.start()
        runCurrent()

        val outcome = controller.takeUnreportedOutcome()
        assertTrue(outcome?.noteRemains == false)
        assertFalse(controller.pendingNoteUnresolved.value)
        assertFalse(marker.flag)
        assertFalse(controller.blocksNewWork)

        var wipes = 0
        val nextProcess = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val second = ClearAllDataController(
            scope = nextProcess,
            pending = marker,
            wipe = {
                wipes++
                ClearAllWipeOutcome()
            }
        )
        runCurrent()
        assertEquals(0, wipes)
        assertFalse(second.pendingNoteUnresolved.value)
        assertNull(second.startupResumeResult.value)
    }

    @Test
    fun interruptedWipe_keepsUnresolvedTrueUntilResumedWipeSucceeds() = runTest {
        val marker = FakeMarker()
        val firstProcess = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val first = ClearAllDataController(
            scope = firstProcess,
            pending = marker,
            wipe = { awaitCancellation() }
        )
        assertEquals(ClearAllStart.STARTED, first.start())
        runCurrent()
        assertTrue(first.isRunning.value)

        firstProcess.cancel()
        runCurrent()

        assertTrue(marker.flag)
        assertFalse(first.isRunning.value)
        assertTrue(first.pendingNoteUnresolved.value)
        assertNull(first.takeUnreportedOutcome())

        val secondProcess = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val second = ClearAllDataController(
            scope = secondProcess,
            pending = marker,
            wipe = { ClearAllWipeOutcome() }
        )
        assertTrue(second.pendingNoteUnresolved.value)
        assertEquals(ClearAllStart.STARTED, second.startupResumeResult.value)
        runCurrent()
        assertFalse(second.pendingNoteUnresolved.value)
        assertFalse(marker.flag)
    }

    @Test
    fun noteClearFailureHookSeesThrow_andOutcomeStillReportsNoteRemains() = runTest {
        val marker = FakeMarker().apply { clearThrows = 1 }
        val failures = mutableListOf<Throwable>()
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                marker.writable = false
                ClearAllWipeOutcome(clearedFiles = 3)
            },
            onNoteClearFailure = { failures += it }
        )

        assertEquals(ClearAllStart.STARTED, controller.start())
        runCurrent()

        assertEquals(1, failures.size)
        assertEquals(3, marker.writes.count { it == "clear" })
        val outcome = controller.takeUnreportedOutcome()
        assertEquals(3, outcome?.clearedFiles)
        assertTrue(outcome?.noteRemains == true)
        assertTrue(controller.pendingNoteUnresolved.value)
        assertTrue(marker.flag)
    }

    @Test
    fun adapterExposesPendingNoteUnresolved_andBlocksNewWork() = runTest {
        val marker = FakeMarker()
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                marker.writable = false
                ClearAllWipeOutcome(aborted = ClearAllAbort.WRITERS)
            }
        )
        val owner = controller.asClearAllDataOwner()

        assertSame(controller.pendingNoteUnresolved, owner.pendingNoteUnresolved)
        assertSame(controller.startupResumeResult, owner.startupResumeResult)

        controller.start()
        runCurrent()

        assertFalse(owner.isRunning.value)
        assertTrue(owner.pendingNoteUnresolved.value)
        assertTrue(controller.blocksNewWork)
    }

    @Test
    fun startupResumeRefused_isExposedAndUnreadableMarkerFailsClosed() = runTest {
        // 1. A note that is owed, refused by another maintenance holder.
        val busyMarker = FakeMarker().apply { flag = true }
        val busy = ClearAllDataController(
            scope = this,
            pending = busyMarker,
            wipe = { ClearAllWipeOutcome() },
            acquireStartLease = { null }
        )
        assertEquals(ClearAllStart.BUSY_MAINTENANCE, busy.startupResumeResult.value)
        assertTrue(busy.startupResumeRefused)
        assertTrue(busy.pendingNoteUnresolved.value)
        assertFalse(busy.isRunning.value)
        assertNull(busy.takeUnreportedOutcome())

        // 2. A note that is owed but cannot be rewritten.
        val unwritableMarker = FakeMarker().apply {
            flag = true
            writable = false
        }
        val unwritable = ClearAllDataController(
            scope = this,
            pending = unwritableMarker,
            wipe = { ClearAllWipeOutcome() }
        )
        assertEquals(ClearAllStart.PENDING_FLAG_NOT_SAVED, unwritable.startupResumeResult.value)
        assertTrue(unwritable.startupResumeRefused)
        assertEquals(listOf("mark"), unwritableMarker.writes)

        // 3. No note was owed.
        val idle = ClearAllDataController(
            scope = this,
            pending = FakeMarker(),
            wipe = { ClearAllWipeOutcome() }
        )
        assertNull(idle.startupResumeResult.value)
        assertFalse(idle.startupResumeRefused)

        // 4. An unreadable note fails closed: treated as owed, refused by the busy lease.
        val unreadable = ClearAllDataController(
            scope = this,
            pending = FakeMarker().apply { isSetThrows = true },
            wipe = { ClearAllWipeOutcome() },
            acquireStartLease = { null }
        )
        assertTrue(unreadable.pendingNoteUnresolved.value)
        assertTrue(unreadable.blocksNewWork)
        assertEquals(ClearAllStart.BUSY_MAINTENANCE, unreadable.startupResumeResult.value)
        assertTrue(unreadable.startupResumeRefused)
    }

    @Test
    fun cancelledWipeWithUnreadableMarkerStaysUnresolvedWithoutEscaping() = runTest {
        val marker = FakeMarker().apply { flag = true }
        val unexpectedFailures = mutableListOf<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val controller = ClearAllDataController(
            scope = scope,
            pending = marker,
            wipe = {
                marker.isSetThrows = true
                awaitCancellation()
            },
            onUnexpectedFailure = { unexpectedFailures += it }
        )
        runCurrent()

        scope.cancel()
        runCurrent()

        assertFalse(controller.isRunning.value)
        assertTrue(controller.pendingNoteUnresolved.value)
        assertTrue(controller.blocksNewWork)
        assertNull(controller.takeUnreportedOutcome())
        assertTrue(unexpectedFailures.isEmpty())
    }

    @Test
    fun resumedAbortedWipeWithUnremovableNote_keepsResumedAbortedAndNoteRemains() = runTest {
        val marker = FakeMarker().apply { flag = true }
        val controller = ClearAllDataController(
            scope = this,
            pending = marker,
            wipe = {
                marker.writable = false
                ClearAllWipeOutcome(aborted = ClearAllAbort.WRITERS)
            }
        )

        assertEquals(ClearAllStart.STARTED, controller.startupResumeResult.value)
        assertFalse(controller.startupResumeRefused)

        runCurrent()

        val outcome = controller.takeUnreportedOutcome()
        assertEquals(
            ClearAllWipeOutcome(aborted = ClearAllAbort.WRITERS, resumed = true, noteRemains = true),
            outcome
        )
        assertFalse(outcome?.isComplete ?: true)
        assertTrue(controller.pendingNoteUnresolved.value)
        assertFalse(controller.isRunning.value)
        assertTrue(marker.flag)
    }
}
