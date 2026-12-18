package io.github.lionelsy.zoteroreader.data.notes

import io.github.lionelsy.zoteroreader.domain.NoteImageMime

/** Format and pixel dimensions read from an image header; the MIME type always comes from bytes. */
internal data class NoteImageHeader(
    val mimeType: NoteImageMime,
    val width: Int,
    val height: Int
)

/**
 * Pure-Kotlin magic-byte and header parser for the bitmaps note images may render. It never
 * trusts a content type from metadata and never allocates by declared dimensions: only the small
 * fixed headers are inspected, and malformed or truncated data simply yields `null`.
 */
internal object NoteImageFormat {

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    )

    /** Signature-only payloads are accepted only for tiny fixtures without decodable pixels. */
    internal const val MAX_SIGNATURE_ONLY_BYTES = 16

    fun inspect(bytes: ByteArray): NoteImageHeader? {
        if (bytes.isEmpty()) return null
        return parsePng(bytes)
            ?: parseJpeg(bytes)
            ?: parseGif(bytes)
            ?: parseWebp(bytes)
    }

    /**
     * Returns the format whose complete magic signature [bytes] carries when the payload is tiny
     * enough to hold only that signature (no decodable dimensions). Used exclusively for the legacy
     * signature-only note image fixture; anything with a parseable header goes through [inspect].
     */
    fun signatureMimeType(bytes: ByteArray): NoteImageMime? {
        if (bytes.isEmpty() || bytes.size > MAX_SIGNATURE_ONLY_BYTES) return null
        if (bytes.size >= PNG_SIGNATURE.size &&
            PNG_SIGNATURE.indices.all { bytes[it] == PNG_SIGNATURE[it] }
        ) {
            return NoteImageMime.PNG
        }
        if (bytes.size >= 3 && u8(bytes, 0) == 0xFF && u8(bytes, 1) == 0xD8 && u8(bytes, 2) == 0xFF) {
            return NoteImageMime.JPEG
        }
        if (bytes.size >= 6) {
            val header = String(bytes, 0, 6, Charsets.US_ASCII)
            if (header == "GIF87a" || header == "GIF89a") return NoteImageMime.GIF
        }
        if (bytes.size >= 12 && matchesAscii(bytes, 0, "RIFF") && matchesAscii(bytes, 8, "WEBP")) {
            return NoteImageMime.WEBP
        }
        return null
    }

    private fun parsePng(bytes: ByteArray): NoteImageHeader? {
        // Signature (8) + IHDR length (4) + "IHDR" (4) + width (4) + height (4).
        if (bytes.size < 24) return null
        for (index in PNG_SIGNATURE.indices) {
            if (bytes[index] != PNG_SIGNATURE[index]) return null
        }
        if (readU32Be(bytes, 8) != 13L) return null
        if (bytes[12] != 'I'.code.toByte() ||
            bytes[13] != 'H'.code.toByte() ||
            bytes[14] != 'D'.code.toByte() ||
            bytes[15] != 'R'.code.toByte()
        ) {
            return null
        }
        val width = readU32Be(bytes, 16)
        val height = readU32Be(bytes, 20)
        if (width !in 1L..Int.MAX_VALUE.toLong() || height !in 1L..Int.MAX_VALUE.toLong()) {
            return null
        }
        return NoteImageHeader(NoteImageMime.PNG, width.toInt(), height.toInt())
    }

    private fun parseJpeg(bytes: ByteArray): NoteImageHeader? {
        if (bytes.size < 4) return null
        if (u8(bytes, 0) != 0xFF || u8(bytes, 1) != 0xD8 || u8(bytes, 2) != 0xFF) return null
        var pos = 2
        while (pos < bytes.size) {
            if (u8(bytes, pos) != 0xFF) return null
            while (pos < bytes.size && u8(bytes, pos) == 0xFF) pos++
            if (pos >= bytes.size) return null
            val marker = u8(bytes, pos)
            pos++
            when {
                marker == 0x00 || marker == 0xD8 || marker == 0xD9 || marker == 0xDA -> return null
                marker == 0x01 || marker in 0xD0..0xD7 -> continue
                else -> {
                    if (bytes.size - pos < 2) return null
                    val length = readU16Be(bytes, pos)
                    if (length < 2 || length > bytes.size - pos) return null
                    val isStartOfFrame = marker in 0xC0..0xCF &&
                        marker != 0xC4 && marker != 0xC8 && marker != 0xCC
                    if (isStartOfFrame) {
                        if (length < 7) return null
                        val height = readU16Be(bytes, pos + 3)
                        val width = readU16Be(bytes, pos + 5)
                        if (width <= 0 || height <= 0) return null
                        return NoteImageHeader(NoteImageMime.JPEG, width, height)
                    }
                    pos += length
                }
            }
        }
        return null
    }

    private fun parseGif(bytes: ByteArray): NoteImageHeader? {
        if (bytes.size < 10) return null
        val header = String(bytes, 0, 6, Charsets.US_ASCII)
        if (header != "GIF87a" && header != "GIF89a") return null
        val width = readU16Le(bytes, 6)
        val height = readU16Le(bytes, 8)
        if (width <= 0 || height <= 0) return null
        return NoteImageHeader(NoteImageMime.GIF, width, height)
    }

    private fun parseWebp(bytes: ByteArray): NoteImageHeader? {
        if (bytes.size < 20) return null
        if (!matchesAscii(bytes, 0, "RIFF") || !matchesAscii(bytes, 8, "WEBP")) return null
        val chunkSize = readU32Le(bytes, 16)
        if (chunkSize > bytes.size.toLong() - 20L) return null
        val payload = 20
        return when {
            matchesAscii(bytes, 12, "VP8X") -> {
                if (chunkSize < 10L) return null
                val width = 1 + readU24Le(bytes, payload + 4)
                val height = 1 + readU24Le(bytes, payload + 7)
                if (width <= 0 || height <= 0) return null
                NoteImageHeader(NoteImageMime.WEBP, width, height)
            }
            matchesAscii(bytes, 12, "VP8L") -> {
                if (chunkSize < 5L) return null
                if (u8(bytes, payload) != 0x2F) return null
                val bits = readU32Le(bytes, payload + 1)
                val width = (bits and 0x3FFFL).toInt() + 1
                val height = ((bits shr 14) and 0x3FFFL).toInt() + 1
                if (width <= 0 || height <= 0) return null
                NoteImageHeader(NoteImageMime.WEBP, width, height)
            }
            matchesAscii(bytes, 12, "VP8 ") -> {
                if (chunkSize < 10L) return null
                if (u8(bytes, payload + 3) != 0x9D ||
                    u8(bytes, payload + 4) != 0x01 ||
                    u8(bytes, payload + 5) != 0x2A
                ) {
                    return null
                }
                val width = readU16Le(bytes, payload + 6) and 0x3FFF
                val height = readU16Le(bytes, payload + 8) and 0x3FFF
                if (width <= 0 || height <= 0) return null
                NoteImageHeader(NoteImageMime.WEBP, width, height)
            }
            else -> null
        }
    }

    private fun matchesAscii(bytes: ByteArray, offset: Int, expected: String): Boolean {
        if (offset < 0 || bytes.size - offset < expected.length) return false
        for (index in expected.indices) {
            if ((bytes[offset + index].toInt() and 0xFF) != expected[index].code) return false
        }
        return true
    }

    private fun u8(bytes: ByteArray, offset: Int): Int = bytes[offset].toInt() and 0xFF

    private fun readU16Be(bytes: ByteArray, offset: Int): Int =
        (u8(bytes, offset) shl 8) or u8(bytes, offset + 1)

    private fun readU16Le(bytes: ByteArray, offset: Int): Int =
        u8(bytes, offset) or (u8(bytes, offset + 1) shl 8)

    private fun readU24Le(bytes: ByteArray, offset: Int): Int =
        u8(bytes, offset) or (u8(bytes, offset + 1) shl 8) or (u8(bytes, offset + 2) shl 16)

    private fun readU32Be(bytes: ByteArray, offset: Int): Long =
        (u8(bytes, offset).toLong() shl 24) or
            (u8(bytes, offset + 1).toLong() shl 16) or
            (u8(bytes, offset + 2).toLong() shl 8) or
            u8(bytes, offset + 3).toLong()

    private fun readU32Le(bytes: ByteArray, offset: Int): Long =
        u8(bytes, offset).toLong() or
            (u8(bytes, offset + 1).toLong() shl 8) or
            (u8(bytes, offset + 2).toLong() shl 16) or
            (u8(bytes, offset + 3).toLong() shl 24)
}
