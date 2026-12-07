package io.github.lionelsy.zoteroreader.i18n

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * No hardcoded UI text in the Kotlin sources.
 *
 * Every Kotlin string literal under `app/src/main/java` that contains Chinese text must
 *  - have moved to a string resource (`app/src/main/res/values/`, mirrored in `values-en/`), or
 *  - carry a `// not-ui-text: <reason>` comment on the same line: text that never reaches the
 *    screen, a notification or the accessibility tree (a log line, a file name, a regular
 *    expression).
 * A marker explains a line only when that line has a single literal; a line with two literals must
 * be split first, otherwise the marker would hide the other one. A marker counts only when it is a
 * real comment, i.e. the `//` sits outside the string literals of that line.
 *
 * The scan sees Chinese text only. English copy goes into `values-en/` by convention: a hardcoded
 * English sentence is not caught here.
 *
 * A violation is reported as `app/src/main/java/<path>:<line>: <text>`.
 */
class HardcodedUiTextTest {

    @Test
    fun kotlinSourcesContainNoHardcodedChineseUiText() {
        val root = mainSourceDir()
        val files = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue("no Kotlin file found under ${root.path}", files.isNotEmpty())
        val violations = mutableListOf<Violation>()
        var explainedCount = 0

        for (file in files) {
            val relativePath = file.relativeTo(root).invariantSeparatorsPath
            val source = file.readText()
            val lines = source.split('\n')
            val literals = KotlinLiteralScanner().scan(source).filter { containsUiText(it.text) }
            val literalsByLine = literals.groupBy { it.line }

            for (literal in literals) {
                val lineText = lines.getOrElse(literal.line - 1) { "" }
                val explained = markerOn(lineText)
                val literalsOnLine = literalsByLine[literal.line].orEmpty().size
                fun reject(reason: String) {
                    violations += Violation(relativePath, literal.line, literal.text, reason)
                }
                when {
                    explained && literalsOnLine > 1 ->
                        reject(
                            "a // not-ui-text marker cannot explain $literalsOnLine literals on one line;" +
                                " split the line so each literal has its own marker"
                        )
                    explained -> explainedCount++
                    else ->
                        reject(
                            "hardcoded UI text; move it to app/src/main/res/values/ and values-en/," +
                                " or add `// not-ui-text: <reason>` on the same line if it never reaches the UI"
                        )
                }
            }
        }

        val problems = mutableListOf<String>()
        if (violations.isNotEmpty()) {
            problems += "Hardcoded Chinese UI text found (${violations.size});" +
                " explained=$explainedCount:"
            violations
                .sortedWith(compareBy({ it.relativePath }, { it.line }))
                .forEach {
                    problems += "app/src/main/java/${it.relativePath}:${it.line}: ${it.text.take(120)}" +
                        " — ${it.reason}"
                }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun aMarkerOnlyCountsWhenItIsARealCommentOutsideAStringLiteral() {
        assertTrue(markerOn("val pattern = Regex(\"中文\") // not-ui-text: 正则，不显示"))
        assertTrue(markerOn("val url = \"https://example.com\" // not-ui-text: URL"))
        assertFalse(markerOn("val fake = \"// not-ui-text: 字符串里的字不算\""))
        assertFalse(markerOn("val pattern = Regex(\"中文\") //"))
        assertFalse(markerOn("val pattern = Regex(\"中文\") // not-ui-text:"))
    }

    private data class Violation(
        val relativePath: String,
        val line: Int,
        val text: String,
        val reason: String
    )

    /** Chinese ideographs plus CJK punctuation and full-width forms. */
    private fun containsUiText(text: String): Boolean =
        text.any { it in '\u3400'..'\u9fff' || it in '\u3000'..'\u303f' || it in '\uff00'..'\uffef' }

    /** A real `// not-ui-text: <reason>` comment with a non-blank reason. */
    private fun markerOn(line: String): Boolean {
        val start = commentStart(line) ?: return false
        return NOT_UI_TEXT_MARKER.containsMatchIn(line.substring(start))
    }

    /**
     * Index of the first `//` that is outside a string or char literal, or null. This keeps a
     * literal such as `"// not-ui-text: not a comment"` from explaining itself.
     */
    private fun commentStart(line: String): Int? {
        var index = 0
        var inString = false
        var inChar = false
        while (index < line.length) {
            val ch = line[index]
            when {
                inString -> when {
                    ch == '\\' -> index++
                    ch == '"' -> inString = false
                }
                inChar -> when {
                    ch == '\\' -> index++
                    ch == '\'' -> inChar = false
                }
                ch == '"' -> inString = true
                ch == '\'' -> inChar = true
                ch == '/' && index + 1 < line.length && line[index + 1] == '/' -> return index
            }
            index++
        }
        return null
    }

    /** The main source directory, relative to the working directory Gradle gives a unit test. */
    private fun mainSourceDir(): File =
        sequenceOf(File("src/main/java"), File("app/src/main/java"))
            .firstOrNull { it.isDirectory }
            ?: error(
                "app/src/main/java not found from the working directory " +
                    "(${System.getProperty("user.dir")}); run the test through Gradle"
            )

    private companion object {
        /** `// not-ui-text: <reason>` with a non-blank reason. */
        val NOT_UI_TEXT_MARKER = Regex("""^//\s*not-ui-text:\s*\S""")
    }
}
