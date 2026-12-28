package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.BilingualPdfDetector
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure, Android-free logic shared by the native PDF reader.
 *
 * Everything in this file is deliberately free of `android.*` / Compose imports so the page
 * parsing, attachment-switch target selection, prefetch planning, bitmap-size policy and
 * error-action policy can be unit-tested on the JVM without a device or a Robolectric sandbox.
 *
 * Invariants documented by the reviewer must stay true:
 * - the native renderer remains single-threaded (this file never schedules work),
 * - bitmap sizes stay bounded by [PDF_MAX_BITMAP_DIMENSION_PX] and [PDF_MAX_BITMAP_PIXELS],
 * - page transfer keeps the exact page when page counts differ by <= 2 and otherwise maps
 *   relative reading progress,
 * - an annotation's physical `sortIndex` beats a human `pageLabel`.
 */

/**
 * Discrete resolution tiers used to key the bitmap LruCache cleanly across zoom levels.
 */
enum class PdfRenderTier(val scaleMultiplier: Float) {
    STANDARD(1.0f),
    MEDIUM(1.5f),
    HIGH(2.2f),
    ULTRA(3.0f);

    companion object {
        fun forZoom(zoomScale: Float): PdfRenderTier = when {
            zoomScale < 1.25f -> STANDARD
            zoomScale < 1.85f -> MEDIUM
            zoomScale < 2.65f -> HIGH
            else -> ULTRA
        }
    }
}

/**
 * Typed exceptions surfaced when a local PDF cannot be opened by `PdfRenderer`.
 *
 * Declared here (instead of nested inside the renderer) so error classification is testable
 * with plain JVM unit tests; qualified references such as [PdfOpenException.EmptyFileException]
 * are unchanged for callers.
 */
sealed class PdfOpenException(
    message: String,
    cause: Throwable? = null
) : IOException(message, cause) {
    class FileMissingException(file: File, strings: AppStrings) :
        PdfOpenException(strings.format(R.string.reader_pdf_logic_error_file_missing, file.name))

    class EmptyFileException(file: File, strings: AppStrings) :
        PdfOpenException(strings.format(R.string.reader_pdf_logic_error_empty_file, file.name))

    class PasswordProtectedException(cause: Throwable? = null, strings: AppStrings) :
        PdfOpenException(strings[R.string.reader_pdf_logic_error_password_protected], cause)

    class CorruptedPdfException(message: String, cause: Throwable? = null) :
        PdfOpenException(message, cause)
}

// -----------------------------------------------------------------------------
// Bitmap sizing policy
// -----------------------------------------------------------------------------

internal const val PDF_MIN_BITMAP_SIDE_PX = 64
internal const val PDF_MAX_BITMAP_DIMENSION_PX = 3840
internal const val PDF_MAX_BITMAP_PIXELS = 8_000_000L // ~32 MiB ARGB_8888 max per page
internal const val PDF_WIDTH_BUCKET_PX = 32

/**
 * A cached bitmap is reused for a new tier when it is at least this fraction of the target
 * width. Large pages are clamped by [PDF_MAX_BITMAP_DIMENSION_PX] / [PDF_MAX_BITMAP_PIXELS],
 * so neighbouring tiers often differ by only a few percent (e.g. 2272 px -> 2378 px on a
 * 2256 px-wide inner display). Re-rendering in that case allocates an almost identical page
 * image, evicts useful neighbours and makes zoom re-renders queue behind each other.
 */
internal const val PDF_CACHED_BITMAP_REUSE_RATIO = 0.94f

/**
 * Buckets a viewport width to 32 px so fold/unfold and sub-pixel width changes reuse entries.
 */
internal fun bucketPdfWidth(widthPx: Int): Int {
    val clamped = widthPx.coerceIn(PDF_MIN_BITMAP_SIDE_PX, PDF_MAX_BITMAP_DIMENSION_PX)
    return (((clamped + PDF_WIDTH_BUCKET_PX / 2) / PDF_WIDTH_BUCKET_PX) * PDF_WIDTH_BUCKET_PX)
        .coerceAtLeast(PDF_MIN_BITMAP_SIDE_PX)
}

/**
 * Computes the exact bitmap size for a page, applying the 3840 px edge and 8 MP pixel caps.
 *
 * The result is deterministic and independent of the device; the renderer uses one single
 * implementation for both cache keying and allocation so tiers that clamp to the same size can
 * be recognised as duplicates.
 */
internal fun computePdfBitmapSize(
    baseWidthPx: Int,
    scaleMultiplier: Float,
    aspectRatio: Float
): Pair<Int, Int> {
    val safeAspect = if (aspectRatio.isFinite() && aspectRatio > 0f) {
        aspectRatio.coerceIn(0.30f, 3.20f)
    } else {
        PdfPageMetrics.DEFAULT_A4_ASPECT_RATIO
    }
    val safeScale = if (scaleMultiplier.isFinite() && scaleMultiplier > 0f) {
        scaleMultiplier.coerceIn(0.25f, 4.0f)
    } else {
        1.0f
    }
    val safeBaseWidth = baseWidthPx.coerceIn(PDF_MIN_BITMAP_SIDE_PX, PDF_MAX_BITMAP_DIMENSION_PX)
    var width = (safeBaseWidth * safeScale).roundToInt().coerceAtLeast(PDF_MIN_BITMAP_SIDE_PX)
    var height = (width / safeAspect).roundToInt().coerceAtLeast(PDF_MIN_BITMAP_SIDE_PX)

    if (width > PDF_MAX_BITMAP_DIMENSION_PX) {
        val factor = PDF_MAX_BITMAP_DIMENSION_PX.toFloat() / width.toFloat()
        width = PDF_MAX_BITMAP_DIMENSION_PX
        height = (height * factor).roundToInt().coerceAtLeast(PDF_MIN_BITMAP_SIDE_PX)
    }
    if (height > PDF_MAX_BITMAP_DIMENSION_PX) {
        val factor = PDF_MAX_BITMAP_DIMENSION_PX.toFloat() / height.toFloat()
        height = PDF_MAX_BITMAP_DIMENSION_PX
        width = (width * factor).roundToInt().coerceAtLeast(PDF_MIN_BITMAP_SIDE_PX)
    }

    val totalPixels = width.toLong() * height.toLong()
    if (totalPixels > PDF_MAX_BITMAP_PIXELS) {
        val scaleDown = sqrt(PDF_MAX_BITMAP_PIXELS.toDouble() / totalPixels.toDouble())
        width = (width * scaleDown).roundToInt().coerceAtLeast(PDF_MIN_BITMAP_SIDE_PX)
        height = (height * scaleDown).roundToInt().coerceAtLeast(PDF_MIN_BITMAP_SIDE_PX)
    }

    return width to height
}

/**
 * Returns true when [cachedWidthPx] is close enough to [targetWidthPx] that a fresh render would
 * only duplicate an almost identical bitmap. Conservative on purpose: a genuinely smaller cache
 * entry (folded-screen tier upgrade) still triggers a re-render.
 */
internal fun isCachedBitmapSufficient(cachedWidthPx: Int, targetWidthPx: Int): Boolean {
    if (cachedWidthPx <= 0 || targetWidthPx <= 0) return false
    val requiredWidth = (targetWidthPx * PDF_CACHED_BITMAP_REUSE_RATIO).roundToInt().coerceAtLeast(1)
    return cachedWidthPx >= requiredWidth
}

