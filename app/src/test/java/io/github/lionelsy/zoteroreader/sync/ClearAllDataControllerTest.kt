package io.github.lionelsy.zoteroreader.sync

import android.content.SharedPreferences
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

        /** Every write, in order: proves the note exists before the wipe starts. */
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
}
