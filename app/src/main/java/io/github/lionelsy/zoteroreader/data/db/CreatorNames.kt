package io.github.lionelsy.zoteroreader.data.db

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One entry of `items.creatorsJson`, reduced to the fields the search index needs.
 */
internal data class CreatorName(
    val creatorType: String = "",
    val firstName: String = "",
    val lastName: String = "",
    val name: String = ""
) {
    /**
     * The spellings this creator is searchable by: `firstName lastName`, `lastName, firstName`,
     * the single-field `name` of an organization, and for Chinese names also `姓+名` and `名+姓`
     * (Chinese text is routinely typed without the space). A creator that only carries one of the
     * two name parts contributes that part alone instead of a line with a dangling comma.
     */
    fun searchForms(): List<String> = buildList {
        if (name.isNotEmpty()) add(name)
        if (firstName.isNotEmpty() && lastName.isNotEmpty()) {
            add("$firstName $lastName")
            add("$lastName, $firstName")
            if (isChineseNamePart(firstName) || isChineseNamePart(lastName)) {
                add(lastName + firstName)
                add(firstName + lastName)
            }
        } else {
            val single = lastName.ifEmpty { firstName }
            if (single.isNotEmpty()) add(single)
        }
    }

    /** The name shown to the user: `Seungwoo Yang`, `王伟`, or the organization's own name. */
    val displayName: String
        get() = when {
            name.isNotEmpty() -> name
            firstName.isNotEmpty() && lastName.isNotEmpty() ->
                if (isChineseNamePart(firstName) || isChineseNamePart(lastName)) lastName + firstName
                else "$firstName $lastName"
            lastName.isNotEmpty() -> lastName
            else -> firstName
        }
}

/** Han characters mean the name is Chinese, so the unspaced `姓名` forms are worth indexing. */
private fun isChineseNamePart(text: String): Boolean {
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) return true
        index += Character.charCount(codePoint)
    }
    return false
}

/**
 * Parsing and search-text helpers for the creator array stored in `items.creatorsJson`.
 *
 * The full FTS index only gets the first author through `creatorsSummary` ("Shin et al."), so
 * `item_fts.creatorsText` indexes every creator here instead. The same parsed creators decide
 * whether a search hit belongs to an author the list's summary cannot show.
 *
 * Every entry point is a pure function of its arguments; malformed or missing JSON simply yields
 * no creators instead of throwing during an index rebuild or a list projection.
 */
internal object CreatorNames {

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(creatorsJson: String): List<CreatorName> {
        if (creatorsJson.isBlank()) return emptyList()
        val array = runCatching {
            json.parseToJsonElement(creatorsJson) as? JsonArray
        }.getOrNull() ?: return emptyList()
        val creators = ArrayList<CreatorName>(array.size)
        for (element in array) {
            val obj = element as? JsonObject ?: continue
            val creator = CreatorName(
                creatorType = obj.stringField("creatorType"),
                firstName = obj.stringField("firstName"),
                lastName = obj.stringField("lastName"),
                name = obj.stringField("name")
            )
            if (creator.firstName.isEmpty() && creator.lastName.isEmpty() && creator.name.isEmpty()) {
                continue
            }
            creators.add(creator)
        }
        return creators
    }

    /**
     * The value of `item_fts.creatorsText`: every creator's [CreatorName.searchForms], separated
     * by spaces, deduplicated in first-seen order so a repeated name is indexed once.
     */
    fun buildFtsText(creatorsJson: String): String {
        val forms = LinkedHashSet<String>()
        for (creator in parse(creatorsJson)) {
            forms.addAll(creator.searchForms())
        }
        return forms.joinToString(" ")
    }

    /**
     * The author a query matched that the list cannot name from `creatorsSummary`.
     *
     * `formatCreatorsSummary` shows one name for a single-author item, both names for two authors
     * and only the first for three or more. So an item with at least three creators hides every
     * creator but the first; when the query (all of its words) matches one of those, this returns
     * the name to show after the metadata line. An author whose name is already in the summary
     * (the first one, or the second of exactly two) returns null, and so does an empty query.
     */
    fun matchedHiddenAuthor(creatorsJson: String, query: String): String? {
        val terms = LibraryQueryHelpers.splitSearchTerms(query).terms
        if (terms.isEmpty()) return null
        val creators = parse(creatorsJson)
        val authors = creators.filter { it.creatorType.equals("author", ignoreCase = true) }
        val summarized = authors.ifEmpty { creators }
        if (summarized.size < 3) return null
        return summarized.drop(1).firstOrNull { creator ->
            val forms = creator.searchForms()
            terms.all { term -> forms.any { form -> form.contains(term, ignoreCase = true) } }
        }?.displayName
    }

    private fun JsonObject.stringField(name: String): String =
        (this[name] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?.trim()
            .orEmpty()
}