// -----------------------------------------------------------------------------
// Original <-> Bilingual attachment switching
// -----------------------------------------------------------------------------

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
 * Shared detection rule used by the reader's proven-pair capsule and by the sibling menu.
 */
internal fun isBilingualPdf(attachment: AttachmentEntity): Boolean {
    return attachment.isBilingualDual ||
        BilingualPdfDetector.isBilingualDual(attachment.filename, emptyList())
}

/** Which half of a manually specified original <-> translation pair a menu action addresses. */
enum class BilingualPairSide {
    ORIGINAL,
    BILINGUAL
}

/** What one "set as original/translation" action did, so the host can say it in one sentence. */
internal enum class BilingualPairAssignOutcome {
    /** Only the original side is set; the user still has to pick the translation. */
    ORIGINAL_ONLY,
    /** Only the translation side is set; the user still has to pick the original. */
    BILINGUAL_ONLY,
    /** Both sides are set, so the pair is effective. */
    PAIRED,
    /** The chosen file already is the other side; one PDF cannot play both roles. */
    REJECTED_SAME_ATTACHMENT
}

internal data class BilingualPairAssignment(
    val outcome: BilingualPairAssignOutcome,
    /** The row to persist, or null when the action was rejected. */
    val persist: BilingualPairEntity?
)

/**
 * Applies one attachment-menu choice to the stored manual pair.
 *
 * A side can be set before the other exists, so the row is kept with a null key on the missing
 * side. Assigning the attachment that is already stored as the *other* side is rejected instead of
 * silently dropping either choice: one PDF cannot be both the original and its translation.
 */
internal fun assignBilingualPairSide(
    itemKey: String,
    attachmentKey: String,
    side: BilingualPairSide,
    current: BilingualPairEntity?
): BilingualPairAssignment {
    val base = current?.takeIf { it.itemKey == itemKey }
    val original = if (side == BilingualPairSide.ORIGINAL) {
        attachmentKey
    } else {
        base?.originalAttachmentKey
    }
    val bilingual = if (side == BilingualPairSide.BILINGUAL) {
        attachmentKey
    } else {
        base?.bilingualAttachmentKey
    }
    if (original != null && original == bilingual) {
        return BilingualPairAssignment(
            outcome = BilingualPairAssignOutcome.REJECTED_SAME_ATTACHMENT,
            persist = null
        )
    }
    val outcome = when {
        original.isNullOrBlank() -> BilingualPairAssignOutcome.BILINGUAL_ONLY
        bilingual.isNullOrBlank() -> BilingualPairAssignOutcome.ORIGINAL_ONLY
        else -> BilingualPairAssignOutcome.PAIRED
    }
    return BilingualPairAssignment(
        outcome = outcome,
        persist = BilingualPairEntity(
            itemKey = itemKey,
            originalAttachmentKey = original,
            bilingualAttachmentKey = bilingual
        )
    )
}

/**
 * The pair the files themselves prove: exactly one bilingual PDF and exactly one ordinary PDF.
 * Supplements are dropped before either side is counted, so they never occupy a slot and a
 * translated supplement never stands in for the translation. Returns an empty target set when the
 * folder does not prove a pair.
 */
