package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.isValidNoteImageAttachmentKey
import io.github.lionelsy.zoteroreader.util.ExternalPdfOpener
import java.util.Locale

/**
 * Single-pass, linear-time HTML sanitizer for Zotero notes.
 *
 * The input is tokenized once with a cursor that only moves forward. Text nodes are copied
 * verbatim except for NUL removal and literal `<` safety escaping; tags are parsed with HTML5
 * attribute transitions (including attributes glued to a closing quote), filtered against a strict
 * allowlist, and reconstructed canonically. Dangerous elements are skipped linearly without ever
 * running a regex over the whole document.
 */
internal const val MAX_NOTE_HTML_SANITIZE_CHARS = 1_048_576
internal const val MAX_FALLBACK_PLAIN_CHARS = 200_000

private const val MAX_TAG_NAME_CHARS = 64
private const val MAX_ATTRIBUTE_NAME_CHARS = 64
private const val MAX_CLASS_ATTRIBUTE_CHARS = 256
private const val MAX_TITLE_ATTRIBUTE_CHARS = 512
internal const val MAX_ALT_ATTRIBUTE_CHARS = 1024
private const val MAX_ANCHOR_IDENTIFIER_CHARS = 128
internal const val MAX_NOTE_IN_PAGE_ANCHOR_FRAGMENT_CHARS = 128

private val NOTE_IN_PAGE_ANCHOR_REGEX = Regex("""^#[A-Za-z0-9_.:-]{1,128}$""")

internal fun isSafeNoteInPageAnchorFragment(fragment: String): Boolean {
    if (fragment.length !in 2..(MAX_NOTE_IN_PAGE_ANCHOR_FRAGMENT_CHARS + 1)) return false
    return NOTE_IN_PAGE_ANCHOR_REGEX.matches(fragment)
}

private val ALLOWED_NOTE_TAGS = setOf(
    "p", "br", "hr", "div", "span", "a", "img",
    "h1", "h2", "h3", "h4", "h5", "h6",
    "ul", "ol", "li", "blockquote", "pre", "code",
    "table", "thead", "tbody", "tfoot", "tr", "th", "td", "caption", "colgroup", "col",
    "em", "strong", "b", "i", "u", "s", "del", "ins", "sub", "sup", "mark", "small", "big",
    "cite", "q", "abbr", "dl", "dt", "dd", "figure", "figcaption",
    "kbd", "samp", "var", "ruby", "rt", "rp", "center"
)

private val VOID_NOTE_TAGS = setOf("br", "hr", "img", "col")

private val RAW_TEXT_BLOCK_TAGS = setOf(
    "script", "style", "textarea", "title", "xmp", "iframe", "noembed", "noframes"
)

private val VOID_DANGEROUS_BLOCK_TAGS = setOf("embed", "frame")

// HTML5 acknowledges a trailing solidus only on foreign elements, so `<svg/>` and `<math/>`
// are empty elements while `<script/>` and the other HTML block tags still open a container.
private val SELF_CLOSING_FOREIGN_BLOCK_TAGS = setOf("svg", "math")

private val BLOCK_DROP_TAGS = RAW_TEXT_BLOCK_TAGS + setOf(
    "object", "applet", "frameset", "noscript", "template", "svg", "math", "head",
    "canvas", "video", "audio", "dialog", "select", "option", "optgroup", "button",
    "plaintext", "embed", "frame"
)

private val GLOBAL_ALLOWED_ATTRIBUTES = setOf(
    "class", "title", "id", "style", "lang", "dir", "data-zoterood-note-notice"
)

private val TABLE_CELL_ATTRIBUTES = setOf("colspan", "rowspan", "align", "valign", "width")

private val TAG_ALLOWED_ATTRIBUTES: Map<String, Set<String>> = mapOf(
    "a" to setOf("href", "name"),
    "img" to setOf("src", "alt", "width", "height", "data-attachment-key"),
    "td" to TABLE_CELL_ATTRIBUTES,
    "th" to TABLE_CELL_ATTRIBUTES,
    "table" to setOf("width", "border", "cellpadding", "cellspacing"),
    "col" to setOf("span", "width"),
    "colgroup" to setOf("span", "width"),
    "ol" to setOf("start", "type"),
    "li" to setOf("start", "type")
)

private val SAFE_CLASS_REGEX = Regex("""^[A-Za-z0-9 _-]{0,256}$""")
private val SAFE_IDENTIFIER_REGEX = Regex("""^[A-Za-z0-9_.:-]{1,128}$""")
private val SAFE_NUMBER_OR_PERCENT_REGEX = Regex("""^[0-9]{1,6}(?:\.[0-9]{1,3})?%?$""")
private val SAFE_DIGITS_REGEX = Regex("""^[0-9]{1,4}$""")
private val SAFE_INTEGER_REGEX = Regex("""^-?[0-9]{1,6}$""")
private val SAFE_CSS_VALUE_REGEX = Regex("""^[A-Za-z0-9#%.,()\s-]+$""")
private val UNSAFE_CSS_TOKEN_REGEX = Regex(
    """(?:url|expression|import|behavior|javascript|vbscript)""",
    RegexOption.IGNORE_CASE
)

private val ALLOWED_INLINE_STYLE_PROPERTIES = setOf(
    "color",
    "background-color",
    "font-weight",
    "font-style",
    "text-decoration",
    "text-decoration-line",
    "text-align",
    "font-size",
    "vertical-align",
    "border",
    "border-collapse",
    "border-color",
    "border-style",
    "border-width",
    "padding",
    "padding-left",
    "padding-right",
    "padding-top",
    "padding-bottom",
    "margin",
    "margin-left",
    "margin-right",
    "margin-top",
    "margin-bottom",
    "white-space",
    "word-break",
    "line-height",
    "text-indent"
)
private const val MAX_INLINE_STYLE_VALUE_CHARS = 80
private const val MAX_INLINE_STYLE_PROPERTY_CHARS = 32

private val RGB_COLOR_REGEX = Regex(
    """rgba?\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*(?:,\s*(?:0|1|0?\.\d+)\s*)?\)""",
    RegexOption.IGNORE_CASE
)
private val HEX_COLOR_REGEX = Regex("""#([0-9a-fA-F]{3}|[0-9a-fA-F]{6})""")

