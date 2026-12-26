package io.github.lionelsy.zoteroreader.ui

import androidx.compose.runtime.saveable.SaverScope
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the bounded detail saved-state key LRU (P2-10, DESIGN-A §3.1 and §6.1.1):
 *  - the tracker bound, access ordering and eviction order;
 *  - Saver round-trip and restore sanitising (non-String/blank/dedup/keep last 64);
 *  - the pure retention coordinator's eviction, reset and pending protocol (ADDENDUM §1);
 *  - the library reset signal on [LibraryUiPointers] and its read-only exposure on MainViewModel.
 *
 * All assertions are observable behaviour; the real Compose SaveableStateHolder is not driven on
 * the plain JVM (NOT-RUN-DEVICE), so removeState is observed through a recording fake.
 */
class DetailStateKeyLruTest {

    private class RecordingRemove {
        val calls = mutableListOf<String>()
        val removeState: (String) -> Unit = { calls += it }
    }

    @Test
    fun emptyTrackerIgnoresBlankAndNullKeys() {
        val tracker = DetailStateKeyTracker()
        assertTrue(tracker.snapshot().isEmpty())

        assertTrue("null must be ignored without eviction", tracker.recordAccess(null).isEmpty())
        assertTrue("empty string must be ignored without eviction", tracker.recordAccess("").isEmpty())
        assertTrue("blank string must be ignored without eviction", tracker.recordAccess("   ").isEmpty())
        assertTrue("blank/null keys must never enter the tracker", tracker.snapshot().isEmpty())

        assertEquals("detail_empty", detailStateProviderKey(null))
        assertEquals("detail_empty", detailStateProviderKey(""))
        assertEquals("detail_empty", detailStateProviderKey("  "))
        assertEquals("detail_ABCD1234", detailStateProviderKey("ABCD1234"))
    }

    @Test
    fun recordAccessKeepsInsertionOrder() {
        val tracker = DetailStateKeyTracker()

        assertTrue(tracker.recordAccess("A").isEmpty())
        assertTrue(tracker.recordAccess("B").isEmpty())
        assertTrue(tracker.recordAccess("C").isEmpty())

        assertEquals(listOf("A", "B", "C"), tracker.snapshot())
    }

    @Test
    fun repeatedAccessMovesKeyToMostRecent() {
        val tracker = DetailStateKeyTracker()
        tracker.recordAccess("A")
        tracker.recordAccess("B")
        tracker.recordAccess("C")

        val evicted = tracker.recordAccess("A")
        assertTrue("revisiting a tracked key must not evict anything", evicted.isEmpty())
        assertEquals(listOf("B", "C", "A"), tracker.snapshot())
        assertEquals("the snapshot must stay duplicate-free", 3, tracker.snapshot().toSet().size)

        assertTrue("revisiting the most recent key is also eviction-free", tracker.recordAccess("A").isEmpty())
        assertEquals(listOf("B", "C", "A"), tracker.snapshot())
        assertEquals(3, tracker.snapshot().size)
    }

    @Test
    fun evictionReturnsOldestExcludingCurrent() {
        val tracker = DetailStateKeyTracker(maxKeys = 3)
        assertTrue(tracker.recordAccess("A").isEmpty())
        assertTrue(tracker.recordAccess("B").isEmpty())
        assertTrue(tracker.recordAccess("C").isEmpty())

        assertEquals(listOf("A"), tracker.recordAccess("D"))
        assertEquals(listOf("B", "C", "D"), tracker.snapshot())
        assertEquals(listOf("B"), tracker.recordAccess("E"))
        assertEquals(listOf("C", "D", "E"), tracker.snapshot())

        val bounded = DetailStateKeyTracker(maxKeys = 3)
        val evictedHistory = mutableListOf<String>()
        for (index in 0 until 20) {
            val key = "k$index"
            val evicted = bounded.recordAccess(key)
            assertFalse("eviction must never contain the just-accessed key $key", evicted.contains(key))
            assertEquals("eviction results must not repeat a key", evicted.size, evicted.toSet().size)
            assertTrue("one access can evict at most one key at this bound", evicted.size <= 1)
            evictedHistory += evicted
            val snapshot = bounded.snapshot()
            assertTrue("the snapshot must stay within maxKeys", snapshot.size <= 3)
            assertEquals("the snapshot must stay duplicate-free", snapshot.size, snapshot.toSet().size)
            assertEquals("the just-accessed key must be the most recent", key, snapshot.last())
        }
        assertEquals(listOf("k17", "k18", "k19"), bounded.snapshot())
        assertEquals(
            "evictions must return the oldest keys in access order",
            (0 until 17).map { "k$it" },
            evictedHistory
        )
        assertEquals(20 - 3, evictedHistory.size)
    }

