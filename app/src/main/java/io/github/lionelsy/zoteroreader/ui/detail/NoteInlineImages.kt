package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.data.notes.NoteImageFormat
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import io.github.lionelsy.zoteroreader.domain.isValidNoteImageAttachmentKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** Bounds applied while turning locally resolved note images into inline data URIs. */
internal data class NoteImageInlineLimits(
    val maxBytesPerImage: Long = 5L * 1024L * 1024L,
    val maxTotalBytes: Long = 20L * 1024L * 1024L,
    val maxPixelsPerImage: Long = 16_000_000L,
    val maxTotalPixels: Long = 16_000_000L,
    val maxImages: Int = 32
)

/**
 * Per-render accounting for inline note images. Every occurrence counts against the byte, pixel
 * and image budgets, so the same attachment repeated many times cannot grow the HTML without
 * bound. Reaching any total budget exhausts the budget: later keyed images are omitted.
 */
internal class NoteInlineImageBudget {
    var imageCount: Int = 0
        private set
    var totalBytes: Long = 0L
        private set
    var totalPixels: Long = 0L
        private set
    var isExhausted: Boolean = false
        private set

    internal fun reserve(bytes: Long, pixels: Long, limits: NoteImageInlineLimits): Boolean {
        if (isExhausted) return false
        if (limits.maxImages <= 0 ||
            imageCount >= limits.maxImages ||
            limits.maxTotalBytes < 0L ||
            bytes < 0L ||
            totalBytes > limits.maxTotalBytes - bytes ||
            limits.maxTotalPixels < 0L ||
            pixels < 0L ||
            totalPixels > limits.maxTotalPixels - pixels
        ) {
            isExhausted = true
            return false
        }
        imageCount += 1
        totalBytes += bytes
        totalPixels += pixels
        return true
    }
}

/** Per-document bookkeeping shared by the single-pass sanitizer while it inlines images. */
internal class NoteInlineImageCollector(
    val inlineImages: Map<String, NoteImageLocalResult>,
    val limits: NoteImageInlineLimits
) {
    val referencedKeys: LinkedHashSet<String> = LinkedHashSet()
    val inlinedKeys: MutableList<String> = ArrayList()
    val omittedKeys: MutableList<String> = ArrayList()
    val budget: NoteInlineImageBudget = NoteInlineImageBudget()

    /**
     * True when any surviving `<img>` carries a `data-attachment-key` attribute, even when the key
     * is malformed and never added to the key lists. Used so language detection ignores generated
     * fallback copy for every keyed image shape.
     */
    var hasKeyedImageMarkup: Boolean = false
}

/** User-facing category for a keyed note image that could not be inlined. */
internal enum class NoteInlineImageFallbackKind {
    UNAVAILABLE,
    OVERSIZED
}

/**
 * Maps a local resolution failure to the placeholder category shown in the note. Budget and size
 * failures are reported as oversized; missing, deleted, unsupported and unreadable local sources
 * share the unavailable placeholder.
 */
internal fun noteImageFallbackKind(reason: NoteImageUnavailableReason): NoteInlineImageFallbackKind =
    when (reason) {
        NoteImageUnavailableReason.IMAGE_TOO_LARGE,
        NoteImageUnavailableReason.IMAGE_TOO_MANY_PIXELS,
        NoteImageUnavailableReason.TOTAL_BYTES_EXCEEDED,
        NoteImageUnavailableReason.TOO_MANY_IMAGES -> NoteInlineImageFallbackKind.OVERSIZED
        else -> NoteInlineImageFallbackKind.UNAVAILABLE
    }

internal sealed interface NoteInlineImageAttempt {
    data class Inlined(val dataUri: String) : NoteInlineImageAttempt
    data class Omitted(val kind: NoteInlineImageFallbackKind) : NoteInlineImageAttempt
}

internal sealed interface NoteInlineImageDecision {
    data class Inlined(val mimeType: NoteImageMime, val bytes: ByteArray) : NoteInlineImageDecision
    data class Omitted(val kind: NoteInlineImageFallbackKind) : NoteInlineImageDecision
}

