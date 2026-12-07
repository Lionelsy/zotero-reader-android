package io.github.lionelsy.zoteroreader.data.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `parseLatestRelease` reads one GitHub `releases/latest` document. The document is written by
 * whoever controls the repository, so the parser takes three fields and trusts none of the rest;
 * `AppUpdateCheckerTest` shows what happens to each field afterwards.
 */
class GitHubReleaseParserTest {

    @Test
    fun readsTheThreeFieldsAndIgnoresEverythingElse() {
        val text = """
            {
              "url": "https://api.github.com/repos/octo/reader/releases/7",
              "html_url": "https://github.com/octo/reader/releases/tag/v1.0.2",
              "tag_name": "v1.0.2",
              "name": "Zotero Reader 1.0.2",
              "body": "Long notes,\nwith quotes \" and { braces }",
              "draft": false,
              "prerelease": false,
              "author": { "login": "octo" },
              "assets": [ { "name": "reader-1.0.2.apk", "size": 14000000 } ]
            }
            """.trimIndent()

        assertEquals(LatestRelease(tagName = "v1.0.2", prerelease = false, draft = false), parseLatestRelease(text))
    }

    @Test
    fun reportsAPreReleaseOrADraftAsWhatTheDocumentSays() {
        assertEquals(
            LatestRelease("v1.0.3-rc.1", prerelease = true, draft = false),
            parseLatestRelease("""{"tag_name": "v1.0.3-rc.1", "prerelease": true}""")
        )
        assertEquals(
            LatestRelease("v1.0.3", prerelease = false, draft = true),
            parseLatestRelease("""{"tag_name": "v1.0.3", "draft": true}""")
        )
    }

    @Test
    fun returnsNullWithoutARealTagName() {
        val refused = listOf(
            "",
            "   ",
            "not json",
            "<html>Sign in</html>",
            "[]",
            "null",
            "\"v1.0.2\"",
            "42",
            "{}",
            """{"name": "1.0.2", "html_url": "https://github.com/octo/reader/releases/tag/v1.0.2"}""",
            """{"tag_name": ""}""",
            """{"tag_name": "   "}""",
            """{"tag_name": 102}""",
            """{"tag_name": null}""",
            """{"tag_name": ["v1.0.2"]}""",
            """{"tag_name": {"value": "v1.0.2"}}""",
            """{"tag_name": "v1.0.2", """
        )
        refused.forEach { assertNull("should be refused: [$it]", parseLatestRelease(it)) }
    }

    @Test
    fun aMissingOrNonBooleanFlagCountsAsFalse_notAsAnError() {
        assertEquals(LatestRelease("v1.0.2", prerelease = false, draft = false), parseLatestRelease("""{"tag_name": "v1.0.2"}"""))
        assertEquals(
            LatestRelease("v1.0.2", prerelease = false, draft = false),
            parseLatestRelease("""{"tag_name": "v1.0.2", "prerelease": "no", "draft": 0}""")
        )
    }

    @Test
    fun escapesInTheTagAreDecodedOnce() {
        assertEquals("v1.0.2", parseLatestRelease("""{"tag_name": "v1.0\u002e2"}""")!!.tagName)
    }
}
