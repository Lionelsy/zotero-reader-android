package io.github.lionelsy.zoteroreader.domain.translation

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.domain.BilingualPdfDetector
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Which evidence identified a PDF as a translation. */
enum class TranslationEvidence { MANUAL_PAIR, BABELDOC_TAG, FILENAME_MARKER }

/** Layout of a translated PDF: single-column monolingual, dual-language, or not encoded in the name. */
enum class TranslationFormat { MONO, DUAL, UNSPECIFIED }

/** User-selectable format preference when one paper has several translation candidates. */
enum class TranslationFormatPreference { MONO_FIRST, DUAL_FIRST, BOTH }

/** User-selectable scope of a translation batch. */
enum class TranslationDownloadScope { TRANSLATIONS_ONLY, FALLBACK_TO_ORIGINAL, ALL_PDFS }

data class TranslationSelectionPolicy(
    val formatPreference: TranslationFormatPreference = TranslationFormatPreference.MONO_FIRST,
    val scope: TranslationDownloadScope = TranslationDownloadScope.TRANSLATIONS_ONLY
)

data class TranslationCandidate(
    val attachment: AttachmentEntity,
    val evidence: TranslationEvidence,
    val format: TranslationFormat,
    val marker: String? = null
)

sealed interface PaperTranslationSelection {
    val itemKey: String

    data class Selected(
        override val itemKey: String,
        val targets: List<AttachmentEntity>,
        val evidence: TranslationEvidence? = null,
        val formats: List<TranslationFormat> = emptyList(),
        val candidates: List<TranslationCandidate> = emptyList()
    ) : PaperTranslationSelection

    data class Skipped(
        override val itemKey: String,
        val reason: TranslationSkipReason
    ) : PaperTranslationSelection

    data class Ambiguous(
        override val itemKey: String,
        val candidates: List<TranslationCandidate>
    ) : PaperTranslationSelection

    data class NoPdf(override val itemKey: String) : PaperTranslationSelection
}

enum class TranslationSkipReason {
    NO_TRANSLATION,
    NO_PDF,
    SUPPLEMENT_ONLY,
    AMBIGUOUS_TRANSLATION,
    AMBIGUOUS_ORIGINAL,
    ALREADY_OFFLINE,
    FILTERED,
    STALE_ITEM
}

data class FilenameMarkerMatch(
    val format: TranslationFormat,
    val marker: String?,
    val hasDual: Boolean,
    val hasMono: Boolean
)

/**
 * Pure translation-PDF selector used by multi-select and collection/group batch downloads.
 *
 * Evidence hierarchy: a live manual `bilingual_pairs` row wins outright; otherwise the
 * `BabelDOC_translated` tag layer wins over filename markers. Within one layer the format
 * preference chooses mono/dual/unspecified, and multiple candidates of the same format are
 * reported as ambiguous rather than guessed. This selector intentionally uses stricter filename
 * boundaries than legacy [BilingualPdfDetector.isBilingualDual] and never mutates the legacy
 * derived `isBilingualDual` column.
 */
object TranslationPdfSelector {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val TAG_SEPARATOR = Regex("[^a-z0-9\\u4e00-\\u9fff]+")
    private val ZH_DUAL_REGEX = Regex(
        "(?i)(?:^|[_\\-\\s])zh[_\\-\\s]cn[_\\-\\s]dual(?=$|[_\\-\\s.()\\[\\]])"
    )
    private val ZH_MONO_REGEX = Regex(
        "(?i)(?:^|[_\\-\\s])zh[_\\-\\s]cn[_\\-\\s]mono(?=$|[_\\-\\s.()\\[\\]])"
    )
    private val NEGATION_TOKENS = setOf("non", "not", "no", "anti", "semi", "pseudo")

    /** Parses Zotero's JSON array of tag strings; malformed or non-string input yields no tags. */
    fun parseTagsJson(tagsJson: String?): List<String> {
        if (tagsJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val element = json.parseToJsonElement(tagsJson)
            val array = element as? JsonArray ?: return emptyList()
            array.mapNotNull { item ->
                val primitive = item as? kotlinx.serialization.json.JsonPrimitive ?: return@mapNotNull null
                if (!primitive.isString) return@mapNotNull null
                primitive.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            }
        }.getOrDefault(emptyList())
    }