/**
 * Validates one locally resolved image and returns either the bytes to inline (with their
 * detected MIME type) or the placeholder category explaining why it was omitted. The MIME type
 * and pixel dimensions come from the bytes themselves (magic bytes), never from metadata or the
 * note, and every occurrence must fit the budgets. The validation/limit/reserve order is
 * unchanged; unlike [attemptInlineNoteImage] this never encodes bytes.
 */
internal fun decideInlineNoteImage(
    available: NoteImageLocalResult.Available,
    limits: NoteImageInlineLimits,
    budget: NoteInlineImageBudget
): NoteInlineImageDecision {
    val bytes = available.bytes
    if (bytes.isEmpty()) {
        return NoteInlineImageDecision.Omitted(NoteInlineImageFallbackKind.UNAVAILABLE)
    }
    val header = NoteImageFormat.inspect(bytes)
        ?: return NoteInlineImageDecision.Omitted(NoteInlineImageFallbackKind.UNAVAILABLE)
    if (header.mimeType != available.mimeType) {
        return NoteInlineImageDecision.Omitted(NoteInlineImageFallbackKind.UNAVAILABLE)
    }
    if (header.width <= 0 || header.height <= 0) {
        return NoteInlineImageDecision.Omitted(NoteInlineImageFallbackKind.UNAVAILABLE)
    }
    val pixels = header.width.toLong() * header.height.toLong()
    if (pixels <= 0L) {
        return NoteInlineImageDecision.Omitted(NoteInlineImageFallbackKind.UNAVAILABLE)
    }
    if (bytes.size.toLong() > limits.maxBytesPerImage || pixels > limits.maxPixelsPerImage) {
        return NoteInlineImageDecision.Omitted(NoteInlineImageFallbackKind.OVERSIZED)
    }
    if (!budget.reserve(bytes.size.toLong(), pixels, limits)) {
        return NoteInlineImageDecision.Omitted(NoteInlineImageFallbackKind.OVERSIZED)
    }
    return NoteInlineImageDecision.Inlined(header.mimeType, bytes)
}

/**
 * Compatibility wrapper: validates one locally resolved image and returns either a
 * CSP-compatible bitmap data URI or the placeholder category explaining why it was omitted.
 * Output stays byte-identical to the original single-pass encoder.
 */
internal fun attemptInlineNoteImage(
    available: NoteImageLocalResult.Available,
    limits: NoteImageInlineLimits,
    budget: NoteInlineImageBudget
): NoteInlineImageAttempt = when (val decision = decideInlineNoteImage(available, limits, budget)) {
    is NoteInlineImageDecision.Inlined -> NoteInlineImageAttempt.Inlined(
        "data:${decision.mimeType.value};base64," + Base64.getEncoder().encodeToString(decision.bytes)
    )
    is NoteInlineImageDecision.Omitted -> NoteInlineImageAttempt.Omitted(decision.kind)
}

/** Single streaming emission point: bytes go straight to sink.writeBase64, never a whole data URI string. */
internal fun appendInlineImageDataUri(
    output: NoteHtmlSink,
    mimeType: NoteImageMime,
    bytes: ByteArray
) {
    output.append(" src=\"data:")
    output.append(mimeType.value)
    output.append(";base64,")
    output.writeBase64(bytes)
    output.append('"')
}

/** Compatibility wrapper: the data URI when inlined, or null when omitted. */
internal fun tryInlineNoteImage(
    available: NoteImageLocalResult.Available,
    limits: NoteImageInlineLimits,
    budget: NoteInlineImageBudget
): String? =
    (attemptInlineNoteImage(available, limits, budget) as? NoteInlineImageAttempt.Inlined)?.dataUri

private const val MAX_AUTHORED_DATA_URI_HEADER_CHARS = 64