    @Test
    fun defaultLimitBoundsFiveThousandAccessesToLast64() {
        assertEquals(64, DETAIL_STATE_MAX_TRACKED_KEYS)
        assertEquals(
            "the default tracker must use the frozen 64-key bound",
            DETAIL_STATE_MAX_TRACKED_KEYS,
            DetailStateKeyTracker().maxKeys
        )

        for (total in listOf(1_000, 5_000)) {
            val tracker = DetailStateKeyTracker()
            val evictedAll = ArrayList<String>()
            for (index in 0 until total) {
                val key = "k$index"
                val evicted = tracker.recordAccess(key)
                assertFalse("the just-accessed key $key must never be evicted", evicted.contains(key))
                evictedAll += evicted
                val snapshot = tracker.snapshot()
                assertEquals(
                    "the tracker must grow until the bound and then stay bounded",
                    minOf(DETAIL_STATE_MAX_TRACKED_KEYS, index + 1),
                    snapshot.size
                )
                assertEquals("the just-accessed key must be the most recent", key, snapshot.last())
                assertEquals("the snapshot must stay duplicate-free", snapshot.size, snapshot.toSet().size)
            }
            val expectedSnapshot = ((total - 64) until total).map { "k$it" }
            assertEquals(
                "the last 64 accessed keys must remain in access order",
                expectedSnapshot,
                tracker.snapshot()
            )
            val expectedEvicted = (0 until (total - 64)).map { "k$it" }
            assertEquals("evictions must be oldest-first with no gaps", expectedEvicted, evictedAll)
            assertEquals("evicted keys must not repeat", evictedAll.size, evictedAll.toSet().size)
            assertFalse("the current key must never be evicted", evictedAll.contains("k${total - 1}"))
            assertFalse("\"current\" must never appear in evictions", evictedAll.contains("current"))
        }
    }

    @Test
    fun singleKeyLimitAndInvalidMaxKeys() {
        val tracker = DetailStateKeyTracker(maxKeys = 1)
        assertTrue(tracker.recordAccess("A").isEmpty())
        assertEquals(listOf("A"), tracker.recordAccess("B"))
        assertEquals(listOf("B"), tracker.snapshot())

        assertThrows(IllegalArgumentException::class.java) {
            DetailStateKeyTracker(maxKeys = 0)
            Unit
        }
        assertThrows(IllegalArgumentException::class.java) {
            DetailStateKeyTracker(maxKeys = -1)
            Unit
        }
    }

    @Test
    fun clearAllReturnsAllKeysAndAllowsReuse() {
        val tracker = DetailStateKeyTracker()
        tracker.recordAccess("A")
        tracker.recordAccess("B")
        tracker.recordAccess("C")

        assertEquals(listOf("A", "B", "C"), tracker.clearAll())
        assertTrue(tracker.snapshot().isEmpty())
        assertTrue("clearing an empty tracker returns an empty list", tracker.clearAll().isEmpty())

        assertTrue("the tracker is reusable after clearing", tracker.recordAccess("D").isEmpty())
        assertEquals(listOf("D"), tracker.snapshot())
    }

