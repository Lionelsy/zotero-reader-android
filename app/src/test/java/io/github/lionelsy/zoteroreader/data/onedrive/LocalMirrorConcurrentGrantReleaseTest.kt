package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Behavioural coverage for concurrent local-mirror picks that share one SAF tree URI: a late
 * probe from an older generation must not release a grant still owned by the live configured
 * folder or by a newer pick of the same tree, while a different-URI pick still releases its own
 * grant. Path comparison only trims and lowercases the `content://` scheme.
 */
class LocalMirrorConcurrentGrantReleaseTest {

    private val strings = ResourceFileAppStrings()

    private companion object {
        const val PICKED = "content://picked/tree"
        const val OTHER = "content://other/tree"
        const val OLD = "content://old/tree"
    }

    private class PausedProbe(
        val requestedPath: String,
        val previousPath: String,
        val configured: () -> String,
        val isClearing: () -> Boolean = { false },
        val result: suspend () -> LocalMirrorStatus = { LocalMirrorStatus.SafAccessible("Zotero") }
    ) {
        val releases = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
    }

    private fun launchPausedProbe(
        scope: CoroutineScope,
        gate: LocalMirrorProbeGate,
        updateId: Long,
        probe: PausedProbe,
        strings: AppStrings
    ): Deferred<LocalMirrorProbeOutcome> = scope.async {
        probeLocalMirrorUpdate(
            gate = gate,
            updateId = updateId,
            requestedPath = probe.requestedPath,
            previousPath = probe.previousPath,
            probeStatus = {
                probe.entered.complete(Unit)
                probe.resume.await()
                probe.result()
            },
            releaseSafGrant = { probe.releases += it },
            isClearing = probe.isClearing,
            strings = strings,
            configuredPath = probe.configured
        )
    }

    @Test
    fun sameUriTwoInFlightPicksNeverReleaseTheSharedGrant() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val probe = PausedProbe(PICKED, OLD, configured = { OLD })
        val job = launchPausedProbe(this, gate, id1, probe, strings)
        withTimeout(5_000L) { probe.entered.await() }

        val id2 = gate.begin(PICKED)
        probe.resume.complete(Unit)
        val outcome1 = withTimeout(5_000L) { job.await() }

        assertEquals(LocalMirrorProbeOutcome.Superseded, outcome1)
        assertTrue(probe.releases.isEmpty())
        assertEquals(PICKED, gate.latestRequestPathIfNewerThan(id1))

