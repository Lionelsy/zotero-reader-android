package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Clearing-aborted picks that re-select the already configured SAF folder must keep the shared
 * read grant: the abort path applies the same ownership protection as the stale and rejected
 * paths instead of releasing the trimmed request URI unconditionally.
 */
class LocalMirrorAbortConfiguredGrantRegressionTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun clearingAbortKeepsTheGrantWhenRePickingTheConfiguredSafFolder() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val events = mutableListOf<String>()
        val outcome = probeLocalMirrorUpdate(
            gate = gate,
            updateId = gate.begin(),
            requestedPath = "content://configured/tree",
            previousPath = " content://configured/tree ",
            probeStatus = {
                events += "probe:$it"
                LocalMirrorStatus.SafAccessible("Zotero")
            },
            releaseSafGrant = { events += "release:$it" },
            isClearing = { true },
            strings = strings
        )
        assertEquals(LocalMirrorProbeOutcome.AbortedForClear, outcome)
        assertEquals(
            "a clearing-aborted re-pick of the configured folder must not release its live grant",
            listOf("probe:content://configured/tree"),
            events
        )
    }

    @Test
    fun clearingAbortKeepsTheGrantWhenTheRePickOnlyDiffersInSchemeCase() = runBlocking {
        val gate = LocalMirrorProbeGate()
        val events = mutableListOf<String>()
        val outcome = probeLocalMirrorUpdate(
            gate = gate,
            updateId = gate.begin(),
            requestedPath = "CONTENT://configured/tree",
            previousPath = "content://configured/tree",
            probeStatus = {
                events += "probe:$it"
                LocalMirrorStatus.SafAccessible("Zotero")
            },
            releaseSafGrant = { events += "release:$it" },
            isClearing = { true },
            strings = strings
        )
        assertEquals(LocalMirrorProbeOutcome.AbortedForClear, outcome)
        assertEquals(
            "a scheme-case variant of the configured folder is the same tree and keeps its grant",
            listOf("probe:CONTENT://configured/tree"),
            events
        )
    }
}
