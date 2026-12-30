package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.ItemCollectionCrossRef
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.ItemTagEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import io.github.lionelsy.zoteroreader.domain.BilingualPdfDetector
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.Reader

/**
 * Fault-tolerant, pure-Kotlin parser for Zotero Web API v3 JSON payloads.
 *
 * Pure JVM implementation (no `android.text.Html` dependency) so note HTML cleaning,
 * title extraction, and entity parsing behave identically on Android and JVM unit tests.
 */
object ZoteroJsonParser {

    internal val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private const val DEFAULT_NOTE_TITLE_MAX_LEN = 120
    internal const val INVALID_USER_ID_ERROR = "Zotero key response missing valid userID"
    internal const val MAX_NOTE_PLAIN_TEXT_UTF8_BYTES = 200_000
    internal const val MAX_NOTE_PLAIN_TEXT_CHARS = 200_000
    internal const val MAX_HTML_SCAN_FOR_PLAIN_TEXT_CHARS = 500_000
    internal const val MAX_STORED_NOTE_HTML_UTF8_BYTES = 1_000_000
    internal const val MAX_STORED_NOTE_HTML_CHARS = 1_000_000
    private const val MIN_INLINE_BASE64_STRIP_LENGTH = 64
    private const val MAX_DATA_URI_HEADER_CHARS = 96
    private const val DATA_PREFIX_LENGTH = 5
    private const val BASE64_MARKER_LENGTH = 8
    private const val DATA_PREFIX = "data:"
    private const val BASE64_MARKER = ";base64,"
    /** Input-access interval between cooperative cancellation checkpoints (access-step driven). */
    internal const val SCAN_CHECKPOINT_INTERVAL_CHARS = 8192
    // Language-neutral markers: the reader localizes them when displaying the note, so a stored
    // row never freezes the current UI language into its content.
    internal const val OVERSIZED_BASE64_NOTICE_HTML =
        NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER + "\n"
    internal const val OVERSIZED_NOTE_TRUNCATED_NOTICE_HTML =
        "\n" + NoteStoredNotice.TRUNCATED_END_MARKER

    // Item / annotation row UTF-8 byte budgets (protect the ~2 MB CursorWindow).
    // Hard ceiling for the sum of every string column of one `items` row (UTF-8 bytes); the
    // per-column caps below sum to 491,792 bytes (annotations: 328,512).

    internal const val MAX_ITEM_ROW_TEXT_UTF8_BYTES = 512 * 1024
    internal const val MAX_ANNOTATION_ROW_TEXT_UTF8_BYTES = 512 * 1024

    /** Keys (`items.key`, `annotations.key`, `annotations.parentAttachmentKey`): validated, never truncated. */
    internal const val MAX_TEXT_KEY_UTF8_BYTES = 64
    internal const val MAX_ITEM_TYPE_UTF8_BYTES = 64
    internal const val MAX_ITEM_TITLE_UTF8_BYTES = 8 * 1024
    internal const val MAX_CREATORS_JSON_UTF8_BYTES = 128 * 1024
    internal const val MAX_CREATORS_SUMMARY_UTF8_BYTES = 8 * 1024
    internal const val MAX_ITEM_DATE_UTF8_BYTES = 256
    internal const val MAX_ITEM_YEAR_UTF8_BYTES = 16
    internal const val MAX_ITEM_PUBLICATION_TITLE_UTF8_BYTES = 4 * 1024
    internal const val MAX_ITEM_DOI_UTF8_BYTES = 1024
    internal const val MAX_ITEM_URL_UTF8_BYTES = 8 * 1024
    internal const val MAX_ITEM_ABSTRACT_UTF8_BYTES = 192 * 1024
    internal const val MAX_ITEM_EXTRA_UTF8_BYTES = 128 * 1024
    internal const val MAX_ITEM_CITATION_KEY_UTF8_BYTES = 1024
    internal const val MAX_ITEM_VOLUME_UTF8_BYTES = 256
    internal const val MAX_ITEM_ISSUE_UTF8_BYTES = 256
    internal const val MAX_ITEM_PAGES_UTF8_BYTES = 256
    internal const val MAX_ITEM_PUBLISHER_UTF8_BYTES = 1024
    internal const val MAX_ITEM_DATE_ADDED_UTF8_BYTES = 64
    internal const val MAX_ITEM_DATE_MODIFIED_UTF8_BYTES = 64

    internal const val MAX_ANNOTATION_TYPE_UTF8_BYTES = 64
    internal const val MAX_ANNOTATION_TEXT_UTF8_BYTES = 192 * 1024
    internal const val MAX_ANNOTATION_COMMENT_UTF8_BYTES = 128 * 1024
    internal const val MAX_ANNOTATION_COLOR_UTF8_BYTES = 64
    internal const val MAX_ANNOTATION_PAGE_LABEL_UTF8_BYTES = 256
    internal const val MAX_ANNOTATION_SORT_INDEX_UTF8_BYTES = 256
    internal const val MAX_ANNOTATION_DATE_MODIFIED_UTF8_BYTES = 64

    /** Per-string-field sub-cap applied to a creator only when `creatorsJson` must be trimmed. */
    internal const val MAX_CREATOR_FIELD_UTF8_BYTES = 1024

    private val USER_ID_REGEX = Regex("""^\d{1,12}$""")
    private val YEAR_REGEX = Regex("""(?<!\d)(1\d{3}|2\d{3})(?!\d)""")
    private val CITATION_KEY_EXTRA_REGEX = Regex("""(?i)^citation\s*key\s*:\s*(.+)$""")
    private val DOI_EXTRA_REGEX = Regex("""(?i)^doi\s*:\s*(.+)$""")

    private val HTML_ENTITY_REGEX = Regex("""&(?:#x([0-9a-fA-F]+)|#(\d+)|([a-zA-Z][a-zA-Z0-9]*));""")
    private val HORIZONTAL_WHITESPACE_REGEX = Regex("""[ \t\u00A0\u200B\uFEFF]+""")

    private val NAMED_HTML_ENTITIES: Map<String, String> = mapOf(
        "nbsp" to " ",
        "ensp" to " ",
        "emsp" to " ",
        "thinsp" to " ",
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "mdash" to "—",
        "ndash" to "–",
        "hellip" to "…",
        "lsquo" to "‘",
        "rsquo" to "’",
        "ldquo" to "“",
        "rdquo" to "”",
        "bull" to "•",
        "middot" to "·",
        "times" to "×",
        "divide" to "÷",
        "plusmn" to "±",
        "minus" to "−",
        "copy" to "©",
        "reg" to "®",
        "trade" to "™",
        "rarr" to "→",
        "larr" to "←",
        "harr" to "↔",
        "le" to "≤",
        "ge" to "≥",
        "ne" to "≠",
        "approx" to "≈",
        "infin" to "∞",
        "radic" to "√",
        "sum" to "∑",
        "prod" to "∏",
        "alpha" to "α",
        "beta" to "β",
        "gamma" to "γ",
        "delta" to "δ",
        "epsilon" to "ε",
        "theta" to "θ",
        "lambda" to "λ",
        "mu" to "μ",
        "pi" to "π",
        "sigma" to "σ",
        "omega" to "ω"
    )

    // -------------------------------------------------------------------------
    // /keys/current
    // -------------------------------------------------------------------------

    fun parseKeyInfo(
        jsonString: String,
        fallbackKey: String = "",
        decodeAccess: (JsonElement) -> ZoteroPermissionSetDto = {
            ZoteroJsonParser.json.decodeFromJsonElement<ZoteroPermissionSetDto>(it)
        }
    ): ZoteroKeyInfo {
        val dto = json.decodeFromString(ZoteroKeyResponseDto.serializer(), jsonString)
        val userId = dto.userID
            ?.takeIf { it !is JsonNull }
            ?.contentOrNull
            ?.trim()
            .orEmpty()
        require(userId.matches(USER_ID_REGEX)) { INVALID_USER_ID_ERROR }

        val username = dto.username?.trim()?.ifEmpty { null }
            ?: dto.displayName?.trim()?.ifEmpty { null }
            ?: userId
        val key = dto.key?.trim()?.ifEmpty { null } ?: fallbackKey.trim()

        val accessObj = dto.access as? JsonObject
        val userObj = accessObj?.get("user") as? JsonObject
        val userAccess = userObj?.let {
            runCatchingRecord { decodeAccess(it) }
        }
        val canReadLibrary = userAccess?.library == true
        val canReadNotes = userAccess?.notes ?: canReadLibrary
        val userWrite = userAccess?.write == true
        // Zotero PHP backend may serialize empty `groups` as `[]` instead of `{}`
        val groupsObj = accessObj?.get("groups") as? JsonObject
        val groupWrite = groupsObj?.values?.any { element ->
            (element as? JsonObject)?.get("write").asTruthyFlag()
        } == true
        val hasWriteAccess = userWrite || groupWrite
        val readOnlyVerified = canReadLibrary && !hasWriteAccess

        return ZoteroKeyInfo(
            userId = userId,
            username = username,
            key = key,
            canReadLibrary = canReadLibrary,
            canReadNotes = canReadNotes,
            hasWriteAccess = hasWriteAccess,
            readOnlyVerified = readOnlyVerified
        )
    }

