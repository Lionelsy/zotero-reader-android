package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.data.notes.NoteImageFormat
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import io.github.lionelsy.zoteroreader.domain.isValidNoteImageAttachmentKey
import kotlinx.coroutines.CancellationException
import java.security.MessageDigest
import java.util.Base64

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
}

/**
 * Validates one locally resolved image and returns a CSP-compatible bitmap data URI, or null
 * when it must be omitted. The MIME type and pixel dimensions come from the bytes themselves
 * (magic bytes), never from metadata or the note, and every occurrence must fit the budgets.
 */
internal fun tryInlineNoteImage(
    available: NoteImageLocalResult.Available,
    limits: NoteImageInlineLimits,
    budget: NoteInlineImageBudget
): String? {
    val bytes = available.bytes
    if (bytes.isEmpty()) return null
    if (bytes.size.toLong() > limits.maxBytesPerImage) return null
    val header = NoteImageFormat.inspect(bytes) ?: return null
    if (header.mimeType != available.mimeType) return null
    if (header.width <= 0 || header.height <= 0) return null
    val pixels = header.width.toLong() * header.height.toLong()
    if (pixels <= 0L || pixels > limits.maxPixelsPerImage) return null
    if (!budget.reserve(bytes.size.toLong(), pixels, limits)) return null
    val encoded = Base64.getEncoder().encodeToString(bytes)
    return "data:${header.mimeType.value};base64,$encoded"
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
 */
internal suspend fun resolveNoteInlineImages(
    rawHtml: String,
    imageService: NoteImageLocalService?,
    strings: AppStrings,
    limits: NoteImageInlineLimits = NoteImageInlineLimits()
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
