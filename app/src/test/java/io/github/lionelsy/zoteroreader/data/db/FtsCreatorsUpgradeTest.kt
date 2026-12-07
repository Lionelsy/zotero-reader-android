package io.github.lionelsy.zoteroreader.data.db

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Behaviour of the once-only `creatorsText` upgrade: [FtsCreatorsIndexUpgrade.needsRebuild] and
 * [FtsCreatorsIndexUpgrade.runOnce]. The suspend wiring runs on the JVM with fake lambdas, so the
 * "rebuild once, then remember it" rule does not depend on a real database.
 */
class FtsCreatorsUpgradeTest {

    @Test
    fun needsRebuild_onlyWhenTheMarkerIsMissingAndTheLibraryHasItems() {
        assertFalse(FtsCreatorsIndexUpgrade.needsRebuild(markerRecorded = false, activeItemCount = 0))
        assertTrue(FtsCreatorsIndexUpgrade.needsRebuild(markerRecorded = false, activeItemCount = 1))
        assertFalse(FtsCreatorsIndexUpgrade.needsRebuild(markerRecorded = true, activeItemCount = 5))
        assertFalse(FtsCreatorsIndexUpgrade.needsRebuild(markerRecorded = true, activeItemCount = 0))
    }

    @Test
    fun runOnce_rebuildsAndRecordsTheMarkerAfterTheRebuild() = runBlocking {
        val events = mutableListOf<String>()

        FtsCreatorsIndexUpgrade.runOnce(
            markerRecorded = false,
            activeItemCount = { events += "count"; 3 },
            rebuild = { events += "rebuild" },
            recordDone = { events += "record" }
        )

        assertEquals(
            "a failure between rebuild and record must be retried on the next launch",
            listOf("count", "rebuild", "record"),
            events
        )
    }

    @Test
    fun runOnce_doesNothingWhenTheMarkerIsAlreadyRecorded() = runBlocking {
        val events = mutableListOf<String>()

        FtsCreatorsIndexUpgrade.runOnce(
            markerRecorded = true,
            activeItemCount = { events += "count"; 5 },
            rebuild = { events += "rebuild" },
            recordDone = { events += "record" }
        )

        assertTrue(events.isEmpty())
    }

    @Test
    fun runOnce_marksAnEmptyLibraryWithoutSpendingARebuild() = runBlocking {
        var rebuilt = false
        var recorded = false

        FtsCreatorsIndexUpgrade.runOnce(
            markerRecorded = false,
            activeItemCount = { 0 },
            rebuild = { rebuilt = true },
            recordDone = { recorded = true }
        )

        assertFalse("a fresh install gets creatorsText from its first sync", rebuilt)
        assertTrue("the empty library still satisfies the upgrade", recorded)
    }

    @Test
    fun runOnce_leavesTheMarkerUnsetWhenTheRebuildFails() = runBlocking {
        var recorded = false
        try {
            FtsCreatorsIndexUpgrade.runOnce(
                markerRecorded = false,
                activeItemCount = { 1 },
                rebuild = { throw IllegalStateException("index rebuild failed") },
                recordDone = { recorded = true }
            )
            fail("the rebuild failure must reach the caller")
        } catch (expected: IllegalStateException) {
            assertEquals("index rebuild failed", expected.message)
        }
        assertFalse("the next launch must retry", recorded)
    }
}
