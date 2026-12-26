package io.github.lionelsy.zoteroreader.data.zotero

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private const val REF_MIN_INLINE_BASE64_STRIP_LENGTH = 64
private const val REF_MAX_DATA_URI_HEADER_CHARS = 96

/**
 * Straight copy of the baseline (`1fc18929` `ZoteroJsonParser.kt:762-802`) strip algorithm, kept
 * private to this test as an independent oracle for the new bounded core's byte-for-byte output
 * equivalence (DESIGN-A §6.2.3 G11).
 */
private fun referenceStrip(input: String): String {
    if (input.length < REF_MIN_INLINE_BASE64_STRIP_LENGTH + 13) return input
    val firstHit = input.indexOf("data:", ignoreCase = true)
    if (firstHit < 0) return input

    val out = StringBuilder(minOf(input.length, 65_536))
    var cursor = 0
    var searchFrom = firstHit
    val len = input.length

    while (searchFrom >= 0 && searchFrom < len) {
        val headerEndLimit = minOf(len, searchFrom + REF_MAX_DATA_URI_HEADER_CHARS)
        val base64Marker = input.indexOf(";base64,", startIndex = searchFrom + 5, ignoreCase = true)
        if (base64Marker < 0 || base64Marker >= headerEndLimit ||
            referenceHasDataUriHeaderBreak(input, searchFrom + 5, base64Marker)
        ) {
            searchFrom = input.indexOf("data:", startIndex = searchFrom + 5, ignoreCase = true)
            continue
        }

        val payloadStart = base64Marker + 8
        var payloadEnd = payloadStart
        while (payloadEnd < len && referenceIsBase64PayloadChar(input[payloadEnd])) {
            payloadEnd++
        }
        val payloadLength = payloadEnd - payloadStart
        if (payloadLength >= REF_MIN_INLINE_BASE64_STRIP_LENGTH) {
            out.append(input, cursor, searchFrom)
            cursor = payloadEnd
            searchFrom = input.indexOf("data:", startIndex = payloadEnd, ignoreCase = true)
        } else {
            searchFrom = input.indexOf("data:", startIndex = payloadEnd, ignoreCase = true)
        }
    }

    if (cursor == 0) return input
    if (cursor < len) {
        out.append(input, cursor, len)
    }
    return out.toString()
}

private fun referenceHasDataUriHeaderBreak(input: String, start: Int, end: Int): Boolean {
    for (i in start until end) {
        if (referenceIsDataUriHeaderBreakChar(input[i])) return true
    }
    return false
}

private fun referenceIsDataUriHeaderBreakChar(ch: Char): Boolean =
    ch == '"' || ch == '\'' || ch == '>' || ch == '<' || ch.isWhitespace()

private fun referenceIsBase64PayloadChar(ch: Char): Boolean =
    (ch in 'A'..'Z') ||
        (ch in 'a'..'z') ||
        (ch in '0'..'9') ||
        ch == '+' ||
        ch == '/' ||
        ch == '=' ||
        ch == '-' ||
        ch == '_' ||
        ch == '\n' ||
        ch == '\r'

/**
 * Wave 2a green-guard tests for inline base64 stripping (P2-12, DESIGN-A §6.2.3 G11/G12).
 *
 * Baseline-compilable and baseline-green on purpose: only the existing
 * `ZoteroJsonParser.stripInlineBase64DataUris(String)` entry point is exercised; the new core must
 * remain byte-for-byte equivalent to the baseline algorithm pinned by [referenceStrip].
 */
class ZoteroJsonParserBase64StripTest {

    private fun assertStrips(input: String, expected: String) {
        assertEquals(expected, ZoteroJsonParser.stripInlineBase64DataUris(input))
    }

    @Test
    fun g11StripEquivalenceMatrix() {
        assertStrips("data:;base64," + "A".repeat(64), "")
        val short63 = "data:;base64," + "A".repeat(63)
        assertStrips(short63, short63)
        assertStrips("data:" + "x".repeat(90) + ";base64," + "A".repeat(100), "")
        val markerAt96 = "data:" + "x".repeat(91) + ";base64," + "A".repeat(100)
        assertStrips(markerAt96, markerAt96)
        val quotedHeader = "data:bad\"header;base64," + "A".repeat(100)
        assertStrips(quotedHeader, quotedHeader)
        assertStrips("DaTa:image/png;BaSe64," + "aB09+/=_-".repeat(20), "")
        assertStrips("data:data:image/png;base64," + "C".repeat(120), "")
        assertStrips("data:data:" + "x".repeat(86) + ";base64," + "D".repeat(120) + "end", "data:")
        assertStrips("<img src=\"data:image/png;base64," + "A".repeat(100) + "\">", "<img src=\"\">")
        assertStrips("data:image/png;base64," + "A".repeat(64) + " tail", " tail")
        assertStrips(
            "head data:image/png;base64," + "A".repeat(64) +
                " mid data:image/png;base64," + "B".repeat(64) + " end",
            "head  mid  end"
        )
    }