    // -------------------------------------------------------------------------
    // /users/{uid}/collections
    // -------------------------------------------------------------------------

    fun parseCollections(jsonString: String): List<CollectionEntity> =
        parseCollectionsPage(jsonString).collections

    fun parseCollectionsPage(
        jsonString: String,
        decodeEnvelope: (JsonElement) -> ZoteroCollectionEnvelopeDto = {
            ZoteroJsonParser.json.decodeFromJsonElement<ZoteroCollectionEnvelopeDto>(it)
        }
    ): ParsedCollectionsPage {
        if (jsonString.isBlank()) {
            return ParsedCollectionsPage(emptyList(), rawCount = 0, maxVersion = 0L)
        }
        val root = json.parseToJsonElement(jsonString)
        val elements: List<JsonElement> = when (root) {
            is JsonArray -> root
            is JsonObject -> listOf(root)
            else -> emptyList()
        }

        val collections = ArrayList<CollectionEntity>(elements.size)
        var maxVersion = 0L

        for (element in elements) {
            val envelope = runCatchingRecord { decodeEnvelope(element) } ?: continue

            val data = envelope.data
            val key = envelope.key?.trim()?.ifEmpty { null }
                ?: data?.key?.trim()?.ifEmpty { null }
                ?: continue
            val version = envelope.version ?: data?.version ?: 0L
            if (version > maxVersion) maxVersion = version

            val name = data?.name?.trim().orEmpty()
            val rawParentKey = parseParentKey(data?.parentCollection)
            // Guard against corrupt self-referencing collection cycles.
            val parentKey = if (rawParentKey == key) null else rawParentKey
            val isDeleted = data?.deleted.asTruthyFlag()

            collections.add(
                CollectionEntity(
                    key = key,
                    name = name,
                    parentKey = parentKey,
                    version = version,
                    isDeleted = isDeleted
                )
            )
        }

        return ParsedCollectionsPage(
            collections = collections,
            rawCount = elements.size,
            maxVersion = maxVersion
        )
    }

    // -------------------------------------------------------------------------
    // /users/{uid}/items?format=versions
    // -------------------------------------------------------------------------

    fun parseItemVersions(jsonString: String): Map<String, Long> {
        if (jsonString.isBlank()) return emptyMap()
        val root = json.parseToJsonElement(jsonString)
        // Zotero PHP backend returns `[]` instead of `{}` when no items changed.
        val obj = root as? JsonObject ?: return emptyMap()
        val result = LinkedHashMap<String, Long>(obj.size)
        for ((key, value) in obj) {
            val trimmedKey = key.trim()
            if (trimmedKey.isEmpty()) continue
            val primitive = value as? JsonPrimitive
            val version = primitive?.longOrNull
                ?: primitive?.contentOrNull?.trim()?.toLongOrNull()
                ?: 0L
            result[trimmedKey] = version
        }
        return result
    }

    // -------------------------------------------------------------------------
    // /users/{uid}/deleted
    // -------------------------------------------------------------------------

    fun parseDeleted(jsonString: String): ZoteroDeletedResponseDto {
        if (jsonString.isBlank()) return ZoteroDeletedResponseDto()
        val root = json.parseToJsonElement(jsonString)
        val obj = root as? JsonObject ?: return ZoteroDeletedResponseDto()

        return ZoteroDeletedResponseDto(
            collections = obj.optStringList("collections"),
            items = obj.optStringList("items"),
            searches = obj.optStringList("searches"),
            tags = obj.optStringList("tags")
        )
    }

    // -------------------------------------------------------------------------
    // /users/{uid}/items?itemKey=...
    // -------------------------------------------------------------------------

    fun parseItemsBatch(jsonString: String): ParsedItemsBatch =
        parseItemsBatch(jsonString, ::stripInlineBase64DataUris, ZoteroItemRecordSeams())

    /**
     * Same as [parseItemsBatch], with the inline-base64 stripper a note's HTML goes through passed
     * in. Production uses [stripInlineBase64DataUris]; a test can pass a counting wrapper to prove
     * each note is scanned once. All `stripInlineBase64` lambdas passed through `parseItemsBatch`/
     * `BatchAccumulator` must let `CancellationException` and `Error` through unchanged.
     */
    internal fun parseItemsBatch(
        jsonString: String,
        stripInlineBase64: (String) -> String
    ): ParsedItemsBatch = parseItemsBatch(jsonString, stripInlineBase64, ZoteroItemRecordSeams())

    /**
     * Same as the two-argument overload, with the record seams (envelope/meta decoders and
     * attachment/annotation/library parsers) injectable for failure-propagation tests.
     */
    internal fun parseItemsBatch(
        jsonString: String,
        stripInlineBase64: (String) -> String = { ZoteroJsonParser.stripInlineBase64DataUris(it) },
        seams: ZoteroItemRecordSeams = ZoteroItemRecordSeams()
    ): ParsedItemsBatch =
        parseItemsBatch(jsonString, stripInlineBase64, seams, checkCancelled = {})

    /**
     * Same as the three-argument overload, with the cooperative cancellation hook invoked at the
     * documented checkpoints (start, before and after the whole-tree parse, and per element/note
     * in [BatchAccumulator] and [parseNote]).
     *
     * @param checkCancelled Cooperative cancellation hook invoked at the documented checkpoints. It
     * must only throw [kotlinx.coroutines.CancellationException] or an [Error]; a
     * [CancellationException] propagates unchanged and is never recorded in failedParseKeys or
     * turned into a partial batch, and an [Error] propagates like the existing OutOfMemoryError
     * path. Throwing any other exception is outside this contract: top-level entry and scanner
     * checkpoints propagate it, while a checkpoint inside `parseNote` invoked from
     * `BatchAccumulator` is caught by `runCatchingRecord` and handled as a record parse failure.
     * The one-, two- and three-argument overloads delegate here with an
     * empty hook, keeping non-coroutine callers source compatible.
     */
    internal fun parseItemsBatch(
        jsonString: String,
        stripInlineBase64: (String) -> String,
        seams: ZoteroItemRecordSeams,
        checkCancelled: () -> Unit
    ): ParsedItemsBatch {
        checkCancelled()
        if (jsonString.isBlank()) return ParsedItemsBatch()
        checkCancelled()
        val root = json.parseToJsonElement(jsonString)
        checkCancelled()
        val elements: List<JsonElement> = when (root) {
            is JsonArray -> root
            is JsonObject -> listOf(root)
            else -> emptyList()
        }
        val accumulator = BatchAccumulator(stripInlineBase64, seams, checkCancelled)
        for (element in elements) accumulator.addElement(element)
        return accumulator.build()
    }

    /**
     * Streaming entry point for items_batch / top_items.
     *
     * Bodies of at most `limits.fullBufferThresholdChars` characters are delegated to the legacy
     * whole-tree parser (stats are all zero on that path); larger bodies are scanned element by
     * element with bounded per-element text and node budgets.
     *
     * @param checkCancelled Cooperative cancellation hook invoked at the documented checkpoints. It
     * must only throw [kotlinx.coroutines.CancellationException] or an [Error]; a
     * [CancellationException] propagates unchanged and is never recorded in failedParseKeys or
     * turned into a partial batch, and an [Error] propagates like the existing OutOfMemoryError
     * path. Throwing any other exception is outside this contract: top-level entry and scanner
     * checkpoints propagate it, while a checkpoint inside `parseNote` invoked from
     * `BatchAccumulator` is caught by `runCatchingRecord` and handled as a record parse failure.
     * The default empty hook keeps non-coroutine callers source compatible.
     */
    internal fun parseItemsBatchStreaming(
        reader: Reader,
        limits: StreamParseLimits = StreamParseLimits(),
        seams: ZoteroItemRecordSeams = ZoteroItemRecordSeams(),
        checkCancelled: () -> Unit = {}
    ): ParsedItemsBatch =
        parseItemsBatchStreamingWithStats(reader, limits, seams, checkCancelled).batch

