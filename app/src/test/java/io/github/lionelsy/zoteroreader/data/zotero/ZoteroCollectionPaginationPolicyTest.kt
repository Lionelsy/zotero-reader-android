package io.github.lionelsy.zoteroreader.data.zotero

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure policy tests for collection pagination integrity (H1-02, DESIGN-A §5.3 C1–C29).
 *
 * Every method is a red-newapi test: the frozen policy symbols do not exist at baseline 061136c,
 * so this file intentionally fails to compile there. All 29 methods are ordinary red tests (no
 * guard methods) and exercise only the new policy types with fixed assertions.
 */
class ZoteroCollectionPaginationPolicyTest {

    @Test
    fun firstFullPageWithMoreExpectedContinuesAtActualOffset() {
        val next = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 100, keys = keys100, header = 11L, total = 101),
                100
            )
        )
        assertEquals(1, next.pagesFetched)
        assertEquals(100, next.nextOffset)
        assertEquals(100, next.seenKeys.size)
        assertEquals(101, next.expectedTotal)
        assertEquals(11L, next.targetHeaderVersion)
        assertEquals(100, next.lastRawCount)
    }

    @Test
    fun shortNonEmptyPageBeforeExpectedTotalContinues() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 1, keys = listOf("C1"), total = 2),
                100
            )
        )
        assertEquals(1, s0.nextOffset)

        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 1, rawCount = 1, keys = listOf("C2"), total = 2),
                100
            )
        )
        assertEquals(CollectionPageTermination.REAL_LAST_PAGE, done.termination)
        assertTrue(done.completed)
        assertTrue(done.defects.isEmpty())
        assertEquals(setOf("C1", "C2"), done.state.seenKeys)
        assertEquals(2, done.state.nextOffset)
    }

    @Test
    fun shortNonEmptyMidwayPageWithExpectedTotalContinuesToNextOffset() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 100, keys = keys100, total = 200),
                100
            )
        )
        val s1 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 100, rawCount = 50, keys = keys50First, total = 200),
                100
            )
        )
        assertEquals(150, s1.nextOffset)
        assertEquals(2, s1.pagesFetched)
        assertEquals(150, s1.seenKeys.size)

        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s1,
                obs(offset = 150, rawCount = 50, keys = keys50Second, total = 200),
                100
            )
        )
        assertEquals(CollectionPageTermination.REAL_LAST_PAGE, done.termination)
        assertTrue(done.completed)
        assertEquals(200, done.state.seenKeys.size)
    }

    @Test
    fun emptyPageBeforeExpectedTotalIsDriftAndIncomplete() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 1, keys = listOf("C1"), total = 101),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 1, rawCount = 0, keys = emptyList(), total = 101),
                100
            )
        )
        assertEquals(CollectionPageTermination.EMPTY_PAGE_DRIFT, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.EMPTY_PAGE_DRIFT), done.defects)
        assertEquals(setOf("C1"), done.state.seenKeys)
        assertEquals(2, done.state.pagesFetched)
        assertEquals(1, done.state.nextOffset)
    }

    @Test
    fun emptyPageAtFirstOffsetWithNonZeroExpectedTotalIsDrift() {
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 0, keys = emptyList(), total = 5),
                100
            )
        )
        assertEquals(CollectionPageTermination.EMPTY_PAGE_DRIFT, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.EMPTY_PAGE_DRIFT), done.defects)
        assertTrue(done.state.seenKeys.isEmpty())
    }

    @Test
    fun emptyPageAfterFullPageWithoutExpectedTotalIsRealLastPage() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 100, keys = keys100, total = null),
                100
            )
        )
        assertNull(s0.expectedTotal)
        assertEquals(1, s0.pagesFetched)

        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 100, rawCount = 0, keys = emptyList(), total = null),
                100
            )
        )
        assertEquals(CollectionPageTermination.REAL_LAST_PAGE, done.termination)
        assertTrue(done.completed)
        assertTrue(done.defects.isEmpty())
        assertEquals(100, done.state.seenKeys.size)
    }

    @Test
    fun emptyCollectionFirstPageWithoutExpectedTotalIsRealLastPage() {
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 0, keys = emptyList(), total = null),
                100
            )
        )
        assertEquals(CollectionPageTermination.REAL_LAST_PAGE, done.termination)
        assertTrue(done.completed)
        assertTrue(done.defects.isEmpty())
        assertTrue(done.state.seenKeys.isEmpty())
        assertEquals(1, done.state.pagesFetched)
    }

    @Test
    fun emptyPageWithZeroExpectedTotalIsRealLastPage() {
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 0, keys = emptyList(), total = 0),
                100
            )
        )
        assertEquals(CollectionPageTermination.REAL_LAST_PAGE, done.termination)
        assertTrue(done.completed)
        assertTrue(done.defects.isEmpty())
        assertEquals(0, done.state.expectedTotal)
        assertTrue(done.state.seenKeys.isEmpty())
    }

    @Test
    fun missingHeaderOnLaterPageMarksHeaderDrift() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 10, keys = keys10First, header = 11L, total = 20),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 10, rawCount = 10, keys = keys10Second, header = null, total = 20),
                100
            )
        )
        assertEquals(CollectionPageTermination.HEADER_VERSION_DRIFT, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.HEADER_VERSION_DRIFT), done.defects)
        assertEquals(10, done.state.seenKeys.size)
        assertEquals(11L, done.state.targetHeaderVersion)
    }

    @Test
    fun differingHeaderOnLaterPageMarksHeaderDrift() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 10, keys = keys10First, header = 11L, total = 20),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 10, rawCount = 10, keys = keys10Second, header = 12L, total = 20),
                100
            )
        )
        assertEquals(CollectionPageTermination.HEADER_VERSION_DRIFT, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.HEADER_VERSION_DRIFT), done.defects)
        assertEquals(10, done.state.seenKeys.size)
    }

    @Test
    fun lowerTotalResultsOnLaterPageMarksDrift() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 10, keys = keys10First, header = 11L, total = 20),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 10, rawCount = 9, keys = keys9Second, header = 11L, total = 19),
                100
            )
        )
        assertEquals(CollectionPageTermination.TOTAL_RESULTS_DRIFT, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.TOTAL_RESULTS_DRIFT), done.defects)
        assertEquals(20, done.state.expectedTotal)
        assertEquals(10, done.state.seenKeys.size)
    }

    @Test
    fun higherTotalResultsOnLaterPageMarksDrift() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 10, keys = keys10First, header = 11L, total = 20),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 10, rawCount = 10, keys = keys10Second, header = 11L, total = 21),
                100
            )
        )
        assertEquals(CollectionPageTermination.TOTAL_RESULTS_DRIFT, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.TOTAL_RESULTS_DRIFT), done.defects)
        assertEquals(10, done.state.seenKeys.size)
    }

    @Test
    fun negativeTotalResultsOnFirstPageMarksDrift() {
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 1, keys = listOf("C1"), header = 11L, total = -1),
                100
            )
        )
        assertEquals(CollectionPageTermination.TOTAL_RESULTS_DRIFT, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.TOTAL_RESULTS_DRIFT), done.defects)
        assertNull(done.state.expectedTotal)
        assertTrue(done.state.seenKeys.isEmpty())
    }

    @Test
    fun duplicateKeyWithinPageMarksDrift() {
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 2, keys = listOf("C1", "C1"), total = 2),
                100
            )
        )
        assertEquals(CollectionPageTermination.DUPLICATE_KEYS, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.DUPLICATE_KEYS), done.defects)
        assertTrue(done.state.seenKeys.isEmpty())
    }

    @Test
    fun duplicateKeyAcrossPagesMarksDrift() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 1, keys = listOf("C1"), total = 2),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 1, rawCount = 1, keys = listOf("C1"), total = 2),
                100
            )
        )
        assertEquals(CollectionPageTermination.DUPLICATE_KEYS, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.DUPLICATE_KEYS), done.defects)
        assertEquals(setOf("C1"), done.state.seenKeys)
    }

    @Test
    fun blankKeyAndDroppedRecordMarkDecodeLossBeforeTotalBoundary() {
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 2, keys = listOf("C1", ""), total = 2),
                100
            )
        )
        assertEquals(CollectionPageTermination.DECODE_LOSS, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.DECODE_LOSS), done.defects)
        assertTrue(done.state.seenKeys.isEmpty())
    }

    @Test
    fun pageRawCountAbovePageLimitMarksPageSizeExceeded() {
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 101, keys = keys101, total = 101),
                100
            )
        )
        assertEquals(CollectionPageTermination.PAGE_SIZE_EXCEEDED, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.PAGE_SIZE_EXCEEDED), done.defects)
        assertTrue(done.state.seenKeys.isEmpty())
    }

    @Test
    fun reachingExpectedTotalWithExactDistinctKeysCompletes() {
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 2, keys = listOf("C1", "C2"), total = 2),
                100
            )
        )
        assertEquals(CollectionPageTermination.REAL_LAST_PAGE, done.termination)
        assertTrue(done.completed)
        assertTrue(done.defects.isEmpty())
        assertEquals(setOf("C1", "C2"), done.state.seenKeys)
        assertEquals(2, done.state.nextOffset)
    }

    @Test
    fun moreUniqueKeysThanExpectedTotalMarksTotalResultsDrift() {
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 2, keys = listOf("C1", "C2"), total = 1),
                100
            )
        )
        assertEquals(CollectionPageTermination.TOTAL_RESULTS_DRIFT, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.TOTAL_RESULTS_DRIFT), done.defects)
        assertEquals(2, done.state.seenKeys.size)
    }

    @Test
    fun pageCapTruncatedWhenMorePagesNeeded() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(2),
                obs(offset = 0, rawCount = 10, keys = keys10First, total = 25),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 10, rawCount = 10, keys = keys10Second, total = 25),
                100
            )
        )
        assertEquals(CollectionPageTermination.PAGE_CAP_TRUNCATED, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.PAGE_CAP_TRUNCATED), done.defects)
        assertEquals(2, done.state.pagesFetched)
        assertEquals(20, done.state.seenKeys.size)
    }

    @Test
    fun pageCapAllowsCompletionOnCapPage() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(2),
                obs(offset = 0, rawCount = 10, keys = keys10First, total = 20),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 10, rawCount = 10, keys = keys10Second, total = 20),
                100
            )
        )
        assertEquals(CollectionPageTermination.REAL_LAST_PAGE, done.termination)
        assertTrue(done.completed)
        assertTrue(done.defects.isEmpty())
        assertEquals(2, done.state.pagesFetched)
        assertEquals(20, done.state.seenKeys.size)
    }

    @Test
    fun firstPageNotModifiedCompletesWithHeaderVersionAndNullWithoutHeader() {
        val withHeader = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(
                    offset = 0,
                    rawCount = 0,
                    keys = emptyList(),
                    header = 33L,
                    total = null,
                    notModified = true
                ),
                100
            )
        )
        assertEquals(CollectionPageTermination.NOT_MODIFIED_FIRST_PAGE, withHeader.termination)
        assertTrue(withHeader.completed)
        assertTrue(withHeader.defects.isEmpty())
        assertEquals(1, withHeader.state.pagesFetched)
        assertEquals(33L, withHeader.state.targetHeaderVersion)
        assertTrue(withHeader.state.seenKeys.isEmpty())

        val withoutHeader = finished(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(
                    offset = 0,
                    rawCount = 0,
                    keys = emptyList(),
                    header = null,
                    total = null,
                    notModified = true
                ),
                100
            )
        )
        assertEquals(CollectionPageTermination.NOT_MODIFIED_FIRST_PAGE, withoutHeader.termination)
        assertTrue(withoutHeader.completed)
        assertTrue(withoutHeader.defects.isEmpty())
        assertEquals(1, withoutHeader.state.pagesFetched)
        assertNull(withoutHeader.state.targetHeaderVersion)
        assertTrue(withoutHeader.state.seenKeys.isEmpty())
    }

    @Test
    fun laterPageNotModifiedIsIncompleteDefect() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 10, keys = keys10First, header = 11L, total = 20),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(
                    offset = 10,
                    rawCount = 0,
                    keys = emptyList(),
                    header = 11L,
                    total = 20,
                    notModified = true
                ),
                100
            )
        )
        assertEquals(CollectionPageTermination.LATER_PAGE_NOT_MODIFIED, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.LATER_PAGE_NOT_MODIFIED), done.defects)
        assertEquals(2, done.state.pagesFetched)
        assertEquals(10, done.state.seenKeys.size)
        assertEquals(11L, done.state.targetHeaderVersion)
    }

    @Test
    fun initialRejectsNonPositivePageCap() {
        assertThrows(IllegalArgumentException::class.java) {
            ZoteroCollectionPaginationPolicy.initial(0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZoteroCollectionPaginationPolicy.initial(-1)
        }
    }

    @Test
    fun headerAndTotalDriftReportHeaderFirstAndBothDefects() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 10, keys = keys10First, header = 11L, total = 20),
                100
            )
        )
        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 10, rawCount = 10, keys = keys10Second, header = 12L, total = 21),
                100
            )
        )
        assertEquals(CollectionPageTermination.HEADER_VERSION_DRIFT, done.termination)
        assertEquals(CollectionPageTermination.HEADER_VERSION_DRIFT, done.defects.first())
        assertFalse(done.completed)
        assertEquals(
            setOf(
                CollectionPageTermination.HEADER_VERSION_DRIFT,
                CollectionPageTermination.TOTAL_RESULTS_DRIFT
            ),
            done.defects
        )
        assertEquals(10, done.state.seenKeys.size)
    }

    @Test
    fun headerlessFirstPageLearnsTargetFromLaterHeader() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 10, keys = keys10First, header = null, total = 20),
                100
            )
        )
        assertNull(s0.targetHeaderVersion)
        assertEquals(20, s0.expectedTotal)

        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 10, rawCount = 10, keys = keys10Second, header = 11L, total = 20),
                100
            )
        )
        assertEquals(CollectionPageTermination.REAL_LAST_PAGE, done.termination)
        assertTrue(done.completed)
        assertTrue(done.defects.isEmpty())
        assertEquals(11L, done.state.targetHeaderVersion)
        assertEquals(20, done.state.seenKeys.size)
        assertEquals(2, done.state.pagesFetched)
        assertEquals(20, done.state.nextOffset)
        assertEquals(20, done.state.expectedTotal)
    }

    @Test
    fun headerlessFirstPageThenDivergentLaterHeaderDrifts() {
        val s0 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                ZoteroCollectionPaginationPolicy.initial(10),
                obs(offset = 0, rawCount = 10, keys = keys10First, header = null, total = 30),
                100
            )
        )
        val s1 = continued(
            ZoteroCollectionPaginationPolicy.observe(
                s0,
                obs(offset = 10, rawCount = 10, keys = keys10Second, header = 11L, total = 30),
                100
            )
        )
        assertEquals(11L, s1.targetHeaderVersion)
        assertEquals(20, s1.seenKeys.size)

        val done = finished(
            ZoteroCollectionPaginationPolicy.observe(
                s1,
                obs(offset = 20, rawCount = 10, keys = keys10Third, header = 12L, total = 30),
                100
            )
        )
        assertEquals(CollectionPageTermination.HEADER_VERSION_DRIFT, done.termination)
        assertFalse(done.completed)
        assertEquals(setOf(CollectionPageTermination.HEADER_VERSION_DRIFT), done.defects)
        assertEquals(11L, done.state.targetHeaderVersion)
        assertEquals(20, done.state.seenKeys.size)
        assertEquals(3, done.state.pagesFetched)
    }

    @Test
    fun seenKeysAccumulatorIsAttemptLocalAndNotSharedBetweenStates() {
        val s1 = ZoteroCollectionPaginationPolicy.initial(10)
        val s2 = ZoteroCollectionPaginationPolicy.initial(10)
        assertTrue(s1.seenKeys !== s2.seenKeys)
        assertTrue(s1.seenKeys.isEmpty())
        assertTrue(s2.seenKeys.isEmpty())

        val page = obs(rawCount = 1, keys = listOf("C1"), total = 2)
        val r1 = continued(ZoteroCollectionPaginationPolicy.observe(s1, page, 100))
        val r2 = continued(ZoteroCollectionPaginationPolicy.observe(s2, page, 100))
        assertEquals(setOf("C1"), r1.seenKeys)
        assertEquals(setOf("C1"), r2.seenKeys)
        assertTrue(r1.seenKeys !== r2.seenKeys)
        assertTrue(r1.seenKeys !== s2.seenKeys)
        assertTrue(r2.seenKeys !== s1.seenKeys)
        assertTrue(s1.seenKeys !== s2.seenKeys)
    }

    @Test
    fun diagnosticLabelsAreFixedAsciiForEveryTermination() {
        val terminations = CollectionPageTermination.values()
        assertEquals(10, terminations.size)
        val labels = terminations.map { it.diagnosticLabel() }
        assertEquals(labels.size, labels.toSet().size)
        val expectedLabels = setOf(
            "REAL_LAST_PAGE",
            "NOT_MODIFIED_FIRST_PAGE",
            "EMPTY_PAGE_DRIFT",
            "PAGE_CAP_TRUNCATED",
            "DECODE_LOSS",
            "DUPLICATE_KEYS",
            "HEADER_VERSION_DRIFT",
            "TOTAL_RESULTS_DRIFT",
            "LATER_PAGE_NOT_MODIFIED",
            "PAGE_SIZE_EXCEEDED"
        )
        assertEquals(expectedLabels, labels.toSet())
        for (termination in terminations) {
            val label = termination.diagnosticLabel()
            assertEquals(termination.name, label)
            assertTrue("label must be fixed ASCII: $label", Regex("[A-Z_]+").matches(label))
        }
    }
}

private fun obs(
    offset: Int = 0,
    rawCount: Int,
    keys: List<String> = List(rawCount) { "C${offset + it}" },
    header: Long? = 11L,
    total: Int? = null,
    notModified: Boolean = false
) = CollectionPageObservation(offset, rawCount, keys, header, total, notModified)

private fun continued(step: CollectionPaginationStep): CollectionAttemptState {
    assertTrue("expected Continue, got $step", step is CollectionPaginationStep.Continue)
    return (step as CollectionPaginationStep.Continue).state
}

private fun finished(step: CollectionPaginationStep): CollectionPaginationStep.Finished {
    assertTrue("expected Finished, got $step", step is CollectionPaginationStep.Finished)
    return step as CollectionPaginationStep.Finished
}

private fun keysForPage(offset: Int, count: Int): List<String> = List(count) { "C${offset + it}" }
private val keys100 = keysForPage(0, 100)
private val keys50First = keysForPage(100, 50)
private val keys50Second = keysForPage(150, 50)
private val keys10First = keysForPage(0, 10)
private val keys10Second = keysForPage(10, 10)
private val keys10Third = keysForPage(20, 10)
private val keys9Second = keysForPage(10, 9)
private val keys101 = keysForPage(0, 101)
