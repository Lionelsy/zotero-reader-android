package io.github.lionelsy.zoteroreader.ui.detail

private val RAW_TEXT_TAG_NAMES = listOf(
    "script", "style", "textarea", "title", "xmp", "iframe", "noembed", "noframes"
) // 最长 8 字符；与 NoteHtmlSanitizer.RAW_TEXT_BLOCK_TAGS 对齐
private const val MAX_RAW_TEXT_TAG_NAME_CHARS = 8
// 实现用等价字符常量：NUL = 0.toChar()，FORM_FEED = 12.toChar()（即 U+0000 / U+000C）。
private val NUL_CHAR: Char = 0.toChar()
private val FORM_FEED_CHAR: Char = 12.toChar()

private sealed interface AttributeScan { data class Closed(val end: Int) : AttributeScan; data object Unclosed : AttributeScan }
private sealed interface TagScan {
    data class Closed(val end: Int, val rawTextTag: String?) : TagScan
    data class Malformed(val resumeAt: Int) : TagScan
    data object Unclosed : TagScan
}

/**
 * Single-pass, linear plain-text fallback tag stripper (no regular expressions, no backtracking).
 *
 * Tag boundaries are aligned with `NoteHtmlSanitizer`: a tag starts only at `<` plus an ASCII
 * letter or `</` plus an ASCII letter; quoted attribute values may contain `>`/`<`; comments,
 * declarations and the eight raw-text elements are skipped; unclosed tags or quotes and every
 * other bare `<` stay literal text. Newlines for `<br>` and block-closing tags are added by the
 * caller, not here.
 */
internal fun stripNoteHtmlTagsForPlainText(html: CharSequence): String {
    val n = html.length
    if (n == 0) return ""
    val out = StringBuilder(n)
    val nameScratch = StringBuilder(MAX_RAW_TEXT_TAG_NAME_CHARS)
    var i = 0
    while (i < n) {
        val c = html[i]
        if (c != '<') {
            val start = i
            i++
            while (i < n && html[i] != '<') i++
            appendRange(out, html, start, i)
            continue
        }
        if (i + 1 >= n) { out.append('<'); i++; continue }
        when (html[i + 1]) {
            '!' -> i = if (i + 3 < n && html[i + 2] == '-' && html[i + 3] == '-')
                skipHtmlComment(html, i + 4) else skipDeclaration(html, i + 2)
            '?' -> i = skipDeclaration(html, i + 2)
            '/' -> if (i + 2 < n && isAsciiLetter(html[i + 2])) {
                when (val tag = scanEndTag(html, i)) {
                    is TagScan.Closed -> i = tag.end
                    TagScan.Unclosed -> { appendRange(out, html, i, n); i = n }
                    is TagScan.Malformed -> { appendRange(out, html, i, tag.resumeAt); i = tag.resumeAt }
                }
            } else { out.append('<'); i++ }
            else -> if (isAsciiLetter(html[i + 1])) {
                when (val tag = scanStartTag(html, i, nameScratch)) {
                    is TagScan.Closed -> {
                        val raw = tag.rawTextTag
                        i = if (raw != null) skipRawTextElement(html, tag.end, raw) else tag.end
                    }
                    is TagScan.Malformed -> { appendRange(out, html, i, tag.resumeAt); i = tag.resumeAt }
                    TagScan.Unclosed -> { appendRange(out, html, i, n); i = n }
                }
            } else { out.append('<'); i++ }
        }
    }
    return out.toString()
}

private fun scanStartTag(html: CharSequence, lt: Int, scratch: StringBuilder): TagScan {
    val n = html.length
    scratch.setLength(0); var tooLong = false; var i = lt + 1
    while (i < n) {
        val c = html[i]
        if (c == '<') return TagScan.Malformed(i)
        if (c == NUL_CHAR) { i++; continue } // NUL：与 sanitizer 一样跳过（不写入名字）
        if (isHtmlWhitespace(c) || c == '/' || c == '>') {
            val raw = if (!tooLong && scratch.length <= MAX_RAW_TEXT_TAG_NAME_CHARS)
                rawTextTagName(scratch) else null
            return when (val tail = scanAttributes(html, i)) {
                is AttributeScan.Closed -> TagScan.Closed(tail.end, raw)
                AttributeScan.Unclosed -> TagScan.Unclosed
            }
        }
        if (!tooLong) {
            if (scratch.length >= MAX_RAW_TEXT_TAG_NAME_CHARS) tooLong = true
            else scratch.append(asciiLower(c))
        }
        i++
    }
    return TagScan.Unclosed // EOF 前无分隔符：未闭合，保留余下文本（sanitizer 侧会丢弃）
}