    @Test
    fun saverRoundTripsOrderAndBounds() {
        val tracker = DetailStateKeyTracker()
        tracker.recordAccess("A")
        tracker.recordAccess("B")
        tracker.recordAccess("C")

        val saved = with(DetailStateKeyTrackerSaver) {
            with(SaverScope { true }) { save(tracker) }
        }
        assertNotNull("the saver must produce a saved value", saved)
        val savedValue = saved!!
        assertTrue("the saved value must be an ArrayList", savedValue is ArrayList<*>)
        assertTrue("the saved value must be a List", savedValue is List<*>)
        val savedList = savedValue as List<*>
        assertTrue("every saved element must be a String", savedList.all { it is String })
        assertTrue("the saved list must respect maxKeys", savedList.size <= DETAIL_STATE_MAX_TRACKED_KEYS)
        val restored = DetailStateKeyTrackerSaver.restore(savedValue)!!
        assertEquals(listOf("A", "B", "C"), restored.snapshot())

        val emptySaved = with(DetailStateKeyTrackerSaver) {
            with(SaverScope { true }) { save(DetailStateKeyTracker()) }
        }
        assertNotNull("an empty tracker still saves a value", emptySaved)
        val emptySavedValue = emptySaved!!
        assertTrue("an empty save is still an ArrayList", emptySavedValue is ArrayList<*>)
        assertTrue((emptySavedValue as List<*>).isEmpty())
        val restoredEmpty = DetailStateKeyTrackerSaver.restore(emptySavedValue)!!
        assertTrue(restoredEmpty.snapshot().isEmpty())

        val fullTracker = DetailStateKeyTracker()
        val fullKeys = (0 until 64).map { "key$it" }
        fullKeys.forEach { fullTracker.recordAccess(it) }
        val fullSaved = with(DetailStateKeyTrackerSaver) {
            with(SaverScope { true }) { save(fullTracker) }
        }
        assertNotNull("a full tracker must save a value", fullSaved)
        val fullSavedValue = fullSaved!!
        val fullSavedList = fullSavedValue as List<*>
        assertEquals("a full tracker must save all 64 keys", 64, fullSavedList.size)
        assertTrue("saved count must never exceed maxKeys", fullSavedList.size <= DETAIL_STATE_MAX_TRACKED_KEYS)
        val restoredFull = DetailStateKeyTrackerSaver.restore(fullSavedValue)!!
        assertEquals(fullKeys, restoredFull.snapshot())

        assertNull(
            "a non-list saved value must be rejected so rememberSaveable falls back to an empty tracker",
            DetailStateKeyTrackerSaver.restore("not a list")
        )
        val viaSaver = DetailStateKeyTrackerSaver.restore(listOf(1, " "))
        assertNotNull(viaSaver)
        val restoredViaSaver = viaSaver!!
        val viaDirect = restoreDetailStateKeyTracker(listOf(1, " "))
        assertEquals(viaDirect.tracker.snapshot(), restoredViaSaver.snapshot())
        assertTrue(restoredViaSaver.snapshot().isEmpty())
    }

    @Test
    fun restoreFiltersInvalidDedupesAndKeepsLast64() {
        val mixed = restoreDetailStateKeyTracker(listOf(1, null, " ", "A", "B", "A", "C"))
        assertEquals(
            "non-String/blank entries are ignored and duplicates keep their last position",
            listOf("B", "A", "C"),
            mixed.tracker.snapshot()
        )
        assertTrue("entries within the bound are not reported as dropped", mixed.droppedKeys.isEmpty())

        val bigList = (0 until 500).map { "k$it" }
        val restored = restoreDetailStateKeyTracker(bigList)
        assertEquals(
            "only the last 64 valid keys remain tracked, oldest to newest",
            (436 until 500).map { "k$it" },
            restored.tracker.snapshot()
        )
        assertEquals(
            "the dropped keys are exactly the oldest valid keys, oldest to newest",
            (0 until 436).map { "k$it" },
            restored.droppedKeys
        )
        assertEquals(
            "the tracker hands the dropped keys to the coordinator exactly once",
            restored.droppedKeys,
            restored.tracker.takeDroppedOnRestore()
        )
        assertTrue("subsequent reads of dropped keys are empty", restored.tracker.takeDroppedOnRestore().isEmpty())

        val evicted = restored.tracker.recordAccess("new")
        assertEquals("accessing a new key after restore evicts the oldest kept key", listOf("k436"), evicted)
        assertEquals(64, restored.tracker.snapshot().size)
        assertEquals(
            (437 until 500).map { "k$it" } + "new",
            restored.tracker.snapshot()
        )
    }

