package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [LibraryQueryHelpers.buildLikePattern] on its own. The query is trimmed, stripped of NUL and cut
 * to [LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH] first; only then are `\`, `%` and `_` prefixed
 * with the escape character, so the cut can never split an escape from the character it escapes.
 * The statements that bind the pattern (each `LIKE` with `ESCAPE '\'`) run on a real engine in
 * [ItemListLikeSearchSqlTest] and [NoteSummarySearchSqlTest].
 */
class LikePatternTest {

    private val cap = LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH

    @Test
    fun surroundingWhitespaceAndNulAreRemovedBeforeTheLengthCapIsApplied() {
        assertEquals("%#世界模型%", LibraryQueryHelpers.buildLikePattern("  #世界模型  "))
        assertEquals("%abc%", LibraryQueryHelpers.buildLikePattern("a\u0000bc"))
        assertEquals("%abc%", LibraryQueryHelpers.buildLikePattern("\u0000abc\u0000"))

        // A removed NUL does not spend any of the length budget: the `%` is the cap's last character.
        assertEquals(
            "%" + "a".repeat(cap - 1) + "\\%" + "%",
            LibraryQueryHelpers.buildLikePattern("a".repeat(cap - 1) + "\u0000" + "%")
        )
    }

    @Test
    fun aBackslashAPercentSignAndAnUnderscoreAreEachEscaped() {
        assertEquals("""%a\\b\%c\_d%""", LibraryQueryHelpers.buildLikePattern("""a\b%c_d"""))
        assertEquals("""%100\%\_abc%""", LibraryQueryHelpers.buildLikePattern("100%_abc"))
        assertEquals("""%\%%""", LibraryQueryHelpers.buildLikePattern("%"))
        assertEquals("""%\_%""", LibraryQueryHelpers.buildLikePattern("_"))
        assertEquals("""%\\%""", LibraryQueryHelpers.buildLikePattern("\\"))
    }

    @Test
    fun noEscapeIsLeftDanglingAtTheLengthCap() {
        // The cut comes first: a wildcard just past the cap disappears whole, so it cannot leave
        // a lone backslash at the end of the pattern.
        assertEquals("%" + "a".repeat(cap) + "%", LibraryQueryHelpers.buildLikePattern("a".repeat(cap) + "%"))

        // A wildcard on the last kept position is escaped together with its backslash, and
        // nothing after the cap survives.
        assertEquals(
            "%" + "a".repeat(cap - 1) + "\\%" + "%",
            LibraryQueryHelpers.buildLikePattern("a".repeat(cap - 1) + "%tail")
        )
        assertEquals(
            "%" + "a".repeat(cap - 1) + "\\\\" + "%",
            LibraryQueryHelpers.buildLikePattern("a".repeat(cap - 1) + "\\tail")
        )
    }

    @Test
    fun escapingRunsAfterTheCapSoThePatternMayGrowPastIt() {
        val pattern = LibraryQueryHelpers.buildLikePattern("_".repeat(cap))

        assertEquals("%" + "\\_".repeat(cap) + "%", pattern)
        assertTrue(pattern.length > cap + 2)
    }

    @Test
    fun everyBackslashEscapesABackslashOrAWildcardAndNoWildcardIsLeftBare() {
        val queries = listOf(
            """a\b%c_d""",
            "\\" + "%_".repeat(300),
            "x".repeat(cap - 1) + "\\" + "_".repeat(50),
            "\t 100%_a\u0000bc \\ ",
            "\\",
            "%_"
        )
        for (query in queries) {
            val pattern = LibraryQueryHelpers.buildLikePattern(query)
            val body = pattern.substring(1, pattern.length - 1)

            var index = 0
            while (index < body.length) {
                if (body[index] == '\\') {
                    assertTrue("a lone backslash in \"$body\"", index + 1 < body.length)
                    assertTrue(
                        "a backslash may only escape \\ % or _: \"$body\"",
                        body[index + 1] == '\\' || body[index + 1] == '%' || body[index + 1] == '_'
                    )
                    index += 2
                } else {
                    assertFalse("a bare wildcard in \"$body\"", body[index] == '%' || body[index] == '_')
                    index += 1
                }
            }
        }
    }
}