/**
 * Validates an author-supplied inline `data:` image source before it reaches the rendered note.
 *
 * The author controls the whole URI, so the declared MIME type is only a claim: only PNG, JPEG,
 * GIF and WebP are accepted, the payload is decoded within the per-image byte budget, its bytes
 * must parse as the declared format (or be a tiny complete signature-only fixture), and its
 * dimensions must fit the per-image pixel limit and the shared per-render image budget. The
 * returned source is always rebuilt as canonical standard base64, so the authored parameter
 * spelling can never smuggle markup into the attribute. SVG and every unsupported format, as
 * well as malformed or oversized payloads, return null and leave the image without a source.
 */
internal fun validatedAuthoredInlineImageDataUri(
    rawSrc: String,
    limits: NoteImageInlineLimits,
    budget: NoteInlineImageBudget
): String? {
    val normalized = decodeMinimalEntities(rawSrc).filterNot {
        it.isWhitespace() || it.code < 0x20 || it.code == 0x7F
    }
    if (normalized.length < 6 || !normalized.regionMatches(0, "data:", 0, 5, ignoreCase = true)) {
        return null
    }
    val comma = normalized.indexOf(',')
    if (comma < 0 || comma - 5 > MAX_AUTHORED_DATA_URI_HEADER_CHARS) return null
    val headerParts = normalized.substring(5, comma).split(';')
    if (headerParts.isEmpty()) return null
    val declaredMime = when (headerParts[0].trim().lowercase(Locale.US)) {
        "image/png" -> NoteImageMime.PNG
        "image/jpeg", "image/jpg" -> NoteImageMime.JPEG
        "image/gif" -> NoteImageMime.GIF
        "image/webp" -> NoteImageMime.WEBP
        else -> return null
    }
    var isBase64 = false
    for (index in 1 until headerParts.size) {
        if (headerParts[index].trim().equals("base64", ignoreCase = true)) {
            isBase64 = true
        }
    }
    val maxBytes = limits.maxBytesPerImage
    if (maxBytes <= 0L) return null
    val payload = normalized.substring(comma + 1)
    val bytes = if (isBase64) {
        decodeBoundedBase64Payload(payload, maxBytes) ?: return null
    } else {
        decodeBoundedPercentPayload(payload, maxBytes) ?: return null
    }
    return validateAuthoredImageBytes(bytes, declaredMime, limits, budget)
}

