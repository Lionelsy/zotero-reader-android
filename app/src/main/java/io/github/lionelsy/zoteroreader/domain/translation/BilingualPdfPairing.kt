package io.github.lionelsy.zoteroreader.domain.translation

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity

private val PDF_FILENAME_TOKEN_SEPARATOR = Regex("[^a-z0-9\\u4e00-\\u9fff]+")

/** Whole-token markers of supplementary material; never matched as substrings. */
private val PDF_SUPPLEMENT_TOKENS = setOf(
    "supplement",
    "supplements",
    "supplemental",
    "supplementary",
    "appendix",
    "appendices",
    "si",
    "mmc",
    "补充材料" // not-ui-text: PDF file-name marker, never rendered
)

/**
 * True when [filename] names supplementary material instead of the paper itself or its
 * translation.
 *
 * Matching is per token, never per substring: every run of non letter/digit/CJK characters
 * (hyphen, underscore, dot, space, parentheses, ...) is a word boundary, so `SI` matches
 * `Paper_SI.pdf`, `Paper (SI).pdf` and `Paper-SI-1.pdf` but never `design.pdf`, `thesis.pdf` or
 * `residual.pdf`. `supporting information` is matched as an adjacent token pair because neither
 * word alone is specific enough.
 */
internal fun isSupplementLikePdfFilename(filename: String): Boolean {
    val tokens = filename
        .lowercase()
        .split(PDF_FILENAME_TOKEN_SEPARATOR)
        .filter { it.isNotEmpty() }
    val hasSupportingInformation = tokens.zipWithNext().any { (first, second) ->
        first == "supporting" && second == "information"
    }
    return hasSupportingInformation || tokens.any { it in PDF_SUPPLEMENT_TOKENS }
}

/**
 * The pair a stored manual choice asks for, or null when the choice is not usable (yet).
 *
 * It is effective only when both sides are named, they are different files, and both are live PDFs
 * of the stored [BilingualPairEntity.itemKey]. Deleted/trashed attachments drop out of
 * [livePdfs], so a pairing whose other file is gone simply stops applying. Filenames are never
 * consulted, so renaming either file cannot break the pairing.
 */
internal fun resolveManualBilingualPair(
    livePdfs: List<AttachmentEntity>,
    manualPair: BilingualPairEntity?
): PdfBilingualTargets? {
    if (manualPair == null) return null
    val itemKey = manualPair.itemKey.trim()
    val originalKey = manualPair.originalAttachmentKey?.trim().orEmpty()
    val bilingualKey = manualPair.bilingualAttachmentKey?.trim().orEmpty()
    if (itemKey.isEmpty() || originalKey.isEmpty() || bilingualKey.isEmpty()) return null
    if (originalKey == bilingualKey) return null
    val byKey = livePdfs
        .filter { it.parentItemKey == itemKey }
        .associateBy { it.key }
    val original = byKey[originalKey] ?: return null
    val bilingual = byKey[bilingualKey] ?: return null
    return PdfBilingualTargets(original = original, bilingual = bilingual)
}

/**
 * The two targets behind the 原版 / 双语 capsule.
 *
 * Both sides are non-null only for a *proven* pair: exactly one bilingual PDF and exactly one
 * ordinary (non-bilingual) PDF, both non-supplement, with the active attachment being one of them.
 * The reader must never fall back to "the first non-bilingual sibling": with a supplement, a scan
 * or a third edition in the folder that guess would switch to the wrong file and silently transfer
 * the reading page.
 */
internal data class PdfBilingualTargets(
    val original: AttachmentEntity?,
    val bilingual: AttachmentEntity?
) {
    val canToggle: Boolean
        get() = original != null && bilingual != null && original.key != bilingual.key
}
