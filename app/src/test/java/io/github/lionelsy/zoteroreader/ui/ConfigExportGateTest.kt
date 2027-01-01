package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the export maintenance gate: clearing keeps its own copy, an exclusive
 * maintenance lease refuses export with the existing maintenance copy, and the export protocol
 * takes exactly one shared lease and always releases it.
 */
class ConfigExportGateTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private fun localizedStrings(): List<AppStrings> = listOf(chinese, english)

    /**
     * Mirrors the export entry protocol: acquire a shared lease, ask the gate for a blocker that
     * treats a refused shared lease as maintenance busy, close the lease on refusal and in a
     * `finally` block, and run the export body only when nothing blocks.
     */
    private fun <T> runExportProtocol(
        gate: MaintenanceGate?,
        localized: AppStrings,
        isClearing: Boolean = false,
        block: () -> T
    ): Result<T> {
        val lease = gate?.tryAcquireShared()
        val blocked = ConfigExportGate.blockReason(
            isClearing = isClearing,
            maintenanceBusy = gate != null && lease == null,
            strings = localized
        )
        if (blocked != null) {
            lease?.close()
            return Result.failure(IllegalStateException(blocked))
        }
        return try {
            Result.success(block())
        } finally {
            lease?.close()
        }
    }

    @Test
    fun clearingIsReportedBeforeMaintenanceBusy() {
        for (localized in localizedStrings()) {
            val clearingCopy = localized[R.string.viewmodel_clearing_in_progress]
            val maintenanceCopy = localized[R.string.viewmodel_maintenance_in_progress]
            assertNotEquals(clearingCopy, maintenanceCopy)
            assertEquals(
                "clearing must outrank maintenance busy",
                clearingCopy,
                ConfigExportGate.blockReason(
                    isClearing = true,
                    maintenanceBusy = true,
                    strings = localized
                )
            )
            assertEquals(
                "clearing alone must keep the clearing copy",
                clearingCopy,
                ConfigExportGate.blockReason(
                    isClearing = true,
                    maintenanceBusy = false,
                    strings = localized
                )
            )
        }
    }

    @Test
    fun exclusiveMaintenanceRefusesExportWithTheExistingMaintenanceMessage() {
        for (localized in localizedStrings()) {
            val maintenanceCopy = localized[R.string.viewmodel_maintenance_in_progress]
            val reason = ConfigExportGate.blockReason(
                isClearing = false,
                maintenanceBusy = true,
                strings = localized
            )
            assertEquals(
                "maintenance busy must reuse the existing maintenance copy",
                maintenanceCopy,
                reason
            )
            assertNotEquals(
                "maintenance busy must not borrow the clearing copy",
                localized[R.string.viewmodel_clearing_in_progress],
                reason
            )
        }
    }

    @Test
    fun freeGateAllowsExport() {
        for (localized in localizedStrings()) {
            assertNull(
                ConfigExportGate.blockReason(
                    isClearing = false,
                    maintenanceBusy = false,
                    strings = localized
                )
            )
        }
    }

    @Test
    fun exportRunsUnderASharedLeaseAndReleasesIt() {
        val gate = MaintenanceGate()
        var blockRuns = 0
        val result = runExportProtocol(gate = gate, localized = chinese) {
            blockRuns += 1
            assertEquals(
                "the running export must own exactly one shared lease",
                1,
                gate.activeSharedCount
            )
            assertFalse("the export must not take an exclusive lease", gate.isExclusiveHeld)
            val nested = gate.tryAcquireShared()
            assertNotNull("a shared gate must still admit shared owners", nested)
            try {
                assertEquals(2, gate.activeSharedCount)
            } finally {
                nested?.close()
            }
            assertEquals(1, gate.activeSharedCount)
            "exported"
        }
        assertTrue(result.isSuccess)
        assertEquals("exported", result.getOrNull())
        assertEquals(1, blockRuns)
        assertEquals("the shared lease must be released", 0, gate.activeSharedCount)
        assertFalse(gate.isExclusiveHeld)

        val exclusive = gate.tryAcquireExclusive()
        assertNotNull("a released export lease must allow exclusive maintenance", exclusive)
        try {
            assertTrue(gate.isExclusiveHeld)
            assertNull(
                "exclusive maintenance must refuse a new shared export",
                gate.tryAcquireShared()
            )
        } finally {
            exclusive?.close()
        }
        assertFalse(gate.isExclusiveHeld)
        assertEquals(0, gate.activeSharedCount)
        val afterRelease = gate.tryAcquireShared()
        assertNotNull(afterRelease)
        afterRelease?.close()
    }

    @Test
    fun exclusiveGateRefusesExportWithoutRunningTheExportBlock() {
        val gate = MaintenanceGate()
        val exclusive = gate.tryAcquireExclusive()
        assertNotNull(exclusive)
        try {
            for (localized in localizedStrings()) {
                var blockRuns = 0
                val result = runExportProtocol(gate = gate, localized = localized) {
                    blockRuns += 1
                    "exported"
                }
                assertTrue(
                    "an externally held exclusive lease must refuse export",
                    result.isFailure
                )
                assertEquals(
                    localized[R.string.viewmodel_maintenance_in_progress],
                    result.exceptionOrNull()?.message
                )
                assertEquals("the export body must not run", 0, blockRuns)
            }
            assertEquals("refused exports must not leak a shared lease", 0, gate.activeSharedCount)
            assertTrue(gate.isExclusiveHeld)
        } finally {
            exclusive?.close()
        }
        assertFalse(gate.isExclusiveHeld)
    }

    @Test
    fun nullGateKeepsLegacyExportUngated() {
        var blockRuns = 0
        val result = runExportProtocol(gate = null, localized = chinese) {
            blockRuns += 1
            "exported"
        }
        assertTrue("a null gate must not block export", result.isSuccess)
        assertEquals("exported", result.getOrNull())
        assertEquals(1, blockRuns)

        var clearingBlockRuns = 0
        val refused = runExportProtocol(gate = null, localized = chinese, isClearing = true) {
            clearingBlockRuns += 1
            "exported"
        }
        assertTrue("legacy clearing must still refuse export", refused.isFailure)
        assertEquals(
            chinese[R.string.viewmodel_clearing_in_progress],
            refused.exceptionOrNull()?.message
        )
        assertEquals(0, clearingBlockRuns)
    }
}