    fun hasBabelDocTag(tagsJson: String?): Boolean = parseTagsJson(tagsJson).any {
        it.equals(BilingualPdfDetector.BABELDOC_TAG, ignoreCase = true)
    }

    /** Classifies filename markers with boundaries; dual wins when both markers are present. */
    fun classifyFilename(filename: String?): FilenameMarkerMatch {
        val stripped = stripPdfExtension(filename)
        if (stripped.isEmpty()) {
            return FilenameMarkerMatch(TranslationFormat.UNSPECIFIED, null, hasDual = false, hasMono = false)
        }
        val zhDual = ZH_DUAL_REGEX.find(stripped)?.value
        val zhMono = ZH_MONO_REGEX.find(stripped)?.value
        val shortDualMarker = findShortMarker(stripped, "dual")
        val shortMonoMarker = findShortMarker(stripped, "mono")
        val hasDual = zhDual != null || shortDualMarker != null
        // A file that carries both dual and mono markers is classified as dual (the safer,
        // bilingual-layout interpretation), even if the mono token ends the filename.
        val hasMono = zhMono != null || shortMonoMarker != null
        return when {
            hasDual -> FilenameMarkerMatch(
                TranslationFormat.DUAL,
                zhDual ?: shortDualMarker,
                hasDual = true,
                hasMono = hasMono
            )
            hasMono -> FilenameMarkerMatch(
                TranslationFormat.MONO,
                zhMono ?: shortMonoMarker,
                hasDual = false,
                hasMono = true
            )
            else -> FilenameMarkerMatch(TranslationFormat.UNSPECIFIED, null, false, false)
        }
    }

    fun isSupplementLike(filename: String): Boolean = isSupplementLikePdfFilename(filename)

    fun select(
        item: ItemEntity,
        attachments: List<AttachmentEntity>,
        manualPair: BilingualPairEntity? = null,
        policy: TranslationSelectionPolicy = TranslationSelectionPolicy()
    ): PaperTranslationSelection {
        if (item.deleted || item.isTrashed) {
            return PaperTranslationSelection.Skipped(item.key, TranslationSkipReason.STALE_ITEM)
        }
        val livePdfs = attachments
            .filter { !it.isDeleted && it.isPdf() && it.parentItemKey == item.key }
            .distinctBy { it.key }
        if (livePdfs.isEmpty()) return PaperTranslationSelection.NoPdf(item.key)

        if (policy.scope == TranslationDownloadScope.ALL_PDFS) {
            val formats = livePdfs.map { classifyFilename(it.filename).format }
            return PaperTranslationSelection.Selected(
                itemKey = item.key,
                targets = livePdfs,
                evidence = null,
                formats = formats
            )
        }

        val automatic = livePdfs.filterNot { isSupplementLikePdfFilename(it.filename) }
        val manual = resolveManualBilingualPair(livePdfs, manualPair)
        if (manual?.bilingual != null) {
            val target = manual.bilingual
            val marker = classifyFilename(target.filename)
            val evidenceTarget = TranslationCandidate(
                attachment = target,
                evidence = TranslationEvidence.MANUAL_PAIR,
                format = marker.format,
                marker = marker.marker
            )
            return PaperTranslationSelection.Selected(
                itemKey = item.key,
                targets = listOf(target),
                evidence = TranslationEvidence.MANUAL_PAIR,
                formats = listOf(marker.format),
                candidates = listOf(evidenceTarget)
            )
        }

        val tagCandidates = automatic.filter { hasBabelDocTag(it.tagsJson) }.map { attachment ->
            val marker = classifyFilename(attachment.filename)
            TranslationCandidate(
                attachment = attachment,
                evidence = TranslationEvidence.BABELDOC_TAG,
                format = marker.format,
                marker = marker.marker
            )
        }
        val markerCandidates = automatic.mapNotNull { attachment ->
            val marker = classifyFilename(attachment.filename)
            if (marker.marker == null) {
                null
            } else {
                TranslationCandidate(
                    attachment = attachment,
                    evidence = TranslationEvidence.FILENAME_MARKER,
                    format = marker.format,
                    marker = marker.marker
                )
            }
        }
        val layer = when {
            tagCandidates.isNotEmpty() -> tagCandidates
            markerCandidates.isNotEmpty() -> markerCandidates
            else -> emptyList()
        }

        if (layer.isNotEmpty()) {
            return chooseWithinLayer(item.key, layer, policy.formatPreference)
        }

        if (policy.scope == TranslationDownloadScope.TRANSLATIONS_ONLY) {
            return PaperTranslationSelection.Skipped(
                item.key,
                if (automatic.isEmpty()) TranslationSkipReason.SUPPLEMENT_ONLY
                else TranslationSkipReason.NO_TRANSLATION
            )
        }

        // FALLBACK_TO_ORIGINAL: only an unambiguous non-translation, non-supplement original.
        val originals = automatic.filter { candidate ->
            !hasBabelDocTag(candidate.tagsJson) &&
                classifyFilename(candidate.filename).marker == null
        }.distinctBy { it.key }
        if (originals.isEmpty()) {
            return PaperTranslationSelection.Skipped(
                item.key,
                if (automatic.isEmpty()) TranslationSkipReason.SUPPLEMENT_ONLY
                else TranslationSkipReason.NO_TRANSLATION
            )
        }
        if (originals.size > 1) {
            return PaperTranslationSelection.Skipped(item.key, TranslationSkipReason.AMBIGUOUS_ORIGINAL)
        }
        val original = originals.single()
        return PaperTranslationSelection.Selected(
            itemKey = item.key,
            targets = listOf(original),
            evidence = null,
            formats = listOf(TranslationFormat.UNSPECIFIED)
        )
    }