    @Test
    fun evictionRemovesViaProviderKey() {
        val tracker = DetailStateKeyTracker(maxKeys = 3)
        tracker.recordAccess("A")
        tracker.recordAccess("B")
        tracker.recordAccess("C")
        val recorder = RecordingRemove()
        val coordinator = DetailStateRetentionCoordinator(tracker, recorder.removeState)

        coordinator.onState("D", 0)
        assertEquals("an eviction must call removeState with the detail_ provider key", listOf("detail_A"), recorder.calls)
        assertEquals(listOf("B", "C", "D"), tracker.snapshot())
        assertEquals(listOf("B", "C", "D"), coordinator.trackedSnapshot())
        assertTrue(coordinator.pendingSnapshot().isEmpty())
        assertFalse("the current key must never be removed", recorder.calls.contains("detail_D"))

        coordinator.onState("D", 0)
        assertEquals("repeating the same (key, generation) must be a no-op", listOf("detail_A"), recorder.calls)

        coordinator.onState("E", 0)
        assertEquals(listOf("detail_A", "detail_B"), recorder.calls)
        assertEquals(listOf("C", "D", "E"), tracker.snapshot())

        val smallTracker = DetailStateKeyTracker(maxKeys = 3)
        smallTracker.recordAccess("X")
        val smallRecorder = RecordingRemove()
        val smallCoordinator = DetailStateRetentionCoordinator(smallTracker, smallRecorder.removeState)
        smallCoordinator.onState("Y", 0)
        assertTrue("no eviction means no removeState call", smallRecorder.calls.isEmpty())
        smallCoordinator.onState("Y", 0)
        assertTrue("repeating the same state must not call removeState", smallRecorder.calls.isEmpty())
        assertEquals(listOf("X", "Y"), smallTracker.snapshot())

        val prefilled = DetailStateKeyTracker(maxKeys = 3)
        prefilled.recordAccess("A")
        prefilled.recordAccess("B")
        prefilled.recordAccess("C")
        val nullRecorder = RecordingRemove()
        val nullCoordinator = DetailStateRetentionCoordinator(prefilled, nullRecorder.removeState)
        nullCoordinator.onState(null, 0)
        assertTrue("onState(null, 0) must not record or evict", nullRecorder.calls.isEmpty())
        assertEquals(listOf("A", "B", "C"), prefilled.snapshot())
        assertTrue(nullCoordinator.pendingSnapshot().isEmpty())

        nullCoordinator.onState("D", 0)
        assertEquals("the first real key still evicts the oldest", listOf("detail_A"), nullRecorder.calls)
        assertEquals(listOf("B", "C", "D"), prefilled.snapshot())
        nullCoordinator.onState("D", 0)
        assertEquals("repeating the same state must be a no-op", listOf("detail_A"), nullRecorder.calls)
    }