    /**
     * Streaming entry point that also reports [StreamParseStats]. It owns the single entry
     * checkpoint of the streaming path ([parseItemsBatchStreaming] only delegates).
     *
     * @param checkCancelled Cooperative cancellation hook invoked at the documented checkpoints. It
     * must only throw [kotlinx.coroutines.CancellationException] or an [Error]; a
     * [CancellationException] propagates unchanged and is never recorded in failedParseKeys or
     * turned into a partial batch, and an [Error] propagates like the existing OutOfMemoryError
     * path. Throwing any other exception is outside this contract: top-level entry and scanner
     * checkpoints propagate it, while a checkpoint inside `parseNote` invoked from
     * `BatchAccumulator` is caught by `runCatchingRecord` and handled as a record parse failure.
     * The default empty hook keeps non-coroutine callers source compatible.
     */
    internal fun parseItemsBatchStreamingWithStats(
        reader: Reader,
        limits: StreamParseLimits,
        seams: ZoteroItemRecordSeams = ZoteroItemRecordSeams(),
        checkCancelled: () -> Unit = {}
    ): StreamingParseOutcome {
        checkCancelled()
        require(limits.fullBufferThresholdChars >= 0) { "fullBufferThresholdChars must be >= 0" }
        val threshold = limits.fullBufferThresholdChars
        val source: CharSource
        if (threshold > 0) {
            val prefix = StringBuilder(minOf(threshold.toLong() + 1L, 16_384L).toInt())
            val chunk = CharArray(8192)
            var eof = false
            while (prefix.length <= threshold) {
                checkCancelled()
                val want = minOf(
                    chunk.size.toLong(),
                    threshold.toLong() + 1L - prefix.length.toLong()
                ).toInt()
                val read = reader.read(chunk, 0, want)
                if (read < 0) {
                    eof = true
                    break
                }
                if (read > 0) prefix.append(chunk, 0, read)
            }
            if (eof && prefix.length <= threshold) {
                return StreamingParseOutcome(
                    parseItemsBatch(
                        prefix.toString(),
                        ::stripInlineBase64DataUris,
                        seams,
                        checkCancelled
                    ),
                    StreamParseStats()
                )
            }
            source = ReplayCharSource(prefix, reader)
        } else {
            source = ReplayCharSource("", reader)
        }
        val strip = { html: String -> stripInlineBase64DataUrisCore(html, checkCancelled) ?: html }
        val accumulator = BatchAccumulator(strip, seams, checkCancelled)
        val scanner = ZoteroItemsBatchScanner(
            source,
            limits,
            onElement = { element, streamedNote -> accumulator.addElement(element, streamedNote) },
            checkCancelled = checkCancelled
        )
        val stats = scanner.scan()
        return StreamingParseOutcome(accumulator.build(), stats)
    }

    internal fun parseLibraryItem(
        key: String,
        version: Long,
        itemType: String,
        meta: ZoteroItemMetaDto?,
        data: JsonObject
    ): ParsedLibraryItem {
        // Keys join item_collections / item_tags / item_fts: validate, never truncate.
        require(utf8ByteLength(key) <= MAX_TEXT_KEY_UTF8_BYTES) { "item key exceeds UTF-8 budget" }

        val title = clipUtf8(
            firstNonBlank(data.optString("title"), data.optString("caseName"), data.optString("nameOfAct"), data.optString("subject"), data.optString("shortTitle")).ifEmpty { "(Untitled)" },
            MAX_ITEM_TITLE_UTF8_BYTES
        )

        val creators = parseCreators(data["creators"])
        val boundedCreators = boundCreatorsJson(creators)
        val creatorsSummary = clipUtf8(
            formatCreatorsSummary(boundedCreators.keptCreators, meta?.creatorSummary),
            MAX_CREATORS_SUMMARY_UTF8_BYTES
        )

        val rawDate = data.optString("date").ifEmpty { meta?.parsedDate?.trim().orEmpty() }
        val year = extractYear(
            meta?.parsedDate, data.optString("date"), data.optString("issueDate"), data.optString("filingDate")
        )

        val publicationTitle = clipUtf8(
            firstNonBlank(
                data.optString("publicationTitle"), data.optString("proceedingsTitle"), data.optString("bookTitle"),
                data.optString("repository"), data.optString("conferenceName"), data.optString("websiteTitle"),
                data.optString("blogTitle"), data.optString("forumTitle"), data.optString("seriesTitle"),
                data.optString("institution"), data.optString("university"), data.optString("archive")
            ),
            MAX_ITEM_PUBLICATION_TITLE_UTF8_BYTES
        )

        // DOI and citation key are derived from the untruncated extra first, then each result
        // gets its own column cap; extra is clipped separately below.
        val rawExtra = data.optRawString("extra").trim()
        val doi = clipUtf8(
            firstNonBlank(data.optString("DOI"), data.optString("doi"), extractDoiFromExtra(rawExtra)),
            MAX_ITEM_DOI_UTF8_BYTES
        )
        val citationKey = clipUtf8(
            extractCitationKey(data.optString("citationKey"), rawExtra),
            MAX_ITEM_CITATION_KEY_UTF8_BYTES
        )
        val publisher = clipUtf8(
            firstNonBlank(data.optString("publisher"), data.optString("institution"), data.optString("university")), MAX_ITEM_PUBLISHER_UTF8_BYTES
        )

        val isTrashed = data["deleted"].asTruthyFlag()

        val item = ItemEntity(
            key = key, itemType = clipUtf8(itemType, MAX_ITEM_TYPE_UTF8_BYTES), title = title,
            creatorsJson = boundedCreators.creatorsJson, creatorsSummary = creatorsSummary,
            date = clipUtf8(rawDate, MAX_ITEM_DATE_UTF8_BYTES), year = clipUtf8(year, MAX_ITEM_YEAR_UTF8_BYTES),
            publicationTitle = publicationTitle, doi = doi,
            url = clipUtf8(data.optString("url"), MAX_ITEM_URL_UTF8_BYTES),
            abstractNote = clipUtf8(data.optRawString("abstractNote").trim(), MAX_ITEM_ABSTRACT_UTF8_BYTES),
            extra = clipUtf8(rawExtra, MAX_ITEM_EXTRA_UTF8_BYTES), citationKey = citationKey,
            volume = clipUtf8(data.optString("volume"), MAX_ITEM_VOLUME_UTF8_BYTES),
            issue = clipUtf8(data.optString("issue"), MAX_ITEM_ISSUE_UTF8_BYTES),
            pages = clipUtf8(data.optString("pages"), MAX_ITEM_PAGES_UTF8_BYTES),
            publisher = publisher, dateAdded = clipUtf8(data.optString("dateAdded"), MAX_ITEM_DATE_ADDED_UTF8_BYTES),
            dateModified = clipUtf8(data.optString("dateModified").ifEmpty { data.optString("dateAdded") }, MAX_ITEM_DATE_MODIFIED_UTF8_BYTES),
            version = version, deleted = false, isTrashed = isTrashed
        )

        val collectionRefs = data.optStringList("collections")
            .map { colKey -> ItemCollectionCrossRef(itemKey = key, collectionKey = colKey) }
        val parsedTags = parseItemTags(key, data["tags"])

        return ParsedLibraryItem(item = item, collectionRefs = collectionRefs, tags = parsedTags)
    }

