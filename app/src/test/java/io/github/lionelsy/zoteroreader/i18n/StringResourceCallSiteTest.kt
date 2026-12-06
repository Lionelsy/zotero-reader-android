package io.github.lionelsy.zoteroreader.i18n

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every call site that reads a string resource matches what the resource contains, in both
 * languages. The copy moved into resources mechanically, and most Composables are never run by a
 * JVM test, so nothing else would notice these mistakes before a user does:
 *
 *  - `stringResource(R.string.x)`, `strings[R.string.x]` or `getString(R.string.x)` on a resource
 *    that carries a placeholder: the user sees a raw `%1$s`;
 *  - arguments passed to a resource that has no placeholder, or fewer than `%3$s` needs: a value
 *    is silently dropped;
 *  - `format(R.string.x)` with no argument at all.
 *
 * A call whose resource id is not a literal (`stringResource(labelRes)`) is not followed here; the
 * ids stored in a `…Res` field are covered by the second test.
 */
class StringResourceCallSiteTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun everyCallSiteMatchesItsResourcesPlaceholders() {
        val root = mainSourceDir()
        val files = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue("no Kotlin file found under ${root.path}", files.isNotEmpty())
        val problems = mutableListOf<String>()
        var checked = 0

        files.forEach { file ->
            val relativePath = file.relativeTo(root).invariantSeparatorsPath
            val code = maskLiteralsAndComments(file.readText())
            resourceCalls(code).forEach { call ->
                val id = resourceId(call.args.firstOrNull()) ?: return@forEach
                val where = "$relativePath:${call.line} ${call.text}(${id.debugName})"
                val forms = formsOf(id, where, problems) ?: return@forEach
                checked++
                val valueArguments = if (call.access == Access.PLURAL) call.args.drop(2) else call.args.drop(1)
                val hasSpread = valueArguments.any { it.startsWith("*") }

                forms.forEach { (language, text) ->
                    val needed = highestPlaceholderIndex(text)
                    val bareFormat = call.access == Access.FORMAT_WITHOUT_ARGUMENT
                    when {
                        call.access == Access.READ && text.contains('%') ->
                            problems += "$where reads a resource with a percent sign in $language" +
                                " (\"${preview(text)}\"): fetch it with format(), or drop the placeholder"
                        call.access.passesValues && needed == 0 && !bareFormat && language == CHINESE ->
                            // Parity guarantees both languages carry the same placeholders.
                            problems += "$where passes arguments to a resource without a placeholder" +
                                " (\"${preview(text)}\"): read it with get()/stringResource(id) instead"
                        call.access.passesValues && needed > 0 && valueArguments.isEmpty() ->
                            problems += "$where formats a resource with placeholders but passes no argument"
                        call.access.passesValues && !hasSpread && valueArguments.size < needed ->
                            problems += "$where passes ${valueArguments.size} argument(s), but the" +
                                " $language text needs %${needed}\$s (\"${preview(text)}\")"
                    }
                }
            }
        }

        assertTrue("no resource call site with a literal id was found", checked > 0)
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    /** Settings keeps a few ids in `…Res` fields and shows them with a plain `stringResource(id)`. */
    @Test
    fun aResourceIdStoredInAFieldIsShownWithoutArguments() {
        val root = mainSourceDir()
        val pattern = Regex("""(\w+Res)\s*=\s*R\.string\.([A-Za-z0-9_]+)""")
        val problems = mutableListOf<String>()
        var checked = 0
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                val source = file.readText()
                pattern.findAll(source).forEach { match ->
                    val name = match.groupValues[2]
                    val where = "${file.relativeTo(root).invariantSeparatorsPath} ${match.value}"
                    val forms = formsOf(ResourceId(STRING, name), where, problems) ?: return@forEach
                    checked++
                    forms.forEach { (language, text) ->
                        if (text.contains('%')) {
                            problems += "$where is shown without arguments, but the $language text" +
                                " has a percent sign (\"${preview(text)}\")"
                        }
                    }
                }
            }
        assertTrue("no `…Res = R.string.…` assignment was found", checked > 0)
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun theMaskKeepsCodeInsideStringTemplatesAndBlanksEverythingElse() {
        val source =
            "val a = \"x \${stringResource(R.string.inside, 1)} y\" // stringResource(R.string.comment)\n" +
                "/* stringResource(R.string.block) */ val b = strings[R.string.outside]\n" +
                "val c = '\"' val d = \"\"\"stringResource(R.string.raw)\"\"\"\n" +
                "val e = deps.strings.format(R.string.last)\n"
        val masked = maskLiteralsAndComments(source)
        assertEquals(source.length, masked.length)
        val calls = resourceCalls(masked)
        assertEquals(listOf(Access.FORMAT, Access.READ, Access.FORMAT_WITHOUT_ARGUMENT), calls.map { it.access })
        assertEquals(listOf("R.string.inside", "1"), calls[0].args)
        assertEquals(1, calls[0].line)
        assertEquals(listOf("R.string.outside"), calls[1].args)
        assertEquals(2, calls[1].line)
        assertEquals(listOf("R.string.last"), calls[2].args)
    }