        val outcome2 = probeLocalMirrorUpdate(
            gate = gate,
            updateId = id2,
            requestedPath = PICKED,
            previousPath = OLD,
            probeStatus = { LocalMirrorStatus.SafAccessible("Zotero") },
            releaseSafGrant = { probe.releases += it },
            isClearing = { false },
            strings = strings,
            configuredPath = { OLD }
        )
        assertTrue(outcome2 is LocalMirrorProbeOutcome.Decided)
        val plan2 = (outcome2 as LocalMirrorProbeOutcome.Decided).plan
        assertEquals(PICKED, plan2.persistedPath)
        assertEquals(OLD, plan2.releasePreviousPath)
        assertTrue(plan2.snackbar is LocalMirrorUpdateSnackbar.Connected)
        assertTrue(probe.releases.isEmpty())
    }

    @Test
    fun supersededPickAfterTheNewPickCommittedAndRefreshedKeepsTheConfiguredGrant() = runBlocking {
        val gate = LocalMirrorProbeGate()
        var configured = OLD
        val id1 = gate.begin(PICKED)
        val probe = PausedProbe(PICKED, OLD, configured = { configured })
        val job = launchPausedProbe(this, gate, id1, probe, strings)
        withTimeout(5_000L) { probe.entered.await() }

        configured = PICKED
        gate.begin()
        probe.resume.complete(Unit)
        val outcome = withTimeout(5_000L) { job.await() }

        assertNull(gate.latestRequestPathIfNewerThan(id1))
        assertEquals(LocalMirrorProbeOutcome.Superseded, outcome)
        assertTrue(probe.releases.isEmpty())
    }

    @Test
    fun tripleProtectionKeepsTheCommittedGrantWhileANewerDifferentPickIsInFlight() = runBlocking {
        val gate = LocalMirrorProbeGate()
        var configured = OLD
        val id1 = gate.begin(PICKED)
        val probe = PausedProbe(PICKED, OLD, configured = { configured })
        val job = launchPausedProbe(this, gate, id1, probe, strings)
        withTimeout(5_000L) { probe.entered.await() }

        configured = PICKED
        val id3 = gate.begin(OTHER)
        probe.resume.complete(Unit)
        val outcome1 = withTimeout(5_000L) { job.await() }
        assertEquals(LocalMirrorProbeOutcome.Superseded, outcome1)
        assertTrue(probe.releases.isEmpty())

        val outcome3 = probeLocalMirrorUpdate(
            gate = gate,
            updateId = id3,
            requestedPath = OTHER,
            previousPath = OLD,
            probeStatus = { LocalMirrorStatus.SafPermissionRevoked("Zotero") },
            releaseSafGrant = { probe.releases += it },
            isClearing = { false },
            strings = strings,
            configuredPath = { configured }
        )
        assertTrue(outcome3 is LocalMirrorProbeOutcome.Decided)
        val plan3 = (outcome3 as LocalMirrorProbeOutcome.Decided).plan
        assertNull(plan3.persistedPath)
        assertNull(plan3.releasePreviousPath)
        assertTrue(plan3.snackbar is LocalMirrorUpdateSnackbar.Rejected)
        assertEquals(listOf(OTHER), probe.releases)
    }

    @Test
    fun differentUriSupersededPickReleasesItsOwnGrantAndConnectedPlanReleasesTheOldOne() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val probe = PausedProbe(PICKED, OLD, configured = { OLD })
        val job = launchPausedProbe(this, gate, id1, probe, strings)
        withTimeout(5_000L) { probe.entered.await() }

        val id2 = gate.begin(OTHER)
        probe.resume.complete(Unit)
        val outcome1 = withTimeout(5_000L) { job.await() }
        assertEquals(LocalMirrorProbeOutcome.Superseded, outcome1)
        assertEquals(listOf(PICKED), probe.releases)

        val outcome2 = probeLocalMirrorUpdate(
            gate = gate,
            updateId = id2,
            requestedPath = OTHER,
            previousPath = OLD,
            probeStatus = { LocalMirrorStatus.SafAccessible("Zotero") },
            releaseSafGrant = { probe.releases += it },
            isClearing = { false },
            strings = strings,
            configuredPath = { OLD }
        )
        assertTrue(outcome2 is LocalMirrorProbeOutcome.Decided)
        val plan2 = (outcome2 as LocalMirrorProbeOutcome.Decided).plan
        assertEquals(OTHER, plan2.persistedPath)
        assertEquals(OLD, plan2.releasePreviousPath)
        assertTrue(plan2.snackbar is LocalMirrorUpdateSnackbar.Connected)
        assertEquals(listOf(PICKED), probe.releases)
    }

    @Test
    fun differentUriRejectedPickReleasesOnlyItsOwnGrant() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val probe = PausedProbe(PICKED, OLD, configured = { OLD })
        val job = launchPausedProbe(this, gate, id1, probe, strings)
        withTimeout(5_000L) { probe.entered.await() }

        val id2 = gate.begin(OTHER)
        probe.resume.complete(Unit)
        val outcome1 = withTimeout(5_000L) { job.await() }
        assertEquals(LocalMirrorProbeOutcome.Superseded, outcome1)
        assertEquals(listOf(PICKED), probe.releases)

        val outcome2 = probeLocalMirrorUpdate(
            gate = gate,
            updateId = id2,
            requestedPath = OTHER,
            previousPath = OLD,
            probeStatus = { LocalMirrorStatus.SafPermissionRevoked("Zotero") },
            releaseSafGrant = { probe.releases += it },
            isClearing = { false },
            strings = strings,
            configuredPath = { OLD }
        )
        assertTrue(outcome2 is LocalMirrorProbeOutcome.Decided)
        val plan2 = (outcome2 as LocalMirrorProbeOutcome.Decided).plan
        assertNull(plan2.persistedPath)
        assertNull(plan2.releasePreviousPath)
        assertTrue(plan2.snackbar is LocalMirrorUpdateSnackbar.Rejected)
        assertEquals(listOf(PICKED, OTHER), probe.releases)
    }

    @Test
    fun rePickingTheConfiguredSafFolderWhileAnotherUriIsPickedKeepsItsGrant() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val probe = PausedProbe(PICKED, "  $PICKED  ", configured = { PICKED })
        val job = launchPausedProbe(this, gate, id1, probe, strings)
        withTimeout(5_000L) { probe.entered.await() }

        val id2 = gate.begin(OTHER)
        probe.resume.complete(Unit)
        val outcome1 = withTimeout(5_000L) { job.await() }
        assertEquals(LocalMirrorProbeOutcome.Superseded, outcome1)
        assertTrue(probe.releases.isEmpty())

        val outcome2 = probeLocalMirrorUpdate(
            gate = gate,
            updateId = id2,
            requestedPath = OTHER,
            previousPath = PICKED,
            probeStatus = { LocalMirrorStatus.SafAccessible("Zotero") },
            releaseSafGrant = { probe.releases += it },
            isClearing = { false },
            strings = strings,
            configuredPath = { PICKED }
        )
        assertTrue(outcome2 is LocalMirrorProbeOutcome.Decided)
        val plan2 = (outcome2 as LocalMirrorProbeOutcome.Decided).plan
        assertEquals(OTHER, plan2.persistedPath)
        assertEquals(PICKED, plan2.releasePreviousPath)
        assertTrue(probe.releases.isEmpty())
    }

    @Test
    fun refreshGenerationNeverProtectsTheInFlightPick() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val probe = PausedProbe(PICKED, OLD, configured = { OLD })
        val job = launchPausedProbe(this, gate, id1, probe, strings)
        withTimeout(5_000L) { probe.entered.await() }

        gate.begin()
        probe.resume.complete(Unit)
        val outcome = withTimeout(5_000L) { job.await() }

        assertNull(gate.latestRequestPath())
        assertNull(gate.latestRequestPathIfNewerThan(id1))
        assertEquals(LocalMirrorProbeOutcome.Superseded, outcome)
        assertEquals(listOf(PICKED), probe.releases)
    }

    @Test
    fun clearPathGenerationReleasesTheInFlightPick() = runBlocking {
        val gate = LocalMirrorProbeGate()
        var configured = OLD
        val id1 = gate.begin(PICKED)
        val probe = PausedProbe(PICKED, OLD, configured = { configured })
        val job = launchPausedProbe(this, gate, id1, probe, strings)
        withTimeout(5_000L) { probe.entered.await() }

        gate.begin("")
        configured = ""
        probe.resume.complete(Unit)
        val outcome = withTimeout(5_000L) { job.await() }

        assertEquals("", gate.latestRequestPath())
        assertEquals(LocalMirrorProbeOutcome.Superseded, outcome)
        assertEquals(listOf(PICKED), probe.releases)
    }

    @Test
    fun exceptionWithANewerSameUriPickKeepsTheSharedGrantAndRethrows() = runBlocking {
        supervisorScope {
            val gate = LocalMirrorProbeGate()
            val id1 = gate.begin(PICKED)
            val probe = PausedProbe(
                PICKED,
                OLD,
                configured = { OLD },
                result = { throw IOException("probe failed") }
            )
            val job = launchPausedProbe(this, gate, id1, probe, strings)
            withTimeout(5_000L) { probe.entered.await() }

            gate.begin(PICKED)
            probe.resume.complete(Unit)
            val failure = runCatching { withTimeout(5_000L) { job.await() } }.exceptionOrNull()

            assertTrue(failure is IOException)
            assertEquals("probe failed", failure?.message)
            assertTrue(probe.releases.isEmpty())
        }
    }

    @Test
    fun exceptionAfterCommitAndRefreshKeepsTheConfiguredGrant() = runBlocking {
        supervisorScope {
            val gate = LocalMirrorProbeGate()
            var configured = OLD
            val id1 = gate.begin(PICKED)
            val probe = PausedProbe(
                PICKED,
                OLD,
                configured = { configured },
                result = { throw IOException("probe failed") }
            )
            val job = launchPausedProbe(this, gate, id1, probe, strings)
            withTimeout(5_000L) { probe.entered.await() }

            configured = PICKED
            gate.begin()
            probe.resume.complete(Unit)
            val failure = runCatching { withTimeout(5_000L) { job.await() } }.exceptionOrNull()

            assertTrue(failure is IOException)
            assertEquals("probe failed", failure?.message)
            assertTrue(probe.releases.isEmpty())
        }
    }

    @Test
    fun latestExceptionReleasesItsOwnGrant() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val releases = mutableListOf<String>()
        val failure = runCatching {
            probeLocalMirrorUpdate(
                gate = gate,
                updateId = id1,
                requestedPath = PICKED,
                previousPath = OLD,
                probeStatus = { throw IOException("probe failed") },
                releaseSafGrant = { releases += it },
                isClearing = { false },
                strings = strings
            )
        }.exceptionOrNull()

        assertTrue(failure is IOException)
        assertEquals("probe failed", failure?.message)
        assertEquals(listOf(PICKED), releases)
    }

    @Test
    fun cancelledLatestProbeReleasesItsOwnGrantNonCancellably() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val releases = mutableListOf<String>()
        val releaseActive = mutableListOf<Boolean>()
        val entered = CompletableDeferred<Unit>()
        val job = async {
            probeLocalMirrorUpdate(
                gate = gate,
                updateId = id1,
                requestedPath = PICKED,
                previousPath = OLD,
                probeStatus = {
                    entered.complete(Unit)
                    awaitCancellation()
                },
                releaseSafGrant = {
                    releases += it
                    releaseActive += currentCoroutineContext().isActive
                },
                isClearing = { false },
                strings = strings,
                configuredPath = { OLD }
            )
        }
        withTimeout(5_000L) { entered.await() }

        job.cancel()
        withTimeout(5_000L) { job.join() }

        assertTrue(job.isCancelled)
        assertEquals(listOf(PICKED), releases)
        assertEquals(listOf(true), releaseActive)
    }

    @Test
    fun cancelledSupersededSameUriProbeKeepsTheSharedGrant() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val releases = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>()
        val job = async {
            probeLocalMirrorUpdate(
                gate = gate,
                updateId = id1,
                requestedPath = PICKED,
                previousPath = OLD,
                probeStatus = {
                    entered.complete(Unit)
                    awaitCancellation()
                },
                releaseSafGrant = { releases += it },
                isClearing = { false },
                strings = strings,
                configuredPath = { OLD }
            )
        }
        withTimeout(5_000L) { entered.await() }

        gate.begin(PICKED)
        job.cancel()
        withTimeout(5_000L) { job.join() }

        assertTrue(job.isCancelled)
        assertTrue(releases.isEmpty())
    }

    @Test
    fun clearingAbortReleasesTheChangedLatestPick() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val releases = mutableListOf<String>()
        val outcome = probeLocalMirrorUpdate(
            gate = gate,
            updateId = id1,
            requestedPath = PICKED,
            previousPath = OLD,
            probeStatus = { LocalMirrorStatus.SafAccessible("Zotero") },
            releaseSafGrant = { releases += it },
            isClearing = { true },
            strings = strings
        )

        assertEquals(LocalMirrorProbeOutcome.AbortedForClear, outcome)
        assertEquals(listOf(PICKED), releases)
    }

    @Test
    fun clearingAbortKeepsTheConfiguredFolderGrant() = runBlocking {
        val sameFolderReleases = mutableListOf<String>()
        val sameFolderGate = LocalMirrorProbeGate()
        val sameFolderOutcome = probeLocalMirrorUpdate(
            gate = sameFolderGate,
            updateId = sameFolderGate.begin(PICKED),
            requestedPath = PICKED,
            previousPath = PICKED,
            probeStatus = { LocalMirrorStatus.SafAccessible("Zotero") },
            releaseSafGrant = { sameFolderReleases += it },
            isClearing = { true },
            strings = strings
        )
        assertEquals(LocalMirrorProbeOutcome.AbortedForClear, sameFolderOutcome)
        assertTrue(sameFolderReleases.isEmpty())

        val liveConfiguredReleases = mutableListOf<String>()
        val liveConfiguredGate = LocalMirrorProbeGate()
        val liveConfiguredOutcome = probeLocalMirrorUpdate(
            gate = liveConfiguredGate,
            updateId = liveConfiguredGate.begin(PICKED),
            requestedPath = PICKED,
            previousPath = OLD,
            probeStatus = { LocalMirrorStatus.SafAccessible("Zotero") },
            releaseSafGrant = { liveConfiguredReleases += it },
            isClearing = { true },
            strings = strings,
            configuredPath = { PICKED }
        )
        assertEquals(LocalMirrorProbeOutcome.AbortedForClear, liveConfiguredOutcome)
        assertTrue(liveConfiguredReleases.isEmpty())
    }

    @Test
    fun staleGuardWinsOverClearingWhenANewerSameUriPickIsInFlight() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val probe = PausedProbe(PICKED, OLD, configured = { OLD }, isClearing = { true })
        val job = launchPausedProbe(this, gate, id1, probe, strings)
        withTimeout(5_000L) { probe.entered.await() }

        gate.begin(PICKED)
        probe.resume.complete(Unit)
        val outcome = withTimeout(5_000L) { job.await() }

        assertEquals(LocalMirrorProbeOutcome.Superseded, outcome)
        assertTrue(probe.releases.isEmpty())
    }

    @Test
    fun gateTracksNormalizedLatestRequestPathAndDecisionOrder() {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin("  CONTENT://picked/tree  ")
        assertEquals(PICKED, gate.latestRequestPath())
        assertNull(gate.latestRequestPathIfNewerThan(id1))

        val id2 = gate.begin("  content://other/tree  ")
        assertEquals(OTHER, gate.latestRequestPath())
        assertEquals(OTHER, gate.latestRequestPathIfNewerThan(id1))
        assertNull(gate.latestRequestPathIfNewerThan(id2))

        val id3 = gate.begin()
        assertNull(gate.latestRequestPath())
        assertNull(gate.latestRequestPathIfNewerThan(id2))

        val id4 = gate.begin("")
        assertEquals("", gate.latestRequestPath())
        assertEquals("", gate.latestRequestPathIfNewerThan(id3))

        assertEquals(LocalMirrorProbeDecision.Stale, gate.applyDecision(id4 - 1, true))
        assertEquals(
            LocalMirrorProbeDecision.Stale,
            gate.applyDecision(id4 - 1) { error("a stale generation must not read the clearing state") }
        )
        assertEquals(LocalMirrorProbeDecision.AbortAndRelease, gate.applyDecision(id4, true))
        assertEquals(LocalMirrorProbeDecision.Apply, gate.applyDecision(id4, false))
        assertEquals(LocalMirrorProbeDecision.AbortAndRelease, gate.applyDecision(id4) { true })
        assertEquals(LocalMirrorProbeDecision.Apply, gate.applyDecision(id4) { false })
    }

    @Test
    fun rejectedSafGrantToReleaseAppliesTripleProtectionAndNormalization() {
        val configured = "content://configured/tree"
        val direct = "/storage/emulated/0/Zotero"

        assertEquals(PICKED, rejectedSafGrantToRelease("  $PICKED  ", configured))
        assertEquals("CONTENT://picked/tree", rejectedSafGrantToRelease("CONTENT://picked/tree", ""))
        assertEquals(PICKED, rejectedSafGrantToRelease(PICKED, direct))
        assertNull(rejectedSafGrantToRelease(configured, "  $configured  "))
        assertNull(rejectedSafGrantToRelease(direct, configured))
        assertNull(rejectedSafGrantToRelease("   ", configured))

        assertEquals(PICKED, rejectedSafGrantToRelease("  $PICKED  ", OLD))
        assertNull(rejectedSafGrantToRelease("CONTENT://picked/tree", "", configuredPath = PICKED))
        assertNull(rejectedSafGrantToRelease(PICKED, OLD, configuredPath = PICKED))
        assertNull(rejectedSafGrantToRelease(PICKED, OLD, newerRequestPath = PICKED))
        assertNull(rejectedSafGrantToRelease(PICKED, OLD, newerRequestPath = "  $PICKED  "))
        assertEquals(PICKED, rejectedSafGrantToRelease(PICKED, OLD, newerRequestPath = OTHER))
        assertNull(rejectedSafGrantToRelease(direct, OLD, configuredPath = OTHER, newerRequestPath = OTHER))
        assertNull(rejectedSafGrantToRelease("   ", OLD, configuredPath = OTHER, newerRequestPath = OTHER))
        assertEquals(
            "CONTENT://picked/tree",
            rejectedSafGrantToRelease(
                "  CONTENT://picked/tree  ",
                OLD,
                configuredPath = OLD,
                newerRequestPath = OTHER
            )
        )
    }

    @Test
    fun normalizationHelpersOnlyLowercaseTheContentScheme() {
        assertEquals(
            "content://Picked/Tree?x=1",
            normalizeLocalMirrorPathForComparison("  CONTENT://Picked/Tree?x=1  ")
        )
        assertEquals("/Storage/Zotero", normalizeLocalMirrorPathForComparison("/Storage/Zotero  "))
        assertTrue(sameLocalMirrorPath(" CONTENT://x ", "content://x"))
        assertFalse(sameLocalMirrorPath("content://x", "content://X"))
        assertTrue(sameLocalMirrorPath("/a", "/a "))
        assertFalse(sameLocalMirrorPath("content://a", "/a"))
        assertEquals("CONTENT://picked/tree", localMirrorGrantToTake("  CONTENT://picked/tree "))
    }

    @Test
    fun connectedPlanProtectsTheSameTreeAcrossNormalization() {
        val connected = LocalMirrorUpdateOutcome.Connected("Zotero")

        val sameTree = planLocalMirrorUpdate(connected, "  $PICKED  ", previousPath = "CONTENT://picked/tree")
        assertEquals(PICKED, sameTree.persistedPath)
        assertNull(sameTree.releasePreviousPath)

        val paddedPrevious = planLocalMirrorUpdate(connected, "  $PICKED  ", previousPath = "  $OLD  ")
        assertEquals(PICKED, paddedPrevious.persistedPath)
        assertEquals(OLD, paddedPrevious.releasePreviousPath)

        val otherPrevious = planLocalMirrorUpdate(connected, "  $PICKED  ", previousPath = OTHER)
        assertEquals(OTHER, otherPrevious.releasePreviousPath)

        val directPrevious = planLocalMirrorUpdate(
            connected,
            "  $PICKED  ",
            previousPath = "/storage/emulated/0/Zotero"
        )
        assertNull(directPrevious.releasePreviousPath)
    }

    @Test
    fun rejectedLatestRequestThatIsNowConfiguredKeepsItsGrant() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val id1 = gate.begin(PICKED)
        val releases = mutableListOf<String>()
        val outcome = probeLocalMirrorUpdate(
            gate = gate,
            updateId = id1,
            requestedPath = PICKED,
            previousPath = OLD,
            probeStatus = { LocalMirrorStatus.SafUnavailable("Zotero") },
            releaseSafGrant = { releases += it },
            isClearing = { false },
            strings = strings,
            configuredPath = { PICKED }
        )

        assertTrue(outcome is LocalMirrorProbeOutcome.Decided)
        val plan = (outcome as LocalMirrorProbeOutcome.Decided).plan
        assertNull(plan.persistedPath)
        assertNull(plan.releasePreviousPath)
        assertTrue(plan.snackbar is LocalMirrorUpdateSnackbar.Rejected)
        assertTrue(releases.isEmpty())
    }
}