private const val DARK_THEME_MIN_READABLE_TEXT_LUMINANCE = 0.32
private const val DARK_THEME_LIGHT_BACKGROUND_LUMINANCE = 0.55
private const val DARK_THEME_NEUTRAL_BACKGROUND_LUMINANCE = 0.78
private const val DARK_THEME_MAX_NEUTRAL_CHROMA = 0.08
private const val DARK_THEME_DARK_BACKGROUND_LUMINANCE = 0.22
private const val DARK_THEME_FORCED_TEXT_COLOR = "#181A1F"
private const val DARK_THEME_FORCED_LIGHT_TEXT_COLOR = "#F5F7FA"

private val ALLOWED_LANG_VALUES = mapOf(
    "en" to "en",
    "en-us" to "en-US",
    "zh" to "zh",
    "zh-cn" to "zh-CN",
    "zh-hans" to "zh-Hans",
    "zh-hant" to "zh-Hant",
    "ja" to "ja",
    "ko" to "ko"
)
private val ALLOWED_DIR_VALUES = mapOf("ltr" to "ltr", "rtl" to "rtl", "auto" to "auto")
private val ALLOWED_ALIGN_VALUES = setOf("left", "right", "center", "justify")
private val ALLOWED_VALIGN_VALUES = setOf("top", "middle", "bottom", "baseline")
private val ALLOWED_LIST_TYPE_VALUES = setOf(
    "1", "a", "A", "i", "I", "disc", "circle", "square",
    "decimal", "lower-alpha", "upper-alpha", "lower-roman", "upper-roman"
)

private val NAMED_ENTITY_REPLACEMENTS = listOf(
    "&colon;" to ":",
    "&tab;" to "\t",
    "&newline;" to "\n",
    "&amp;" to "&",
    "&quot;" to "\"",
    "&apos;" to "'"
)

private class RawAttribute(val name: String, val value: String)

private sealed interface StartTagHeader {
    data class Valid(val name: String, val attributesStart: Int) : StartTagHeader
    data class Malformed(val resumeAt: Int) : StartTagHeader
}

private class ParsedTagAttributes(
    val nextIndex: Int,
    val closed: Boolean,
    val attributes: List<RawAttribute>,
    val selfClosing: Boolean = false
)

private class ParsedEndTag(
    val name: String,
    val nextIndex: Int,
    val closed: Boolean
)

internal data class SanitizedNoteHtmlWithImages(
    val html: String,
    val referencedImageKeys: List<String>,
    val inlinedImageKeys: List<String>,
    val omittedImageKeys: List<String>,
    val hasKeyedImageMarkup: Boolean = false
)

internal data class NoteSanitizedImageMetadata(
    val referencedImageKeys: List<String>,
    val inlinedImageKeys: List<String>,
    val omittedImageKeys: List<String>,
    val hasKeyedImageMarkup: Boolean
)

internal fun sanitizeNoteHtml(
    rawHtml: String,
    darkTheme: Boolean = false,
    strings: AppStrings
): String = sanitizeNoteHtmlWithImages(
    rawHtml = rawHtml,
    darkTheme = darkTheme,
    strings = strings
).html

internal fun oversizedNoteFallback(rawHtml: String, strings: AppStrings): String =
    strings.format(
        R.string.reader_note_web_view_oversized_plain_text_html,
        escapeHtml(rawHtml.take(MAX_FALLBACK_PLAIN_CHARS))
    )

/** Empty rawHtml writes no characters; over-limit input writes the legacy oversized fallback (empty metadata); everything else is sanitized linearly into [output]. */
internal fun sanitizeNoteHtmlWithImagesInto(
    output: NoteHtmlSink,
    rawHtml: String,
    darkTheme: Boolean = false,
    strings: AppStrings,
    inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
    imageLimits: NoteImageInlineLimits = NoteImageInlineLimits(),
    emitImageFallbacks: Boolean = false
): NoteSanitizedImageMetadata {
    if (rawHtml.isEmpty()) {
        return NoteSanitizedImageMetadata(emptyList(), emptyList(), emptyList(), hasKeyedImageMarkup = false)
    }
    if (rawHtml.length > MAX_NOTE_HTML_SANITIZE_CHARS) {
        output.append(oversizedNoteFallback(rawHtml, strings))
        return NoteSanitizedImageMetadata(emptyList(), emptyList(), emptyList(), hasKeyedImageMarkup = false)
    }
    val framing = splitStoredNoticeBoundary(rawHtml)
    val bodyHtml = framing.bodyOf(rawHtml)
    val collector = NoteInlineImageCollector(inlineImages = inlineImages, limits = imageLimits)
    if (framing.hasPrefix) output.append(framing.prefix)
    sanitizeNoteHtmlLinearInto(
        output = output,
        rawHtml = bodyHtml,
        darkTheme = darkTheme,
        inlineCollector = collector,
        strings = strings,
        emitImageFallbacks = emitImageFallbacks
    )
    if (framing.hasSuffix) output.append(framing.suffix)
    return NoteSanitizedImageMetadata(
        referencedImageKeys = collector.referencedKeys.toList(),
        inlinedImageKeys = collector.inlinedKeys.toList(),
        omittedImageKeys = collector.omittedKeys.toList(),
        hasKeyedImageMarkup = collector.hasKeyedImageMarkup
    )
}