private fun scanEndTag(html: CharSequence, lt: Int): TagScan {
    val n = html.length; var i = lt + 2
    while (i < n) {
        val c = html[i]
        if (c == NUL_CHAR) { i++; continue }
        if (isHtmlWhitespace(c) || c == '/' || c == '>' || c == '<') break
        i++
    }
    if (i >= n) return TagScan.Unclosed
    return when (val tail = scanAttributes(html, i)) {
        is AttributeScan.Closed -> TagScan.Closed(tail.end, null)
        AttributeScan.Unclosed -> TagScan.Unclosed
    }
}

private fun scanAttributes(html: CharSequence, from: Int): AttributeScan {
    val n = html.length; var i = from
    while (i < n) {
        val c = html[i]
        if (c == NUL_CHAR || isHtmlWhitespace(c)) { i++; continue }
        if (c == '>') return AttributeScan.Closed(i + 1)
        if (c == '/') { i++; if (i < n && html[i] == '>') return AttributeScan.Closed(i + 1); continue }
        // 属性名：到 ws / '/' / '>' / '='；'<' 属名字一部分（对齐 parseTagAttributes）
        while (i < n) {
            val ch = html[i]
            if (ch == NUL_CHAR) { i++; continue }
            if (isHtmlWhitespace(ch) || ch == '/' || ch == '>' || ch == '=') break
            i++
        }
        if (i >= n) return AttributeScan.Unclosed
        while (i < n) { val ch = html[i]; if (ch == NUL_CHAR || isHtmlWhitespace(ch)) i++ else break }
        if (i >= n) return AttributeScan.Unclosed
        if (html[i] != '=') continue
        i++
        while (i < n) { val ch = html[i]; if (ch == NUL_CHAR || isHtmlWhitespace(ch)) i++ else break }
        if (i >= n) return AttributeScan.Unclosed
        when (val q = html[i]) {
            '"', '\'' -> {
                i++; var closed = false
                while (i < n) { val v = html[i]; if (v == q) { i++; closed = true; break }; i++ }
                if (!closed) return AttributeScan.Unclosed
            }
            '>' -> Unit // 空值；外层在同一 '>' 闭合
            else -> while (i < n) {
                val v = html[i]
                if (v == NUL_CHAR) { i++; continue }
                if (isHtmlWhitespace(v) || v == '>') break
                i++
            }
        }
    }
    return AttributeScan.Unclosed
}

private fun skipHtmlComment(html: CharSequence, from: Int): Int {
    val n = html.length; var i = from
    while (i < n) {
        if (html[i] == '-' && i + 1 < n && html[i + 1] == '-') {
            if (i + 2 < n && html[i + 2] == '>') return i + 3
            if (i + 3 < n && html[i + 2] == '!' && html[i + 3] == '>') return i + 4
        }
        i++
    }
    return n
}

private fun skipDeclaration(html: CharSequence, from: Int): Int {
    val n = html.length; var i = from
    while (i < n) { if (html[i] == '>') return i + 1; i++ }
    return n
}

private fun skipRawTextElement(html: CharSequence, from: Int, tagNameLower: String): Int {
    val n = html.length; var i = from
    while (i < n) {
        while (i < n && html[i] != '<') i++
        if (i >= n) return n
        val lt = i
        if (lt + 2 + tagNameLower.length <= n && html[lt + 1] == '/' &&
            matchesAsciiIgnoreCaseRange(html, lt + 2, tagNameLower)) {
            val after = lt + 2 + tagNameLower.length
            if (after >= n) return n
            val b = html[after]
            if (isHtmlWhitespace(b) || b == '/' || b == '>') {
                return when (val tail = scanAttributes(html, after)) {
                    is AttributeScan.Closed -> tail.end
                    AttributeScan.Unclosed -> n
                }
            }
        }
        i = lt + 1
    }
    return n
}

private fun rawTextTagName(scratch: StringBuilder): String? {
    for (tag in RAW_TEXT_TAG_NAMES) {
        if (scratch.length != tag.length) continue
        var same = true
        for (k in tag.indices) if (scratch[k] != tag[k]) { same = false; break }
        if (same) return tag
    }
    return null
}

private fun matchesAsciiIgnoreCaseRange(html: CharSequence, offset: Int, lower: String): Boolean {
    for (k in lower.indices) if (asciiLower(html[offset + k]) != lower[k]) return false
    return true
}

private fun appendRange(out: StringBuilder, html: CharSequence, start: Int, end: Int) {
    if (html is String) out.append(html, start, end)
    else { var k = start; while (k < end) { out.append(html[k]); k++ } }
}

private fun isHtmlWhitespace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == FORM_FEED_CHAR

private fun isAsciiLetter(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'

private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') (c.code + ('a'.code - 'A'.code)).toChar() else c