    @Test
    fun argumentsAreSplitAtTopLevelCommasOnly() {
        assertEquals(listOf("R.string.a"), splitArguments("R.string.a"))
        assertEquals(listOf("R.string.a", "x + 1"), splitArguments("R.string.a, x + 1"))
        assertEquals(
            listOf("R.plurals.a", "count", "list.size", "f(1, 2)"),
            splitArguments("R.plurals.a, count, list.size, f(1, 2)")
        )
        assertEquals(
            listOf("R.string.a", "if (x) { 1 } else { 2 }"),
            splitArguments("R.string.a, if (x) { 1 } else { 2 }")
        )
    }

    private enum class Access(val passesValues: Boolean) {
        /** The text is shown as it is: no argument is substituted. */
        READ(false),

        /** `format(id, …)` or `stringResource(id, …)`: arguments fill the placeholders. */
        FORMAT(true),

        /** `plural(id, count, …)`: `count` selects the form, the rest fill the placeholders. */
        PLURAL(true),

        /** `format(id)` with nothing to substitute: only a lone `%%` text makes sense. */
        FORMAT_WITHOUT_ARGUMENT(false)
    }

    private data class Call(
        val access: Access,
        /** What was called, as written: `stringResource`, `strings[…]`, `format`, … */
        val text: String,
        val args: List<String>,
        val line: Int
    )

    private data class ResourceId(val type: String, val name: String) {
        val debugName: String get() = "R.$type.$name"
    }

    /** The Chinese and English forms of [id], or null (after recording the problem) when it exists nowhere. */
    private fun formsOf(id: ResourceId, where: String, problems: MutableList<String>): List<Pair<String, String>>? {
        if (id.type == STRING) {
            val zh = chinese.stringByName()[id.name]
            val en = english.stringByName()[id.name]
            if (zh == null && en == null) {
                problems += "$where names ${id.debugName}, which is defined nowhere; rebuild so R is regenerated"
                return null
            }
            return listOfNotNull(zh?.let { CHINESE to it }, en?.let { ENGLISH to it })
        }
        val zh = chinese.pluralForms(id.name)
        val en = english.pluralText(id.name)
        if (zh.isEmpty() && en.isEmpty()) {
            problems += "$where names ${id.debugName}, which is defined nowhere; rebuild so R is regenerated"
            return null
        }
        return zh.map { (quantity, text) -> "$CHINESE ($quantity)" to text } +
            en.map { (quantity, text) -> "$ENGLISH ($quantity)" to text }
    }

    private fun resourceId(argument: String?): ResourceId? {
        val match = RESOURCE_ID.matchEntire(argument?.replace(" ", "").orEmpty()) ?: return null
        return ResourceId(match.groupValues[1], match.groupValues[2])
    }

    /** `%N$s` (and the legacy `%N$d`) with the highest N in [text]; 0 when there is none. */
    private fun highestPlaceholderIndex(text: String): Int =
        PLACEHOLDER_INDEX.findAll(text).maxOfOrNull { it.groupValues[1].toInt() } ?: 0

    private fun preview(text: String): String = text.take(60)

    /**
     * The source with every string literal, character literal and comment replaced by spaces. The
     * length and the line numbers stay the same, and code inside a `${ … }` template stays code, so
     * a call can be located by plain text search.
     */
    internal fun maskLiteralsAndComments(source: String): String {
        val out = source.toCharArray()
        var index = 0
        // One entry per open block of code or string. A negative value means "inside a string
        // literal"; a non-negative one is the brace depth of the template expression to close.
        val scopes = ArrayDeque<Int>()
        scopes.addLast(0)

        fun blank(from: Int, to: Int) {
            for (i in from until minOf(to, out.size)) {
                if (out[i] != '\n') out[i] = ' '
            }
        }

        while (index < source.length) {
            val ch = source[index]
            if (scopes.last() < 0) {
                // Inside a normal string literal.
                when {
                    ch == '\\' -> {
                        blank(index, index + 2)
                        index += 2
                    }
                    ch == '"' -> {
                        out[index] = ' '
                        index++
                        scopes.removeLast()
                    }
                    ch == '$' && index + 1 < source.length && source[index + 1] == '{' -> {
                        blank(index, index + 2)
                        index += 2
                        scopes.addLast(0)
                    }
                    else -> {
                        if (ch != '\n') out[index] = ' '
                        index++
                    }
                }
                continue
            }
            when {
                source.startsWith("\"\"\"", index) -> {
                    val end = source.indexOf("\"\"\"", index + 3)
                    val stop = if (end < 0) source.length else end + 3
                    blank(index, stop)
                    index = stop
                }
                ch == '"' -> {
                    out[index] = ' '
                    index++
                    scopes.addLast(-1)
                }
                ch == '\'' -> {
                    // A character literal: 'a', '\n', '\u0041', '\''; an apostrophe is never code.
                    val escaped = index + 1 < source.length && source[index + 1] == '\\'
                    val close = if (escaped) source.indexOf('\'', index + 3) else index + 2
                    val stop = if (close < 0) index + 1 else close + 1
                    blank(index, stop)
                    index = stop
                }
                source.startsWith("//", index) -> {
                    val end = source.indexOf('\n', index)
                    val stop = if (end < 0) source.length else end
                    blank(index, stop)
                    index = stop
                }
                source.startsWith("/*", index) -> {
                    var depth = 1
                    var cursor = index + 2
                    while (cursor < source.length && depth > 0) {
                        when {
                            source.startsWith("/*", cursor) -> { depth++; cursor += 2 }
                            source.startsWith("*/", cursor) -> { depth--; cursor += 2 }
                            else -> cursor++
                        }
                    }
                    blank(index, cursor)
                    index = cursor
                }
                ch == '{' && scopes.size > 1 -> {
                    scopes.addLast(scopes.removeLast() + 1)
                    index++
                }
                ch == '}' && scopes.size > 1 -> {
                    val depth = scopes.removeLast()
                    if (depth == 0) {
                        // The template expression ends: the scope below is the string literal again.
                        out[index] = ' '
                    } else {
                        scopes.addLast(depth - 1)
                    }
                    index++
                }
                else -> index++
            }
        }
        return String(out)
    }

