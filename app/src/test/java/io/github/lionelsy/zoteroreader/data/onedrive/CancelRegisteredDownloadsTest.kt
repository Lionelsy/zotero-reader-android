package io.github.lionelsy.zoteroreader.data.onedrive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The download registry is a `ConcurrentHashMap` that downloads remove themselves from as they
 * finish. "Clear all data" tells the running operations to stop first, which makes those
 * downloads exit and unregister, and only then reads the registry. These tests hand
 * [cancelRegisteredDownloads] the shapes that read can take.
 */
class CancelRegisteredDownloadsTest {

    /**
     * The count was taken while the last download was still registered, and by the time the
     * registry is iterated that download has finished and left. Reading `size` and then the first
     * element is what `toList()` does for a one-element collection.
     */
    private class RegistryReadWhileTheLastDownloadLeaves : Collection<ActiveDownloadHandle> {
        override val size: Int get() = 1

        override fun isEmpty(): Boolean = false

        override fun contains(element: ActiveDownloadHandle): Boolean = false

        override fun containsAll(elements: Collection<ActiveDownloadHandle>): Boolean = elements.isEmpty()

        override fun iterator(): Iterator<ActiveDownloadHandle> =
            emptyList<ActiveDownloadHandle>().iterator()
    }

    @Test
    fun theLastDownloadLeavingBetweenTheCountAndThePassIsSkippedWithoutThrowing() {
        cancelRegisteredDownloads(RegistryReadWhileTheLastDownloadLeaves())
    }

    @Test
    fun everyDownloadStillRegisteredIsToldToStop() {
        val first = ActiveDownloadHandle("CONC0001")
        val second = ActiveDownloadHandle("CONC0002")

        cancelRegisteredDownloads(listOf(first, second))

        assertTrue(first.isCancelled)
        assertTrue(second.isCancelled)
    }

    @Test
    fun anEmptyRegistryStopsNothing() {
        val elsewhere = ActiveDownloadHandle("CONC0001")

        cancelRegisteredDownloads(emptyList())

        assertFalse(elsewhere.isCancelled)
    }
}
