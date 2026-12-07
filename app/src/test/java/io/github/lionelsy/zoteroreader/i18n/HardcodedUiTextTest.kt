package io.github.lionelsy.zoteroreader.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

/**
 * No hardcoded UI text in the Kotlin sources.
 *
 * Every Kotlin string literal under `app/src/main/java` that contains Chinese text must
 *  - have moved to a string resource (`app/src/main/res/values/`, mirrored in `values-en/`),
 *  - carry a `// not-ui-text: <reason>` comment on the same line: text that never reaches the
 *    screen, a notification or the accessibility tree (a log line, a file name, a regular
 *    expression), or
 *  - carry a `// deferred-ui-text: <decision title> | <reason>` comment on the same line and be
 *    one of the literals listed in [DEFERRED_RESOURCE]: user-visible text that a decision
 *    registered as a level-2 heading in `docs/decisions.md` keeps in code for now.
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
        val allowlist = loadDeferredLiterals()
        val usedAllowlistEntries = mutableSetOf<DeferredLiteral>()
        val violations = mutableListOf<Violation>()
        var explainedCount = 0
        var deferredCount = 0

        for (file in files) {
            val relativePath = file.relativeTo(root).invariantSeparatorsPath
            val source = file.readText()
            val lines = source.split('\n')
            val literals = KotlinLiteralScanner().scan(source).filter { containsUiText(it.text) }
            val literalsByLine = literals.groupBy { it.line }

            for (literal in literals) {
                val lineText = lines.getOrElse(literal.line - 1) { "" }
                val explained = markerOn(lineText)
                val decision = deferredDecisionOn(lineText)
                val marker = when {
                    explained -> "// not-ui-text"
                    decision != null -> "// deferred-ui-text"
                    else -> null
                }
                val literalsOnLine = literalsByLine[literal.line].orEmpty().size
                fun reject(reason: String) {
                    violations += Violation(relativePath, literal.line, literal.text, reason)
                }
                when {
                    explained && decision != null ->
                        reject("a line cannot carry both // not-ui-text and // deferred-ui-text; keep one category")
                    marker != null && literalsOnLine > 1 ->
                        reject(
                            "a $marker marker cannot explain $literalsOnLine literals on one line;" +
                                " split the line so each literal has its own marker"
                        )
                    explained -> explainedCount++
                    decision != null -> {
                        val entry = DeferredLiteral(relativePath, decision, literal.text)
                        if (entry !in allowlist) {
                            reject(
                                "deferred-ui-text is only allowed for a literal listed in $DEFERRED_RESOURCE" +
                                    " with the same decision title; otherwise move the text to a string resource" +
                                    " (or add `// not-ui-text: <reason>` if it never reaches the UI)"
                            )
                        } else if (!usedAllowlistEntries.add(entry)) {
                            reject("this deferred literal occurs more than once; $DEFERRED_RESOURCE lists it once")
                        } else {
                            deferredCount++
                        }
                    }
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
                " explained=$explainedCount, deferred=$deferredCount:"
            violations
                .sortedWith(compareBy({ it.relativePath }, { it.line }))
                .forEach {
                    problems += "app/src/main/java/${it.relativePath}:${it.line}: ${it.text.take(120)}" +
                        " — ${it.reason}"
                }
        }
        for (entry in allowlist) {
            if (entry !in usedAllowlistEntries) {
                problems += "$DEFERRED_RESOURCE lists a literal that is no longer in the sources:" +
                    " app/src/main/java/${entry.relativePath} (${entry.decision}); remove the entry"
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
        assertEquals(
            "超大笔记的占位提示暂时留在代码里",
            deferredDecisionOn("val x = \"中文\" // deferred-ui-text: 超大笔记的占位提示暂时留在代码里 | 用户可见")
        )
        assertNull(
            deferredDecisionOn(
                "val x = \"// deferred-ui-text: 超大笔记的占位提示暂时留在代码里 | 字符串里的字不算\""
            )
        )
        assertNull(deferredDecisionOn("val x = \"中文\" // deferred-ui-text: 用户可见"))
        assertNull(deferredDecisionOn("val x = \"中文\" // deferred-ui-text: 超大笔记的占位提示暂时留在代码里"))
        assertNull(deferredDecisionOn("val x = \"中文\" // deferred-ui-text:  | 用户可见"))
    }

    @Test
    fun theDeferredAllowlistNamesRegisteredDecisionsOnly() {
        val allowlist = loadDeferredLiterals()
        assertTrue("$DEFERRED_RESOURCE is empty; delete the deferred branch if nothing is deferred", allowlist.isNotEmpty())
        assertEquals(allowlist.size, allowlist.map { it.relativePath to it.text }.toSet().size)
        val decisions = allowlist.map { it.decision }.toSet()
        decisions.forEach { decision ->
            assertTrue(
                "$decision must be a full `## $decision` level-2 heading in docs/decisions.md," +
                    " because deferred-ui-text is user-visible text kept in code",
                decisionRegistered(decision)
            )
        }
        assertFalse(
            "a decision title nobody registered must not pass",
            decisionRegistered("没有登记过的决定标题")
        )
    }

    private data class Violation(
        val relativePath: String,
        val line: Int,
        val text: String,
        val reason: String
    )

    /** One allowlist row: the literal as written in the source, and the decision title that keeps it there. */
    private data class DeferredLiteral(val relativePath: String, val decision: String, val text: String)

    /** Chinese ideographs plus CJK punctuation and full-width forms. */
    private fun containsUiText(text: String): Boolean =
        text.any { it in '\u3400'..'\u9fff' || it in '\u3000'..'\u303f' || it in '\uff00'..'\uffef' }

    /** A real `// not-ui-text: <reason>` comment with a non-blank reason. */
    private fun markerOn(line: String): Boolean {
        val start = commentStart(line) ?: return false
        return NOT_UI_TEXT_MARKER.containsMatchIn(line.substring(start))
    }

    /**
     * A real `// deferred-ui-text: <decision title> | <reason>` comment with a non-blank title and
     * reason. Returns the decision title, or null when the line carries no such comment.
     */
    private fun deferredDecisionOn(line: String): String? {
        val start = commentStart(line) ?: return null
        return DEFERRED_UI_TEXT_MARKER.find(line.substring(start))?.groupValues?.get(1)
    }

    /** A `docs/decisions.md` level-2 heading such as `## 超大笔记的占位提示暂时留在代码里` registers the decision. */
    private fun decisionRegistered(decision: String): Boolean =
        Regex("""(?m)^## ${Regex.escape(decision)}[ \t]*$""").containsMatchIn(decisionsDocText)

    private val decisionsDocText: String by lazy {
        sequenceOf(File("../docs/decisions.md"), File("docs/decisions.md"))
            .firstOrNull { it.isFile }
            ?.readText()
            ?: error(
                "docs/decisions.md not found from ${File(".").absolutePath};" +
                    " a deferred-ui-text decision title must be a level-2 heading before the test accepts it"
            )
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

    /**
     * `path<TAB>decision title<TAB>base64(text)` per line. The path is relative to `app/src/main/java/`;
     * the text is the literal exactly as written between the quotes (an escape such as `\n` stays
     * two characters), base64-encoded because it may contain newlines and tabs.
     */
    private fun loadDeferredLiterals(): Set<DeferredLiteral> {
        val stream = javaClass.getResourceAsStream(DEFERRED_RESOURCE)
            ?: error("missing test resource $DEFERRED_RESOURCE")
        val entries = mutableSetOf<DeferredLiteral>()
        stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
            lines.forEachIndexed { index, line ->
                if (line.isEmpty()) return@forEachIndexed
                val columns = line.split('\t')
                require(columns.size == 3) {
                    "malformed $DEFERRED_RESOURCE line ${index + 1}: expected path, decision title, base64(text)"
                }
                val (path, decision, encoded) = columns
                require(DECISION_TITLE.matches(decision)) {
                    "malformed $DEFERRED_RESOURCE line ${index + 1}: decision title is $decision"
                }
                val text = String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
                require(entries.add(DeferredLiteral(path, decision, text))) {
                    "$DEFERRED_RESOURCE line ${index + 1} is a duplicate"
                }
            }
        }
        return entries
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
        const val DEFERRED_RESOURCE = "/i18n/deferred_ui_text.tsv"

        /** A non-blank decision title with no leading or trailing whitespace. */
        val DECISION_TITLE = Regex("""\S(?:.*\S)?""")

        /** `// not-ui-text: <reason>` with a non-blank reason. */
        val NOT_UI_TEXT_MARKER = Regex("""^//\s*not-ui-text:\s*\S""")

        /** `// deferred-ui-text: <decision title> | <reason>` with both parts non-blank. */
        val DEFERRED_UI_TEXT_MARKER = Regex("""^//\s*deferred-ui-text:\s*(\S.*?)\s*\|\s*\S""")
    }
}
