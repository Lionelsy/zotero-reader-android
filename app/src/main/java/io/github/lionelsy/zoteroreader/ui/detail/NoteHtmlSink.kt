package io.github.lionelsy.zoteroreader.ui.detail

/** Write-only sink for sanitized note HTML; base64 payloads are streamed through [writeBase64]. */
internal interface NoteHtmlSink {
    fun append(c: Char): NoteHtmlSink
    fun append(text: CharSequence): NoteHtmlSink
    fun append(text: CharSequence, start: Int, end: Int): NoteHtmlSink
    fun append(chars: CharArray, start: Int, end: Int): NoteHtmlSink   // end exclusive
    /** Writes standard padded RFC 4648 base64 (no line breaks). Counting sink only adds length. */
    fun writeBase64(bytes: ByteArray): NoteHtmlSink
}

/**
 * @param base64ChunkObserver optional internal observation seam: invoked once per produced chunk
 *   with its char length; production passes null (no behavior change).
 */
internal class StringBuilderNoteHtmlSink(
    private val builder: StringBuilder,
    private val base64ChunkObserver: ((Int) -> Unit)? = null
) : NoteHtmlSink {
    private var chunkBuffer: CharArray? = null

    override fun append(c: Char): NoteHtmlSink { builder.append(c); return this }
    override fun append(text: CharSequence): NoteHtmlSink { builder.append(text); return this }
    override fun append(text: CharSequence, start: Int, end: Int): NoteHtmlSink {
        builder.append(text, start, end); return this
    }
    override fun append(chars: CharArray, start: Int, end: Int): NoteHtmlSink {
        builder.append(chars, start, end - start)   // JDK 3rd arg is length, not end
        return this
    }
    override fun writeBase64(bytes: ByteArray): NoteHtmlSink {
        val buffer = chunkBuffer ?: CharArray(NOTE_BASE64_CHUNK_CHARS).also { chunkBuffer = it }
        encodeStandardBase64Chunks(bytes, buffer) { chars, len ->
            base64ChunkObserver?.invoke(len)
            builder.append(chars, 0, len)
        }
        return this
    }
}

internal class CountingNoteHtmlSink : NoteHtmlSink {
    var count: Long = 0L
        private set
    var hasNonWhitespace: Boolean = false
        private set

    override fun append(c: Char): NoteHtmlSink {
        count += 1L
        if (!hasNonWhitespace && !c.isWhitespace()) hasNonWhitespace = true
        return this
    }
    override fun append(text: CharSequence): NoteHtmlSink = appendRange(text, 0, text.length)
    override fun append(text: CharSequence, start: Int, end: Int): NoteHtmlSink = appendRange(text, start, end)
    override fun append(chars: CharArray, start: Int, end: Int): NoteHtmlSink = appendRange(chars, start, end)

    private fun appendRange(source: CharSequence, start: Int, end: Int): NoteHtmlSink {
        count += (end - start).toLong()
        if (!hasNonWhitespace) {
            var i = start
            while (i < end) {
                if (!source[i].isWhitespace()) { hasNonWhitespace = true; break }
                i++
            }
        }
        return this
    }

    // E-P15-3：CharArray 不实现 CharSequence，必须有独立重载（否则 append(chars,start,end) 类型不匹配）
    private fun appendRange(source: CharArray, start: Int, end: Int): NoteHtmlSink {
        count += (end - start).toLong()
        if (!hasNonWhitespace) {
            for (i in start until end) {
                if (!source[i].isWhitespace()) { hasNonWhitespace = true; break }
            }
        }
        return this
    }
    override fun writeBase64(bytes: ByteArray): NoteHtmlSink {
        if (bytes.isNotEmpty()) {
            count += 4L * ((bytes.size.toLong() + 2L) / 3L)
            hasNonWhitespace = true
        }
        return this
    }
}

/** 12,288 bytes = 4096 three-byte groups -> 16,384 base64 chars, aligned to group boundaries. */
internal const val NOTE_BASE64_CHUNK_BYTES = 12_288
internal const val NOTE_BASE64_CHUNK_CHARS = 16_384
private const val NOTE_BASE64_ALPHABET =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

/**
 * Streams RFC 4648 standard padded base64 of [bytes] in chunks of at most
 * [NOTE_BASE64_CHUNK_CHARS] chars; each chunk calls [onChunk] with the reusable [buffer].
 * Empty input emits nothing. Bit-identical to Base64.getEncoder().encodeToString(bytes).
 */
internal fun encodeStandardBase64Chunks(
    bytes: ByteArray,
    buffer: CharArray = CharArray(NOTE_BASE64_CHUNK_CHARS),
    onChunk: (CharArray, Int) -> Unit
) {
    require(buffer.size >= NOTE_BASE64_CHUNK_CHARS) { "base64 chunk buffer too small" }
    val totalGroups = bytes.size / 3
    var group = 0
    while (group < totalGroups) {
        val groupsThisChunk = minOf(NOTE_BASE64_CHUNK_BYTES / 3, totalGroups - group)
        var out = 0
        var i = group * 3
        val end = i + groupsThisChunk * 3
        while (i < end) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            val b2 = bytes[i + 2].toInt() and 0xFF
            buffer[out++] = NOTE_BASE64_ALPHABET[b0 ushr 2]
            buffer[out++] = NOTE_BASE64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)]
            buffer[out++] = NOTE_BASE64_ALPHABET[((b1 and 0x0F) shl 2) or (b2 ushr 6)]
            buffer[out++] = NOTE_BASE64_ALPHABET[b2 and 0x3F]
            i += 3
        }
        onChunk(buffer, out)
        group += groupsThisChunk
    }
    when (bytes.size - totalGroups * 3) {
        1 -> {
            val b0 = bytes[bytes.size - 1].toInt() and 0xFF
            buffer[0] = NOTE_BASE64_ALPHABET[b0 ushr 2]
            buffer[1] = NOTE_BASE64_ALPHABET[(b0 and 0x03) shl 4]
            buffer[2] = '='
            buffer[3] = '='
            onChunk(buffer, 4)
        }
        2 -> {
            val b0 = bytes[bytes.size - 2].toInt() and 0xFF
            val b1 = bytes[bytes.size - 1].toInt() and 0xFF
            buffer[0] = NOTE_BASE64_ALPHABET[b0 ushr 2]
            buffer[1] = NOTE_BASE64_ALPHABET[((b0 and 0x03) shl 4) or (b1 ushr 4)]
            buffer[2] = NOTE_BASE64_ALPHABET[(b1 and 0x0F) shl 2]
            buffer[3] = '='
            onChunk(buffer, 4)
        }
    }
}