    internal fun parseAttachment(
        key: String,
        version: Long,
        data: JsonObject
    ): AttachmentEntity {
        val parentItemKey = parseParentKey(data["parentItem"])
        val title = data.optString("title")
        val linkMode = data.optString("linkMode")
        val explicitFilename = data.optString("filename")
        val filename = if (explicitFilename.isNotEmpty()) {
            explicitFilename
        } else if (linkMode.equals("linked_file", ignoreCase = true)) {
            extractBasenameFromPath(data.optString("path"))
        } else {
            ""
        }
        val contentType = data.optString("contentType")
        val md5 = data.optString("md5").ifEmpty { null }
        val mtime = data.optLong("mtime")

        val tagNames = parseTagDtos(data["tags"])
            .map { it.tag.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val tagsJson = if (tagNames.isEmpty()) {
            "[]"
        } else {
            json.encodeToString(ListSerializer(String.serializer()), tagNames)
        }

        val isBilingualDual = BilingualPdfDetector.isBilingualDual(filename, tagNames)

        return AttachmentEntity(
            key = key,
            parentItemKey = parentItemKey,
            title = title,
            filename = filename,
            contentType = contentType,
            linkMode = linkMode,
            md5 = md5,
            mtime = mtime,
            tagsJson = tagsJson,
            isBilingualDual = isBilingualDual,
            version = version,
            isDeleted = data["deleted"].asTruthyFlag()
        )
    }

    /**
     * @param checkCancelled Cooperative cancellation hook invoked at the documented checkpoints. It
     * must only throw [kotlinx.coroutines.CancellationException] or an [Error]; a
     * [CancellationException] propagates unchanged and is never recorded in failedParseKeys or
     * turned into a partial batch, and an [Error] propagates like the existing OutOfMemoryError
     * path. Throwing any other exception is outside this contract: top-level entry and scanner
     * checkpoints propagate it, while a checkpoint inside `parseNote` invoked from
     * `BatchAccumulator` is caught by `runCatchingRecord` and handled as a record parse failure.
     * The default empty hook keeps non-coroutine callers source compatible.
     */
    internal fun parseNote(
        key: String,
        version: Long,
        data: JsonObject,
        stripInlineBase64: (String) -> String,
        streamedNote: StreamedNoteContent? = null,
        checkCancelled: () -> Unit = {}
    ): NoteEntity {
        checkCancelled()
        val parentItemKey = parseParentKey(data["parentItem"])
        val dateAdded = data.optString("dateAdded")
        val dateModified = data.optString("dateModified").ifEmpty { dateAdded }
        val isDeleted = data["deleted"].asTruthyFlag()
        if (streamedNote != null) {
            // Branch A: oversized note already stripped/captured while streaming; skip strip,
            // plainText, title and sanitize (they were computed by NoteStreamCapture.finish).
            return NoteEntity(
                key = key,
                parentItemKey = parentItemKey,
                title = streamedNote.title,
                htmlContent = streamedNote.htmlContent,
                plainText = streamedNote.plainText,
                dateAdded = dateAdded,
                dateModified = dateModified,
                version = version,
                isDeleted = isDeleted
            )
        }
        // Branch B: identical to the legacy whole-string implementation.
        val rawHtml = data.optRawString("note")
        checkCancelled()
        // Strip inline base64 once per note: the stripped HTML feeds plainText and, for an
        // oversized raw note, the stored HTML as well (previously a huge note was scanned twice).
        val strippedHtml = stripInlineBase64(rawHtml)
        val plainText = plainTextOfNoteHtml(strippedHtml, checkCancelled)
        val title = extractNoteTitle(plainText)
        val htmlContent = sanitizeStoredNoteHtml(rawHtml, strippedHtml)

        return NoteEntity(
            key = key,
            parentItemKey = parentItemKey,
            title = title,
            htmlContent = htmlContent,
            plainText = plainText,
            dateAdded = dateAdded,
            dateModified = dateModified,
            version = version,
            isDeleted = isDeleted
        )
    }

    /**
     * Protects SQLite CursorWindow (2 MB per row on Android) against extreme multi-megabyte
     * HTML notes (including 3-byte UTF-8 CJK notes and embedded raw base64 screenshots).
     * Bounds stored HTML strictly by UTF-8 byte length ([MAX_STORED_NOTE_HTML_UTF8_BYTES],
     * 1.0 MB) so `htmlContent` + `plainText` (<= 200 KB UTF-8) never exceed 1.2 MB UTF-8 per row.
     */
    private fun sanitizeStoredNoteHtml(
        rawHtml: String,
        strippedHtml: String
    ): String {
        if (utf8ByteLength(rawHtml) <= MAX_STORED_NOTE_HTML_UTF8_BYTES) return rawHtml

        var result = if (strippedHtml.length < rawHtml.length) {
            OVERSIZED_BASE64_NOTICE_HTML + strippedHtml
        } else {
            strippedHtml
        }
        if (utf8ByteLength(result) > MAX_STORED_NOTE_HTML_UTF8_BYTES) {
            val noticeBytes = utf8ByteLength(OVERSIZED_NOTE_TRUNCATED_NOTICE_HTML)
            val budgetBytes = (MAX_STORED_NOTE_HTML_UTF8_BYTES - noticeBytes).coerceAtLeast(1)
            result = truncateToUtf8Bytes(result, budgetBytes) + OVERSIZED_NOTE_TRUNCATED_NOTICE_HTML
        }
        return result
    }

    internal fun parseAnnotation(
        key: String,
        version: Long,
        data: JsonObject
    ): AnnotationEntity? {
        val parentAttachmentKey = parseParentKey(data["parentItem"]) ?: return null
        // Keys are validated, never truncated; an oversized key or parent fails the record.
        if (utf8ByteLength(key) > MAX_TEXT_KEY_UTF8_BYTES) return null
        if (utf8ByteLength(parentAttachmentKey) > MAX_TEXT_KEY_UTF8_BYTES) return null
        val type = clipUtf8(data.optString("annotationType").ifEmpty { "highlight" }, MAX_ANNOTATION_TYPE_UTF8_BYTES)
        val text = clipUtf8(data.optRawString("annotationText").trim(), MAX_ANNOTATION_TEXT_UTF8_BYTES)
        val comment = clipUtf8(data.optRawString("annotationComment").trim(), MAX_ANNOTATION_COMMENT_UTF8_BYTES)
        val color = clipUtf8(data.optString("annotationColor"), MAX_ANNOTATION_COLOR_UTF8_BYTES)
        val pageLabel = clipUtf8(data.optString("annotationPageLabel"), MAX_ANNOTATION_PAGE_LABEL_UTF8_BYTES)
        val sortIndex = clipUtf8(data.optString("annotationSortIndex"), MAX_ANNOTATION_SORT_INDEX_UTF8_BYTES)
        val dateModified = clipUtf8(
            data.optString("dateModified").ifEmpty { data.optString("dateAdded") },
            MAX_ANNOTATION_DATE_MODIFIED_UTF8_BYTES
        )

        return AnnotationEntity(
            key = key, parentAttachmentKey = parentAttachmentKey, type = type,
            text = text, comment = comment, color = color, pageLabel = pageLabel,
            sortIndex = sortIndex, dateModified = dateModified,
            version = version, isDeleted = data["deleted"].asTruthyFlag()
        )
    }

    // -------------------------------------------------------------------------
    // Public Utility Helpers (also directly unit-testable)
    // -------------------------------------------------------------------------

    fun formatCreatorsSummary(
        creators: List<ZoteroCreatorDto>,
        metaSummary: String? = null
    ): String {
        val primary = creators.filter { it.creatorType.equals("author", ignoreCase = true) }
            .ifEmpty { creators }
        val names = primary.mapNotNull { creator ->
            firstNonBlank(
                creator.lastName.orEmpty(),
                creator.name.orEmpty(),
                creator.firstName.orEmpty()
            ).ifEmpty { null }
        }
        return when (names.size) {
            0 -> metaSummary?.trim().orEmpty()
            1 -> names[0]
            2 -> "${names[0]} and ${names[1]}"
            else -> "${names[0]} et al."
        }
    }

    fun extractYear(vararg candidates: String?): String {
        for (candidate in candidates) {
            if (candidate.isNullOrBlank()) continue
            val match = YEAR_REGEX.find(candidate)
            if (match != null) return match.groupValues[1]
        }
        return ""
    }

    fun extractCitationKey(dataCitationKey: String?, extra: String?): String {
        val direct = dataCitationKey?.trim().orEmpty()
        if (direct.isNotEmpty()) return direct
        if (extra.isNullOrBlank()) return ""
        for (line in extra.lineSequence()) {
            val match = CITATION_KEY_EXTRA_REGEX.find(line.trim())
            if (match != null) {
                val value = match.groupValues[1].trim()
                if (value.isNotEmpty()) return value
            }
        }
        return ""
    }

    /**
     * Converts Zotero HTML note markup into clean, readable multi-line plain text
     * suitable for FTS4 indexing and note previews.
     *
     * Scans at most [MAX_HTML_SCAN_FOR_PLAIN_TEXT_CHARS] UTF-16 code units in one linear pass with a
     * single-pass HTML scanner (no backtracking regex): closed script/style elements, comments and
     * declarations are skipped; unclosed script/style/comments are skipped to the scan end; an
     * unclosed tag (or unterminated quote) keeps the remainder as literal text; a bare `<` stays
     * literal; `<br>`/`<hr>`, block open/close tags become newlines and `</td>`/`</th>` a space.
     * Entities are decoded once after tag removal. The result is truncated on a code-point boundary
     * to [MAX_NOTE_PLAIN_TEXT_UTF8_BYTES] (200,000) UTF-8 bytes to bound SQLite CursorWindow rows.
     */
    fun htmlToPlainText(html: String): String =
        plainTextOfNoteHtml(stripInlineBase64DataUris(html))

    /**
     * [htmlToPlainText] for HTML whose inline base64 was already stripped.
     *
     * @param checkCancelled Cooperative cancellation hook invoked at the documented checkpoints. It
     * must only throw [kotlinx.coroutines.CancellationException] or an [Error]; a
     * [CancellationException] propagates unchanged and is never recorded in failedParseKeys or
     * turned into a partial batch, and an [Error] propagates like the existing OutOfMemoryError
     * path. Throwing any other exception is outside this contract: top-level entry and scanner
     * checkpoints propagate it, while a checkpoint inside `parseNote` invoked from
     * `BatchAccumulator` is caught by `runCatchingRecord` and handled as a record parse failure.
     * The default empty hook keeps non-coroutine callers source compatible.
     */
    internal fun plainTextOfNoteHtml(
        strippedHtml: CharSequence,
        checkCancelled: () -> Unit = {}
    ): String {
        checkCancelled()
        val end = minOf(strippedHtml.length, MAX_HTML_SCAN_FOR_PLAIN_TEXT_CHARS)
        val scanner = NoteHtmlPlainTextScanner(strippedHtml, end, checkCancelled)
        var text = scanner.scan()
        text = decodeHtmlEntities(text)
        text = text.replace("\r\n", "\n").replace('\r', '\n')

        val cleaned = text.lineSequence()
            .map { line -> HORIZONTAL_WHITESPACE_REGEX.replace(line, " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")

        return if (utf8ByteLength(cleaned) > MAX_NOTE_PLAIN_TEXT_UTF8_BYTES) {
            truncateToUtf8Bytes(cleaned, MAX_NOTE_PLAIN_TEXT_UTF8_BYTES)
        } else {
            cleaned
        }
    }

    /**
     * Computes exact UTF-8 encoded byte length in O(n) without allocating a ByteArray.
     */
    internal fun utf8ByteLength(text: String): Int {
        var bytes = 0
        var i = 0
        val len = text.length
        while (i < len) {
            val codePoint = text.codePointAt(i)
            bytes += when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            i += Character.charCount(codePoint)
        }
        return bytes
    }

    /**
     * Truncates [text] so its UTF-8 encoding is strictly `<= maxBytes` without splitting
     * any multi-byte UTF-8 sequence or UTF-16 surrogate pair.
     */
    internal fun truncateToUtf8Bytes(text: String, maxBytes: Int): String {
        if (maxBytes <= 0 || text.isEmpty()) return ""
        var usedBytes = 0
        var i = 0
        val len = text.length
        while (i < len) {
            val codePoint = text.codePointAt(i)
            val charCount = Character.charCount(codePoint)
            val cpBytes = when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            if (usedBytes + cpBytes > maxBytes) {
                return text.substring(0, i)
            }
            usedBytes += cpBytes
            i += charCount
        }
        return text
    }

    /** Returns [text] unchanged (same reference) if its UTF-8 encoding fits in [maxBytes]; else
     *  truncates on a code-point boundary. Pure truncation: no marker, no U+FFFD. */
    internal fun clipUtf8(text: String, maxBytes: Int): String =
        if (utf8ByteLength(text) <= maxBytes) text else truncateToUtf8Bytes(text, maxBytes)

    /** Result of bounding `items.creatorsJson`: valid JSON array, its exact [keptCreators], and
     *  [truncated] (true only when the full list exceeded [MAX_CREATORS_JSON_UTF8_BYTES]). */
    internal data class BoundedCreatorsJson(
        val creatorsJson: String,
        val keptCreators: List<ZoteroCreatorDto>,
        val truncated: Boolean
    )

    /** Keeps `creatorsJson` a valid JSON array <= [MAX_CREATORS_JSON_UTF8_BYTES] UTF-8 bytes by
     *  keeping a prefix of whole [ZoteroCreatorDto] objects re-serialized with the same [json]
     *  encoder (never slicing JSON text). In the overflow path each kept creator's string fields
     *  are first clipped to [MAX_CREATOR_FIELD_UTF8_BYTES] so the first creator always fits. */
    internal fun boundCreatorsJson(creators: List<ZoteroCreatorDto>): BoundedCreatorsJson {
        if (creators.isEmpty()) return BoundedCreatorsJson("[]", emptyList(), truncated = false)
        val full = json.encodeToString(ListSerializer(ZoteroCreatorDto.serializer()), creators)
        if (utf8ByteLength(full) <= MAX_CREATORS_JSON_UTF8_BYTES) {
            return BoundedCreatorsJson(full, creators, truncated = false)
        }
        val kept = ArrayList<ZoteroCreatorDto>(minOf(creators.size, 64))
        val out = StringBuilder("[")
        var usedBytes = 1 // opening '['
        for (creator in creators) {
            val bounded = creator.withBoundedFields()
            val encoded = json.encodeToString(ZoteroCreatorDto.serializer(), bounded)
            val encodedBytes = utf8ByteLength(encoded)
            val separatorBytes = if (kept.isEmpty()) 0 else 1 // ','
            // +1 reserves the closing ']' so the final array never exceeds the column cap.
            if (usedBytes + separatorBytes + encodedBytes + 1 > MAX_CREATORS_JSON_UTF8_BYTES) break
            if (kept.isNotEmpty()) out.append(',')
            out.append(encoded)
            usedBytes += separatorBytes + encodedBytes
            kept.add(bounded)
        }
        out.append(']')
        if (kept.isEmpty()) return BoundedCreatorsJson("[]", emptyList(), truncated = true)
        return BoundedCreatorsJson(out.toString(), kept, truncated = true)
    }

    private fun ZoteroCreatorDto.withBoundedFields(): ZoteroCreatorDto = ZoteroCreatorDto(
        creatorType = clipUtf8(creatorType, MAX_CREATOR_FIELD_UTF8_BYTES),
        firstName = firstName?.let { clipUtf8(it, MAX_CREATOR_FIELD_UTF8_BYTES) },
        lastName = lastName?.let { clipUtf8(it, MAX_CREATOR_FIELD_UTF8_BYTES) },
        name = name?.let { clipUtf8(it, MAX_CREATOR_FIELD_UTF8_BYTES) }
    )

    /**
     * Bounded linear scanner that strips inline `data:<mime>;base64,<payload>` URIs (payload length
     * >= 64 chars, marker start strictly before searchFrom + [MAX_DATA_URI_HEADER_CHARS]) with no
     * regex and no unbounded backward search. Returns the original [input] reference when nothing was
     * stripped; otherwise a new String. [stripInlineBase64DataUrisCore] is the single CharSequence
     * implementation (length/charAt only) used by tests and streaming callers.
     */
    internal fun stripInlineBase64DataUris(input: String): String =
        stripInlineBase64DataUrisCore(input) ?: input

    /**
     * Single CharSequence implementation of [stripInlineBase64DataUris]; returns null when nothing
     * was stripped (the String wrapper then returns the original reference). Reads only via
     * `length`/`input[index]` (no `toString`/`subSequence` on the input) and calls [checkCancelled]
     * once at entry and after every [SCAN_CHECKPOINT_INTERVAL_CHARS] character reads; the output is
     * built only with `StringBuilder.append(Char)`.
     *
     * @param checkCancelled Cooperative cancellation hook invoked at the documented checkpoints. It
     * must only throw [kotlinx.coroutines.CancellationException] or an [Error]; a
     * [CancellationException] propagates unchanged and is never recorded in failedParseKeys or
     * turned into a partial batch, and an [Error] propagates like the existing OutOfMemoryError
     * path. Throwing any other exception is outside this contract: top-level entry and scanner
     * checkpoints propagate it, while a checkpoint inside `parseNote` invoked from
     * `BatchAccumulator` is caught by `runCatchingRecord` and handled as a record parse failure.
     * The default empty hook keeps non-coroutine callers source compatible.
     */
    internal fun stripInlineBase64DataUrisCore(
        input: CharSequence,
        checkCancelled: () -> Unit = {}
    ): String? {
        checkCancelled()
        val len = input.length
        if (len < MIN_INLINE_BASE64_STRIP_LENGTH + 13) return null

        var steps = 0
        val out = StringBuilder(minOf(len, 65_536))
        // The only input read entry point: read first, then count the step, so a checkpoint at
        // steps % SCAN_CHECKPOINT_INTERVAL_CHARS == 0 observes cs.gets == steps. For any normal
        // completion: calls == 1 + cs.gets / 8192 and the k-th callback (k >= 2) sees
        // cs.gets == (k - 1) * 8192; adjacent callbacks are exactly 8192 accesses apart.
        fun readAt(index: Int): Char {
            val ch = input[index]
            steps++
            if (steps % SCAN_CHECKPOINT_INTERVAL_CHARS == 0) checkCancelled()
            return ch
        }
        fun findDataPrefix(from: Int): Int {
            if (from < 0) return -1
            val lastStart = len - DATA_PREFIX_LENGTH
            var p = from
            while (p <= lastStart) {
                var matched = 0
                while (matched < DATA_PREFIX_LENGTH) {
                    val ch = readAt(p + matched)
                    if (!ch.equals(DATA_PREFIX[matched], ignoreCase = true)) break
                    matched++
                }
                if (matched == DATA_PREFIX_LENGTH) return p
                p++
            }
            return -1
        }
        fun matchBase64MarkerAt(start: Int): Boolean {
            if (start + BASE64_MARKER_LENGTH > len) return false
            for (k in 0 until BASE64_MARKER_LENGTH) {
                val ch = readAt(start + k)
                if (!ch.equals(BASE64_MARKER[k], ignoreCase = true)) return false
            }
            return true
        }
        fun appendInputRange(from: Int, to: Int) {
            var k = from
            while (k < to) {
                out.append(readAt(k))
                k++
            }
        }

        val firstHit = findDataPrefix(0)
        if (firstHit < 0) return null

        var cursor = 0
        var searchFrom = firstHit
        while (searchFrom >= 0 && searchFrom < len) {
            val headerEndLimit = minOf(len, searchFrom + MAX_DATA_URI_HEADER_CHARS)
            var base64Marker = -1
            var p = searchFrom + DATA_PREFIX_LENGTH
            while (p < headerEndLimit) {
                val c = readAt(p)
                if (isDataUriHeaderBreakChar(c)) break
                if (c == ';' && matchBase64MarkerAt(p)) {
                    base64Marker = p
                    break
                }
                p++
            }
            if (base64Marker < 0) {
                searchFrom = findDataPrefix(searchFrom + DATA_PREFIX_LENGTH)
                continue
            }
            val payloadStart = base64Marker + BASE64_MARKER_LENGTH
            var payloadEnd = payloadStart
            while (payloadEnd < len) {
                val ch = readAt(payloadEnd)
                if (!isBase64PayloadChar(ch)) break
                payloadEnd++
            }
            if (payloadEnd - payloadStart >= MIN_INLINE_BASE64_STRIP_LENGTH) {
                appendInputRange(cursor, searchFrom)
                cursor = payloadEnd
            }
            searchFrom = findDataPrefix(payloadEnd)
        }
        if (cursor == 0) return null
        if (cursor < len) appendInputRange(cursor, len)
        return out.toString()
    }

    internal fun hasDataUriHeaderBreak(input: String, start: Int, end: Int): Boolean {
        for (i in start until end) {
            if (isDataUriHeaderBreakChar(input[i])) return true
        }
        return false
    }

    internal fun isDataUriHeaderBreakChar(ch: Char): Boolean =
        ch == '"' || ch == '\'' || ch == '>' || ch == '<' || ch.isWhitespace()

    internal fun isBase64PayloadChar(ch: Char): Boolean =
        (ch in 'A'..'Z') ||
            (ch in 'a'..'z') ||
            (ch in '0'..'9') ||
            ch == '+' ||
            ch == '/' ||
            ch == '=' ||
            ch == '-' ||
            ch == '_' ||
            ch == '\n' ||
            ch == '\r'

    /**
     * Extracts the first meaningful non-blank line of [plainText] as a note title.
     */
    fun extractNoteTitle(
        plainText: String,
        maxLength: Int = DEFAULT_NOTE_TITLE_MAX_LEN
    ): String {
        if (plainText.isBlank()) return ""
        val lines = plainText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) return ""

        val candidate = lines.firstOrNull { line -> line.any { it.isLetterOrDigit() } }
            ?: lines.first()
        if (maxLength <= 1 || candidate.length <= maxLength) return candidate
        return candidate.take(maxLength - 1).trimEnd() + "…"
    }

    // -------------------------------------------------------------------------
    // Internal Parsing Helpers
    // -------------------------------------------------------------------------

    internal fun parseCreators(
        element: JsonElement?,
        decode: (JsonElement) -> ZoteroCreatorDto = {
            ZoteroJsonParser.json.decodeFromJsonElement(ZoteroCreatorDto.serializer(), it)
        }
    ): List<ZoteroCreatorDto> {
        val array = element as? JsonArray ?: return emptyList()
        val result = ArrayList<ZoteroCreatorDto>(array.size)
        for (entry in array) {
            val dto = runCatchingRecord { decode(entry) } ?: continue
            val hasName = !dto.lastName.isNullOrBlank() ||
                !dto.firstName.isNullOrBlank() ||
                !dto.name.isNullOrBlank()
            if (hasName) {
                result.add(dto)
            }
        }
        return result
    }

    internal fun parseTagDtos(
        element: JsonElement?,
        decode: (JsonElement) -> ZoteroTagDto = {
            ZoteroJsonParser.json.decodeFromJsonElement(ZoteroTagDto.serializer(), it)
        }
    ): List<ZoteroTagDto> {
        val array = element as? JsonArray ?: return emptyList()
        val result = ArrayList<ZoteroTagDto>(array.size)
        for (entry in array) {
            when (entry) {
                is JsonObject -> {
                    val dto = runCatchingRecord { decode(entry) }
                    if (dto != null && dto.tag.isNotBlank()) {
                        result.add(dto)
                    }
                }
                is JsonPrimitive -> {
                    if (entry !is JsonNull) {
                        val raw = entry.contentOrNull?.trim().orEmpty()
                        if (raw.isNotEmpty()) {
                            result.add(ZoteroTagDto(tag = raw, type = null))
                        }
                    }
                }
                else -> Unit
            }
        }
        return result
    }

    private fun parseItemTags(itemKey: String, element: JsonElement?): List<ItemTagEntity> {
        val dtos = parseTagDtos(element)
        if (dtos.isEmpty()) return emptyList()
        val merged = LinkedHashMap<String, Boolean>(dtos.size)
        for (dto in dtos) {
            val tagName = dto.tag.trim()
            if (tagName.isEmpty()) continue
            val isAutomatic = dto.type == 1
            val existing = merged[tagName]
            // Manual tag (isAutomatic == false) takes precedence over automatic tag if duplicated.
            merged[tagName] = if (existing == null) isAutomatic else (existing && isAutomatic)
        }
        return merged.map { (tag, isAutomatic) ->
            ItemTagEntity(itemKey = itemKey, tag = tag, isAutomatic = isAutomatic)
        }
    }

    private fun extractDoiFromExtra(extra: String): String {
        if (extra.isBlank()) return ""
        for (line in extra.lineSequence()) {
            val match = DOI_EXTRA_REGEX.find(line.trim())
            if (match != null) {
                val value = match.groupValues[1].trim()
                if (value.isNotEmpty()) return value
            }
        }
        return ""
    }

    private fun extractBasenameFromPath(path: String): String {
        if (path.isBlank()) return ""
        val withoutPrefix = path.removePrefix("attachments:")
        return withoutPrefix.substringAfterLast('/').substringAfterLast('\\').trim()
    }

    /**
     * Parses Zotero's polymorphic parent reference (`false`, `null`, `""`, or `"KEY12345"`).
     */
    private fun parseParentKey(element: JsonElement?): String? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.contentOrNull?.trim()?.ifEmpty { null }
    }