    fun selectBatch(
        papers: List<Pair<ItemEntity, List<AttachmentEntity>>>,
        manualPairsByItem: Map<String, BilingualPairEntity> = emptyMap(),
        policy: TranslationSelectionPolicy = TranslationSelectionPolicy()
    ): List<PaperTranslationSelection> = papers.map { (item, attachments) ->
        select(item, attachments, manualPairsByItem[item.key], policy)
    }

    private fun chooseWithinLayer(
        itemKey: String,
        layer: List<TranslationCandidate>,
        preference: TranslationFormatPreference
    ): PaperTranslationSelection {
        val uniqueLayer = layer.distinctBy { it.attachment.key }
        val mono = uniqueLayer.filter { it.format == TranslationFormat.MONO }
        val dual = uniqueLayer.filter { it.format == TranslationFormat.DUAL }
        val unspecified = uniqueLayer.filter { it.format == TranslationFormat.UNSPECIFIED }

        fun selected(candidate: TranslationCandidate) = PaperTranslationSelection.Selected(
            itemKey = itemKey,
            targets = listOf(candidate.attachment),
            evidence = candidate.evidence,
            formats = listOf(candidate.format),
            candidates = uniqueLayer
        )

        fun selectedPair(first: TranslationCandidate, second: TranslationCandidate) =
            PaperTranslationSelection.Selected(
                itemKey = itemKey,
                targets = listOf(first.attachment, second.attachment),
                evidence = first.evidence,
                formats = listOf(first.format, second.format),
                candidates = uniqueLayer
            )

        fun ambiguous() = PaperTranslationSelection.Ambiguous(itemKey, uniqueLayer)

        return when (preference) {
            TranslationFormatPreference.MONO_FIRST -> when {
                mono.size > 1 -> ambiguous()
                mono.size == 1 -> selected(mono.single())
                dual.size > 1 -> ambiguous()
                dual.size == 1 -> selected(dual.single())
                unspecified.size > 1 -> ambiguous()
                unspecified.size == 1 -> selected(unspecified.single())
                else -> PaperTranslationSelection.Skipped(itemKey, TranslationSkipReason.NO_TRANSLATION)
            }
            TranslationFormatPreference.DUAL_FIRST -> when {
                dual.size > 1 -> ambiguous()
                dual.size == 1 -> selected(dual.single())
                mono.size > 1 -> ambiguous()
                mono.size == 1 -> selected(mono.single())
                unspecified.size > 1 -> ambiguous()
                unspecified.size == 1 -> selected(unspecified.single())
                else -> PaperTranslationSelection.Skipped(itemKey, TranslationSkipReason.NO_TRANSLATION)
            }
            TranslationFormatPreference.BOTH -> when {
                mono.size > 1 || dual.size > 1 -> ambiguous()
                mono.size == 1 && dual.size == 1 -> selectedPair(mono.single(), dual.single())
                mono.size == 1 -> selected(mono.single())
                dual.size == 1 -> selected(dual.single())
                unspecified.size > 1 -> ambiguous()
                unspecified.size == 1 -> selected(unspecified.single())
                else -> PaperTranslationSelection.Skipped(itemKey, TranslationSkipReason.NO_TRANSLATION)
            }
        }
    }