internal fun sanitizeNoteHtmlWithImages(
    rawHtml: String,
    darkTheme: Boolean = false,
    strings: AppStrings,
    inlineImages: Map<String, NoteImageLocalResult> = emptyMap(),
    imageLimits: NoteImageInlineLimits = NoteImageInlineLimits(),
    emitImageFallbacks: Boolean = false
): SanitizedNoteHtmlWithImages {
    if (rawHtml.isEmpty()) {
        return SanitizedNoteHtmlWithImages("", emptyList(), emptyList(), emptyList())
    }
    if (rawHtml.length > MAX_NOTE_HTML_SANITIZE_CHARS) {
        return SanitizedNoteHtmlWithImages(
            oversizedNoteFallback(rawHtml, strings),
            emptyList(),
            emptyList(),
            emptyList()
        )
    }
    // Normal path: exact counting pass through the same sanitizer semantics as the write pass.
    // emitImageFallbacks is forwarded unchanged so fallback wrapping and alt double escaping are
    // counted when htmlToSafePlainTextFallback asks for them.
    val counter = CountingNoteHtmlSink()
    sanitizeNoteHtmlWithImagesInto(
        output = counter,
        rawHtml = rawHtml,
        darkTheme = darkTheme,
        strings = strings,
        inlineImages = inlineImages,
        imageLimits = imageLimits,
        emitImageFallbacks = emitImageFallbacks
    )
    val exact = counter.count
    val out = StringBuilder(exact.toInt())
    val metadata = sanitizeNoteHtmlWithImagesInto(
        output = StringBuilderNoteHtmlSink(out),
        rawHtml = rawHtml,
        darkTheme = darkTheme,
        strings = strings,
        inlineImages = inlineImages,
        imageLimits = imageLimits,
        emitImageFallbacks = emitImageFallbacks
    )
    return SanitizedNoteHtmlWithImages(
        html = out.toString(),
        referencedImageKeys = metadata.referencedImageKeys,
        inlinedImageKeys = metadata.inlinedImageKeys,
        omittedImageKeys = metadata.omittedImageKeys,
        hasKeyedImageMarkup = metadata.hasKeyedImageMarkup
    )
}

/**
 * Retained for callers that sanitized tag segments directly. The linear sanitizer already walks
 * the whole document; this entry point runs the same single-pass tokenizer.
 */
internal fun sanitizeTagAttributes(html: String, darkTheme: Boolean): String {
    if (html.isEmpty()) return ""
    return sanitizeNoteHtmlLinear(
        html,
        darkTheme,
        NoteInlineImageCollector(inlineImages = emptyMap(), limits = NoteImageInlineLimits())
    )
}

private fun sanitizeNoteHtmlLinear(
    rawHtml: String,
    darkTheme: Boolean,
    inlineCollector: NoteInlineImageCollector,
    strings: AppStrings? = null,
    emitImageFallbacks: Boolean = false
): String {
    val out = StringBuilder(rawHtml.length)
    sanitizeNoteHtmlLinearInto(
        output = StringBuilderNoteHtmlSink(out),
        rawHtml = rawHtml,
        darkTheme = darkTheme,
        inlineCollector = inlineCollector,
        strings = strings,
        emitImageFallbacks = emitImageFallbacks
    )
    return out.toString()
}

internal fun sanitizeNoteHtmlLinearInto(
    output: NoteHtmlSink,
    rawHtml: String,
    darkTheme: Boolean,
    inlineCollector: NoteInlineImageCollector,
    strings: AppStrings? = null,
    emitImageFallbacks: Boolean = false
) {
    val n = rawHtml.length
    var i = 0
    while (i < n) {
        val c = rawHtml[i]
        if (c == '\u0000') {
            i++
            continue
        }
        if (c != '<') {
            val start = i
            i++
            while (i < n) {
                val next = rawHtml[i]
                if (next == '<' || next == '\u0000') break
                i++
            }
            output.append(rawHtml, start, i)
            continue
        }

        if (i + 1 >= n) {
            output.append("&lt;")
            i = n
            continue
        }
        val next = rawHtml[i + 1]
        if (next == '!') {
            i = if (rawHtml.startsWith("<!--", i)) {
                skipHtmlComment(rawHtml, i + 4)
            } else {
                skipDeclarationOrBogusComment(rawHtml, i + 2)
            }
            continue
        }
        if (next == '?') {
            i = skipDeclarationOrBogusComment(rawHtml, i + 2)
            continue
        }
        if (next == '/') {
            if (i + 2 < n && isAsciiLetter(rawHtml[i + 2])) {
                val endTag = parseEndTag(rawHtml, i + 2)
                i = endTag.nextIndex
                if (endTag.closed &&
                    endTag.name in ALLOWED_NOTE_TAGS &&
                    endTag.name !in VOID_NOTE_TAGS
                ) {
                    output.append("</").append(endTag.name).append('>')
                }
            } else {
                output.append("&lt;")
                i++
            }
            continue
        }
        if (isAsciiLetter(next)) {
            when (val header = parseStartTagHeader(rawHtml, i + 1)) {
                is StartTagHeader.Malformed -> {
                    i = header.resumeAt
                    continue
                }
                is StartTagHeader.Valid -> {
                    val tagName = header.name
                    val parsed = parseTagAttributes(
                        rawHtml,
                        header.attributesStart,
                        collect = tagName in ALLOWED_NOTE_TAGS
                    )
                    if (!parsed.closed) {
                        i = n
                        continue
                    }
                    i = parsed.nextIndex
                    when {
                        tagName in BLOCK_DROP_TAGS -> {
                            i = skipDangerousElement(rawHtml, i, tagName, parsed.selfClosing)
                        }
                        tagName in ALLOWED_NOTE_TAGS -> {
                            val inlineResolution = if (tagName == "img") {
                                resolveInlineNoteImage(parsed.attributes, inlineCollector)
                            } else {
                                null
                            }
                            val fallbackKind = inlineResolution?.fallbackKind
                            if (tagName == "img" &&
                                fallbackKind != null &&
                                emitImageFallbacks &&
                                strings != null
                            ) {
                                appendInlineImageFallback(
                                    output,
                                    parsed.attributes,
                                    darkTheme,
                                    fallbackKind,
                                    strings
                                )
                            } else {
                                output.append('<').append(tagName)
                                appendSanitizedAttributes(
                                    output,
                                    tagName,
                                    parsed.attributes,
                                    darkTheme,
                                    dropSource = inlineResolution?.dropSource == true,
                                    inlineCollector = inlineCollector
                                )
                                val inlineData = inlineResolution?.inlineData
                                if (inlineData != null) {
                                    appendInlineImageDataUri(
                                        output,
                                        inlineData.mimeType,
                                        inlineData.bytes
                                    )
                                }
                                output.append('>')
                            }
                        }
                        else -> {
                            // Unknown and stripped tags keep their inner text.
                        }
                    }
                    continue
                }
            }
        }

        if (isUnsafeLiteralLtFollower(next)) {
            output.append("&lt;")
        } else {
            output.append('<')
        }
        i++
    }
}

