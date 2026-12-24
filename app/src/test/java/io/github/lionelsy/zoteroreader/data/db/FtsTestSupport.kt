package io.github.lionelsy.zoteroreader.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/**
 * Independent oracle and fixture factories for the P1-6 paged FTS rebuild tests.
 *
 * The oracle re-implements the legacy semantics from scratch:
 * - UTF-8 unsigned-byte comparison matching SQLite `BINARY` collation;
 * - SQLite `SUBSTR(..., 1, N)` code-point truncation;
 * - the legacy bounded notes-text concatenation (title + ASCII-space + plainText, ASCII-space
 *   trim only, 32,000 code-point budget, never splitting a surrogate pair);
 * - the SQL projections (`abstractNote` 8,000 code points, `plainText` 32,000 code points) and
 *   the expected 8-column `ItemFtsEntity` rows.
 *
 * It deliberately never calls the production paged-rebuild implementation (its streaming notes
 * builder, page collector, entry assembler or UTF-8 comparator), so a regression in that
 * implementation cannot certify itself. `CreatorNames.buildFtsText` is a pre-existing, unchanged
 * pure helper that is reused only for the `creatorsText` column.
 */

private const val LEGACY_MAX_FTS_NOTES_CODE_POINTS = 32_000
private const val LEGACY_MAX_ABSTRACT_CODE_POINTS = 8_000
private const val LEGACY_MAX_NOTE_PLAIN_CODE_POINTS = 32_000

private const val DEFAULT_CREATORS_JSON =
    """[{"creatorType":"author","firstName":"Ada","lastName":"Lovelace"}]"""

/**
 * Independent UTF-8 unsigned-byte comparison: matches SQLite's `BINARY` collation for TEXT and
 * differs from Kotlin's UTF-16 `String.compareTo` for astral code points (e.g. U+E000 vs U+1F600).
 */
internal fun legacyCompareSqliteBinary(a: String, b: String): Int {
    val left = a.toByteArray(Charsets.UTF_8)
    val right = b.toByteArray(Charsets.UTF_8)
    val shared = minOf(left.size, right.size)
    for (i in 0 until shared) {
        val l = left[i].toInt() and 0xFF
        val r = right[i].toInt() and 0xFF
        if (l < r) return -1
        if (l > r) return 1
    }
    if (left.size < right.size) return -1
    if (left.size > right.size) return 1
    return 0
}

/** SQLite `SUBSTR(value, start, length)` over Unicode code points (1-based [start]). */
internal fun legacySqliteSubstr(value: String, start: Int, length: Int): String {
    if (length <= 0) return ""
    val codePoints = value.codePoints().toArray()
    val from = when {
        start > 0 -> start - 1
        start < 0 -> codePoints.size + start
        else -> 0
    }.coerceAtLeast(0)
    if (from >= codePoints.size) return ""
    val take = minOf(length, codePoints.size - from)
    return String(codePoints, from, take)
}

/**
 * SQLite `SUBSTR(value, 1, maxCodePoints)` as used by the notes page projection. Counts Unicode
 * code points (not UTF-16 units), so surrogate pairs are never split.
 */
internal fun legacySqliteSubstr(value: String, maxCodePoints: Int): String =
    legacySqliteSubstr(value, 1, maxCodePoints)

/**
 * Independent copy of the legacy bounded notes-text loop: concatenates `title + " " + plainText`
 * segments with single-space separators up to 32,000 Unicode code points. Only ASCII spaces are
 * trimmed; blank segments do not consume budget or emit a separator; a separator (or segment)
 * that lands exactly on 32,000 is kept; the loop stops once the budget is reached.
 */