    @Test
    fun g11BoundaryLengthsAndPayloadChars() {
        val len76 = "data:;base64," + "A".repeat(63)
        assertEquals(76, len76.length)
        assertStrips(len76, len76)
        val len77 = "data:;base64," + "A".repeat(64)
        assertEquals(77, len77.length)
        assertStrips(len77, "")

        assertStrips("data:;base64," + "A".repeat(32) + "\n" + "A".repeat(31), "")
        val payload63WithLf = "data:;base64," + "A".repeat(31) + "\n" + "A".repeat(31)
        assertStrips(payload63WithLf, payload63WithLf)
        assertStrips("data:;base64," + "A".repeat(31) + "\r\n" + "A".repeat(31), "")
        assertStrips("data:;base64," + "A".repeat(64) + "-", "")
        assertStrips("data:;base64," + "A".repeat(64) + "!", "!")
        assertStrips(
            "data:;base64," + "A".repeat(64) + "data:;base64," + "B".repeat(64),
            ":;base64," + "B".repeat(64)
        )
        val shortPayloadBeforeSecond = "data:;base64," + "A".repeat(10) + "data:;base64," + "B".repeat(64)
        assertStrips(shortPayloadBeforeSecond, shortPayloadBeforeSecond)
    }

    @Test
    fun g11BreakCharactersRejectHeader() {
        val whitespaceBreaks = listOf(' ', '\t', '\n', '\r', '\u000B', '\u00A0', '\u3000')
        for (ch in whitespaceBreaks) {
            assertTrue("Kotlin Char.isWhitespace must cover U+${ch.code.toString(16)}", ch.isWhitespace())
        }
        val breaks = listOf('"', '\'', '>', '<') + whitespaceBreaks
        for (breakChar in breaks) {
            val input = "data:image/png" + breakChar + ";base64," + "A".repeat(100)
            assertStrips(input, input)
        }
        val breakBeforeMarker = "data:" + "x".repeat(89) + "\"" + ";base64," + "A".repeat(64)
        assertStrips(breakBeforeMarker, breakBeforeMarker)
        assertStrips("data:" + "x".repeat(90) + ";base64," + "A".repeat(64), "")
    }

    @Test
    fun g11NestedRejectThenAcceptAndDataPrefixSearch() {
        assertStrips(
            "data:\"bad;base64," + "A".repeat(100) + "data:image/png;base64," + "B".repeat(64) + "tail",
            "data:\"bad;base64," + "A".repeat(100)
        )
        assertStrips("data:data:x;base64," + "A".repeat(100), "")
        assertStrips("data:data:" + "x".repeat(86) + ";base64," + "D".repeat(120) + "end", "data:")
    }

    @Test
    fun g12StripReturnsOriginalReferenceWhenNothingStripped() {
        val untouched = listOf(
            "plain text",
            "data:image/png;base64," + "A".repeat(63),
            "data:bad\"header;base64," + "A".repeat(100),
            "data:" + "x".repeat(91) + ";base64," + "A".repeat(100),
            "data:;base64," + "A".repeat(63)
        )
        for (input in untouched) {
            assertSame(input, ZoteroJsonParser.stripInlineBase64DataUris(input))
        }
        val strippedInput = "data:;base64," + "A".repeat(64)
        val strippedOutput = ZoteroJsonParser.stripInlineBase64DataUris(strippedInput)
        assertEquals("", strippedOutput)
        assertNotSame(strippedInput, strippedOutput)
    }

    @Test
    fun g11SeededCorpusMatchesReferenceImplementation() {
        val random = Random(20261227L)
        val alphabet = listOf(
            "data:", "DATA:", "Data:", ";base64,", ";BASE64,", "A", "a", "x", "\"", "'",
            " ", "\n", "\r", ">", "<", "end", "data:data:", "\u00A0"
        )
        repeat(2_000) { index ->
            val sb = StringBuilder()
            val targetLength = random.nextInt(401)
            when (index % 10) {
                0 -> sb.append("data:;base64,").append("A".repeat(64))
                1 -> sb.append("data:;base64,").append("A".repeat(63))
                else -> while (sb.length < targetLength) {
                    sb.append(alphabet[random.nextInt(alphabet.size)])
                }
            }
            if (sb.length > 400) sb.setLength(400)
            val input = sb.toString()
            assertEquals(
                "seeded corpus case #$index",
                referenceStrip(input),
                ZoteroJsonParser.stripInlineBase64DataUris(input)
            )
        }
    }

    @Test
    fun g11LargeMalformedNoHangSanity() {
        val inputs = listOf(
            "data:".repeat(5_000),
            "data: ".repeat(5_000),
            "data:x;base64,".repeat(5_000),
            "data:;".repeat(5_000),
            "data:data:".repeat(2_000)
        )
        for (input in inputs) {
            assertEquals(referenceStrip(input), ZoteroJsonParser.stripInlineBase64DataUris(input))
        }
    }
}