private fun isUnsafeLiteralLtFollower(c: Char): Boolean =
    c == '<' || c == '\u0000' || c == '/' || c == '!' || c == '?' || isAsciiLetter(c)

private fun skipHtmlComment(html: String, from: Int): Int {
    val n = html.length
    var i = from
    while (i < n) {
        if (html[i] == '-' && i + 1 < n && html[i + 1] == '-') {
            if (i + 2 < n && html[i + 2] == '>') return i + 3
            if (i + 3 < n && html[i + 2] == '!' && html[i + 3] == '>') return i + 4
        }
        i++
    }
    return n
}

private fun skipDeclarationOrBogusComment(html: String, from: Int): Int {
    var i = from
    val n = html.length
    while (i < n) {
        if (html[i] == '>') return i + 1
        i++
    }
    return n
}

private fun parseStartTagHeader(html: String, start: Int): StartTagHeader {
    val n = html.length
    var i = start
    val name = StringBuilder()
    var nameTooLong = false
    while (i < n) {
        val c = html[i]
        if (c == '<') return StartTagHeader.Malformed(i)
        if (c == '\u0000') {
            i++
            continue
        }
        if (isHtmlWhitespace(c) || c == '/' || c == '>') {
            val resolvedName = if (nameTooLong) "" else name.toString()
            return StartTagHeader.Valid(resolvedName, i)
        }
        if (!nameTooLong) {
            if (name.length >= MAX_TAG_NAME_CHARS) {
                nameTooLong = true
            } else {
                name.append(asciiLower(c))
            }
        }
        i++
    }
    return StartTagHeader.Malformed(n)
}

private fun parseEndTag(html: String, start: Int): ParsedEndTag {
    val n = html.length
    var i = start
    val name = StringBuilder()
    var nameTooLong = false
    while (i < n) {
        val c = html[i]
        if (c == '\u0000') {
            i++
            continue
        }
        if (isHtmlWhitespace(c) || c == '/' || c == '>' || c == '<') break
        if (!nameTooLong) {
            if (name.length >= MAX_TAG_NAME_CHARS) {
                nameTooLong = true
            } else {
                name.append(asciiLower(c))
            }
        }
        i++
    }
    val resolvedName = if (nameTooLong) "" else name.toString()
    val rest = parseTagAttributes(html, i, collect = false)
    return ParsedEndTag(resolvedName, rest.nextIndex, rest.closed)
}

private fun parseTagAttributes(html: String, from: Int, collect: Boolean): ParsedTagAttributes {
    val n = html.length
    var i = from
    val attributes: MutableList<RawAttribute>? = if (collect) ArrayList<RawAttribute>() else null
    val seen: MutableSet<String>? = if (collect) HashSet<String>() else null

    fun record(name: String, value: String) {
        if (!collect || name.isEmpty()) return
        if (seen!!.add(name)) {
            attributes!!.add(RawAttribute(name, value))
        }
    }

    val emptyAttributes: List<RawAttribute> = emptyList()
    while (true) {
        while (i < n) {
            val c = html[i]
            if (c == '\u0000' || isHtmlWhitespace(c)) {
                i++
                continue
            }
            break
        }
        if (i >= n) return ParsedTagAttributes(n, false, attributes ?: emptyAttributes)
        var c = html[i]
        if (c == '>') return ParsedTagAttributes(i + 1, true, attributes ?: emptyAttributes)
        if (c == '/') {
            i++
            if (i < n && html[i] == '>') {
                return ParsedTagAttributes(
                    i + 1,
                    true,
                    attributes ?: emptyAttributes,
                    selfClosing = true
                )
            }
            continue
        }

        val nameBuilder = StringBuilder()
        var nameTooLong = false
        while (i < n) {
            c = html[i]
            if (c == '\u0000') {
                i++
                continue
            }
            if (isHtmlWhitespace(c) || c == '/' || c == '>' || c == '=') break
            if (!nameTooLong) {
                if (nameBuilder.length >= MAX_ATTRIBUTE_NAME_CHARS) {
                    nameTooLong = true
                } else {
                    nameBuilder.append(asciiLower(c))
                }
            }
            i++
        }
        val attributeName = if (nameTooLong) "" else nameBuilder.toString()

        while (i < n) {
            val ws = html[i]
            if (ws == '\u0000' || isHtmlWhitespace(ws)) {
                i++
                continue
            }
            break
        }
        if (i >= n) return ParsedTagAttributes(n, false, attributes ?: emptyAttributes)
        c = html[i]
        if (c == '=') {
            i++
            while (i < n) {
                val ws = html[i]
                if (ws == '\u0000' || isHtmlWhitespace(ws)) {
                    i++
                    continue
                }
                break
            }
            if (i >= n) return ParsedTagAttributes(n, false, attributes ?: emptyAttributes)
            val quote = html[i]
            val value: String = when (quote) {
                '"', '\'' -> {
                    val quoted = readQuotedAttributeValue(html, i + 1, quote)
                        ?: return ParsedTagAttributes(n, false, attributes ?: emptyAttributes)
                    i = quoted.nextIndex
                    quoted.text
                }
                '>' -> ""
                else -> {
                    val vb = StringBuilder()
                    while (i < n) {
                        val vc = html[i]
                        if (vc == '\u0000') {
                            i++
                            continue
                        }
                        if (isHtmlWhitespace(vc) || vc == '>') break
                        vb.append(vc)
                        i++
                    }
                    vb.toString()
                }
            }
            record(attributeName, value)
            continue
        }
        if (c == '>' || c == '/') {
            record(attributeName, "")
            continue
        }
        record(attributeName, "")
    }
}

private class QuotedValue(
    val text: String,
    val nextIndex: Int
)

private fun readQuotedAttributeValue(html: String, from: Int, quote: Char): QuotedValue? {
    val n = html.length
    var i = from
    val value = StringBuilder()
    while (i < n) {
        val c = html[i]
        if (c == quote) return QuotedValue(value.toString(), i + 1)
        if (c == '\u0000') {
            i++
            continue
        }
        value.append(c)
        i++
    }
    return null
}

