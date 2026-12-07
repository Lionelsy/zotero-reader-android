package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Behaviour of [CreatorNames], the pure half of the `item_fts.creatorsText` index and of the
 * "matched hidden author" label on search results.
 */
class CreatorNamesTest {

    @Test
    fun buildFtsText_indexesBothNameOrdersOfEveryAuthor() {
        val creators = """
            [
              {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
              {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"}
            ]
        """.trimIndent()

        assertEquals(
            "Seungwoo Shin Shin, Seungwoo Minsoo Kim Kim, Minsoo",
            CreatorNames.buildFtsText(creators)
        )
    }

    @Test
    fun buildFtsText_indexesAuthorsTheSummaryCutOff() {
        val creators = """
            [
              {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
              {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"},
              {"creatorType": "author", "firstName": "Jaehoon", "lastName": "Lee"}
            ]
        """.trimIndent()

        val text = CreatorNames.buildFtsText(creators)

        // `creatorsSummary` only keeps "Shin et al."; the index must still find the others.
        assertEquals(
            "Seungwoo Shin Shin, Seungwoo Minsoo Kim Kim, Minsoo Jaehoon Lee Lee, Jaehoon",
            text
        )
    }

    @Test
    fun buildFtsText_indexesASingleFieldOrganizationName() {
        val creators = """
            [{"creatorType": "author", "name": "DeepSeek-AI"}]
        """.trimIndent()

        assertEquals("DeepSeek-AI", CreatorNames.buildFtsText(creators))
    }

    @Test
    fun buildFtsText_addsTheUnspacedChineseNameOrders() {
        val creators = """
            [{"creatorType": "author", "firstName": "伟", "lastName": "王"}]
        """.trimIndent()

        assertEquals("伟 王 王, 伟 王伟 伟王", CreatorNames.buildFtsText(creators))
        assertEquals("王伟", CreatorName(firstName = "伟", lastName = "王").displayName)
    }

    @Test
    fun buildFtsText_isEmptyWithoutUsableCreators() {
        assertEquals("", CreatorNames.buildFtsText(""))
        assertEquals("", CreatorNames.buildFtsText("   "))
        assertEquals("", CreatorNames.buildFtsText("[]"))
        assertEquals(
            "",
            CreatorNames.buildFtsText(
                """[{"creatorType": "author", "firstName": " ", "lastName": ""}]"""
            )
        )
    }

    @Test
    fun buildFtsText_ignoresMalformedJsonInsteadOfThrowing() {
        assertEquals("", CreatorNames.buildFtsText("not json"))
        assertEquals("", CreatorNames.buildFtsText("""{"firstName": "Seungwoo"}"""))
        assertEquals("", CreatorNames.buildFtsText("""[1, null, "x"]"""))
        assertEquals(
            "Minsoo Kim Kim, Minsoo",
            CreatorNames.buildFtsText(
                """[42, {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"}]"""
            )
        )
    }

    @Test
    fun matchedHiddenAuthor_isNullWhenTheSummaryAlreadyShowsTheAuthor() {
        val threeAuthors = creatorsWithThreeAuthors()
        assertNull(
            "the first author is always in creatorsSummary",
            CreatorNames.matchedHiddenAuthor(threeAuthors, "Seungwoo")
        )
        assertNull(
            "two authors are both shown by creatorsSummary",
            CreatorNames.matchedHiddenAuthor(
                """[
                    {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
                    {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"}
                ]""",
                "Minsoo"
            )
        )
    }

    @Test
    fun matchedHiddenAuthor_returnsTheAuthorBeyondTheSummary() {
        val creators = creatorsWithThreeAuthors()

        assertEquals("Minsoo Kim", CreatorNames.matchedHiddenAuthor(creators, "Minsoo"))
        assertEquals("Jaehoon Lee", CreatorNames.matchedHiddenAuthor(creators, "Jaehoon Lee"))
        // Every word has to match the same hidden author.
        assertEquals("Minsoo Kim", CreatorNames.matchedHiddenAuthor(creators, "Minsoo Kim"))
        assertNull(CreatorNames.matchedHiddenAuthor(creators, "Minsoo Jaehoon"))
    }

    @Test
    fun matchedHiddenAuthor_understandsTheChineseNameForms() {
        val creators = """
            [
              {"creatorType": "author", "firstName": "伟", "lastName": "王"},
              {"creatorType": "author", "firstName": "芳", "lastName": "李"},
              {"creatorType": "author", "firstName": "娜", "lastName": "张"}
            ]
        """.trimIndent()

        assertEquals("李芳", CreatorNames.matchedHiddenAuthor(creators, "李芳"))
        assertEquals("张娜", CreatorNames.matchedHiddenAuthor(creators, "张, 娜"))
    }

    @Test
    fun matchedHiddenAuthor_isNullWithoutAQuery() {
        val creators = creatorsWithThreeAuthors()
        assertNull(CreatorNames.matchedHiddenAuthor(creators, ""))
        assertNull(CreatorNames.matchedHiddenAuthor(creators, "   "))
    }

    private fun creatorsWithThreeAuthors(): String = """
        [
          {"creatorType": "author", "firstName": "Seungwoo", "lastName": "Shin"},
          {"creatorType": "author", "firstName": "Minsoo", "lastName": "Kim"},
          {"creatorType": "author", "firstName": "Jaehoon", "lastName": "Lee"}
        ]
    """.trimIndent()
}