internal fun legacyBoundedFtsNotesText(notes: List<Pair<String, String>>): String {
    if (notes.isEmpty()) return ""
    val out = StringBuilder()
    var codePoints = 0
    for ((title, plainText) in notes) {
        if (codePoints >= LEGACY_MAX_FTS_NOTES_CODE_POINTS) break
        val segment = "$title $plainText".trim { it == ' ' }
        if (segment.isEmpty()) continue
        if (out.isNotEmpty()) {
            if (codePoints >= LEGACY_MAX_FTS_NOTES_CODE_POINTS) break
            out.append(' ')
            codePoints++
        }
        val remaining = LEGACY_MAX_FTS_NOTES_CODE_POINTS - codePoints
        if (remaining <= 0) break
        val segmentCodePoints = segment.codePointCount(0, segment.length)
        if (segmentCodePoints <= remaining) {
            out.append(segment)
            codePoints += segmentCodePoints
        } else {
            out.append(segment, 0, segment.offsetByCodePoints(0, remaining))
            codePoints = LEGACY_MAX_FTS_NOTES_CODE_POINTS
            break
        }
    }
    return out.toString()
}

/**
 * Builds the expected 8-column FTS rows from raw source values, simulating the SQL projections
 * when [truncateInputs] is true (`abstractNote` 8,000 code points, note `plainText` 32,000 code
 * points). Only [items] passed here become rows; for the DAO fakes pass the active items.
 * [notesWithRowOrder] must be in SQLite rowid / insertion order; notes keep insertion order
 * within each parent and notes with a null/blank parent are ignored (matching legacy grouping).
 */
internal fun legacyBuildExpectedEntries(
    items: List<ItemFtsSourceRow>,
    tags: List<ItemTagEntity>,
    notesWithRowOrder: List<NoteFtsSourceRow>,
    truncateInputs: Boolean = true
): Map<String, ItemFtsEntity> {
    val tagsByItem = tags.groupBy { it.itemKey }
    val notesByParent = notesWithRowOrder
        .filter { !it.parentItemKey.isNullOrBlank() }
        .groupBy { it.parentItemKey!! }
    val expected = LinkedHashMap<String, ItemFtsEntity>(items.size)
    for (item in items) {
        val abstractNote = if (truncateInputs) {
            legacySqliteSubstr(item.abstractNote, LEGACY_MAX_ABSTRACT_CODE_POINTS)
        } else {
            item.abstractNote
        }
        val tagsText = tagsByItem[item.key].orEmpty()
            .sortedWith(Comparator { a, b -> legacyCompareSqliteBinary(a.tag, b.tag) })
            .joinToString(" ") { it.tag }
        val notePairs = notesByParent[item.key].orEmpty().map { note ->
            val plainText = if (truncateInputs) {
                legacySqliteSubstr(note.plainText, LEGACY_MAX_NOTE_PLAIN_CODE_POINTS)
            } else {
                note.plainText
            }
            note.title to plainText
        }
        expected[item.key] = ItemFtsEntity(
            itemKey = item.key,
            title = item.title,
            creatorsSummary = item.creatorsSummary,
            creatorsText = CreatorNames.buildFtsText(item.creatorsJson),
            publicationTitle = item.publicationTitle,
            abstractNote = abstractNote,
            tagsText = tagsText,
            notesText = legacyBoundedFtsNotesText(notePairs)
        )
    }
    return expected
}

/** Maps a seeded [ItemEntity] to its unprojected FTS source row for the oracle. */
internal fun legacySourceRow(entity: ItemEntity): ItemFtsSourceRow = ItemFtsSourceRow(
    key = entity.key,
    title = entity.title,
    creatorsSummary = entity.creatorsSummary,
    publicationTitle = entity.publicationTitle,
    abstractNote = entity.abstractNote,
    creatorsJson = entity.creatorsJson
)

/** Maps a seeded [NoteEntity] to its unprojected note projection (insertion/rowid order kept). */
internal fun legacyNoteRow(entity: NoteEntity): NoteFtsSourceRow = NoteFtsSourceRow(
    parentItemKey = entity.parentItemKey,
    title = entity.title,
    plainText = entity.plainText
)

/**
 * Expected FTS rows for a DAO fake seeded with entities: only active (not deleted, not trashed)
 * items become rows; deleted notes and null/blank parents are dropped; SQL projections are
 * applied; notes are taken in insertion order (the fakes assign stable row ids in that order).
 */