    private fun stripPdfExtension(filename: String?): String {
        val base = filename
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            .orEmpty()
        return if (base.endsWith(".pdf", ignoreCase = true)) base.dropLast(4) else base
    }

    /**
     * Finds a short standalone `dual`/`mono` marker at the end (optionally followed by a
     * version/copy suffix) or immediately before a sibling format token such as `dual-mono`.
     *
     * The returned text keeps the name's own capitalisation. Only the marker's position is
     * looked up in [lowercaseEachCharacter]; every decision about that position (boundary,
     * negation, allowed suffix) is made on the name before and after it, lower-cased as whole
     * strings.
     */
    private fun findShortMarker(strippedName: String, marker: String): String? {
        val suffixPattern = "(?:(?:v\\d+|copy|副本|\\(\\d+\\))[_\\-\\s]*)*" // not-ui-text: filename marker token
        val suffixRegex = Regex("^[_\\-\\s]*$suffixPattern$", RegexOption.IGNORE_CASE) // not-ui-text: filename marker token
        val siblingRegex = Regex("^[_\\-\\s]+(?:dual|mono)[_\\-\\s]*$suffixPattern$", RegexOption.IGNORE_CASE)
        val folded = lowercaseEachCharacter(strippedName)
        var index = folded.indexOf(marker)
        while (index >= 0) {
            val before = strippedName.substring(0, index).lowercase()
            val after = strippedName.substring(index + marker.length).lowercase()
            val characterBefore = before.lastOrNull()
            val startsAtBoundary = index == 0 || (characterBefore != null && characterBefore in "_- \t.()[]")
            val endsAtBoundary = after.isEmpty() || after.first() in "_- \t.()[]"
            if (startsAtBoundary && endsAtBoundary) {
                val precedingTokens = before.split(TAG_SEPARATOR).filter { it.isNotEmpty() }
                val negated = precedingTokens.lastOrNull() in NEGATION_TOKENS
                if (!negated) {
                    val allowedTrailing = suffixRegex.matches(after) || siblingRegex.matches(after)
                    if (allowedTrailing) {
                        val separator =
                            if (characterBefore != null && characterBefore in "_- \t") characterBefore.toString() else ""
                        // `folded` has exactly one character per character of the name, so an
                        // index found in it addresses the same character of the name: the slice
                        // can neither run past the end nor slip onto neighbouring characters.
                        return separator + strippedName.substring(index, index + marker.length)
                    }
                }
            }
            index = folded.indexOf(marker, index + 1)
        }
        return null
    }

    /**
     * [name] with each of its UTF-16 code units lower-cased on its own: every code unit of
     * [name] gets one position in the result, so the result is the same length as [name]. Each
     * code unit takes its simple lower-case mapping, so a letter outside the Basic Multilingual
     * Plane, made of two surrogate code units that have no mapping of their own, stays as it is.
     * [String.lowercase] maps the whole string and can make it longer (İ, U+0130, becomes two
     * characters), so an index found in its result does not address the name. `İ` lower-cases to
     * plain `i` here; that is fine because this view is only used to find positions.
     */
    private fun lowercaseEachCharacter(name: String): String {
        val folded = StringBuilder(name.length)
        for (character in name) folded.append(character.lowercaseChar())
        return folded.toString()
    }
}
