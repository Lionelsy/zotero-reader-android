package io.github.lionelsy.zoteroreader

import io.github.lionelsy.zoteroreader.domain.AppStrings
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * [AppStrings] for plain JVM unit tests: it parses the default (Chinese) resource files under
 * `app/src/main/res/values` instead of going through Android, so a test keeps asserting the very
 * Chinese wording a user sees. Shared by every test that calls code taking an [AppStrings].
 *
 * It mirrors what aapt2 does to a string at build time and what [android.content.res.Resources]
 * does with it at run time:
 *  - `&amp;` and friends are decoded; a backslash escapes the next character (`\"` `\'` `\n`
 *    `\t` `\@` `\?`);
 *  - an unescaped `"` only toggles quoting and is dropped; outside quotes the text is trimmed
 *    and its runs of whitespace collapse to one space, inside quotes whitespace is kept;
 *  - [get] returns the text verbatim, [format] and [plural] substitute the placeholders;
 *  - [plural] always picks `other`, which is the whole Chinese plural rule.
 *
 * Two guards make a wording mistake fail in tests instead of reaching a user: [get] refuses a
 * text that contains a percent sign at all (a placeholder or `%%` would be shown raw), and
 * [format] / [plural] only accept numbered `%N$s` placeholders plus `%%` for a literal percent.
 *
 * The default directory is parsed once per JVM; pass [valuesDir] and the two id maps to point the
 * instance at a fixture instead of at the real resources.
 */