private fun decodeBoundedBase64Payload(payload: String, maxBytes: Long): ByteArray? {
    if (payload.isEmpty()) return null
    val maxEncodedChars: Long = if (maxBytes >= (Int.MAX_VALUE.toLong() / 4L) * 3L) {
        Long.MAX_VALUE
    } else {
        ((maxBytes + 2L) / 3L) * 4L
    }
    if (payload.length.toLong() > maxEncodedChars) return null
    for (ch in payload) {
        val isBase64Char =
            ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '+' || ch == '/' || ch == '='
        if (!isBase64Char) return null
    }
    val decoded = try {
        Base64.getDecoder().decode(payload)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (decoded.isEmpty() || decoded.size.toLong() > maxBytes) return null
    return decoded
}

private fun decodeBoundedPercentPayload(payload: String, maxBytes: Long): ByteArray? {
    if (payload.isEmpty()) return null
    val initialCapacity = minOf(maxBytes, 64L * 1024L).toInt().coerceAtLeast(32)
    val out = ByteArrayOutputStream(initialCapacity)
    var index = 0
    while (index < payload.length) {
        val ch = payload[index]
        if (ch == '%') {
            if (index + 2 >= payload.length) return null
            val high = hexDigitValue(payload[index + 1])
            val low = hexDigitValue(payload[index + 2])
            if (high < 0 || low < 0) return null
            if (out.size().toLong() + 1L > maxBytes) return null
            out.write((high shl 4) or low)
            index += 3
        } else {
            val codePoint = payload.codePointAt(index)
            index += Character.charCount(codePoint)
            if (codePoint < 0x80) {
                if (out.size().toLong() + 1L > maxBytes) return null
                out.write(codePoint)
            } else {
                val encoded = String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
                if (out.size().toLong() + encoded.size.toLong() > maxBytes) return null
                out.write(encoded)
            }
        }
    }
    val bytes = out.toByteArray()
    return bytes.takeIf { it.isNotEmpty() }
}

private fun hexDigitValue(ch: Char): Int = when (ch) {
    in '0'..'9' -> ch - '0'
    in 'a'..'f' -> ch - 'a' + 10
    in 'A'..'F' -> ch - 'A' + 10
    else -> -1
}

private fun validateAuthoredImageBytes(
    bytes: ByteArray,
    declaredMime: NoteImageMime,
    limits: NoteImageInlineLimits,
    budget: NoteInlineImageBudget
): String? {
    val header = NoteImageFormat.inspect(bytes)
    val pixels: Long
    val resolvedMime: NoteImageMime
    if (header != null) {
        if (header.mimeType != declaredMime) return null
        if (header.width <= 0 || header.height <= 0) return null
        pixels = header.width.toLong() * header.height.toLong()
        if (pixels <= 0L) return null
        resolvedMime = header.mimeType
    } else {
        // Tiny signature-only fixture (e.g. an 8-byte PNG signature): no decodable pixels.
        val signatureMime = NoteImageFormat.signatureMimeType(bytes) ?: return null
        if (signatureMime != declaredMime) return null
        pixels = 0L
        resolvedMime = signatureMime
    }
    if (bytes.size.toLong() > limits.maxBytesPerImage || pixels > limits.maxPixelsPerImage) {
        return null
    }
    if (!budget.reserve(bytes.size.toLong(), pixels, limits)) return null
    val encoded = Base64.getEncoder().encodeToString(bytes)
    return "data:${resolvedMime.value};base64,$encoded"
}

internal data class NoteResolvedInlineImages(
    val results: Map<String, NoteImageLocalResult>,
    val fingerprint: String
) {
    companion object {
        val EMPTY = NoteResolvedInlineImages(emptyMap(), "")
    }
}

/**
 * Deterministic cache-key component for the locally resolved image state of one note. Keys are
 * sorted so map insertion order never changes the result, while availability, content bytes,
 * MIME type, dimensions and unavailable reasons all change it.
 */
internal fun noteImageRenderFingerprint(results: Map<String, NoteImageLocalResult>): String {
    if (results.isEmpty()) return ""
    val digest = MessageDigest.getInstance("SHA-256")
    for (key in results.keys.sorted()) {
        val result = results.getValue(key)
        digest.update(byteArrayOf(0x4B)) // 'K'
        updateFingerprintString(digest, key)
        when (result) {
            is NoteImageLocalResult.Available -> {
                digest.update(byteArrayOf(0x41)) // 'A'
                updateFingerprintString(digest, result.attachmentKey)
                updateFingerprintString(digest, result.mimeType.name)
                updateFingerprintInt(digest, result.width)
                updateFingerprintInt(digest, result.height)
                digest.update(MessageDigest.getInstance("SHA-256").digest(result.bytes))
            }
            is NoteImageLocalResult.Unavailable -> {
                digest.update(byteArrayOf(0x55)) // 'U'
                updateFingerprintString(digest, result.attachmentKey)
                updateFingerprintString(digest, result.reason.name)
            }
        }
    }
    return toLowerHex(digest.digest())
}

private fun updateFingerprintString(digest: MessageDigest, value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    updateFingerprintInt(digest, bytes.size)
    digest.update(bytes)
}

private fun updateFingerprintInt(digest: MessageDigest, value: Int) {
    digest.update((value ushr 24).toByte())
    digest.update((value ushr 16).toByte())
    digest.update((value ushr 8).toByte())
    digest.update(value.toByte())
}

private const val LOWER_HEX_DIGITS = "0123456789abcdef"

private fun toLowerHex(bytes: ByteArray): String {
    val out = StringBuilder(bytes.size * 2)
    for (byte in bytes) {
        val value = byte.toInt() and 0xFF
        out.append(LOWER_HEX_DIGITS[value ushr 4])
        out.append(LOWER_HEX_DIGITS[value and 0x0F])
    }
    return out.toString()
}

/**
 * True when [rawHtml] could contain a keyed note image. Kept consistent with
 * [resolveNoteInlineImages]'s early return so the WebView can stay synchronous for plain notes.
 */
internal fun noteRawHtmlMayReferenceImages(rawHtml: String): Boolean =
    rawHtml.isNotEmpty() &&
        rawHtml.length <= MAX_NOTE_HTML_SANITIZE_CHARS &&
        rawHtml.contains("data-attachment-key", ignoreCase = true)

/** Valid attachment keys referenced by surviving `<img>` tags, deduplicated in document order. */
internal fun noteImageAttachmentKeys(rawHtml: String, strings: AppStrings): List<String> =
    sanitizeNoteHtmlWithImages(rawHtml = rawHtml, strings = strings).referencedImageKeys

/**
 * Resolves the keyed images of one note through the local-only image service. The service is
 * only asked about keys that survive sanitization, in document order, once per unique key, and
 * never more than the inline image budget allows. Failures degrade to an empty resolution so a
 * rendering path can never leak exception text or block the note.
 *
 * An [OutOfMemoryError] anywhere in the resolution degrades to [NoteResolvedInlineImages.EMPTY]
 * and records one fixed, sanitized diagnostic through [notifyImageResolveOutOfMemory];
 * cancellation is rethrown before any diagnostic and other errors propagate unchanged.
 */
internal suspend fun resolveNoteInlineImages(
    rawHtml: String,
    imageService: NoteImageLocalService?,
    strings: AppStrings,
    limits: NoteImageInlineLimits = NoteImageInlineLimits(),
    onOutOfMemory: () -> Unit = ::recordNoteImageResolveOutOfMemory
): NoteResolvedInlineImages = try {
    resolveNoteInlineImagesUnguarded(
        rawHtml = rawHtml,
        imageService = imageService,
        strings = strings,
        limits = limits
    )
} catch (ce: CancellationException) {
    throw ce
} catch (_: OutOfMemoryError) {
    currentCoroutineContext().ensureActive()
    notifyImageResolveOutOfMemory(onOutOfMemory)
    NoteResolvedInlineImages.EMPTY
}

/**
 * Best-effort OOM diagnostic hook shared by [resolveNoteInlineImages] and the outer dispatch
 * boundary of `resolveNoteInlineImagesForRender`. Only [OutOfMemoryError] from the callback is
 * swallowed; cancellation and other errors still propagate.
 */
internal fun notifyImageResolveOutOfMemory(onOutOfMemory: () -> Unit) {
    try {
        onOutOfMemory()
    } catch (_: OutOfMemoryError) {
        // Diagnostic recording is best-effort; cancellation and other errors still propagate.
    }
}

private suspend fun resolveNoteInlineImagesUnguarded(
    rawHtml: String,
    imageService: NoteImageLocalService?,
    strings: AppStrings,
    limits: NoteImageInlineLimits
): NoteResolvedInlineImages {
    if (imageService == null || !noteRawHtmlMayReferenceImages(rawHtml)) {
        return NoteResolvedInlineImages.EMPTY
    }
    val keys = noteImageAttachmentKeys(rawHtml, strings)
        .take(limits.maxImages.coerceAtLeast(0))
    if (keys.isEmpty()) return NoteResolvedInlineImages.EMPTY

    val resolvedRaw: Map<String, NoteImageLocalResult> = try {
        imageService.resolve(keys)
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        return NoteResolvedInlineImages.EMPTY
    }

    val normalized = LinkedHashMap<String, NoteImageLocalResult>(keys.size)
    for (key in keys) {
        val result = resolvedRaw[key]
        normalized[key] = if (result != null && result.attachmentKey == key) {
            result
        } else {
            NoteImageLocalResult.Unavailable(key, NoteImageUnavailableReason.MISSING_ATTACHMENT)
        }
    }
    return NoteResolvedInlineImages(
        results = normalized,
        fingerprint = noteImageRenderFingerprint(normalized)
    )
}
