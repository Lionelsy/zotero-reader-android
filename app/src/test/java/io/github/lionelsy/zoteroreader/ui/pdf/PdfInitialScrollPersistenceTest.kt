package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the placeholder-page write guard: before a renderer's initial landing scroll
 * settles, `currentPageIndex` is still page 0 of an unpositioned layout. Persisting it or
 * transferring it across a pair switch would overwrite the saved reading position with 0.
 *
 * Production drives these pure Kotlin seams from `PdfViewerScreen`; these tests use plain
 * objects as renderer tokens because the real renderer is an Android dependency.
 */
class PdfInitialScrollPersistenceTest {

    @Test
    fun leavingBeforeTheInitialScrollSettlesDoesNotPersistThePlaceholderPage() {
        val renderer = Any()
        assertFalse(
            "a renderer whose initial scroll has not settled must not persist progress",
            shouldPersistPdfProgress(
                pageCount = 42,
                activeRenderer = renderer,
                settledRenderer = null
            )
        )

        val flushed = mutableListOf<Pair<Int, Int>>()
        flushLivePdfPage(
            pageCount = 42,
            currentPageIndex = 0,
            activeRenderer = renderer,
            settledRenderer = null,
            onPageChanged = { page, total -> flushed += page to total }
        )
        assertTrue(
            "leaving before the initial scroll settles must not write the placeholder page",
            flushed.isEmpty()
        )
    }

    @Test
    fun aNewRendererWaitsForItsOwnInitialScroll() {
        val oldRenderer = Any()
        val newRenderer = Any()

        assertFalse(
            "a new renderer must wait even when an earlier renderer had settled",
            shouldPersistPdfProgress(
                pageCount = 10,
                activeRenderer = newRenderer,
                settledRenderer = oldRenderer
            )
        )
        assertFalse(
            "no active renderer has no landed page to persist",
            shouldPersistPdfProgress(
                pageCount = 10,
                activeRenderer = null,
                settledRenderer = oldRenderer
            )
        )

        val flushed = mutableListOf<Pair<Int, Int>>()
        flushLivePdfPage(
            pageCount = 10,
            currentPageIndex = 0,
            activeRenderer = newRenderer,
            settledRenderer = oldRenderer,
            onPageChanged = { page, total -> flushed += page to total }
        )
        flushLivePdfPage(
            pageCount = 10,
            currentPageIndex = 0,
            activeRenderer = null,
            settledRenderer = oldRenderer,
            onPageChanged = { page, total -> flushed += page to total }
        )
        assertTrue(
            "a new or missing renderer must not flush progress before its own initial scroll",
            flushed.isEmpty()
        )
    }

    @Test
    fun aPairSwitchBeforeTheInitialScrollDoesNotTransferPlaceholderPage() {
        val renderer = Any()
        val switchPage = resolvePdfViewerSwitchPage(
            isProvenPair = true,
            sourcePageIndex = 0,
            sourceTotalPages = 42,
            activeRenderer = renderer,
            settledRenderer = null,
            targetSavedPage = 12
        )

        assertFalse(
            "a source that has not settled its initial scroll has no reading position to transfer",
            switchPage.transfersPage
        )
        assertEquals(
            "the target must open at its own saved page instead of the placeholder page 0",
            12,
            switchPage.targetPageIndex
        )
    }

    @Test
    fun settledRendererPersistsTheLandedPageIncludingTheCover() {
        val renderer = Any()
        assertTrue(
            "a settled renderer may persist its progress",
            shouldPersistPdfProgress(
                pageCount = 42,
                activeRenderer = renderer,
                settledRenderer = renderer
            )
        )

        val flushed = mutableListOf<Pair<Int, Int>>()
        flushLivePdfPage(
            pageCount = 42,
            currentPageIndex = 41,
            activeRenderer = renderer,
            settledRenderer = renderer,
            onPageChanged = { page, total -> flushed += page to total }
        )
        assertEquals(listOf(41 to 42), flushed)

        flushed.clear()
        flushLivePdfPage(
            pageCount = 42,
            currentPageIndex = 0,
            activeRenderer = renderer,
            settledRenderer = renderer,
            onPageChanged = { page, total -> flushed += page to total }
        )
        assertEquals(
            "landing on the cover after the initial scroll settles is still a real page",
            listOf(0 to 42),
            flushed
        )

        flushed.clear()
        assertFalse(
            "a renderer with no pages has nothing to persist",
            shouldPersistPdfProgress(
                pageCount = 0,
                activeRenderer = renderer,
                settledRenderer = renderer
            )
        )
        flushLivePdfPage(
            pageCount = 0,
            currentPageIndex = 0,
            activeRenderer = renderer,
            settledRenderer = renderer,
            onPageChanged = { page, total -> flushed += page to total }
        )
        assertTrue("a renderer with no pages has nothing to flush", flushed.isEmpty())
    }

    @Test
    fun settledSourceStillTransfersPageAndUnpairedTargetOpensItsOwnSavedPage() {
        val renderer = Any()
        val paired = resolvePdfViewerSwitchPage(
            isProvenPair = true,
            sourcePageIndex = 7,
            sourceTotalPages = 42,
            activeRenderer = renderer,
            settledRenderer = renderer,
            targetSavedPage = 12
        )
        assertTrue("a settled source keeps the relative-progress transfer", paired.transfersPage)
        assertEquals("a settled source still transfers its current page", 7, paired.targetPageIndex)

        val unpaired = resolvePdfViewerSwitchPage(
            isProvenPair = false,
            sourcePageIndex = 7,
            sourceTotalPages = 42,
            activeRenderer = renderer,
            settledRenderer = renderer,
            targetSavedPage = 12
        )
        assertFalse("an unpaired target never inherits the source page", unpaired.transfersPage)
        assertEquals(
            "an unpaired target opens at its own saved page",
            12,
            unpaired.targetPageIndex
        )
    }
}