private fun skipDangerousElement(
    html: String,
    contentStart: Int,
    tagName: String,
    selfClosing: Boolean = false
): Int {
    if (selfClosing && tagName in SELF_CLOSING_FOREIGN_BLOCK_TAGS) return contentStart
    if (tagName in VOID_DANGEROUS_BLOCK_TAGS) return contentStart
    if (tagName == "plaintext") return html.length
    if (tagName in RAW_TEXT_BLOCK_TAGS) {
        return skipRawTextElement(html, contentStart, tagName)
    }
    return skipContainerElement(html, contentStart, tagName)
}

private fun skipRawTextElement(html: String, from: Int, tagName: String): Int {
    val n = html.length
    var i = from
    while (i < n) {
        val lt = html.indexOf('<', i)
        if (lt < 0) return n
        if (lt + 2 + tagName.length <= n &&
            html[lt + 1] == '/' &&
            matchesAsciiIgnoreCase(html, lt + 2, tagName)
        ) {
            val after = lt + 2 + tagName.length
            if (after >= n) return n
            val boundary = html[after]
            if (isHtmlWhitespace(boundary) || boundary == '/' || boundary == '>') {
                val rest = parseTagAttributes(html, after, collect = false)
                return if (rest.closed) rest.nextIndex else n
            }
        }
        i = lt + 1
    }
    return n
}

private fun skipContainerElement(html: String, contentStart: Int, tagName: String): Int {
    val n = html.length
    var i = contentStart
    var depth = 1
    while (i < n) {
        val lt = html.indexOf('<', i)
        if (lt < 0) return n
        if (html.startsWith("<!--", lt)) {
            i = skipHtmlComment(html, lt + 4)
            continue
        }
        if (html.startsWith("<![CDATA[", lt)) {
            val end = html.indexOf("]]>", lt + 9)
            i = if (end < 0) n else end + 3
            continue
        }
        if (lt + 1 < n && (html[lt + 1] == '!' || html[lt + 1] == '?')) {
            i = skipDeclarationOrBogusComment(html, lt + 2)
            continue
        }
        if (lt + 1 < n && html[lt + 1] == '/') {
            if (lt + 2 < n && isAsciiLetter(html[lt + 2])) {
                val endTag = parseEndTag(html, lt + 2)
                if (!endTag.closed) return n
                if (endTag.name == tagName) {
                    depth--
                    if (depth == 0) return endTag.nextIndex
                }
                i = endTag.nextIndex
            } else {
                i = lt + 1
            }
            continue
        }
        if (lt + 1 < n && isAsciiLetter(html[lt + 1])) {
            when (val header = parseStartTagHeader(html, lt + 1)) {
                is StartTagHeader.Malformed -> {
                    i = header.resumeAt
                    continue
                }
                is StartTagHeader.Valid -> {
                    val nestedName = header.name
                    val parsed = parseTagAttributes(html, header.attributesStart, collect = false)
                    if (!parsed.closed) return n
                    val selfClosingForeign =
                        parsed.selfClosing && nestedName in SELF_CLOSING_FOREIGN_BLOCK_TAGS
                    if (nestedName == tagName && !selfClosingForeign) depth++
                    i = if (nestedName in RAW_TEXT_BLOCK_TAGS) {
                        skipRawTextElement(html, parsed.nextIndex, nestedName)
                    } else {
                        parsed.nextIndex
                    }
                }
            }
            continue
        }
        i = lt + 1
    }
    return n
}

private class InlineImageResolution(
    val dropSource: Boolean,
    val inlineData: InlineImageData?,
    val fallbackKind: NoteInlineImageFallbackKind? = null
)

private class InlineImageData(
    val mimeType: NoteImageMime,
    val bytes: ByteArray
)

private val NO_INLINE_IMAGE = InlineImageResolution(dropSource = false, inlineData = null)

/**
 * Decides how an allowed `<img>` tag's source is emitted. Any image carrying a
 * `data-attachment-key` attribute — even malformed, empty or entity-encoded — loses its authored
 * `src`: only validated local bytes may supply a source, so unavailable or invalid keys leave a
 * safe placeholder tag. Unkeyed images are still checked by the bounded authored data URI rules.
 */
private fun resolveInlineNoteImage(
    attributes: List<RawAttribute>,
    collector: NoteInlineImageCollector
): InlineImageResolution {
    val keyAttribute = attributes.firstOrNull { it.name == "data-attachment-key" }
        ?: return NO_INLINE_IMAGE
    // Any `<img>` carrying a data-attachment-key attribute — valid, too long, malformed, empty,
    // boolean or entity-encoded — loses any authored source. Only validated local bytes may supply
    // a source; an invalid key must never fall back to becoming an unkeyed authored data:image.
    collector.hasKeyedImageMarkup = true
    val rawKey = keyAttribute.value
    if (!isValidNoteImageAttachmentKey(rawKey)) {
        if (isAllowedAttachmentKeyAttribute(rawKey)) {
            collector.omittedKeys.add(rawKey)
        }
        return InlineImageResolution(
            dropSource = true,
            inlineData = null,
            fallbackKind = NoteInlineImageFallbackKind.UNAVAILABLE
        )
    }
    collector.referencedKeys.add(rawKey)
    val result = collector.inlineImages[rawKey]
    if (result is NoteImageLocalResult.Available && result.attachmentKey == rawKey) {
        when (val decision = decideInlineNoteImage(result, collector.limits, collector.budget)) {
            is NoteInlineImageDecision.Inlined -> {
                collector.inlinedKeys.add(rawKey)
                return InlineImageResolution(
                    dropSource = true,
                    inlineData = InlineImageData(decision.mimeType, decision.bytes)
                )
            }
            is NoteInlineImageDecision.Omitted -> {
                collector.omittedKeys.add(rawKey)
                return InlineImageResolution(
                    dropSource = true,
                    inlineData = null,
                    fallbackKind = decision.kind
                )
            }
        }
    }
    if (result is NoteImageLocalResult.Unavailable && result.attachmentKey == rawKey) {
        collector.omittedKeys.add(rawKey)
        return InlineImageResolution(
            dropSource = true,
            inlineData = null,
            fallbackKind = noteImageFallbackKind(result.reason)
        )
    }
    collector.omittedKeys.add(rawKey)
    return InlineImageResolution(
        dropSource = true,
        inlineData = null,
        fallbackKind = NoteInlineImageFallbackKind.UNAVAILABLE
    )
}

