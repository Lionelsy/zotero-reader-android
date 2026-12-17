package io.github.lionelsy.zoteroreader.i18n

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Mechanical parity between the default (Chinese) resources and their English mirror; the
 * conventions behind it are in CONTRIBUTING.md, section 界面文案.
 *
 * The default resources are always checked: they parse, no name is defined twice, a
 * `<string>` is plain text, an apostrophe is not written as an entity, a value does not start with
 * an unescaped `@`/`?`, and outside the legacy `strings.xml` every format token is `%N$s` plus `%%`.
 *
 * When `app/src/main/res/values-en` exists the test also checks that
 *  - the two directories contain the same file names,
 *  - every English name exists in the default resources, and every translatable default resource
 *    has an English counterpart (`translatable="false"` must not have one),
 *  - format placeholders agree between the two locales, and every English `<plurals>` quantity
 *    repeats the default `other` placeholders,
 *  - every English `<plurals>` defines both `one` and `other`,
 *  - English text has no bare `%`, no CJK or full-width punctuation, no curly quotes (straight ones
 *    are escaped) and no real newline; `…`, `·` and dashes are shared with the Chinese default.
 *
 * The English test uses JUnit's [assumeTrue] on the directory's presence, so a checkout without
 * `values-en` reports it as skipped instead of passing vacuously.
 */
class ResourceParityTest {

    private val defaultDir: File = resourceDir(DEFAULT_DIR)
        ?: error(
            "app/src/main/res/values not found from ${File(".").absolutePath}; run the test through Gradle"
        )

    private val englishDir: File? = resourceDir(ENGLISH_DIR)

