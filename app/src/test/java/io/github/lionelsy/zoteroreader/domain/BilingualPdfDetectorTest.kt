package io.github.lionelsy.zoteroreader.domain

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared rule that tells a BabelDOC bilingual dual-column PDF apart from an ordinary one.
 *
 * Both the sync parser and the PDF reader must derive the same answer from the same filename
 * and tag inputs, so the detector is exercised directly on filenames the library actually
 * carries: browser duplicates, version suffixes and mixed-case extensions.
 */
class BilingualPdfDetectorTest {

    @Test
    fun filenameMarkerMatchesDownloadsAndVersionSuffixes() {
        assertTrue(
            BilingualPdfDetector.isBilingualDual("Paper_zh-CN_dual.pdf", emptyList())
        )
        assertTrue(
            BilingualPdfDetector.isBilingualDual("Paper_zh-CN_dual (1).pdf", emptyList())
        )
        assertTrue(
            BilingualPdfDetector.isBilingualDual("Paper_zh-CN_dual_v2.pdf", emptyList())
        )
        assertTrue(
            BilingualPdfDetector.isBilingualDual("Paper_zh-CN_dual.mono.pdf", emptyList())
        )
    }

    @Test
    fun filenameMarkerIsCaseInsensitive() {
        assertTrue(
            BilingualPdfDetector.isBilingualDual("Paper_ZH-CN_DUAL.PDF", emptyList())
        )
        assertTrue(
            BilingualPdfDetector.isBilingualDual("paper_zH-cN_DuAl (2).pdf", emptyList())
        )
    }

    @Test
    fun ordinaryOrMissingFilenameWithoutTagIsNotBilingual() {
        assertFalse(BilingualPdfDetector.isBilingualDual("Paper.pdf", emptyList()))
        assertFalse(BilingualPdfDetector.isBilingualDual("Paper_original.pdf", emptyList()))
        assertFalse(BilingualPdfDetector.isBilingualDual("", emptyList()))
        assertFalse(BilingualPdfDetector.isBilingualDual(null, emptyList()))
    }

    @Test
    fun babeldocTagMatchesCaseInsensitivelyWithoutFilenameMarker() {
        assertTrue(
            BilingualPdfDetector.isBilingualDual("Paper.pdf", listOf("BabelDOC_translated"))
        )
        assertTrue(
            BilingualPdfDetector.isBilingualDual("Paper.pdf", listOf("babeldoc_translated"))
        )
        assertTrue(
            BilingualPdfDetector.isBilingualDual(null, listOf("BabelDOC_translated"))
        )
        assertFalse(
            BilingualPdfDetector.isBilingualDual("Paper.pdf", listOf("arXiv", "To-Read"))
        )
    }
}