    /** Every read of a resource in masked [code]: `stringResource(…)`, `pluralStringResource(…)`, `strings[…]`, `….strings.get/format/plural(…)` and `resources.getString(…)`. */
    private fun resourceCalls(code: String): List<Call> {
        val calls = mutableListOf<Call>()
        IDENTIFIER.findAll(code).forEach { match ->
            val name = match.value
            val before = code.substring(0, match.range.first).trimEnd()
            val throughStrings = STRINGS_RECEIVER.containsMatchIn(before)
            val line = code.substring(0, match.range.first).count { it == '\n' } + 1
            val open = code.indexOfFirstNonSpace(match.range.last + 1) ?: return@forEach

            if (name == "stringResource" || name == "pluralStringResource" ||
                (throughStrings && (name == "get" || name == "format" || name == "plural")) ||
                (name == "getString" && before.endsWith("resources."))
            ) {
                if (code[open] != '(') return@forEach
                val close = matchingBracket(code, open, ')') ?: return@forEach
                val args = splitArguments(code.substring(open + 1, close))
                val access = when {
                    name == "pluralStringResource" || name == "plural" -> Access.PLURAL
                    name == "get" || name == "getString" -> if (args.size == 1) Access.READ else Access.FORMAT
                    name == "format" && args.size == 1 -> Access.FORMAT_WITHOUT_ARGUMENT
                    args.size == 1 -> Access.READ
                    else -> Access.FORMAT
                }
                calls += Call(access, name, args, line)
            } else if (STRINGS_HOLDER.matches(name) && code[open] == '[') {
                val close = matchingBracket(code, open, ']') ?: return@forEach
                calls += Call(Access.READ, "$name[…]", splitArguments(code.substring(open + 1, close)), line)
            }
        }
        return calls
    }

    private fun String.indexOfFirstNonSpace(from: Int): Int? {
        var index = from
        while (index < length && Character.isWhitespace(this[index])) index++
        return if (index < length) index else null
    }

    /** Index of the bracket that closes the one at [open]; nesting of every bracket kind is tracked. */
    private fun matchingBracket(code: String, open: Int, closing: Char): Int? {
        var depth = 0
        for (index in open until code.length) {
            when (code[index]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> {
                    depth--
                    if (depth == 0) return if (code[index] == closing) index else null
                }
            }
        }
        return null
    }

    /** Arguments of a call, split at the commas that are not inside brackets or another call. */
    internal fun splitArguments(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val parts = mutableListOf<String>()
        var depth = 0
        var start = 0
        for (index in text.indices) {
            when (text[index]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) {
                    parts += text.substring(start, index).trim()
                    start = index + 1
                }
            }
        }
        parts += text.substring(start).trim()
        return parts
    }

    private fun mainSourceDir(): File =
        sequenceOf(File("src/main/java"), File("app/src/main/java"))
            .firstOrNull { it.isDirectory }
            ?: error(
                "app/src/main/java not found from the working directory " +
                    "(${System.getProperty("user.dir")}); run the test through Gradle"
            )

    private companion object {
        const val STRING = "string"
        const val CHINESE = "the Chinese text"
        const val ENGLISH = "the English text"

        val IDENTIFIER = Regex("""[A-Za-z_][A-Za-z0-9_]*""")
        val RESOURCE_ID = Regex("""R\.(string|plurals)\.([A-Za-z0-9_]+)""")
        val PLACEHOLDER_INDEX = Regex("""%(\d+)\$[sd]""")

        /** `strings`, `deps.strings`, `appStrings`: an [io.github.lionelsy.zoteroreader.domain.AppStrings] holder. */
        val STRINGS_HOLDER = Regex("""\w*[sS]trings""")
        val STRINGS_RECEIVER = Regex("""\b${STRINGS_HOLDER.pattern}\.$""")
    }
}