    private fun decodeHtmlEntities(input: String): String {
        if (!input.contains('&')) return input
        return HTML_ENTITY_REGEX.replace(input) { match ->
            val hexGroup = match.groupValues[1]
            val decGroup = match.groupValues[2]
            val nameGroup = match.groupValues[3]
            when {
                hexGroup.isNotEmpty() -> {
                    val codePoint = hexGroup.toIntOrNull(16)
                    if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                        String(Character.toChars(codePoint))
                    } else {
                        match.value
                    }
                }
                decGroup.isNotEmpty() -> {
                    val codePoint = decGroup.toIntOrNull(10)
                    if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                        String(Character.toChars(codePoint))
                    } else {
                        match.value
                    }
                }
                nameGroup.isNotEmpty() -> {
                    NAMED_HTML_ENTITIES[nameGroup]
                        ?: NAMED_HTML_ENTITIES[nameGroup.lowercase()]
                        ?: match.value
                }
                else -> match.value
            }
        }
    }

    private fun firstNonBlank(vararg values: String): String {
        for (value in values) {
            val trimmed = value.trim()
            if (trimmed.isNotEmpty()) return trimmed
        }
        return ""
    }

    private fun JsonElement?.asTruthyFlag(): Boolean {
        val primitive = this as? JsonPrimitive ?: return false
        if (primitive is JsonNull) return false
        primitive.booleanOrNull?.let { return it }
        primitive.intOrNull?.let { return it != 0 }
        val text = primitive.contentOrNull?.trim() ?: return false
        return text.equals("true", ignoreCase = true) || text == "1"
    }


    private fun JsonObject.optRawString(key: String): String {
        val primitive = this[key] as? JsonPrimitive ?: return ""
        if (primitive is JsonNull) return ""
        if (!primitive.isString && primitive.booleanOrNull == false) return ""
        return primitive.contentOrNull.orEmpty()
    }


    private fun JsonObject.optStringList(key: String): List<String> {
        val array = this[key] as? JsonArray ?: return emptyList()
        val result = LinkedHashSet<String>(array.size)
        for (element in array) {
            val primitive = element as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            val value = primitive.contentOrNull?.trim().orEmpty()
            if (value.isNotEmpty()) result.add(value)
        }
        return result.toList()
    }
}