    @Test
    fun resetRemovesTrackedKeysButDefersCurrent() {
        // ADDENDUM §1 scenario 1: a reset keeps the currently displayed key pending.
        val tracker = DetailStateKeyTracker()
        tracker.recordAccess("A")
        tracker.recordAccess("B")
        tracker.recordAccess("C")
        val recorder = RecordingRemove()
        val coordinator = DetailStateRetentionCoordinator(tracker, recorder.removeState)

        coordinator.onState("C", 0)
        assertTrue("recording the already-most-recent current key evicts nothing", recorder.calls.isEmpty())
        assertEquals(listOf("A", "B", "C"), tracker.snapshot())
        assertTrue(coordinator.pendingSnapshot().isEmpty())

        coordinator.onState("C", 1)
        assertEquals(
            "a reset removes every tracked key except the current one, oldest first",
            listOf("detail_A", "detail_B"),
            recorder.calls
        )
        assertFalse("the current provider key must not be removed while displayed", recorder.calls.contains("detail_C"))
        assertTrue(tracker.snapshot().isEmpty())
        assertEquals(listOf("detail_C"), coordinator.pendingSnapshot())

        coordinator.onState("D", 1)
        assertEquals(
            "leaving the reset current key removes it exactly once",
            listOf("detail_A", "detail_B", "detail_C"),
            recorder.calls
        )
        assertEquals(listOf("D"), tracker.snapshot())
        assertTrue(coordinator.pendingSnapshot().isEmpty())

        // Same (key, generation) after a reset is idempotent and keeps the current key pending.
        val repeatTracker = DetailStateKeyTracker()
        repeatTracker.recordAccess("A")
        repeatTracker.recordAccess("B")
        repeatTracker.recordAccess("C")
        val repeatRecorder = RecordingRemove()
        val repeatCoordinator = DetailStateRetentionCoordinator(repeatTracker, repeatRecorder.removeState)
        repeatCoordinator.onState("C", 0)
        repeatCoordinator.onState("C", 1)
        assertEquals(listOf("detail_A", "detail_B"), repeatRecorder.calls)
        assertEquals(listOf("detail_C"), repeatCoordinator.pendingSnapshot())
        assertTrue(repeatTracker.snapshot().isEmpty())

        repeatCoordinator.onState("C", 1)
        assertEquals("repeating the same (key, generation) must not remove again", listOf("detail_A", "detail_B"), repeatRecorder.calls)
        assertTrue(repeatTracker.snapshot().isEmpty())
        assertEquals(listOf("detail_C"), repeatCoordinator.pendingSnapshot())

        repeatCoordinator.onState("E", 1)
        assertEquals(listOf("detail_A", "detail_B", "detail_C"), repeatRecorder.calls)
        assertEquals(listOf("E"), repeatTracker.snapshot())
        assertTrue(repeatCoordinator.pendingSnapshot().isEmpty())

        // ADDENDUM §1 scenario 2: a reset frame switching to a new key removes the old current
        // and records the new key without pending residue.
        val resetSwitchTracker = DetailStateKeyTracker()
        resetSwitchTracker.recordAccess("A")
        resetSwitchTracker.recordAccess("B")
        val resetSwitchRecorder = RecordingRemove()
        val resetSwitchCoordinator =
            DetailStateRetentionCoordinator(resetSwitchTracker, resetSwitchRecorder.removeState)

        resetSwitchCoordinator.onState("B", 1)
        assertEquals(
            "the old current is removed immediately on a reset frame that switches key",
            listOf("detail_A"),
            resetSwitchRecorder.calls
        )
        assertEquals("the new current becomes the only tracked key", listOf("B"), resetSwitchTracker.snapshot())
        assertTrue("the new current must not remain pending", resetSwitchCoordinator.pendingSnapshot().isEmpty())
        assertFalse(resetSwitchRecorder.calls.contains("detail_B"))

        // Empty-tracker reset boundary: selecting a non-null key on the reset frame records it.
        val emptyTracker = DetailStateKeyTracker()
        val emptyRecorder = RecordingRemove()
        val emptyCoordinator = DetailStateRetentionCoordinator(emptyTracker, emptyRecorder.removeState)
        emptyCoordinator.onState("C", 1)
        assertTrue("an empty tracker reset must not call removeState", emptyRecorder.calls.isEmpty())
        assertEquals("the key selected on a reset frame must be tracked", listOf("C"), emptyTracker.snapshot())
        assertTrue(emptyCoordinator.pendingSnapshot().isEmpty())

        // Empty tracker and null selection on the reset frame records nothing.
        val emptyNullTracker = DetailStateKeyTracker()
        val emptyNullRecorder = RecordingRemove()
        val emptyNullCoordinator = DetailStateRetentionCoordinator(emptyNullTracker, emptyNullRecorder.removeState)
        emptyNullCoordinator.onState(null, 1)
        assertTrue(emptyNullRecorder.calls.isEmpty())
        assertTrue(emptyNullTracker.snapshot().isEmpty())
        assertTrue(emptyNullCoordinator.pendingSnapshot().isEmpty())

        // A reset frame with a null selection clears every tracked key immediately.
        val nullResetTracker = DetailStateKeyTracker()
        nullResetTracker.recordAccess("A")
        nullResetTracker.recordAccess("B")
        val nullResetRecorder = RecordingRemove()
        val nullResetCoordinator = DetailStateRetentionCoordinator(nullResetTracker, nullResetRecorder.removeState)
        nullResetCoordinator.onState(null, 1)
        assertEquals(listOf("detail_A", "detail_B"), nullResetRecorder.calls)
        assertTrue(nullResetTracker.snapshot().isEmpty())
        assertTrue(nullResetCoordinator.pendingSnapshot().isEmpty())
    }