/**
 * Emits one compact, fixed-shape fallback for a keyed image that could not be inlined. The inner
 * image tag is rebuilt from the existing allowlist without a source so safe layout attributes stay
 * available; the visible alt text and localized label are escaped plain text, never author markup.
 */
private fun appendInlineImageFallback(
    output: NoteHtmlSink,
    attributes: List<RawAttribute>,
    darkTheme: Boolean,
    kind: NoteInlineImageFallbackKind,
    strings: AppStrings
) {
    val alt = attributes.firstOrNull { it.name == "alt" }?.let {
        sanitizeNoteAttributeValue("img", "alt", it.value, darkTheme)
    }
    val label = when (kind) {
        NoteInlineImageFallbackKind.UNAVAILABLE ->
            strings[R.string.reader_note_inline_image_unavailable_placeholder]
        NoteInlineImageFallbackKind.OVERSIZED ->
            strings[R.string.reader_note_inline_image_oversized_placeholder]
    }
    output.append("<span class=\"zoterood-note-image-fallback\"><img")
    appendSanitizedAttributes(output, "img", attributes, darkTheme, dropSource = true)
    output.append('>')
    if (!alt.isNullOrBlank()) {
        output.append("<span class=\"zoterood-note-image-fallback-alt\">")
            .append(escapeHtml(alt))
            .append("</span> ")
    }
    output.append("<span class=\"zoterood-note-image-fallback-label\">")
        .append(escapeHtml(label))
        .append("</span></span>")
}

private fun isAllowedAttachmentKeyAttribute(value: String): Boolean {
    if (value.length !in 1..128) return false
    for (ch in value) {
        if (!isAsciiLetterOrDigit(ch)) return false
    }
    return true
}

private fun appendSanitizedAttributes(
    output: NoteHtmlSink,
    tagName: String,
    attributes: List<RawAttribute>,
    darkTheme: Boolean,
    dropSource: Boolean = false,
    inlineCollector: NoteInlineImageCollector? = null
) {
    for (attribute in attributes) {
        val name = attribute.name
        if (!isAllowedNoteAttribute(tagName, name)) continue
        if (dropSource && tagName == "img" && name == "src") continue
        val sanitizedValue = sanitizeNoteAttributeValue(
            tagName,
            name,
            attribute.value,
            darkTheme,
            inlineCollector
        ) ?: continue
        output.append(' ')
            .append(name)
            .append("=\"")
            .append(escapeAttrValue(sanitizedValue))
            .append('"')
    }
}

private fun isAllowedNoteAttribute(tagName: String, attributeName: String): Boolean {
    if (attributeName in GLOBAL_ALLOWED_ATTRIBUTES) return true
    return attributeName in TAG_ALLOWED_ATTRIBUTES[tagName].orEmpty()
}

private fun sanitizeNoteAttributeValue(
    tagName: String,
    name: String,
    rawValue: String,
    darkTheme: Boolean,
    inlineCollector: NoteInlineImageCollector? = null
): String? = when (name) {
    "class" -> {
        val decoded = decodeMinimalEntities(rawValue)
        decoded.takeIf {
            it.length <= MAX_CLASS_ATTRIBUTE_CHARS && SAFE_CLASS_REGEX.matches(it)
        }
    }
    "title" -> {
        val decoded = decodeMinimalEntities(rawValue)
        decoded.takeIf { it.length <= MAX_TITLE_ATTRIBUTE_CHARS }
    }
    "id" -> sanitizeAnchorIdentifier(rawValue)
    "name" -> if (tagName == "a") sanitizeAnchorIdentifier(rawValue) else null
    "style" -> filterSafeInlineStyle(rawValue, darkTheme).ifEmpty { null }
    "lang" -> ALLOWED_LANG_VALUES[rawValue.trim().lowercase(Locale.US)]
    "dir" -> ALLOWED_DIR_VALUES[rawValue.trim().lowercase(Locale.US)]
    "data-zoterood-note-notice" -> rawValue.takeIf {
        it == "oversized-inline-images" || it == "truncated-end"
    }
    "href" -> if (tagName == "a") normalizedAllowedNoteHref(rawValue) else null
    "src" -> if (tagName == "img" && inlineCollector != null) {
        validatedAuthoredInlineImageDataUri(
            rawSrc = rawValue,
            limits = inlineCollector.limits,
            budget = inlineCollector.budget
        )
    } else {
        null
    }
    "alt" -> if (tagName == "img") {
        val decoded = decodeMinimalEntities(rawValue)
        decoded.takeIf { it.length <= MAX_ALT_ATTRIBUTE_CHARS }
    } else {
        null
    }
    "width", "height" -> rawValue.trim().takeIf {
        SAFE_NUMBER_OR_PERCENT_REGEX.matches(it)
    }
    "data-attachment-key" -> if (tagName == "img") {
        rawValue.takeIf {
            it.length in 1..128 && it.all { ch -> isAsciiLetterOrDigit(ch) }
        }
    } else {
        null
    }
    "colspan", "rowspan", "border", "cellpadding", "cellspacing", "span" ->
        rawValue.trim().takeIf { SAFE_DIGITS_REGEX.matches(it) }
    "align" -> rawValue.trim().lowercase(Locale.US).takeIf { it in ALLOWED_ALIGN_VALUES }
    "valign" -> rawValue.trim().lowercase(Locale.US).takeIf { it in ALLOWED_VALIGN_VALUES }
    "start" -> rawValue.trim().takeIf { SAFE_INTEGER_REGEX.matches(it) }
    "type" -> rawValue.trim().takeIf { it in ALLOWED_LIST_TYPE_VALUES }
    else -> null
}

private fun sanitizeAnchorIdentifier(raw: String): String? {
    val decoded = decodeMinimalEntities(raw)
    if (decoded.length !in 1..MAX_ANCHOR_IDENTIFIER_CHARS) return null
    return decoded.takeIf { SAFE_IDENTIFIER_REGEX.matches(it) }
}