class ResourceFileAppStrings(
    valuesDir: File = defaultValuesDir(),
    private val stringNames: Map<Int, String> = resourceNames("string"),
    private val pluralNames: Map<Int, String> = resourceNames("plurals")
) : AppStrings {

    private val table: Table = CACHE.getOrPut(valuesDir.canonicalPath) { load(valuesDir) }

    override fun get(id: Int): String {
        val text = raw(id)
        require(!text.contains('%')) {
            "${describe(id)} contains a percent sign; write a literal percent as %% and fetch it" +
                " with format() instead: \"$text\""
        }
        return text
    }

    override fun format(id: Int, vararg args: Any?): String {
        val text = raw(id)
        require(text.contains('%')) {
            "${describe(id)} has no percent sign, so it must be fetched with get(), not format(): \"$text\""
        }
        requireNumberedPlaceholdersOrEscapedPercents(text, describe(id))
        return String.format(FORMAT_LOCALE, text, *args)
    }

    override fun plural(id: Int, count: Int, vararg args: Any?): String {
        val forms = table.plurals[nameOf(id)] ?: error("${describe(id)} is not a <plurals> resource")
        require(forms.keys == setOf(QUANTITY_OTHER)) {
            "${describe(id)} must only define quantity=\"other\" in the default (Chinese) resources;" +
                " \"one\" belongs to values-en. Found: ${forms.keys}"
        }
        val text = forms.getValue(QUANTITY_OTHER)
        requireNumberedPlaceholdersOrEscapedPercents(text, describe(id))
        return String.format(FORMAT_LOCALE, text, *args)
    }

    /** The decoded text behind [id], before the placeholder guards; lets a test inspect a resource. */
    internal fun raw(id: Int): String {
        val name = nameOf(id)
        return table.strings[name]
            ?: error("${describe(id)} is not defined in ${table.valuesDir}; rebuild so R is regenerated")
    }

    /** Names of every `<string>` in the loaded directory, so a test can compare them with `R.string`. */
    internal fun stringNames(): Set<String> = table.strings.keys

    /** Names of every `<plurals>` in the loaded directory, so a test can compare them with `R.plurals`. */
    internal fun pluralNames(): Set<String> = table.plurals.keys

    /** Text of every `<string>` in the loaded directory, for "no wording may say X" contract checks. */
    internal fun allStrings(): Collection<String> = table.strings.values

    /** `name` to decoded text of every `<string>` in the loaded directory that has an `R.string` id. */
    internal fun stringByName(): Map<String, String> {
        val ids = R.string::class.java.fields.associate { field -> field.name to field.getInt(null) }
        return table.strings.keys.mapNotNull { name -> ids[name]?.let { name to table.strings.getValue(name) } }.toMap()
    }

    /** Every quantity form of a `<plurals>` resource, so a value fixture can freeze each one. */
    internal fun pluralForms(name: String): Map<String, String> = table.plurals[name].orEmpty()

    private fun nameOf(id: Int): String =
        stringNames[id] ?: pluralNames[id] ?: error("Unknown resource id 0x${Integer.toHexString(id)}")

    private fun describe(id: Int): String =
        stringNames[id]?.let { "R.string.$it" } ?: "R.plurals.${pluralNames[id]}"

    private class Table(
        val valuesDir: File,
        val strings: Map<String, String>,
        val plurals: Map<String, Map<String, String>>
    )

    companion object {
        private val CACHE = ConcurrentHashMap<String, Table>()

        /** The only formatting a resource may use: numbered `%N$s` and `%%` for a literal percent. */
        private val ALLOWED_FORMAT_TOKEN = Regex("%\\d+\\\$s|%%")
        private const val QUANTITY_OTHER = "other"
        private val FORMAT_LOCALE = Locale.ROOT

        /**
         * The default resource directory, relative to the working directory Gradle gives a unit
         * test (the module directory, which is also what the source-reading contract tests rely on).
         */
        fun defaultValuesDir(): File =
            sequenceOf(File("src/main/res/values"), File("app/src/main/res/values"))
                .firstOrNull { it.isDirectory }
                ?: error(
                    "app/src/main/res/values not found from the working directory " +
                        "(${System.getProperty("user.dir")}); run the test through Gradle"
                )

        /** `id -> resource name` for one resource type of the app's `R` class; empty when absent. */
        private fun resourceNames(type: String): Map<Int, String> {
            val clazz = try {
                Class.forName(R::class.java.name + "$" + type)
            } catch (_: ClassNotFoundException) {
                // `R.plurals` only exists once the first <plurals> resource does.
                return emptyMap()
            }
            return clazz.fields.associate { field -> field.getInt(null) to field.name }
        }

        /**
         * Removes every allowed token; a `%` left anywhere else is a mistake (a bare `%` makes
         * `String.format` throw, `%s`/`%1$d` are not this project's convention).
         */
        private fun requireNumberedPlaceholdersOrEscapedPercents(text: String, where: String) {
            val leftover = ALLOWED_FORMAT_TOKEN.replace(text, "")
            require(!leftover.contains('%')) {
                "$where may only use %N\$s placeholders and %% for a literal percent: \"$text\""
            }
        }

        private fun load(valuesDir: File): Table {
            val strings = LinkedHashMap<String, String>()
            val plurals = LinkedHashMap<String, Map<String, String>>()
            val files = valuesDir.listFiles { file -> file.isFile && file.name.endsWith(".xml") }
                ?.sortedBy { it.name }
                ?: error("Not a readable resource directory: $valuesDir")
            for (file in files) {
                val fileText = file.readText()
                // aapt2 decodes these to a bare apostrophe and then rejects the value; fail in the
                // test with the same reason instead of accepting text a real build cannot.
                require(!fileText.contains("&apos;") && !fileText.contains("&#39;") &&
                    !fileText.contains("&#x27;")) {
                    "${file.path}: write an apostrophe as \\' (or quote the value);" +
                        " &apos; and the numeric forms cannot be compiled by aapt2"
                }
                val root = newDocumentBuilder().parse(file).documentElement
                require(root.tagName == RESOURCES_TAG) { "${file.path}: root element is <${root.tagName}>" }
                children(root).forEach { element ->
                    val name = element.getAttribute("name")
                    when (element.tagName) {
                        STRING_TAG -> {
                            require(name.isNotEmpty()) { "${file.path}: <string> without a name" }
                            require(children(element).isEmpty()) {
                                "${file.path}: string/$name contains a child element;" +
                                    " Android resource strings are plain text"
                            }
                            val rawText = element.textContent
                            require(!rawText.startsWith("@") && !rawText.startsWith("?")) {
                                "${file.path}: string/$name starts with '${rawText.first()}';" +
                                    " escape it as \\${rawText.first()} so aapt2 does not read a reference"
                            }
                            require(strings.put(name, androidDecode(rawText)) == null) {
                                "string/$name is defined twice in $valuesDir"
                            }
                        }
                        PLURALS_TAG -> {
                            require(name.isNotEmpty()) { "${file.path}: <plurals> without a name" }
                            val forms = LinkedHashMap<String, String>()
                            children(element).forEach { item ->
                                require(item.tagName == ITEM_TAG) {
                                    "${file.path}: <plurals> may only contain <item>, found <${item.tagName}>"
                                }
                                val quantity = item.getAttribute("quantity")
                                require(forms.put(quantity, androidDecode(item.textContent)) == null) {
                                    "plurals/$name defines quantity=\"$quantity\" twice"
                                }
                            }
                            require(plurals.put(name, forms) == null) {
                                "plurals/$name is defined twice in $valuesDir"
                            }
                        }
                        else -> Unit
                    }
                }
            }
            return Table(valuesDir, strings, plurals)
        }

        private const val RESOURCES_TAG = "resources"
        private const val STRING_TAG = "string"
        private const val PLURALS_TAG = "plurals"
        private const val ITEM_TAG = "item"

        /** The child elements of [element]; indexed on purpose, `NodeList` has no usable iterator(). */
        private fun children(element: Element): List<Element> {
            val nodes = element.childNodes
            return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
        }

        private fun newDocumentBuilder(): javax.xml.parsers.DocumentBuilder {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            // The resource files are plain data: no doctype, no entity of their own, no network.
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            factory.isXIncludeAware = false
            return factory.newDocumentBuilder()
        }

        /**
         * What aapt2 leaves of the text between `<string>` and `</string>` (aapt2 2.19):
         *  - a backslash escapes the next character (`\n` and `\t` become control characters,
         *    anything else stands for itself);
         *  - an unescaped `"` never reaches the output: it only switches quoting on and off;
         *  - outside quotes, whitespace at the ends is dropped and a run of whitespace is one
         *    space; inside quotes (as in `" 等"`) whitespace is kept as written.
         */
        private fun androidDecode(text: String): String {
            val out = StringBuilder(text.length)
            var escaped = false
            var quoted = false
            var pendingSpaces = 0
            for (c in text) {
                if (escaped) {
                    escaped = false
                    flushPendingSpaces(out, pendingSpaces)
                    pendingSpaces = 0
                    out.append(
                        when (c) {
                            'n' -> '\n'
                            't' -> '\t'
                            else -> c
                        }
                    )
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    quoted = !quoted
                } else if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    if (quoted) {
                        flushPendingSpaces(out, pendingSpaces)
                        pendingSpaces = 0
                        out.append(c)
                    } else {
                        pendingSpaces++
                    }
                } else {
                    flushPendingSpaces(out, pendingSpaces)
                    pendingSpaces = 0
                    out.append(c)
                }
            }
            require(!escaped) { "String resource ends with a lone backslash: \"$text\"" }
            require(!quoted) { "String resource has an unbalanced double quote: \"$text\"" }
            return out.toString()
        }

        /** A run of whitespace outside quotes is a single space, and none before the first character. */
        private fun flushPendingSpaces(out: StringBuilder, pendingSpaces: Int) {
            if (pendingSpaces > 0 && out.isNotEmpty()) out.append(' ')
        }
    }
}