private fun provenAutomaticBilingualTargets(
    livePdfs: List<AttachmentEntity>
): PdfBilingualTargets {
    // Drop supplements from both sides before counting: a supplement is never a valid side, so it
    // must neither fill the single ordinary slot nor the single bilingual one.
    val bilinguals = livePdfs.filter { isBilingualPdf(it) && !isSupplementLikePdfFilename(it.filename) }
    val originals = livePdfs
        .filterNot { isBilingualPdf(it) || isSupplementLikePdfFilename(it.filename) }
    if (bilinguals.size != 1 || originals.size != 1) {
        return PdfBilingualTargets(original = null, bilingual = null)
    }
    return PdfBilingualTargets(original = originals.single(), bilingual = bilinguals.single())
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

private fun livePdfCandidates(candidates: List<AttachmentEntity>): List<AttachmentEntity> =
    candidates
        .filter { !it.isDeleted && it.isPdf() }
        .distinctBy { it.key }

/**
 * Resolves the original <-> translation pair behind the reader capsule and the PDF lists,
 * independent of which attachment is active.
 *
 * An effective manual pair always wins over the filename-based automatic rule. A half-filled or
 * stale manual row is ignored (and automatic detection applies again) instead of being rewritten
 * behind the user's back.
 */
internal fun resolveBilingualPair(
    candidates: List<AttachmentEntity>,
    manualPair: BilingualPairEntity? = null
): PdfBilingualTargets {
    val livePdfs = livePdfCandidates(candidates)
    return resolveManualBilingualPair(livePdfs, manualPair)
        ?: provenAutomaticBilingualTargets(livePdfs)
}

/**
 * Deleted and non-PDF attachments are never offered as switch targets; duplicates (the active
 * attachment is normally also present in the sibling list) are collapsed by key.
 */
internal fun resolvePdfCandidates(
    currentAttachment: AttachmentEntity,
    siblingPdfAttachments: List<AttachmentEntity>
): List<AttachmentEntity> {
    return (listOf(currentAttachment) + siblingPdfAttachments)
        .filter { !it.isDeleted && it.isPdf() }
        .distinctBy { it.key }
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

/**
 * Resolves the original and bilingual PDFs only when the item proves exactly one bilingual copy
 * and exactly one ordinary copy. Anything else (0 bilinguals, 2+ bilinguals, 2+ ordinary PDFs)
 * yields [PdfBilingualTargets.canToggle] = false; callers must show the full PDF list instead of
 * pairing a guess.
 *
 * A filename that names supplementary material ([isSupplementLikePdfFilename]) is never counted
 * as either side: with `Paper.pdf`, `Paper_SI.pdf` and `Paper_zh-CN_dual.pdf` the supplement must
 * not hide the proven pair, and a lone supplement next to a bilingual copy must not stand in for
 * the original. A translated supplement must not stand in for the paper's translation either.
 *
 * [manualPair] is the user's stored choice. When it is effective (both sides are live PDFs of the
 * same item and are different files) it overrides the automatic rule; the active attachment must
 * still be one of its two sides, and a third PDF never inherits the manual pair.
 */
internal fun resolveBilingualTargets(
    currentAttachment: AttachmentEntity,
    candidates: List<AttachmentEntity>,
    manualPair: BilingualPairEntity? = null
): PdfBilingualTargets {
    // Defensive: callers normally pass the current attachment too. Include it once so a caller
    // that only forwards siblings cannot accidentally pair two sibling files while the active
    // attachment is something else.
    val distinct = livePdfCandidates(listOf(currentAttachment) + candidates)
    val manual = resolveManualBilingualPair(distinct, manualPair)
    if (manual != null) {
        // The manual choice is authoritative: an attachment outside it gets no pair at all rather
        // than falling back to a different automatic pair.
        val currentBelongsToManualPair = currentAttachment.key == manual.original?.key ||
            currentAttachment.key == manual.bilingual?.key
        return if (currentBelongsToManualPair) manual else PdfBilingualTargets(null, null)
    }
    val pair = provenAutomaticBilingualTargets(distinct)
    if (!pair.canToggle) return PdfBilingualTargets(original = null, bilingual = null)
    val currentBelongsToPair = currentAttachment.key == pair.original?.key ||
        currentAttachment.key == pair.bilingual?.key
    if (!currentBelongsToPair) {
        return PdfBilingualTargets(original = null, bilingual = null)
    }
    return pair
}

/**
 * True only when both [current] and [target] are the two sides of the proven pair resolved by
 * [resolveBilingualTargets] (or of an effective [manualPair]). Page-progress transfer is allowed
 * for that switch and nothing else; a supplement/scan/other edition must open at its own
 * `lastReadPage`.
 */
internal fun isProvenBilingualPairSwitch(
    current: AttachmentEntity,
    target: AttachmentEntity,
    candidates: List<AttachmentEntity>,
    manualPair: BilingualPairEntity? = null
): Boolean {
    if (target.key == current.key) return false
    val pair = resolveBilingualTargets(current, candidates, manualPair)
    if (!pair.canToggle) return false
    val original = pair.original ?: return false
    val bilingual = pair.bilingual ?: return false
    val pairKeys = setOf(original.key, bilingual.key)
    return current.key in pairKeys && target.key in pairKeys
}

/**
 * Page the reader opens the target attachment on, and whether it must carry the current reading
 * position across.
 *
 * [transfersPage] is true only for a proven pair switch whose source document has already
 * reported its page count. That count is the basis of the relative-progress mapping in
 * [mapTransferredPage], which runs once the target renderer reports its own count. Before the
 * source count is known there is no reading position to map: the reader's `currentPageIndex` is
 * fixed at 0 and would otherwise both open the target on page 0 and let the debounced progress
 * callback overwrite the target's saved page with 0. Such a switch opens at [targetSavedPage] and
 * transfers nothing; unrelated PDFs already do the same.
 */
internal data class PdfBilingualSwitchPage(
    val targetPageIndex: Int,
    val transfersPage: Boolean
)

internal fun resolveBilingualSwitchPage(
    isProvenPair: Boolean,
    sourcePageIndex: Int,
    sourceTotalPages: Int,
    targetSavedPage: Int
): PdfBilingualSwitchPage {
    if (!isProvenPair || sourceTotalPages <= 0) {
        return PdfBilingualSwitchPage(
            targetPageIndex = targetSavedPage.coerceAtLeast(0),
            transfersPage = false
        )
    }
    return PdfBilingualSwitchPage(
        targetPageIndex = sourcePageIndex.coerceAtLeast(0),
        transfersPage = true
    )
}

/**
 * A PDF's role in the pair the picker is showing. Only the two sides of the effective pair carry
 * one; every other PDF has none. This is deliberately independent of the filename-based bilingual
 * badge on cards.
 */
internal enum class PdfPairSide {
    ORIGINAL,
    TRANSLATION
}

/**
 * One row of the explicit PDF picker. The reader/detail entry uses this instead of silently
 * choosing "the first odd PDF": every PDF is listed by its real filename and carries its own
 * current/downloading/failed/offline state.
 */
internal data class PdfPickerEntry(
    val attachment: AttachmentEntity,
    /** `attachment.filename` (never `title`); a visible placeholder when the filename is blank. */
    val displayName: String,
    val isCurrent: Boolean,
    val isBilingual: Boolean,
    val isDownloading: Boolean,
    val isFailed: Boolean,
    val isOffline: Boolean,
    val lastReadPage: Int,
    /** Original / translation role in the effective pair, if this PDF is one of its two sides. */
    val pairSide: PdfPairSide? = null
) {
    /** Compact status shown next to the filename; null means no extra state to report. */
    fun statusLabel(strings: AppStrings): String? = when {
        isCurrent -> strings[R.string.reader_pdf_picker_status_current]
        isDownloading -> strings[R.string.reader_pdf_picker_status_downloading]
        isFailed -> strings[R.string.reader_pdf_picker_status_failed]
        lastReadPage > 0 -> strings.format(R.string.reader_pdf_picker_status_last_read, lastReadPage + 1)
        isOffline -> strings[R.string.reader_pdf_picker_status_offline]
        else -> null
    }

    /** Pair role shown next to [statusLabel]; null when this PDF is not one of the pair's sides. */
    fun pairSideLabel(strings: AppStrings): String? = when (pairSide) {
        PdfPairSide.ORIGINAL -> strings[R.string.reader_pdf_picker_pair_original]
        PdfPairSide.TRANSLATION -> strings[R.string.reader_pdf_picker_pair_translation]
        null -> null
    }
}

/** Real attachment filename for pickers/menus; never substitutes the Zotero title. */
internal fun pdfDisplayFilename(attachment: AttachmentEntity, strings: AppStrings): String =
    attachment.filename.trim().ifBlank {
        strings.format(R.string.reader_pdf_picker_missing_filename, attachment.key)
    }

/**
 * Display names for every visible PDF attachment. A filename shared by more than one PDF is
 * prefixed with a short suffix of the attachment key — at most the last four characters, grown on
 * collision — so two same-named files stay distinguishable even when the single-line row
 * ellipsizes its tail. Unique filenames and blank-filename placeholders stay unchanged.
 */
internal fun pdfDisplayNames(
    attachments: List<AttachmentEntity>,
    strings: AppStrings
): Map<String, String> {
    val visible = attachments
        .filter { !it.isDeleted && it.isPdf() }
        .distinctBy { it.key }
    val byFilename = visible
        .filter { it.filename.isNotBlank() }
        .groupBy { it.filename.trim().lowercase() }
    val names = LinkedHashMap<String, String>(visible.size)
    visible.forEach { attachment ->
        val baseName = pdfDisplayFilename(attachment, strings)
        val group = if (attachment.filename.isNotBlank()) {
            byFilename[attachment.filename.trim().lowercase()]
        } else {
            null
        }
        names[attachment.key] = if (group != null && group.size > 1) {
            strings.format(
                R.string.reader_pdf_picker_disambiguated_name,
                disambiguationSuffix(attachment, group),
                baseName
            )
        } else {
            baseName
        }
    }
    return names
}

private fun disambiguationSuffix(
    attachment: AttachmentEntity,
    group: List<AttachmentEntity>
): String {
    val key = attachment.key.trim().ifEmpty { attachment.key }
    val otherKeys = group
        .filter { it.key != attachment.key }
        .map { it.key.trim().ifEmpty { it.key } }
        .sorted()
    var length = key.length.coerceAtMost(4).coerceAtLeast(1)
    while (length < key.length) {
        val suffix = key.takeLast(length)
        if (otherKeys.none { it.takeLast(length) == suffix }) return suffix
        length++
    }
    if (otherKeys.any { it == key }) return attachment.key
    return key.takeLast(length)
}

/**
 * Builds every PDF row in a stable, case-insensitive filename order, then by attachment key so
 * same-named PDFs keep one fixed order regardless of input order. Sorting is independent of
 * `activeAttachments` (which may put the bilingual copy first), so the picker cannot inherit a
 * hidden preference. No entry is dropped and no target is guessed.
 */
internal fun buildPdfPickerEntries(
    currentAttachment: AttachmentEntity?,
    candidates: List<AttachmentEntity>,
    downloadingKeys: Set<String> = emptySet(),
    failedKeys: Set<String> = emptySet(),
    offlineKeys: Set<String> = emptySet(),
    strings: AppStrings,
    bilingualPair: PdfBilingualTargets? = null
): List<PdfPickerEntry> {
    val currentKey = currentAttachment?.key
    val pairOriginalKey = bilingualPair?.takeIf { it.canToggle }?.original?.key
    val pairBilingualKey = bilingualPair?.takeIf { it.canToggle }?.bilingual?.key
    val visible = candidates
        .filter { !it.isDeleted && it.isPdf() }
        .distinctBy { it.key }
        .sortedWith(
            compareBy(String.CASE_INSENSITIVE_ORDER) { attachment: AttachmentEntity ->
                attachment.filename.trim().ifBlank { attachment.key }
            }.thenBy { it.key }
        )
    val displayNames = pdfDisplayNames(visible, strings)
    return visible
        .map { attachment ->
            PdfPickerEntry(
                attachment = attachment,
                displayName = displayNames[attachment.key] ?: pdfDisplayFilename(attachment, strings),
                isCurrent = attachment.key == currentKey,
                isBilingual = isBilingualPdf(attachment),
                isDownloading = attachment.key in downloadingKeys,
                isFailed = attachment.key in failedKeys,
                isOffline = attachment.key in offlineKeys,
                lastReadPage = attachment.lastReadPage.coerceAtLeast(0),
                pairSide = when {
                    pairOriginalKey != null && attachment.key == pairOriginalKey ->
                        PdfPairSide.ORIGINAL
                    pairBilingualKey != null && attachment.key == pairBilingualKey ->
                        PdfPairSide.TRANSLATION
                    else -> null
                }
            )
        }
}

/**
 * Maps reading page across Original <-> Bilingual attachment switches:
 * - Same or near-identical page counts (<= 2 pages diff): preserve exact page number.
 * - Significantly different page counts (e.g. 2x interleaved BabelDOC dual PDF): preserve
 *   relative progress.
 */
internal fun mapTransferredPage(
    sourcePageIndex: Int,
    sourceTotalPages: Int,
    targetTotalPages: Int
): Int {
    if (targetTotalPages <= 1) return 0
    if (sourceTotalPages <= 1) return sourcePageIndex.coerceIn(0, targetTotalPages - 1)
    if (abs(targetTotalPages - sourceTotalPages) <= 2) {
        return sourcePageIndex.coerceIn(0, targetTotalPages - 1)
    }
    val progress = sourcePageIndex.toFloat() / (sourceTotalPages - 1).toFloat()
    return (progress * (targetTotalPages - 1).toFloat())
        .roundToInt()
        .coerceIn(0, targetTotalPages - 1)
}

// -----------------------------------------------------------------------------
// Annotation page resolution
// -----------------------------------------------------------------------------

/**
 * Resolves the 0-based physical PDF page index for a Zotero annotation:
 * 1. Prefer `annotationSortIndex` (`PPPPP|XXXXX|YYYYY`), whose leading integer is the exact
 *    0-based physical page index (works reliably even for Roman numerals or journal page ranges).
 * 2. Fall back to the first positive integer in `pageLabel` when `sortIndex` is absent/malformed.
 */
internal fun resolveAnnotationPageIndex(sortIndex: String, pageLabel: String): Int? {
    val trimmedSort = sortIndex.trim()
    if (trimmedSort.isNotEmpty()) {
        val leadingSegment = trimmedSort.substringBefore('|').trim()
        if (leadingSegment.isNotEmpty() && leadingSegment.all { it.isDigit() }) {
            val zeroBased = leadingSegment.toIntOrNull()
            if (zeroBased != null && zeroBased >= 0) {
                return zeroBased
            }
        }
    }
    return parsePageIndexFromLabel(pageLabel)
}

internal fun parsePageIndexFromLabel(pageLabel: String): Int? {
    val digits = Regex("""\d+""").find(pageLabel.trim())?.value ?: return null
    val oneBased = digits.toIntOrNull() ?: return null
    return if (oneBased > 0) oneBased - 1 else null
}

// -----------------------------------------------------------------------------
// Annotation ownership and jump targeting
// -----------------------------------------------------------------------------

/**
 * Where an annotation card's "定位" action must go.
 *
 * `Unavailable` is a terminal answer: the caller must explain that the annotation's PDF is not
 * available instead of guessing another attachment. Only [SameAttachment] may call the local
 * renderer's `jumpToPage`; [OtherAttachment] must open that attachment first.
 */
internal sealed interface AnnotationJumpTarget {
    data class SameAttachment(val pageIndex: Int) : AnnotationJumpTarget
    data class OtherAttachment(val attachmentKey: String, val pageIndex: Int) : AnnotationJumpTarget
    data object Unavailable : AnnotationJumpTarget
}

/**
 * Finds the attachment that owns [parentAttachmentKey] among the item's candidate PDFs.
 *
 * Deleted and non-PDF attachments are never returned; a missing parent stays missing. There is no
 * "largest/first PDF" fallback - an annotation whose parent attachment was removed must not open
 * an unrelated document.
 */
internal fun resolveAnnotationAttachment(
    parentAttachmentKey: String?,
    candidates: List<AttachmentEntity>
): AttachmentEntity? {
    val key = parentAttachmentKey?.trim().orEmpty()
    if (key.isEmpty()) return null
    return candidates.firstOrNull { it.key == key && !it.isDeleted && it.isPdf() }
}

/**
 * Resolves a card tap to either a page in the active document or a different attachment that
 * must be opened first, then the annotation's exact physical page.
 *
 * Page mapping is intentionally absolute (`sortIndex` page), never bilingual-ratio mapped:
 * the annotation lives on one concrete page of its own PDF.
 */
internal fun resolveAnnotationJumpTarget(
    parentAttachmentKey: String?,
    pageIndex: Int?,
    currentAttachmentKey: String?,
    candidates: List<AttachmentEntity>
): AnnotationJumpTarget {
    val page = pageIndex?.takeIf { it >= 0 } ?: return AnnotationJumpTarget.Unavailable
    val parentKey = parentAttachmentKey?.trim().orEmpty()
    if (parentKey.isEmpty()) return AnnotationJumpTarget.Unavailable
    if (parentKey == currentAttachmentKey) return AnnotationJumpTarget.SameAttachment(page)
    val owner = resolveAnnotationAttachment(parentKey, candidates)
        ?: return AnnotationJumpTarget.Unavailable
    return AnnotationJumpTarget.OtherAttachment(attachmentKey = owner.key, pageIndex = page)
}

/** The concrete action a split-pane annotation card tap must perform. */
internal sealed interface AnnotationTapAction {
    data class JumpToPage(val pageIndex: Int) : AnnotationTapAction
    data class OpenOtherAttachment(
        val attachment: AttachmentEntity,
        val pageIndex: Int
    ) : AnnotationTapAction
    data object Ignore : AnnotationTapAction
}

/**
 * Turns an ownership-aware [AnnotationJumpTarget] into the card's click action: same attachment
 * jumps in place, a sibling opens the owning attachment first at the annotation page, and an
 * unavailable target or a stale candidate list ignores the tap.
 */
internal fun annotationTapAction(
    jumpTarget: AnnotationJumpTarget,
    candidates: List<AttachmentEntity>
): AnnotationTapAction = when (jumpTarget) {
    is AnnotationJumpTarget.SameAttachment ->
        AnnotationTapAction.JumpToPage(jumpTarget.pageIndex)
    is AnnotationJumpTarget.OtherAttachment -> {
        val owner = candidates.firstOrNull { it.key == jumpTarget.attachmentKey }
        if (owner != null) {
            AnnotationTapAction.OpenOtherAttachment(owner, jumpTarget.pageIndex)
        } else {
            AnnotationTapAction.Ignore
        }
    }
    AnnotationJumpTarget.Unavailable -> AnnotationTapAction.Ignore
}

/**
 * Pages for an in-reader attachment switch: the source attachment's saved page comes from the
 * live session's `lastReadPage`, while the target opens at the explicit [targetPageIndex].
 */
internal data class PdfSwitchPagePlan(
    val sourcePageIndex: Int,
    val targetInitialPage: Int
)

internal fun planPdfAttachmentSwitch(
    sourceAttachment: AttachmentEntity,
    targetPageIndex: Int
): PdfSwitchPagePlan = PdfSwitchPagePlan(
    sourcePageIndex = sourceAttachment.lastReadPage.coerceAtLeast(0),
    targetInitialPage = targetPageIndex.coerceAtLeast(0)
)

/**
 * Session the reader shows after committing a switch to [targetAttachment]: the latest session is
 * kept (so toggles made while the download ran survive) and only the target's fields are replaced.
 * The target has not been shown yet, so it opens at the plan's target page and is not landed.
 */
internal fun switchedPdfSession(
    latestSession: PdfDocumentSession,
    targetAttachment: AttachmentEntity,
    filePath: String,
    alternateAttachments: List<AttachmentEntity>,
    pagePlan: PdfSwitchPagePlan,
    sessionGeneration: Long = latestSession.sessionGeneration
): PdfDocumentSession = latestSession.copy(
    activeAttachment = targetAttachment,
    filePath = filePath,
    alternateAttachments = alternateAttachments,
    initialPage = pagePlan.targetInitialPage,
    hasLanded = false,
    sessionGeneration = sessionGeneration
)

// -----------------------------------------------------------------------------
// Page-metric probe planning
// -----------------------------------------------------------------------------

/**
 * Pages whose size is probed synchronously before a document reports Ready. The probe starts at
 * the restore/visible page and walks its nearest neighbours, so opening page 300 of a scan no
 * longer pays for `openPage()` on the cover pages first.
 */
internal const val PDF_INITIAL_METRIC_PROBE_PAGES = 4

/**
 * Background metric probing is deliberately bounded to a window around the reading position.
 * A full-document sweep competes with visible-page renders on the single renderer thread and is
 * wasted for a 500-page scan the reader will never scroll through in one session. Pages inside
 * the window get exact heights early; pages outside it are probed on demand when their own
 * `PdfPageSheet` is composed, and [PdfPageRenderer.getPageAspectRatio] keeps a plausible
 * placeholder height until then.
 */
internal const val PDF_BACKGROUND_METRIC_PROBE_PAGES = 16

// -----------------------------------------------------------------------------
// Prefetch planning
// -----------------------------------------------------------------------------

/**
 * Plans which neighbour pages to warm, nearest first and forward before backward (the dominant
 * reading direction). [maxPages] is derived from the bitmap cache budget so prefetching never
 * evicts the page currently on screen.
 *
 * In two-page spread mode a "step" is a whole row: both pages of the next row are warmed before
 * the previous row, so the right-hand page of a spread is never left to render on demand.
 */
internal fun planPrefetchWindow(
    currentPageIndex: Int,
    pageCount: Int,
    isTwoPageSpread: Boolean,
    maxPages: Int
): List<Int> {
    if (pageCount <= 0 || maxPages <= 0) return emptyList()
    val anchor = currentPageIndex.coerceIn(0, pageCount - 1)
    val result = ArrayList<Int>(maxPages)
    if (isTwoPageSpread) {
        val currentRow = anchor / 2
        var rowOffset = 1
        while (result.size < maxPages && rowOffset <= pageCount) {
            val forwardLeft = (currentRow + rowOffset) * 2
            val backwardLeft = (currentRow - rowOffset) * 2
            if (forwardLeft >= pageCount && backwardLeft + 1 < 0) break
            addPrefetchCandidate(result, forwardLeft, pageCount, maxPages)
            addPrefetchCandidate(result, forwardLeft + 1, pageCount, maxPages)
            addPrefetchCandidate(result, backwardLeft, pageCount, maxPages)
            addPrefetchCandidate(result, backwardLeft + 1, pageCount, maxPages)
            rowOffset++
        }
    } else {
        var step = 1
        while (result.size < maxPages && step <= pageCount) {
            val forward = anchor + step
            if (forward in 0 until pageCount) {
                result += forward
            }
            if (result.size >= maxPages) break
            val backward = anchor - step
            if (backward in 0 until pageCount) {
                result += backward
            }
            step++
        }
    }
    return result
}

private fun addPrefetchCandidate(
    out: MutableList<Int>,
    pageIndex: Int,
    pageCount: Int,
    maxPages: Int
) {
    if (out.size >= maxPages) return
    if (pageIndex in 0 until pageCount && pageIndex !in out) {
        out += pageIndex
    }
}

/**
 * Minimum number of visible pages the prefetch budget must leave room for. Even in single-page
 * mode the next sheet is partially visible during scrolling, and a zoom tier upgrade briefly
 * holds the previous bitmap. Reserving one page (the old behaviour) let a two-page spread or a
 * high-resolution tier upgrade evict a page that was still on screen.
 */
internal const val PDF_VISIBLE_PAGE_RESERVE_MIN = 2

/** Hard cap on neighbour pages warmed per prefetch pass. */
internal const val PDF_MAX_PREFETCH_PAGES = 6

/**
 * 0-based page indices that are on screen for the current row. A two-page spread keeps both
 * pages of the row (defensively normalised to the row's left page); single-page mode returns
 * the anchor only.
 */
internal fun visiblePageIndicesForPrefetch(
    currentPageIndex: Int,
    pageCount: Int,
    isTwoPageSpread: Boolean
): List<Int> {
    if (pageCount <= 0) return emptyList()
    val anchor = currentPageIndex.coerceIn(0, pageCount - 1)
    if (!isTwoPageSpread) return listOf(anchor)
    val rowLeft = if (anchor % 2 == 0) anchor else anchor - 1
    return buildList(2) {
        add(rowLeft)
        if (rowLeft + 1 < pageCount) add(rowLeft + 1)
    }
}

/**
 * Number of neighbour pages that may be warmed without pushing a visible page out of the LRU.
 *
 * [visiblePageBytes] must be the largest estimated bitmap of the currently visible pages, not
 * just the centre page: mixed-size PDFs (cover, fold-outs, landscape pages) otherwise
 * under-estimate the per-page cost. At least [PDF_VISIBLE_PAGE_RESERVE_MIN] page slots are
 * always reserved regardless of [visiblePageCount], because a spread has two sheets and a tier
 * upgrade temporarily holds both the old and the new bitmap.
 *
 * Pure and integer-only so the budget can be unit-tested without Android's LruCache.
 */
internal fun planPrefetchPageCount(
    cacheCapacityBytes: Long,
    visiblePageBytes: Long,
    visiblePageCount: Int,
    maxPrefetchPages: Int = PDF_MAX_PREFETCH_PAGES
): Int {
    if (cacheCapacityBytes <= 0L || visiblePageBytes <= 0L || maxPrefetchPages <= 0) return 0
    val pagesThatFit = (cacheCapacityBytes / visiblePageBytes)
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()
    val reserved = visiblePageCount.coerceAtLeast(PDF_VISIBLE_PAGE_RESERVE_MIN)
    return (pagesThatFit - reserved).coerceIn(0, maxPrefetchPages)
}

/**
 * Trims a nearest-first prefetch candidate list to the bytes left after reserving the visible
 * pages. Each candidate is measured individually instead of assuming every page is the size of
 * the centre page, so a mixed-size document (cover, fold-out, landscape scan) cannot warm one
 * huge neighbour that evicts a visible bitmap.
 */
internal fun planPrefetchPagesWithinBudget(
    candidates: List<Int>,
    availableBytes: Long,
    pageBytes: (pageIndex: Int) -> Long
): List<Int> {
    if (candidates.isEmpty() || availableBytes <= 0L) return emptyList()
    var remaining = availableBytes
    val result = ArrayList<Int>(candidates.size)
    for (pageIndex in candidates) {
        val bytes = pageBytes(pageIndex).coerceAtLeast(0L)
        if (bytes > remaining) continue
        remaining -= bytes
        result += pageIndex
    }
    return result
}

/**
 * Order in which page sizes should be probed: outward from the page the reader opens on,
 * forward before backward, each page exactly once.
 *
 * [maxPages] bounds the work for the synchronous open probe and the bounded background window;
 * the default keeps the historical "cover every page once" contract used by the full sweep.
 */
internal fun planPageMetricProbeOrder(
    anchorPageIndex: Int,
    pageCount: Int,
    maxPages: Int = pageCount
): List<Int> {
    if (pageCount <= 0 || maxPages <= 0) return emptyList()
    val budget = maxPages.coerceAtMost(pageCount)
    val anchor = anchorPageIndex.coerceIn(0, pageCount - 1)
    val order = ArrayList<Int>(budget)
    order += anchor
    var offset = 1
    while (order.size < budget && offset < pageCount) {
        val forward = anchor + offset
        if (forward in 0 until pageCount) {
            order += forward
        }
        if (order.size >= budget) break
        val backward = anchor - offset
        if (backward in 0 until pageCount) {
            order += backward
        }
        offset++
    }
    return order
}

// -----------------------------------------------------------------------------
// Error presentation
// -----------------------------------------------------------------------------

internal enum class PdfErrorKind {
    MISSING,
    EMPTY,
    PASSWORD_PROTECTED,
    CORRUPTED
}

internal enum class PdfErrorPrimaryAction {
    REDOWNLOAD,
    RETRY_OPEN,
    OPEN_EXTERNAL
}

internal data class PdfErrorPresentation(
    val title: String,
    val detail: String,
    val primaryAction: PdfErrorPrimaryAction,
    val showRetryOpen: Boolean,
    val showRedownload: Boolean,
    val showOpenExternal: Boolean
)

/**
 * Classifies a renderer failure into the four user-facing error states.
 */
internal fun classifyPdfOpenException(error: Throwable): PdfErrorKind = when (error) {
    is PdfOpenException.PasswordProtectedException -> PdfErrorKind.PASSWORD_PROTECTED
    is PdfOpenException.FileMissingException -> PdfErrorKind.MISSING
    is PdfOpenException.EmptyFileException -> PdfErrorKind.EMPTY
    else -> PdfErrorKind.CORRUPTED
}

/**
 * Decides the copy and the button hierarchy for an error state.
 *
 * - Password-protected files can never be fixed by re-downloading, so "外部打开" becomes the
 *   primary action and "重试打开" is hidden.
 * - Missing/empty/corrupted caches are most often incomplete downloads: when the caller can
 *   re-download, that becomes the primary action and "重试打开" stays available as a secondary
 *   action (the file may have been replaced in place).
 * - "外部打开" is always offered as the last-resort read path (hard invariant).
 */
internal fun resolvePdfErrorPresentation(
    kind: PdfErrorKind,
    rawDetail: String?,
    canRedownload: Boolean,
    strings: AppStrings
): PdfErrorPresentation {
    val detail = rawDetail?.takeIf { it.isNotBlank() }
    val title: String
    val fallbackDetail: String
    when (kind) {
        PdfErrorKind.MISSING -> {
            title = strings[R.string.reader_pdf_error_missing_title]
            fallbackDetail = strings[R.string.reader_pdf_error_missing_detail]
        }

        PdfErrorKind.EMPTY -> {
            title = strings[R.string.reader_pdf_error_incomplete_title]
            fallbackDetail = strings[R.string.reader_pdf_error_incomplete_detail]
        }

        PdfErrorKind.PASSWORD_PROTECTED -> {
            title = strings[R.string.reader_pdf_error_password_title]
            fallbackDetail = strings[R.string.reader_pdf_error_password_detail]
        }

        PdfErrorKind.CORRUPTED -> {
            title = strings[R.string.reader_pdf_error_corrupted_title]
            fallbackDetail = strings[R.string.reader_pdf_error_corrupted_detail]
        }
    }
    val primaryAction = when {
        kind == PdfErrorKind.PASSWORD_PROTECTED -> PdfErrorPrimaryAction.OPEN_EXTERNAL
        canRedownload -> PdfErrorPrimaryAction.REDOWNLOAD
        else -> PdfErrorPrimaryAction.RETRY_OPEN
    }
    return PdfErrorPresentation(
        title = title,
        detail = detail ?: fallbackDetail,
        primaryAction = primaryAction,
        showRetryOpen = kind != PdfErrorKind.PASSWORD_PROTECTED,
        showRedownload = canRedownload && kind != PdfErrorKind.PASSWORD_PROTECTED,
        showOpenExternal = true
    )
}

/** Recovery actions offered below the primary button of the error card, in display order. */
internal enum class PdfErrorSecondaryAction(val labelRes: Int) {
    RETRY_OPEN(R.string.reader_pdf_viewer_error_retry_open_secondary),
    REDOWNLOAD(R.string.reader_pdf_viewer_error_redownload_secondary),
    OPEN_EXTERNAL(R.string.reader_pdf_viewer_error_open_external_secondary)
}

/**
 * Enabled secondary actions for [presentation], excluding whichever action is primary.
 * The order is fixed: retry open, re-download, open externally.
 */
internal fun secondaryErrorActions(
    presentation: PdfErrorPresentation
): List<PdfErrorSecondaryAction> = buildList {
    if (presentation.showRetryOpen &&
        presentation.primaryAction != PdfErrorPrimaryAction.RETRY_OPEN
    ) {
        add(PdfErrorSecondaryAction.RETRY_OPEN)
    }
    if (presentation.showRedownload &&
        presentation.primaryAction != PdfErrorPrimaryAction.REDOWNLOAD
    ) {
        add(PdfErrorSecondaryAction.REDOWNLOAD)
    }
    if (presentation.showOpenExternal &&
        presentation.primaryAction != PdfErrorPrimaryAction.OPEN_EXTERNAL
    ) {
        add(PdfErrorSecondaryAction.OPEN_EXTERNAL)
    }
}

/** Spoken label of an unrendered page sheet; [pageIndex] is zero-based. */
internal fun pdfPageLoadingAnnouncement(pageIndex: Int, strings: AppStrings): String =
    strings.format(R.string.reader_pdf_viewer_page_loading, pageIndex + 1)

// -----------------------------------------------------------------------------
// Landing page
// -----------------------------------------------------------------------------

/**
 * Page a document is opened at.
 *
 * Only a session that has not landed yet ([resumes] = false) starts at [initialPage]: the saved
 * page, or the annotation page the reader was opened from. Once the reader has reported a page,
 * every later document for the same attachment lands on [latestSessionPage], the page the
 * session holds for it, which `onPageChanged` and the reader's exit / switch / reload flushes
 * keep current. That covers the two paths that used to fall back to [initialPage] for every new
 * renderer:
 * - an Activity recreation (dark mode, font size, density or language change) rebuilt the reader
 *   with a fresh renderer, jumped back to the page the session was opened on, and wrote that page
 *   back 450ms later, discarding everything read in the session;
 * - an in-reader "重新下载" reopened the document at the same stale page.
 *
 * The viewer clamps the result to its page count.
 */
internal fun resolvePdfLandingPage(
    initialPage: Int,
    latestSessionPage: Int,
    resumes: Boolean
): Int = (if (resumes) latestSessionPage else initialPage).coerceAtLeast(0)

/** Landing page a reader bridge opens [session] on. */
internal fun resolveSessionLandingPage(session: PdfDocumentSession): Int =
    resolvePdfLandingPage(
        initialPage = session.initialPage,
        latestSessionPage = session.activeAttachment.lastReadPage,
        resumes = session.hasLanded
    )

/** Session published by a fresh open; it has not landed on the attachment yet. */
internal fun openedPdfSession(
    item: ItemEntity, attachment: AttachmentEntity, filePath: String,
    alternateAttachments: List<AttachmentEntity>, landingPage: Int?,
    showTwoPageSpread: Boolean, sessionGeneration: Long = 0L, openVerified: Boolean = true
): PdfDocumentSession = PdfDocumentSession(
    itemKey = item.key, itemTitle = item.title, activeAttachment = attachment, filePath = filePath,
    alternateAttachments = alternateAttachments,
    initialPage = landingPage ?: attachment.lastReadPage.coerceAtLeast(0),
    showSplitNotes = false, showTwoPageSpread = showTwoPageSpread,
    sessionGeneration = sessionGeneration, openVerified = openVerified
)

/**
 * Applies a reader page report to the session, or returns null when the report is for another
 * attachment. A page report for the active attachment marks the session as landed so a rebuilt or
 * redownloaded reader resumes the latest page instead of the open-time initial page.
 */
internal fun pdfSessionAfterPageReport(
    session: PdfDocumentSession?,
    attachmentKey: String,
    pageIndex: Int,
    totalPages: Int
): PdfDocumentSession? {
    val current = session ?: return null
    if (current.activeAttachment.key != attachmentKey) return null
    return current.copy(
        activeAttachment = current.activeAttachment.copy(
            lastReadPage = pageIndex,
            totalPages = if (totalPages > 0) totalPages else current.activeAttachment.totalPages
        ),
        hasLanded = true
    )
}

/**
 * Session after an in-reader redownload of the active attachment: follows the authoritative file
 * path and bumps `reloadToken` to reopen the renderer, without touching the landing page or the
 * landed flag so the reopened document resumes the page the user read to.
 */
internal fun redownloadedPdfSession(
    session: PdfDocumentSession?,
    attachmentKey: String,
    filePath: String
): PdfDocumentSession? {
    val current = session ?: return null
    if (current.activeAttachment.key != attachmentKey) return null
    return current.copy(
        filePath = filePath,
        reloadToken = current.reloadToken + 1L
    )
}

/** Destination a viewer lands on for a new renderer: a transfer for its target or its initial page. */
internal data class PdfViewerLanding(
    val transfer: PageTransferState?,
    val pageIndex: Int
)

internal fun resolvePdfViewerLanding(
    initialPage: Int,
    totalPages: Int,
    pendingTransfer: PageTransferState?,
    targetAttachmentKey: String
): PdfViewerLanding {
    val transfer = consumePageTransferForAttachment(pendingTransfer, targetAttachmentKey)
    val pageIndex = if (transfer != null) {
        mapTransferredPage(
            sourcePageIndex = transfer.sourcePageIndex,
            sourceTotalPages = transfer.sourceTotalPages,
            targetTotalPages = totalPages
        )
    } else {
        initialPage.coerceIn(0, totalPages - 1)
    }
    return PdfViewerLanding(transfer = transfer, pageIndex = pageIndex)
}

/**
 * Identity of the current renderer's attachment/file/reload generation. Changing any part must
 * flush the live page before the old renderer is dropped, including an in-reader reload.
 */
internal data class PdfPageFlushKey(
    val attachmentKey: String,
    val filePath: String,
    val reloadToken: Long,
    val sessionGeneration: Long = 0L
)

/**
 * Whether progress reported by [activeRenderer] may be persisted. A renderer may only write
 * progress after its initial landing scroll has settled: before that, the current page index
 * still belongs to the placeholder layout and would overwrite the saved page with 0. Identity
 * comparison makes every new renderer (reload, retry, attachment switch) wait again.
 */
internal fun shouldPersistPdfProgress(
    pageCount: Int,
    activeRenderer: Any?,
    settledRenderer: Any?
): Boolean = pageCount > 0 && activeRenderer != null && activeRenderer === settledRenderer

/**
 * Page the reader opens the target attachment on, and whether it must carry the current reading
 * position across. A source whose renderer has not settled its initial landing scroll has no
 * reading position to transfer: its page index is still the placeholder 0, so the target opens
 * at [targetSavedPage] and receives nothing, like an unrelated or unknown-count source.
 */
internal fun resolvePdfViewerSwitchPage(
    isProvenPair: Boolean,
    sourcePageIndex: Int,
    sourceTotalPages: Int,
    activeRenderer: Any?,
    settledRenderer: Any?,
    targetSavedPage: Int
): PdfBilingualSwitchPage {
    return resolveBilingualSwitchPage(
        isProvenPair = isProvenPair,
        sourcePageIndex = sourcePageIndex,
        sourceTotalPages = if (
            shouldPersistPdfProgress(sourceTotalPages, activeRenderer, settledRenderer)
        ) {
            sourceTotalPages
        } else {
            0
        },
        targetSavedPage = targetSavedPage
    )
}

/** Switch page and the page-transfer state to store for one in-reader attachment switch. */
internal data class PdfViewerAttachmentSwitchPlan(
    val switchPage: PdfBilingualSwitchPage,
    val pendingPageTransfer: PageTransferState?
)

/**
 * Plans a viewer attachment switch: only switches between the two sides of a proven automatic or
 * manual pair transfer the current page; every other target opens at its own saved page and
 * clears pendingPageTransfer.
 */
internal fun planPdfViewerAttachmentSwitch(
    current: AttachmentEntity,
    target: AttachmentEntity,
    candidates: List<AttachmentEntity>,
    manualPair: BilingualPairEntity? = null,
    currentPageIndex: Int,
    pageCount: Int,
    activeRenderer: Any?,
    settledRenderer: Any?
): PdfViewerAttachmentSwitchPlan {
    val isProvenPair = isProvenBilingualPairSwitch(
        current = current,
        target = target,
        candidates = candidates,
        manualPair = manualPair
    )
    val switchPage = resolvePdfViewerSwitchPage(
        isProvenPair = isProvenPair,
        sourcePageIndex = currentPageIndex,
        sourceTotalPages = pageCount,
        activeRenderer = activeRenderer,
        settledRenderer = settledRenderer,
        targetSavedPage = target.lastReadPage.coerceAtLeast(0)
    )
    val pendingPageTransfer = if (switchPage.transfersPage) {
        PageTransferState(
            targetAttachmentKey = target.key,
            sourcePageIndex = currentPageIndex,
            sourceTotalPages = pageCount
        )
    } else {
        null
    }
    return PdfViewerAttachmentSwitchPlan(
        switchPage = switchPage,
        pendingPageTransfer = pendingPageTransfer
    )
}

/**
 * Flushes the live page through the attachment's frozen callback only once the renderer has
 * pages and its initial landing scroll has settled.
 */
internal fun flushLivePdfPage(
    pageCount: Int,
    currentPageIndex: Int,
    activeRenderer: Any?,
    settledRenderer: Any?,
    onPageChanged: (Int, Int) -> Unit
) {
    if (shouldPersistPdfProgress(pageCount, activeRenderer, settledRenderer)) {
        onPageChanged(currentPageIndex, pageCount)
    }
}

// -----------------------------------------------------------------------------
// Top bar layout
// -----------------------------------------------------------------------------

internal const val PDF_TOPBAR_INLINE_CAPSULE_MIN_DP = 600
internal const val PDF_TOPBAR_TOGGLE_LABEL_MIN_DP = 520
internal const val PDF_TOPBAR_INLINE_CONTROLS_MIN_DP = 440

/**
 * Space policy for the translucent reader top bar. The PDF pane shrinks to 58% when the split
 * notes pane is open, so the bar must be able to shed low-frequency controls into the overflow
 * menu instead of squeezing the paper title.
 */
internal data class PdfTopBarLayout(
    val inlineBilingualCapsule: Boolean,
    val showToggleLabels: Boolean,
    val inlineModeToggles: Boolean,
    val inlineNightInvert: Boolean
)

internal fun resolvePdfTopBarLayout(paneWidthDp: Int, isExpandedScreen: Boolean): PdfTopBarLayout {
    val widthDp = paneWidthDp.coerceAtLeast(0)
    return PdfTopBarLayout(
        inlineBilingualCapsule = isExpandedScreen && widthDp >= PDF_TOPBAR_INLINE_CAPSULE_MIN_DP,
        showToggleLabels = widthDp >= PDF_TOPBAR_TOGGLE_LABEL_MIN_DP,
        inlineModeToggles = isExpandedScreen && widthDp >= PDF_TOPBAR_INLINE_CONTROLS_MIN_DP,
        inlineNightInvert = widthDp >= PDF_TOPBAR_INLINE_CONTROLS_MIN_DP
    )
}

/** Minimum width the paper title keeps, in dp at font scale 1. */
internal const val PDF_TOPBAR_MIN_TITLE_WIDTH_DP = 96f

/**
 * Widths (dp) of the top-bar building blocks at the current font scale, locale and device font.
 * The caller measures the label texts and passes every width in, so the title budget below never
 * has to guess a font.
 */
internal data class PdfTopBarWidths(
    /** Row padding, the back and overflow buttons, and the title's end padding. */
    val chromeDp: Float,
    /** The night-inversion icon button. */
    val nightInvertDp: Float,
    /** Original / Bilingual capsule including its trailing spacer. */
    val bilingualCapsuleDp: Float,
    /** Two-page spread toggle with its label, including its trailing spacer. */
    val twoPageToggleLabeledDp: Float,
    /** Two-page spread toggle reduced to its icon, including its trailing spacer. */
    val twoPageToggleIconOnlyDp: Float,
    /** Notes-and-annotations toggle with its label, including its trailing spacer. */
    val notesToggleLabeledDp: Float,
    /** Notes-and-annotations toggle reduced to its icon, including its trailing spacer. */
    val notesToggleIconOnlyDp: Float
)

/** Optional top-bar controls that exist for the document and window being shown. */
internal data class PdfTopBarControls(
    val bilingualCapsule: Boolean = false,
    val twoPageSpread: Boolean = false,
    val splitNotes: Boolean = false
)

/** Width the inline controls of this layout leave to the paper title. */
internal fun PdfTopBarLayout.titleWidthDp(
    paneWidthDp: Int,
    widths: PdfTopBarWidths,
    controls: PdfTopBarControls
): Float {
    var used = widths.chromeDp
    if (inlineBilingualCapsule && controls.bilingualCapsule) used += widths.bilingualCapsuleDp
    if (inlineModeToggles) {
        if (controls.twoPageSpread) {
            used += if (showToggleLabels) widths.twoPageToggleLabeledDp else widths.twoPageToggleIconOnlyDp
        }
        if (controls.splitNotes) {
            used += if (showToggleLabels) widths.notesToggleLabeledDp else widths.notesToggleIconOnlyDp
        }
    }
    if (inlineNightInvert) used += widths.nightInvertDp
    return paneWidthDp - used
}

/**
 * Space policy with a paper-title budget.
 *
 * [resolvePdfTopBarLayout] above decides by width thresholds alone; they were tuned for Chinese
 * labels at font scale 1, while a Row measures the inline controls before the weighted title and
 * leaves the title only the remainder. On an 840dp pane at 200% text with a bilingual PDF the
 * English controls take about 830dp (Roboto metrics) and the title gets about 9dp.
 *
 * This overload starts from that layout and, only while the title would stay under
 * [PDF_TOPBAR_MIN_TITLE_WIDTH_DP] x [fontScale] (the title is sp-sized, so its floor grows with
 * the text), sheds controls in order of rising cost - each one stays reachable:
 * 1. toggle labels: the mode toggles stay inline as icons (still described for TalkBack). This is
 *    the cheapest step - every control stays where it is and the bar keeps its single row - so it
 *    is tried first;
 * 2. the Original / Bilingual capsule: it moves to the second row, as on narrower panes,
 * 3. the mode toggles: they move to the overflow menu,
 * 4. night inversion: it moves to the overflow menu.
 *
 * With the real control widths and a system font scale of at most 2, steps 3 and 4 are a
 * fallback for unusual panes (a custom font, a wider toggle) rather than part of the normal
 * range: a pane wide enough to inline the icon toggles (440dp) has 196dp of title left once the
 * labels and the capsule are gone, and the floor at 2x is 192dp.
 *
 * A layout whose title already clears the floor is returned unchanged, so every Chinese layout
 * on an expanded screen keeps its current shape. A null [widths] (the labels could not be
 * measured) keeps the threshold layout.
 */
internal fun resolvePdfTopBarLayout(
    paneWidthDp: Int,
    isExpandedScreen: Boolean,
    widths: PdfTopBarWidths?,
    controls: PdfTopBarControls,
    fontScale: Float = 1f
): PdfTopBarLayout {
    var layout = resolvePdfTopBarLayout(paneWidthDp, isExpandedScreen)
    if (widths == null) return layout

    val minTitleWidthDp = PDF_TOPBAR_MIN_TITLE_WIDTH_DP * fontScale.coerceAtLeast(1f)
    fun fits(candidate: PdfTopBarLayout): Boolean =
        candidate.titleWidthDp(paneWidthDp, widths, controls) >= minTitleWidthDp

    if (fits(layout)) return layout
    val hasModeToggle = controls.twoPageSpread || controls.splitNotes

    if (layout.inlineModeToggles && hasModeToggle && layout.showToggleLabels) {
        layout = layout.copy(showToggleLabels = false)
        if (fits(layout)) return layout
    }
    if (layout.inlineBilingualCapsule && controls.bilingualCapsule) {
        layout = layout.copy(inlineBilingualCapsule = false)
        if (fits(layout)) return layout
    }
    if (layout.inlineModeToggles && hasModeToggle) {
        layout = layout.copy(inlineModeToggles = false)
        if (fits(layout)) return layout
    }
    return if (layout.inlineNightInvert) layout.copy(inlineNightInvert = false) else layout
}