private fun JsonObject.optString(key: String): String {
    val primitive = this[key] as? JsonPrimitive ?: return ""
    if (primitive is JsonNull) return ""
    if (!primitive.isString && primitive.booleanOrNull == false) return ""
    return primitive.contentOrNull?.trim().orEmpty()
}

private fun JsonObject.optLong(key: String): Long? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    return primitive.longOrNull ?: primitive.contentOrNull?.trim()?.toLongOrNull()
}

/**
 * Injectable seams for the five per-record decode/parse points of a batch. Defaults call the
 * production parsers via [ZoteroJsonParser]; tests can override any seam to inject failures.
 * [decodeMeta] may return null, which means "no meta" (not a parse failure).
 */
internal class ZoteroItemRecordSeams(
    val decodeEnvelope: (JsonElement) -> ZoteroItemEnvelopeDto = {
        ZoteroJsonParser.json.decodeFromJsonElement(ZoteroItemEnvelopeDto.serializer(), it)
    },
    val decodeMeta: (JsonObject) -> ZoteroItemMetaDto? = {
        ZoteroJsonParser.json.decodeFromJsonElement(ZoteroItemMetaDto.serializer(), it)
    },
    val parseAttachment: (String, Long, JsonObject) -> AttachmentEntity =
        ZoteroJsonParser::parseAttachment,
    val parseAnnotation: (String, Long, JsonObject) -> AnnotationEntity? =
        ZoteroJsonParser::parseAnnotation,
    val parseLibraryItem: (String, Long, String, ZoteroItemMetaDto?, JsonObject) -> ParsedLibraryItem =
        ZoteroJsonParser::parseLibraryItem
)

