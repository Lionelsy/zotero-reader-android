package io.github.lionelsy.zoteroreader.data.onedrive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure state-machine behaviour of the shared Graph throttle gate: fresh idle state, exact
 * deadline boundaries for short cooldowns, forward-only deadline movement, true-deadline
 * recording for over-cap Retry-After values, pure reads inside a long cooldown, dynamic cap
 * evaluation, saturating arithmetic and per-instance isolation.
 */
class OneDriveThrottleGateTest {

    @Test
    fun freshGateAllowsImmediatelyAndReportsNoCooldown() {
        val gate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)

        assertEquals(OneDriveThrottleGate.Permit.Proceed, gate.check(0L))
        assertEquals(0L, gate.remainingMillis(0L))
        assertFalse(gate.isCoolingDown(0L))
    }

    @Test
    fun shortThrottleBlocksUntilExactlyAtSharedDeadline() {
        val gate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)

        val outcome = gate.recordThrottle(10L, 120L)

        assertEquals(10_000L, outcome.ownWaitMillis)
        assertFalse(outcome.longCooldown)
        assertEquals(OneDriveThrottleGate.Permit.Wait(10_000L), gate.check(0L))
        assertEquals(OneDriveThrottleGate.Permit.Wait(1L), gate.check(9_999L))
        assertEquals(OneDriveThrottleGate.Permit.Proceed, gate.check(10_000L))
        assertEquals(OneDriveThrottleGate.Permit.Proceed, gate.check(10_001L))
        assertEquals(1_000L, gate.remainingMillis(9_000L))
        assertTrue(gate.isCoolingDown(9_999L))
        assertFalse(gate.isCoolingDown(10_000L))
    }

    @Test
    fun missingHeaderFallsBackToFiveSecondsAndNonPositiveIsFlooredToOneSecond() {
        val missingHeaderGate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)
        val zeroHeaderGate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)
        val negativeHeaderGate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)

        assertEquals(5_000L, missingHeaderGate.recordThrottle(null, 120L).ownWaitMillis)
        assertEquals(1_000L, zeroHeaderGate.recordThrottle(0L, 120L).ownWaitMillis)
        assertEquals(1_000L, negativeHeaderGate.recordThrottle(-5L, 120L).ownWaitMillis)

        val shortCapFloorGate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)
        val shortCapFloorOutcome = shortCapFloorGate.recordThrottle(1L, 0L)
        assertEquals(1_000L, shortCapFloorOutcome.ownWaitMillis)
        assertFalse(shortCapFloorOutcome.longCooldown)

        val longCapFloorGate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)
        val longCapFloorOutcome = longCapFloorGate.recordThrottle(2L, 0L)
        assertNull(longCapFloorOutcome.ownWaitMillis)
        assertTrue(longCapFloorOutcome.longCooldown)
    }

    @Test
    fun shorterLaterThrottleNeverShortensTheActiveDeadline() {
        var now = 0L
        val gate = OneDriveThrottleGate(clock = { now }, defaultWaitSeconds = 5L)

        gate.recordThrottle(30L, 120L)
        now = 2_000L
        val outcome = gate.recordThrottle(5L, 120L)

        assertEquals(28_000L, outcome.ownWaitMillis)
        assertEquals(OneDriveThrottleGate.Permit.Wait(1L), gate.check(29_999L))
        assertEquals(OneDriveThrottleGate.Permit.Proceed, gate.check(30_000L))
    }

    @Test
    fun laterLongerShortThrottleExtendsSharedDeadline() {
        var now = 0L
        val gate = OneDriveThrottleGate(clock = { now }, defaultWaitSeconds = 5L)

        gate.recordThrottle(10L, 120L)
        now = 1_000L
        val outcome = gate.recordThrottle(30L, 120L)

        assertEquals(30_000L, outcome.ownWaitMillis)
        assertEquals(OneDriveThrottleGate.Permit.Wait(1L), gate.check(30_999L))
        assertEquals(OneDriveThrottleGate.Permit.Proceed, gate.check(31_000L))
    }

    @Test
    fun retryAfterAboveCapRecordsTrueDeadlineWithoutTruncatingToCap() {
        val gate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)

        val outcome = gate.recordThrottle(300L, 120L)

        assertNull(outcome.ownWaitMillis)
        assertTrue(outcome.longCooldown)
        assertEquals(OneDriveThrottleGate.Permit.FastFail(300L), gate.check(0L))
        assertEquals(OneDriveThrottleGate.Permit.FastFail(1L), gate.check(299_999L))
        assertEquals(OneDriveThrottleGate.Permit.Proceed, gate.check(300_000L))
        assertEquals(300_000L, gate.remainingMillis(0L))
    }

    @Test
    fun checkingInsideLongCooldownIsPureAndNeverExtendsDeadline() {
        val gate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)

        gate.recordThrottle(300L, 120L)

        assertEquals(OneDriveThrottleGate.Permit.FastFail(299L), gate.check(1_000L))
        assertEquals(OneDriveThrottleGate.Permit.FastFail(200L), gate.check(100_000L))
        assertEquals(200_000L, gate.remainingMillis(100_000L))
        assertEquals(OneDriveThrottleGate.Permit.Proceed, gate.check(300_000L))
    }

    @Test
    fun longCooldownUpgradesActiveShortCooldownAndShortNeverClearsIt() {
        var now = 0L
        val gate = OneDriveThrottleGate(clock = { now }, defaultWaitSeconds = 5L)

        gate.recordThrottle(10L, 120L)
        now = 1_000L
        val upgrade = gate.recordThrottle(300L, 120L)

        assertNull(upgrade.ownWaitMillis)
        assertTrue(upgrade.longCooldown)
        assertEquals(OneDriveThrottleGate.Permit.FastFail(299L), gate.check(2_000L))
        assertEquals(OneDriveThrottleGate.Permit.FastFail(291L), gate.check(10_000L))

        now = 11_000L
        val shortLater = gate.recordThrottle(5L, 120L)

        assertEquals(290_000L, shortLater.ownWaitMillis)
        assertTrue(shortLater.longCooldown)
        assertEquals(OneDriveThrottleGate.Permit.FastFail(290L), gate.check(11_000L))
        assertEquals(OneDriveThrottleGate.Permit.Proceed, gate.check(301_000L))
    }

    @Test
    fun dynamicCapIsEvaluatedPerRegistrationAndEqualityIsShort() {
        val longGate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)
        val longOutcome = longGate.recordThrottle(60L, 30L)
        assertNull(longOutcome.ownWaitMillis)
        assertTrue(longOutcome.longCooldown)

        val equalGate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)
        val equalOutcome = equalGate.recordThrottle(30L, 30L)
        assertEquals(30_000L, equalOutcome.ownWaitMillis)
        assertFalse(equalOutcome.longCooldown)

        var now = 0L
        val dynamicGate = OneDriveThrottleGate(clock = { now }, defaultWaitSeconds = 5L)
        dynamicGate.recordThrottle(60L, 120L)
        now = 1_000L
        val dynamicOutcome = dynamicGate.recordThrottle(20L, 10L)
        assertNull(dynamicOutcome.ownWaitMillis)
        assertTrue(dynamicOutcome.longCooldown)
        assertEquals(OneDriveThrottleGate.Permit.FastFail(58L), dynamicGate.check(2_000L))
        assertEquals(OneDriveThrottleGate.Permit.Proceed, dynamicGate.check(60_000L))
    }

    @Test
    fun saturatingArithmeticNeverOverflowsOrProducesNegativeWaits() {
        val maxGate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)
        val maxOutcome = maxGate.recordThrottle(Long.MAX_VALUE, 120L)
        assertNull(maxOutcome.ownWaitMillis)
        val saturatedRemaining = maxGate.remainingMillis(0L)
        assertEquals(Long.MAX_VALUE / 1_000L * 1_000L, saturatedRemaining)
        assertTrue(saturatedRemaining > 0L)
        assertEquals(
            OneDriveThrottleGate.Permit.FastFail(9_223_372_036_854_775L),
            maxGate.check(0L)
        )

        val fixedNow = Long.MAX_VALUE - 100L
        val nearMaxGate = OneDriveThrottleGate(clock = { fixedNow }, defaultWaitSeconds = 5L)
        val nearMaxOutcome = nearMaxGate.recordThrottle(10L, 120L)
        assertEquals(100L, nearMaxOutcome.ownWaitMillis)
        assertEquals(
            OneDriveThrottleGate.Permit.Wait(1L),
            nearMaxGate.check(Long.MAX_VALUE - 1L)
        )
        assertEquals(OneDriveThrottleGate.Permit.Proceed, nearMaxGate.check(Long.MAX_VALUE))

        val maxSecondsGate = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)
        val maxSecondsOutcome = maxSecondsGate.recordThrottle(9_223_372_036_854_775L, 120L)
        assertEquals(9_223_372_036_854_775_000L, maxSecondsGate.remainingMillis(0L))
        assertNull(maxSecondsOutcome.ownWaitMillis)
    }

    @Test
    fun separateGateInstancesDoNotShareCooldownState() {
        val gateA = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)
        val gateB = OneDriveThrottleGate(clock = { 0L }, defaultWaitSeconds = 5L)

        gateA.recordThrottle(60L, 120L)

        assertTrue(gateA.isCoolingDown(0L))
        assertEquals(OneDriveThrottleGate.Permit.Proceed, gateB.check(0L))
        assertEquals(0L, gateB.remainingMillis(0L))
    }
}
