package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the multi-word LIKE search helpers: [LibraryQueryHelpers.splitSearchTerms] and
 * [LibraryQueryHelpers.intersectByKey]. They are pure, so the JVM test covers the splitting, the
 * word cap and the "every word must match the same item/note" rule without Room.
 */
class LibrarySearchTermsTest {

    @Test
    fun splitSearchTerms_keepsChineseWordsWhole() {
        assertEquals(
            listOf("机器学习", "综述"),
            LibraryQueryHelpers.splitSearchTerms("机器学习 综述").terms
        )
    }

    @Test
    fun splitSearchTerms_splitsEnglishOnAnyWhitespaceAndDeduplicates() {
        assertEquals(
            listOf("Deep", "learning"),
            LibraryQueryHelpers.splitSearchTerms("Deep  deep\nlearning\tDEEP").terms
        )
    }

    @Test
    fun splitSearchTerms_returnsASingleWordUnchanged() {
        assertEquals(
            listOf("克劳德"),
            LibraryQueryHelpers.splitSearchTerms(" 克劳德 ").terms
        )
    }

    @Test
    fun splitSearchTerms_returnsNothingForBlankInput() {
        val blank = LibraryQueryHelpers.splitSearchTerms("")
        assertTrue(blank.terms.isEmpty())
        assertFalse(blank.exceedsLimit)
        assertTrue(LibraryQueryHelpers.splitSearchTerms(" \t\n ").terms.isEmpty())
    }

    @Test
    fun splitSearchTerms_keepsEveryWordSoTheAndIsNotWeakened() {
        val words = (1..12).map { "word$it" }
        val split = LibraryQueryHelpers.splitSearchTerms(words.joinToString(" "))

        assertEquals(words, split.terms)
        assertFalse(split.exceedsLimit)
    }

    @Test
    fun splitSearchTerms_keepsAQueryAtTheFtsTokenCap() {
        // The cap is written out rather than read from the production constant: this test pins the
        // agreed limit, so lowering the constant must fail here instead of moving the boundary.
        val words = (1..32).map { "w$it" }
        val split = LibraryQueryHelpers.splitSearchTerms(words.joinToString(" "))

        assertEquals(words, split.terms)
        assertFalse(split.exceedsLimit)
    }

    @Test
    fun splitSearchTerms_reportsAQueryPastTheFtsTokenCapWithoutTruncatingIt() {
        val words = (1..33).map { "w$it" }
        val split = LibraryQueryHelpers.splitSearchTerms(words.joinToString(" "))

        // The full list stays available so "too many" is not confused with "no words".
        assertEquals(words, split.terms)
        assertTrue(split.exceedsLimit)
    }

    @Test
    fun splitSearchTerms_countsLongWordsPastTheOldTotalLengthBound() {
        // 33 words of 20 characters are more than 200 characters together, so a total-length
        // truncation used to hide the last word and skip the cap entirely.
        val words = (1..33).map { "w${it}".padEnd(20, 'x') }
        val split = LibraryQueryHelpers.splitSearchTerms(words.joinToString(" "))

        assertEquals(words, split.terms)
        assertTrue(split.exceedsLimit)
    }

    @Test
    fun splitSearchTerms_keepsEveryWordBelowTheCapEvenWhenTheQueryIsLong() {
        val words = (1..32).map { "w${it}".padEnd(20, 'x') }
        val split = LibraryQueryHelpers.splitSearchTerms(words.joinToString(" "))

        assertEquals(words, split.terms)
        assertFalse(split.exceedsLimit)
    }

    @Test
    fun splitSearchTerms_deduplicatesBeforeCheckingTheCap() {
        val words = (1..32).map { "w$it" }
        val withRepeats = words + words.take(10) + words.last().uppercase()
        val split = LibraryQueryHelpers.splitSearchTerms(withRepeats.joinToString(" "))

        assertEquals(words, split.terms)
        assertFalse(split.exceedsLimit)
    }

    @Test
    fun intersectByKey_requiresEveryListAndKeepsTheFirstListsOrder() {
        val lists = listOf(
            listOf("A", "B", "C", "B"),
            listOf("B", "C"),
            listOf("C", "B", "D")
        )

        assertEquals(
            listOf("B", "C"),
            LibraryQueryHelpers.intersectByKey(lists) { it }
        )
    }

    @Test
    fun intersectByKey_keepsOnlyKeysPresentInEveryList() {
        // A multi-word search intersects one result list per word. A row found by only some of
        // the words must not survive: matching any one word would turn the AND into an OR.
        val lists = listOf(
            listOf("everywhere", "secondWord", "thirdWord"),
            listOf("everywhere", "secondWord"),
            listOf("everywhere", "thirdWord")
        )

        assertEquals(
            listOf("everywhere"),
            LibraryQueryHelpers.intersectByKey(lists) { it }
        )
    }

    @Test
    fun intersectByKey_handlesAnEmptyListOrASingleList() {
        assertTrue(LibraryQueryHelpers.intersectByKey(emptyList<List<String>>()) { it }.isEmpty())
        assertTrue(
            LibraryQueryHelpers.intersectByKey(
                listOf(listOf("A"), emptyList())
            ) { it }.isEmpty()
        )
        assertEquals(
            listOf("A", "B"),
            LibraryQueryHelpers.intersectByKey(listOf(listOf("A", "B", "A"))) { it }
        )
    }
}