private fun normalizedAllowedNoteHref(rawHref: String): String? {
    val decoded = decodeMinimalEntities(rawHref)
    val trimmed = decoded.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.startsWith("#")) {
        if (trimmed.length > MAX_NOTE_IN_PAGE_ANCHOR_FRAGMENT_CHARS + 1) return null
        if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return null
        return trimmed.takeIf { isSafeNoteInPageAnchorFragment(it) }
    }
    val normalized = decoded.filterNot {
        it.isWhitespace() || it.code < 0x20 || it.code == 0x7F
    }
    if (normalized.isEmpty() || normalized.length > 4096) return null
    val lower = normalized.lowercase(Locale.US)
    return when {
        lower.startsWith("https://") || lower.startsWith("http://") ->
            normalized.takeIf { isSafeNoteExternalNavigationUrl(it) }
        lower.startsWith("mailto:") -> ExternalPdfOpener.normalizeSafeMailtoUrl(normalized)
        else -> null
    }
}

internal fun decodeMinimalEntities(input: String): String {
    if (!input.contains('&')) return input
    val n = input.length
    val output = StringBuilder(n)
    var i = 0
    while (i < n) {
        val c = input[i]
        if (c != '&') {
            output.append(c)
            i++
            continue
        }
        var namedReplacement: String? = null
        var namedEnd = 0
        for ((entity, replacement) in NAMED_ENTITY_REPLACEMENTS) {
            if (matchesAsciiIgnoreCase(input, i, entity)) {
                namedReplacement = replacement
                namedEnd = i + entity.length
                break
            }
        }
        if (namedReplacement != null) {
            output.append(namedReplacement)
            i = namedEnd
            continue
        }
        if (i + 1 < n && input[i + 1] == '#') {
            val marker = i + 2
            if (marker < n && (input[marker] == 'x' || input[marker] == 'X')) {
                val digitsStart = marker + 1
                var k = digitsStart
                while (k < n && isAsciiHexDigit(input[k])) k++
                if (k > digitsStart) {
                    val digitsEnd = k
                    if (k < n && input[k] == ';') k++
                    val codePoint = input.substring(digitsStart, digitsEnd).toIntOrNull(16)
                    appendValidCodePoint(output, codePoint)
                    i = k
                    continue
                }
            } else if (marker < n) {
                val digitsStart = marker
                var k = digitsStart
                while (k < n && isAsciiDigit(input[k])) k++
                if (k > digitsStart) {
                    val digitsEnd = k
                    if (k < n && input[k] == ';') k++
                    val codePoint = input.substring(digitsStart, digitsEnd).toIntOrNull(10)
                    appendValidCodePoint(output, codePoint)
                    i = k
                    continue
                }
            }
        }
        output.append('&')
        i++
    }
    return output.toString()
}

private fun appendValidCodePoint(output: StringBuilder, codePoint: Int?) {
    if (codePoint == null) return
    if (codePoint !in 1..0x10FFFF) return
    if (!Character.isValidCodePoint(codePoint)) return
    output.appendCodePoint(codePoint)
}

internal fun escapeAttrValue(value: String): String {
    return value
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}

/**
 * Filters an inline `style="..."` value against a strict property & syntax allowlist so Zotero
 * highlights (`color`, `background-color`, `font-weight`, table borders/padding, etc.) remain
 * intact while CSS tracking (`url(...)`), `expression(...)`, and clickjacking (`position:fixed`,
 * `z-index`, `opacity`) are stripped.
 *
 * When [darkTheme] is true, near-black author text is dropped (it would be invisible on the dark
 * note surface) and light backgrounds keep their tint but force dark text, so Zotero highlight
 * colors survive instead of turning into blank-looking prose.
 */
internal fun filterSafeInlineStyle(rawStyle: String, darkTheme: Boolean = false): String {
    if (rawStyle.isBlank()) return ""
    val decodedWithNul = decodeMinimalEntities(rawStyle)
    val decoded = if (decodedWithNul.indexOf('\u0000') >= 0) {
        val builder = StringBuilder(decodedWithNul.length)
        for (ch in decodedWithNul) {
            if (ch != '\u0000') builder.append(ch)
        }
        builder.toString()
    } else {
        decodedWithNul
    }
    val withoutImports = removeCssImportsLinear(decoded)
    val cleaned = replaceRemoteCssUrlsLinear(withoutImports)
    val kept = LinkedHashMap<String, String>()
    val length = cleaned.length
    var declarationStart = 0
    var index = 0
    while (index <= length) {
        if (index == length || cleaned[index] == ';') {
            val declarationEnd = index
            if (declarationEnd > declarationStart) {
                var colon = -1
                for (k in declarationStart until declarationEnd) {
                    if (cleaned[k] == ':') {
                        colon = k
                        break
                    }
                }
                if (colon > declarationStart &&
                    colon - declarationStart <= MAX_INLINE_STYLE_PROPERTY_CHARS
                ) {
                    val prop = cleaned.substring(declarationStart, colon)
                        .trim()
                        .lowercase(Locale.US)
                    if (prop in ALLOWED_INLINE_STYLE_PROPERTIES) {
                        val value = cleaned.substring(colon + 1, declarationEnd).trim()
                        if (value.isNotEmpty() &&
                            value.length <= MAX_INLINE_STYLE_VALUE_CHARS &&
                            SAFE_CSS_VALUE_REGEX.matches(value) &&
                            !UNSAFE_CSS_TOKEN_REGEX.containsMatchIn(value)
                        ) {
                            kept[prop] = value
                        }
                    }
                }
            }
            declarationStart = index + 1
        }
        index++
    }
    if (darkTheme) applyDarkThemeContrast(kept)
    if (kept.isEmpty()) return ""
    return kept.entries.joinToString(";") { "${it.key}:${it.value}" }
}

private fun removeCssImportsLinear(input: String): String {
    if (input.indexOf('@') < 0) return input
    val n = input.length
    val output = StringBuilder(n)
    var i = 0
    while (i < n) {
        if (input[i] == '@' && matchesAsciiIgnoreCase(input, i, "@import")) {
            val after = i + 7
            val boundary = after >= n || !isRegexWordChar(input[after])
            if (boundary) {
                var j = after
                while (j < n && input[j] != ';') j++
                i = if (j < n) j + 1 else n
                continue
            }
        }
        output.append(input[i])
        i++
    }
    return output.toString()
}