/**
 * Accumulates one batch from decoded elements (whole-tree and streaming paths share this state
 * machine). Every legacy catching block here uses [runCatchingRecord] so OOM, cancellation and
 * both size-bound exceptions propagate instead of turning into silent parse failures.
 *
 * All `stripInlineBase64` lambdas passed through `parseItemsBatch`/`BatchAccumulator` must let
 * `CancellationException` and `Error` through unchanged.
 *
 * @param checkCancelled Cooperative cancellation hook invoked at the documented checkpoints. It
 * must only throw [kotlinx.coroutines.CancellationException] or an [Error]; a
 * [CancellationException] propagates unchanged and is never recorded in failedParseKeys or
 * turned into a partial batch, and an [Error] propagates like the existing OutOfMemoryError
 * path. Throwing any other exception is outside this contract: top-level entry and scanner
 * checkpoints propagate it, while a checkpoint inside `parseNote` invoked from
 * `BatchAccumulator` is caught by `runCatchingRecord` and handled as a record parse failure.
 * The default empty hook keeps non-coroutine callers source compatible.
 */
internal class BatchAccumulator(
    private val stripInlineBase64: (String) -> String,
    private val seams: ZoteroItemRecordSeams = ZoteroItemRecordSeams(),
    private val checkCancelled: () -> Unit = {}
) {
    private val items = mutableListOf<ItemEntity>()
    private val itemKeysForRelations = LinkedHashSet<String>()
    private val collectionRefs = LinkedHashSet<ItemCollectionCrossRef>()
    private val tags = mutableListOf<ItemTagEntity>()
    private val attachments = mutableListOf<AttachmentEntity>()
    private val notes = mutableListOf<NoteEntity>()
    private val annotations = mutableListOf<AnnotationEntity>()
    private val failedParseKeys = mutableListOf<String>()
    private val failedParseVersions = mutableMapOf<String, Long>()
    private var failedParseMinVersion = Long.MAX_VALUE
    private var maxVersion = 0L
    private var unidentifiedParseFailures = 0
    private var rawCount = 0

    private fun markParseFailure(key: String, version: Long) {
        failedParseKeys.add(key)
        if (version > 0L) {
            failedParseVersions[key] = version
            failedParseMinVersion = minOf(failedParseMinVersion, version)
        }
    }

    fun addElement(element: JsonElement, streamedNote: StreamedNoteContent? = null) {
        checkCancelled()
        rawCount++
        val envelope = runCatchingRecord { seams.decodeEnvelope(element) }
        // Fall back to the raw object so a partially malformed `data` block still yields
        // the identity needed to retry (or quarantine) the exact record.
        val rawObject = element as? JsonObject
        val rawData = rawObject?.get("data") as? JsonObject
        val key = envelope?.key?.trim()?.ifEmpty { null }
            ?: envelope?.data?.optString("key")?.ifEmpty { null }
            ?: rawObject?.optString("key")?.ifEmpty { null }
            ?: rawData?.optString("key")?.ifEmpty { null }
        val version = (
            envelope?.version
                ?: envelope?.data?.optLong("version")
                ?: rawObject?.optLong("version")
                ?: rawData?.optLong("version")
                ?: 0L
            ).coerceAtLeast(0L)
        if (version > maxVersion) maxVersion = version

        val data = envelope?.data ?: rawData
        if (key == null || data == null) {
            if (key != null && version > 0L) {
                // The record can be named and re-fetched, but not decoded yet.
                markParseFailure(key, version)
            } else {
                // Records whose envelope/key/version cannot be identified at all are never
                // silently dropped: the batch reports the count so the sync engine can hold its
                // checkpoint below this chunk and, after repeated failures, quarantine the range.
                unidentifiedParseFailures++
            }
            return
        }

        val itemType = data.optString("itemType")
        if (itemType.isEmpty()) {
            // A keyed record that cannot be classified must still hold the checkpoint.
            markParseFailure(key, version)
            return
        }

        // Zotero PHP backend frequently serializes empty `meta` as `[]` instead of `{}` or `null`.
        val meta = (envelope?.meta as? JsonObject)?.let { metaObj ->
            runCatchingRecord { seams.decodeMeta(metaObj) }
        }

        when (itemType.lowercase()) {
            "attachment" -> {
                val parsed = runCatchingRecord { seams.parseAttachment(key, version, data) }
                if (parsed != null) attachments.add(parsed) else markParseFailure(key, version)
            }
            "note" -> {
                val parsed = runCatchingRecord {
                    ZoteroJsonParser.parseNote(key, version, data, stripInlineBase64, streamedNote, checkCancelled)
                }
                if (parsed != null) notes.add(parsed) else markParseFailure(key, version)
            }
            "annotation" -> {
                val parsed = runCatchingRecord { seams.parseAnnotation(key, version, data) }
                if (parsed != null) annotations.add(parsed) else markParseFailure(key, version)
            }
            else -> {
                val parsed = runCatchingRecord {
                    seams.parseLibraryItem(key, version, itemType, meta, data)
                }
                if (parsed == null) {
                    markParseFailure(key, version)
                } else {
                    items.add(parsed.item)
                    itemKeysForRelations.add(parsed.item.key)
                    collectionRefs.addAll(parsed.collectionRefs)
                    tags.addAll(parsed.tags)
                }
            }
        }
    }

    fun build(): ParsedItemsBatch = ParsedItemsBatch(
        items = items,
        itemKeysForRelations = itemKeysForRelations.toList(),
        collectionRefs = collectionRefs.toList(),
        tags = tags,
        attachments = attachments,
        notes = notes,
        annotations = annotations,
        maxVersion = maxVersion,
        rawCount = rawCount,
        failedParseKeys = failedParseKeys,
        failedParseVersions = failedParseVersions.toMap(),
        failedParseMinVersion = if (failedParseMinVersion == Long.MAX_VALUE) 0L else failedParseMinVersion,
        unidentifiedParseFailureCount = unidentifiedParseFailures
    )
}

/**
 * Isolation helper: fatal (`Error`, `CancellationException`) and size-bound failures are rethrown
 * unchanged so callers can cancel, split the range, or route OutOfMemoryError to the existing sync
 * error path; any other throwable yields null so the record is reported as a parse failure.
 */
internal inline fun <T> runCatchingRecord(block: () -> T): T? =
    try {
        block()
    } catch (e: Error) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: ResponseTooLargeException) {
        throw e
    } catch (e: RecordTooLargeException) {
        throw e
    } catch (t: Throwable) {
        null
    }

private enum class TagReplacement { NONE, NEWLINE, SPACE }

/**
 * Single-pass linear scanner behind [ZoteroJsonParser.plainTextOfNoteHtml].
 *
 * Every input read goes through [readAt], which reads the character first, then counts the step
 * and calls the cooperative cancellation hook once per
 * [ZoteroJsonParser.SCAN_CHECKPOINT_INTERVAL_CHARS] steps; look-ahead, classification, whitespace
 * and literal re-reads all go through it, so the checkpoint formula is exact.
 */