    @Test
    fun resetGenerationAdvancesOncePerLibraryResetAndStaysMonotonic() {
        val pointers = LibraryUiPointers(
            readerCoordinator = ReaderRequestCoordinator(),
            cancelLastReadAtWrites = {},
            cancelAttachmentDownload = {},
            initialSortOrder = ItemSortOrder.TITLE_ASC
        )
        val libraryResetGeneration: StateFlow<Long> = pointers.resetGeneration
        assertEquals("a fresh pointer holder starts at generation 0", 0L, libraryResetGeneration.value)
        assertEquals(0L, pointers.resetGeneration.value)

        pointers.oneDriveAuthBrowserLabel.value = "OneDrive"
        pointers.openNoteLoading.value = NoteLoadingTarget("NOTE1", "Paper")
        pointers.resetSelectionAndReaderSession()
        assertEquals("account-switch reset advances the generation by exactly 1", 1L, pointers.resetGeneration.value)
        assertNull("account-switch reset still clears the note loading placeholder", pointers.openNoteLoading.value)
        assertEquals(
            "account-switch reset still keeps the OneDrive browser label",
            "OneDrive",
            pointers.oneDriveAuthBrowserLabel.value
        )

        val afterFirstReset = pointers.resetGeneration.value
        pointers.selectedItemKey.value = "ITEM"
        pointers.openNoteLoading.value = NoteLoadingTarget("NOTE2", "Paper")
        pointers.resetForClearAll()
        assertEquals("clear-all reset advances the generation by exactly 1", 2L, pointers.resetGeneration.value)
        assertTrue("the generation must increase monotonically", pointers.resetGeneration.value > afterFirstReset)
        assertNull("clear-all reset still clears the selected item", pointers.selectedItemKey.value)
        assertNull("clear-all reset still clears the note loading placeholder", pointers.openNoteLoading.value)
        assertNull("clear-all reset still clears the OneDrive browser label", pointers.oneDriveAuthBrowserLabel.value)

        val beforeDirectAdvance = pointers.resetGeneration.value
        pointers.advanceResetGeneration()
        assertEquals(beforeDirectAdvance + 1L, pointers.resetGeneration.value)
        assertEquals(3L, pointers.resetGeneration.value)
        assertTrue(pointers.resetGeneration.value > beforeDirectAdvance)

        // Pointer-level non-reset operations must not advance the library reset signal.
        val stableGeneration = pointers.resetGeneration.value
        pointers.selectedItemKey.value = "ITEM"
        pointers.listSelection.enterSelection()
        pointers.listSelection.toggle("ITEM")
        pointers.listSelection.selectAll(listOf("A", "B"))
        pointers.listSelection.clear()
        pointers.listSelection.reset()
        pointers.openNoteLoading.value = NoteLoadingTarget("NOTE3", "Paper")
        assertEquals(
            "pointer-level selection and note-loading changes must not advance resetGeneration",
            stableGeneration,
            pointers.resetGeneration.value
        )

        // Compile/type wiring check: MainViewModel exposes the pointer's read-only flow as-is.
        val libraryResetGenerationAccessor: (MainViewModel) -> StateFlow<Long> =
            MainViewModel::libraryResetGeneration
        assertNotNull(
            "MainViewModel must expose libraryResetGeneration: StateFlow<Long>",
            libraryResetGenerationAccessor
        )
    }