    /** A broken or duplicated default file breaks every language, so it fails even before `values-en` exists. */
    @Test
    fun defaultResourcesParseAndDoNotDefineTheSameNameTwice() {
        val entries = parseDirectory(defaultDir)
        assertTrue("no <string> or <plurals> resource found in ${defaultDir.path}", entries.isNotEmpty())
        val problems = duplicateProblems(entries)
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    /** The project format is `%N$s` plus `%%`; only the pre-existing `strings.xml` may use `%d`. */
    @Test
    fun defaultResourcesUseOnlyNumberedStringPlaceholdersOutsideLegacyStringsXml() {
        val problems = parseDirectory(defaultDir)
            .filter { it.file.name != LEGACY_STRINGS_FILE }
            .flatMap { entry ->
                illegalFormatToken(entry.text).map {
                    "${entry.file.path}: ${entry.key} has \"$it\"; use %N\$s and %% (CONTRIBUTING.md, 界面文案)"
                }
            }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    /** CONTRIBUTING.md (界面文案): numbered placeholders count up in order of first occurrence. */
    @Test
    fun readerResourcesNumberPlaceholdersByFirstOccurrence() {
        val problems = listOfNotNull(defaultDir, englishDir).flatMap { dir ->
            val entries = parseDirectory(dir).filter { it.file.name == READER_STRINGS_FILE }
            if (entries.isEmpty()) {
                listOf("${dir.path} defines no <string> or <plurals> in $READER_STRINGS_FILE")
            } else {
                entries.mapNotNull { entry ->
                    val sequence = numberedPlaceholderSequence(entry.text)
                    val expected = (1..sequence.size).toList()
                    if (sequence == expected) {
                        null
                    } else {
                        "${entry.file.path}: ${entry.key} numbers placeholders $sequence;" +
                            " number them in order of first occurrence $expected (CONTRIBUTING.md, 界面文案)"
                    }
                }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun englishResourcesMirrorTheDefaultOnes() {
        val english = englishDir
        assumeTrue(
            "app/src/main/res/values-en does not exist yet; English parity was not run",
            english != null
        )
        checkNotNull(english)

        val defaultEntries = parseDirectory(defaultDir)
        val englishEntries = parseDirectory(english)
        val defaultByKey = defaultEntries.groupBy { it.key }
        val englishByKey = englishEntries.groupBy { it.key }
        val problems = (duplicateProblems(defaultEntries) + duplicateProblems(englishEntries)).toMutableList()

        // Only files that define text are mirrored: `themes.xml` holds no strings and has no English twin.
        val defaultFiles = defaultEntries.map { it.file.name }.toSet()
        val englishFiles = englishEntries.map { it.file.name }.toSet()
        if (defaultFiles != englishFiles) {
            problems += "file names differ: default $defaultFiles / English $englishFiles"
        }

        englishByKey.forEach { (key, entries) ->
            val en = entries.first()
            val zh = defaultByKey[key]
            if (zh == null) {
                problems += "English resource has no default counterpart: $key (${en.file.path})"
                return@forEach
            }
            val chinese = zh.first()
            if (!chinese.translatable) {
                problems += "translatable=\"false\" resource must not have an English entry: $key" +
                    " (${en.file.path})"
            }
            if (en.type == PLURALS_TAG) {
                val quantities = en.quantities.toSet()
                for (required in REQUIRED_ENGLISH_QUANTITIES) {
                    if (required !in quantities) {
                        problems += "English <plurals> is missing quantity=\"$required\": $key (${en.file.path})"
                    }
                }
                val chineseForms = chinese.forms
                en.forms.forEach { (quantity, text) ->
                    val englishPlaceholders = placeholders(text)
                    val chinesePlaceholders = placeholders(chineseForms[QUANTITY_OTHER].orEmpty())
                    if (englishPlaceholders != chinesePlaceholders) {
                        problems += "placeholder mismatch in $key quantity=\"$quantity\":" +
                            " English $englishPlaceholders / default other $chinesePlaceholders" +
                            " (${en.file.path})"
                    }
                }
            } else {
                val englishPlaceholders = placeholders(en.text)
                val chinesePlaceholders = placeholders(chinese.text)
                if (englishPlaceholders != chinesePlaceholders) {
                    problems += "placeholder mismatch: $key English $englishPlaceholders / default $chinesePlaceholders" +
                        " (${en.file.path})"
                }
                if (percentTokens(en.text) != percentTokens(chinese.text)) {
                    problems += "percent usage differs: $key English ${percentTokens(en.text)}" +
                        " / default ${percentTokens(chinese.text)} (${en.file.path})"
                }
                if (hasBarePercent(en.text)) {
                    problems += "English resource has an unescaped %: $key (${en.file.path}); write %% for a literal percent"
                }
            }
            if (FULL_WIDTH.containsMatchIn(en.text)) {
                problems += "English resource contains full-width punctuation: $key (${en.file.path})"
            }
            if ('\n' in en.text) {
                problems += "English resource spans a real line break: $key (${en.file.path})"
            }
        }

        defaultByKey.forEach { (key, entries) ->
            val zh = entries.first()
            if (key !in englishByKey && zh.translatable) {
                problems += "English resource is missing: $key (${zh.file.path})"
            }
        }

        assertTrue("Resource parity problems:\n" + problems.joinToString("\n") { " - $it" }, problems.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Parsing
    // -------------------------------------------------------------------------

    private class Entry(
        val type: String,
        val name: String,
        val text: String,
        val forms: Map<String, String>,
        val translatable: Boolean,
        val file: File
    ) {
        /** A string is keyed by its name, a plurals by `plurals:<name>`. */
        val key: String = if (type == PLURALS_TAG) "$PLURALS_TAG:$name" else name

        val quantities: List<String> get() = forms.keys.toList()
    }

    /**
     * Every `<string>` and `<plurals>` in [dir], with XML entities resolved and aapt2 escapes such
     * as `\'` left as written; the checks below read the text as it is spelled in the file.
     * Parsing a file twice is not a problem here: the duplicate check runs on the entries.
     */
    private fun parseDirectory(dir: File): List<Entry> {
        val files = xmlFiles(dir)
        val problems = mutableListOf<String>()
        val entries = mutableListOf<Entry>()
        val builder = newDocumentBuilder()
        for (file in files) {
            val fileText = file.readText()
            if (fileText.contains("&apos;") || fileText.contains("&#39;") || fileText.contains("&#x27;")) {
                problems += "${file.path}: apostrophe is written as an entity; aapt2 rejects it"
            }
            val document = try {
                builder.parse(file)
            } catch (error: Exception) {
                problems += "${file.path}: XML does not parse: ${error.message}"
                continue
            }
            val root = document.documentElement
            if (root.tagName != RESOURCES_TAG) {
                problems += "${file.path}: root element is <${root.tagName}>, expected <$RESOURCES_TAG>"
                continue
            }
            for (element in children(root)) {
                val name = element.getAttribute("name")
                when (element.tagName) {
                    STRING_TAG -> {
                        if (name.isEmpty()) {
                            problems += "${file.path}: <string> without a name"
                        } else if (children(element).isNotEmpty()) {
                            problems += "${file.path}: string/$name contains a child element;" +
                                " Android resource strings are plain text"
                        } else {
                            val text = element.textContent
                            if (text.startsWith("@") || text.startsWith("?")) {
                                problems += "${file.path}: string/$name starts with '${text.first()}';" +
                                    " escape it so aapt2 does not read a reference"
                            }
                            entries += Entry(
                                type = STRING_TAG,
                                name = name,
                                text = text,
                                forms = emptyMap(),
                                translatable = element.getAttribute("translatable") != "false",
                                file = file
                            )
                        }
                    }
                    PLURALS_TAG -> {
                        if (name.isEmpty()) {
                            problems += "${file.path}: <plurals> without a name"
                        } else {
                            val items = children(element).filter { it.tagName == ITEM_TAG }
                            val forms = items.associate { it.getAttribute("quantity") to it.textContent }
                            entries += Entry(
                                type = PLURALS_TAG,
                                name = name,
                                text = forms.values.joinToString(" "),
                                forms = forms,
                                translatable = element.getAttribute("translatable") != "false",
                                file = file
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
        return entries
    }

    private fun xmlFiles(dir: File): List<File> =
        dir.listFiles { file -> file.isFile && file.name.endsWith(".xml") }
            ?.sortedBy { it.name }
            ?: error("not a readable resource directory: ${dir.path}")

    private fun duplicateProblems(entries: List<Entry>): List<String> =
        entries.groupBy { it.key }
            .filterValues { it.size > 1 }
            .map { (key, duplicates) ->
                "resource is defined twice in one directory: $key (${duplicates.joinToString { it.file.path }})"
            }

    private fun placeholders(text: String): List<String> =
        PLACEHOLDER.findAll(text).map { it.value }.sorted().toList()

    /** Distinct `%N$s` indexes in the order they first appear in [text]. */
    private fun numberedPlaceholderSequence(text: String): List<Int> =
        NUMBERED_PLACEHOLDER_INDEX.findAll(text)
            .map { it.groupValues[1].toInt() }
            .distinct()
            .toList()

    /** Every `%` token, including `%%`, so a literal percent cannot appear in one language only. */
    private fun percentTokens(text: String): List<String> =
        PERCENT_TOKEN.findAll(text).map { it.value }.sorted().toList()

    private fun hasBarePercent(text: String): Boolean =
        PERCENT_TOKEN.replace(text, "").contains('%')

    /** Returns the tokens that are neither `%N$s` nor `%%`. */
    private fun illegalFormatToken(text: String): List<String> {
        val leftover = NUMBERED_STRING_OR_ESCAPED_PERCENT.replace(text, "")
        val tokens = PERCENT_TOKEN.findAll(leftover).map { it.value }.toMutableList()
        if (leftover.contains('%')) tokens += "%"
        return tokens
    }

    /** The child elements of [element]; indexed on purpose, `NodeList` has no usable iterator(). */
    private fun children(element: Element): List<Element> {
        val nodes = element.childNodes
        return (0 until nodes.length).mapNotNull { nodes.item(it) as? Element }
    }

    private fun newDocumentBuilder(): javax.xml.parsers.DocumentBuilder {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        // Resource files are plain data: no doctype, no entity of their own, no network.
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        factory.isXIncludeAware = false
        return factory.newDocumentBuilder()
    }

    private fun resourceDir(name: String): File? =
        sequenceOf(File("src/main/res/$name"), File("app/src/main/res/$name")).firstOrNull { it.isDirectory }

    private companion object {
        const val DEFAULT_DIR = "values"
        const val ENGLISH_DIR = "values-en"
        const val RESOURCES_TAG = "resources"
        const val STRING_TAG = "string"
        const val PLURALS_TAG = "plurals"
        const val ITEM_TAG = "item"
        const val QUANTITY_OTHER = "other"

        /** The one file that may keep the old typed placeholders (`%1$d`). */
        const val LEGACY_STRINGS_FILE = "strings.xml"

        /** Reader copy whose placeholder numbering is checked for first-occurrence order. */
        const val READER_STRINGS_FILE = "strings_reader.xml"

        /** Any printf placeholder, numbered or not (`%1$s`, `%d`, `%s`). */
        val PLACEHOLDER = Regex("""%(?:\d+\$)?[a-zA-Z]""")

        /** A numbered `%N$s` placeholder with its index captured. */
        val NUMBERED_PLACEHOLDER_INDEX = Regex("""%(\d+)\${'$'}s""")

        /** Every percent token: an escaped `%%` or a printf placeholder. */
        val PERCENT_TOKEN = Regex("""%%|%(?:\d+\$)?[a-zA-Z]""")

        /** The only tokens allowed outside the legacy `strings.xml`. */
        val NUMBERED_STRING_OR_ESCAPED_PERCENT = Regex("""%\d+\${'$'}s|%%""")

        /** CJK punctuation (`、。「」`), full-width forms and curly quotes; English quotes are straight
         *  and escaped. `…`, `·` and dashes are typographic symbols shared with the Chinese default. */
        val FULL_WIDTH = Regex("""[\u3000-\u303f\uff00-\uffef\u2018\u2019\u201c\u201d]""")

        val REQUIRED_ENGLISH_QUANTITIES = listOf("one", "other")
    }
}
