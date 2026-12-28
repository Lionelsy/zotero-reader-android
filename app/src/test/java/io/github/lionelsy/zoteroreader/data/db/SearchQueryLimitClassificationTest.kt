package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the single shared search-query classifier `LibraryQueryHelpers.classifySearchQuery`
 * and its result `SearchQueryClassification`: trim and never truncate, the 200 UTF-16 char cap,
 * the 32-word cap and the UTF-16 unit counting for astral characters.
 *
 * red-newapi: references the classifier and sealed result introduced by H3-08; the baseline has
 * neither, so this class is expected to fail compilation until the frozen API lands.
 */
class SearchQueryLimitClassificationTest {

    @Test
    fun classify_blankOrWhitespaceOnlyIsEmpty() {
        assertEquals(SearchQueryClassification.Empty, LibraryQueryHelpers.classifySearchQuery(""))
        assertEquals(
            SearchQueryClassification.Empty,
            LibraryQueryHelpers.classifySearchQuery("   \t\n")
        )
    }

    @Test
    fun classify_trimsAndAcceptsExactly200Chars() {
        val q = "a".repeat(200)
        val expected = SearchQueryClassification.Valid(tokens = listOf(q), normalizedQuery = q)
        assertEquals(expected, LibraryQueryHelpers.classifySearchQuery("  $q  "))
        assertEquals(expected, LibraryQueryHelpers.classifySearchQuery(q + "   "))
    }

    @Test
    fun classify_rejects201CharsAsOverLimitChars() {
        val q = "a".repeat(201)
        assertEquals(
            SearchQueryClassification.OverLimitChars(q),
            LibraryQueryHelpers.classifySearchQuery(" $q ")
        )
    }

    @Test
    fun classify_32ShortWordsIsValidWithAllTokens() {
        val words = (1..32).map { "w$it" }
        val raw = words.joinToString(" ")
        assertTrue(raw.length <= 200)
        assertEquals(
            SearchQueryClassification.Valid(tokens = words, normalizedQuery = raw),
            LibraryQueryHelpers.classifySearchQuery(raw)
        )
    }

    @Test
    fun classify_33ShortWordsIsOverLimitTerms() {
        val words = (1..33).map { "w$it" }
        val raw = words.joinToString(" ")
        assertTrue("the query is under the character cap, so only the word cap can reject it", raw.length <= 200)
        assertEquals(
            SearchQueryClassification.OverLimitTerms(raw),
            LibraryQueryHelpers.classifySearchQuery(raw)
        )
    }

    @Test
    fun classify_33TwentyCharWordsIsOverLimitCharsNotPartial() {
        val words = (1..33).map { "w$it".padEnd(20, 'x') }
        val raw = words.joinToString(" ")
        assertEquals(692, raw.length)
        assertEquals(
            SearchQueryClassification.OverLimitChars(raw),
            LibraryQueryHelpers.classifySearchQuery(raw)
        )
    }

    @Test
    fun classify_32TwentyCharWordsIsOverLimitCharsByTotalLength() {
        val words = (1..32).map { "w$it".padEnd(20, 'x') }
        val raw = words.joinToString(" ")
        assertEquals(671, raw.length)
        assertEquals(
            SearchQueryClassification.OverLimitChars(raw),
            LibraryQueryHelpers.classifySearchQuery(raw)
        )
    }

    @Test
    fun classify_deduplicatesAndKeepsChineseWordsLikeSplitSearchTerms() {
        val english = "Deep  deep\nlearning\tDEEP"
        val englishValid = LibraryQueryHelpers.classifySearchQuery(english) as SearchQueryClassification.Valid
        assertEquals(LibraryQueryHelpers.splitSearchTerms(english).terms, englishValid.tokens)
        assertEquals(english.trim(), englishValid.normalizedQuery)

        val chinese = "机器学习 综述"
        val chineseValid = LibraryQueryHelpers.classifySearchQuery(chinese) as SearchQueryClassification.Valid
        assertEquals(LibraryQueryHelpers.splitSearchTerms(chinese).terms, chineseValid.tokens)
        assertEquals(chinese.trim(), chineseValid.normalizedQuery)
    }

    @Test
    fun classify_singlePunctuatedWordWithinCapIsValidUntruncated() {
        val q = "a-".repeat(50)
        assertEquals(
            SearchQueryClassification.Valid(tokens = listOf(q), normalizedQuery = q),
            LibraryQueryHelpers.classifySearchQuery(q)
        )
    }

    @Test
    fun classify_countsUtf16UnitsForAstralCharacters() {
        val exactly200Units = "😀".repeat(100)
        assertEquals(
            SearchQueryClassification.Valid(tokens = listOf(exactly200Units), normalizedQuery = exactly200Units),
            LibraryQueryHelpers.classifySearchQuery(exactly200Units)
        )

        val over202Units = "😀".repeat(101)
        assertEquals(
            SearchQueryClassification.OverLimitChars(over202Units),
            LibraryQueryHelpers.classifySearchQuery(over202Units)
        )

        val over201Units = "a".repeat(199) + "😀"
        assertEquals(
            SearchQueryClassification.OverLimitChars(over201Units),
            LibraryQueryHelpers.classifySearchQuery(over201Units)
        )

        val under64Units = "😀".repeat(32)
        assertEquals(
            SearchQueryClassification.Valid(tokens = listOf(under64Units), normalizedQuery = under64Units),
            LibraryQueryHelpers.classifySearchQuery(under64Units)
        )
    }
}
