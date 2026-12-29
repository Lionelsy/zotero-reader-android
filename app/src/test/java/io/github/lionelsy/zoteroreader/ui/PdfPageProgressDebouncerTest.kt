package io.github.lionelsy.zoteroreader.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H3-02 red-newapi virtual-clock tests for [PdfPageProgressDebouncer] (DESIGN-A §5.2 T3): a
 * persistable page fires exactly at 450 ms and not before, rescheduling cancels the previous
 * pending save and dedups the same page, an unpersistable renderer is not scheduled until it
 * settles (re-checked at fire time), and cancel drops the pending save so a later schedule fires.
 *
 * Every method references the frozen H3-02 new type, so this file compiles only after the fix.
 * `advanceTimeBy` is half-open; every boundary assertion is followed by `runCurrent()`. No test
 * sleeps, waits unboundedly or reads source text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfPageProgressDebouncerTest {

    @Test
    fun debouncedSaveFiresExactlyAt450msNotBefore() = runTest {
        val persisted = mutableListOf<Pair<Int, Int>>()
        val debouncer = PdfPageProgressDebouncer(
            scope = backgroundScope,
            delayMillis = PDF_PAGE_SAVE_DEBOUNCE_MS,
            onPersist = { page, total -> persisted += page to total }
        )
        debouncer.schedule(8, 20, persistable = true, stillPersistable = { true })

        advanceTimeBy(449)
        runCurrent()
        assertTrue("no save may fire before 450 ms", persisted.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals("the save fires exactly at 450 ms", listOf(8 to 20), persisted)
    }

    @Test
    fun reschedulingCancelsThePreviousPendingSaveAndDedupsTheSamePage() = runTest {
        val persisted = mutableListOf<Pair<Int, Int>>()
        val debouncer = PdfPageProgressDebouncer(
            scope = backgroundScope,
            delayMillis = PDF_PAGE_SAVE_DEBOUNCE_MS,
            onPersist = { page, total -> persisted += page to total }
        )

        debouncer.schedule(4, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(200)
        debouncer.schedule(8, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(449)
        runCurrent()
        assertTrue("the superseded page 4 save and the pending page 8 save must not fire at 649 ms", persisted.isEmpty())

        advanceTimeBy(1)
        runCurrent()
        assertEquals("only the rescheduled page 8 save fires", listOf(8 to 20), persisted)

        debouncer.schedule(8, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(450)
        runCurrent()
        assertEquals("the same page and total are deduplicated", listOf(8 to 20), persisted)

        debouncer.schedule(9, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(450)
        runCurrent()
        assertEquals("a new page fires after the debounce window", listOf(8 to 20, 9 to 20), persisted)
    }

    @Test
    fun unpersistableRendererIsNotScheduledUntilItSettles() = runTest {
        val persisted = mutableListOf<Pair<Int, Int>>()
        val debouncer = PdfPageProgressDebouncer(
            scope = backgroundScope,
            delayMillis = PDF_PAGE_SAVE_DEBOUNCE_MS,
            onPersist = { page, total -> persisted += page to total }
        )

        debouncer.schedule(8, 20, persistable = false, stillPersistable = { true })
        advanceTimeBy(1000)
        runCurrent()
        assertTrue("an unpersistable renderer is never scheduled", persisted.isEmpty())

        debouncer.schedule(8, 20, persistable = true, stillPersistable = { false })
        advanceTimeBy(450)
        runCurrent()
        assertTrue("the fire-time stillPersistable check suppresses the save", persisted.isEmpty())

        debouncer.schedule(8, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(450)
        runCurrent()
        assertEquals("a settled persistable renderer saves once", listOf(8 to 20), persisted)
    }

    @Test
    fun cancelDropsThePendingSaveAndAllowsTheNextScheduleToFire() = runTest {
        val persisted = mutableListOf<Pair<Int, Int>>()
        val debouncer = PdfPageProgressDebouncer(
            scope = backgroundScope,
            delayMillis = PDF_PAGE_SAVE_DEBOUNCE_MS,
            onPersist = { page, total -> persisted += page to total }
        )

        debouncer.schedule(8, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(449)
        debouncer.cancel()
        advanceTimeBy(100)
        runCurrent()
        assertTrue("cancel drops the pending save even after the original deadline", persisted.isEmpty())

        debouncer.schedule(8, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(450)
        runCurrent()
        assertEquals("a fresh schedule after cancel fires once", listOf(8 to 20), persisted)
    }
}
