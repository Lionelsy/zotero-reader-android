package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.runtime.saveable.Saver

internal const val PAGE_TRANSFER_SAVE_VERSION = "v1"
internal const val PAGE_TRANSFER_MAX_PAGES = 1_000_000
private const val PAGE_TRANSFER_MAX_KEY_LENGTH = 256

private fun isValidPageTransfer(transfer: PageTransferState): Boolean {
    val key = transfer.targetAttachmentKey
    return key.isNotBlank() &&
        key.length <= PAGE_TRANSFER_MAX_KEY_LENGTH &&
        key.none { it.isWhitespace() || it.isISOControl() } &&
        transfer.sourceTotalPages in 1..PAGE_TRANSFER_MAX_PAGES &&
        transfer.sourcePageIndex in 0 until transfer.sourceTotalPages
}

/**
 * Encodes [version, sessionToken, targetAttachmentKey, sourcePageIndex, sourceTotalPages].
 * A null transfer, a blank sessionToken or an invalid state encodes to an empty list (which
 * restores as null). The sessionToken is [PdfViewerLandingSessionToken.token] (a non-sensitive
 * random UUID).
 */
internal fun encodePageTransferState(
    transfer: PageTransferState?,
    sessionToken: String
): List<String> {
    if (transfer == null || sessionToken.isBlank() || !isValidPageTransfer(transfer)) return emptyList()
    return listOf(
        PAGE_TRANSFER_SAVE_VERSION,
        sessionToken,
        transfer.targetAttachmentKey,
        transfer.sourcePageIndex.toString(),
        transfer.sourceTotalPages.toString()
    )
}

private fun parseNonNegativeInt(raw: String): Int? {
    if (raw.isEmpty() || raw.any { it !in '0'..'9' }) return null
    return raw.toIntOrNull()
}

/**
 * Strict decoding: any mismatch in length, version, token, field format or range returns null
 * (malformed, out-of-range, old-version, foreign-token (non-configuration destroy / process
 * death / another ViewModel) and blank-token payloads are all rejected).
 */
internal fun decodePageTransferState(
    encoded: List<String>,
    sessionToken: String
): PageTransferState? {
    if (encoded.size != 5) return null
    if (encoded[0] != PAGE_TRANSFER_SAVE_VERSION) return null
    if (sessionToken.isBlank() || encoded[1].isBlank() || encoded[1] != sessionToken) return null
    val key = encoded[2]
    val sourcePageIndex = parseNonNegativeInt(encoded[3]) ?: return null
    val sourceTotalPages = parseNonNegativeInt(encoded[4]) ?: return null
    val transfer = PageTransferState(
        targetAttachmentKey = key,
        sourcePageIndex = sourcePageIndex,
        sourceTotalPages = sourceTotalPages
    )
    return transfer.takeIf(::isValidPageTransfer)
}

/** Saver factory with an injectable session token (production wiring and JVM same/foreign-token tests). */
internal fun pendingPageTransferSaver(
    sessionToken: String
): Saver<PageTransferState?, List<String>> = Saver(
    save = { transfer -> encodePageTransferState(transfer, sessionToken) },
    restore = { encoded -> decodePageTransferState(encoded, sessionToken) }
)