    @Test
    fun restoreWithCurrentKeyAndPendingDrainConsistent() {
        // A legal (<= 64) restore followed by the first state: the current key moves to most
        // recent, nothing is removed, and repeating the same state is a no-op.
        val restored = restoreDetailStateKeyTracker(listOf("A", "B", "C"))
        assertTrue(restored.droppedKeys.isEmpty())
        val recorder = RecordingRemove()
        val coordinator = DetailStateRetentionCoordinator(restored.tracker, recorder.removeState)

        coordinator.onState("A", 0)
        assertEquals("re-selecting a restored key moves it to most recent", listOf("B", "C", "A"), restored.tracker.snapshot())
        assertTrue("a restored current key must not be removed", recorder.calls.isEmpty())
        assertTrue(coordinator.pendingSnapshot().isEmpty())

        coordinator.onState("A", 0)
        assertTrue("repeating the same (key, generation) must not call removeState", recorder.calls.isEmpty())
        assertEquals(listOf("B", "C", "A"), restored.tracker.snapshot())

        coordinator.onState("D", 0)
        assertTrue("below the 64-key bound there is no eviction", recorder.calls.isEmpty())
        assertEquals(listOf("B", "C", "A", "D"), restored.tracker.snapshot())

        // A reset frame after restore absorbs the new current from pending and removes the old key.
        val resetRestored = restoreDetailStateKeyTracker(listOf("A", "B"))
        val resetRecorder = RecordingRemove()
        val resetCoordinator = DetailStateRetentionCoordinator(resetRestored.tracker, resetRecorder.removeState)
        resetCoordinator.onState("A", 0)
        assertEquals(listOf("B", "A"), resetRestored.tracker.snapshot())
        assertTrue(resetRecorder.calls.isEmpty())

        resetCoordinator.onState("B", 1)
        assertEquals(listOf("detail_A"), resetRecorder.calls)
        assertEquals("the new current must be absorbed into the tracker", listOf("B"), resetRestored.tracker.snapshot())
        assertTrue("the absorbed current must not remain pending", resetCoordinator.pendingSnapshot().isEmpty())
        assertFalse(resetRecorder.calls.contains("detail_B"))

        resetCoordinator.onState("B", 1)
        assertEquals("repeating the same (key, generation) must not call removeState", listOf("detail_A"), resetRecorder.calls)

        // Restored over the bound: dropped keys != current are drained once; the current key is
        // never removed and no dropped key stays pending.
        val bigRestore = restoreDetailStateKeyTracker((0 until 500).map { "k$it" })
        val bigRecorder = RecordingRemove()
        val bigCoordinator = DetailStateRetentionCoordinator(bigRestore.tracker, bigRecorder.removeState)
        val expectedDroppedProviders = (0 until 436).map { "detail_k$it" }

        bigCoordinator.onState("k499", 0)
        assertEquals(
            "dropped keys not equal to current must be removed once, oldest first",
            expectedDroppedProviders,
            bigRecorder.calls
        )
        assertEquals("each dropped provider must be removed exactly once", bigRecorder.calls.size, bigRecorder.calls.toSet().size)
        assertFalse("the current key must never be removed", bigRecorder.calls.contains("detail_k499"))
        assertEquals(
            "only the last 64 restored keys remain tracked",
            (436 until 500).map { "k$it" },
            bigRestore.tracker.snapshot()
        )
        assertTrue(bigCoordinator.pendingSnapshot().isEmpty())

        bigCoordinator.onState("k499", 0)
        assertEquals(
            "a second identical state must add no removeState calls",
            expectedDroppedProviders,
            bigRecorder.calls
        )

        // The recording fake treats removeState for a missing key as a no-op and tolerates repeats.
        bigRecorder.removeState("detail_missing")
        bigRecorder.removeState("detail_missing")
        assertEquals(2, bigRecorder.calls.count { it == "detail_missing" })
    }
}