private class NoteHtmlPlainTextScanner(
    private val input: CharSequence,
    private val end: Int,
    private val checkCancelled: () -> Unit
) {
    private val out = StringBuilder(minOf(end, 65_536))
    private var i = 0
    private var steps = 0

    /**
     * The only input read entry point (access-step-driven checkpoints): read first, then count
     * the step, matching CountingCharSequence.get's gets++ order; once every
     * [ZoteroJsonParser.SCAN_CHECKPOINT_INTERVAL_CHARS] steps call [checkCancelled]. All
     * look-ahead/classification/whitespace/literal re-reads must go through this function or the
     * exact `calls == 1 + cs.gets / 8192` formula breaks.
     */
    private fun readAt(index: Int): Char {
        val ch = input[index]
        steps++
        if (steps % ZoteroJsonParser.SCAN_CHECKPOINT_INTERVAL_CHARS == 0) checkCancelled()
        return ch
    }

    fun scan(): String {
        while (i < end) {
            val ch = readAt(i)
            if (ch != '<') {
                out.append(ch)
                i++
                continue
            }
            scanMarkup()
        }
        return out.toString()
    }

    private fun scanMarkup() {
        if (i + 1 >= end) {
            out.append('<')
            i++
            return
        }
        when (val c1 = readAt(i + 1)) {
            '!' -> {
                if (i + 3 < end && readAt(i + 2) == '-' && readAt(i + 3) == '-') {
                    i = skipComment(i)
                } else {
                    val gt = findFirstGt(start = i + 2, quoteAware = false)
                    if (gt < 0) appendLiteralToEnd(i) else i = gt + 1
                }
            }
            '?' -> {
                val gt = findFirstGt(start = i + 2, quoteAware = false)
                if (gt < 0) appendLiteralToEnd(i) else i = gt + 1
            }
            '/' -> {
                if (i + 2 < end && isAsciiLetter(readAt(i + 2))) {
                    val gt = findFirstGt(start = i + 1, quoteAware = true)
                    if (gt < 0) {
                        appendLiteralToEnd(i)
                    } else {
                        when (classifyEndTag(i, gt)) {
                            TagReplacement.NEWLINE -> out.append('\n')
                            TagReplacement.SPACE -> out.append(' ')
                            TagReplacement.NONE -> Unit
                        }
                        i = gt + 1
                    }
                } else {
                    out.append('<')
                    i++
                }
            }
            else -> {
                if (isAsciiLetter(c1)) {
                    val rawName = rawTextElementNameAt(i)
                    val gt = findFirstGt(start = i + 1, quoteAware = true)
                    if (gt < 0) {
                        appendLiteralToEnd(i)
                    } else if (rawName != null) {
                        val closeAfter = findRawTextClose(start = gt + 1, name = rawName)
                        i = if (closeAfter < 0) end else closeAfter
                    } else {
                        when (classifyStartTag(i, gt)) {
                            TagReplacement.NEWLINE -> out.append('\n')
                            TagReplacement.SPACE -> out.append(' ')
                            TagReplacement.NONE -> Unit
                        }
                        i = gt + 1
                    }
                } else {
                    out.append('<')
                    i++
                }
            }
        }
    }

    /** quoteAware=false: first '>' (declarations); true: '>' inside matched quotes does not close. */
    private fun findFirstGt(start: Int, quoteAware: Boolean): Int {
        var p = start
        var quote = '\u0000'
        while (p < end) {
            val c = readAt(p)
            if (!quoteAware) {
                if (c == '>') return p
            } else if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
            } else if (c == '\'' || c == '"') {
                quote = c
            } else if (c == '>') {
                return p
            }
            p++
        }
        return -1
    }

    /** `<!-->` and `<!--->` close immediately; otherwise look for `-->` or `--!>`; else skip to end. */
    private fun skipComment(start: Int): Int {
        var p = start + 4
        if (p < end) {
            if (readAt(p) == '>') return p + 1
            if (readAt(p) == '-' && p + 1 < end && readAt(p + 1) == '>') {
                return p + 2
            }
        }
        while (p < end) {
            if (readAt(p) == '-' && p + 1 < end && readAt(p + 1) == '-') {
                val c2 = if (p + 2 < end) readAt(p + 2) else '\u0000'
                if (c2 == '>') return p + 3
                if (c2 == '!' && p + 3 < end && readAt(p + 3) == '>') return p + 4
            }
            p++
        }
        return end
    }

    /** Raw-text elements are only script/style; the character after the name must be '>', '/' or Java whitespace. */
    private fun rawTextElementNameAt(start: Int): String? {
        for (name in RAW_TEXT_ELEMENT_NAMES) {
            val boundary = start + 1 + name.length
            if (boundary < end &&
                matchesAsciiIgnoreCase(start + 1, name) &&
                isRawTextNameBoundary(readAt(boundary))
            ) return name
        }
        return null
    }

    /** Finds `</name` + Java whitespace* + `>`; returns the index after '>' or -1 when unclosed. */
    private fun findRawTextClose(start: Int, name: String): Int {
        var p = start
        while (p < end) {
            if (readAt(p) == '<' && p + 1 < end && readAt(p + 1) == '/') {
                val nameStart = p + 2
                if (matchesAsciiIgnoreCase(nameStart, name)) {
                    var q = nameStart + name.length
                    while (q < end && isJavaRegexSpace(readAt(q))) q++
                    if (q < end && readAt(q) == '>') return q + 1
                }
            }
            p++
        }
        return -1
    }

    /** Literal branch for an unclosed tag/declaration: emit [start, end) as literal text and stop scanning. */
    private fun appendLiteralToEnd(start: Int) {
        var p = start
        while (p < end) {
            out.append(readAt(p))
            p++
        }
        i = end
    }

    /** Priority: br/hr shape -> newline; block open -> newline; anything else -> nothing. */
    private fun classifyStartTag(start: Int, gt: Int): TagReplacement = when {
        isBrOrHrShape(start, gt) -> TagReplacement.NEWLINE
        isBlockOpenTag(start, gt) -> TagReplacement.NEWLINE
        else -> TagReplacement.NONE
    }

    /** Exact block close -> newline; exact `</td>`/`</th>` -> space; anything else -> nothing. */
    private fun classifyEndTag(start: Int, gt: Int): TagReplacement {
        val nameStart = start + 2
        if (nameStart >= gt) return TagReplacement.NONE
        val first = asciiLower(readAt(nameStart))
        for (keyword in blockKeywordsFor(first)) {
            if (matchesExactKeyword(nameStart, gt, keyword)) return TagReplacement.NEWLINE
        }
        if (gt == nameStart + 2 && first == 't') {
            val second = asciiLower(readAt(nameStart + 1))
            if (second == 'd' || second == 'h') return TagReplacement.SPACE
        }
        return TagReplacement.NONE
    }

    /** ASCII-only case-insensitive compare; every character read goes through [readAt]. */
    private fun matchesAsciiIgnoreCase(start: Int, keyword: String, limit: Int = end): Boolean {
        if (start + keyword.length > limit) return false
        for (k in keyword.indices) if (asciiLower(readAt(start + k)) != keyword[k]) return false
        return true
    }

    private fun matchesExactKeyword(nameStart: Int, gt: Int, keyword: String): Boolean {
        if (nameStart + keyword.length != gt) return false
        for (k in keyword.indices) if (asciiLower(readAt(nameStart + k)) != keyword[k]) return false
        return true
    }

    // D6 `\b` replication: boundary = start + 1 + keyword.length; the keyword must end at or
    // before '>', and a following character (before '>') must not be an ASCII word char.
    private fun isBlockOpenTag(start: Int, gt: Int): Boolean {
        val first = asciiLower(readAt(start + 1))
        for (keyword in blockKeywordsFor(first)) {
            val boundary = start + 1 + keyword.length
            if (boundary > gt) continue
            if (!matchesAsciiIgnoreCase(start + 1, keyword, limit = gt)) continue
            if (boundary == gt || !isAsciiWordChar(readAt(boundary))) return true
        }
        return false
    }

    // Equivalent to the legacy `(?i)<(?:br|hr)\s*/?>` shape (case-insensitive).
    private fun isBrOrHrShape(start: Int, gt: Int): Boolean {
        val first = asciiLower(readAt(start + 1))
        val second = asciiLower(readAt(start + 2))
        val isBr = first == 'b' && second == 'r'
        val isHr = first == 'h' && second == 'r'
        if (!isBr && !isHr) return false
        var p = start + 3
        while (p < gt && isJavaRegexSpace(readAt(p))) p++
        if (p < gt && readAt(p) == '/') p++
        return p == gt
    }
}

private fun isAsciiLetter(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'
private fun isAsciiWordChar(c: Char): Boolean = isAsciiLetter(c) || c in '0'..'9' || c == '_'
private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') (c + 32) else c

/** Java regex `\s` set: space, \t, \n, \r, U+000B, \f; excludes Unicode whitespace such as NBSP. */
private fun isJavaRegexSpace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C'

private fun isRawTextNameBoundary(c: Char): Boolean = c == '>' || c == '/' || isJavaRegexSpace(c)

private fun blockKeywordsFor(first: Char): Array<String> = when (first) {
    'p' -> arrayOf("pre", "p")
    'd' -> arrayOf("div")
    'h' -> arrayOf("header", "h1", "h2", "h3", "h4", "h5", "h6")
    'l' -> arrayOf("li")
    't' -> arrayOf("table", "tr")
    'b' -> arrayOf("blockquote")
    's' -> arrayOf("section")
    'a' -> arrayOf("article")
    'f' -> arrayOf("footer")
    'u' -> arrayOf("ul")
    'o' -> arrayOf("ol")
    else -> EMPTY_KEYWORDS
}

private val RAW_TEXT_ELEMENT_NAMES = arrayOf("script", "style")
private val EMPTY_KEYWORDS = emptyArray<String>()
