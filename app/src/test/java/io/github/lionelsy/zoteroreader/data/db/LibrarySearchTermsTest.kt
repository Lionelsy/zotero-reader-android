package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the multi-word LIKE search helpers: [LibraryQueryHelpers.splitSearchTerms] and
 * [LibraryQueryHelpers.intersectByKey]. They are pure, so the JVM test covers the splitting and the
 * "every word must match the same item/note" rule without Room.
 */
class LibrarySearchTermsTest {

    @Test
    fun splitSearchTerms_keepsChineseWordsWhole() {
        assertEquals(
            listOf("机器学习", "综述"),
            LibraryQueryHelpers.splitSearchTerms("机器学习 综述")
        )
    }

    @Test
    fun splitSearchTerms_splitsEnglishOnAnyWhitespaceAndDeduplicates() {
        assertEquals(
            listOf("Deep", "learning"),
            LibraryQueryHelpers.splitSearchTerms("Deep  deep\nlearning\tDEEP")
        )
    }

    @Test
    fun splitSearchTerms_returnsASingleWordUnchanged() {
        assertEquals(listOf("克劳德"), LibraryQueryHelpers.splitSearchTerms(" 克劳德 "))
    }

    @Test
    fun splitSearchTerms_returnsNothingForBlankInput() {
        assertTrue(LibraryQueryHelpers.splitSearchTerms("").isEmpty())
        assertTrue(LibraryQueryHelpers.splitSearchTerms(" \t\n ").isEmpty())
    }

    @Test
    fun splitSearchTerms_capsTheNumberOfQueries() {
        val words = (1..12).map { "word$it" }
        assertEquals(
            words.take(LibraryQueryHelpers.MAX_LIKE_TERMS),
            LibraryQueryHelpers.splitSearchTerms(words.joinToString(" "))
        )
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