private fun replaceRemoteCssUrlsLinear(input: String): String {
    val n = input.length
    if (n < 5) return input
    var changed = false
    val output = StringBuilder(n)
    var i = 0
    while (i < n) {
        val c = input[i]
        if ((c == 'u' || c == 'U') && matchesAsciiIgnoreCase(input, i, "url(")) {
            var j = i + 4
            while (j < n && isCssRegexWhitespace(input[j])) j++
            if (j < n && (input[j] == '\'' || input[j] == '"')) j++
            while (j < n && isCssRegexWhitespace(input[j])) j++
            val remote = matchesAsciiIgnoreCase(input, j, "https:") ||
                matchesAsciiIgnoreCase(input, j, "http:") ||
                matchesAsciiIgnoreCase(input, j, "//") ||
                matchesAsciiIgnoreCase(input, j, "file:") ||
                matchesAsciiIgnoreCase(input, j, "content:") ||
                matchesAsciiIgnoreCase(input, j, "javascript:")
            if (remote) {
                var close = j
                while (close < n && input[close] != ')') close++
                if (close < n) {
                    output.append("none")
                    i = close + 1
                    changed = true
                    continue
                }
                output.append(input, i, n)
                return if (changed) output.toString() else input
            }
        }
        output.append(c)
        i++
    }
    return if (changed) output.toString() else input
}

private data class CssRgb(val red: Int, val green: Int, val blue: Int) {
    /** Perceived luminance in 0..1 (sRGB-weighted, sufficient for contrast decisions). */
    val luminance: Double
        get() = (0.299 * red + 0.587 * green + 0.114 * blue) / 255.0

    /** Max-minus-min channel spread; near 0 for white/grey/black. */
    val chroma: Double
        get() = (maxOf(red, green, blue) - minOf(red, green, blue)) / 255.0
}

private fun parseCssColor(raw: String): CssRgb? {
    val value = raw.trim()
    RGB_COLOR_REGEX.matchEntire(value)?.let { match ->
        val red = match.groupValues[1].toIntOrNull() ?: return null
        val green = match.groupValues[2].toIntOrNull() ?: return null
        val blue = match.groupValues[3].toIntOrNull() ?: return null
        return if (red in 0..255 && green in 0..255 && blue in 0..255) {
            CssRgb(red, green, blue)
        } else {
            null
        }
    }
    HEX_COLOR_REGEX.matchEntire(value)?.let { match ->
        val hex = match.groupValues[1]
        return when (hex.length) {
            3 -> CssRgb(
                red = hex[0].digitToInt(16) * 17,
                green = hex[1].digitToInt(16) * 17,
                blue = hex[2].digitToInt(16) * 17
            )
            6 -> CssRgb(
                red = hex.substring(0, 2).toIntOrNull(16) ?: return null,
                green = hex.substring(2, 4).toIntOrNull(16) ?: return null,
                blue = hex.substring(4, 6).toIntOrNull(16) ?: return null
            )
            else -> null
        }
    }
    return when (value.lowercase(Locale.US)) {
        "white" -> CssRgb(255, 255, 255)
        "black" -> CssRgb(0, 0, 0)
        "yellow" -> CssRgb(255, 212, 0)
        else -> null
    }
}

/**
 * Repairs author colors that only make sense on a white page:
 * - pale/neutral backgrounds (white, light grey) are dropped so the dark surface shows through;
 * - colored pale highlights (Zotero yellow/pink/green) are kept with forced dark text;
 * - near-black text without a light background is dropped so the theme text color applies;
 * - near-black text on a near-black background is flipped to light text.
 */
private fun applyDarkThemeContrast(declarations: MutableMap<String, String>) {
    val background = declarations["background-color"]?.let(::parseCssColor)
    val foreground = declarations["color"]?.let(::parseCssColor)
    when {
        background != null && background.luminance >= DARK_THEME_LIGHT_BACKGROUND_LUMINANCE -> {
            val isNeutralLight = background.chroma <= DARK_THEME_MAX_NEUTRAL_CHROMA &&
                background.luminance >= DARK_THEME_NEUTRAL_BACKGROUND_LUMINANCE
            if (isNeutralLight) {
                declarations.remove("background-color")
                if (foreground != null &&
                    foreground.luminance < DARK_THEME_MIN_READABLE_TEXT_LUMINANCE
                ) {
                    declarations.remove("color")
                }
            } else {
                declarations["color"] = DARK_THEME_FORCED_TEXT_COLOR
            }
        }
        background != null &&
            background.luminance <= DARK_THEME_DARK_BACKGROUND_LUMINANCE &&
            foreground != null &&
            foreground.luminance < DARK_THEME_MIN_READABLE_TEXT_LUMINANCE -> {
            declarations["color"] = DARK_THEME_FORCED_LIGHT_TEXT_COLOR
        }
        foreground != null && foreground.luminance < DARK_THEME_MIN_READABLE_TEXT_LUMINANCE -> {
            declarations.remove("color")
        }
    }
}

private fun isHtmlWhitespace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000C'

private fun isCssRegexWhitespace(c: Char): Boolean =
    c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C'

private fun isAsciiLetter(c: Char): Boolean =
    c in 'a'..'z' || c in 'A'..'Z'

private fun isAsciiLetterOrDigit(c: Char): Boolean =
    isAsciiLetter(c) || c in '0'..'9'

private fun isAsciiDigit(c: Char): Boolean = c in '0'..'9'

private fun isAsciiHexDigit(c: Char): Boolean =
    c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

private fun isRegexWordChar(c: Char): Boolean =
    isAsciiLetterOrDigit(c) || c == '_'

private fun asciiLower(c: Char): Char =
    if (c in 'A'..'Z') (c.code + ('a'.code - 'A'.code)).toChar() else c

private fun matchesAsciiIgnoreCase(
    input: String,
    offset: Int,
    expectedLowercase: String
): Boolean {
    if (offset < 0 || offset + expectedLowercase.length > input.length) return false
    for (index in expectedLowercase.indices) {
        if (asciiLower(input[offset + index]) != expectedLowercase[index]) return false
    }
    return true
}