internal fun legacyExpectedEntriesForDao(
    items: Collection<ItemEntity>,
    tags: Collection<ItemTagEntity>,
    notes: Collection<NoteEntity>
): Map<String, ItemFtsEntity> {
    val activeItems = items
        .filter { !it.deleted && !it.isTrashed }
        .sortedWith(Comparator { a, b -> legacyCompareSqliteBinary(a.key, b.key) })
    val sourceItems = activeItems.map { legacySourceRow(it) }
    val sourceNotes = notes
        .filter { !it.isDeleted && !it.parentItemKey.isNullOrBlank() }
        .map { legacyNoteRow(it) }
    return legacyBuildExpectedEntries(
        items = sourceItems,
        tags = tags.toList(),
        notesWithRowOrder = sourceNotes,
        truncateInputs = true
    )
}

/** Ascending SQLite BINARY order of the given strings (independent oracle ordering). */
internal fun legacyBinarySort(values: Collection<String>): List<String> =
    values.sortedWith(Comparator { a, b -> legacyCompareSqliteBinary(a, b) })

/**
 * Asserts that [actual] has exactly one row per key and that every one of the 8 FTS columns
 * matches [expected]. Rows are matched by `itemKey` (list order is never compared).
 */
internal fun assertFtsEntriesEqualByKey(
    expected: Map<String, ItemFtsEntity>,
    actual: Collection<ItemFtsEntity>
) {
    val actualKeys = actual.map { it.itemKey }
    val duplicates = actualKeys.groupBy { it }.filterValues { it.size > 1 }.keys
    assertTrue("duplicate FTS rows for the same itemKey: $duplicates", duplicates.isEmpty())
    assertEquals("FTS row key set mismatch", expected.keys, actualKeys.toSet())
    val byKey = actual.associateBy { it.itemKey }
    for ((key, want) in expected) {
        val got = byKey.getValue(key)
        assertEquals("itemKey for $key", want.itemKey, got.itemKey)
        assertEquals("title for $key", want.title, got.title)
        assertEquals("creatorsSummary for $key", want.creatorsSummary, got.creatorsSummary)
        assertEquals("creatorsText for $key", want.creatorsText, got.creatorsText)
        assertEquals("publicationTitle for $key", want.publicationTitle, got.publicationTitle)
        assertEquals("abstractNote for $key", want.abstractNote, got.abstractNote)
        assertEquals("tagsText for $key", want.tagsText, got.tagsText)
        assertEquals("notesText for $key", want.notesText, got.notesText)
    }
}

// ---------------------------------------------------------------------------
// Fixture factories
// ---------------------------------------------------------------------------

internal fun item(
    key: String,
    title: String = "Title $key",
    creatorsJson: String = DEFAULT_CREATORS_JSON,
    creatorsSummary: String = "Ada Lovelace",
    publicationTitle: String = "Venue $key",
    abstractNote: String = "Abstract $key",
    deleted: Boolean = false,
    isTrashed: Boolean = false,
    itemType: String = "journalArticle"
): ItemEntity = ItemEntity(
    key = key,
    itemType = itemType,
    title = title,
    creatorsJson = creatorsJson,
    creatorsSummary = creatorsSummary,
    publicationTitle = publicationTitle,
    abstractNote = abstractNote,
    deleted = deleted,
    isTrashed = isTrashed
)

internal fun note(
    key: String,
    parentItemKey: String?,
    title: String = "",
    plainText: String = "",
    isDeleted: Boolean = false
): NoteEntity = NoteEntity(
    key = key,
    parentItemKey = parentItemKey,
    title = title,
    plainText = plainText,
    isDeleted = isDeleted
)

internal fun tag(
    itemKey: String,
    tag: String,
    isAutomatic: Boolean = false
): ItemTagEntity = ItemTagEntity(itemKey = itemKey, tag = tag, isAutomatic = isAutomatic)

/**
 * Keys whose SQLite BINARY order differs from Kotlin's UTF-16 order (`U+E000` before `U+1F600`
 * in BINARY, reversed in Kotlin), plus prefix/empty/quote boundaries.
 */
internal val specialKeys: List<String> = listOf(
    "a",
    "Z",
    "é",
    "\uE000",
    "\uD83D\uDE00",
    "A",
    "A0",
    "A00",
    ""
)
